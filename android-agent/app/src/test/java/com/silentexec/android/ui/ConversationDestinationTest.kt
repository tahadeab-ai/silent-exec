package com.silentexec.android.ui

import com.silentexec.android.ui.screens.renderedComposerSubmission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationDestinationTest {
    @Test fun emptyDraftSelectsRequestedMode() {
        val state = ChatUiState()
        state.enterConversationDestination(true)
        assertTrue(state.isAgentMode)
        assertFalse(state.requiresComposerModeReview)
        state.enterConversationDestination(false)
        assertFalse(state.isAgentMode)
    }

    @Test fun switchingNonemptyDraftRequiresExplicitChoice() {
        val state = ChatUiState()
        val text = "Search for LLMs\nابحث"
        assertTrue(state.acceptComposerText(text))
        state.enterConversationDestination(true)
        assertFalse(state.isAgentMode)
        assertEquals(text, state.composerText)
        assertTrue(state.requiresComposerModeReview)
        state.chooseComposerMode(true)
        assertTrue(state.isAgentMode)
        assertFalse(state.requiresComposerModeReview)
        assertEquals(text, state.composerText)
    }

    @Test fun legacyReviewCannotBeClearedByNavigation() {
        val state = ChatUiState()
        state.requireComposerModeReview()
        state.enterConversationDestination(true)
        state.enterConversationDestination(false)
        assertFalse(state.isAgentMode)
        assertTrue(state.requiresComposerModeReview)
    }

    @Test fun staleRenderedChatCallbackCannotBecomeAgentDispatch() {
        val state = ChatUiState()
        state.hydrateHistory(emptyList())
        val session = state.activeSessionId
        assertTrue(state.canSubmitConversationDestination(AgentTab.CHAT, AgentTab.CHAT, session, false, false))
        state.enterConversationDestination(true)
        state.acceptComposerText("Open YouTube")
        assertFalse(state.canSubmitConversationDestination(AgentTab.CHAT, AgentTab.AGENT, session, false, false))
        assertTrue(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, false))
        assertEquals("Open YouTube", state.composerText)
    }

    @Test fun staleAgentCallbackCannotBecomeChatDispatchAfterExplicitChoice() {
        val state = ChatUiState()
        state.hydrateHistory(emptyList())
        val session = state.activeSessionId
        state.enterConversationDestination(true)
        state.acceptComposerText("Open Settings")
        assertTrue(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, false))
        state.enterConversationDestination(false)
        assertFalse(state.canSubmitConversationDestination(AgentTab.CHAT, AgentTab.CHAT, session, false, false))
        state.chooseComposerMode(false)
        assertFalse(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.CHAT, session, false, false))
        assertTrue(state.canSubmitConversationDestination(AgentTab.CHAT, AgentTab.CHAT, session, false, false))
        assertEquals("Open Settings", state.composerText)
    }

    @Test fun liveBusyModelAndOwnerGuardsRejectStaleRenderedInput() {
        val state = ChatUiState()
        state.enterConversationDestination(true)
        val session = state.activeSessionId
        state.acceptComposerText("Open Settings")
        assertTrue(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, false))
        assertFalse(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, true, false))
        assertFalse(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, true))
        state.isModelLoading = true
        assertFalse(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, false))
        state.isModelLoading = false
        state.isStreaming = true
        assertFalse(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, false))
        state.isStreaming = false
        state.activeSessionId = "another-session"
        assertFalse(state.canSubmitConversationDestination(AgentTab.AGENT, AgentTab.AGENT, session, false, false))
        assertFalse(state.canSubmitConversationDestination(AgentTab.SETTINGS, AgentTab.SETTINGS, state.activeSessionId, false, false))
        assertEquals("Open Settings", state.composerText)
    }

    @Test fun actualStaleChatSubmissionDoesNotDispatchAndFreshAgentSendsOnce() {
        val state = ChatUiState()
        state.hydrateHistory(emptyList())
        val session = state.activeSessionId
        var active = AgentTab.CHAT
        val chats = mutableListOf<String>()
        val agents = mutableListOf<String>()
        fun action(expected: AgentTab) = renderedComposerSubmission(
            state, expected, session, { active }, { false }, { false }, {},
            { chats.add(it) }, { agents.add(it); true }, "Analyze the attachment"
        )
        val staleChat = action(AgentTab.CHAT)
        state.enterConversationDestination(true)
        active = AgentTab.AGENT
        state.acceptComposerText("Open YouTube")
        staleChat()
        assertTrue(chats.isEmpty() && agents.isEmpty())
        assertEquals("Open YouTube", state.composerText)
        val freshAgent = action(AgentTab.AGENT)
        freshAgent()
        freshAgent()
        assertTrue(chats.isEmpty())
        assertEquals(listOf("Open YouTube"), agents)
        assertEquals("", state.composerText)
    }

    @Test fun actualStaleAgentSubmissionPreservesDraftUntilExplicitChatChoice() {
        val state = ChatUiState()
        state.hydrateHistory(emptyList())
        val session = state.activeSessionId
        state.enterConversationDestination(true)
        state.acceptComposerText("Open Settings")
        var active = AgentTab.AGENT
        var mutations = 0
        val chats = mutableListOf<String>()
        val agents = mutableListOf<String>()
        fun action(expected: AgentTab) = renderedComposerSubmission(
            state, expected, session, { active }, { false }, { false }, { mutations++ },
            { chats.add(it) }, { agents.add(it); true }, "Analyze the attachment"
        )
        val staleAgent = action(AgentTab.AGENT)
        state.enterConversationDestination(false)
        active = AgentTab.CHAT
        staleAgent()
        action(AgentTab.CHAT)()
        state.chooseComposerMode(false)
        staleAgent()
        assertTrue(chats.isEmpty() && agents.isEmpty())
        assertEquals(0, mutations)
        assertEquals("Open Settings", state.composerText)
        val freshChat = action(AgentTab.CHAT)
        freshChat()
        freshChat()
        assertEquals(listOf("Open Settings"), chats)
        assertTrue(agents.isEmpty())
        assertEquals(1, mutations)
        assertEquals("", state.composerText)
    }

    @Test fun actualComposerRechecksScopeAfterMutationAndKeepsUnadmittedAgentDraft() {
        val state = ChatUiState()
        state.hydrateHistory(emptyList())
        val session = state.activeSessionId
        var active = AgentTab.CHAT
        val chats = mutableListOf<String>()
        val agents = mutableListOf<String>()
        state.acceptComposerText("Original draft")
        val invalidatedChat = renderedComposerSubmission(
            state, AgentTab.CHAT, session, { active }, { false }, { false },
            { state.acceptComposerText("Replacement draft") },
            { chats.add(it) }, { agents.add(it); false }, "Analyze the attachment"
        )
        invalidatedChat()
        assertTrue(chats.isEmpty() && agents.isEmpty())
        assertEquals("Replacement draft", state.composerText)
        state.chooseComposerMode(true)
        active = AgentTab.AGENT
        val refusedAgent = renderedComposerSubmission(
            state, AgentTab.AGENT, session, { active }, { false }, { false }, {},
            { chats.add(it) }, { agents.add(it); false }, "Analyze the attachment"
        )
        refusedAgent()
        assertTrue(chats.isEmpty())
        assertEquals(listOf("Replacement draft"), agents)
        assertEquals("Replacement draft", state.composerText)
    }

    @Test fun activeAgentDraftIsNotSilentlySentToChat() {
        val state = ChatUiState()
        state.chooseComposerMode(true)
        state.acceptComposerText("Open YouTube")
        state.enterConversationDestination(false)
        assertTrue(state.isAgentMode)
        assertTrue(state.requiresComposerModeReview)
        assertEquals("Open YouTube", state.composerText)
    }
}
