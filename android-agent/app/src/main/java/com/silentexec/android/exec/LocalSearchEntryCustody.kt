package com.silentexec.android.exec

import com.silentexec.android.core.EmptyTaskSaveResult
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One ordered mission and one redacted review-only checkpoint. Caller supplies
 * its existing engine lock (engine -> store order), current pure owner/approval
 * predicate and store adapter. No Android observation/action in a claim.
 */
internal class LocalSearchEntryCustody(
    private val engineLock: Any,
    private val store: Store,
    private val authorised: () -> Boolean,
    private val externallyStopped: () -> Boolean
) {
    interface Store {
        fun reserve(): EmptyTaskSaveResult
        fun claimCurrent(claim: () -> Unit): Boolean
        fun retireCurrent(): Boolean
    }
    enum class Step { LAUNCH, SEARCH_CLICK, SEARCH_TYPE }
    enum class Outcome { NO_DISPATCH, REVIEW_REQUIRED, CLEANUP_UNCERTAIN, FIELD_FILLED, ALREADY_USED }
    private val runUsed = AtomicBoolean(false)
    private val stop = AtomicBoolean(false)
    private var reserved = false
    private var next = 0
    private var claimAttempted = false
    private var claimed = false
    private var potentialEffect = false
    private var launchClaimGranted = false
    private var terminal: Outcome? = null

    /** External cancellation/ownership loss is irrevocable once observed. */
    fun stopped(): Boolean {
        if (Thread.currentThread().isInterrupted ||
            !runCatching { !externallyStopped() && authorised() }.getOrDefault(false)) stop.set(true)
        return stop.get()
    }

    /** The owning Agent's Stop calls this under the same engine lock. */
    fun markCancelledOrReadCommitted(): Outcome? = synchronized(engineLock) {
        terminal?.takeIf { it == Outcome.FIELD_FILLED } ?: run { stop.set(true); null }
    }

    /** Null means the exact clean checkpoint was reserved. */
    fun begin(): Outcome? = synchronized(engineLock) {
        if (!runUsed.compareAndSet(false, true)) return@synchronized Outcome.ALREADY_USED
        if (stopped()) return@synchronized Outcome.NO_DISPATCH
        when (runCatching { store.reserve() }.getOrDefault(EmptyTaskSaveResult.UNCERTAIN)) {
            EmptyTaskSaveResult.SAVED -> { reserved = true; null }
            EmptyTaskSaveResult.OCCUPIED, EmptyTaskSaveResult.UNREADABLE -> Outcome.REVIEW_REQUIRED
            EmptyTaskSaveResult.UNCERTAIN -> Outcome.CLEANUP_UNCERTAIN
        }
    }

    /**
     * Invoke only a synchronous pure receipt-claim callback in the store
     * monitor. Mark possible external effect before releasing either lock.
     * A missing or changed slot cannot authorize a continuation.
     */
    fun <T : Any> claim(step: Step, admissionCurrent: Boolean, commit: () -> T?): T? =
        synchronized(engineLock) {
            if (!reserved || terminal != null || step.ordinal != next || claimAttempted)
                return@synchronized null
            // A denied/failed attempt for the current stage is irreversibly
            // consumed too. Only verified progress can open the next stage.
            claimAttempted = true
            if (!admissionCurrent || stopped()) return@synchronized null
            var issued: T? = null
            val caller = Thread.currentThread()
            var callbackOpen = true
            var callbackCalled = false
            val invalidCallback = AtomicBoolean(false)
            val current = try {
                store.claimCurrent {
                    if (Thread.currentThread() !== caller || !callbackOpen || callbackCalled) {
                        invalidCallback.set(true)
                    } else {
                        callbackCalled = true
                        if (!stopped()) {
                            // A throwing or denied callback cannot prove no effect;
                            // it never grants dispatch, but preserve the marker.
                            potentialEffect = true
                            issued = commit()
                        }
                    }
                }
            } catch (_: Exception) {
                false
            } finally {
                callbackOpen = false
            }
            if (invalidCallback.get()) potentialEffect = true
            // A receipt created inside a failed store claim is never granted
            // to the caller and cannot unlock verified progress.
            if (!current || !callbackCalled || invalidCallback.get() || issued == null || stopped())
                return@synchronized null
            claimed = true
            if (step == Step.LAUNCH) launchClaimGranted = true
            issued
        }

    /** True only after the exact successful launch claim returned, not merely a possible effect. */
    fun hasGrantedLaunchClaim(): Boolean = synchronized(engineLock) { launchClaimGranted }

    /** Only actual independent verification permits the next stage. */
    fun verified(step: Step): Boolean = synchronized(engineLock) {
        if (!reserved || terminal != null || step.ordinal != next || !claimed || stopped()) false
        else { next++; claimAttempted = false; claimed = false; true }
    }

    /** A driver contract violation/uncertain handoff can occur without a receipt. */
    fun markUncertain() = synchronized(engineLock) { potentialEffect = true }

    /**
     * Final result and exact retirement are one ownership linearization point.
     * Any incomplete/uncertain run with possible effect remains review-only.
     * No model/tool/action occurs here. Never resume a partial mission.
     */
    fun finish(verifiedStillCurrent: () -> Boolean = { true }): Outcome = synchronized(engineLock) {
        terminal?.let { return@synchronized it }
        check(reserved)
        val filled = next == Step.entries.size && !stopped() &&
            runCatching { verifiedStillCurrent() }.getOrDefault(false)
        val result = if (!filled && potentialEffect) Outcome.REVIEW_REQUIRED
        else if (!runCatching { store.retireCurrent() }.getOrDefault(false)) Outcome.CLEANUP_UNCERTAIN
        else if (filled) Outcome.FIELD_FILLED else Outcome.NO_DISPATCH
        terminal = result
        result
    }
}
