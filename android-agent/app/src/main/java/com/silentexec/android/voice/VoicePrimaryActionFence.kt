package com.silentexec.android.voice

/** Presentation contains no platform authority; only a controller-issued receipt can dispatch. */
internal enum class VoicePrimaryPresentation {
    DISABLED, START, FINISH_CAPTURE, STOP_PLAYBACK, FINISHING, PLAYBACK_HELD
}

internal data class VoicePrimaryRender(
    val presentation: VoicePrimaryPresentation,
    val receipt: Any? = null,
)

/** Main-thread local action ownership. This is not an OS or process retirement receipt. */
internal class VoicePrimaryActionFence {
    private class Bound(
        val origin: Any,
        val kind: VoicePrimaryPresentation,
        val target: Any?,
        val arabic: Boolean,
    ) {
        val receipt = Any()
        fun matches(other: Bound): Boolean =
            origin === other.origin && kind == other.kind && target === other.target && arabic == other.arabic
    }

    private var origin: Any? = null
    private var initialAvailable = false
    private var issued: Bound? = null

    fun open(owner: Any): Boolean {
        if (origin != null) return false
        origin = owner
        initialAvailable = true
        issued = null
        return true
    }

    fun owns(owner: Any): Boolean = origin === owner

    fun currentOrigin(): Any? = origin

    fun close() {
        origin = null
        initialAvailable = false
        issued = null
    }

    /** Call synchronously before a real owner/resource transition, not from composition. */
    fun invalidate() {
        initialAvailable = false
        issued = null
    }

    private fun binding(
        phase: VoicePhase,
        capture: Any?,
        playback: Any?,
        available: Boolean,
        ownerCurrent: Boolean,
        startAllowed: Boolean,
        arabic: Boolean,
    ): Bound? {
        val owner = origin ?: return null
        if (!ownerCurrent) return null
        return when {
            phase == VoicePhase.LISTENING && capture != null ->
                Bound(owner, VoicePrimaryPresentation.FINISH_CAPTURE, capture, arabic)
            phase == VoicePhase.SPEAKING && playback != null ->
                Bound(owner, VoicePrimaryPresentation.STOP_PLAYBACK, playback, arabic)
            phase == VoicePhase.IDLE && capture == null && playback == null && available && startAllowed ->
                Bound(owner, VoicePrimaryPresentation.START, null, arabic)
            else -> null
        }
    }

    fun publish(
        phase: VoicePhase,
        capture: Any?,
        playback: Any?,
        available: Boolean,
        ownerCurrent: Boolean,
        startAllowed: Boolean,
        arabic: Boolean,
    ): VoicePrimaryRender {
        val next = binding(phase, capture, playback, available, ownerCurrent, startAllowed, arabic)
        if (next == null) {
            issued = null
            return VoicePrimaryRender(
                if (origin != null && ownerCurrent && phase == VoicePhase.IDLE && capture != null)
                    VoicePrimaryPresentation.FINISHING else VoicePrimaryPresentation.DISABLED,
            )
        }
        val current = issued?.takeIf { it.matches(next) } ?: next.also { issued = it }
        return VoicePrimaryRender(current.kind, current.receipt)
    }

    /** Fresh composer tap has separate one-use admission and cannot borrow a rendered receipt. */
    fun claimInitial(owner: Any, phase: VoicePhase, capture: Any?, playback: Any?, startAllowed: Boolean): Boolean {
        if (!owns(owner) || !initialAvailable) return false
        initialAvailable = false
        issued = null
        return startAllowed && phase == VoicePhase.IDLE && capture == null && playback == null
    }

    /** Verify the exact current binding and retire its receipt before the caller performs any effect. */
    fun claim(
        receipt: Any?,
        phase: VoicePhase,
        capture: Any?,
        playback: Any?,
        available: Boolean,
        ownerCurrent: Boolean,
        startAllowed: Boolean,
        arabic: Boolean,
    ): VoicePrimaryPresentation? {
        val current = issued ?: return null
        if (receipt == null || current.receipt !== receipt) return null
        issued = null
        initialAvailable = false
        val live = binding(phase, capture, playback, available, ownerCurrent, startAllowed, arabic) ?: return null
        return current.kind.takeIf { current.matches(live) }
    }
}

/** Local TTS stop uncertainty; neither a null token nor a timeout proves retirement. */
internal class VoicePrimaryPlaybackHold {
    private var uncertainId: String? = null
    private var multipleOrUnknown = false

    val isHeld: Boolean get() = uncertainId != null || multipleOrUnknown

    fun failedStop(target: String?) {
        if (target == null) {
            multipleOrUnknown = true
        } else if (uncertainId == null) {
            uncertainId = target
        } else if (uncertainId != target) {
            multipleOrUnknown = true
        }
    }

    fun ownsTerminal(target: String): Boolean =
        !multipleOrUnknown && uncertainId == target

    /** A matching real terminal settles only that exact local utterance. */
    fun terminal(target: String) {
        if (ownsTerminal(target)) uncertainId = null
    }

    /** Only the same controller's successful local engine stop settles all its local stop holds. */
    fun engineStopResult(success: Boolean) {
        if (success) {
            uncertainId = null
            multipleOrUnknown = false
        }
    }
}
