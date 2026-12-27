package com.silentexec.android

import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import com.silentexec.android.ui.HistoryPreservation
import com.silentexec.android.ui.HistorySnapshotTooLargeException
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class BoundedHistoryWriterAndroidTest {
    @Test fun exactLimitAndRefusalPreserveActualAtomicFileComponents() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "history-writer-fixture-" + UUID.randomUUID())
        assertTrue(root.mkdir())
        val file = File(root, "chat_sessions.json")
        val sessions = listOf(ChatSession(id = "fixture", updatedAtMs = 42L,
            messages = listOf(ChatMessage(id = "message", role = ChatRole.USER,
                content = "Arabic عربي \"\\😀", timestampMs = 123L))))
        try {
            ChatHistoryStore.writeSessions(file, sessions)
            val original = file.readBytes()
            val backup = File(file.path + ".bak")
            val interrupted = File(file.path + ".new")
            assertFalse(backup.exists())
            assertFalse(interrupted.exists())
            ChatHistoryStore.writeSessions(file, sessions, original.size.toLong())
            assertArrayEquals(original, file.readBytes())
            assertThrows(HistorySnapshotTooLargeException::class.java) {
                ChatHistoryStore.writeSessions(file, sessions, original.size.toLong() - 1L)
            }
            assertArrayEquals(original, file.readBytes())
            assertFalse(backup.exists())
            assertFalse(interrupted.exists())
            backup.writeBytes(original)
            interrupted.writeText("synthetic interrupted bytes")
            assertThrows(HistorySnapshotTooLargeException::class.java) {
                ChatHistoryStore.writeSessions(file, sessions, original.size.toLong() - 1L)
            }
            assertArrayEquals(original, file.readBytes())
            assertArrayEquals(original, backup.readBytes())
            assertEquals("synthetic interrupted bytes", interrupted.readText())
            assertEquals(String(original, Charsets.UTF_8), HistoryPreservation.readCommitted(file))
            // Only the explicit test-owned sidecars are removed so a normal retry
            // on this synthetic path can prove writer/reader parity.
            assertTrue(backup.delete())
            assertTrue(interrupted.delete())
            val replacement = sessions.map { it.copy(title = "Allowed replacement snapshot") }
            ChatHistoryStore.writeSessions(file, replacement)
            assertTrue(HistoryPreservation.readCommitted(file)!!.contains("Allowed replacement snapshot"))
        } finally {
            root.deleteRecursively()
        }
    }
}
