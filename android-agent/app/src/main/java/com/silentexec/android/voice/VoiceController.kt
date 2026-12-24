package com.silentexec.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

enum class VoicePhase {
    IDLE,
    LISTENING,
    FINISHING,
    PAUSED_GENERATING,
    SPEAKING
}

class VoiceUiState {
    var isOverlayOpen by mutableStateOf(false)
    var phase by mutableStateOf(VoicePhase.IDLE)
    var rmsAmplitude by mutableStateOf(0f)
    var liveTranscript by mutableStateOf("")
    var autoSpeakEnabled by mutableStateOf(true)
    var speechRate by mutableStateOf(1.0f)
    var selectedVoiceName by mutableStateOf("")
    var errorMessage by mutableStateOf<String?>(null)
}

internal interface VoiceRecognitionSession {
    fun setRecognitionListener(listener: RecognitionListener)
    fun startListening(intent: Intent)
    fun stopListening()
    fun cancel()
    fun destroy()
}

internal interface VoiceRecognitionPlatform {
    fun isAvailable(context: Context): Boolean
    fun create(context: Context): VoiceRecognitionSession
}

private object OnDeviceVoiceRecognition : VoiceRecognitionPlatform {
    override fun isAvailable(context: Context) = LocalSpeechRuntime.isRecognitionAvailable(context)
    override fun create(context: Context): VoiceRecognitionSession {
        val recognizer = LocalSpeechRuntime.createRecognizer(context)
        return object : VoiceRecognitionSession {
            override fun setRecognitionListener(listener: RecognitionListener) = recognizer.setRecognitionListener(listener)
            override fun startListening(intent: Intent) = recognizer.startListening(intent)
            override fun stopListening() = recognizer.stopListening()
            override fun cancel() = recognizer.cancel()
            override fun destroy() = recognizer.destroy()
        }
    }
}

/**
 * Full-duplex Voice Controller handling Android SpeechRecognizer (with live RMS amplitude
 * and partial transcripts) and bilingual Arabic/English TextToSpeech output.
 */
class VoiceController internal constructor(
    private val context: Context,
    val state: VoiceUiState,
    private val onFinalTranscript: (String) -> Unit,
    private val recognitionPlatform: VoiceRecognitionPlatform
) {
    constructor(
        context: Context,
        state: VoiceUiState = VoiceUiState(),
        onFinalTranscript: (String) -> Unit
    ) : this(context, state, onFinalTranscript, OnDeviceVoiceRecognition)

    private var speechRecognizer: VoiceRecognitionSession? = null
    private var capturePrefersArabic = false
    private val capture = VoiceCaptureFence()
    private val playback = VoicePlaybackFence()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady: Boolean = false

    init {
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = (status == TextToSpeech.SUCCESS)
                if (ttsReady) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit

                        override fun onDone(utteranceId: String?) {
                            finishPlaybackOnMain(utteranceId)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            finishPlaybackOnMain(utteranceId)
                        }
                    })
                }
            }
        }
    }

    fun startListening(preferArabic: Boolean) {
        // A stopped recording still owns its final callback. Restart requires explicit cancellation.
        if (state.phase == VoicePhase.FINISHING) return
        stopSpeaking()
        cancelListening()
        if (!recognitionPlatform.isAvailable(context)) {
            state.phase = VoicePhase.IDLE
            state.errorMessage = if (preferArabic) "التعرف الصوتي المحلي غير متاح. استخدم الكتابة أو فعّل محركًا محليًا متوافقًا."
                else "On-device speech recognition is unavailable. Type or enable a compatible local recognizer."
            return
        }
        state.errorMessage = null
        state.liveTranscript = ""
        state.rmsAmplitude = 0f
        capturePrefersArabic = preferArabic
        state.phase = VoicePhase.LISTENING

        capture.launch(
            startPlatformCapture = { token -> startPlatformListening(preferArabic, token) },
            onStartFailure = {
                cancelListening()
                state.errorMessage = if (preferArabic) "تعذّر بدء الإملاء المحلي. تحقّق من إذن الميكروفون والمحرك المحلي."
                    else "Could not start offline dictation. Check microphone permission and the local recognizer."
            },
        )
    }

    private fun startPlatformListening(preferArabic: Boolean, captureToken: Any) {
        val recognizer = recognitionPlatform.create(context)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (!capture.isCurrent(captureToken) || state.phase != VoicePhase.LISTENING) return
                state.rmsAmplitude = normalizeRmsAmplitude(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (!capture.isCurrent(captureToken)) return
                state.rmsAmplitude = 0f
                if (state.phase == VoicePhase.LISTENING) state.phase = VoicePhase.FINISHING
            }

            override fun onError(error: Int) {
                if (!capture.finish(captureToken, ::destroyRecognizer)) return
                state.rmsAmplitude = 0f
                if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.FINISHING) {
                    state.phase = VoicePhase.IDLE
                }
                state.errorMessage = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> if (preferArabic) "لم يتم التعرف على كلام" else "No speech match"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (preferArabic) "انتهى وقت الاستماع" else "Speech timeout"
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        if (preferArabic) "اللغة غير متاحة محليًا. ثبّت حزمة اللغة أو استخدم الكتابة."
                        else "This language is unavailable offline. Install its language pack or type."
                    else -> if (preferArabic) "خطأ في التعرف الصوتي المحلي ($error)" else "Local speech error ($error)"
                }
            }

            override fun onResults(results: Bundle?) {
                if (!capture.finish(captureToken, ::destroyRecognizer)) return
                state.rmsAmplitude = 0f
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.FINISHING) {
                    state.phase = VoicePhase.IDLE
                }
                if (text.isNotEmpty()) {
                    state.liveTranscript = text
                    onFinalTranscript(text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (!capture.isCurrent(captureToken)) return
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                if (!partial.isNullOrEmpty()) {
                    state.liveTranscript = partial
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val targetLang = if (preferArabic) "ar-SA" else "en-US"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, targetLang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, targetLang)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognizer.startListening(intent)
    }

    fun stopListening() {
        if (state.phase != VoicePhase.LISTENING) return
        val recognizer = speechRecognizer
        state.rmsAmplitude = 0f
        // Publish FINISHING before calling Android, which may deliver a synchronous terminal callback.
        state.phase = VoicePhase.FINISHING
        try {
            checkNotNull(recognizer).stopListening()
        } catch (_: RuntimeException) {
            // A synchronous final may already have retired this recognizer.
            if (speechRecognizer === recognizer && state.phase == VoicePhase.FINISHING) {
                val preferArabic = capturePrefersArabic
                cancelListening()
                state.errorMessage = if (preferArabic) "تعذّر إنهاء الإملاء المحلي. حاول مجددًا."
                    else "Could not finish offline dictation. Try again."
            }
        }
    }

    fun cancelListening() {
        capture.cancel()
        runCatching { speechRecognizer?.cancel() }
        destroyRecognizer()
        state.liveTranscript = ""
        state.rmsAmplitude = 0f
        if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.FINISHING) state.phase = VoicePhase.IDLE
    }

    fun setPausedForGeneration() {
        if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.FINISHING) {
            stopListening()
            return
        }
        state.phase = VoicePhase.PAUSED_GENERATING
    }

    fun speakAutomatically(rawText: String) {
        // A pending dictation takes precedence over passive reply playback.
        capture.runWhenInactive { speak(rawText) }
    }

    fun speak(rawText: String) {
        // Manual read-aloud cannot replace the pending recognition owner either.
        if (state.phase == VoicePhase.LISTENING || state.phase == VoicePhase.FINISHING) {
            stopListening()
            return
        }
        val clean = stripMarkdownForSpeech(rawText)
        if (clean.isBlank() || !ttsReady) {
            if (clean.isNotBlank()) reportLocalVoiceUnavailable(detectLocale(clean))
            if (state.phase == VoicePhase.PAUSED_GENERATING) state.phase = VoicePhase.IDLE
            return
        }
        val locale = detectLocale(clean)
        val engine = tts ?: run { reportLocalVoiceUnavailable(locale); return }
        val voiceSelected = runCatching {
            val voices = engine.voices.orEmpty()
            val selected = LocalSpeechRuntime.selectVoice(
                voices.map(LocalSpeechRuntime::describe), locale, state.selectedVoiceName
            ) ?: return@runCatching false
            val matchingVoice = voices.firstOrNull {
                it.name == selected.name && LocalSpeechRuntime.isEmbedded(it) &&
                    it.locale.language == locale.language
            } ?: return@runCatching false
            if (engine.setVoice(matchingVoice) != TextToSpeech.SUCCESS) return@runCatching false
            val active = engine.voice ?: return@runCatching false
            active.name == matchingVoice.name && active.locale.language == locale.language &&
                LocalSpeechRuntime.isEmbedded(active)
        }.getOrDefault(false)
        if (!voiceSelected) {
            stopSpeaking()
            if (state.phase == VoicePhase.PAUSED_GENERATING) state.phase = VoicePhase.IDLE
            reportLocalVoiceUnavailable(locale)
            return
        }
        state.errorMessage = null
        engine.setSpeechRate(state.speechRate.coerceIn(0.75f, 1.75f))
        val utteranceId = playback.start()
        state.phase = VoicePhase.SPEAKING
        val queued = runCatching { engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId) }
            .getOrDefault(TextToSpeech.ERROR)
        if (queued != TextToSpeech.SUCCESS) finishPlaybackOnMain(utteranceId)
    }

    private fun reportLocalVoiceUnavailable(locale: Locale) {
        val message = if (locale.language == "ar") "لا يوجد صوت محلي متاح لهذه اللغة."
            else "No installed offline voice is available for this language."
        state.errorMessage = message
        if (!state.isOverlayOpen) mainHandler.post {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun finishPlaybackOnMain(utteranceId: String?) {
        mainHandler.post {
            if (playback.finish(utteranceId) && state.phase == VoicePhase.SPEAKING) {
                state.phase = VoicePhase.IDLE
            }
        }
    }

    fun stopSpeaking() {
        playback.cancel()
        runCatching { tts?.stop() }
        if (state.phase == VoicePhase.SPEAKING) {
            state.phase = VoicePhase.IDLE
        }
    }

    fun availableVoices(): List<Voice> {
        if (!ttsReady) return emptyList()
        return runCatching {
            tts?.voices?.filter {
                LocalSpeechRuntime.isEmbedded(it) && (it.locale.language == "ar" || it.locale.language == "en")
            }?.sortedBy { it.name }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun destroyRecognizer() {
        capture.cancel()
        val recognizer = speechRecognizer
        speechRecognizer = null
        runCatching { recognizer?.destroy() }
    }

    fun destroy() {
        destroyRecognizer()
        stopSpeaking()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    companion object {
        private val ARABIC_REGEX = Regex("[\\u0600-\\u06FF]")

        fun normalizeRmsAmplitude(rmsdB: Float): Float {
            return ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
        }

        fun detectLocale(text: String): Locale {
            return if (ARABIC_REGEX.containsMatchIn(text)) Locale("ar") else Locale.US
        }

        fun stripMarkdownForSpeech(raw: String): String {
            return raw
                .replace(Regex("(?is)<think>[\\s\\S]*?</think>"), " ")
                .replace(Regex("```[\\s\\S]*?```"), " code block omitted. ")
                .replace(Regex("`([^`]+)`"), "$1")
                .replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), "")
                .replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
                .replace(Regex("\\$\\$[\\s\\S]*?\\$\\$"), " formula ")
                .replace(Regex("\\$([^$]+)\\$"), "$1")
                .replace(Regex("\\\\\\[[\\s\\S]*?\\\\\\]"), " formula ")
                .replace(Regex("\\\\\\(([\\s\\S]*?)\\\\\\)"), "$1")
                .replace(Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$", RegexOption.MULTILINE), " ")
                .replace(Regex("\\|"), " ")
                .replace(Regex("^#{1,6}\\s*", RegexOption.MULTILINE), "")
                .replace(Regex("[*_~>]"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }
}
