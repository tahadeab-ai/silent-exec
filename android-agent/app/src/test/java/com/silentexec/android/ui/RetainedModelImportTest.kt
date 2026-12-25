package com.silentexec.android.ui

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.InMemorySharedPreferences
import com.silentexec.android.net.installNewModelFile
import com.silentexec.android.net.ModelImportTransferGate
import com.silentexec.android.net.ModelDownloader
import com.silentexec.android.net.stageModelImport
import com.silentexec.android.net.publishStagedModelImport
import com.silentexec.android.net.localImportedModelReleases
import com.silentexec.android.nlp.ProcessRuntimeOwnership
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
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
    @Test fun pendingProviderStageAndUnconsumedOutcomeBlockExclusiveVoiceAdmission() {
        val owner = RetainedModelImport()
        val selection = AppSettings().modelSelectionStamp()
        assertFalse(owner.hasPendingRequestOrOutcome())
        val request = checkNotNull(owner.begin(selection))
        // This stage intentionally owns no process runtime work lease.
        assertTrue(owner.hasPendingRequestOrOutcome())
        val installed = RetainedModelImport.Outcome.Installed(request, File("fixture.gguf"),
            GgufFileStamp("fixture.gguf", 1, FileTime.fromMillis(0), null))
        owner.complete(request, installed)
        assertTrue(owner.hasPendingRequestOrOutcome())
        assertNull(owner.take(installed.copy()))
        assertTrue(owner.hasPendingRequestOrOutcome())
        assertSame(installed, owner.take(installed))
        assertFalse(owner.hasPendingRequestOrOutcome())
        val abandoned = checkNotNull(owner.begin(selection))
        owner.discardUnstarted(abandoned)
        assertFalse(owner.hasPendingRequestOrOutcome())

        // A retired provider stage may still be running in private staging.
        // Its successor must not inherit that stale owner's voice fence.
        val stale = checkNotNull(owner.begin(selection))
        owner.retire()
        assertTrue(stale.isCancelled())
        assertFalse(owner.hasPendingRequestOrOutcome())
        val successor = RetainedModelImport()
        assertFalse(successor.hasPendingRequestOrOutcome())
        owner.complete(stale, RetainedModelImport.Outcome.Failed(stale, false))
        assertFalse(successor.hasPendingRequestOrOutcome())
    }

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
    @Test fun blockedProviderStageDoesNotRetainRuntimeOwnerOrPublishAfterCancellation() {
        val root = Files.createTempDirectory("isolated-model-stage").toFile()
        val gate = ProcessRuntimeOwnership()
        val direct = java.util.concurrent.Executor { it.run() }
        val oldOwner = SessionRuntimeOwner(gate, direct)
        val successor = SessionRuntimeOwner(gate, direct)
        val requestOwner = RetainedModelImport()
        val request = checkNotNull(requestOwner.begin(AppSettings().modelSelectionStamp()))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outcome = AtomicReference<Result<*>>()
        assertTrue(oldOwner.tryAcquire())
        assertTrue(ModelImportTransferGate.tryEnter())
        val worker = thread {
            try {
                outcome.set(runCatching {
                    stageModelImport(root, "blocked.gguf", request::isCancelled) {
                        object : InputStream() {
                            override fun read(): Int {
                                entered.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                                return 1
                            }
                        }
                    }
                })
            } finally { ModelImportTransferGate.leave() }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(ModelImportTransferGate.tryEnter())
            assertTrue(oldOwner.retire({ requestOwner.retire() }, { Result.success(Unit) }))
            assertTrue(successor.tryAcquire())
            assertTrue(request.isCancelled())
            assertFalse(requestOwner.isCurrent(request))
            assertTrue(ModelImportTransferGate.isOccupied())
            assertFalse(File(root, "blocked.gguf").exists())
        } finally {
            release.countDown()
            worker.join(6_000)
        }
        try {
            assertFalse(worker.isAlive)
            assertTrue(checkNotNull(outcome.get()).isFailure)
            assertFalse(ModelImportTransferGate.isOccupied())
            assertFalse(File(root, "blocked.gguf").exists())
            assertTrue(File(root, ".model-import-staging").list()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun stagingAndShortPublicationPreserveCollisionAndListLocalOnlyCards() {
        val root = Files.createTempDirectory("staged-model-inventory").toFile()
        try {
            val bytes = "GGUF synthetic".toByteArray()
            val staged = stageModelImport(root, "z.gguf", { false }) { bytes.inputStream() }
            val downloader = ModelDownloader(root)
            assertTrue(downloader.listDownloadedModels().isEmpty())
            assertFalse(File(root, "z.gguf").exists())
            val installed = publishStagedModelImport(root, staged, { false })
            assertArrayEquals(bytes, installed.readBytes())
            staged.discard()
            val collision = stageModelImport(root, "z.gguf", { false }) { "other".byteInputStream() }
            try {
                assertTrue(runCatching { publishStagedModelImport(root, collision, { false }) }.isFailure)
                assertArrayEquals(bytes, installed.readBytes())
            } finally { collision.discard() }
            val changed = stageModelImport(root, "changed.gguf", { false }) { bytes.inputStream() }
            try {
                changed.file.appendText("changed")
                assertTrue(runCatching { publishStagedModelImport(root, changed, { false }) }.isFailure)
                assertFalse(File(root, "changed.gguf").exists())
            } finally { changed.discard() }
            File(root, "a.task").writeText("fixture")
            File(root, "b.litertlm").writeText("fixture")
            File(root, "empty.gguf").createNewFile()
            File(root, "hidden.part").writeText("fixture")
            Files.createSymbolicLink(File(root, "link.gguf").toPath(), installed.toPath())
            val files = downloader.listDownloadedModels()
            assertEquals(listOf("a.task", "b.litertlm", "z.gguf"), files.map { it.name })
            val local = localImportedModelReleases(files, setOf("b.litertlm"))
            assertEquals(listOf("a.task", "z.gguf"), local.map { it.filename })
            assertTrue(local.all { it.downloadUrl.isBlank() && it.checksumsUrl == null && it.sizeBytes > 0 })
        } finally { root.deleteRecursively() }
    }
}
