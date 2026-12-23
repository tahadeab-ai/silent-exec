package com.silentexec.android

import com.silentexec.android.ui.ChatRequestFence
import org.junit.Assert.*
import org.junit.Test

class ChatRequestFenceTest {
    @Test fun cancellationDropsLateTokensTerminalAndSpeech() {
        val gate = ChatRequestFence()
        gate.begin("old")
        assertTrue(gate.isCurrent("old"))
        assertTrue(gate.cancel())
        assertFalse(gate.isCurrent("old"))
        assertFalse(gate.finish("old"))
        assertFalse(gate.hasActive())
    }

    @Test fun cancelledOldCompletionCannotRetireReplacement() {
        val gate = ChatRequestFence()
        gate.begin("a")
        gate.cancel()
        gate.begin("b")
        assertFalse(gate.isCurrent("a"))
        assertFalse(gate.finish("a"))
        assertTrue(gate.isCurrent("b"))
        assertTrue(gate.finish("b"))
        assertFalse(gate.hasActive())
    }

    @Test fun duplicateTerminalCallbackIsRejected() {
        val gate = ChatRequestFence()
        gate.begin("a")
        assertTrue(gate.finish("a"))
        assertFalse(gate.finish("a"))
        assertFalse(gate.cancel())
    }

    @Test fun pendingCallbacksMustRecheckIdentityWhenDispatched() {
        val gate = ChatRequestFence()
        gate.begin("a")
        val later = { if (gate.isCurrent("a")) "old update" else "discarded" }
        gate.begin("b")
        assertEquals("discarded", later())
        assertTrue(gate.isCurrent("b"))
    }
}
