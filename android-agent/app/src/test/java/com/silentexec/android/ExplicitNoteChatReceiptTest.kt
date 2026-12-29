package com.silentexec.android

import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ExplicitNoteChatReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplicitNoteChatReceiptTest {
    @Test
    fun pendingReceiptIsUnconfirmedLocalOnlyAndNeverAStreamingGeneration() {
        val note = ExplicitNoteChatReceipt.create("origin", "/skill save_note synthetic", false)
        assertTrue(note.user.localOnlyEvidence && note.pending.localOnlyEvidence)
        assertEquals(ChatRole.USER, note.user.role)
        assertEquals(ChatRole.SYSTEM_ERROR, note.pending.role)
        assertFalse(note.pending.isStreaming)
        assertTrue(note.pending.usedSkills.isEmpty())
        assertTrue(note.pending.content.contains("not confirmed"))
        assertTrue(note.owns("origin", listOf(note.user, note.pending)))
    }

    @Test
    fun onlyOriginAndExactAdjacentRequestCanReceiveOneTerminalResult() {
        val note = ExplicitNoteChatReceipt.create("origin", "/skill save_note sample", false)
        val later = ChatMessage(role = ChatRole.USER, content = "another message")
        val messages = listOf(note.user, note.pending, later)
        assertNull(note.complete("other", messages, "saved", true))
        assertNull(note.complete("origin", emptyList(), "saved", true))
        assertNull(note.complete("origin", listOf(note.user, later, note.pending), "saved", true))
        assertNull(note.complete("origin", listOf(note.user.copy(content = "changed"), note.pending), "saved", true))
        val result = note.complete("origin", messages, "saved", true)!!
        assertEquals(note.pending.id, result[1].id)
        assertEquals(ChatRole.ASSISTANT, result[1].role)
        assertEquals(listOf("memory_notes"), result[1].usedSkills)
        assertTrue(result[1].localOnlyEvidence)
        assertEquals(later, result.last())
        assertNull(note.complete("origin", result, "duplicate", true))
    }

    @Test
    fun localFailurePreservesRequestAndHasNoSuccessBadge() {
        val note = ExplicitNoteChatReceipt.create("origin", "/skill search_notes sample", true)
        val terminal = note.complete("origin", listOf(note.user, note.pending), "unconfirmed", false)!!
        assertEquals(note.user, terminal.first())
        assertEquals(ChatRole.SYSTEM_ERROR, terminal.last().role)
        assertTrue(terminal.last().localOnlyEvidence)
        assertTrue(terminal.last().usedSkills.isEmpty())
        assertNull(note.complete("origin", terminal, "late success", true))
    }
}
