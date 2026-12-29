package com.silentexec.android.ui

import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachment
import org.junit.Assert.*
import org.junit.Test

class AttachmentDraftScopeTest {
    private fun fixture() = ChatAttachment(kind = AttachmentKind.DOCUMENT,
        displayName = "synthetic.txt", mimeType = "text/plain", sizeBytes = 7,
        extractedText = "fixture")

    @Test fun sameSessionPreservesButChangesInvalidatePendingAndOldCallbacks() {
        val state = ChatUiState()
        val a = state.activeSessionId
        val ownership = state.attachmentDraftScopeId
        state.pendingAttachments.add(fixture())
        state.acceptComposerText("draft")
        state.activeSessionId = a
        assertTrue(state.ownsAttachmentDraftScope(ownership))
        assertEquals(1, state.pendingAttachments.size)
        state.activeSessionId = "synthetic-b"
        assertTrue(state.pendingAttachments.isEmpty())
        assertFalse(state.ownsAttachmentDraftScope(ownership))
        state.activeSessionId = a
        assertFalse(state.ownsAttachmentDraftScope(ownership))
        assertTrue(state.pendingAttachments.isEmpty())
        assertEquals("draft", state.composerText)
    }

    @Test fun verifiedClearRemovesPendingWhileFailedClearPreservesExistingDraft() {
        val state = ChatUiState()
        state.hydrateHistory(emptyList())
        state.pendingAttachments.add(fixture())
        val old = state.attachmentDraftScopeId
        assertTrue(state.beginHistoryClear())
        state.finishHistoryClear(false)
        assertFalse(state.ownsAttachmentDraftScope(old))
        assertEquals(1, state.pendingAttachments.size)
        assertTrue(state.beginHistoryClear())
        state.finishHistoryClear(true)
        assertTrue(state.pendingAttachments.isEmpty())
    }
}
