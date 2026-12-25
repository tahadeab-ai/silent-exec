package com.silentexec.android.core

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class SettingsLaunchPhase { PREPARED, UNCERTAIN, VERIFIED }

@Serializable
data class PersistedTaskState(
    val goal: String,
    val workingMemory: AgentWorkingMemory,
    val stepHistory: List<String> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val checkpointId: String? = null,
    val modelFree: Boolean = false,
    val settingsLaunchPhase: SettingsLaunchPhase? = null
) {
    fun isSameCheckpoint(other: PersistedTaskState?): Boolean =
        if (checkpointId != null) other != null && checkpointId == other.checkpointId &&
            modelFree == other.modelFree && settingsLaunchPhase == other.settingsLaunchPhase &&
            (settingsLaunchPhase == null || goal == other.goal) else this == other
}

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

    /**
     * Phase-bound Settings launch transaction in the existing Resume slot.
     * Unlike terminal retirement, a transition requires an admitted Resume
     * read and the exact current phase; a fenced or intervening slot cannot
     * authorize dispatch. Every phase uses the ordinary acknowledged save.
     */
    @Synchronized
    internal fun saveSettingsLaunch(
        context: Context?,
        state: PersistedTaskState,
        expected: PersistedTaskState? = null
    ): Boolean {
        if (context == null) {
            if (!settingsLaunchTransitionAllowed(expected, state)) return false
            if (expected != null && !expected.isSameCheckpoint(load(null))) return false
            return save(null, state)
        }
        return runCatching {
            saveSettingsLaunchToPreferences(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), state, expected)
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun saveSettingsLaunchToPreferences(
        prefs: SharedPreferences,
        state: PersistedTaskState,
        expected: PersistedTaskState?,
        commitSave: (SharedPreferences.Editor) -> Boolean = { it.commit() }
    ): Boolean {
        if (!settingsLaunchTransitionAllowed(expected, state)) return false
        if (expected != null) {
            if (failedLocalPersistence) return false
            val entries = runCatching { prefs.all }.getOrNull() ?: return false
            if (entries.containsKey(KEY_ACTIVE_TASK)) return false
            val current = decode(entries[KEY_LOCAL_TASK_V1] as? String) ?: return false
            if (!expected.isSameCheckpoint(current) || expected.goal != current.goal || !current.modelFree) return false
        }
        val encoded = runCatching { json.encodeToString(state) }.getOrNull() ?: return false
        return saveEncoded(prefs, true, encoded, commitSave)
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
            val editor = prefs.edit()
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
            if (acknowledged) failedLocalPersistence = false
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
        val current = decode(entries[slot] as? String) ?: return false
        if (!expected.isSameCheckpoint(current) || expected.goal != current.goal ||
            expected.modelFree != current.modelFree) return false
        if (expected.modelFree) failedLocalPersistence = true
        val acknowledged = commitClear(prefs.edit().remove(slot)) &&
            prefs.all.let { !it.containsKey(slot) && !it.containsKey(other) }
        if (acknowledged) failedLocalPersistence = false
        acknowledged
    }.getOrDefault(false)

    /** Only remove the checkpoint the caller owns, not an intervening save. */
    @Synchronized
    fun clearIfCurrent(context: Context?, expected: PersistedTaskState): Boolean {
        if (!expected.isSameCheckpoint(load(context))) return false
        return clearStorage(context)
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
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ACTIVE_TASK)
                .remove(KEY_LOCAL_TASK_V1)
                .commit().also { if (it) failedLocalPersistence = false }
        }.getOrDefault(false)
    }
}

/** Caller still must authenticate the Settings route and foreground proof. */
internal fun settingsLaunchTransitionAllowed(expected: PersistedTaskState?, next: PersistedTaskState): Boolean {
    if (!next.modelFree || next.checkpointId.isNullOrBlank() || next.settingsLaunchPhase == null) return false
    if (expected == null) return next.settingsLaunchPhase == SettingsLaunchPhase.PREPARED
    if (!expected.modelFree || expected.goal != next.goal ||
        (expected.checkpointId != null && expected.checkpointId != next.checkpointId)) return false
    return when (next.settingsLaunchPhase) {
        SettingsLaunchPhase.PREPARED -> false
        SettingsLaunchPhase.UNCERTAIN -> expected.settingsLaunchPhase == SettingsLaunchPhase.PREPARED
        // PREPARED/legacy unknown may already be visible without a dispatch.
        // The orchestrator must independently observe the exact active package.
        SettingsLaunchPhase.VERIFIED -> expected.settingsLaunchPhase != SettingsLaunchPhase.VERIFIED
    }
}
