package com.silentexec.android.voice

/** Main-thread-only lifecycle and terminal ownership for one declared-local TTS engine. */
internal class LocalPlaybackSession {
    enum class Readiness { INITIALIZING, READY, FAILED, DESTROYED }
    enum class Failure { INITIALIZING, ENGINE_UNAVAILABLE, NO_LOCAL_VOICE, VOICE_REJECTED, INPUT_TOO_LONG, RATE_REJECTED, QUEUE_REJECTED, SYNTHESIS_ERROR, INTERRUPTED }
    enum class Terminal { DONE, ERROR, STOPPED }

    private val fence = VoicePlaybackFence()
    var readiness: Readiness = Readiness.INITIALIZING
        private set

    fun initialize(success: Boolean) {
        if (readiness == Readiness.INITIALIZING) {
            readiness = if (success) Readiness.READY else Readiness.FAILED
        }
    }

    fun readinessFailure(): Failure? = when (readiness) {
        Readiness.INITIALIZING -> Failure.INITIALIZING
        Readiness.READY -> null
        Readiness.FAILED, Readiness.DESTROYED -> Failure.ENGINE_UNAVAILABLE
    }

    fun queue(
        inputLength: Int,
        maxInputLength: Int,
        configureRate: () -> Boolean,
        speak: (String) -> Boolean,
    ): Failure? {
        readinessFailure()?.let { return it }
        if (inputLength > maxInputLength || maxInputLength <= 0) return Failure.INPUT_TOO_LONG
        if (!runCatching(configureRate).getOrDefault(false)) return Failure.RATE_REJECTED
        val id = fence.start()
        if (!runCatching { speak(id) }.getOrDefault(false)) {
            fence.finish(id)
            return Failure.QUEUE_REJECTED
        }
        return null
    }

    /** A callback only owns the current utterance once; explicit cancel fences all later callbacks. */
    fun finish(id: String?, terminal: Terminal, onFinished: (Failure?) -> Unit): Boolean {
        if (!fence.finish(id)) return false
        onFinished(when (terminal) {
            Terminal.DONE -> null
            Terminal.ERROR -> Failure.SYNTHESIS_ERROR
            Terminal.STOPPED -> Failure.INTERRUPTED
        })
        return true
    }

    internal fun currentIdentity(): String? = fence.currentIdentity()

    fun cancel() = fence.cancel()

    fun destroy() {
        cancel()
        readiness = Readiness.DESTROYED
    }
}

internal fun LocalPlaybackSession.Failure.message(arabic: Boolean): String = when (this) {
    LocalPlaybackSession.Failure.INITIALIZING -> if (arabic)
        "جارٍ تهيئة محرك قراءة النص. أعد المحاولة بعد قليل." else
        "The text-to-speech engine is starting. Try again shortly."
    LocalPlaybackSession.Failure.ENGINE_UNAVAILABLE -> if (arabic)
        "محرك قراءة النص غير متاح. تحقّق من محرك تحويل النص إلى كلام في إعدادات الهاتف." else
        "Text-to-speech is unavailable. Check the text-to-speech engine in phone Settings."
    LocalPlaybackSession.Failure.NO_LOCAL_VOICE -> if (arabic)
        "لا يوجد صوت محلي متاح لهذه اللغة. تحقّق من حزمة اللغة دون اتصال في إعدادات الهاتف." else
        "No installed offline voice is available for this language. Check offline voice packs in phone Settings."
    LocalPlaybackSession.Failure.VOICE_REJECTED -> if (arabic)
        "تعذّر تفعيل الصوت المحلي. تحقّق من المحرك وحزم الأصوات المحلية." else
        "Could not activate the offline voice. Check the engine and offline voice packs."
    LocalPlaybackSession.Failure.INPUT_TOO_LONG -> if (arabic)
        "النص أطول من الحد الذي يدعمه محرك القراءة." else
        "This text exceeds the speech engine's input limit."
    LocalPlaybackSession.Failure.RATE_REJECTED -> if (arabic)
        "تعذّر ضبط سرعة قراءة النص. جرّب سرعة أخرى أو تحقّق من المحرك." else
        "Could not set the speech rate. Try another rate or check the engine."
    LocalPlaybackSession.Failure.QUEUE_REJECTED -> if (arabic)
        "رفض محرك القراءة تشغيل النص. تحقّق من المحرك والصوت المحلي." else
        "The speech engine rejected playback. Check the engine and offline voice."
    LocalPlaybackSession.Failure.SYNTHESIS_ERROR -> if (arabic)
        "فشل تشغيل قراءة النص. تحقّق من المحرك والصوت المحلي ومخرج الوسائط." else
        "Speech playback failed. Check the engine, offline voice and media output."
    LocalPlaybackSession.Failure.INTERRUPTED -> if (arabic)
        "توقفت قراءة النص قبل الاكتمال. أعد المحاولة إذا أردت." else
        "Speech playback was interrupted. Retry if needed."
}
