package com.silentexec.android.ui

import org.junit.Assert.*
import org.junit.Test

class VoiceDraftOwnershipTest {
    private fun readyChat(): ChatUiState = ChatUiState().also {
        it.hydrateHistory(emptyList())
        it.composerText = "Original draft"
    }

    private fun scope(chat: ChatUiState, revision: Long = 1L, tab: AgentTab = AgentTab.CHAT) =
        VoiceDraftScope.from(chat, tab, revision)

    private fun foregroundFence() = VoiceDraftFence().also { it.enterForeground() }

    @Test fun readingExactOriginNeverConsumesAndReplacementCannotReuseIdentity() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertTrue(fence.arm(scope(chat)))
        val first = checkNotNull(fence.currentOrigin(scope(chat)))
        assertSame(first, fence.currentOrigin(scope(chat)))
        assertNull(fence.currentOrigin(scope(chat, revision = 2L)))
        assertTrue(fence.consume(scope(chat), overlayOpen = true))
        assertNull(fence.currentOrigin(scope(chat)))
        assertTrue(fence.arm(scope(chat)))
        val replacement = checkNotNull(fence.currentOrigin(scope(chat)))
        assertNotSame(first, replacement)
        fence.leaveForeground()
        assertNull(fence.currentOrigin(scope(chat)))
        fence.enterForeground()
        assertTrue(fence.arm(scope(chat)))
        assertNotSame(replacement, fence.currentOrigin(scope(chat)))
    }

    @Test fun matchingOwnerConsumesExactlyOnce() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertTrue(fence.arm(scope(chat)))
        assertFalse("Cannot replace a live origin", fence.arm(scope(chat)))
        assertTrue(fence.consume(scope(chat), overlayOpen = true))
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
    }

    @Test fun missingClosedOrRevokedOwnerCannotDeliver() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        assertTrue(fence.arm(scope(chat)))
        assertFalse(fence.consume(scope(chat), overlayOpen = false))
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        assertTrue(fence.arm(scope(chat)))
        fence.revoke()
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        assertTrue(fence.arm(scope(chat)))
        assertFalse(fence.consume(null, overlayOpen = true))
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
    }

    @Test fun editedDraftDeniesAndCannotResumeOldOwner() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertTrue(fence.arm(scope(chat)))
        chat.composerText = "Replacement draft"
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        chat.composerText = "Original draft"
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
    }

    @Test fun sameTextAfterEditingStillRequiresFreshRevision() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertTrue(fence.arm(scope(chat, revision = 1L)))
        chat.composerText = "Temporary edit"
        chat.composerText = "Original draft"
        assertFalse(fence.consume(scope(chat, revision = 3L), overlayOpen = true))
    }

    @Test fun sessionRoundTripInvalidatesSameDraftAndRevision() {
        val chat = readyChat()
        val fence = foregroundFence()
        val firstSession = chat.activeSessionId
        assertTrue(fence.arm(scope(chat)))
        chat.activeSessionId = "synthetic-second-session"
        chat.activeSessionId = firstSession
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
    }

    @Test fun historyClearAttemptInvalidatesOriginalScopeEvenOnFailure() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertTrue(fence.arm(scope(chat)))
        assertTrue(chat.beginHistoryClear())
        chat.finishHistoryClear(false)
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        assertEquals("Original draft", chat.composerText)
    }

    @Test fun unhydratedOrIneligibleConversationCannotArm() {
        val chat = ChatUiState()
        val fence = foregroundFence()
        assertFalse(fence.arm(scope(chat)))
        chat.hydrateHistory(emptyList())
        assertFalse(fence.arm(scope(chat, tab = AgentTab.AGENT)))
        assertFalse(fence.arm(scope(chat, tab = AgentTab.MODELS)))
        chat.isAgentMode = true
        assertFalse(fence.arm(scope(chat)))
        chat.isAgentMode = false
        chat.requireComposerModeReview()
        assertFalse(fence.arm(scope(chat)))
        chat.chooseComposerMode(false)
        chat.isStreaming = true
        assertFalse(fence.arm(scope(chat)))
        chat.isStreaming = false
        assertFalse(fence.arm(scope(chat, revision = Long.MAX_VALUE)))
        assertTrue(fence.arm(scope(chat)))
    }

    @Test fun attachmentChangesDenyEvenWithUnchangedText() {
        val chat = readyChat()
        val fence = foregroundFence()
        assertTrue(fence.arm(scope(chat)))
        chat.pendingAttachments.add(com.silentexec.android.core.ChatAttachment(
            kind = com.silentexec.android.core.AttachmentKind.DOCUMENT,
            displayName = "synthetic.txt", mimeType = "text/plain", sizeBytes = 7,
            extractedText = "fixture",
        ))
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
    }

    @Test fun pauseRevokesAndLateCallbacksCannotRearmUntilForegroundReturns() {
        val chat = readyChat()
        val fence = VoiceDraftFence()
        assertFalse(fence.arm(scope(chat)))
        fence.enterForeground()
        assertTrue(fence.arm(scope(chat)))
        fence.leaveForeground()
        assertFalse(fence.isForeground)
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        assertFalse(fence.arm(scope(chat)))
        fence.enterForeground()
        assertFalse(fence.consume(scope(chat), overlayOpen = true))
        assertTrue(fence.arm(scope(chat)))
        assertTrue(fence.consume(scope(chat), overlayOpen = true))
    }

    @Test fun staleRenderedVoiceClickCannotRequestPermissionOrOpenAnotherChat() {
        val chat = readyChat()
        var destination = AgentTab.CHAT
        val firstSession = chat.activeSessionId
        var requests = 0
        val oldClick = renderedVoiceDraftRequest(
            chat, AgentTab.CHAT, firstSession, chat.attachmentDraftScopeId,
            currentDestination = { destination }, request = { requests++ },
        )
        oldClick()
        assertEquals(1, requests)
        destination = AgentTab.MODELS
        oldClick()
        assertEquals(1, requests)
        destination = AgentTab.CHAT
        chat.activeSessionId = "synthetic-next"
        oldClick()
        assertEquals(1, requests)
        chat.activeSessionId = firstSession
        oldClick()
        assertEquals(1, requests)
        val freshClick = renderedVoiceDraftRequest(
            chat, AgentTab.CHAT, firstSession, chat.attachmentDraftScopeId,
            currentDestination = { destination }, request = { requests++ },
        )
        chat.requireComposerModeReview()
        freshClick()
        chat.chooseComposerMode(false)
        chat.isStreaming = true
        freshClick()
        assertEquals(1, requests)
        chat.isStreaming = false
        freshClick()
        assertEquals(2, requests)
    }
}
