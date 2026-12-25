package com.silentexec.android.nlp

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class ExclusiveVoicePreparation { READY, CANCELLED, RELEASE_FAILED, ALREADY_STARTED }

/**
 * Worker-side transition from an idle session owner to an exclusive voice
 * runtime. Reservation precedes dispatch; release of resident LLM contexts
 * is mandatory before the same worker may enter a future voice native call.
 * No speech model is loaded by this class.
 *
 * Cancellation never closes a running worker. The worker must attest native
 * voice cleanup (or that it never opened a voice context) before releasing
 * a READY permit. Uncertain release quarantines the entire process gate.
 */
internal class ExclusiveVoiceRuntimeTransition(
    private val work: ProcessRuntimeOwnership.ExclusiveWork,
    private val releaseResidentRuntimes: () -> Result<Unit>,
    private val onFinished: () -> Unit = {},
    private val ownerIsActive: () -> Boolean = { true },
    private val foregroundIdentity: Any? = null
) {
    private enum class State { RESERVED, PREPARING, READY, FINISHED }
    private val state = AtomicReference(State.RESERVED)
    private val cancelled = AtomicBoolean(false)
    private val shortTransactionClaimed = AtomicBoolean(false)
    @Volatile private var workerThread: Thread? = null

    fun isCancelled(): Boolean = cancelled.get() || !work.isActive() || !ownerIsActive()

    /** Only the exact live foreground reservation may create one short transaction. */
    internal fun claimShortVoiceTransaction(foreground: Any): Boolean =
        foregroundIdentity === foreground && state.get() == State.RESERVED && !isCancelled() &&
            shortTransactionClaimed.compareAndSet(false, true)

    /** Cleanup probes remain worker-owned after pause or cancellation. */
    internal fun ownsCleanupOnCurrentWorker(): Boolean =
        workerThread === Thread.currentThread() && state.get() == State.READY

    /** Main/owner cancellation; never invokes native cleanup concurrently. */
    fun cancel() {
        cancelled.set(true)
        // If dispatch has not happened, no native voice work can exist.
        // Otherwise the actual worker owns release until it returns.
        if (state.compareAndSet(State.RESERVED, State.FINISHED)) complete(cleanupSucceeded = true)
    }

    /** Call only on the reserved worker; never on the UI thread. */
    fun prepareOnWorker(): ExclusiveVoicePreparation {
        if (!state.compareAndSet(State.RESERVED, State.PREPARING)) {
            return if (isCancelled()) ExclusiveVoicePreparation.CANCELLED
            else ExclusiveVoicePreparation.ALREADY_STARTED
        }
        workerThread = Thread.currentThread()
        if (isCancelled()) {
            finishPreparation(cleanupSucceeded = true)
            return ExclusiveVoicePreparation.CANCELLED
        }

        val result = runCatching { releaseResidentRuntimes().getOrThrow() }
        if (result.isFailure) {
            finishPreparation(cleanupSucceeded = false)
            val failure = checkNotNull(result.exceptionOrNull())
            if (failure !is Exception) throw failure
            return ExclusiveVoicePreparation.RELEASE_FAILED
        }
        // Only this worker may leave PREPARING. No voice context has been
        // opened yet; if ownership changed, release the clean reservation.
        check(state.compareAndSet(State.PREPARING, State.READY))
        if (isCancelled()) {
            check(finishAfterVoiceCleanup(confirmedReleased = true))
            return ExclusiveVoicePreparation.CANCELLED
        }
        return ExclusiveVoicePreparation.READY
    }

    /**
     * Recheck on the same worker immediately before any future native voice
     * acquisition. A cancellation race cannot free this exclusive reservation.
     */
    fun canLoadOnCurrentWorker(): Boolean =
        workerThread === Thread.currentThread() && state.get() == State.READY && !isCancelled()

    /**
     * Owning worker only. True requires actual voice context cleanup, or
     * proof that a voice context was never created. False is fail-closed.
     * A stale or foreign-thread call cannot release a newer worker.
     */
    fun finishAfterVoiceCleanup(confirmedReleased: Boolean): Boolean {
        if (workerThread !== Thread.currentThread()) return false
        if (!state.compareAndSet(State.READY, State.FINISHED)) return false
        complete(cleanupSucceeded = confirmedReleased)
        return true
    }

    private fun finishPreparation(cleanupSucceeded: Boolean) {
        check(state.compareAndSet(State.PREPARING, State.FINISHED))
        complete(cleanupSucceeded)
    }

    private fun complete(cleanupSucceeded: Boolean) {
        workerThread = null
        try {
            work.finish(cleanupSucceeded)
        } finally {
            onFinished()
        }
    }
}
