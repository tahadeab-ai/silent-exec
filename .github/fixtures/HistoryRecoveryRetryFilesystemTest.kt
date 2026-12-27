package com.silentexec.android

import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.HistoryPreservation
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** Test-only synthetic private files: no real chat or device account is read. */
class HistoryRecoveryRetryFilesystemTest {
    @Test fun androidFsyncAtomicPromotionAndRetriesKeepEveryOriginalAndArchive() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = File(context.noBackupFilesDir, "history-retry-fixture-${UUID.randomUUID()}")
        check(fixture.mkdir())
        val source = File(fixture, "synthetic_history.json")
        val originals = linkedMapOf(
            source to byteArrayOf(0xff.toByte(), 1, 2),
            File(source.path + ".bak") to "{broken backup".toByteArray(),
            File(source.path + ".new") to "synthetic pending".toByteArray())
        val root = File(fixture, "preserved")
        fun sync(dir: File) {
            check(Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS))
            val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        }
        fun bytesAt(dir: File) {
            originals.forEach { (path, bytes) -> assertArrayEquals(bytes, File(dir, path.name).readBytes()) }
        }
        fun sourceUnchanged() = originals.forEach { (path, bytes) -> assertArrayEquals(bytes, path.readBytes()) }
        try {
            originals.forEach { (path, bytes) -> path.writeBytes(bytes) }
            val prior = HistoryPreservation.preserve(source, root, ::sync)
            bytesAt(prior)
            var reset = false
            repeat(5) {
                try {
                    HistoryPreservation.preserveThenReset(source, root, { dir ->
                        sync(dir)
                        if (dir.name.startsWith("pending-history-")) throw IOException("injected staging failure")
                    }) { reset = true }
                    fail("Reset permitted after injected staging failure")
                } catch (_: IOException) { }
                assertFalse(reset)
                sourceUnchanged()
                bytesAt(prior)
                assertEquals(setOf(prior), root.listFiles()!!.toSet())
            }
            Log.i("HistoryRetryFixture", "HISTORY_ANDROID_FIVE_STAGE_FAILURES_NO_SLOT_SPENT")
            var pending: File? = null
            repeat(5) {
                try {
                    HistoryPreservation.preserveThenReset(source, root, { dir ->
                        sync(dir)
                        if (dir == root && root.listFiles()!!.count { it.name.startsWith("history-") } == 2) {
                            throw IOException("injected postpromotion failure")
                        }
                    }) { reset = true }
                    fail("Reset permitted after injected final sync failure")
                } catch (_: IOException) { }
                assertFalse(reset)
                val retained = root.listFiles()!!.single { it.name.startsWith("pending-history-") }
                if (pending != null) assertEquals(pending, retained)
                pending = retained
                assertEquals(setOf(prior, retained), root.listFiles()!!.toSet())
                sourceUnchanged()
                bytesAt(prior)
                bytesAt(retained)
            }
            Log.i("HistoryRetryFixture", "HISTORY_ANDROID_FIVE_FINAL_FAILURES_ONE_PENDING_COPY")
            val recovered = HistoryPreservation.preserveThenReset(source, root, ::sync) {
                sourceUnchanged()
                bytesAt(prior)
                val atom = AtomicFile(source)
                val stream = atom.startWrite()
                try {
                    stream.write("[]".toByteArray())
                    atom.finishWrite(stream)
                } catch (e: Exception) {
                    atom.failWrite(stream)
                    throw e
                }
                sync(fixture)
                reset = true
            }
            assertTrue(reset)
            assertEquals(requireNotNull(pending).name.removePrefix("pending-"), recovered.name)
            assertEquals(setOf(prior, recovered), root.listFiles()!!.toSet())
            bytesAt(prior)
            bytesAt(recovered)
            assertEquals("[]", HistoryPreservation.readCommitted(source))
            Log.i("HistoryRetryFixture", "HISTORY_ANDROID_VERIFIED_PROMOTION_THEN_ATOMIC_RESET")
        } finally {
            // Only the UUID test fixture created by this test is cleaned.
            check(fixture.parentFile == context.noBackupFilesDir)
            fixture.deleteRecursively()
        }
    }
}
