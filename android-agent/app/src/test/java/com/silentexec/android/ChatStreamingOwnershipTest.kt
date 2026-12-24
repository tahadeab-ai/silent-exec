package com.silentexec.android

import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatUiState
import org.junit.Assert.*
import org.junit.Test

class ChatStreamingOwnershipTest {
    @Test fun cancellationReleasesOnlyItsOwnPartialPlaceholder() {
        val state = ChatUiState()
        val partial = ChatMessage(id = "first", role = ChatRole.ASSISTANT,
            content = "Partial", reasoningContent = "Reasoning", isThinking = true, isStreaming = true)
        state.beginStreamingReply(partial)
        assertEquals(-1, state.ownedStreamingReplyIndex("old"))
        assertFalse(state.finishStreamingReply("old"))
        assertTrue(state.isStreaming)
        assertTrue(state.finishStreamingReply(partial.id))
        assertFalse(state.isStreaming)
        assertNull(state.activeReplyId)
        assertEquals(partial.copy(isStreaming = false, isThinking = false), state.messages.single())
        assertFalse(state.finishStreamingReply(partial.id))
    }

    @Test fun oldCompletionCannotReplaceStoppedReplyOrClearNewReply() {
        val state = ChatUiState()
        val old = ChatMessage(id = "old", role = ChatRole.ASSISTANT, content = "Keep me", isStreaming = true)
        val newer = ChatMessage(id = "new", role = ChatRole.ASSISTANT, content = "", isStreaming = true)
        state.beginStreamingReply(old)
        assertTrue(state.finishStreamingReply(old.id))
        state.beginStreamingReply(newer)
        var staleCallbackApplied = false
        assertFalse(state.finishStreamingReply(old.id) {
            staleCallbackApplied = true
            it.copy(content = "Stale overwrite")
        })
        assertFalse(staleCallbackApplied)
        assertTrue(state.isStreaming)
        assertEquals(newer.id, state.activeReplyId)
        assertEquals("Keep me", state.messages.first().content)
        assertTrue(state.finishStreamingReply(newer.id) { it.copy(content = "Latest answer") })
        assertFalse(state.isStreaming)
        assertEquals("Latest answer", state.messages.last().content)
    }
}
