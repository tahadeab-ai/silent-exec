package com.silentexec.android.ui

import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import com.silentexec.android.nlp.ProcessRuntimeOwnership
import com.silentexec.android.voice.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic PCM/files and fake native seam ONLY: no Whisper inference/ASR accuracy. */
class WhisperShortDraftTransactionTest {
    @get:Rule val temp = TemporaryFolder()
    private val modelBytes = byteArrayOf(1, 3, 5)
    private val vadBytes = byteArrayOf(2, 4)
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val model = PinnedVoiceArtifact(VoiceAssetKind.WHISPER_SMALL, "fixture/model",
        "a".repeat(40), "fixture.bin", modelBytes.size.toLong(), digest(modelBytes))
    private val vad = PinnedVoiceArtifact(VoiceAssetKind.SILERO_VAD, "fixture/vad",
        "b".repeat(40), "fixture-vad.bin", vadBytes.size.toLong(), digest(vadBytes))

    private inner class Harness(install: Boolean = true) {
        val folder = temp.newFolder()
        val store = VoiceAssetStore(model, vad)
        val epochs = VoiceForegroundEpochGate()
        val epoch = checkNotNull(epochs.resume())
        val owner = SessionRuntimeOwner(ProcessRuntimeOwnership(), Executor { it.run() }).also { check(it.tryAcquire()) }
        val releases = AtomicInteger()
        val finishes = AtomicInteger()
        val transition: ExclusiveVoiceRuntimeTransition
        init {
            if (install) assertEquals(VoiceAssetInstallOutcome.Installed,
                store.installPrivatePair(folder, true, VoiceAssetInstallRequest(),
                    { modelBytes.inputStream() }, { vadBytes.inputStream() }))
            lateinit var t: ExclusiveVoiceRuntimeTransition
            t = ExclusiveVoiceRuntimeTransition(
                work = checkNotNull(owner.reserveExclusive()),
                releaseResidentRuntimes = { releases.incrementAndGet(); Result.success(Unit) },
                onFinished = { epoch.detachCancellation(t); finishes.incrementAndGet() },
                ownerIsActive = { epochs.owns(epoch) },
                foregroundIdentity = epoch
            )
            assertTrue(epoch.bindCancellation(t, t::cancel))
            transition = t
        }
        fun assertBusy() {
            assertNull(owner.reserve())
            assertEquals(VoiceAssetLoadAdmission.Busy, store.acquireVerifiedLoad(folder, true))
        }
        fun assertReusable() {
            checkNotNull(owner.reserve()).close()
            val load = store.acquireVerifiedLoad(folder, true) as VoiceAssetLoadAdmission.Ready
            assertTrue(load.lease.finish(true))
            assertEquals(1, finishes.get())
        }
        fun create(native: ShortVoiceNativeCalls, pcm: ShortArray = shortPcm(), current: VoiceForegroundEpochGate.Epoch = epoch,
                   optIn: Boolean = true, delivery: () -> Boolean = { true }) =
            WhisperShortDraftTransaction.create(current, transition, optIn, pcm, LocalDictationLanguage.ARABIC,
                { store.acquireVerifiedLoad(folder, true) }, native, delivery)
    }

    private fun shortPcm() = ShortArray(1600) { 1234 }
    private fun run(tx: WhisperShortDraftTransaction) {
        val worker = Executors.newSingleThreadExecutor()
        try { assertTrue(worker.submit(Callable { tx.runWorker() }).get(5, TimeUnit.SECONDS)) }
        finally { worker.shutdownNow() }
    }

    private fun seam(
        idle: () -> Boolean = { true },
        vadCall: (String, ShortArray) -> Int = { _, _ -> 1 },
        decodeCall: (String, String, ShortArray, DictationCancellation, ByteArray) -> Int =
            { _, _, _, _, out -> "fixture draft".toByteArray().let { it.copyInto(out); it.size } }
    ) = object : ShortVoiceNativeCalls {
        override fun isIdle(): Boolean = idle()
        override fun vad(vadPath: String, pcm: ShortArray): Int = vadCall(vadPath, pcm)
        override fun decode(modelPath: String, language: String, pcm: ShortArray,
                            cancellation: DictationCancellation, output: ByteArray): Int =
            decodeCall(modelPath, language, pcm, cancellation, output)
    }

    @Test fun exactBothLeasesCoverIdleVadDecodeAndConfirmedCleanupOneShot() {
        val h = Harness()
        val original = shortPcm()
        val events = mutableListOf<String>()
        var observedPcm: ShortArray? = null
        var observedOutput: ByteArray? = null
        val bytes = "مسودة fixture".toByteArray(Charsets.UTF_8)
        val tx = checkNotNull(h.create(seam(
            idle = { h.assertBusy(); events += "idle"; true },
            vadCall = { path, pcm ->
                h.assertBusy(); events += "vad"
                assertArrayEquals(vadBytes, File(path).readBytes())
                assertArrayEquals(shortPcm(), pcm); assertNotSame(original, pcm); observedPcm = pcm; 1
            },
            decodeCall = { path, language, pcm, token, output ->
                h.assertBusy(); events += "decode"
                assertArrayEquals(modelBytes, File(path).readBytes())
                assertEquals("ar", language); assertSame(observedPcm, pcm); assertFalse(token.isCancelled())
                observedOutput = output; bytes.copyInto(output); bytes.size
            }
        ), original))
        assertTrue(original.all { it == 0.toShort() })
        assertNull(tx.takeOutcome(h.epoch))
        run(tx)
        assertEquals(listOf("idle", "vad", "idle", "decode", "idle", "idle"), events)
        assertTrue(checkNotNull(observedPcm).all { it == 0.toShort() })
        assertTrue(checkNotNull(observedOutput).all { it == 0.toByte() })
        assertEquals(ShortVoiceOutcome.Draft("مسودة fixture"), tx.takeOutcome(h.epoch))
        assertNull(tx.takeOutcome(h.epoch))
        assertFalse(tx.runWorker())
        assertEquals(1, h.releases.get())
        h.assertReusable()
    }

    @Test fun invalidSizeAndOptOutWipeWithoutNativeOrResidentRelease() {
        for ((size, optIn) in listOf(1599 to true, 40961 to true, 1600 to false)) {
            val h = Harness()
            val input = ShortArray(size) { 5 }
            assertNull(h.create(seam(idle = { error("unexpected JNI") }), input, optIn = optIn))
            assertTrue(input.all { it == 0.toShort() })
            assertEquals(0, h.releases.get())
            h.assertReusable()
        }
    }

    @Test fun wrongEpochDuplicateClaimAndPrestartStopNeverCancelOtherTransaction() {
        val h = Harness()
        val foreign = checkNotNull(VoiceForegroundEpochGate().resume())
        val wrong = shortPcm()
        assertNull(h.create(seam(), wrong, foreign))
        assertTrue(wrong.all { it == 0.toShort() })
        val tx = checkNotNull(h.create(seam(idle = { error("unexpected JNI") })))
        val duplicate = shortPcm()
        assertNull(h.create(seam(), duplicate))
        assertTrue(duplicate.all { it == 0.toShort() })
        assertFalse(h.transition.isCancelled())
        tx.cancel()
        assertFalse(tx.runWorker())
        assertNull(tx.takeOutcome(h.epoch))
        assertEquals(0, h.releases.get())
        h.assertReusable()
    }

    @Test fun missingAssetsNeverReleaseResidentModelOrCallNative() {
        val h = Harness(install = false)
        val tx = checkNotNull(h.create(seam(idle = { error("unexpected JNI") })))
        run(tx)
        assertEquals(ShortVoiceOutcome.Failed(ShortVoiceFailure.ASSETS), tx.takeOutcome(h.epoch))
        assertEquals(0, h.releases.get())
        checkNotNull(h.owner.reserve()).close()
    }

    @Test fun noSpeechCannotDecodeAndStillProvesIdleCleanup() {
        val h = Harness()
        var observed: ShortArray? = null
        val tx = checkNotNull(h.create(seam(
            idle = { h.assertBusy(); true },
            vadCall = { _, pcm -> observed = pcm; 0 },
            decodeCall = { _, _, _, _, _ -> error("no speech") }
        )))
        run(tx)
        assertEquals(ShortVoiceOutcome.NoSpeech, tx.takeOutcome(h.epoch))
        assertTrue(checkNotNull(observed).all { it == 0.toShort() })
        h.assertReusable()
    }

    @Test fun malformedUtf8AndOverlongDraftAndInvalidNativeLengthAreRejectedAndWiped() {
        for (bytes in listOf(byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf(65, 0), ByteArray(4097) { 65 }, ByteArray(16385) { 65 })) {
            val h = Harness()
            var observed: ByteArray? = null
            val tx = checkNotNull(h.create(seam(decodeCall = { _, _, _, _, output ->
                observed = output; bytes.copyInto(output, endIndex = minOf(bytes.size, output.size)); bytes.size
            })))
            run(tx)
            assertEquals(ShortVoiceOutcome.Failed(ShortVoiceFailure.INVALID_TEXT), tx.takeOutcome(h.epoch))
            assertTrue(checkNotNull(observed).all { it == 0.toByte() })
            h.assertReusable()
        }
    }

    @Test fun pauseDuringVadRetainsBothLeasesAndDoesNotDecode() {
        val h = Harness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        var observed: ShortArray? = null
        val tx = checkNotNull(h.create(seam(
            idle = { h.assertBusy(); true },
            vadCall = { _, pcm ->
                observed = pcm; entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                assertTrue(pcm.all { it == 1234.toShort() }); 1
            },
            decodeCall = { _, _, _, _, _ -> error("cancelled VAD may not decode") }
        )))
        try {
            val operation = worker.submit(Callable { tx.runWorker() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            h.epochs.pause(h.epoch)
            h.assertBusy()
            assertEquals(0, h.finishes.get())
            assertNull(tx.takeOutcome(h.epoch))
            release.countDown()
            assertTrue(operation.get(5, TimeUnit.SECONDS))
            assertTrue(checkNotNull(observed).all { it == 0.toShort() })
            assertNull(tx.takeOutcome(h.epoch))
            h.assertReusable()
        } finally { release.countDown(); worker.shutdownNow() }
    }

    @Test fun cancelDuringDecodeSuppressesLateTextRetainsBothLeasesAndWipesBuffers() {
        val h = Harness()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        var observedPcm: ShortArray? = null
        var observedBytes: ByteArray? = null
        val tx = checkNotNull(h.create(seam(
            idle = { h.assertBusy(); true },
            decodeCall = { _, _, pcm, token, bytes ->
                observedPcm = pcm; observedBytes = bytes
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                assertTrue(token.isCancelled()); assertTrue(pcm.all { it == 1234.toShort() })
                bytes[0] = 65; 1
            }
        )))
        try {
            val operation = worker.submit(Callable { tx.runWorker() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            tx.cancel()
            h.assertBusy()
            assertEquals(0, h.finishes.get())
            release.countDown()
            assertTrue(operation.get(5, TimeUnit.SECONDS))
            assertTrue(checkNotNull(observedPcm).all { it == 0.toShort() })
            assertTrue(checkNotNull(observedBytes).all { it == 0.toByte() })
            assertNull(tx.takeOutcome(h.epoch))
            h.assertReusable()
        } finally { release.countDown(); worker.shutdownNow() }
    }

    @Test fun priorIdleFailureAndNativeExceptionQuarantineBothEvenIfFinalProbeIdle() {
        for (throwNative in listOf(false, true)) {
            val h = Harness()
            var idleCount = 0
            val tx = checkNotNull(h.create(seam(
                idle = { ++idleCount; throwNative || idleCount > 1 },
                vadCall = { _, _ -> throw IllegalStateException("fixture only") },
                decodeCall = { _, _, _, _, _ -> error("never decode") }
            )))
            run(tx)
            assertEquals(ShortVoiceOutcome.Failed(ShortVoiceFailure.CLEANUP), tx.takeOutcome(h.epoch))
            assertNull(h.owner.reserve())
            assertEquals(VoiceAssetLoadAdmission.Quarantined, h.store.acquireVerifiedLoad(h.folder, true))
            assertEquals(1, h.finishes.get())
        }
    }

    @Test fun completedDraftRequiresCurrentDeliveryAndPauseClearsIt() {
        val h = Harness()
        var delivery = false
        val tx = checkNotNull(h.create(seam(), delivery = { delivery }))
        run(tx)
        assertNull(tx.takeOutcome(h.epoch))
        delivery = true
        h.epochs.pause(h.epoch)
        assertNull(tx.takeOutcome(h.epoch))
        assertNull(tx.takeOutcome(checkNotNull(h.epochs.resume())))
        h.assertReusable()
    }
}
