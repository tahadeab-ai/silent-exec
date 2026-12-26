package com.silentexec.android.ui

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UnreadableHistoryRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun file() = File(temporary.root, "chat_sessions.json")
    private fun recovery() = File(temporary.root, "private-recovery")

    private fun components(): Map<File, ByteArray> {
        val file = file()
        return linkedMapOf(
            file to byteArrayOf(0xff.toByte(), 7, 3),
            File(file.path + ".bak") to "{malformed backup".toByteArray(),
            File(file.path + ".new") to byteArrayOf(1, 2, 3, 4)
        ).also { values -> values.forEach { (path, bytes) -> path.writeBytes(bytes) } }
    }

    @Test fun retryReadsCommittedBytesWithoutDeletingAtomicSidecars() {
        val f = file()
        val backup = File(f.path + ".bak")
        val pending = File(f.path + ".new")
        f.writeText("[]")
        backup.writeText("{broken")
        pending.writeText("partial")
        assertEquals("{broken", HistoryPreservation.readCommitted(f))
        assertEquals("[]", f.readText())
        assertEquals("{broken", backup.readText())
        assertEquals("partial", pending.readText())
        backup.writeText("[]") // external repair/transient failure resolves
        assertEquals("[]", HistoryPreservation.readCommitted(f))
        assertTrue(backup.exists() && pending.exists())
        assertFalse(recovery().exists())
    }

    @Test fun interruptedNewOnlyAndInvalidUtf8CannotBecomeEmptyHistory() {
        val f = file()
        assertNull(HistoryPreservation.readCommitted(f))
        val pending = File(f.path + ".new").apply { writeText("partial") }
        try { HistoryPreservation.readCommitted(f); fail("Interrupted write treated as empty") }
        catch (_: IllegalStateException) { }
        assertTrue(pending.exists())
        f.writeBytes(byteArrayOf(0xff.toByte(), 0x01))
        try { HistoryPreservation.readCommitted(f); fail("Invalid UTF-8 treated as readable") }
        catch (_: java.nio.charset.CharacterCodingException) { }
        assertTrue(pending.exists())
    }

    @Test fun verifiedPreservationKeepsAllOriginalBytesBeforeReset() {
        val original = components()
        val quarantine = recovery()
        var reset = false
        val directory = HistoryPreservation.preserveThenReset(file(), quarantine, { /* JVM fixture only */ }) {
            val dir = quarantine.listFiles()!!.single()
            original.forEach { (path, bytes) ->
                assertArrayEquals(bytes, path.readBytes())
                assertArrayEquals(bytes, File(dir, path.name).readBytes())
            }
            reset = true
            file().writeText("[]") // actual Android AtomicFile is exercised on emulator
        }
        assertTrue(reset)
        original.forEach { (path, bytes) -> assertArrayEquals(bytes, File(directory, path.name).readBytes()) }
        assertEquals("[]", file().readText())
    }

    @Test fun failedDurabilityOrChangedCopiesRefuseToResetAndKeepSources() {
        val original = components()
        var reset = false
        try {
            HistoryPreservation.preserveThenReset(file(), recovery(), { dir ->
                if (dir.name.startsWith("history-")) throw IOException("fixture sync failure")
            }) { reset = true }
            fail("Reset accepted after failed fsync")
        } catch (_: IOException) { }
        assertFalse(reset)
        original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }

        try {
            HistoryPreservation.preserveThenReset(file(), recovery(), { dir ->
                if (dir.name.startsWith("history-")) File(dir, file().name).writeText("modified")
            }) { reset = true }
            fail("Reset accepted after preserved bytes changed")
        } catch (_: IllegalStateException) { }
        assertFalse(reset)
        original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
        assertEquals(2, recovery().listFiles()!!.size)
    }

    @Test fun interruptionAfterPreservationKeepsOriginalsAndUniqueRecoveryCopies() {
        val original = components()
        try {
            HistoryPreservation.preserveThenReset(file(), recovery(), {}) {
                throw IOException("simulated process interruption before reset")
            }
            fail("Interruption did not propagate")
        } catch (_: IOException) { }
        val first = recovery().listFiles()!!.single()
        original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, path.readBytes())
            assertArrayEquals(bytes, File(first, path.name).readBytes())
        }
        val next = HistoryPreservation.preserve(file(), recovery(), {})
        assertNotEquals(first, next)
        original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, File(first, path.name).readBytes())
            assertArrayEquals(bytes, File(next, path.name).readBytes())
        }
    }

    @Test fun recoveryAndNewOwnerReadAreOrderedEvenIfOldUiNeverReceivesCompletion() {
        val f = file().apply { writeText("{broken") }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val saver = DebouncedSessionSaver<String>(debounceMs = 60_000) { f.writeText(it) }
        try {
            val operation = saver.readAfterWrites {
                HistoryPreservation.preserveThenReset(f, recovery(), {}) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    f.writeText("[]")
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val successorRead = saver.readAfterWrites { HistoryPreservation.readCommitted(f) }
            assertFalse(successorRead.isDone)
            release.countDown()
            operation.get(5, TimeUnit.SECONDS)
            assertEquals("[]", successorRead.get(5, TimeUnit.SECONDS))
            saver.writeNow("[new]").get(5, TimeUnit.SECONDS)
            assertEquals("[new]", f.readText())
            assertEquals("{broken", File(recovery().listFiles()!!.single(), f.name).readText())
        } finally {
            release.countDown()
            saver.shutdown()
        }
    }

    @Test fun retainedFailureRetryAndRecoveryStatePreserveDraftAndGateWrites() {
        val state = ChatUiState()
        assertTrue(state.acceptComposerText("draft"))
        assertTrue(state.beginHistoryLoad(retry = false))
        assertFalse(state.beginHistoryLoad(retry = false))
        state.markHistoryLoadFailed()
        assertTrue(state.historyRecoveryAvailable)
        assertTrue(state.historyInteractionBlocked)
        assertFalse(state.historyLoaded)
        assertFalse(state.canClearHistory)
        // Merely displaying or dismissing the confirmation does not change state.
        assertEquals("draft", state.composerText)
        assertTrue(state.beginHistoryLoad(retry = true))
        assertFalse(state.beginHistoryRecovery())
        state.markHistoryLoadFailed()
        assertTrue(state.beginHistoryRecovery())
        assertFalse(state.beginHistoryRecovery())
        assertFalse(state.historyLoaded)
        state.markHistoryRecoveryFailed()
        assertTrue(state.historyRecoveryAvailable)
        assertTrue(state.beginHistoryLoad(retry = true))
        val saved = ChatSession(id = "saved")
        state.hydrateHistory(listOf(saved))
        assertTrue(state.historyLoaded)
        assertEquals(listOf(saved), state.sessions.toList())
        assertEquals("draft", state.composerText)
        assertFalse(state.historyRecoveryAvailable)
        assertFalse(state.historyRecoveredFresh)
    }
}
