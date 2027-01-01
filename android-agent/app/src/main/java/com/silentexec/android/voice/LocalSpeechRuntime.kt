package com.silentexec.android.voice

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/** Add an engine here only when its actual local runtime is integrated and qualified.
 * Android owns its installed speech model; this app cannot select individual weights. */
internal enum class LocalAsrEngine { SYSTEM_ON_DEVICE }

internal enum class LocalRecognitionAvailability { UNSUPPORTED_ANDROID, PROVIDER_UNAVAILABLE, AVAILABLE }

/** Local speech is capability-gated, never substituted with a network recognizer. */
internal object LocalSpeechRuntime {
    fun recognitionAvailability(sdk: Int, available: () -> Boolean): LocalRecognitionAvailability = when {
        sdk < 31 -> LocalRecognitionAvailability.UNSUPPORTED_ANDROID
        runCatching(available).getOrDefault(false) -> LocalRecognitionAvailability.AVAILABLE
        else -> LocalRecognitionAvailability.PROVIDER_UNAVAILABLE
    }

    fun canUseOnDeviceRecognizer(sdk: Int, available: () -> Boolean): Boolean =
        recognitionAvailability(sdk, available) == LocalRecognitionAvailability.AVAILABLE

    fun availability(context: Context): LocalRecognitionAvailability =
        recognitionAvailability(Build.VERSION.SDK_INT) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        }

    fun isRecognitionAvailable(context: Context): Boolean =
        availability(context) == LocalRecognitionAvailability.AVAILABLE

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
