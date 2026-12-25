package com.silentexec.android.ui

import com.silentexec.android.ui.screens.submitAgentComposerDraft
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.AgentWorkingMemory
import org.junit.Assert.*
import org.junit.Test

class ComposerAdmissionTest {
    @Test fun exactUtf16LimitRejectsWithoutChangingPriorDraftAndValidEditClearsWarning() {
        val state = ChatUiState()
        val exact = "😀".repeat(MAX_COMPOSER_CHARS / 2)
        assertEquals(MAX_COMPOSER_CHARS, exact.length)
        assertTrue(state.acceptComposerText(exact))
        state.composerText = exact + "ب"
        assertEquals(exact, state.composerText)
        assertTrue(state.composerLimitExceeded)
        val edited = "  مسودة\n "
        assertTrue(state.acceptComposerText(edited))
        assertEquals(edited, state.composerText)
        assertFalse(state.composerLimitExceeded)
        assertFalse(state.acceptComposerText("x".repeat(MAX_COMPOSER_CHARS + 1)))
        assertEquals(edited, state.composerText)
        state.composerText = ""
        assertEquals("", state.composerText)
        assertFalse(state.composerLimitExceeded)
    }

    @Test fun voicePreflightMatchesTrimmedMergeBudget() {
        val prior = "a".repeat(MAX_COMPOSER_CHARS - 2)
        assertFalse(voiceDraftWouldExceedLimit(prior + "  ", " ب "))
        assertTrue(voiceDraftWouldExceedLimit(prior, "اب"))
        assertFalse(voiceDraftWouldExceedLimit(prior, "  "))
        assertTrue(voiceDraftWouldExceedLimit("", "x".repeat(MAX_COMPOSER_CHARS + 1)))
        assertEquals(MAX_COMPOSER_CHARS, MAX_INCOMING_DRAFT_CHARS)
    }

    @Test fun legacyReviewCannotBeClearedByOrdinaryModeWriteOrSubmit() {
        val state = ChatUiState()
        state.composerText = "legacy agent or chat"
        state.requireComposerModeReview()
        state.isAgentMode = true
        assertTrue(state.requiresComposerModeReview)
        submitAgentComposerDraft(state) { error("Mode review must block submission") }
        assertEquals("legacy agent or chat", state.composerText)
        state.chooseComposerMode(false)
        assertFalse(state.requiresComposerModeReview)
        assertFalse(state.isAgentMode)
        assertEquals("legacy agent or chat", state.composerText)
    }
    @Test fun restoredNavigationIsIndependentOfComposerRouting() {
        assertEquals(AgentTab.SETTINGS, restoredNavigationTab("SETTINGS", true))
        assertEquals(AgentTab.CHAT, restoredNavigationTab("CHAT", true))
        assertEquals(AgentTab.AGENT, restoredNavigationTab("AGENT", false))
        assertEquals(AgentTab.AGENT, restoredNavigationTab(null, true))
        assertEquals(AgentTab.CHAT, restoredNavigationTab("unknown", false))
        assertNull(restoredNavigationTab(null, null))
    }

    @Test fun legacyOversizedGoalMayOnlyResumeItsExactCurrentCheckpoint() {
        val goal = "x".repeat(MAX_COMPOSER_CHARS + 1)
        val checkpoint = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = "legacy-1")
        assertTrue(isCurrentResumeGoal(goal, checkpoint, checkpoint.copy()))
        assertFalse(isCurrentResumeGoal(goal.dropLast(1), checkpoint, checkpoint))
        assertFalse(isCurrentResumeGoal(goal, checkpoint, checkpoint.copy(updatedAtMs = checkpoint.updatedAtMs + 1)))
        assertFalse(isCurrentResumeGoal(goal, checkpoint, checkpoint.copy(checkpointId = "new-2")))
        assertFalse(isCurrentResumeGoal(goal, checkpoint, null))
    }
}
