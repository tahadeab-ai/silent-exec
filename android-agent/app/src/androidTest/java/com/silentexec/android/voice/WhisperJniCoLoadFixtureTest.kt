package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.KvCacheQuant
import org.json.JSONArray
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.min

/** Test-only wrapper for a private isolated library, never a product voice route. */
object WhisperAbiProbe {
    @JvmStatic external fun nativeTranscribe(vad: String, model: String, language: String, pcm: FloatArray): ByteArray?
}

class WhisperJniCoLoadFixtureTest {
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
        check(file.length() in 45L..(30 * 16000 * 2 + 44).toLong())
        val raw = file.readBytes()
        fun ascii(start: Int, size: Int) = String(raw, start, size, Charsets.US_ASCII)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        check(ascii(0,4) == "RIFF" && ascii(8,4) == "WAVE" && ascii(12,4) == "fmt ")
        check(b.getInt(16) == 16 && b.getShort(20).toInt() == 1 && b.getShort(22).toInt() == 1)
        check(b.getInt(24) == 16000 && b.getInt(28) == 32000 && b.getShort(32).toInt() == 2 && b.getShort(34).toInt() == 16)
        check(ascii(36,4) == "data" && b.getInt(40) == raw.size - 44 && (raw.size - 44)%2 == 0)
        b.position(44)
        return FloatArray((raw.size - 44)/2) { b.short.toFloat()/32768f }
    }

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .replace(Regex("[\\p{M}ـ]"), "")
            .replace(Regex("[\\p{P}\\p{S}\\p{C}]"), " ")
            .trim().replace(Regex("\\s+"), " ")

    private fun <T> distance(a: List<T>, b: List<T>): Int {
        var row = IntArray(b.size + 1) { it }
        a.forEachIndexed { i, x ->
            val next = IntArray(b.size + 1)
            next[0] = i + 1
            b.forEachIndexed { j, y ->
                next[j + 1] = min(min(row[j + 1] + 1, next[j] + 1), row[j] + if (x == y) 0 else 1)
            }
            row = next
        }
        return row.last()
    }

    @Test
    fun localArabicEnglishSpeechAndLlamaRunSequentiallyWithoutNetwork() {
        Log.i("WhisperJniQA", "stage=start")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.silentexec.android.debug")
        val net = context.getSystemService(ConnectivityManager::class.java)
        check(net.activeNetwork == null)
        check(OnDeviceLlamaEngine.isNativeLoaded)
        val llama = OnDeviceLlamaEngine(context)
        check(!llama.nativeIsLoaded() && llama.nativeGetModelTrainCtx() == 0)
        Log.i("WhisperJniQA", "stage=load_whisper_jni")
        System.loadLibrary("silentexec_whisper_probe")
        Log.i("WhisperJniQA", "stage=loaded_whisper_jni")
        check(!llama.nativeIsLoaded())

        val folder = File(context.filesDir, "whisper-jni-fixture")
        val vad = File(folder, "ggml-silero-v5.1.2.bin")
        val model = File(folder, "ggml-tiny-q5_1.bin")
        val gguf = File(folder, "ci-smollm2.gguf")
        check(sha(vad) == "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf")
        check(model.length() == 32152673L && sha(model) == "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7")
        check(sha(gguf) == "bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169")

        Log.i("WhisperJniQA", "stage=hashes_verified")
        // Deliberately absent decoder model: a valid zero segment VAD result
        // must return empty bytes without trying to load or decode it.
        val absent = File(folder, "missing-model.bin")
        check(!absent.exists())
        val silence = FloatArray(16000 * 5)
        for (lang in listOf("ar", "en")) {
            Log.i("WhisperJniQA", "stage=silence_start lang=$lang")
            val empty = WhisperAbiProbe.nativeTranscribe(vad.path, absent.path, lang, silence)
            check(empty != null && empty.isEmpty())
            check(WhisperAbiProbe.nativeTranscribe(vad.path, model.path, "invalid", silence) == null)
            check(WhisperAbiProbe.nativeTranscribe(vad.path, model.path, lang, floatArrayOf(Float.NaN)) == null)
            Log.i("WhisperJniQA", "stage=silence_end lang=$lang")
        }
        Log.i("WhisperJniQA", "silence_rejected_before_missing_decoder_both_languages")
        val cases = JSONArray(File(folder, "cases.json").readText())
        check(cases.length() == 2)
        for (i in 0 until cases.length()) {
            val row = cases.getJSONObject(i)
            val language = row.getString("language")
            val id = row.getString("id")
            check((language == "ar_eg" && id == "1993") || (language == "en_us" && id == "1904"))
            val lang = language.substringBefore('_')
            val wav = File(folder,row.getString("file"))
            check(sha(wav) == row.getString("pcm_sha256"))
            val pcm = readPcm(wav)
            Log.i("WhisperJniQA", "stage=decode_start lang=$lang")
            val started = android.os.SystemClock.elapsedRealtime()
            val bytes = checkNotNull(WhisperAbiProbe.nativeTranscribe(vad.path, model.path, lang, pcm))
            Log.i("WhisperJniQA", "stage=decode_end lang=$lang")
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val hyp = normalize(text)
            val ref = normalize(row.getString("reference"))
            check(hyp.isNotBlank() && ref.isNotBlank())
            if (lang == "ar") check(Regex("[\\u0600-\\u06FF]").containsMatchIn(hyp))
            else check(Regex("[a-z]").containsMatchIn(hyp))
            val words = ref.split(" ")
            val wordEdits = distance(words, hyp.split(" "))
            val chars = ref.replace(" ", "").toList()
            val charEdits = distance(chars, hyp.replace(" ", "").toList())
            check(!llama.nativeIsLoaded() && net.activeNetwork == null)
            Log.i("WhisperJniQA", "language=$lang word_edits=$wordEdits words=${words.size} char_edits=$charEdits chars=${chars.size} wall_ms=${android.os.SystemClock.elapsedRealtime()-started}")
        }

        // Whisper contexts are scoped to their JNI calls and released before
        // loading the separate existing llama runtime and a tiny fixture.
        try {
            check(!llama.nativeIsLoaded())
            Log.i("WhisperJniQA", "stage=llama_load_start")
            check(llama.loadModel(gguf, threads = 2, nCtx = 2048, kvQuant = KvCacheQuant.Q8_0))
            Log.i("WhisperJniQA", "stage=llama_load_end")
            check(llama.nativeIsLoaded() && llama.nativeGetModelTrainCtx() > 0)
            Log.i("WhisperJniQA", "stage=llama_generate_start")
            val reply = llama.generateChatStream(
                "<|im_start|>user\nSay hello.<|im_end|>\n<|im_start|>assistant\n",
                maxTokens = 16, temperature = 0f, expectAraReason = false
            ) {}.getOrThrow()
            check(reply.isNotBlank())
            Log.i("WhisperJniQA", "stage=llama_generate_end")
        } finally {
            llama.unload()
        }
        check(!llama.nativeIsLoaded() && net.activeNetwork == null)
        Log.i("WhisperJniQA", "llama_model_generated_after_whisper_released offline")
    }
}
