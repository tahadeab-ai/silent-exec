package com.silentexec.android.voice

internal enum class PcmRecorderAdmissionFailure { BUSY, QUARANTINED }

internal class PcmRecorderAdmissionException(val reason: PcmRecorderAdmissionFailure) :
    IllegalStateException(
        if (reason == PcmRecorderAdmissionFailure.BUSY) "Local microphone is already owned"
        else "Local microphone cleanup could not be confirmed; restart the app"
    )

/**
 * Exactly one recorder construction/ownership per gate. Calls hold the lock
 * only for token transitions, never for AudioRecord calls. Production uses a
 * single process-wide instance for the local PCM adapter (not platform ASR).
 */
internal class PcmRecorderGate {
    private var owner: Any? = null
    private var quarantined = false

    @Synchronized
    fun acquire(): Lease {
        if (quarantined) throw PcmRecorderAdmissionException(PcmRecorderAdmissionFailure.QUARANTINED)
        if (owner != null) throw PcmRecorderAdmissionException(PcmRecorderAdmissionFailure.BUSY)
        val token = Any()
        owner = token
        return Lease(this, token)
    }

    @Synchronized
    private fun finish(token: Any, releaseConfirmed: Boolean) {
        // Late or duplicate cleanup must not release or poison a replacement.
        if (owner !== token) return
        if (!releaseConfirmed) quarantined = true
        owner = null
    }

    internal class Lease internal constructor(
        private val gate: PcmRecorderGate,
        private val token: Any
    ) {
        /** Called only when the actual recorder release returned, or failed. */
        fun finish(releaseConfirmed: Boolean) = gate.finish(token, releaseConfirmed)
    }
}
