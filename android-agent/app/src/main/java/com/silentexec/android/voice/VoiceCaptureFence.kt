package com.silentexec.android.voice

/** Main-thread gate for callbacks from the current Android speech capture. */
internal class VoiceCaptureFence {
    private var active: Any? = null

    fun start(): Any = Any().also { active = it }
    fun isCurrent(token: Any): Boolean = active === token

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

    /** Explicit playback is refused, not queued, while a capture owns the final callback. */
    fun requestExplicitPlayback(onRefused: () -> Unit, action: () -> Unit): Boolean {
        if (runWhenInactive(action)) return true
        onRefused()
        return false
    }

    fun finish(token: Any, onFinished: () -> Unit = {}): Boolean {
        if (!isCurrent(token)) return false
        cancel()
        onFinished()
        return true
    }

    fun cancel() {
        active = null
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
