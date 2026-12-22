package com.silentexec.android.voice

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/** Local speech is capability-gated, never substituted with a network recognizer. */
internal object LocalSpeechRuntime {
    fun canUseOnDeviceRecognizer(sdk: Int, available: () -> Boolean): Boolean =
        sdk >= 31 && runCatching(available).getOrDefault(false)

    fun isRecognitionAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return canUseOnDeviceRecognizer(Build.VERSION.SDK_INT) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }
    }

    fun createRecognizer(context: Context): SpeechRecognizer {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) error("On-device recognition requires API 31")
        check(isRecognitionAvailable(context)) { "On-device recognition unavailable" }
        return SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    }

    data class VoiceOption(
        val name: String,
        val locale: Locale,
        val requiresNetwork: Boolean,
        val notInstalled: Boolean = false
    )

    fun selectVoice(voices: List<VoiceOption>, locale: Locale, preferredName: String): VoiceOption? {
        val local = voices.filter {
            !it.requiresNetwork && !it.notInstalled && it.locale.language == locale.language
        }
        return local.firstOrNull { it.name == preferredName }
            ?: local.sortedBy { it.name }.firstOrNull { it.locale == locale }
            ?: local.minByOrNull { it.name }
    }

    fun describe(voice: Voice): VoiceOption = VoiceOption(
        voice.name, voice.locale, voice.isNetworkConnectionRequired,
        voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
    )

    fun isEmbedded(voice: Voice): Boolean = describe(voice).let { !it.requiresNetwork && !it.notInstalled }
}
