package com.silentexec.android.core

import android.content.SharedPreferences
import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.exec.WhatsAppSearchPlanner
import com.silentexec.android.exec.YouTubeSearchHarness
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class StrictGenericReviewCheckpointTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val local = "active_model_free_task_v1_json"
    private val ordinary = "active_task_json"

    // Model the relevant SharedPreferences process-map/acknowledgement split.
    private class MemoryPrefs {
        val values = linkedMapOf<String, Any>()
        var edits = 0
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getAll" -> LinkedHashMap(values)
                "edit" -> {
                    edits++
                    val changes = linkedMapOf<String, String?>()
                    Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java)
                    ) { editor, op, args ->
                        when (op.name) {
                            "putString" -> { changes[args!![0] as String] = args[1] as String?; editor }
                            "remove" -> { changes[args!![0] as String] = null; editor }
                            "commit" -> {
                                changes.forEach { (key, value) ->
                                    if (value == null) values.remove(key) else values[key] = value
                                }
                                true
                            }
                            else -> error("Unexpected editor method")
                        }
                    } as SharedPreferences.Editor
                }
                else -> error("Unexpected preference method")
            }
        } as SharedPreferences
    }

    // Code38 had the same persisted fields except routeProvenance; its JSON
    // ignores unknown keys, but local modelFree resume requires typed grammar.
    @Serializable
    private data class Code38Task(
        val goal: String, val workingMemory: AgentWorkingMemory,
        val stepHistory: List<String> = emptyList(), val updatedAtMs: Long,
        val checkpointId: String? = null, val modelFree: Boolean = false
    )

    @Serializable
    private enum class PreviousProvenance { LEGACY, EXPLICIT_APP_LAUNCH_REVIEW_ONLY }

    @Serializable
    private data class PreviousTask(val routeProvenance: PreviousProvenance = PreviousProvenance.LEGACY)

    private fun ordinaryTask() = PersistedTaskState("ordinary synthetic task", AgentWorkingMemory("ordinary synthetic task"))

    @Test fun strictMarkerUsesOnlyLocalSlotAndDowngradeGrammarCannotReplay() {
        val backing = MemoryPrefs()
        val state = strictGenericReviewCheckpoint()
        assertTrue(state.isStrictGenericReviewOnly())
        assertTrue(state.isLocalReviewOnly())
        assertFalse(state.isExplicitAppLaunchReviewOnly())
        assertFalse(TaskStateStore.saveToPreferences(backing.prefs, state))
        assertFalse(TaskStateStore.save(null, state))
        assertEquals(0, backing.edits)
        assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, state))
        try {
            assertEquals(setOf(local), backing.values.keys)
            val raw = backing.values.getValue(local) as String
            assertEquals(state, json.decodeFromString<PersistedTaskState>(raw))
            assertEquals(STRICT_GENERIC_REVIEW_GOAL, state.goal)
            assertEquals(AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL, 1), state.workingMemory)
            val old = json.decodeFromString<Code38Task>(raw)
            assertTrue(old.modelFree)
            assertEquals(STRICT_GENERIC_REVIEW_GOAL, old.goal)
            assertNull(FastIntentRouter.select(old.goal, enabled = true, resumed = false))
            assertNull(WhatsAppSearchPlanner.parse(old.goal, enabled = true, resumed = false))
            assertNull(WhatsAppSearchPlanner.parseLegacySingleLiteral(old.goal))
            assertNull(YouTubeSearchHarness.parseTask(old.goal, enabled = true, resumed = false))
            // A provenance-aware older reader does not recognize the new enum.
            assertTrue(runCatching { json.decodeFromString<PreviousTask>(raw) }.isFailure)
            assertEquals(state, TaskStateStore.loadFromPreferences(backing.prefs))
            assertTrue(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
            val edits = backing.edits
            assertFalse(TaskStateStore.saveToPreferences(backing.prefs, ordinaryTask()))
            assertFalse(TaskStateStore.saveToPreferences(backing.prefs, ordinaryTask().copy(modelFree = true)))
            assertEquals(EmptyTaskSaveResult.OCCUPIED, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, ordinaryTask()))
            assertEquals(edits, backing.edits)
            assertEquals(raw, backing.values[local])
        } finally {
            assertTrue(TaskStateStore.retireFromPreferences(backing.prefs, state))
        }
        assertFalse(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
    }

    @Test fun malformedOrRawContentIsNeverWrittenAndCannotLoadFromWrongSlot() {
        val state = strictGenericReviewCheckpoint()
        val secret = "synthetic-private-target-and-typed-payload"
        val bad = listOf(
            state.copy(goal = secret),
            state.copy(workingMemory = AgentWorkingMemory(secret, 1)),
            state.copy(workingMemory = AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL, 2)),
            state.copy(workingMemory = AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL, 1,
                scratchpad = linkedMapOf("typed" to secret))),
            state.copy(workingMemory = AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL, 1,
                planSteps = mutableListOf(WorkingPlanStep("1", secret)))),
            state.copy(stepHistory = listOf(secret)),
            state.copy(modelFree = false),
            state.copy(checkpointId = "1-1-1-1-1"),
            state.copy(checkpointId = null),
            state.copy(routeProvenance = TaskRouteProvenance.LEGACY)
        )
        for (invalid in bad) {
            val backing = MemoryPrefs()
            assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, invalid))
            assertEquals(0, backing.edits)
            assertTrue(backing.values.isEmpty())
            backing.values[local] = json.encodeToString(invalid)
            // The mode mismatch, malformed reserved shape or legacy sentinel must fail.
            assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
            assertEquals(FreshLocalLaunchAdmission.UNKNOWN, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(backing.prefs))
            assertTrue(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
        }
        val backing = MemoryPrefs()
        backing.values[ordinary] = json.encodeToString(state)
        assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
        assertEquals(0, backing.edits)
        backing.values[local] = json.encodeToString(state)
        assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
        assertEquals(0, backing.edits)
    }

    @Test fun alteredOrNoncanonicalStrictRawIsUnreadableAndNeverClaimedOrRetired() {
        val state = strictGenericReviewCheckpoint()
        val canonical = json.encodeToString(state)
        for (raw in listOf(
            canonical.dropLast(1) + ",\"unknown\":\"synthetic-private-payload\"}",
            " " + canonical,
            canonical.replace(",\"modelFree\":true", ",\"modelFree\": true")
        )) {
            assertNotEquals(canonical, raw)
            val backing = MemoryPrefs()
            backing.values[local] = raw
            assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
            assertEquals(FreshLocalLaunchAdmission.UNKNOWN, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(backing.prefs))
            assertTrue(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
            var claims = 0
            assertFalse(TaskStateStore.claimIfCurrentFromPreferences(backing.prefs, state) { claims++ })
            assertEquals(0, claims)
            assertFalse(TaskStateStore.retireFromPreferences(backing.prefs, state))
            assertFalse(TaskStateStore.saveToPreferences(backing.prefs, ordinaryTask()))
            assertEquals(EmptyTaskSaveResult.UNREADABLE, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, ordinaryTask()))
            assertEquals(0, backing.edits)
            assertEquals(raw, backing.values[local])
        }
    }

    @Test fun ordinaryLegacySentinelTextRemainsReadableWithoutBecomingAStrictMarker() {
        val combinations = listOf(
            PersistedTaskState(STRICT_GENERIC_REVIEW_GOAL, AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL)),
            PersistedTaskState("ordinary synthetic task", AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL))
        )
        for (legacy in combinations) {
            val backing = MemoryPrefs()
            assertFalse(legacy.modelFree)
            assertFalse(legacy.isLocalReviewOnly())
            assertTrue(TaskStateStore.saveToPreferences(backing.prefs, legacy))
            assertEquals(setOf(ordinary), backing.values.keys)
            assertEquals(legacy, TaskStateStore.loadFromPreferences(backing.prefs))
            assertFalse(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
            assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(backing.prefs))
            assertTrue(TaskStateStore.retireFromPreferences(backing.prefs, legacy))
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(backing.prefs))
            assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, legacy))
            assertEquals(legacy, TaskStateStore.loadFromPreferences(backing.prefs))
            assertTrue(TaskStateStore.retireFromPreferences(backing.prefs, legacy))
        }
        // Changing provenance only cannot turn the local strict sentinel into
        // an ordinary/resumable record. No migration, claim or retirement.
        val stripped = strictGenericReviewCheckpoint().copy(routeProvenance = TaskRouteProvenance.LEGACY)
        val backing = MemoryPrefs()
        backing.values[local] = json.encodeToString(stripped)
        assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
        assertTrue(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
        assertEquals(FreshLocalLaunchAdmission.UNKNOWN, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(backing.prefs))
        var claims = 0
        assertFalse(TaskStateStore.claimIfCurrentFromPreferences(backing.prefs, stripped) { claims++ })
        assertEquals(0, claims)
        assertFalse(TaskStateStore.retireFromPreferences(backing.prefs, stripped))
        assertEquals(0, backing.edits)
    }

    @Test fun exactFullStateOwnershipRejectsSameIdChangedRecord() {
        val backing = MemoryPrefs()
        val state = strictGenericReviewCheckpoint()
        assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, state))
        val changed = state.copy(updatedAtMs = state.updatedAtMs + 1)
        try {
            var claims = 0
            assertFalse(state.isSameCheckpoint(changed))
            assertFalse(TaskStateStore.claimIfCurrentFromPreferences(backing.prefs, changed) { claims++ })
            assertFalse(TaskStateStore.retireFromPreferences(backing.prefs, changed))
            assertEquals(0, claims)
            assertTrue(TaskStateStore.claimIfCurrentFromPreferences(backing.prefs, state) { claims++ })
            assertEquals(1, claims)
            assertEquals(state, TaskStateStore.loadFromPreferences(backing.prefs))
        } finally {
            assertTrue(TaskStateStore.retireFromPreferences(backing.prefs, state))
        }
    }

    @Test fun failedRetirementCannotBeOverwrittenEvenIfProcessMapAlreadyRemovedMarker() {
        val backing = MemoryPrefs()
        val state = strictGenericReviewCheckpoint()
        assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, state))
        assertFalse(TaskStateStore.retireFromPreferences(backing.prefs, state) { editor -> editor.commit(); false })
        val handle = requireNotNull(TaskStateStore.cleanupRetryFromPreferences(backing.prefs))
        try {
            assertFalse(backing.values.containsKey(local))
            assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
            assertTrue(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
            assertFalse(TaskStateStore.saveToPreferences(backing.prefs, ordinaryTask()))
            assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, ordinaryTask()))
        } finally {
            assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(backing.prefs, handle))
        }
        assertFalse(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
    }

    @Test fun failedStrictSaveProtectsExactRawAndCleanupCannotDeleteNewerRecord() {
        val backing = MemoryPrefs()
        val state = strictGenericReviewCheckpoint()
        assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(backing.prefs, state) { editor ->
            editor.commit(); false
        })
        val handle = requireNotNull(TaskStateStore.cleanupRetryFromPreferences(backing.prefs))
        val newer = strictGenericReviewCheckpoint()
        try {
            assertNull(TaskStateStore.loadFromPreferences(backing.prefs))
            assertFalse(TaskStateStore.saveToPreferences(backing.prefs, ordinaryTask()))
            backing.values[local] = json.encodeToString(newer)
            assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(backing.prefs, handle))
            assertEquals(json.encodeToString(newer), backing.values[local])
            assertFalse(TaskStateStore.retireFromPreferences(backing.prefs, state))
        } finally {
            assertTrue(TaskStateStore.retireFromPreferences(backing.prefs, newer))
        }
        assertFalse(TaskStateStore.strictGenericReviewRequiredFromPreferences(backing.prefs))
    }
}
