package com.silentexec.android.voice

import java.util.concurrent.atomic.AtomicBoolean

internal enum class LocalDictationLanguage { ARABIC, ENGLISH }
internal enum class SpeechPresence { SPEECH, NO_SPEECH, UNAVAILABLE }

internal class DictationCancellation internal constructor(
    private val ownerIsActive: () -> Boolean
) {
    private val cancelled = AtomicBoolean(false)
    fun isCancelled(): Boolean = cancelled.get() || !ownerIsActive()
    internal fun cancel() { cancelled.set(true) }
}

/** Native adapter contract, not an implemented speech model. No retained PCM. */
internal fun interface LocalPcmDecoder {
    /**
     * Return (including Failed) only after all native work and its context
     * cleanup have finished. Throw if cleanup cannot be verified.
     * Read cancellation at entry and cooperatively during native work.
     * Never retain, persist, upload, or log the provided PCM. Bound native
     * output before allocating a String (4096 UTF-16 code units maximum).
     */
    fun decode(
        pcm: ShortArray,
        language: LocalDictationLanguage,
        cancellation: DictationCancellation
    ): LocalDecodeOutcome
}

internal sealed interface LocalDecodeOutcome {
    data class Text(val value: String) : LocalDecodeOutcome
    data object NoSpeech : LocalDecodeOutcome
    data object Failed : LocalDecodeOutcome
}

internal enum class DictationFailure { CAPTURE, VAD, RUNTIME_BUSY, RUNTIME_RELEASE, DECODE }
internal sealed interface LocalDictationOutcome {
    /** Editable draft only; neither the bridge nor decoder may submit it. */
    data class Draft(val text: String) : LocalDictationOutcome
    data object NoSpeech : LocalDictationOutcome
    data class Failed(val reason: DictationFailure) : LocalDictationOutcome
}

/**
 * Candidate worker-owned capture-to-decoder bridge. A single instance must
 * be retained by the eventual process owner; no current UI or ASR route
 * calls it. The injected decoder permit must represent the application's
 * actual exclusive heavy-runtime admission, including release of resident
 * LLM contexts. No permit means no decode. No cloud fallback is provided.
 *
 * Finishing recording can decode; cancellation discards any output. The
 * actual worker reservation survives cancellation until source/decoder
 * cleanup returns. Only one live ticket may consume an outcome exactly once.
 */
internal class LocalPcmDraftBridge(
    // VAD must also return only after cleanup and must not retain/store PCM.
    private val presence: (ShortArray, DictationCancellation) -> SpeechPresence,
    private val reserveDecoder: () -> AutoCloseable?,
    private val decoder: LocalPcmDecoder
) {
    class Owner internal constructor(private val foreground: VoiceForegroundEpochGate.Epoch? = null) {
        private val active = AtomicBoolean(true)
        internal fun isActive(): Boolean = active.get() && (foreground?.isActive() != false)
        internal fun invalidate() {
            active.set(false)
            foreground?.detachCancellation(this)
        }
    }
    class Ticket internal constructor()
    sealed interface Admission {
        data class Accepted(val ticket: Ticket) : Admission
        data object Busy : Admission
        data object Quarantined : Admission
        data object StaleOwner : Admission
    }

    private class Work(
        val ticket: Ticket,
        val owner: Owner,
        val capture: BoundedPcm16Capture,
        val language: LocalDictationLanguage
    ) {
        val cancellation = DictationCancellation(owner::isActive)
        var started = false
        var outcome: LocalDictationOutcome? = null
    }

    private val lock = Any()
    private var currentOwner: Owner? = null
    private var reserved: Work? = null
    private var live: Work? = null
    private var quarantined = false

    /**
     * Replace the UI generation. Revocation is visible to the worker and any
     * cooperative decoder immediately; no new request can overtake its drain.
     */
    // Isolated orchestration fixtures only. A future actual Activity caller
    // must use activateForegroundOwner, plus the VM exclusive transition.
    internal fun activateOwner(): Owner = checkNotNull(activateOwnerInternal(null))

    fun activateForegroundOwner(foreground: VoiceForegroundEpochGate.Epoch): Owner? =
        activateOwnerInternal(foreground)

    private fun activateOwnerInternal(foreground: VoiceForegroundEpochGate.Epoch?): Owner? {
        val owner = Owner(foreground)
        val oldCapture = synchronized(lock) {
            // Cancellation runs outside the foreground gate lock. Holding this
            // lock through registration/currentOwner assignment makes a racing
            // pause retire this exact request, never the replacement.
            if (foreground != null && !foreground.bindCancellation(owner) { retireOwner(owner) }) return null
            val old = currentOwner
            old?.invalidate()
            live?.outcome = null
            live = null
            currentOwner = owner
            reserved?.takeIf { it.owner === old }?.capture
        }
        oldCapture?.cancel()
        return owner.takeIf { it.isActive() }
    }

    fun retireOwner(owner: Owner) {
        val capture = synchronized(lock) {
            if (currentOwner !== owner) return
            owner.invalidate()
            live?.outcome = null
            live = null
            currentOwner = null
            reserved?.takeIf { it.owner === owner }?.capture
        }
        capture?.cancel()
    }

    fun begin(owner: Owner, capture: BoundedPcm16Capture, language: LocalDictationLanguage): Admission =
        synchronized(lock) {
            if (currentOwner !== owner || !owner.isActive()) return@synchronized Admission.StaleOwner
            if (quarantined) return@synchronized Admission.Quarantined
            if (reserved != null) return@synchronized Admission.Busy
            // An unconsumed previous generation is obsolete on replacement.
            live?.outcome = null
            val work = Work(Ticket(), owner, capture, language)
            reserved = work
            live = work
            Admission.Accepted(work.ticket)
        }

    fun finishRecording(ticket: Ticket) {
        val capture = synchronized(lock) {
            reserved?.takeIf { it.ticket === ticket && live === it && !it.cancellation.isCancelled() }
                ?.capture
        }
        capture?.requestStop()
    }

    fun cancel(ticket: Ticket) {
        val capture = synchronized(lock) {
            val work = live?.takeIf { it.ticket === ticket } ?: return
            work.cancellation.cancel()
            work.outcome = null
            live = null
            work.capture
        }
        capture.cancel()
    }

    /** Call only if dispatch failed and the worker never started. */
    fun abandonBeforeStart(ticket: Ticket): Boolean {
        val capture = synchronized(lock) {
            val work = reserved?.takeIf { it.ticket === ticket && !it.started } ?: return false
            work.cancellation.cancel()
            work.outcome = null
            if (live === work) live = null
            reserved = null
            work.capture
        }
        capture.cancel()
        return true
    }

    /** Owning worker only; false indicates a stale, duplicate, or abandoned ticket. */
    fun runWorker(ticket: Ticket): Boolean {
        val work = synchronized(lock) {
            val current = reserved?.takeIf { it.ticket === ticket && !it.started } ?: return false
            current.started = true
            current
        }
        var result: LocalDictationOutcome? = null
        try {
            result = execute(work)
        } catch (_: Exception) {
            // Do not expose native/server exception bodies or input text.
            result = LocalDictationOutcome.Failed(DictationFailure.DECODE)
        } finally {
            synchronized(lock) {
                if (live === work && !work.cancellation.isCancelled()) {
                    work.outcome = result ?: LocalDictationOutcome.Failed(DictationFailure.DECODE)
                }
                if (reserved === work) reserved = null
            }
        }
        return true
    }

    /** Call only from the current admitted UI owner. A stale ticket returns null. */
    fun takeOutcome(owner: Owner, ticket: Ticket): LocalDictationOutcome? = synchronized(lock) {
        val work = live?.takeIf { it.owner === owner && currentOwner === owner && it.ticket === ticket &&
            reserved !== it && !it.cancellation.isCancelled() }
            ?: return@synchronized null
        val result = work.outcome ?: return@synchronized null
        work.outcome = null
        live = null
        result
    }

    private fun execute(work: Work): LocalDictationOutcome? {
        if (work.cancellation.isCancelled()) return null
        val capture = work.capture.capture()
        return when (capture) {
            is PcmCaptureOutcome.Completed -> try {
                if (work.cancellation.isCancelled()) return null
                val pcm = capture.samples
                if (pcm.isEmpty() || pcm.size > BoundedPcm16Capture.MAX_SAMPLES) {
                    return LocalDictationOutcome.Failed(DictationFailure.CAPTURE)
                }
                val vad = try {
                    presence(pcm, work.cancellation)
                } catch (failure: Throwable) {
                    // A thrown adapter exception cannot attest native cleanup.
                    synchronized(lock) { quarantined = true }
                    if (failure is Exception) SpeechPresence.UNAVAILABLE else throw failure
                }
                if (work.cancellation.isCancelled()) return null
                when (vad) {
                    SpeechPresence.NO_SPEECH -> LocalDictationOutcome.NoSpeech
                    SpeechPresence.UNAVAILABLE -> LocalDictationOutcome.Failed(DictationFailure.VAD)
                    SpeechPresence.SPEECH -> decode(work, pcm)
                }
            } finally {
                capture.wipe()
            }
            PcmCaptureOutcome.Empty -> LocalDictationOutcome.NoSpeech
            PcmCaptureOutcome.Cancelled -> null
            is PcmCaptureOutcome.Failed -> LocalDictationOutcome.Failed(DictationFailure.CAPTURE)
        }
    }

    private fun decode(work: Work, pcm: ShortArray): LocalDictationOutcome? {
        if (work.cancellation.isCancelled()) return null
        val permit = try {
            reserveDecoder()
        } catch (failure: Throwable) {
            // Admission threw before a verifiable permit could be returned.
            synchronized(lock) { quarantined = true }
            if (failure is Exception) return LocalDictationOutcome.Failed(DictationFailure.RUNTIME_RELEASE)
            throw failure
        } ?: return LocalDictationOutcome.Failed(DictationFailure.RUNTIME_BUSY)

        var result: LocalDictationOutcome? = null
        var released = false
        try {
            if (!work.cancellation.isCancelled()) {
                val decoded = try {
                    decoder.decode(pcm, work.language, work.cancellation)
                } catch (failure: Throwable) {
                    // Typed Failed is permitted only after native cleanup.
                    // An unexpected throw instead closes future admission.
                    synchronized(lock) { quarantined = true }
                    if (failure is Exception) LocalDecodeOutcome.Failed else throw failure
                }
                if (!work.cancellation.isCancelled()) {
                    result = when (decoded) {
                        is LocalDecodeOutcome.Text -> {
                            // Bound output kept in memory for an editable draft.
                            if (decoded.value.length > MAX_DRAFT_CHARS) {
                                LocalDictationOutcome.Failed(DictationFailure.DECODE)
                            } else {
                                val draft = decoded.value.trim()
                                if (draft.isEmpty()) LocalDictationOutcome.Failed(DictationFailure.DECODE)
                                else LocalDictationOutcome.Draft(draft)
                            }
                        }
                        LocalDecodeOutcome.NoSpeech -> LocalDictationOutcome.NoSpeech
                        LocalDecodeOutcome.Failed -> LocalDictationOutcome.Failed(DictationFailure.DECODE)
                    }
                }
            }
        } finally {
            try {
                permit.close()
                released = true
            } catch (_: Exception) {
                // A failed release is never a successful transcript.
            } finally {
                if (!released) synchronized(lock) { quarantined = true }
            }
        }
        if (!released || synchronized(lock) { quarantined })
            return LocalDictationOutcome.Failed(DictationFailure.RUNTIME_RELEASE)
        return if (work.cancellation.isCancelled()) null else result
    }

    companion object {
        private const val MAX_DRAFT_CHARS = 4096
    }
}
