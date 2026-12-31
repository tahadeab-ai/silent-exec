package com.silentexec.android.exec

import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.STRICT_GENERIC_REVIEW_GOAL
import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericDirectAttempt.Result
import java.util.Collections

/**
 * Test-only pure custody prototype for a future confirmed, single-screen local action.
 * No authority is created here: the caller must already own the exact user
 * consent, runtime, checkpoint and strict platform observations. Every
 * transition uses the caller's existing engine/Stop lock. The caller must
 * invoke claim transitions inside TaskStateStore.claimIfCurrent, and call
 * settlement with the exact store retirement callback. No Binder or model
 * calls may occur under this lock. This class exists only in the test source set and is intentionally unwired.
 */
internal class StrictSingleActionLifecycle(
    private val checkpointLock: Any,
    private val checkpoint: PersistedTaskState,
    private val selected: LocalLauncherIdentity
) {
    enum class Outcome {
        // No *proven owned* marker. The store may contain an existing or
        // uncertain marker; this outcome never claims the store is empty.
        NO_OWNED_MARKER,
        NO_DISPATCH,
        LAUNCH_ONLY,
        REVIEW_ONLY,
        CLEANUP_UNCERTAIN
    }

    enum class SaveAdmission {
        OWNED_READY,
        OWNED_NOT_ADMISSIBLE,
        NOT_OWNED,
        REJECTED_STALE
    }

    /** Immutable settlement, not proof that an arbitrary user goal is complete. */
    class Terminal internal constructor(val outcome: Outcome) {
        override fun toString(): String = "StrictSingleActionTerminal($outcome)"
    }

    private enum class Stage { NEW, SAVE_DENIED, SAVED, LAUNCH_BEGUN, LAUNCH_UNCERTAIN, LAUNCH_VERIFIED, FRAME_PINNED, TICKET_BOUND, ACTION_DENIED, ACTION_BEGUN, CLOSED }

    private var stage = Stage.NEW
    private var stopped = false
    private var launchBegun = false
    private var launchVerified = false
    private var actionBegun = false
    private var invalidReceipt = false
    private var pinned: IndexedPlanningWindow? = null
    private var boundTicket: StrictGenericActionGate.Ticket? = null
    private var actionReceipt: AttemptReceipt? = null
    private var terminal: Terminal? = null

    init {
        require(exactMarker())
        require(selected.packageName.isNotBlank() && selected.activityName.isNotBlank())
    }

    private fun exactMarker(): Boolean = checkpoint.isStrictGenericReviewOnly() &&
        checkpoint.modelFree && !checkpoint.checkpointId.isNullOrBlank() &&
        checkpoint.goal == STRICT_GENERIC_REVIEW_GOAL &&
        checkpoint.workingMemory.goal == STRICT_GENERIC_REVIEW_GOAL &&
        checkpoint.workingMemory.maxSteps == 1 && checkpoint.stepHistory.isEmpty() &&
        checkpoint.workingMemory.planSteps.isEmpty() && checkpoint.workingMemory.scratchpad.isEmpty()

    private fun locked() = check(Thread.holdsLock(checkpointLock))

    /**
     * Caller must perform the exact saveIfEmpty and record its result under
     * this same owner lock. Never asynchronously save after closure. A
     * successful save observed after Stop still owns the exact marker even
     * though no launch may be admitted. Stale results cannot reopen custody.
     */
    fun savedUnderLock(result: EmptyTaskSaveResult): SaveAdmission {
        locked()
        if (stage != Stage.NEW) return SaveAdmission.REJECTED_STALE
        if (result != EmptyTaskSaveResult.SAVED) {
            stage = Stage.SAVE_DENIED
            return SaveAdmission.NOT_OWNED
        }
        stage = Stage.SAVED
        return if (stopped || !exactMarker()) SaveAdmission.OWNED_NOT_ADMISSIBLE
        else SaveAdmission.OWNED_READY
    }

    fun canClaimLaunchUnderLock(): Boolean {
        locked()
        return stage == Stage.SAVED && !stopped && exactMarker()
    }

    /** The only launch admission transition, inside the caller's exact store claim. */
    fun launchClaimedUnderLock(): Boolean {
        locked()
        if (!canClaimLaunchUnderLock()) return false
        launchBegun = true
        stage = Stage.LAUNCH_BEGUN
        return true
    }

    /** Exact result from the already-consumed explicit dispatch. No second launch. */
    fun launchVerifiedUnderLock(outcome: ExplicitAppLaunchDispatch.Outcome): Boolean {
        locked()
        if (stage != Stage.LAUNCH_BEGUN) return false
        if (stopped || !exactMarker() || outcome != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) {
            stage = Stage.LAUNCH_UNCERTAIN
            return false
        }
        launchVerified = true
        stage = Stage.LAUNCH_VERIFIED
        return true
    }

    /** The caller must supply an actual strict Ready frame after verified launch. */
    fun pinFrameUnderLock(ready: StrictGenericPlanningResult.Ready): Boolean {
        locked()
        val w = ready.planningWindow
        if (stage != Stage.LAUNCH_VERIFIED) return false
        if (stopped || !exactMarker() || w.packageName != selected.packageName || w.windowId < 0 || w.orientation !in setOf(1, 2) ||
            !w.foldChildLabels || w.elements.isEmpty() ||
            w.elements.size > TreeCompressor.MAX_AGENT_ELEMENTS ||
            w.elements.any { it.index <= 0 } || w.elements.map { it.index }.toSet().size != w.elements.size) {
            stage = Stage.ACTION_DENIED
            return false
        }
        pinned = w.copy(elements = Collections.unmodifiableList(w.elements.map { it.copy() }))
        stage = Stage.FRAME_PINNED
        return true
    }

    /** Bind the only model proposal. An invalid proposal cannot be replaced. */
    fun bindTicketUnderLock(ticket: StrictGenericActionGate.Ticket): Boolean {
        locked()
        if (stage != Stage.FRAME_PINNED) return false
        if (stopped || !exactMarker() || ticket.kind != Kind.CLICK || ticket.expectedClickMarker != null ||
            !ticket.nodeKey.isCheckable || ticket.planned != pinned) {
            stage = Stage.ACTION_DENIED
            return false
        }
        boundTicket = ticket
        stage = Stage.TICKET_BOUND
        return true
    }

    /** Check before invoking the runner's one-shot commit inside the store claim. */
    fun canClaimActionUnderLock(ticket: StrictGenericActionGate.Ticket): Boolean {
        locked()
        return stage == Stage.TICKET_BOUND && !stopped && exactMarker() && ticket === boundTicket
    }

    /**
     * Called immediately after the runner's commit yields a begun receipt,
     * BEFORE unlocking. A malformed/mismatched begun receipt still records
     * possible action effect and forces conservative review. Never silently
     * discard a begun receipt or allow an alternate one. Return false denies
     * further dispatch through the caller fence.
     */
    fun actionBegunUnderLock(receipt: AttemptReceipt): Boolean {
        locked()
        if (stage == Stage.CLOSED) return false
        if (!receipt.wasBegun()) {
            if (stage == Stage.TICKET_BOUND) stage = Stage.ACTION_DENIED
            return false
        }
        actionBegun = true
        if (stage == Stage.NEW || stage == Stage.SAVE_DENIED) {
            // No owned marker, but an unexpected begun receipt is not proof
            // of no effect and must never enable a later stale save.
            invalidReceipt = true
            stage = Stage.SAVE_DENIED
            return false
        }
        if (!canClaimActionUnderLock(receipt.ticket) || !receipt.ticket.ownsReceipt(receipt) ||
            receipt.wasDirectConsumed() || receipt.before != pinned || actionReceipt != null) {
            invalidReceipt = true
            stage = Stage.ACTION_BEGUN
            return false
        }
        actionReceipt = receipt
        stage = Stage.ACTION_BEGUN
        return true
    }

    /**
     * A Stop arriving before settlement disables all subsequent admission;
     * a Stop arriving after settlement gets the exact committed outcome.
     * Native cancellation remains the caller's responsibility.
     */
    fun stopUnderLock(): Terminal? {
        locked()
        terminal?.let { return it }
        check(stage != Stage.CLOSED) { "Reentrant Stop during settlement" }
        stopped = true
        return null
    }

    fun possibleEffectUnderLock(): Boolean {
        locked()
        return launchBegun || actionBegun
    }

    /**
     * Close the route and settle only once, after its worker is terminal or
     * fenced off. No claim may occur afterward. General direct-result
     * provenance is not authenticated in this unwired slice: a caller can
     * construct Result.Admitted with a real receipt and a claimed effect.
     * Once any direct receipt began, always retain review; a future runner-
     * issued one-use settlement capability requires separate review. The
     * caller supplies exact checkpoint retirement under the same lock.
     */
    fun settleUnderLock(
        result: Result?,
        retireExact: (PersistedTaskState) -> Boolean
    ): Terminal {
        locked()
        terminal?.let { return it }
        check(stage != Stage.CLOSED) { "Reentrant settlement" }
        if ((result is Result.Admitted && !actionBegun) || result == Result.AlreadyInvoked) {
            actionBegun = true
            invalidReceipt = true
        }
        if (stage == Stage.NEW || stage == Stage.SAVE_DENIED) {
            // Permanently close without any retirement of an unowned marker.
            stage = Stage.CLOSED
            return Terminal(if (actionBegun || invalidReceipt) Outcome.REVIEW_ONLY
                else Outcome.NO_OWNED_MARKER).also { terminal = it }
        }
        val candidate = when {
            !exactMarker() || invalidReceipt || actionBegun -> Outcome.REVIEW_ONLY
            launchBegun -> if (launchVerified) Outcome.LAUNCH_ONLY else Outcome.REVIEW_ONLY
            else -> Outcome.NO_DISPATCH
        }
        stage = Stage.CLOSED
        pinned = null
        boundTicket = null
        actionReceipt = null
        val settled = if (candidate == Outcome.REVIEW_ONLY) candidate
            else if (runCatching { retireExact(checkpoint) }.getOrDefault(false)) candidate
            else Outcome.CLEANUP_UNCERTAIN
        return Terminal(settled).also { terminal = it }
    }
}
