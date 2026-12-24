package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.KvCacheQuant
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Test-only JNI wrapper; never a product speech path. */
object WhisperLifecycleProbe {
    @JvmStatic external fun nativeContextLifecycle(vad: String, model: String, pcm: FloatArray): Boolean
}

class WhisperJniLifecycleFixtureTest {
    private fun sha(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var count = input.read(buffer)
            while (count >= 0) {
                if (count > 0) md.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun readPcm(file: File): FloatArray {
        check(file.length() == 337964L)
        val raw = file.readBytes()
        fun ascii(start: Int, size: Int) = String(raw, start, size, Charsets.US_ASCII)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        check(ascii(0,4) == "RIFF" && ascii(8,4) == "WAVE" && ascii(12,4) == "fmt ")
        check(b.getInt(16) == 16 && b.getShort(20).toInt() == 1 && b.getShort(22).toInt() == 1)
        check(b.getInt(24) == 16000 && b.getInt(28) == 32000 && b.getShort(32).toInt() == 2 && b.getShort(34).toInt() == 16)
        check(ascii(36,4) == "data" && b.getInt(40) == raw.size - 44)
        b.position(44)
        return FloatArray((raw.size - 44)/2) { b.short.toFloat()/32768f }
    }

    private fun stage(marker: String) = Log.i("WhisperLifecycleQA", marker)

    @Test
    fun whisperAndLlamaContextsInitializeAndReleaseSequentially() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val net = context.getSystemService(ConnectivityManager::class.java)
        check(net.activeNetwork == null && OnDeviceLlamaEngine.isNativeLoaded)
        val llama = OnDeviceLlamaEngine(context)
        fun ensureUnloaded() = check(!llama.isLoaded() && !llama.nativeIsLoaded() && llama.nativeGetModelTrainCtx() == 0)
        ensureUnloaded()
        System.loadLibrary("silentexec_whisper_probe")
        ensureUnloaded()
        stage("both_jni_libraries_loaded_no_model")

        val folder = File(context.filesDir, "whisper-jni-fixture")
        val vad = File(folder, "ggml-silero-v5.1.2.bin")
        val model = File(folder, "ggml-tiny-q5_1.bin")
        val gguf = File(folder, "ci-smollm2.gguf")
        val wav = File(folder, "en_us-1904.wav")
        check(sha(vad) == "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf")
        check(model.length() == 32152673L && sha(model) == "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7")
        check(sha(gguf) == "bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169")
        val pcmSha = File(folder, "en_us-1904.pcm.sha256").readText().trim()
        check(Regex("[0-9a-f]{64}").matches(pcmSha) && sha(wav) == pcmSha)
        val pcm = readPcm(wav)
        check(pcm.size == 168960 && net.activeNetwork == null)
        stage("exact_fixture_hashes_verified")
        check(WhisperLifecycleProbe.nativeContextLifecycle(vad.path, model.path, pcm))
        ensureUnloaded()
        check(net.activeNetwork == null)
        stage("whisper_first_return_no_llama")

        try {
            check(llama.loadModel(gguf, threads = 2, nCtx = 2048, kvQuant = KvCacheQuant.Q8_0))
            check(llama.isLoaded() && llama.nativeIsLoaded() && llama.nativeGetModelTrainCtx() > 0)
            stage("llama_context_initialized_after_whisper_release")
            val reply = llama.generateChatStream(
                "<|im_start|>user\nSay hello.<|im_end|>\n<|im_start|>assistant\n",
                maxTokens = 16, temperature = 0f, expectAraReason = false
            ) {}.getOrThrow()
            check(reply.isNotBlank() && net.activeNetwork == null)
            stage("llama_actual_generation_succeeded")
        } finally {
            llama.releaseForBackendSwitch().getOrThrow()
        }
        ensureUnloaded()
        stage("llama_context_released")
        check(WhisperLifecycleProbe.nativeContextLifecycle(vad.path, model.path, pcm))
        ensureUnloaded()
        check(net.activeNetwork == null)
        stage("whisper_second_return_no_llama")
        stage("same_process_context_lifecycle_verified_offline")
    }
}
