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
    LISTENING,
    PAUSED_GENERATING,
    SPEAKING
}

private data class VoiceError(val message: String, val recognitionLanguageSpecific: Boolean)

class VoiceUiState {
    var isOverlayOpen by mutableStateOf(false)
    var phase by mutableStateOf(VoicePhase.IDLE)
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
        requestedArabic = arabic
        clearRecognitionLanguageError()
    }
}

/**
 * Full-duplex Voice Controller handling Android SpeechRecognizer (with live RMS amplitude
 * and partial transcripts) and bilingual Arabic/English TextToSpeech output.
 */
class VoiceController(
    private val context: Context,
    val state: VoiceUiState = VoiceUiState(),
    private val isArabicUi: () -> Boolean = { false },
    private val isCurrentPrimaryOwner: () -> Boolean = { false },
    private val ownsPrimaryOrigin: (Any) -> Boolean = { false },
    private val canStartPrimaryOrigin: (Any) -> Boolean = { false },
    private val onFinalTranscript: (String) -> Unit
) {
    private var speechRecognizer: SpeechRecognizer? = null
    private val capture = VoiceCaptureFence()
    private val playback = LocalPlaybackSession()
    private val primary = VoicePrimaryActionFence()
    private val primaryPlaybackHold = VoicePrimaryPlaybackHold()
    private var primaryPlaybackNotice: String? = null
    private var primaryMutationDepth = 0
    internal var primaryRender by mutableStateOf(VoicePrimaryRender(VoicePrimaryPresentation.DISABLED))
        private set
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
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

    private fun primaryOwnerCurrent(): Boolean =
        Looper.myLooper() === Looper.getMainLooper() && runCatching(isCurrentPrimaryOwner).getOrDefault(false)

    private fun primaryStartAllowed(): Boolean {
        val origin = primary.currentOrigin() ?: return false
        return !primaryPlaybackHold.isHeld && primaryOwnerCurrent() &&
            runCatching { ownsPrimaryOrigin(origin) && canStartPrimaryOrigin(origin) }.getOrDefault(false)
    }

    private fun publishPrimary() {
        val rendered = primary.publish(
            state.phase, capture.currentIdentity(), playback.currentIdentity(),
            state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE,
            state.isOverlayOpen && primaryOwnerCurrent(), primaryStartAllowed(), isArabicUi(),
        )
        primaryRender = if (state.isOverlayOpen && primaryPlaybackHold.isHeld &&
            rendered.presentation == VoicePrimaryPresentation.DISABLED)
            VoicePrimaryRender(VoicePrimaryPresentation.PLAYBACK_HELD) else rendered
    }

    /** All local resource transitions invalidate before touching the existing platform path. */
    private inline fun <T> withPrimaryMutation(block: () -> T): T {
        val outer = primaryMutationDepth == 0
        primaryMutationDepth++
        if (outer) {
            primary.invalidate()
            primaryRender = VoicePrimaryRender(VoicePrimaryPresentation.DISABLED)
        }
        try {
            return block()
        } finally {
            primaryMutationDepth--
            if (outer) publishPrimary()
        }
    }

    internal fun openPrimaryOverlay(origin: Any): Boolean {
        if (!primaryOwnerCurrent() || state.isOverlayOpen || primaryMutationDepth != 0 ||
            !runCatching { ownsPrimaryOrigin(origin) }.getOrDefault(false) || !primary.open(origin)) return false
        state.isOverlayOpen = true
        publishPrimary()
        return true
    }

    internal fun refreshPrimaryOwnerPresentation() {
        if (Looper.myLooper() !== Looper.getMainLooper() || primaryMutationDepth != 0) return
        primary.invalidate()
        publishPrimary()
    }

    internal fun revokePrimaryActions() {
        primary.close()
        primaryRender = VoicePrimaryRender(VoicePrimaryPresentation.DISABLED)
    }

    internal fun closePrimaryOverlay() {
        revokePrimaryActions()
        state.isOverlayOpen = false
    }

    /** Separate fresh composer admission; no generic overlay start entry exists. */
    internal fun startInitialOwnedVoice(origin: Any) {
        if (Looper.myLooper() !== Looper.getMainLooper() || primaryMutationDepth != 0) return
        val allowed = state.isOverlayOpen && primaryStartAllowed()
        if (!primary.claimInitial(origin, state.phase, capture.currentIdentity(), playback.currentIdentity(), allowed)) {
            publishPrimary()
            return
        }
        startListening(isArabicUi())
    }

    /** The receipt is consumed synchronously before any existing platform-side operation. */
    internal fun dispatchPrimary(receipt: Any?) {
        if (Looper.myLooper() !== Looper.getMainLooper() || primaryMutationDepth != 0) return
        val ownerCurrent = state.isOverlayOpen && primaryOwnerCurrent()
        val captureIdentity = capture.currentIdentity()
        val playbackIdentity = playback.currentIdentity()
        val action = primary.claim(
            receipt, state.phase, captureIdentity, playbackIdentity,
            state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE,
            ownerCurrent, primaryStartAllowed(), isArabicUi(),
        ) ?: run { publishPrimary(); return }
        when (action) {
            VoicePrimaryPresentation.START -> startListening(isArabicUi())
            VoicePrimaryPresentation.FINISH_CAPTURE -> stopListening()
            VoicePrimaryPresentation.STOP_PLAYBACK -> if (playbackIdentity != null) stopPrimaryPlayback(playbackIdentity) else Unit
            else -> Unit
        }
    }

    /** Explicit language selection; discard any unfinished prior-language capture without starting another. */
    fun selectRecognitionLanguage(arabic: Boolean, preferArabic: Boolean) {
        withPrimaryMutation<Unit> {
            if (arabic == (state.requestedArabic ?: preferArabic)) return
            if (speechRecognizer != null) cancelListening()
            state.selectRecognitionLanguage(arabic, preferArabic)
        }
    }

    private fun startListening(preferArabic: Boolean) {
        withPrimaryMutation<Unit> {
            if (!state.isOverlayOpen || !primaryStartAllowed() || state.phase != VoicePhase.IDLE ||
                capture.currentIdentity() != null || speechRecognizer != null || playback.currentIdentity() != null) return
            state.clearRecognitionLanguageError()
            if (!refreshRecognitionAvailability(preferArabic)) return
            // The availability probe may have changed the local owner.
            // Reprove the same still-owned overlay immediately before new capture.
            if (!state.isOverlayOpen || !primaryStartAllowed() || state.phase != VoicePhase.IDLE ||
                capture.currentIdentity() != null || speechRecognizer != null || playback.currentIdentity() != null) return
            state.errorMessage = null
            state.liveTranscript = ""
            state.rmsAmplitude = 0f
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
    }

    /** Explicit retry only: this probe never opens the microphone or uses a network recognizer. */
    fun refreshRecognitionAvailability(preferArabic: Boolean): Boolean {
        return withPrimaryMutation {
            val availability = LocalSpeechRuntime.availability(context)
            state.recognitionAvailability = availability
            if (availability == LocalRecognitionAvailability.AVAILABLE) {
                if (!state.languageUnavailable) state.errorMessage = null
                return@withPrimaryMutation true
            }
            state.phase = VoicePhase.IDLE
            state.errorMessage = when (availability) {
                LocalRecognitionAvailability.UNSUPPORTED_ANDROID -> if (preferArabic)
                    "يتطلب التعرف الصوتي المحلي من النظام Android 12 أو أحدث. استخدم الكتابة." else
                    "System offline speech recognition requires Android 12 or newer. Type instead."
                else -> if (preferArabic)
                    "لا يتوفر محرك تعرف محلي متوافق. راجع إعدادات الإدخال الصوتي وحزم اللغات ثم أعد التحقق. لن يُرسل الصوت إلى الإنترنت." else
                    "No compatible on-device recognizer is available. Check voice input and offline language packs, then recheck. Audio will not be sent online."
            }
            false
        }
    }

    /** The settings screen is opened only by a user's explicit tap; no permissions are changed. */
    fun openVoiceInputSettings(preferArabic: Boolean) {
        withPrimaryMutation<Unit> {
            cancelListening()
            val opened = runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }.isSuccess
            if (!opened) state.errorMessage = if (preferArabic)
                "افتح إعدادات الهاتف وابحث عن الإدخال الصوتي وحزم اللغات المحلية." else
                "Open phone Settings and look for voice input and offline language packs."
        }
    }

    private fun startPlatformListening(preferArabic: Boolean, captureToken: Any) {
        val recognizer = LocalSpeechRuntime.createRecognizer(context)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (!capture.isCurrent(captureToken)) return
                state.rmsAmplitude = normalizeRmsAmplitude(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (!capture.isCurrent(captureToken)) return
                state.rmsAmplitude = 0f
            }

            override fun onError(error: Int) {
                if (!capture.isCurrent(captureToken)) return
                withPrimaryMutation<Unit> {
                    if (!capture.finish(captureToken, ::destroyRecognizer)) return
                    state.rmsAmplitude = 0f
                    if (state.phase == VoicePhase.LISTENING) {
                        state.phase = VoicePhase.IDLE
                    }
                    val languageUnavailable = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    val message = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> if (preferArabic) "لم يتم التعرف على كلام" else "No speech match"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (preferArabic) "انتهى وقت الاستماع" else "Speech timeout"
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            if (preferArabic) "اللغة غير متاحة محليًا. ثبّت حزمة اللغة أو استخدم الكتابة."
                            else "This language is unavailable offline. Install its language pack or type."
                        else -> if (preferArabic) "خطأ في التعرف الصوتي المحلي ($error)" else "Local speech error ($error)"
                    }
                    if (languageUnavailable) state.recordRecognitionLanguageUnavailable(message)
                    else state.errorMessage = message
                }
            }

            override fun onResults(results: Bundle?) {
                if (!capture.isCurrent(captureToken)) return
                withPrimaryMutation<Unit> {
                    if (!capture.finish(captureToken, ::destroyRecognizer)) return
                    state.rmsAmplitude = 0f
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        state.liveTranscript = text
                        state.phase = VoicePhase.IDLE
                        onFinalTranscript(text)
                    } else {
                        state.phase = VoicePhase.IDLE
                    }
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
        recognizer.startListening(intent)
    }

    fun stopListening() {
        withPrimaryMutation<Unit> {
            runCatching { speechRecognizer?.stopListening() }
            state.rmsAmplitude = 0f
            if (state.phase == VoicePhase.LISTENING) {
                state.phase = VoicePhase.IDLE
            }
        }
    }

    fun cancelListening() {
        withPrimaryMutation<Unit> {
            capture.cancel()
            runCatching { speechRecognizer?.cancel() }
            destroyRecognizer()
            state.liveTranscript = ""
            state.rmsAmplitude = 0f
            if (state.phase == VoicePhase.LISTENING) state.phase = VoicePhase.IDLE
        }
    }

    fun setPausedForGeneration() {
        withPrimaryMutation<Unit> {
            stopListening()
            state.phase = VoicePhase.PAUSED_GENERATING
        }
    }

    fun speakAutomatically(rawText: String) {
        // A pending dictation takes precedence over passive reply playback.
        capture.runWhenInactive { speak(rawText) }
    }

    fun speak(rawText: String) {
        withPrimaryMutation<Unit> {
            stopListening()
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
            else state.phase = VoicePhase.SPEAKING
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
            if (utteranceId == null) return@post
            val current = playback.currentIdentity() == utteranceId
            if (!current && !primaryPlaybackHold.ownsTerminal(utteranceId)) return@post
            withPrimaryMutation<Unit> {
                primaryPlaybackHold.terminal(utteranceId)
                clearPrimaryPlaybackNoticeIfSettled()
                if (current) {
                    playback.finish(utteranceId, terminal) { failure ->
                        if (state.phase == VoicePhase.SPEAKING) {
                            state.phase = VoicePhase.IDLE
                        }
                        if (failure != null) reportPlaybackFailure(failure)
                    }
                }
            }
        }
    }

    /** Exact current primary Stop: retain local uncertainty if the API did not confirm stopping. */
    private fun stopPrimaryPlayback(target: String) {
        withPrimaryMutation<Unit> {
            if (playback.currentIdentity() !== target) return
            val stopped = runCatching { tts?.stop() == TextToSpeech.SUCCESS }.getOrDefault(false)
            if (!stopped || playback.currentIdentity() !== target) {
                primaryPlaybackHold.failedStop(target)
                val notice = if (isArabicUi()) "تعذّر تأكيد توقف القراءة الصوتية. حاول إيقافها مرة أخرى أو أغلق وضع الصوت."
                    else "Could not confirm local reading stopped. Try stopping again or close Voice Mode."
                primaryPlaybackNotice = notice
                state.errorMessage = notice
                return
            }
            primaryPlaybackHold.engineStopResult(true)
            clearPrimaryPlaybackNoticeIfSettled()
            playback.cancel()
            if (state.phase == VoicePhase.SPEAKING) state.phase = VoicePhase.IDLE
        }
    }

    private fun clearPrimaryPlaybackNoticeIfSettled() {
        if (primaryPlaybackHold.isHeld) return
        val notice = primaryPlaybackNotice
        if (notice != null && state.errorMessage == notice) state.errorMessage = null
        primaryPlaybackNotice = null
    }

    fun stopSpeaking() {
        withPrimaryMutation<Unit> {
            val pending = playback.currentIdentity()
            playback.cancel()
            val stopped = runCatching { tts?.stop() == TextToSpeech.SUCCESS }.getOrDefault(false)
            // Preserve existing emergency cancellation; a prior primary hold may
            // settle only on a successful call to this same local TTS engine.
            if (primaryPlaybackHold.isHeld) {
                if (stopped) {
                    primaryPlaybackHold.engineStopResult(true)
                    clearPrimaryPlaybackNoticeIfSettled()
                } else if (pending != null) primaryPlaybackHold.failedStop(pending)
            }
            if (state.phase == VoicePhase.SPEAKING) {
                state.phase = VoicePhase.IDLE
            }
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
        capture.cancel()
        val recognizer = speechRecognizer
        speechRecognizer = null
        runCatching { recognizer?.destroy() }
    }

    fun destroy() {
        revokePrimaryActions()
        destroyRecognizer()
        stopSpeaking()
        playback.destroy()
        runCatching { tts?.shutdown() }
        tts = null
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
