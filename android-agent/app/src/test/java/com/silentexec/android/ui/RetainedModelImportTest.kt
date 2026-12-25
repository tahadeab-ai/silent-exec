package com.silentexec.android.ui

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.InMemorySharedPreferences
import com.silentexec.android.net.installNewModelFile
import com.silentexec.android.nlp.GgufFileStamp
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicBoolean

class RetainedModelImportTest {
    @Test fun selectionEpochDetectsAwayAndBackAcrossSettingsInstancesButNotSameValue() {
        val preferences = InMemorySharedPreferences()
        val first = AppSettings(injectedPrefs = preferences)
        val second = AppSettings(injectedPrefs = preferences)
        first.activeModelFile = "first.gguf"
        val initial = first.modelSelectionStamp()
        second.activeModelFile = "first.gguf"
        assertEquals(initial, second.modelSelectionStamp())
        second.inferenceSource = InferenceSource.OPENAI_COMPAT
        second.inferenceSource = InferenceSource.OFFLINE
        second.activeModelFile = "other.gguf"
        second.activeModelFile = "first.gguf"
        val later = first.modelSelectionStamp()
        assertEquals(initial.activeModelFile, later.activeModelFile)
        assertEquals(initial.inferenceSource, later.inferenceSource)
        assertTrue(later.revision > initial.revision)
        assertNotEquals(initial, later)
    }

    @Test fun retainedResultBelongsOnlyToItsRequestAndCanBeConsumedOnce() {
        val owner = RetainedModelImport()
        val selection = AppSettings().modelSelectionStamp()
        val request = checkNotNull(owner.begin(selection))
        assertNull(owner.begin(selection))
        val installed = RetainedModelImport.Outcome.Installed(request, File("fixture.gguf"),
            GgufFileStamp("fixture.gguf", 1, FileTime.fromMillis(0), null))
        owner.complete(request, installed)
        assertSame(installed, owner.outcome.value)
        assertNull(owner.begin(selection))
        assertNull(owner.take(installed.copy()))
        assertSame(installed, owner.take(installed))
        assertNull(owner.take(installed))
        val next = checkNotNull(owner.begin(selection))
        owner.complete(request, installed)
        assertNull(owner.outcome.value)
        assertNull(owner.begin(selection))
        owner.discardUnstarted(next)
        assertNotNull(owner.begin(selection))
    }

    @Test fun retirementCancelsWorkerAndDiscardsOutcomeAndCleanupFailureStaysBlocked() {
        val selection = AppSettings().modelSelectionStamp()
        val retiredOwner = RetainedModelImport()
        val request = checkNotNull(retiredOwner.begin(selection))
        retiredOwner.retire()
        assertTrue(request.isCancelled())
        retiredOwner.complete(request, RetainedModelImport.Outcome.Failed(request, false))
        assertNull(retiredOwner.outcome.value)
        assertNull(retiredOwner.begin(selection))

        val owner = RetainedModelImport()
        val failed = checkNotNull(owner.begin(selection))
        val outcome = RetainedModelImport.Outcome.Failed(failed, true)
        owner.complete(failed, outcome)
        assertSame(outcome, owner.take(outcome))
        assertTrue(owner.isCleanupBlocked())
        assertNull(owner.begin(selection))
    }

    @Test fun fileIsVisibleOnlyAfterSuccessfulCopyAndExistingModelIsPreserved() {
        val directory = Files.createTempDirectory("retained-import-test").toFile()
        try {
            val bytes = "synthetic fixture".toByteArray()
            val target = installNewModelFile(directory, "fixture.gguf", { false }) { bytes.inputStream() }
            assertArrayEquals(bytes, target.readBytes())
            assertTrue(runCatching {
                installNewModelFile(directory, target.name, { false }) { error("Existing destination opened source") }
            }.isFailure)
            assertArrayEquals(bytes, target.readBytes())
            assertEquals(listOf(target.name), directory.list()!!.toList())
        } finally { directory.deleteRecursively() }
    }

    @Test fun failedOrCancelledCopyRemovesStagingAndNeverInstallsPartial() {
        val directory = Files.createTempDirectory("retained-import-failure").toFile()
        try {
            val failed = object : InputStream() {
                override fun read(): Int = throw IOException("fixture read failure")
            }
            assertTrue(runCatching {
                installNewModelFile(directory, "failed.gguf", { false }) { failed }
            }.isFailure)
            assertTrue(directory.list()!!.isEmpty())

            val cancelled = AtomicBoolean(false)
            val input = object : InputStream() {
                override fun read(): Int {
                    cancelled.set(true)
                    return 1
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    buffer[offset] = 1
                    cancelled.set(true)
                    return 1
                }
            }
            assertTrue(runCatching {
                installNewModelFile(directory, "cancelled.gguf", cancelled::get) { input }
            }.isFailure)
            assertTrue(directory.list()!!.isEmpty())
        } finally { directory.deleteRecursively() }
    }
}
