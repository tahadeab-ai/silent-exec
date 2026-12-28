package com.silentexec.android.core

import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.exec.WhatsAppSearchPlanner
import com.silentexec.android.exec.YouTubeSearchHarness
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ExplicitLaunchCheckpointProvenanceTest {
    @Serializable
    private data class OldReader(
        val goal: String, val workingMemory: AgentWorkingMemory,
        val stepHistory: List<String> = emptyList(),
        val updatedAtMs: Long = 0L, val checkpointId: String? = null,
        val modelFree: Boolean = false
    )

    @Test fun explicitReviewRecordUsesOnlyVersionedSlotAndOldReaderCannotRouteIt() {
        val prefs = InMemorySharedPreferences()
        val state = explicitAppLaunchReviewCheckpoint()
        assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(prefs))
        assertFalse(TaskStateStore.saveToPreferences(prefs, state))
        assertTrue(prefs.all.isEmpty())
        assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(prefs, state))
        val raw = prefs.all
        assertEquals(setOf("active_model_free_task_v1_json"), raw.keys)
        val old = Json { ignoreUnknownKeys = true }.decodeFromString<OldReader>(raw.values.single() as String)
        assertTrue(old.modelFree)
        assertEquals(EXPLICIT_APP_LAUNCH_REVIEW_GOAL, old.goal)
        assertNull(FastIntentRouter.select(old.goal, true, false))
        assertNull(WhatsAppSearchPlanner.parse(old.goal, true, false))
        assertNull(YouTubeSearchHarness.parseTask(old.goal, true, false))
        assertTrue(old.workingMemory.planSteps.isEmpty() && old.workingMemory.scratchpad.isEmpty() && old.stepHistory.isEmpty())
        assertEquals(state, TaskStateStore.loadFromPreferences(prefs))
        assertTrue(state.isExplicitAppLaunchReviewOnly())
        assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(prefs))
        val ordinary = PersistedTaskState("Other task", AgentWorkingMemory("Other task"))
        assertFalse(TaskStateStore.saveToPreferences(prefs, ordinary))
        assertEquals(EmptyTaskSaveResult.OCCUPIED, TaskStateStore.saveIfEmptyToPreferences(prefs, ordinary))
        assertFalse(TaskStateStore.retireFromPreferences(prefs, state.copy(routeProvenance = TaskRouteProvenance.LEGACY)))
        assertEquals(raw, prefs.all)
        assertTrue(TaskStateStore.retireFromPreferences(prefs, state))
        assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(prefs))
    }

    @Test fun malformedProvenanceCannotBeSavedOrMigratedAndReadOnlyPreflightPreservesRaw() {
        val state = explicitAppLaunchReviewCheckpoint()
        for (bad in listOf(
            state.copy(modelFree = false),
            state.copy(goal = "open WhatsApp"),
            state.copy(checkpointId = null),
            state.copy(workingMemory = AgentWorkingMemory("private fixture")),
            state.copy(stepHistory = listOf("private fixture")),
            state.copy(routeProvenance = TaskRouteProvenance.LEGACY)
        )) {
            val prefs = InMemorySharedPreferences()
            assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(prefs, bad))
            assertTrue(prefs.all.isEmpty())
        }
        val prefs = InMemorySharedPreferences()
        assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(prefs, state))
        val local = prefs.all.values.single() as String
        // The provenance may never appear in the legacy slot or be migrated.
        assertTrue(prefs.edit().remove("active_model_free_task_v1_json").putString("active_task_json", local).commit())
        val legacyRaw = prefs.all
        assertEquals(FreshLocalLaunchAdmission.UNKNOWN, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(prefs))
        assertNull(TaskStateStore.loadFromPreferences(prefs))
        assertEquals(legacyRaw, prefs.all)
        // A conflicting legacy slot after an unsupported downgrade is
        // preserved, never used to automatically retire the new review record.
        assertTrue(prefs.edit().putString("active_model_free_task_v1_json", local).commit())
        val both = prefs.all
        assertEquals(FreshLocalLaunchAdmission.UNKNOWN, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(prefs))
        assertNull(TaskStateStore.loadFromPreferences(prefs))
        assertEquals(both, prefs.all)
    }

    @Test fun ordinaryLegacyCheckpointRemainsReadableAndFreshGateDoesNotMutate() {
        val prefs = InMemorySharedPreferences()
        val ordinary = PersistedTaskState("Other task", AgentWorkingMemory("Other task"), checkpointId = "old")
        assertTrue(TaskStateStore.saveToPreferences(prefs, ordinary))
        val raw = prefs.all
        assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmissionFromPreferences(prefs))
        assertEquals(raw, prefs.all)
        assertEquals(TaskRouteProvenance.LEGACY, TaskStateStore.loadFromPreferences(prefs)?.routeProvenance)
        assertTrue(TaskStateStore.retireFromPreferences(prefs, ordinary))
    }
}
