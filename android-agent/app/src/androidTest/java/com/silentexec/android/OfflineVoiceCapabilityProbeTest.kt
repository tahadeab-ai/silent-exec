package com.silentexec.android

import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.voice.LocalSpeechRuntime
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads platform capabilities on a disposable, disconnected API 34 emulator.
 * No microphone capture, language download, user data, or network fallback.
 * Device availability is a measured result, not a test assumption.
 */
class OfflineVoiceCapabilityProbeTest {
    @Test
    fun probeArabicAndEnglishLocalSpeechWithoutRecording() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.VERSION.SDK_INT == 34)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        check(connectivity.activeNetwork == null) { "Expected disconnected emulator" }

        fun localRecognition(tag: String): String {
            val result = AtomicReference("timeout")
            val complete = CountDownLatch(1)
            var recognizer: SpeechRecognizer? = null
            inst.runOnMainSync {
                if (!LocalSpeechRuntime.isRecognitionAvailable(context)) {
                    result.set("no_service")
                    complete.countDown()
                } else {
                    try {
                        val local = LocalSpeechRuntime.createRecognizer(context)
                        recognizer = local
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
                            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        }
                        local.checkRecognitionSupport(intent, context.mainExecutor,
                            object : RecognitionSupportCallback {
                                override fun onSupportResult(support: RecognitionSupport) {
                                    val installed = support.installedOnDeviceLanguages
                                    val pending = support.pendingOnDeviceLanguages
                                    val supported = support.supportedOnDeviceLanguages
                                    val language = Locale.forLanguageTag(tag).language
                                    fun List<String>.sameLanguage() = any {
                                        Locale.forLanguageTag(it).language == language
                                    }
                                    val status = when {
                                        installed.any { it.equals(tag, ignoreCase = true) } -> "installed_exact"
                                        installed.sameLanguage() -> "installed_same_language"
                                        pending.sameLanguage() -> "download_pending"
                                        supported.sameLanguage() -> "download_required"
                                        else -> "not_reported_installed"
                                    }
                                    result.set(status)
                                    complete.countDown()
                                }

                                override fun onError(error: Int) {
                                    result.set("support_error_$error")
                                    complete.countDown()
                                }
                            })
                    } catch (_: RuntimeException) {
                        result.set("factory_or_query_error")
                        complete.countDown()
                    }
                }
            }
            try {
                return if (complete.await(8, TimeUnit.SECONDS)) result.get() else "timeout"
            } finally {
                inst.runOnMainSync { recognizer?.destroy() }
            }
        }

        val ttsResult = AtomicReference(TextToSpeech.ERROR)
        val ttsReady = CountDownLatch(1)
        var tts: TextToSpeech? = null
        inst.runOnMainSync {
            try {
                tts = TextToSpeech(context.applicationContext) { status ->
                    ttsResult.set(status)
                    ttsReady.countDown()
                }
            } catch (_: RuntimeException) {
                ttsReady.countDown()
            }
        }
        val ready = ttsReady.await(8, TimeUnit.SECONDS) && ttsResult.get() == TextToSpeech.SUCCESS

        fun localSynthesis(locale: Locale, text: String): String {
            val engine = tts ?: return "no_engine"
            if (!ready) return "engine_not_ready"
            val output = File.createTempFile("voice-probe-", ".wav", context.cacheDir)
            val done = CountDownLatch(1)
            val state = AtomicReference("synthesis_timeout")
            val utteranceId = "probe-${locale.language}"
            try {
                inst.runOnMainSync {
                    try {
                        val voices = engine.voices.orEmpty()
                        val choice = LocalSpeechRuntime.selectVoice(
                            voices.map(LocalSpeechRuntime::describe), locale, ""
                        )
                        val voice = choice?.let { chosen ->
                            voices.firstOrNull { it.name == chosen.name &&
                                it.locale.language == locale.language && LocalSpeechRuntime.isEmbedded(it) }
                        }
                        if (voice == null) {
                            state.set("no_embedded_voice")
                            done.countDown()
                        } else if (engine.setVoice(voice) != TextToSpeech.SUCCESS) {
                            state.set("set_voice_error")
                            done.countDown()
                        } else {
                            val active = engine.voice
                            check(active != null && active.name == voice.name &&
                                active.locale.language == locale.language &&
                                LocalSpeechRuntime.isEmbedded(active)) {
                                "Refusing to send even fixture text to an unverified voice"
                            }
                            val listenerStatus = engine.setOnUtteranceProgressListener(
                                object : UtteranceProgressListener() {
                                    override fun onStart(id: String?) = Unit
                                    override fun onDone(id: String?) {
                                        if (id == utteranceId) {
                                            state.set("synthesis_done")
                                            done.countDown()
                                        }
                                    }
                                    @Deprecated("Deprecated in Java")
                                    override fun onError(id: String?) {
                                        if (id == utteranceId) {
                                            state.set("synthesis_error")
                                            done.countDown()
                                        }
                                    }
                                })
                            if (listenerStatus != TextToSpeech.SUCCESS ||
                                engine.synthesizeToFile(text, Bundle(), output, utteranceId) != TextToSpeech.SUCCESS) {
                                state.set("queue_error")
                                done.countDown()
                            }
                        }
                    } catch (_: RuntimeException) {
                        state.set("engine_or_voice_error")
                        done.countDown()
                    }
                }
                if (!done.await(10, TimeUnit.SECONDS)) return "synthesis_timeout"
                if (state.get() != "synthesis_done") return state.get()
                if (output.length() <= 44) return "empty_audio"
                val reader = MediaMetadataRetriever()
                val duration = try {
                    reader.setDataSource(output.absolutePath)
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } catch (_: RuntimeException) {
                    0L
                } finally {
                    reader.release()
                }
                return if (duration > 0) "embedded_audio_verified" else "unreadable_audio"
            } finally {
                inst.runOnMainSync { engine.stop() }
                output.delete()
            }
        }

        try {
            for ((tag, sentence) in listOf("en-US" to "Open settings.", "ar-SA" to "افتح الإعدادات.")) {
                val asr = localRecognition(tag)
                val synthesis = localSynthesis(Locale.forLanguageTag(tag), sentence)
                check(connectivity.activeNetwork == null)
                Log.i("OfflineVoiceProbe", "tag=$tag asr=$asr tts=$synthesis")
            }
        } finally {
            inst.runOnMainSync { tts?.shutdown() }
        }
        Log.i("OfflineVoiceProbe", "no_microphone_capture no_model_download offline_emulator")
    }
}
