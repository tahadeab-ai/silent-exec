package com.silentexec.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
    STARTING,
    LISTENING,
    FINALIZING,
    PAUSED_GENERATING,
    SPEAKING
}

private data class VoiceError(val message: String, val recognitionLanguageSpecific: Boolean)

class VoiceUiState {
    private var overlayVisibleState by mutableStateOf(false)
    private var currentPhase by mutableStateOf(VoicePhase.IDLE)
    private var actionGeneration by mutableStateOf(Any())

    var isOverlayOpen: Boolean
        get() = overlayVisibleState
        set(value) {
            if (overlayVisibleState == value) return
            invalidateRenderedActions()
            overlayVisibleState = value
        }
    var phase: VoicePhase
        get() = currentPhase
        set(value) {
            if (currentPhase == value) return
            invalidateRenderedActions()
            currentPhase = value
        }

    internal fun invalidateRenderedActions() { actionGeneration = Any() }
    private fun currentAction(): VoiceActionKind = when (phase) {
        VoicePhase.STARTING, VoicePhase.FINALIZING -> VoiceActionKind.CANCEL
        VoicePhase.LISTENING -> VoiceActionKind.FINISH
        VoicePhase.SPEAKING -> VoiceActionKind.STOP_PLAYBACK
        VoicePhase.IDLE -> VoiceActionKind.START
        VoicePhase.PAUSED_GENERATING -> VoiceActionKind.NONE
    }
    internal fun renderedAction(captureToken: Any?): VoiceActionTicket =
        VoiceActionTicket(currentAction(), actionGeneration, captureToken)
    internal fun acceptsRenderedAction(ticket: VoiceActionTicket, captureToken: Any?): Boolean =
        ticket.matches(currentAction(), actionGeneration, captureToken, isOverlayOpen)
    var rmsAmplitude by mutableStateOf(0f)
    var liveTranscript by mutableStateOf("")
    var autoSpeakEnabled by mutableStateOf(true)
    var speechRate by mutableStateOf(1.0f)
    var selectedVoiceName by mutableStateOf("")
    private var voiceError by mutableStateOf<VoiceError?>(null)
    var errorMessage: String?
        get() = voiceError?.message
        set(value) { voiceError = value?.let { VoiceError(it, false) } }
    internal var recognitionAvailability by mutableStateOf<LocalRecognitionAvailability?>(null)
    internal val recognitionEngine = LocalAsrEngine.SYSTEM_ON_DEVICE
    var requestedArabic by mutableStateOf<Boolean?>(null)
        private set
    val languageUnavailable: Boolean
        get() = voiceError?.recognitionLanguageSpecific == true

    internal fun recordRecognitionLanguageUnavailable(message: String) {
        voiceError = VoiceError(message, true)
    }

    internal fun clearRecognitionLanguageError() {
        if (languageUnavailable) voiceError = null
    }

    internal fun selectRecognitionLanguage(arabic: Boolean, preferArabic: Boolean) {
        if (arabic == (requestedArabic ?: preferArabic)) return
        invalidateRenderedActions()
        requestedArabic = arabic
        clearRecognitionLanguageError()
    }
}

/**
 * Turn-based local dictation and bilingual Arabic/English text-to-speech.
 * Capture and playback are mutually exclusive; no full-duplex audio session.
 */
class VoiceController(
    private val context: Context,
    val state: VoiceUiState = VoiceUiState(),
    private val isArabicUi: () -> Boolean = { false },
    private val onFinalTranscript: (String) -> Unit
) {
    private var speechRecognizer: SpeechRecognizer? = null
    private val capture = VoiceCaptureFence()
    private val playback = LocalPlaybackSession()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var captureTimeout: Runnable? = null
    private var destroyed = false
    init {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                // Android may report initialization before the constructor returns.
                // Serialize with assignment and destruction on the Activity's main thread.
                mainHandler.post {
                    if (playback.readiness != LocalPlaybackSession.Readiness.INITIALIZING) return@post
                    val engine = tts
                    val ready = status == TextToSpeech.SUCCESS && engine != null && runCatching {
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) = Unit

                            override fun onDone(utteranceId: String?) {
                                finishPlaybackOnMain(utteranceId, LocalPlaybackSession.Terminal.DONE)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                finishPlaybackOnMain(utteranceId, LocalPlaybackSession.Terminal.ERROR)
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                finishPlaybackOnMain(utteranceId, LocalPlaybackSession.Terminal.ERROR)
                            }

                            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                finishPlaybackOnMain(utteranceId, LocalPlaybackSession.Terminal.STOPPED)
                            }
                        }) == TextToSpeech.SUCCESS
                    }.getOrDefault(false)
                    playback.initialize(ready)
                }
            }
        } catch (_: RuntimeException) {
            playback.initialize(false)
        }
    }

    /** Snapshot the actual rendered action, overlay generation, and current capture identity. */
    internal fun renderedAction(): VoiceActionTicket = state.renderedAction(capture.activeToken())

    internal fun isRenderedActionCurrent(ticket: VoiceActionTicket): Boolean =
        !destroyed && state.acceptsRenderedAction(ticket, capture.activeToken())

    internal fun performRenderedAction(ticket: VoiceActionTicket, preferArabic: Boolean) {
        if (!isRenderedActionCurrent(ticket)) return
        when (ticket.kind) {
            VoiceActionKind.START -> if (state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE &&
                !state.languageUnavailable) startListening(preferArabic) else Unit
            VoiceActionKind.FINISH -> stopListening()
            VoiceActionKind.CANCEL -> cancelListening()
            VoiceActionKind.STOP_PLAYBACK -> stopSpeaking()
            VoiceActionKind.NONE -> Unit
        }
    }

    internal fun closeRenderedOverlay(ticket: VoiceActionTicket, onClose: () -> Unit) {
        if (!isRenderedActionCurrent(ticket)) return
        cancelListening()
        stopSpeaking()
        onClose()
    }

    /** Explicit language selection; discard any unfinished prior-language capture without starting another. */
    fun selectRecognitionLanguage(arabic: Boolean, preferArabic: Boolean) {
        if (arabic == (state.requestedArabic ?: preferArabic)) return
        if (speechRecognizer != null) cancelListening()
        state.selectRecognitionLanguage(arabic, preferArabic)
    }

    fun startListening(preferArabic: Boolean) {
        // Do not discard an in-flight or final-pending transcript on a second tap.
        if (destroyed || capture.hasActiveCapture()) return
        stopSpeaking()
        state.clearRecognitionLanguageError()
        if (!refreshRecognitionAvailability(preferArabic)) return
        state.errorMessage = null
        state.liveTranscript = ""
        state.rmsAmplitude = 0f
        state.phase = VoicePhase.STARTING

        capture.launch(
            startPlatformCapture = { token -> startPlatformListening(preferArabic, token) },
            onStartFailure = {
                cancelListening()
                state.errorMessage = if (preferArabic) "تعذّر بدء الإملاء المحلي. تحقّق من إذن الميكروفون والمحرك المحلي."
                    else "Could not start offline dictation. Check microphone permission and the local recognizer."
            },
        )
    }

    /** Explicit retry only: this probe never opens the microphone or uses a network recognizer. */
    fun refreshRecognitionAvailability(preferArabic: Boolean): Boolean {
        if (destroyed || capture.hasActiveCapture()) return false
        state.invalidateRenderedActions()
        val availability = LocalSpeechRuntime.availability(context)
        state.recognitionAvailability = availability
        if (availability == LocalRecognitionAvailability.AVAILABLE) {
            // Provider readiness only; allow a new explicit language attempt after
            // installation/recheck without claiming that the language pack works.
            state.clearRecognitionLanguageError()
            state.errorMessage = null
            return true
        }
        state.phase = VoicePhase.IDLE
        state.errorMessage = when (availability) {
            LocalRecognitionAvailability.UNSUPPORTED_ANDROID -> if (preferArabic)
                "يتطلب التعرف الصوتي المحلي من النظام Android 12 أو أحدث. استخدم الكتابة." else
                "System offline speech recognition requires Android 12 or newer. Type instead."
            else -> if (preferArabic)
                "لا يتوفر محرك تعرف محلي متوافق. راجع إعدادات الإدخال الصوتي وحزم اللغات ثم أعد التحقق. لا يستخدم التطبيق محركًا صوتيًا عبر الإنترنت." else
                "No compatible on-device recognizer is available. Check voice input and offline language packs, then recheck. The app does not use an online recognizer."
        }
        return false
    }

    /** The settings screen is opened only by a user's explicit tap; no permissions are changed. */
    fun openVoiceInputSettings(preferArabic: Boolean) {
        cancelListening()
        val opened = runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }.isSuccess
        if (!opened) state.errorMessage = if (preferArabic)
            "افتح إعدادات الهاتف وابحث عن الإدخال الصوتي وحزم اللغات المحلية." else
            "Open phone Settings and look for voice input and offline language packs."
    }

    private fun startPlatformListening(preferArabic: Boolean, captureToken: Any) {
        val recognizer = LocalSpeechRuntime.createRecognizer(context)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = markListening(captureToken)
            override fun onBeginningOfSpeech() = markListening(captureToken)
            override fun onRmsChanged(rmsdB: Float) {
                if (!capture.isCurrent(captureToken) || capture.isFinalizing(captureToken)) return
                state.rmsAmplitude = normalizeRmsAmplitude(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                beginFinalizing(captureToken)
            }

            override fun onError(error: Int) {
                if (!capture.finish(captureToken, ::destroyRecognizer)) return
                state.rmsAmplitude = 0f
                state.liveTranscript = ""
                if (isCapturePhase()) state.phase = VoicePhase.IDLE
                val languageUnavailable = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                val message = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> if (preferArabic) "لم يتم التعرف على كلام" else "No speech match"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (preferArabic) "انتهى وقت الاستماع" else "Speech timeout"
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        if (preferArabic) "اللغة غير متاحة محليًا. ثبّت حزمة اللغة أو استخدم الكتابة."
                        else "This language is unavailable offline. Install its language pack or type."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> if (preferArabic)
                        "إذن الميكروفون غير متاح. راجع أذونات التطبيق." else "Microphone permission is unavailable. Check app permissions."
                    SpeechRecognizer.ERROR_AUDIO -> if (preferArabic)
                        "تعذّر تسجيل الصوت. تحقق من الميكروفون." else "Audio recording failed. Check the microphone."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> if (preferArabic)
                        "محرك التعرف الصوتي مشغول. أعد المحاولة بعد قليل." else "The local recognizer is busy. Try again shortly."
                    else -> if (preferArabic) "خطأ في التعرف الصوتي المحلي ($error)" else "Local speech error ($error)"
                }
                if (languageUnavailable) state.recordRecognitionLanguageUnavailable(message)
                else state.errorMessage = message
            }

            override fun onResults(results: Bundle?) {
                if (!capture.finish(captureToken, ::destroyRecognizer)) return
                state.rmsAmplitude = 0f
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    // Delivered only to the editable draft; the overlay preview
                    // is for partial text, never a second copy of final content.
                    state.liveTranscript = ""
                    state.phase = VoicePhase.IDLE
                    onFinalTranscript(text)
                } else {
                    state.liveTranscript = ""
                    state.phase = VoicePhase.IDLE
                    state.errorMessage = if (preferArabic) "لم يتم التعرف على كلام." else "No speech was recognized."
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

        val targetLang = if (state.requestedArabic ?: preferArabic) "ar-SA" else "en-US"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, targetLang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, targetLang)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        scheduleCaptureTimeout(captureToken, START_TIMEOUT_MS, false)
        recognizer.startListening(intent)
    }

    private fun isCapturePhase(): Boolean =
        state.phase == VoicePhase.STARTING || state.phase == VoicePhase.LISTENING ||
            state.phase == VoicePhase.FINALIZING

    private fun markListening(token: Any) {
        if (!capture.markReady(token)) return
        clearCaptureTimeout()
        state.phase = VoicePhase.LISTENING
    }

    private fun clearCaptureTimeout() {
        captureTimeout?.let(mainHandler::removeCallbacks)
        captureTimeout = null
    }

    private fun scheduleCaptureTimeout(token: Any, timeoutMs: Long, finalizing: Boolean) {
        clearCaptureTimeout()
        val callback = Runnable {
            // Exact token and phase: an old timeout may never cancel a newer capture.
            capture.expirePending(token, finalizing) {
                cancelListening()
                state.errorMessage = if (isArabicUi()) {
                    if (finalizing) "لم يصل النص النهائي من محرك الإملاء. أعد التسجيل أو اكتب." else
                        "لم يبدأ الميكروفون. تحقق من المحرك المحلي ثم أعد المحاولة."
                } else {
                    if (finalizing) "The recognizer did not return a final transcript. Record again or type." else
                        "The microphone did not start. Check the local recognizer and try again."
                }
            }
        }
        captureTimeout = callback
        mainHandler.postDelayed(callback, timeoutMs)
    }

    private fun beginFinalizing(token: Any): Boolean {
        if (!capture.beginFinalization(token)) return false
        state.rmsAmplitude = 0f
        state.phase = VoicePhase.FINALIZING
        scheduleCaptureTimeout(token, FINAL_TIMEOUT_MS, true)
        return true
    }

    fun stopListening() {
        val token = capture.activeToken() ?: return
        if (!beginFinalizing(token)) return
        // The final callback still owns this exact recognizer. A second finish
        // request cannot dispatch another platform stop or erase its transcript.
        runCatching { requireNotNull(speechRecognizer).stopListening() }.onFailure {
            if (capture.isCurrent(token)) {
                cancelListening()
                state.errorMessage = if (isArabicUi()) "تعذّر إنهاء التسجيل. أعد المحاولة." else
                    "Could not finish recording. Try again."
            }
        }
    }

    fun cancelListening() {
        capture.cancel()
        runCatching { speechRecognizer?.cancel() }
        destroyRecognizer()
        state.liveTranscript = ""
        state.rmsAmplitude = 0f
        if (isCapturePhase()) state.phase = VoicePhase.IDLE
    }

    fun setPausedForGeneration() {
        cancelListening()
        state.phase = VoicePhase.PAUSED_GENERATING
    }

    fun speakAutomatically(rawText: String) {
        // A pending dictation takes precedence over passive reply playback.
        capture.runWhenInactive { speak(rawText) }
    }

    fun speak(rawText: String) {
        if (destroyed) return
        // Explicit playback also must not compete with active/final-pending ASR.
        if (capture.hasActiveCapture()) {
            val message = if (isArabicUi()) "أنهِ الإملاء أو ألغِه قبل قراءة النص." else
                "Finish or cancel dictation before reading aloud."
            state.errorMessage = message
            if (!state.isOverlayOpen) Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
            return
        }
        val clean = stripMarkdownForSpeech(rawText)
        if (clean.isBlank()) {
            if (state.phase == VoicePhase.PAUSED_GENERATING) state.phase = VoicePhase.IDLE
            return
        }
        playback.readinessFailure()?.let {
            failPlayback(it)
            return
        }
        val locale = detectLocale(clean)
        val engine = tts ?: run {
            failPlayback(LocalPlaybackSession.Failure.ENGINE_UNAVAILABLE)
            return
        }
        val voiceFailure = runCatching {
            val voices = engine.voices.orEmpty()
            val selected = LocalSpeechRuntime.selectVoice(
                voices.map(LocalSpeechRuntime::describe), locale, state.selectedVoiceName
            ) ?: return@runCatching LocalPlaybackSession.Failure.NO_LOCAL_VOICE
            val matchingVoice = voices.firstOrNull {
                it.name == selected.name && LocalSpeechRuntime.isEmbedded(it) &&
                    it.locale.language == locale.language
            } ?: return@runCatching LocalPlaybackSession.Failure.NO_LOCAL_VOICE
            if (engine.setVoice(matchingVoice) != TextToSpeech.SUCCESS) {
                return@runCatching LocalPlaybackSession.Failure.VOICE_REJECTED
            }
            val active = engine.voice ?: return@runCatching LocalPlaybackSession.Failure.VOICE_REJECTED
            if (active.name == matchingVoice.name && active.locale.language == locale.language &&
                LocalSpeechRuntime.isEmbedded(active)
            ) null else LocalPlaybackSession.Failure.VOICE_REJECTED
        }.getOrElse { LocalPlaybackSession.Failure.VOICE_REJECTED }
        if (voiceFailure != null) {
            failPlayback(voiceFailure)
            return
        }
        state.errorMessage = null
        val failure = playback.queue(
            inputLength = clean.length,
            maxInputLength = TextToSpeech.getMaxSpeechInputLength(),
            configureRate = { engine.setSpeechRate(state.speechRate.coerceIn(0.75f, 1.75f)) == TextToSpeech.SUCCESS },
            speak = { id -> engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS },
        )
        if (failure != null) failPlayback(failure)
        else {
            // A replacement utterance can keep SPEAKING unchanged. Invalidate
            // any still-rendered Stop control belonging to the previous one.
            state.invalidateRenderedActions()
            state.phase = VoicePhase.SPEAKING
        }
    }

    private fun failPlayback(failure: LocalPlaybackSession.Failure) {
        stopSpeaking()
        if (state.phase == VoicePhase.PAUSED_GENERATING) state.phase = VoicePhase.IDLE
        reportPlaybackFailure(failure)
    }

    private fun reportPlaybackFailure(failure: LocalPlaybackSession.Failure) {
        val message = failure.message(isArabicUi())
        state.errorMessage = message
        if (!state.isOverlayOpen) {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun finishPlaybackOnMain(utteranceId: String?, terminal: LocalPlaybackSession.Terminal) {
        mainHandler.post {
            playback.finish(utteranceId, terminal) { failure ->
                if (state.phase == VoicePhase.SPEAKING) {
                    state.phase = VoicePhase.IDLE
                }
                if (failure != null) reportPlaybackFailure(failure)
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
        if (playback.readiness != LocalPlaybackSession.Readiness.READY) return emptyList()
        return runCatching {
            tts?.voices?.filter {
                LocalSpeechRuntime.isEmbedded(it) && (it.locale.language == "ar" || it.locale.language == "en")
            }?.sortedBy { it.name }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    private fun destroyRecognizer() {
        clearCaptureTimeout()
        capture.cancel()
        val recognizer = speechRecognizer
        speechRecognizer = null
        runCatching { recognizer?.destroy() }
    }

    fun destroy() {
        destroyed = true
        cancelListening()
        stopSpeaking()
        playback.destroy()
        runCatching { tts?.shutdown() }
        tts = null
    }

    companion object {
        private const val START_TIMEOUT_MS = 10_000L
        private const val FINAL_TIMEOUT_MS = 8_000L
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
