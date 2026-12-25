package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.MainActivity
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Disposable JNI fixture only, never a production speech model route. */
internal object WhisperSmallBridgeProbe {
    @JvmStatic external fun nativeIsIdle(): Boolean
    @JvmStatic external fun nativeVAD(vad: String, pcm: ShortArray): Int
    @JvmStatic external fun nativeDecode(
        model: String, language: String, pcm: ShortArray,
        cancellation: DictationCancellation, signal: WhisperEncoderSignal?, output: ByteArray
    ): Int
}

/** Test-only deterministic handshake; no user microphone or UI callback. */
class WhisperEncoderSignal {
    val entered = CountDownLatch(1)
    val continueEncoder = CountDownLatch(1)
    fun onEncoderStarted(): Boolean {
        entered.countDown()
        return continueEncoder.await(5, TimeUnit.SECONDS)
    }
}

class WhisperSmallBridgeFixtureTest {
    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) md.update(buffer, 0, n)
                }
            } finally { buffer.fill(0) }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun readPcm(file: File): ShortArray {
        check(file.length() == 337964L)
        val raw = file.readBytes()
        try {
            fun ascii(start: Int, size: Int) = String(raw, start, size, Charsets.US_ASCII)
            val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            check(ascii(0,4) == "RIFF" && ascii(8,4) == "WAVE" && ascii(12,4) == "fmt ")
            check(b.getInt(16) == 16 && b.getShort(20).toInt() == 1 && b.getShort(22).toInt() == 1)
            check(b.getInt(24) == 16000 && b.getInt(28) == 32000 && b.getShort(32).toInt() == 2 && b.getShort(34).toInt() == 16)
            check(ascii(36,4) == "data" && b.getInt(40) == raw.size - 44)
            b.position(44)
            // Deterministic first 2.56 seconds of the same pinned public WAV.
            // No accuracy claim is made from this deliberately reduced context.
            return ShortArray(40960) { b.short }
        } finally { raw.fill(0) }
    }

    private fun fixtureCapture(pcm: ShortArray) = BoundedPcm16Capture({
        var offset = 0
        object : Pcm16Source {
            override fun start() = Unit
            override fun read(destination: ShortArray, count: Int): Int {
                val n = minOf(count, pcm.size - offset)
                pcm.copyInto(destination, 0, offset, offset + n)
                offset += n
                return n
            }
            override fun close() = Unit
        }
    }, SystemClock::elapsedRealtime, maxSamples = pcm.size)

    @Test fun realVADExternalCancellationAndReducedContextDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null && OnDeviceLlamaEngine.isNativeLoaded)
        val llama = OnDeviceLlamaEngine(context)
        fun noLlmOwner() {
            // Separate test process: no Activity/VM/LiteRT session is started.
            check(MainActivity.activeInstance == null)
            check(!llama.isLoaded() && !llama.nativeIsLoaded())
        }
        noLlmOwner()
        System.loadLibrary("silentexec_whisper_small_bridge")
        check(WhisperSmallBridgeProbe.nativeIsIdle())
        val folder = File(context.filesDir, "whisper-jni-fixture")
        val vad = File(folder, "ggml-silero-v5.1.2.bin")
        val model = File(folder, "ggml-small-q5_1.bin")
        val wav = File(folder, "en_us-1904.wav")
        check(sha(vad) == "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf")
        check(model.length() == 190085487L && sha(model) == "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb")
        check(sha(wav) == "2534b7925ac5791bdac1687c3ccdde99ca390773db3f4eb8023119fd5d94e4a9")
        val speech = readPcm(wav)
        val silence = ShortArray(32000)
        val observedPcm = AtomicReference<ShortArray?>()
        val signal = AtomicReference<WhisperEncoderSignal?>()
        val nativeStatus = AtomicInteger(Int.MIN_VALUE)
        val permitHeld = AtomicBoolean(false)
        val admissions = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val nativeDecodeCalls = AtomicInteger(0)

        val bridge = LocalPcmDraftBridge(
            presence = { pcm, cancellation ->
                check(!cancellation.isCancelled())
                observedPcm.set(pcm)
                check(WhisperSmallBridgeProbe.nativeIsIdle())
                val status = WhisperSmallBridgeProbe.nativeVAD(vad.path, pcm)
                check(WhisperSmallBridgeProbe.nativeIsIdle())
                when (status) {
                    0 -> SpeechPresence.NO_SPEECH
                    1 -> SpeechPresence.SPEECH
                    else -> error("Native VAD fixture failed")
                }
            },
            reserveDecoder = {
                noLlmOwner()
                check(WhisperSmallBridgeProbe.nativeIsIdle() && network.activeNetwork == null)
                check(permitHeld.compareAndSet(false, true))
                admissions.incrementAndGet()
                AutoCloseable {
                    noLlmOwner()
                    check(WhisperSmallBridgeProbe.nativeIsIdle() && network.activeNetwork == null)
                    check(permitHeld.compareAndSet(true, false))
                    releases.incrementAndGet()
                }
            },
            decoder = LocalPcmDecoder { pcm, language, cancellation ->
                check(permitHeld.get())
                val code = if (language == LocalDictationLanguage.ARABIC) "ar" else "en"
                val bytes = ByteArray(16384)
                try {
                    nativeDecodeCalls.incrementAndGet()
                    val status = WhisperSmallBridgeProbe.nativeDecode(
                        model.path, code, pcm, cancellation, signal.get(), bytes
                    )
                    nativeStatus.set(status)
                    when {
                        status == 0 -> LocalDecodeOutcome.NoSpeech
                        status == -2 || status == -3 -> {
                            check(cancellation.isCancelled())
                            check(bytes.all { it == 0.toByte() })
                            LocalDecodeOutcome.Failed
                        }
                        status in 1..bytes.size -> {
                            val text = Charsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(bytes, 0, status)).toString()
                            check(text.length <= 4096)
                            LocalDecodeOutcome.Text(text)
                        }
                        else -> error("Native decode fixture failed")
                    }
                } finally { bytes.fill(0) }
            }
        )
        fun ticket(owner: LocalPcmDraftBridge.Owner, pcm: ShortArray) =
            (bridge.begin(owner, fixtureCapture(pcm), LocalDictationLanguage.ENGLISH)
                as LocalPcmDraftBridge.Admission.Accepted).ticket
        fun wipedAndIdle() {
            check(checkNotNull(observedPcm.get()).all { it == 0.toShort() })
            check(!permitHeld.get() && WhisperSmallBridgeProbe.nativeIsIdle())
            noLlmOwner()
            check(network.activeNetwork == null)
        }
        val worker = Executors.newSingleThreadExecutor()
        try {
            var owner = bridge.activateOwner()
            val negative = ticket(owner, silence)
            check(bridge.runWorker(negative))
            check(bridge.takeOutcome(owner, negative) == LocalDictationOutcome.NoSpeech)
            check(admissions.get() == 0 && releases.get() == 0 && nativeDecodeCalls.get() == 0)
            wipedAndIdle()
            Log.i("WhisperBridgeQA", "actual_vad_silence_no_decoder_pcm_wiped")

            val handshake = WhisperEncoderSignal()
            signal.set(handshake)
            val cancelled = ticket(owner, speech)
            try {
                val future = worker.submit(Callable { bridge.runWorker(cancelled) })
                check(handshake.entered.await(30, TimeUnit.SECONDS)) { "Encoder did not enter" }
                check(permitHeld.get() && !WhisperSmallBridgeProbe.nativeIsIdle())
                bridge.cancel(cancelled)
                val replacement = bridge.activateOwner()
                check(bridge.begin(replacement, fixtureCapture(speech), LocalDictationLanguage.ENGLISH)
                    == LocalPcmDraftBridge.Admission.Busy)
                check(bridge.takeOutcome(owner, cancelled) == null)
                handshake.continueEncoder.countDown()
                check(future.get(90, TimeUnit.SECONDS))
                check(nativeStatus.get() == -3) { "Expected native post-encoder cancellation status" }
                check(bridge.takeOutcome(replacement, cancelled) == null)
                check(admissions.get() == 1 && releases.get() == 1 && nativeDecodeCalls.get() == 1)
                wipedAndIdle()
                owner = replacement
                Log.i("WhisperBridgeQA", "actual_external_cancel_post_encoder_no_draft_permit_drained_pcm_wiped")
            } finally {
                handshake.continueEncoder.countDown()
                signal.set(null)
            }

            val normal = ticket(owner, speech)
            check(bridge.runWorker(normal))
            // Actual text exists but never print, persist, submit or compare it
            // to a reference here: this is reduced-context plumbing evidence.
            val draft = bridge.takeOutcome(owner, normal)
            check(draft is LocalDictationOutcome.Draft && draft.text.isNotBlank() &&
                draft.text.length <= 4096) { "Actual reduced-context decode produced no bounded draft" }
            check(nativeStatus.get() > 0 && bridge.takeOutcome(owner, normal) == null)
            check(admissions.get() == 2 && releases.get() == 2 && nativeDecodeCalls.get() == 2)
            wipedAndIdle()
            bridge.retireOwner(owner)
            Log.i("WhisperBridgeQA", "actual_reduced_context_editable_draft_consumed_once_pcm_wiped")
        } finally {
            worker.shutdownNow()
            speech.fill(0)
            silence.fill(0)
        }
    }
}
