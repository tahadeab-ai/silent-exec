package com.silentexec.android.core

import android.content.Context
import android.content.SharedPreferences
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class TaskRouteProvenance { LEGACY, EXPLICIT_APP_LAUNCH_REVIEW_ONLY, STRICT_GENERIC_REVIEW_ONLY }

internal const val EXPLICIT_APP_LAUNCH_REVIEW_GOAL = "Explicit app launch (review only)"
internal const val STRICT_GENERIC_REVIEW_GOAL = "Strict screen task (review only)"

@Serializable
data class PersistedTaskState(
    val goal: String,
    val workingMemory: AgentWorkingMemory,
    val stepHistory: List<String> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val checkpointId: String? = null,
    val modelFree: Boolean = false,
    val routeProvenance: TaskRouteProvenance = TaskRouteProvenance.LEGACY
) {
    fun isExplicitAppLaunchReviewOnly(): Boolean =
        routeProvenance == TaskRouteProvenance.EXPLICIT_APP_LAUNCH_REVIEW_ONLY

    fun isStrictGenericReviewOnly(): Boolean =
        routeProvenance == TaskRouteProvenance.STRICT_GENERIC_REVIEW_ONLY

    fun isLocalReviewOnly(): Boolean = isExplicitAppLaunchReviewOnly() || isStrictGenericReviewOnly()

    fun isSameCheckpoint(other: PersistedTaskState?): Boolean =
        if (isStrictGenericReviewOnly() || other?.isStrictGenericReviewOnly() == true) this == other
        else if (checkpointId != null) other != null && checkpointId == other.checkpointId &&
            modelFree == other.modelFree && routeProvenance == other.routeProvenance else this == other
}

internal fun explicitAppLaunchReviewCheckpoint() = PersistedTaskState(
    goal = EXPLICIT_APP_LAUNCH_REVIEW_GOAL,
    workingMemory = AgentWorkingMemory(EXPLICIT_APP_LAUNCH_REVIEW_GOAL, maxSteps = 1),
    checkpointId = java.util.UUID.randomUUID().toString(),
    modelFree = true,
    routeProvenance = TaskRouteProvenance.EXPLICIT_APP_LAUNCH_REVIEW_ONLY
)

// This modelFree flag selects the non-legacy storage slot, not the inference source.
internal fun strictGenericReviewCheckpoint() = PersistedTaskState(
    goal = STRICT_GENERIC_REVIEW_GOAL,
    workingMemory = AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL, maxSteps = 1),
    checkpointId = java.util.UUID.randomUUID().toString(),
    modelFree = true,
    routeProvenance = TaskRouteProvenance.STRICT_GENERIC_REVIEW_ONLY
)

internal data class TaskCleanupRetry(val id: String)
internal enum class TaskCleanupResult { CLEARED, UNCERTAIN, CHANGED }
internal enum class EmptyTaskSaveResult { SAVED, OCCUPIED, UNREADABLE, UNCERTAIN }

/** Process-local referent only; an arbitrary new instance grants nothing. */
internal class StrictClickCheckpointLease internal constructor() {
    override fun toString() = "StrictClickCheckpointLease(redacted)"
}
internal enum class FreshLocalLaunchAdmission { EMPTY, OCCUPIED, UNKNOWN }
internal enum class UnreadableTaskKind { ISOLATABLE, PRESERVE_ONLY, UNCERTAIN }
internal data class UnreadableTaskRecovery(val kind: UnreadableTaskKind, val handleId: String? = null)
internal enum class TaskQuarantineResult { ISOLATED, UNCERTAIN, CHANGED, PRESERVATION_FAILED }

/**
 * Resumable Task Persistence (inspired by ForrestGump618/mobile-agent MIT).
 * Persists the active task's goal, planSteps, scratchpad, and stepHistory to SharedPreferences/JSON
 * after each step so interrupted tasks can be resumed with one tap.
 */
object TaskStateStore {

    private const val PREFS_NAME = "silentexec_task_state"
    private const val KEY_ACTIVE_TASK = "active_task_json"
    // Older builds ignore unknown JSON fields. A model-free goal must never
    // be visible in their known key, even if the user keeps app data.
    private const val KEY_LOCAL_TASK_V1 = "active_model_free_task_v1_json"
    private const val KEY_CLEANUP_ACK = "task_cleanup_ack_v1"
    private const val KEY_QUARANTINE_RAW = "unreadable_task_quarantine_raw_v1"
    private const val KEY_QUARANTINE_SLOT = "unreadable_task_quarantine_slot_v1"
    private const val KEY_QUARANTINE_HASH = "unreadable_task_quarantine_sha256_v1"
    private const val MAX_QUARANTINE_CHARS = 65_536
    // Only a single opaque legacy String above the shared-preference move budget
    // may be preserved in a bounded no-backup file. This is not a parser limit.
    internal const val MAX_FILE_QUARANTINE_CHARS = 8 * 1024 * 1024
    private const val KEY_QUARANTINE_FILE = "unreadable_task_quarantine_file_v2"
    // A separate encoded UTF-16 code-unit budget for decoding and saving.
    // Keep the smaller quarantine-copy limit unchanged. A maximum-length
    // goal can appear twice in JSON and escaped code units take six chars.
    internal const val MAX_CHECKPOINT_ENCODED_CHARS = 2 * 1024 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var inMemoryFallback: String? = null

    // SharedPreferences updates its process map before attempting disk I/O.
    // A migration or model-free save reporting failure must not become resumable on a later read
    // of that same in-memory value. Conservatively fence the local slot until
    // successful persistence: a failed replacement can leave either old or
    // new value in the process map. Accessed under this object's monitor.
    private var failedLocalPersistence = false
    // Failed ordinary and model-free saves both fence the process map.
    private var failedSavePreferences: SharedPreferences? = null
    // Strict review-only uncertainty cannot be replaced by an ordinary write,
    // even when a failed commit already changed the process preference map.
    private var uncertainStrictReviewPreferences: SharedPreferences? = null

    // One process-owned strict transaction, not a persisted permission.
    // Hold the reservation until its originating worker REALLY drains, even
    // if exact retirement removed the durable marker earlier. While owned,
    // all ordinary storage mutations and recovery handles fail closed.
    private class StrictLiveCheckpoint(
        val token: StrictClickCheckpointLease,
        val prefs: SharedPreferences,
        val marker: PersistedTaskState,
        val worker: Thread
    ) {
        var acknowledged = false
        var revoked = false
        var retirementAttempted = false
        var claiming = false
        var retiring = false
    }
    private var strictLive: StrictLiveCheckpoint? = null

    // A cleanup retry has no goal/plan fields exposed to the UI or planner.
    // Keep the exact previously admitted raw value only in this process and
    // bind the opaque handle to one preference store and slot.
    private data class PendingCleanup(
        val handle: TaskCleanupRetry,
        val prefs: SharedPreferences,
        val slot: String,
        val other: String,
        val raw: String?
    )
    private var pendingCleanup: PendingCleanup? = null

    // Single bounded immutable quarantine. A handle is a process-local version
    // tied to an exact raw slot and code-unit fingerprint. Never expose raw
    // checkpoint content, fingerprint or slot metadata through the UI.
    private data class PendingUnreadable(
        val handleId: String, val prefs: SharedPreferences, val slot: String,
        val raw: String, val fingerprint: String?
    )
    private var pendingUnreadable: PendingUnreadable? = null
    private var uncertainQuarantinePrefs: SharedPreferences? = null
    private var archiveInFlight: PendingUnreadable? = null
    private val recoveryRevision = MutableStateFlow(0L)
    internal val checkpointRecoveryRevision: StateFlow<Long> get() = recoveryRevision

    private fun hasArchiveInFlight(prefs: SharedPreferences): Boolean = archiveInFlight?.prefs === prefs

    private fun activeSlots(entries: Map<String, *>): List<String> =
        listOf(KEY_ACTIVE_TASK, KEY_LOCAL_TASK_V1).filter(entries::containsKey)

    private fun unreadableSlots(entries: Map<String, *>): List<String> = activeSlots(entries).filter { slot ->
        val state = decode(entries[slot] as? String)
        state == null || (slot == KEY_LOCAL_TASK_V1 && !state.modelFree) ||
            (state.isLocalReviewOnly() &&
                (slot != KEY_LOCAL_TASK_V1 || entries.containsKey(KEY_ACTIVE_TASK)))
    }

    private fun hasQuarantine(entries: Map<String, *>): Boolean =
        listOf(KEY_QUARANTINE_RAW, KEY_QUARANTINE_SLOT, KEY_QUARANTINE_HASH, KEY_QUARANTINE_FILE).any(entries::containsKey)

    private fun fingerprint(slot: String, raw: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(slot.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        // Hash exact UTF-16 code units, including unpaired surrogates.
        raw.forEach { ch ->
            digest.update((ch.code ushr 8).toByte())
            digest.update(ch.code.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    @Synchronized
    internal fun unreadableRecovery(context: Context): UnreadableTaskRecovery? = runCatching {
        unreadableRecoveryFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }.getOrElse { UnreadableTaskRecovery(UnreadableTaskKind.UNCERTAIN) }

    @Synchronized
    internal fun unreadableRecoveryFromPreferences(prefs: SharedPreferences): UnreadableTaskRecovery? =
        runCatching {
            if (strictLive != null) return null
            // Existing exact cleanup handles retain their separate explicit UI.
            if (pendingCleanup?.prefs === prefs) return null
            if (hasArchiveInFlight(prefs) || uncertainQuarantinePrefs === prefs || failedSavePreferences === prefs || failedLocalPersistence || uncertainStrictReviewPreferences === prefs) {
                pendingUnreadable = null
                return UnreadableTaskRecovery(UnreadableTaskKind.UNCERTAIN)
            }
            val entries = prefs.all
            val unknown = unreadableSlots(entries)
            if (unknown.isEmpty()) {
                pendingUnreadable = null
                return null
            }
            val slot = unknown.singleOrNull()
            val raw = slot?.let { entries[it] as? String }
            if (slot == null || raw == null || raw.length > MAX_FILE_QUARANTINE_CHARS ||
                activeSlots(entries).size != 1 || hasQuarantine(entries)) {
                pendingUnreadable = null
                return UnreadableTaskRecovery(UnreadableTaskKind.PRESERVE_ONLY)
            }
            val existing = pendingUnreadable?.takeIf {
                it.prefs === prefs && it.slot == slot && it.raw == raw
            }
            val pending = existing ?: PendingUnreadable(
                java.util.UUID.randomUUID().toString(), prefs, slot, raw,
                if (raw.length <= MAX_QUARANTINE_CHARS) fingerprint(slot, raw) else null
            )
            pendingUnreadable = pending
            UnreadableTaskRecovery(UnreadableTaskKind.ISOLATABLE, pending.handleId)
        }.getOrElse {
            pendingUnreadable = null
            UnreadableTaskRecovery(UnreadableTaskKind.UNCERTAIN)
        }

    internal fun quarantineUnreadable(context: Context, handleId: String): TaskQuarantineResult {
        // Caller performs this explicit, potentially blocking storage operation
        // on an IO worker. No large raw-value hash or file write on the UI thread.
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (synchronized(this) {
                    pendingUnreadable?.let { it.prefs === prefs && it.handleId == handleId && it.fingerprint == null } == true
                }) {
                quarantineLargeUnreadableFromPreferences(prefs, handleId, stageArchive = { slot, raw ->
                    LegacyCheckpointArchive.preserve(context.noBackupFilesDir, slot, raw) { directory ->
                        val fd = Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
                        try { Os.fsync(fd) } finally { Os.close(fd) }
                    }
                })
            } else quarantineUnreadableFromPreferences(prefs, handleId)
        } catch (_: Exception) {
            TaskQuarantineResult.UNCERTAIN
        } finally {
            // A replacement Activity may outlive the triggering Activity's IO job.
            synchronized(this) { recoveryRevision.value = recoveryRevision.value + 1 }
        }
    }

    @Synchronized
    internal fun quarantineUnreadableFromPreferences(
        prefs: SharedPreferences, handleId: String,
        commitMove: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): TaskQuarantineResult = runCatching {
        if (strictLive != null) return TaskQuarantineResult.UNCERTAIN
        val pending = pendingUnreadable?.takeIf { it.prefs === prefs && it.handleId == handleId }
            ?: return TaskQuarantineResult.CHANGED
        // Consume version once, including stale/failed confirmations.
        pendingUnreadable = null
        if (hasArchiveInFlight(prefs) || pendingCleanup?.prefs === prefs || failedSavePreferences === prefs ||
            failedLocalPersistence || uncertainStrictReviewPreferences === prefs || uncertainQuarantinePrefs === prefs) return TaskQuarantineResult.UNCERTAIN
        if (pending.fingerprint == null) return TaskQuarantineResult.CHANGED
        val entries = prefs.all
        if (activeSlots(entries) != listOf(pending.slot) || hasQuarantine(entries) ||
            entries[pending.slot] != pending.raw ||
            unreadableSlots(entries) != listOf(pending.slot) ||
            fingerprint(pending.slot, pending.raw) != pending.fingerprint) return TaskQuarantineResult.CHANGED

        // Preserve the exact String and context in the same durable preference
        // transaction that retires the active slot. A failed acknowledgement
        // can mutate the process map; fence all new writes until restart.
        uncertainQuarantinePrefs = prefs
        val acknowledged = commitMove(prefs.edit()
            .putString(KEY_QUARANTINE_RAW, pending.raw)
            .putString(KEY_QUARANTINE_SLOT, pending.slot)
            .putString(KEY_QUARANTINE_HASH, pending.fingerprint)
            .remove(pending.slot)) && prefs.all.let {
            activeSlots(it).isEmpty() &&
                it[KEY_QUARANTINE_RAW] == pending.raw &&
                it[KEY_QUARANTINE_SLOT] == pending.slot &&
                it[KEY_QUARANTINE_HASH] == pending.fingerprint
        }
        if (!acknowledged) return TaskQuarantineResult.UNCERTAIN
        uncertainQuarantinePrefs = null
        TaskQuarantineResult.ISOLATED
    }.getOrDefault(TaskQuarantineResult.UNCERTAIN)


    /**
     * A large legacy checkpoint is never copied into the preference store.
     * Stage and verify a bounded exact private file off the store monitor,
     * while every other active-slot mutation remains fenced. Only a confirmed
     * file may authorize the subsequent small acknowledged retirement.
     */
    internal fun quarantineLargeUnreadableFromPreferences(
        prefs: SharedPreferences, handleId: String,
        stageArchive: (String, String) -> Boolean,
        commitMove: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): TaskQuarantineResult {
        val pending = synchronized(this) {
            if (strictLive != null) return TaskQuarantineResult.UNCERTAIN
            val candidate = pendingUnreadable?.takeIf { it.prefs === prefs && it.handleId == handleId }
                ?: return TaskQuarantineResult.CHANGED
            pendingUnreadable = null
            if (archiveInFlight != null || pendingCleanup?.prefs === prefs ||
                failedSavePreferences === prefs || failedLocalPersistence || uncertainStrictReviewPreferences === prefs || uncertainQuarantinePrefs === prefs) {
                return TaskQuarantineResult.UNCERTAIN
            }
            if (candidate.fingerprint != null || candidate.raw.length <= MAX_QUARANTINE_CHARS ||
                candidate.raw.length > MAX_FILE_QUARANTINE_CHARS) return TaskQuarantineResult.CHANGED
            val entries = runCatching { prefs.all }.getOrElse { return TaskQuarantineResult.UNCERTAIN }
            if (activeSlots(entries) != listOf(candidate.slot) || hasQuarantine(entries) ||
                entries[candidate.slot] != candidate.raw || unreadableSlots(entries) != listOf(candidate.slot)) {
                return TaskQuarantineResult.CHANGED
            }
            archiveInFlight = candidate
            candidate
        }

        return try {
            // No monitor held during file copying, hashing, or read-back.
            if (!stageArchive(pending.slot, pending.raw)) return TaskQuarantineResult.PRESERVATION_FAILED
            val hash = fingerprint(pending.slot, pending.raw)
            synchronized(this) {
                if (strictLive != null || archiveInFlight !== pending || pendingCleanup?.prefs === prefs ||
                    failedSavePreferences === prefs || failedLocalPersistence || uncertainStrictReviewPreferences === prefs || uncertainQuarantinePrefs === prefs) {
                    return TaskQuarantineResult.UNCERTAIN
                }
                val entries = prefs.all
                if (activeSlots(entries) != listOf(pending.slot) || hasQuarantine(entries) ||
                    entries[pending.slot] != pending.raw) return TaskQuarantineResult.CHANGED

                // The exact private file is already synced and verified. Store
                // only its fixed identifier, slot and digest; unknown commit
                // results conservatively fence this process until restart.
                uncertainQuarantinePrefs = prefs
                val acknowledged = commitMove(prefs.edit()
                    .putString(KEY_QUARANTINE_FILE, LegacyCheckpointArchive.FILE_NAME)
                    .putString(KEY_QUARANTINE_SLOT, pending.slot)
                    .putString(KEY_QUARANTINE_HASH, hash)
                    .remove(pending.slot)) && prefs.all.let {
                    activeSlots(it).isEmpty() && !it.containsKey(KEY_QUARANTINE_RAW) &&
                        it[KEY_QUARANTINE_FILE] == LegacyCheckpointArchive.FILE_NAME &&
                        it[KEY_QUARANTINE_SLOT] == pending.slot && it[KEY_QUARANTINE_HASH] == hash
                }
                if (!acknowledged) return TaskQuarantineResult.UNCERTAIN
                uncertainQuarantinePrefs = null
                TaskQuarantineResult.ISOLATED
            }
        } catch (_: Exception) {
            synchronized(this) {
                if (uncertainQuarantinePrefs === prefs) TaskQuarantineResult.UNCERTAIN
                else TaskQuarantineResult.PRESERVATION_FAILED
            }
        } finally {
            synchronized(this) { if (archiveInFlight === pending) archiveInFlight = null }
        }
    }

    @Synchronized
    internal fun cleanupRetry(context: Context): TaskCleanupRetry? = runCatching {
        cleanupRetryFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }.getOrNull()

    @Synchronized
    internal fun cleanupRetryFromPreferences(prefs: SharedPreferences): TaskCleanupRetry? =
        if (strictLive != null) null else pendingCleanup?.takeIf { it.prefs === prefs }?.handle

    @Synchronized
    internal fun retryCleanup(context: Context, handle: TaskCleanupRetry): TaskCleanupResult = runCatching {
        retryCleanupFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), handle)
    }.getOrDefault(TaskCleanupResult.UNCERTAIN)

    @Synchronized
    internal fun retryCleanupFromPreferences(
        prefs: SharedPreferences,
        handle: TaskCleanupRetry,
        commitClear: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): TaskCleanupResult = runCatching {
        if (strictLive != null) return TaskCleanupResult.UNCERTAIN
        val pending = pendingCleanup?.takeIf { it.prefs === prefs && it.handle == handle }
            ?: return TaskCleanupResult.CHANGED
        val entries = prefs.all
        if (entries.containsKey(pending.other) ||
            (entries.containsKey(pending.slot) && entries[pending.slot] != pending.raw)) {
            // The matching current handle observed a different raw snapshot.
            // Permanently revoke its authority (including a later ABA restore)
            // while leaving both Resume modes fenced until acknowledged recovery.
            pendingCleanup = null
            failedSavePreferences = prefs
            return TaskCleanupResult.CHANGED
        }
        // When the failed clear already altered the process map, remove()
        // alone may be a no-op. A fresh non-sensitive marker forces a real
        // preference mutation in the same transaction as slot retirement.
        val ack = java.util.UUID.randomUUID().toString()
        val committed = commitClear(prefs.edit().remove(pending.slot).putString(KEY_CLEANUP_ACK, ack))
        if (!committed || !prefs.all.let {
                !it.containsKey(pending.slot) && !it.containsKey(pending.other) && it[KEY_CLEANUP_ACK] == ack
            }) return TaskCleanupResult.UNCERTAIN
        pendingCleanup = null
        if (failedSavePreferences === prefs) failedSavePreferences = null
        if (uncertainStrictReviewPreferences === prefs) uncertainStrictReviewPreferences = null
        failedLocalPersistence = false
        TaskCleanupResult.CLEARED
    }.getOrDefault(TaskCleanupResult.UNCERTAIN)

    /** Only an acknowledged save is allowed to authorize the next step. */
    @Synchronized
    fun save(context: Context?, state: PersistedTaskState): Boolean {
        if (strictLive != null || state.isLocalReviewOnly()) return false // fresh saveIfEmpty only
        val encoded = encode(state) ?: return false
        if (context == null) {
            inMemoryFallback = encoded
            return true
        }
        return runCatching {
            saveEncoded(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), state.modelFree, encoded, commitSave = { it.commit() })
        }.getOrDefault(false)
    }

    /**
     * Fresh one-shot admission must never replace a saved or uncertain task.
     * Check raw slots and persistence fences under the same monitor as save,
     * retirement and cleanup; load() alone can hide malformed/fenced data or
     * migrate old slots. No editor is created for occupied/uncertain state.
     */
    /** Non-mutating preflight only; final saveIfEmpty remains authoritative. */
    @Synchronized
    internal fun freshLocalLaunchAdmission(context: Context): FreshLocalLaunchAdmission = runCatching {
        freshLocalLaunchAdmissionFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }.getOrDefault(FreshLocalLaunchAdmission.UNKNOWN)

    @Synchronized
    internal fun freshLocalLaunchAdmissionFromPreferences(prefs: SharedPreferences): FreshLocalLaunchAdmission =
        runCatching {
            if (strictLive != null) return FreshLocalLaunchAdmission.OCCUPIED
            if (hasArchiveInFlight(prefs) || pendingCleanup?.prefs === prefs || failedSavePreferences === prefs ||
                failedLocalPersistence || uncertainStrictReviewPreferences === prefs || uncertainQuarantinePrefs === prefs) return FreshLocalLaunchAdmission.UNKNOWN
            val entries = prefs.all
            if (unreadableSlots(entries).isNotEmpty()) return FreshLocalLaunchAdmission.UNKNOWN
            if (activeSlots(entries).isEmpty()) FreshLocalLaunchAdmission.EMPTY else FreshLocalLaunchAdmission.OCCUPIED
        }.getOrDefault(FreshLocalLaunchAdmission.UNKNOWN)

    /** True for a recognized strict marker or a strict persistence fence.
     * Read failure is conservative; never return a hidden goal or checkpoint.
     */
    @Synchronized
    internal fun strictGenericReviewRequired(context: Context): Boolean = runCatching {
        strictGenericReviewRequiredFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }.getOrDefault(true)

    @Synchronized
    internal fun strictGenericReviewRequiredFromPreferences(prefs: SharedPreferences): Boolean = runCatching {
        strictLive != null || uncertainStrictReviewPreferences === prefs || hasArchiveInFlight(prefs) ||
            pendingCleanup?.prefs === prefs || failedSavePreferences === prefs || failedLocalPersistence ||
            uncertainQuarantinePrefs === prefs || prefs.all.let { entries ->
                unreadableSlots(entries).isNotEmpty() ||
                    activeSlots(entries).any { decode(entries[it] as? String)?.isStrictGenericReviewOnly() == true }
            }
    }.getOrDefault(true)

    @Synchronized
    internal fun saveIfEmpty(context: Context, state: PersistedTaskState): EmptyTaskSaveResult =
        runCatching {
            saveIfEmptyToPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), state)
        }.getOrDefault(EmptyTaskSaveResult.UNCERTAIN)

    @Synchronized
    internal fun saveIfEmptyToPreferences(
        prefs: SharedPreferences,
        state: PersistedTaskState,
        commitSave: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): EmptyTaskSaveResult =
        if (strictLive != null) EmptyTaskSaveResult.OCCUPIED else saveIfEmptyCore(prefs, state, commitSave)

    // This private path is used only by ordinary admission with no live owner,
    // or the exact newly reserved strict lease under this same monitor.
    private fun saveIfEmptyCore(
        prefs: SharedPreferences, state: PersistedTaskState,
        commitSave: (SharedPreferences.Editor) -> Boolean
    ): EmptyTaskSaveResult = runCatching {
        if (hasArchiveInFlight(prefs) || pendingCleanup?.prefs === prefs || failedSavePreferences === prefs ||
            failedLocalPersistence || uncertainStrictReviewPreferences === prefs || uncertainQuarantinePrefs === prefs) return EmptyTaskSaveResult.UNCERTAIN
        val entries = prefs.all
        if (unreadableSlots(entries).isNotEmpty()) return EmptyTaskSaveResult.UNREADABLE
        if (entries.containsKey(KEY_ACTIVE_TASK) || entries.containsKey(KEY_LOCAL_TASK_V1))
            return EmptyTaskSaveResult.OCCUPIED
        val encoded = encode(state) ?: return EmptyTaskSaveResult.UNCERTAIN
        val strict = state.isStrictGenericReviewOnly()
        if (strict) uncertainStrictReviewPreferences = prefs
        if (saveEncoded(prefs, state.modelFree, encoded, commitSave, strictFresh = strict)) {
            if (strict && uncertainStrictReviewPreferences === prefs) uncertainStrictReviewPreferences = null
            EmptyTaskSaveResult.SAVED
        } else EmptyTaskSaveResult.UNCERTAIN
    }.getOrDefault(EmptyTaskSaveResult.UNCERTAIN)

    /** Non-mutating ownership check and logical handoff claim in one monitor. */
    @Synchronized
    internal fun claimIfCurrent(context: Context, expected: PersistedTaskState, claim: () -> Unit): Boolean =
        runCatching {
            claimIfCurrentFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), expected, claim)
        }.getOrDefault(false)

    @Synchronized
    internal fun claimIfCurrentFromPreferences(
        prefs: SharedPreferences, expected: PersistedTaskState, claim: () -> Unit
    ): Boolean = strictLive == null && claimCurrentCore(prefs, expected, claim)

    private fun claimCurrentCore(
        prefs: SharedPreferences, expected: PersistedTaskState, claim: () -> Unit
    ): Boolean = runCatching {
            if (hasArchiveInFlight(prefs) || pendingCleanup?.prefs === prefs || failedSavePreferences === prefs ||
                failedLocalPersistence || uncertainStrictReviewPreferences === prefs || uncertainQuarantinePrefs === prefs) return false
            val slot = if (expected.modelFree) KEY_LOCAL_TASK_V1 else KEY_ACTIVE_TASK
            val other = if (expected.modelFree) KEY_ACTIVE_TASK else KEY_LOCAL_TASK_V1
            val entries = prefs.all
            if (entries.containsKey(other)) return false
            val current = decode(entries[slot] as? String) ?: return false
            if (current != expected) return false
            claim()
            true
        }.getOrDefault(false)

    @Synchronized
    internal fun saveToPreferences(
        prefs: SharedPreferences,
        state: PersistedTaskState,
        commitSave: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): Boolean {
        if (strictLive != null || state.isLocalReviewOnly()) return false
        val encoded = encode(state) ?: return false
        return saveEncoded(prefs, state.modelFree, encoded, commitSave)
    }

    // Caller owns this object's monitor. One transaction switches slots.
    private fun saveEncoded(
        prefs: SharedPreferences, modelFree: Boolean, encoded: String,
        commitSave: (SharedPreferences.Editor) -> Boolean,
        strictFresh: Boolean = false
    ): Boolean {
        // Reject before reading old slots, issuing an editor, or changing any
        // cleanup/persistence fence. The earlier acknowledged raw stays intact.
        if (encoded.length > MAX_CHECKPOINT_ENCODED_CHARS) return false
        val slot = if (modelFree) KEY_LOCAL_TASK_V1 else KEY_ACTIVE_TASK
        val other = if (modelFree) KEY_ACTIVE_TASK else KEY_LOCAL_TASK_V1
        if (hasArchiveInFlight(prefs) || (uncertainStrictReviewPreferences === prefs && !strictFresh)) return false
        val rawEntries = runCatching { prefs.all }.getOrNull() ?: return false
        if (uncertainQuarantinePrefs === prefs || unreadableSlots(rawEntries).isNotEmpty()) return false
        // A one-shot explicit launch record cannot be replaced by a new
        // ordinary or local task. Only exact retirement/dismissal can clear it.
        if (decode(rawEntries[KEY_LOCAL_TASK_V1] as? String)?.isLocalReviewOnly() == true) return false
        pendingUnreadable = null
        val before = rawEntries.filterKeys { it == slot || it == other }
        // A failed write may mutate either slot in the process map. Invalidate
        // the previous retry token before attempting a replacement, and fence
        // both modes until an acknowledged save or explicit cleanup.
        val previousCleanup = pendingCleanup?.takeIf { it.prefs === prefs }
        val wasFenced = failedSavePreferences === prefs || previousCleanup != null
        val priorRecognized = !wasFenced || (previousCleanup != null &&
            !before.containsKey(previousCleanup.other) &&
            (!before.containsKey(previousCleanup.slot) || before[previousCleanup.slot] == previousCleanup.raw))
        failedSavePreferences = prefs
        if (previousCleanup != null) pendingCleanup = null
        if (modelFree) failedLocalPersistence = true
        val acknowledged = runCatching {
            val editor = prefs.edit().remove(KEY_CLEANUP_ACK)
                .remove(other).putString(slot, encoded)
            commitSave(editor) && prefs.all.let { entries ->
                entries[slot] == encoded && !entries.containsKey(other)
            }
        }.getOrDefault(false)
        if (acknowledged) {
            failedSavePreferences = null
            failedLocalPersistence = false
            return true
        }
        // Only a known result of this failed write is eligible for explicit
        // discard: the exact attempted value, or the unchanged prior snapshot.
        // A foreign/malformed mutation remains fenced without deletion authority.
        val after = runCatching { prefs.all.filterKeys { it == slot || it == other } }.getOrNull()
        if (after != null && (after == mapOf(slot to encoded) || (priorRecognized && after == before))) {
            val entry = after.entries.singleOrNull()
            val raw = entry?.value as? String
            if (after.isEmpty() || (raw != null && decode(raw) != null && after.size == 1)) {
                val cleanupSlot = entry?.key ?: slot
                val cleanupOther = if (cleanupSlot == slot) other else slot
                pendingCleanup = PendingCleanup(
                    TaskCleanupRetry(java.util.UUID.randomUUID().toString()),
                    prefs, cleanupSlot, cleanupOther, raw
                )
            }
        }
        return false
    }

    private fun validProvenance(state: PersistedTaskState): Boolean = when (state.routeProvenance) {
        TaskRouteProvenance.LEGACY ->
            // Old ordinary checkpoints may contain the new reserved text as
            // user-authored data. Preserve their readable/dismissible state.
            // Local model-free records must still reject a stripped strict marker.
            state.goal != EXPLICIT_APP_LAUNCH_REVIEW_GOAL && (!state.modelFree ||
                (state.goal != STRICT_GENERIC_REVIEW_GOAL && state.workingMemory.goal != STRICT_GENERIC_REVIEW_GOAL))
        TaskRouteProvenance.EXPLICIT_APP_LAUNCH_REVIEW_ONLY ->
            !state.checkpointId.isNullOrBlank() && state.checkpointId.length <= 128 &&
                emptyReviewShape(state, EXPLICIT_APP_LAUNCH_REVIEW_GOAL)
        TaskRouteProvenance.STRICT_GENERIC_REVIEW_ONLY ->
            state.checkpointId?.let { id ->
                runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false)
            } == true && emptyReviewShape(state, STRICT_GENERIC_REVIEW_GOAL)
    }

    private fun emptyReviewShape(state: PersistedTaskState, sentinel: String): Boolean =
        state.modelFree && state.goal == sentinel && state.workingMemory.goal == sentinel &&
            state.workingMemory.maxSteps == 1 && state.workingMemory.planSteps.isEmpty() &&
            state.workingMemory.scratchpad.isEmpty() && state.stepHistory.isEmpty()

    private fun encode(state: PersistedTaskState): String? =
        state.takeIf(::validProvenance)?.let {
            // Serialize a fresh empty memory for the strict marker even if caller-owned mutable memory changes.
            val snapshot = if (it.isStrictGenericReviewOnly()) it.copy(
                workingMemory = AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL, maxSteps = 1),
                stepHistory = emptyList()
            ) else it
            runCatching { json.encodeToString(snapshot) }.getOrNull()
        }
            ?.takeIf { it.length <= MAX_CHECKPOINT_ENCODED_CHARS }

    private fun decode(raw: String?): PersistedTaskState? =
        raw?.takeIf { it.length <= MAX_CHECKPOINT_ENCODED_CHARS }
            ?.let { runCatching { json.decodeFromString<PersistedTaskState>(it) }.getOrNull() }
            ?.takeIf(::validProvenance)
            // Only the exact canonical strict marker is admissible. Legacy and
            // explicit routes retain their established lenient decode behavior.
            ?.takeIf { !it.isStrictGenericReviewOnly() || encode(it) == raw }

    @Synchronized
    fun load(context: Context?): PersistedTaskState? {
        if (context == null) return decode(inMemoryFallback)
        return runCatching {
            loadFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
        }.getOrNull()
    }

    @Synchronized
    internal fun loadFromPreferences(
        prefs: SharedPreferences,
        commitMigration: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): PersistedTaskState? {
        return runCatching {
            // No migration or dismissal handle while a strict worker owns
            // the store, including the drain interval after exact retirement.
            if (strictLive != null) return null
            // A failed terminal removal is a cleanup-only state, including
            // when the affected checkpoint was in the ordinary slot.
            if (hasArchiveInFlight(prefs) || pendingCleanup?.prefs === prefs || failedSavePreferences === prefs ||
                uncertainQuarantinePrefs === prefs || uncertainStrictReviewPreferences === prefs) return null
            // Read an atomic snapshot, rather than two independently timed reads.
            val entries = prefs.all
            // Never migrate/retire an unknown raw slot as a side effect of read.
            if (unreadableSlots(entries).isNotEmpty()) return null
            val legacyRaw = entries[KEY_ACTIVE_TASK] as? String
            val localRaw = entries[KEY_LOCAL_TASK_V1] as? String
            if (entries.containsKey(KEY_ACTIVE_TASK)) {
                val legacy = decode(legacyRaw) ?: return null
                if (legacy.modelFree) {
                    // An earlier development build may have used the legacy key
                    // for local-only checkpoints. Migrate without exposing a
                    // transient dual-slot state. Do not resume on failed migration.
                    failedLocalPersistence = true
                    val migrated = commitMigration(prefs.edit()
                        .remove(KEY_ACTIVE_TASK)
                        .putString(KEY_LOCAL_TASK_V1, legacyRaw))
                    if (!migrated) return null
                    failedLocalPersistence = false
                    return legacy
                }
                // An older build may have saved an ordinary checkpoint while
                // unaware of our slot. It owns the current state; retire the
                // dormant local-only checkpoint so it cannot later resurrect.
                if (entries.containsKey(KEY_LOCAL_TASK_V1)) {
                    if (!prefs.edit().remove(KEY_LOCAL_TASK_V1).commit()) return null
                    failedLocalPersistence = false
                }
                return legacy
            }
            if (localRaw != null && failedLocalPersistence) return null
            // A legacy build cannot retire this versioned slot after an old
            // task is both saved and cleared. Such a data-preserving downgrade
            // is not a supported recovery path; only explicit offline Resume
            // may consume a local checkpoint after returning to this build.
            decode(localRaw)?.takeIf { it.modelFree }
        }.getOrNull()
    }

    /**
     * Terminal retirement is not Resume admission. The running task already
     * owns the last acknowledged checkpoint, and may clear that exact raw slot
     * even if Resume reads are fenced. Never migrate or clear another slot.
     */
    @Synchronized
    internal fun retireIfCurrent(context: Context?, expected: PersistedTaskState): Boolean {
        if (context == null) return clearIfCurrent(context, expected)
        return runCatching {
            retireFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), expected)
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun retireFromPreferences(
        prefs: SharedPreferences,
        expected: PersistedTaskState,
        commitClear: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): Boolean = strictLive == null && retireCurrentCore(prefs, expected, commitClear)

    private fun retireCurrentCore(
        prefs: SharedPreferences, expected: PersistedTaskState,
        commitClear: (SharedPreferences.Editor) -> Boolean
    ): Boolean = runCatching {
        val slot = if (expected.modelFree) KEY_LOCAL_TASK_V1 else KEY_ACTIVE_TASK
        val other = if (expected.modelFree) KEY_ACTIVE_TASK else KEY_LOCAL_TASK_V1
        if (hasArchiveInFlight(prefs) || uncertainQuarantinePrefs === prefs) return false
        val entries = prefs.all
        if (entries.containsKey(other)) return false
        val raw = entries[slot] as? String ?: return false
        val current = decode(raw) ?: return false
        if (!expected.isSameCheckpoint(current) || expected.goal != current.goal ||
            expected.modelFree != current.modelFree) return false
        // Record cleanup authority only after validating the exact currently
        // stored token, before an editor can mutate its in-memory map.
        pendingCleanup = PendingCleanup(TaskCleanupRetry(java.util.UUID.randomUUID().toString()), prefs, slot, other, raw)
        if (expected.isStrictGenericReviewOnly()) uncertainStrictReviewPreferences = prefs
        if (expected.modelFree) failedLocalPersistence = true
        val acknowledged = commitClear(prefs.edit().remove(slot).remove(KEY_CLEANUP_ACK)) &&
            prefs.all.let { !it.containsKey(slot) && !it.containsKey(other) }
        if (acknowledged) {
            pendingCleanup = null
            if (failedSavePreferences === prefs) failedSavePreferences = null
            if (expected.isStrictGenericReviewOnly() && uncertainStrictReviewPreferences === prefs) uncertainStrictReviewPreferences = null
            failedLocalPersistence = false
        }
        acknowledged
    }.getOrDefault(false)

    /**
     * Exact process lease for a STRICT_GENERIC_REVIEW_ONLY marker. Reserve
     * BEFORE durable save (including reentrant observers during commit).
     * No lock/lease release clears a checkpoint. Existing uncertainty/recovery
     * logic remains authoritative when acknowledgement fails.
     */
    @Synchronized
    internal fun beginStrictClickCheckpoint(context: Context, marker: PersistedTaskState): StrictClickCheckpointLease? =
        runCatching {
            beginStrictClickCheckpointFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), marker)
        }.getOrNull()

    @Synchronized
    internal fun beginStrictClickCheckpointFromPreferences(
        prefs: SharedPreferences, marker: PersistedTaskState,
        commitSave: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): StrictClickCheckpointLease? {
        if (strictLive != null || archiveInFlight != null || !marker.isStrictGenericReviewOnly() ||
            !marker.modelFree || !validProvenance(marker)) return null
        val token = StrictClickCheckpointLease()
        val live = StrictLiveCheckpoint(token, prefs, marker, Thread.currentThread())
        strictLive = live
        if (saveIfEmptyCore(prefs, marker, commitSave) != EmptyTaskSaveResult.SAVED) {
            // Exact failed-save fences, not this transient lease, now govern
            // any possible durable/raw uncertain state.
            if (strictLive === live) strictLive = null
            return null
        }
        live.acknowledged = true
        return token
    }

    /**
     * No ordinary claim can use a copied marker while this lease lives.
     * A failed equality/read/claim permanently revokes it; restoring raw
     * bytes later cannot reanimate a previously lost authority.
     */
    @Synchronized
    internal fun claimStrictClickCheckpoint(token: StrictClickCheckpointLease, claim: () -> Unit): Boolean {
        val live = strictLive?.takeIf {
            it.token === token && it.worker === Thread.currentThread() && it.acknowledged &&
                !it.revoked && !it.retirementAttempted && !it.claiming
        } ?: return false
        live.claiming = true
        return try {
            claimCurrentCore(live.prefs, live.marker, claim).also { if (!it) live.revoked = true }
        } finally {
            live.claiming = false
        }
    }

    /** Exact retirement attempt only once; the lease remains through drain. */
    @Synchronized
    internal fun retireStrictClickCheckpoint(
        token: StrictClickCheckpointLease,
        commitClear: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): Boolean {
        val live = strictLive?.takeIf {
            it.token === token && it.worker === Thread.currentThread() && it.acknowledged &&
                !it.revoked && !it.retirementAttempted && !it.claiming
        } ?: return false
        live.retirementAttempted = true
        live.retiring = true
        return try { retireCurrentCore(live.prefs, live.marker, commitClear) }
        finally { live.retiring = false }
    }

    /**
     * Only the exact originating worker after its synchronous work and native
     * drain may release. Never clears, rewrites or acknowledges disk state;
     * a stale/reentrant/foreign lease cannot release a newer worker.
     * The coordinating engine's finally must own this call.
     */
    @Synchronized
    internal fun releaseStrictClickCheckpointAfterDrain(token: StrictClickCheckpointLease): Boolean {
        val live = strictLive?.takeIf {
            it.token === token && it.worker === Thread.currentThread() && it.acknowledged && !it.claiming && !it.retiring
        } ?: return false
        if (strictLive !== live) return false
        strictLive = null
        return true
    }

    /** Only remove the checkpoint the caller owns, not an intervening save. */
    @Synchronized
    fun clearIfCurrent(context: Context?, expected: PersistedTaskState): Boolean {
        if (!expected.isSameCheckpoint(load(context))) return false
        if (context == null) return clearStorage(context)
        return retireIfCurrent(context, expected)
    }

    @Synchronized
    fun clear(context: Context?) {
        clearStorage(context)
    }

    private fun clearStorage(context: Context?): Boolean {
        if (strictLive != null) return false
        if (context == null) {
            inMemoryFallback = null
            return true
        }
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (hasArchiveInFlight(prefs) || uncertainQuarantinePrefs === prefs ||
                uncertainStrictReviewPreferences === prefs || unreadableSlots(prefs.all).isNotEmpty()) return false
            if (decode(prefs.all[KEY_LOCAL_TASK_V1] as? String)?.isLocalReviewOnly() == true) return false
            pendingUnreadable = null
            prefs.edit()
                .remove(KEY_ACTIVE_TASK)
                .remove(KEY_LOCAL_TASK_V1)
                .remove(KEY_CLEANUP_ACK)
                .commit().also { if (it) {
                    if (pendingCleanup?.prefs === prefs) pendingCleanup = null
                    if (failedSavePreferences === prefs) failedSavePreferences = null
                    failedLocalPersistence = false
                } }
        }.getOrDefault(false)
    }
}
