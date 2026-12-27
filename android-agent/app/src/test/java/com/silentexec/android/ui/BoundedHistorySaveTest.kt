package com.silentexec.android.ui

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class BoundedHistorySaveTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun exactUtf8ByteLimitRefusesNextWholeChunk() {
        val bytes = "عربي \"\\∑😀".toByteArray(Charsets.UTF_8)
        val sink = ByteArrayOutputStream()
        val bounded = BoundedHistoryOutputStream(sink, bytes.size.toLong())
        bounded.write(bytes, 0, bytes.size - 1)
        bounded.write(bytes.last().toInt())
        assertThrows(HistorySnapshotTooLargeException::class.java) { bounded.write(1) }
        val fingerprint = bounded.fingerprint()
        val preflight = BoundedHistoryOutputStream(null, bytes.size.toLong())
        preflight.write(bytes)
        assertTrue(fingerprint.matches(preflight.fingerprint()))
        assertArrayEquals(bytes, sink.toByteArray())
        val empty = ByteArrayOutputStream()
        val short = BoundedHistoryOutputStream(empty, bytes.size.toLong() - 1)
        assertThrows(HistorySnapshotTooLargeException::class.java) { short.write(bytes) }
        assertEquals(0, empty.size())
    }

    @Test fun exactCommittedBytesAndNoSidecarsAreRequiredForAcknowledgement() {
        val file = folder.newFile("chat.json")
        val data = """[{"message":"عربي"}]""".toByteArray(Charsets.UTF_8)
        file.writeBytes(data)
        val output = BoundedHistoryOutputStream(null, data.size.toLong())
        output.write(data)
        val expected = output.fingerprint()
        verifyCommittedHistoryBytes(file, expected)
        file.writeBytes(data.copyOf().apply { this[1] = 32 })
        assertThrows(IllegalStateException::class.java) { verifyCommittedHistoryBytes(file, expected) }
        file.writeBytes(data)
        val interrupted = File(file.path + ".new")
        interrupted.writeText("unrelated interrupted write")
        assertThrows(IllegalStateException::class.java) { verifyCommittedHistoryBytes(file, expected) }
        assertEquals("unrelated interrupted write", interrupted.readText())
        assertArrayEquals(data, file.readBytes())
    }

    @Test fun queuedOrdinarySaveReportsFailureAndRetryOnTheOrderedWriter() {
        val stored = AtomicReference("original")
        val failed = AtomicReference<Result<Unit>>()
        val succeeded = AtomicReference<Result<Unit>>()
        val superseded = CountDownLatch(1)
        val saver = DebouncedSessionSaver<String>(debounceMs = 60_000) {
            if (it == "oversized") throw HistorySnapshotTooLargeException()
            stored.set(it)
        }
        try {
            saver.schedule("obsolete") { superseded.countDown() }
            saver.schedule("oversized") { failed.set(it) }
            assertEquals("original", saver.readAfterWrites { stored.get() }.get(5, TimeUnit.SECONDS))
            assertTrue(failed.get().exceptionOrNull() is HistorySnapshotTooLargeException)
            assertEquals(1L, superseded.count)
            saver.schedule("retry") { succeeded.set(it) }
            assertEquals("retry", saver.readAfterWrites { stored.get() }.get(5, TimeUnit.SECONDS))
            assertTrue(succeeded.get().isSuccess)
        } finally {
            saver.shutdown()
        }
    }

    @Test fun retainedStateFencesStaleResultsAndClearWithoutErasingDisplayedChanges() {
        val state = ChatUiState()
        val session = ChatSession(messages = listOf(ChatMessage(role = ChatRole.USER, content = "changed")))
        state.prepareHistoryRestore(session.id)
        state.hydrateHistory(emptyList())
        state.sessions.add(session)
        state.acceptComposerText("draft")
        val old = state.beginHistorySave()
        val current = state.beginHistorySave()
        state.finishHistorySave(current, HistorySaveFailure.TOO_LARGE)
        state.finishHistorySave(old, null)
        assertEquals(HistorySaveFailure.TOO_LARGE, state.historySaveFailure)
        assertTrue(state.canRetryHistorySave)
        assertTrue(state.historySaveStatusLabel(false).contains("not saved"))
        assertTrue(state.historySaveStatusLabel(true).contains("لم تُحفظ"))
        assertEquals(listOf(session), state.sessions.toList())
        assertEquals("draft", state.composerText)
        assertTrue(state.historyLoaded)
        val retry = state.beginHistorySave()
        assertFalse(state.canRetryHistorySave)
        assertTrue(state.historySavePending)
        state.finishHistorySave(retry, null)
        assertNull(state.historySaveFailure)
        val priorToClear = state.beginHistorySave()
        assertTrue(state.beginHistoryClear())
        state.finishHistoryClear(true)
        state.finishHistorySave(priorToClear, HistorySaveFailure.UNCONFIRMED)
        assertNull(state.historySaveFailure)
        assertFalse(state.historySavePending)
        assertTrue(state.sessions.isEmpty())
        assertEquals("draft", state.composerText)
    }
}
