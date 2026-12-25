package com.silentexec.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PersistedTaskState(
    val goal: String,
    val workingMemory: AgentWorkingMemory,
    val stepHistory: List<String> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val checkpointId: String? = null,
    val modelFree: Boolean = false
) {
    fun isSameCheckpoint(other: PersistedTaskState?): Boolean =
        if (checkpointId != null) other != null && checkpointId == other.checkpointId && modelFree == other.modelFree else this == other
}

internal data class TaskCleanupRetry(val id: String)
internal enum class TaskCleanupResult { CLEARED, UNCERTAIN, CHANGED }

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

    // A cleanup retry has no goal/plan fields exposed to the UI or planner.
    // Keep the exact previously admitted raw value only in this process and
    // bind the opaque handle to one preference store and slot.
    private data class PendingCleanup(
        val handle: TaskCleanupRetry,
        val prefs: SharedPreferences,
        val slot: String,
        val other: String,
        val raw: String
    )
    private var pendingCleanup: PendingCleanup? = null

    @Synchronized
    internal fun cleanupRetry(context: Context): TaskCleanupRetry? = runCatching {
        cleanupRetryFromPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }.getOrNull()

    @Synchronized
    internal fun cleanupRetryFromPreferences(prefs: SharedPreferences): TaskCleanupRetry? =
        pendingCleanup?.takeIf { it.prefs === prefs }?.handle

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
        val pending = pendingCleanup?.takeIf { it.prefs === prefs && it.handle == handle }
            ?: return TaskCleanupResult.CHANGED
        val entries = prefs.all
        if (entries.containsKey(pending.other) ||
            (entries.containsKey(pending.slot) && entries[pending.slot] != pending.raw)) {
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
        failedLocalPersistence = false
        TaskCleanupResult.CLEARED
    }.getOrDefault(TaskCleanupResult.UNCERTAIN)

    /** Only an acknowledged save is allowed to authorize the next step. */
    @Synchronized
    fun save(context: Context?, state: PersistedTaskState): Boolean {
        val encoded = runCatching { json.encodeToString(state) }.getOrNull() ?: return false
        if (context == null) {
            inMemoryFallback = encoded
            return true
        }
        return runCatching {
            saveEncoded(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), state.modelFree, encoded) { it.commit() }
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun saveToPreferences(
        prefs: SharedPreferences,
        state: PersistedTaskState,
        commitSave: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): Boolean {
        val encoded = runCatching { json.encodeToString(state) }.getOrNull() ?: return false
        return saveEncoded(prefs, state.modelFree, encoded, commitSave)
    }

    // Caller owns this object's monitor. One transaction switches slots.
    private fun saveEncoded(
        prefs: SharedPreferences, modelFree: Boolean, encoded: String,
        commitSave: (SharedPreferences.Editor) -> Boolean
    ): Boolean {
        // A failed save may update the process map even if disk I/O fails or
        // throws. Fence the local slot before the transaction.
        if (modelFree) failedLocalPersistence = true
        return runCatching {
            val editor = prefs.edit().remove(KEY_CLEANUP_ACK)
            if (modelFree) {
                editor.remove(KEY_ACTIVE_TASK).putString(KEY_LOCAL_TASK_V1, encoded)
            } else {
                editor.remove(KEY_LOCAL_TASK_V1).putString(KEY_ACTIVE_TASK, encoded)
            }
            val slot = if (modelFree) KEY_LOCAL_TASK_V1 else KEY_ACTIVE_TASK
            val other = if (modelFree) KEY_ACTIVE_TASK else KEY_LOCAL_TASK_V1
            val acknowledged = commitSave(editor) && prefs.all.let { entries ->
                entries[slot] == encoded && !entries.containsKey(other)
            }
            if (acknowledged) {
                if (pendingCleanup?.prefs === prefs) pendingCleanup = null
                failedLocalPersistence = false
            }
            acknowledged
        }.getOrDefault(false)
    }

    private fun decode(raw: String?): PersistedTaskState? =
        raw?.let { runCatching { json.decodeFromString<PersistedTaskState>(it) }.getOrNull() }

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
            // A failed terminal removal is a cleanup-only state, including
            // when the affected checkpoint was in the ordinary slot.
            if (pendingCleanup?.prefs === prefs) return null
            // Read an atomic snapshot, rather than two independently timed reads.
            val entries = prefs.all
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
    ): Boolean = runCatching {
        val slot = if (expected.modelFree) KEY_LOCAL_TASK_V1 else KEY_ACTIVE_TASK
        val other = if (expected.modelFree) KEY_ACTIVE_TASK else KEY_LOCAL_TASK_V1
        val entries = prefs.all
        if (entries.containsKey(other)) return false
        val raw = entries[slot] as? String ?: return false
        val current = decode(raw) ?: return false
        if (!expected.isSameCheckpoint(current) || expected.goal != current.goal ||
            expected.modelFree != current.modelFree) return false
        // Record cleanup authority only after validating the exact currently
        // stored token, before an editor can mutate its in-memory map.
        pendingCleanup = PendingCleanup(TaskCleanupRetry(java.util.UUID.randomUUID().toString()), prefs, slot, other, raw)
        if (expected.modelFree) failedLocalPersistence = true
        val acknowledged = commitClear(prefs.edit().remove(slot).remove(KEY_CLEANUP_ACK)) &&
            prefs.all.let { !it.containsKey(slot) && !it.containsKey(other) }
        if (acknowledged) {
            pendingCleanup = null
            failedLocalPersistence = false
        }
        acknowledged
    }.getOrDefault(false)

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
        if (context == null) {
            inMemoryFallback = null
            return true
        }
        return runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .remove(KEY_ACTIVE_TASK)
                .remove(KEY_LOCAL_TASK_V1)
                .remove(KEY_CLEANUP_ACK)
                .commit().also { if (it) {
                    if (pendingCleanup?.prefs === prefs) pendingCleanup = null
                    failedLocalPersistence = false
                } }
        }.getOrDefault(false)
    }
}
