package com.silentexec.android.voice

/** Main-thread gate for callbacks from the current Android speech capture. */
internal class VoiceCaptureFence {
    private var active: Any? = null

    fun start(): Any = Any().also { active = it }
    fun isCurrent(token: Any): Boolean = active === token

    fun finish(token: Any): Boolean {
        if (!isCurrent(token)) return false
        cancel()
        return true
    }

    fun cancel() {
        active = null
    }
}

internal fun appendVoiceDraft(draft: String, transcript: String): String {
    val text = transcript.trim()
    if (text.isEmpty()) return draft
    return if (draft.isBlank()) text else draft.trimEnd() + " " + text
}
