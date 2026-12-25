package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Disposable instrumentation: observes actual VAD and reduced-context post-encoder abort, not ASR quality. */
object WhisperSmallProbe {
    @JvmStatic external fun nativeVADAndAbort(vad: String, model: String, pcm: ShortArray): Int
}

class WhisperSmallAbortFixtureTest {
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
            // Same known public speech, deterministically take first 10 seconds.
            return ShortArray(BoundedPcm16Capture.MAX_SAMPLES) { b.short }
        } finally { raw.fill(0) }
    }

    @Test fun smallVADRejectsSilenceAndActualComputeAborts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val net = context.getSystemService(ConnectivityManager::class.java)
        check(net.activeNetwork == null && OnDeviceLlamaEngine.isNativeLoaded)
        val llama = OnDeviceLlamaEngine(context)
        fun unloaded() = check(!llama.isLoaded() && !llama.nativeIsLoaded())
        unloaded()
        System.loadLibrary("silentexec_whisper_small_probe")
        val folder = File(context.filesDir, "whisper-jni-fixture")
        val vad = File(folder, "ggml-silero-v5.1.2.bin")
        val model = File(folder, "ggml-small-q5_1.bin")
        val wav = File(folder, "en_us-1904.wav")
        val missing = File(folder, "intentionally-missing.bin")
        check(!missing.exists())
        check(sha(vad) == "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf")
        check(model.length() == 190085487L && sha(model) == "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb")
        check(sha(wav) == "2534b7925ac5791bdac1687c3ccdde99ca390773db3f4eb8023119fd5d94e4a9")
        val silence = ShortArray(BoundedPcm16Capture.SAMPLE_RATE * 2)
        val speech = readPcm(wav)
        try {
            check(WhisperSmallProbe.nativeVADAndAbort(vad.path, missing.path, silence) == 1)
            Log.i("WhisperSmallQA", "silence_rejected_without_model")
            // Actual public PCM enters whisper_full. The bridge aborts when
            // the reduced-context encoder invokes the real callback after its graph; no transcript is emitted.
            val result = WhisperSmallProbe.nativeVADAndAbort(vad.path, model.path, speech)
            check(result == 2) { "Native compute abort path status: " + result }
            Log.i("WhisperSmallQA", "small_reduced_context_post_encoder_abort_returned")
            check(WhisperSmallProbe.nativeVADAndAbort(vad.path, missing.path, silence) == 1)
            unloaded()
            check(net.activeNetwork == null)
            Log.i("WhisperSmallQA", "vad_reusable_after_abort_offline")
        } finally { speech.fill(0); silence.fill(0) }
    }
}
