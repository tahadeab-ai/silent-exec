package com.silentexec.android.voice

/** One rendered control never changes its meaning at dispatch time. */
internal enum class VoiceActionKind { START, FINISH, CANCEL, STOP_PLAYBACK, NONE }

internal class VoiceActionTicket(
    val kind: VoiceActionKind,
    internal val generation: Any,
    internal val captureToken: Any?
) {
    fun matches(currentKind: VoiceActionKind, currentGeneration: Any,
                currentCaptureToken: Any?, overlayOpen: Boolean): Boolean =
        overlayOpen && kind == currentKind && generation === currentGeneration &&
            captureToken === currentCaptureToken
}

/** Main-thread gate for callbacks from the current Android speech capture. */
internal class VoiceCaptureFence {
    private var active: Any? = null
    private var finalizing: Any? = null
    private var ready: Any? = null

    fun start(): Any = Any().also { active = it; finalizing = null; ready = null }
    fun isCurrent(token: Any): Boolean = active === token
    fun hasActiveCapture(): Boolean = active != null
    fun activeToken(): Any? = active
    fun isFinalizing(token: Any): Boolean = isCurrent(token) && finalizing === token

    fun markReady(token: Any): Boolean {
        if (!isCurrent(token) || finalizing === token) return false
        ready = token
        return true
    }

    /** The exact pending startup or finalization can expire only once. */
    fun expirePending(token: Any, awaitingFinal: Boolean, onExpired: () -> Unit): Boolean {
        if (!isCurrent(token)) return false
        if (awaitingFinal) {
            if (finalizing !== token) return false
        } else if (ready === token || finalizing === token) return false
        return finish(token, onExpired)
    }

    /** Exactly one transition from capturing to awaiting the terminal callback. */
    fun beginFinalization(token: Any): Boolean {
        if (!isCurrent(token) || finalizing === token) return false
        finalizing = token
        return true
    }

    fun launch(startPlatformCapture: (Any) -> Unit, onStartFailure: () -> Unit) {
        val token = start()
        try {
            startPlatformCapture(token)
        } catch (_: RuntimeException) {
            // Do not clean up a replacement capture or deliver two terminal callbacks.
            finish(token, onStartFailure)
        }
    }

    /** Finishing capture remains active until its final callback or explicit cancellation. */
    fun runWhenInactive(action: () -> Unit): Boolean {
        if (active != null) return false
        action()
        return true
    }

    fun finish(token: Any, onFinished: () -> Unit = {}): Boolean {
        if (!isCurrent(token)) return false
        cancel()
        onFinished()
        return true
    }

    fun cancel() {
        active = null
        finalizing = null
        ready = null
    }
}

/** Main-thread gate for the current TextToSpeech utterance, keyed by Android's callback ID. */
internal class VoicePlaybackFence {
    private var activeId: String? = null

    fun start(): String = java.util.UUID.randomUUID().toString().also { activeId = it }

    fun finish(id: String?): Boolean {
        if (id == null || activeId != id) return false
        cancel()
        return true
    }

    fun cancel() {
        activeId = null
    }
}

internal fun appendVoiceDraft(draft: String, transcript: String): String {
    val text = transcript.trim()
    if (text.isEmpty()) return draft
    return if (draft.isBlank()) text else draft.trimEnd() + " " + text
}
