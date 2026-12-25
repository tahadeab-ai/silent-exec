package com.silentexec.android.core

import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.FastIntent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.*
import org.junit.Test

class SettingsLaunchCheckpointTest {
    private val goal = "Open Settings"
    private fun checkpoint(phase: SettingsLaunchPhase?, id: String? = "settings-attempt") =
        PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = id, modelFree = true,
            settingsLaunchPhase = phase)

    @Test fun transitionRequiresCurrentTaskIdentityAndRejectsRepeatedAdmission() {
        val prepared = checkpoint(SettingsLaunchPhase.PREPARED)
        val uncertain = prepared.copy(settingsLaunchPhase = SettingsLaunchPhase.UNCERTAIN)
        val verified = uncertain.copy(settingsLaunchPhase = SettingsLaunchPhase.VERIFIED)
        assertTrue(settingsLaunchTransitionAllowed(null, prepared))
        assertFalse(settingsLaunchTransitionAllowed(null, uncertain))
        assertTrue(settingsLaunchTransitionAllowed(prepared, uncertain))
        assertFalse(settingsLaunchTransitionAllowed(uncertain, uncertain))
        assertFalse(settingsLaunchTransitionAllowed(uncertain, prepared))
        assertFalse(settingsLaunchTransitionAllowed(prepared, uncertain.copy(checkpointId = "other-attempt")))
        assertFalse(settingsLaunchTransitionAllowed(prepared, uncertain.copy(goal = "Open YouTube")))
        assertFalse(settingsLaunchTransitionAllowed(prepared, uncertain.copy(modelFree = false)))
        assertTrue(settingsLaunchTransitionAllowed(uncertain, verified))
        assertFalse(settingsLaunchTransitionAllowed(verified, uncertain))
        assertFalse(prepared.isSameCheckpoint(uncertain))
        assertFalse(uncertain.isSameCheckpoint(verified))
        assertFalse(uncertain.isSameCheckpoint(uncertain.copy(goal = "Open YouTube")))
        val legacy = checkpoint(null, null)
        assertTrue(settingsLaunchTransitionAllowed(legacy, verified))
        assertFalse(settingsLaunchTransitionAllowed(legacy, uncertain))
    }

    private fun runResume(state: PersistedTaskState, initial: String, mode: ExecutionMode = ExecutionMode.INTERACTIVE,
                          proof: (() -> String)? = null): Pair<Int, List<AgentTraceEvent>> {
        var foreground = initial
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        assertTrue(TaskStateStore.save(null, state))
        try {
            AgentOrchestrator(
                settings = AppSettings().apply { inferenceSource = InferenceSource.OFFLINE; executionMode = mode },
                observer = ScreenObserver { ScreenObservation(foreground, emptyList()) },
                verifiedPerformer = { cmd, _ ->
                    assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                    assertEquals("com.android.settings", cmd.target)
                    calls++
                    foreground = "com.android.settings"
                    ActionExecutionResult.Success("fixture dispatch", true)
                },
                customDecider = { error("Deterministic route must not call model") },
                resumedCheckpoint = state,
                fastIntent = FastIntent.ANDROID_SETTINGS,
                fastLaunchForeground = proof ?: { foreground },
                settleDelayMs = 0L
            ).run(goal) { events += it }
            return calls to events
        } finally { TaskStateStore.clear(null) }
    }

    @Test fun failedPhaseWriteFencesDispatchAndExactTerminalOwnerCannotClearInterveningPhase() {
        val prefs = InMemorySharedPreferences()
        val prepared = checkpoint(SettingsLaunchPhase.PREPARED)
        val uncertain = prepared.copy(settingsLaunchPhase = SettingsLaunchPhase.UNCERTAIN)
        val verified = uncertain.copy(settingsLaunchPhase = SettingsLaunchPhase.VERIFIED)
        try {
            assertTrue(TaskStateStore.saveSettingsLaunchToPreferences(prefs, prepared, null))
            assertFalse(TaskStateStore.saveSettingsLaunchToPreferences(prefs, uncertain, prepared) { false })
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            // Even if PREPARED is still present, a failed phase write is not
            // authorization to proceed or revive a fenced Resume.
            assertFalse(TaskStateStore.saveSettingsLaunchToPreferences(prefs, uncertain, prepared))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, prepared))
            assertTrue(TaskStateStore.saveSettingsLaunchToPreferences(prefs, prepared, null))
            assertTrue(TaskStateStore.saveSettingsLaunchToPreferences(prefs, uncertain, prepared))
            assertFalse(TaskStateStore.retireFromPreferences(prefs, prepared))
            assertFalse(TaskStateStore.saveSettingsLaunchToPreferences(prefs, verified, prepared))
            assertEquals(uncertain, TaskStateStore.loadFromPreferences(prefs))
            assertTrue(TaskStateStore.saveSettingsLaunchToPreferences(prefs, verified, uncertain))
            assertFalse(TaskStateStore.retireFromPreferences(prefs, uncertain))
            assertFalse(TaskStateStore.retireFromPreferences(prefs, verified) { false })
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, verified))
        } finally {
            assertTrue(TaskStateStore.saveToPreferences(prefs, prepared))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, prepared))
        }
    }

    @Test fun staleResumeDoesNotObserveOrDispatchAndPreservesNewerPhase() {
        val old = checkpoint(SettingsLaunchPhase.PREPARED)
        val newer = old.copy(settingsLaunchPhase = SettingsLaunchPhase.UNCERTAIN)
        assertTrue(TaskStateStore.save(null, newer))
        try {
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { inferenceSource = InferenceSource.OFFLINE },
                observer = ScreenObserver { error("Stale Settings Resume may not observe") },
                verifiedPerformer = { _, _ -> error("Stale Settings Resume may not dispatch") },
                customDecider = { error("Stale Settings Resume may not call model") },
                resumedCheckpoint = old,
                fastIntent = FastIntent.ANDROID_SETTINGS,
                settleDelayMs = 0L
            ).run(goal) { events += it }
            assertTrue(events.last() is AgentTraceEvent.Failed)
            assertEquals(newer, TaskStateStore.load(null))
        } finally { TaskStateStore.clear(null) }
    }

    @Test fun anyInterruptedSettingsPhaseCannotReplayWhenNotVisible() {
        for (phase in listOf(null, SettingsLaunchPhase.PREPARED, SettingsLaunchPhase.UNCERTAIN, SettingsLaunchPhase.VERIFIED)) {
            val (calls, events) = runResume(checkpoint(phase), "com.silentexec.android.debug")
            assertEquals(0, calls)
            assertTrue(events.last() is AgentTraceEvent.Failed)
            assertTrue(events.none { it is AgentTraceEvent.Acted })
        }
    }

    @Test fun freshExactForegroundReconcilesWithoutExecutionButStaleProofCannot() {
        for (phase in listOf(null, SettingsLaunchPhase.PREPARED, SettingsLaunchPhase.UNCERTAIN, SettingsLaunchPhase.VERIFIED)) {
            val state = checkpoint(phase)
            val (calls, events) = runResume(state, "com.android.settings")
            assertEquals(0, calls)
            val finished = events.last() as AgentTraceEvent.Finished
            assertEquals(0, finished.stepsTaken)
            assertEquals(AgentCompletionSource.APP_VISIBLE, finished.source)
        }
        val (calls, events) = runResume(checkpoint(SettingsLaunchPhase.UNCERTAIN), "com.android.settings",
            proof = { "com.silentexec.android.debug" })
        assertEquals(0, calls)
        assertTrue(events.last() is AgentTraceEvent.Failed)
    }

    @Test fun preparedCannotReplayAndPreviewCannotConsumeAnInterruptedRealCheckpoint() {
        val (calls, events) = runResume(checkpoint(SettingsLaunchPhase.PREPARED), "com.silentexec.android.debug")
        assertEquals(0, calls)
        assertTrue(events.last() is AgentTraceEvent.Failed)
        val (previewCalls, previewEvents) = runResume(checkpoint(SettingsLaunchPhase.UNCERTAIN),
            "com.android.settings", ExecutionMode.DRY_RUN)
        assertEquals(0, previewCalls)
        assertTrue(previewEvents.last() is AgentTraceEvent.Failed)
    }
}
