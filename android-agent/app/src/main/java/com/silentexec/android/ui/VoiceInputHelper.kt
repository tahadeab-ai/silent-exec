package com.silentexec.android.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.silentexec.android.voice.LocalSpeechRuntime

/**
 * Native Arabic & English Voice Input Helper for SilentExec Android.
 * Leverages Android's built-in SpeechRecognizer (0 MB APK overhead)
 * supporting Arabic (ar-SA, default) and English locales.
 */
class VoiceInputHelper(
    private val context: Context,
    private val onResult: (String) -> Unit,
    private val onError: (String) -> Unit = {}
) {
    private var speechRecognizer: SpeechRecognizer? = null

    companion object {
        fun isAvailable(context: Context): Boolean {
            return LocalSpeechRuntime.isRecognitionAvailable(context)
        }

        fun createSpeechIntent(preferArabic: Boolean = true): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                val targetLang = if (preferArabic) "ar-SA" else "en-US"
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, targetLang)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, targetLang)
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }
    }

    fun startListening(preferArabic: Boolean = true) {
        destroy()
        if (!isAvailable(context)) {
            onError(if (preferArabic) "التعرف الصوتي المحلي غير متاح" else "On-device speech recognition unavailable")
            return
        }

        val recognizer = runCatching { LocalSpeechRuntime.createRecognizer(context) }.getOrElse {
            onError(if (preferArabic) "تعذّر بدء التعرف المحلي" else "Could not start on-device speech recognition")
            return
        }
        speechRecognizer = recognizer.apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "No speech match found"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech input timed out"
                        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                        SpeechRecognizer.ERROR_NETWORK -> "Network error during speech recognition"
                        else -> "Speech recognition error: $error"
                    }
                    onError(msg)
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.trim()
                    if (!text.isNullOrEmpty()) {
                        onResult(text)
                    } else {
                        onError("No speech recognized")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = createSpeechIntent(preferArabic)
        runCatching { speechRecognizer?.startListening(intent) }.onFailure {
            destroy()
            onError(if (preferArabic) "تعذّر بدء التعرف المحلي" else "Could not start on-device speech recognition")
        }
    }

    fun stopListening() {
        speechRecognizer?.stopListening()
    }

    fun destroy() {
        speechRecognizer?.destroy()
        speechRecognizer = null
    }
}
