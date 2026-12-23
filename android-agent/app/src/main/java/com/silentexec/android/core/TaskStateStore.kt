package com.silentexec.android.core

import android.content.Context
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
        if (checkpointId != null) checkpointId == other?.checkpointId else this == other
}

/**
 * Resumable Task Persistence (inspired by ForrestGump618/mobile-agent MIT).
 * Persists the active task's goal, planSteps, scratchpad, and stepHistory to SharedPreferences/JSON
 * after each step so interrupted tasks can be resumed with one tap.
 */
object TaskStateStore {

    private const val PREFS_NAME = "silentexec_task_state"
    private const val KEY_ACTIVE_TASK = "active_task_json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var inMemoryFallback: String? = null

    @Synchronized
    fun save(context: Context?, state: PersistedTaskState) {
        val encoded = runCatching { json.encodeToString(state) }.getOrNull() ?: return
        inMemoryFallback = encoded
        if (context != null) {
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ACTIVE_TASK, encoded)
                    .apply()
            }
        }
    }

    @Synchronized
    fun load(context: Context?): PersistedTaskState? {
        val raw = if (context != null) {
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(KEY_ACTIVE_TASK, null)
            }.getOrNull() ?: inMemoryFallback
        } else {
            inMemoryFallback
        } ?: return null

        return runCatching { json.decodeFromString<PersistedTaskState>(raw) }.getOrNull()
    }

    /** Only remove the checkpoint the caller owns, not an intervening save. */
    @Synchronized
    fun clearIfCurrent(context: Context?, expected: PersistedTaskState): Boolean {
        if (!expected.isSameCheckpoint(load(context))) return false
        clear(context)
        return true
    }

    @Synchronized
    fun clear(context: Context?) {
        inMemoryFallback = null
        if (context != null) {
            runCatching {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_ACTIVE_TASK)
                    .apply()
            }
        }
    }
}
