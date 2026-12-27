package com.silentexec.android.ui

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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

    @Test fun repeatedUnverifiedFailuresDoNotConsumeSlotsOrChangeVerifiedArchives() {
        val original = components()
        val root = recovery()
        val prior = HistoryPreservation.preserve(file(), root, {})
        var reset = false
        repeat(6) { attempt ->
            try {
                HistoryPreservation.preserveThenReset(file(), root, { dir ->
                    val pending = root.listFiles()?.singleOrNull { it.name.startsWith("pending-history-") }
                    when (attempt % 3) {
                        // Before the first component copy.
                        0 -> if (dir == root && pending?.listFiles()?.isEmpty() == true) {
                            throw IOException("fixture root sync failure")
                        }
                        // After all copies have been created.
                        1 -> if (dir.name.startsWith("pending-history-")) throw IOException("fixture staging sync failure")
                        2 -> if (dir.name.startsWith("pending-history-")) File(dir, file().name).writeText("modified")
                    }
                    Unit
                }) { reset = true }
                fail("Reset accepted after failed preservation")
            } catch (_: IOException) { }
              catch (_: IllegalStateException) { }
            assertFalse(reset)
            assertEquals(setOf(prior), root.listFiles()!!.toSet())
            original.forEach { (path, bytes) ->
                assertArrayEquals(bytes, path.readBytes())
                assertArrayEquals(bytes, File(prior, path.name).readBytes())
            }
        }
        val recovered = HistoryPreservation.preserveThenReset(file(), root, {}) { reset = true }
        assertTrue(reset)
        assertEquals(setOf(prior, recovered), root.listFiles()!!.toSet())
        original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, path.readBytes())
            assertArrayEquals(bytes, File(prior, path.name).readBytes())
            assertArrayEquals(bytes, File(recovered, path.name).readBytes())
        }
    }

    @Test fun repeatedFinalDirectorySyncFailureRetainsAndReusesVerifiedPendingCopy() {
        val original = components()
        val root = recovery()
        val prior = HistoryPreservation.preserve(file(), root, {})
        var reset = false
        var pending: File? = null
        repeat(5) {
            try {
                HistoryPreservation.preserveThenReset(file(), root, { dir ->
                    if (dir == root && root.listFiles()!!.count { it.name.startsWith("history-") } == 2) {
                        throw IOException("fixture final directory sync failure")
                    }
                }) { reset = true }
                fail("Reset accepted after final directory sync failure")
            } catch (_: IOException) { }
            assertFalse(reset)
            val retained = root.listFiles()!!.single { it.name.startsWith("pending-history-") }
            if (pending != null) assertEquals(pending, retained)
            pending = retained
            assertEquals(setOf(prior, retained), root.listFiles()!!.toSet())
            original.forEach { (path, bytes) ->
                assertArrayEquals(bytes, path.readBytes())
                assertArrayEquals(bytes, File(prior, path.name).readBytes())
                assertArrayEquals(bytes, File(retained, path.name).readBytes())
            }
        }
        val recovered = HistoryPreservation.preserveThenReset(file(), root, {}) { reset = true }
        assertTrue(reset)
        assertEquals(requireNotNull(pending).name.removePrefix("pending-"), recovered.name)
        assertEquals(setOf(prior, recovered), root.listFiles()!!.toSet())
        original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, File(prior, path.name).readBytes())
            assertArrayEquals(bytes, File(recovered, path.name).readBytes())
        }
    }

    @Test fun orphanPendingFromInterruptedProcessIsVerifiedNotBlindlyDeleted() {
        val original = components()
        val root = recovery().apply { mkdir() }
        val partial = File(root, "pending-history-00000000-0000-4000-8000-000000000001").apply { mkdir() }
        val partialFile = File(partial, file().name).apply { writeText("unverified fragment") }
        val complete = File(root, "pending-history-00000000-0000-4000-8000-000000000002").apply { mkdir() }
        original.forEach { (path, bytes) -> File(complete, path.name).writeBytes(bytes) }
        val preserved = HistoryPreservation.preserve(file(), root, {})
        assertEquals(complete.name.removePrefix("pending-"), preserved.name)
        assertEquals("unverified fragment", partialFile.readText())
        original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, path.readBytes())
            assertArrayEquals(bytes, File(preserved, path.name).readBytes())
        }
    }

    @Test fun uncertainAttemptCleanupDoesNotTraverseSymlinkOrDeletePriorArchive() {
        val original = components()
        val root = recovery()
        val prior = HistoryPreservation.preserve(file(), root, {})
        var reset = false
        try {
            HistoryPreservation.preserveThenReset(file(), root, { dir ->
                if (dir.name.startsWith("pending-history-")) {
                    Files.createSymbolicLink(File(dir, "unexpected").toPath(), file().toPath())
                    throw IOException("fixture uncertain cleanup")
                }
            }) { reset = true }
            fail("Reset accepted despite uncertain directory")
        } catch (_: IOException) { }
        assertFalse(reset)
        val pending = root.listFiles()!!.single { it.name.startsWith("pending-history-") }
        assertTrue(Files.isSymbolicLink(File(pending, "unexpected").toPath()))
        original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, path.readBytes())
            assertArrayEquals(bytes, File(prior, path.name).readBytes())
            assertArrayEquals(bytes, File(pending, path.name).readBytes())
        }
        val recovered = HistoryPreservation.preserve(file(), root, {})
        assertEquals(setOf(prior, pending, recovered), root.listFiles()!!.toSet())
        original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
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

    @Test fun readBudgetIsSeparateFromStreamingRecoveryOfPreviouslyValidHistory() {
        // Inject a small read budget to exercise the same branch without a
        // 64 MiB allocation. The payload crosses multiple 64 KiB copy buffers.
        val saved = ChatSession(id = "large", updatedAtMs = 1L, messages = listOf(
            ChatMessage(id = "synthetic", role = ChatRole.USER, timestampMs = 2L, content = "valid text ".repeat(15_000))))
        val encoded = Json.encodeToString(listOf(saved))
        val bytes = encoded.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size > 2 * 64 * 1024)
        val source = file().apply { writeBytes(bytes) }
        assertEquals(listOf(saved), Json.decodeFromString<List<ChatSession>>(
            requireNotNull(HistoryPreservation.readCommitted(source))))
        try {
            HistoryPreservation.readCommitted(source, maxReadBytes = 1024)
            fail("History beyond the read budget was accepted")
        } catch (_: IllegalStateException) { }
        assertArrayEquals(bytes, source.readBytes())
        val required = HistoryPreservation.requiredRecoverySpace(listOf(bytes.size.toLong()))
        val destinations = mutableListOf<File>()
        var reset = false
        val preserved = HistoryPreservation.preserveThenReset(source, recovery(), {},
            usableBytes = { checked -> destinations.add(checked); required + 4096 }) {
            assertArrayEquals(bytes, source.readBytes())
            assertArrayEquals(bytes, File(recovery().listFiles()!!.single(), source.name).readBytes())
            source.writeText("[]")
            reset = true
        }
        assertTrue(reset)
        assertEquals(listOf(temporary.root, recovery()), destinations.take(2))
        assertEquals(3, destinations.size)
        assertEquals("pending-${preserved.name}", destinations.last().name)
        assertArrayEquals(bytes, File(preserved, source.name).readBytes())
        assertEquals("[]", HistoryPreservation.readCommitted(source))
    }

    @Test fun aggregateSpaceUsesActualSizesPlusReserveWithoutReadCapOrOverflow() {
        val reserve = HistoryPreservation.RECOVERY_RESERVE_BYTES
        val large = 64L * 1024 * 1024 + 1
        assertEquals(large * 2 + reserve, HistoryPreservation.requiredRecoverySpace(listOf(large, large)))
        assertEquals(Long.MAX_VALUE, HistoryPreservation.requiredRecoverySpace(listOf(Long.MAX_VALUE - reserve)))
        try {
            HistoryPreservation.requiredRecoverySpace(listOf(Long.MAX_VALUE - reserve, 1L))
            fail("Overflowing aggregate was accepted")
        } catch (_: IllegalStateException) { }
        try {
            HistoryPreservation.requiredRecoverySpace(listOf(-1L))
            fail("Negative size was accepted")
        } catch (_: IllegalStateException) { }
        try {
            HistoryPreservation.requiredRecoverySpace(listOf(1L, 1L, 1L, 1L))
            fail("Unexpected fourth active component was accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun insufficientOrUncertainPrivateStorageNeverResetsAndNeverCopies() {
        val original = components()
        val required = HistoryPreservation.requiredRecoverySpace(original.values.map { it.size.toLong() })
        var reset = false
        for (available in listOf(0L, required - 1)) {
            try {
                HistoryPreservation.preserveThenReset(file(), recovery(), {}, usableBytes = { available }) { reset = true }
                fail("Short or unavailable storage was accepted")
            } catch (_: IllegalStateException) { }
            assertFalse(reset)
            assertFalse(recovery().exists())
            original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
        }
        // Even when the parent had room, the actual private root is checked
        // again after directory creation with no source changes on failure.
        try {
            HistoryPreservation.preserveThenReset(file(), recovery(), {},
                usableBytes = { if (it == temporary.root) required + 4096 else 0L }) { reset = true }
            fail("Unavailable destination space was accepted")
        } catch (_: IllegalStateException) { }
        assertFalse(reset)
        assertTrue(recovery().isDirectory && recovery().listFiles()!!.isEmpty())
        original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
    }

    @Test fun symlinkDestinationAndFifthPreservationAreRejectedWithoutDeletion() {
        val original = components()
        val other = temporary.newFolder("other")
        Files.createSymbolicLink(recovery().toPath(), other.toPath())
        var reset = false
        try {
            HistoryPreservation.preserveThenReset(file(), recovery(), {}, usableBytes = { Long.MAX_VALUE }) { reset = true }
            fail("Symlink recovery root was accepted")
        } catch (_: IllegalStateException) { }
        assertFalse(reset)
        assertTrue(other.listFiles()!!.isEmpty())
        assertTrue(Files.isSymbolicLink(recovery().toPath()))
        Files.delete(recovery().toPath()) // synthetic link owned by this test, not production cleanup
        val preserved = List(4) { HistoryPreservation.preserve(file(), recovery(), {}, usableBytes = { Long.MAX_VALUE }) }
        try {
            HistoryPreservation.preserveThenReset(file(), recovery(), {}, usableBytes = { Long.MAX_VALUE }) { reset = true }
            fail("Fifth recovery directory was accepted")
        } catch (_: IllegalStateException) { }
        assertFalse(reset)
        assertEquals(preserved.toSet(), recovery().listFiles()!!.toSet())
        for (directory in preserved) original.forEach { (path, bytes) ->
            assertArrayEquals(bytes, File(directory, path.name).readBytes())
        }
        original.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
    }
}
