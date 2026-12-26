package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Small synthetic files only: no model download, native call or user audio. */
class VoiceAssetStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val modelBytes = byteArrayOf(1, 3, 5, 7, 9)
    private val vadBytes = byteArrayOf(2, 4, 6)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val model = PinnedVoiceArtifact(
        VoiceAssetKind.WHISPER_SMALL, "fixture/model", "a".repeat(40),
        "fixture-small.bin", modelBytes.size.toLong(), sha(modelBytes)
    )
    private val vad = PinnedVoiceArtifact(
        VoiceAssetKind.SILERO_VAD, "fixture/vad", "b".repeat(40),
        "fixture-vad.bin", vadBytes.size.toLong(), sha(vadBytes)
    )
    private fun store() = VoiceAssetStore(model, vad)
    private fun target(root: File) = File(root, VoiceArtifactAdmission.DIRECTORY)

    private fun install(
        store: VoiceAssetStore,
        root: File,
        request: VoiceAssetInstallRequest = VoiceAssetInstallRequest()
    ) = store.installPrivatePair(root, true, request, { modelBytes.inputStream() }, { vadBytes.inputStream() })

    private fun acquire(store: VoiceAssetStore, root: File) =
        (store.acquireVerifiedLoad(root, true) as VoiceAssetLoadAdmission.Ready).lease

    @Test fun explicitOptInBeforeAnyFileOrProviderAccess() {
        val store = store()
        val root = File(temp.root, "not-created")
        val request = VoiceAssetInstallRequest()
        assertEquals(VoiceAssetInstallOutcome.NotOptedIn,
            store.installPrivatePair(root, false, request, { error("opened model") }, { error("opened VAD") }))
        assertEquals(VoiceAssetLoadAdmission.NotOptedIn, store.acquireVerifiedLoad(root, false))
        assertFalse(root.exists())
    }

    @Test fun publishBothAndHoldVerifiedLoadUntilSameWorkerFinishesNeverOverwrite() {
        val store = store()
        val root = temp.newFolder("private")
        assertEquals(VoiceAssetInstallOutcome.Installed, install(store, root))
        assertEquals(listOf(VoiceArtifactAdmission.DIRECTORY), root.list()!!.toList())
        assertEquals(VoiceArtifactStatus.VerifiedOnDisk, VoiceArtifactAdmission(model, vad).inspect(root, true))
        val lease = acquire(store, root)
        assertArrayEquals(modelBytes, lease.modelFile().readBytes())
        assertArrayEquals(vadBytes, lease.vadFile().readBytes())
        assertEquals(VoiceAssetLoadAdmission.Busy, store.acquireVerifiedLoad(root, true))
        assertEquals(VoiceAssetInstallOutcome.Busy,
            store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                { error("overwrite while load") }, { error("overwrite while load") }))
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertFalse(executor.submit(Callable { lease.finish(true) }).get(5, TimeUnit.SECONDS))
            assertEquals(VoiceAssetLoadAdmission.Busy, store.acquireVerifiedLoad(root, true))
        } finally { executor.shutdownNow() }
        assertTrue(lease.finish(true))
        assertEquals(VoiceAssetInstallOutcome.AlreadyInstalled,
            store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                { error("overwrite existing") }, { error("overwrite existing") }))
        val second = acquire(store, root)
        assertFalse(lease.finish(false)) // stale worker cannot poison replacement
        assertTrue(second.isActiveOnCurrentWorker())
        assertTrue(second.finish(true))
        assertArrayEquals(modelBytes, File(target(root), model.filename).readBytes())
    }

    @Test fun partialOrSameSizeWrongDigestAndOversizeNeverPublishAndCleanOwnStage() {
        val store = store()
        val root = temp.newFolder("private")
        for ((bytes, expected) in listOf(
            byteArrayOf(1) to VoiceArtifactStatus.WrongSize(model.kind),
            modelBytes.copyOf().apply { this[0] = 0 } to VoiceArtifactStatus.WrongDigest(model.kind),
            modelBytes + byteArrayOf(1, 2, 3) to VoiceArtifactStatus.WrongSize(model.kind)
        )) {
            var consumed = 0
            val result = store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                {
                    object : ByteArrayInputStream(bytes) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            val n = super.read(b, off, len)
                            if (n > 0) consumed += n
                            return n
                        }
                        override fun read(): Int {
                            val n = super.read()
                            if (n >= 0) consumed++
                            return n
                        }
                    }
                }, { vadBytes.inputStream() })
            assertEquals(VoiceAssetInstallOutcome.InvalidAsset(expected), result)
            assertTrue(consumed <= model.exactBytes + 1)
            assertFalse(target(root).exists())
            assertTrue(root.list()!!.isEmpty())
        }
        assertEquals(VoiceAssetInstallOutcome.Installed, install(store, root))
    }

    @Test fun cancelledBlockedProviderKeepsAssetLeaseUntilActualWriterReturns() {
        val store = store()
        val root = temp.newFolder("private")
        val entered = CountDownLatch(1)
        val allowRead = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val request = VoiceAssetInstallRequest()
        try {
            val result = executor.submit(Callable {
                store.installPrivatePair(root, true, request, {
                    object : ByteArrayInputStream(modelBytes) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            entered.countDown()
                            check(allowRead.await(5, TimeUnit.SECONDS))
                            return super.read(b, off, len)
                        }
                    }
                }, { vadBytes.inputStream() })
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(target(root).exists())
            assertEquals(VoiceArtifactStatus.Missing(vad.kind),
                VoiceArtifactAdmission(model, vad).inspect(root, true))
            assertTrue(request.cancel())
            assertEquals(VoiceAssetLoadAdmission.Busy, store.acquireVerifiedLoad(root, true))
            assertEquals(VoiceAssetInstallOutcome.Busy, install(store, root))
            assertFalse(result.isDone)
            allowRead.countDown()
            assertEquals(VoiceAssetInstallOutcome.Cancelled, result.get(5, TimeUnit.SECONDS))
            assertTrue(root.list()!!.isEmpty())
            assertEquals(VoiceAssetInstallOutcome.Installed, install(store, root))
        } finally {
            allowRead.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun finalDirectoryNeverVisibleUntilBothFilesAreVerifiedAndAtomicallyPublished() {
        val store = store()
        val root = temp.newFolder("private")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit(Callable {
                store.installPrivatePair(root, true, VoiceAssetInstallRequest(), {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    modelBytes.inputStream()
                }, { vadBytes.inputStream() })
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(target(root).exists())
            assertEquals(VoiceAssetLoadAdmission.Busy, store.acquireVerifiedLoad(root, true))
            release.countDown()
            assertEquals(VoiceAssetInstallOutcome.Installed, result.get(5, TimeUnit.SECONDS))
            assertTrue(File(target(root), model.filename).isFile)
            assertTrue(File(target(root), vad.filename).isFile)
            assertEquals(listOf(VoiceArtifactAdmission.DIRECTORY), root.list()!!.toList())
            assertTrue(acquire(store, root).finish(true))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun preexistingPartialInvalidOrSymlinkTargetsNeverTouched() {
        val store = store()
        val root = temp.newFolder("private")
        val outside = temp.newFolder("outside")
        File(outside, model.filename).writeBytes(modelBytes)
        Files.createSymbolicLink(target(root).toPath(), outside.toPath())
        assertEquals(VoiceAssetInstallOutcome.ExistingDestination(VoiceArtifactStatus.InvalidPath),
            store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                { error("opened model") }, { error("opened VAD") }))
        assertArrayEquals(modelBytes, File(outside, model.filename).readBytes())
        assertTrue(Files.isSymbolicLink(target(root).toPath()))
        assertTrue(target(root).delete())
        assertTrue(target(root).mkdir())
        File(target(root), model.filename).writeBytes(modelBytes)
        assertEquals(VoiceAssetInstallOutcome.ExistingDestination(VoiceArtifactStatus.Missing(vad.kind)),
            store.installPrivatePair(root, true, VoiceAssetInstallRequest(),
                { error("opened model") }, { error("opened VAD") }))
        assertArrayEquals(modelBytes, File(target(root), model.filename).readBytes())
        assertFalse(File(target(root), vad.filename).exists())
    }

    @Test fun destinationAppearingBeforePublicationIsPreservedWithoutReplacement() {
        val store = store()
        val root = temp.newFolder("private")
        val result = store.installPrivatePair(root, true, VoiceAssetInstallRequest(), {
            // Simulate an unrelated external path appearing during staging.
            // The store must refuse before atomic rename, not replace it.
            check(target(root).mkdir())
            File(target(root), "unrelated.keep").writeText("protected")
            modelBytes.inputStream()
        }, { vadBytes.inputStream() })
        assertEquals(VoiceAssetInstallOutcome.ExistingDestination(VoiceArtifactStatus.Missing(vad.kind)), result)
        assertEquals("protected", File(target(root), "unrelated.keep").readText())
        assertFalse(File(target(root), model.filename).exists())
        assertEquals(listOf(VoiceArtifactAdmission.DIRECTORY), root.list()!!.toList())
    }

    @Test fun uncertainStageCleanupPreservesForeignChildAndQuarantinesBothOperations() {
        val store = store()
        val root = temp.newFolder("private")
        lateinit var foreign: File
        val result = store.installPrivatePair(root, true, VoiceAssetInstallRequest(), {
            val stage = checkNotNull(root.listFiles()).single()
            foreign = File(File(stage, VoiceArtifactAdmission.DIRECTORY), "not-owned.keep")
            foreign.writeText("preserve")
            byteArrayOf(0).inputStream()
        }, { vadBytes.inputStream() })
        assertEquals(VoiceAssetInstallOutcome.CleanupUncertain, result)
        assertEquals("preserve", foreign.readText())
        assertFalse(target(root).exists())
        assertEquals(VoiceAssetLoadAdmission.Quarantined, store.acquireVerifiedLoad(root, true))
        assertEquals(VoiceAssetInstallOutcome.Quarantined, install(store, root))
    }

    @Test fun nativeCleanupFailureQuarantinesWithoutDeletingInstalledPair() {
        val store = store()
        val root = temp.newFolder("private")
        assertEquals(VoiceAssetInstallOutcome.Installed, install(store, root))
        val lease = acquire(store, root)
        assertTrue(lease.finish(false))
        assertFalse(lease.finish(true))
        assertEquals(VoiceAssetLoadAdmission.Quarantined, store.acquireVerifiedLoad(root, true))
        assertEquals(VoiceAssetInstallOutcome.Quarantined, install(store, root))
        assertArrayEquals(modelBytes, File(target(root), model.filename).readBytes())
        assertArrayEquals(vadBytes, File(target(root), vad.filename).readBytes())
    }

    @Test fun installCancellationLinearizesBeforeAtomicPublicationAndCannotReplay() {
        val before = VoiceAssetInstallRequest()
        assertTrue(before.start())
        assertTrue(before.cancel())
        assertFalse(before.beginPublication())
        assertFalse(before.start())
        val publishing = VoiceAssetInstallRequest()
        assertTrue(publishing.start())
        assertTrue(publishing.beginPublication())
        assertFalse(publishing.cancel())
        publishing.finished()
        assertFalse(publishing.start())
        assertFalse(publishing.cancel())
    }
}
