package com.silentexec.android.exec

import com.silentexec.android.exec.StrictGenericActionGate.Attempt
import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Effect
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.NodeKey
import com.silentexec.android.exec.StrictGenericActionGate.Proof
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unwired one-attempt orchestration. The future Android adapter must produce
 * an independently verified FULL-tree unique live binding from the strict
 * collector, and perform exactly the advertised direct node action. This pure
 * boundary does not authorize Android actions or implement the actual
 * checkpoint/Stop lock; the caller's synchronous AdmissionFence does.
 * Stop before logical admission denies dispatch. After a begun receipt,
 * even the final cancellation check and actual platform Binder call cannot
 * be atomic: Stop can race between them. Never hold the checkpoint lock over
 * Binder or claim that cancellation guarantees no effect after admission.
 * The caller must conservatively preserve review-only uncertainty and avoid
 * retry/replay when cancellation wins before verified settlement.
 */
internal class StrictGenericDirectAttempt<B : Any>(
    private val ticket: Ticket,
    private val driver: Driver<B>,
    private val diagnosticObserver: ((Diagnostic) -> Unit)? = null,
    private val allowPrepareNoReceipt: Boolean = false
) {
    enum class Capability { ACTION_CLICK, ACTION_SET_TEXT }

    /** Pure fixed pre-fence denial categories; no platform dependency or raw data. */
    enum class Diagnostic {
        ALREADY_INVOKED, STOPPED_BEFORE_PREPARE, PAYLOAD_DENIED, UNSUPPORTED_KIND,
        PREPARE_DENIED, PREPARE_EXCEPTION, STOPPED_AFTER_PREPARE, KEY_DENIED,
        CAPABILITY_DENIED, FENCE_NO_RECEIPT
    }

    /** Local ephemeral binding; the actual platform node never leaves its adapter. */
    class PreparedUnique<B : Any>(
        val ready: StrictGenericPlanningResult.Ready,
        val nodeKey: NodeKey,
        val rawBinding: B,
        capabilities: Set<Capability>
    ) {
        val capabilities: Set<Capability> = Collections.unmodifiableSet(capabilities.toSet())
        override fun toString() = "PreparedUnique([redacted])"
    }

    class PostObservation(
        val ready: StrictGenericPlanningResult.Ready,
        val proof: Proof
    ) {
        override fun toString() = "PostObservation([redacted])"
    }

    interface Driver<B : Any> {
        /** Read-only strict active frame + exact full-tree unique node and actual action flags. */
        fun prepare(ticket: Ticket, cancelled: () -> Boolean): PreparedUnique<B>?
        /** Exactly one ACTION_CLICK; no parent, gesture, shell, scroll or alternate node. */
        fun click(binding: B, receipt: AttemptReceipt): Boolean
        /** Exactly one ACTION_SET_TEXT; no focus fallback, Enter or submit. */
        fun setText(binding: B, exactPayload: String, receipt: AttemptReceipt): Boolean
        /**
         * Independently obtain actual same-node before/after state or exact
         * readback, or pre-bound expected marker raw evidence. Use budget.read
         * around EACH Binder read, no retries of the action.
         */
        fun observeAfter(binding: PreparedUnique<B>, receipt: AttemptReceipt,
                         budget: PostconditionBudget): PostObservation?
    }

    data class AdmissionState(
        val serviceConnected: Boolean,
        val policyAndApprovalCurrent: Boolean,
        val checkpointCurrent: Boolean,
        val cancelled: Boolean
    )

    fun interface AdmissionFence {
        /**
         * Invoke commit synchronously on the calling thread inside the existing
         * engine -> store ownership fence, using current pure state. For a
         * nonnull begun receipt record possible external effect BEFORE unlocking.
         * No Binder, model, UI callback or action under either lock. Return the
         * exact receipt returned by commit, or null for denial.
         */
        fun admit(commit: (AdmissionState) -> AttemptReceipt?): AttemptReceipt?
    }

    sealed interface Result {
        /** This invocation issued no receipt; caller must still consider earlier effects. */
        data object NoDispatch : Result
        /** No transition/action/settlement; this orchestration object is single-use. */
        data object AlreadyInvoked : Result
        class Admitted(val receipt: AttemptReceipt, val effect: Effect) : Result {
            override fun toString() = "Admitted($effect)"
        }
    }

    /**
     * Single monotonic postcondition budget beginning at return of the direct
     * call. Read checks before/after; a blocked Binder cannot be preempted but
     * late output is rejected and no subsequent read authorized. Actual adapter
     * must use the budget throughout its settling and strict collection.
     */
    class PostconditionBudget internal constructor(
        private val nowNanos: () -> Long,
        private val cancelled: () -> Boolean,
        private val startedNanos: Long = nowNanos()
    ) {
        private class Unavailable : RuntimeException()

        fun remainingMillis(): Long {
            if (cancelled()) return 0L
            val elapsed = nowNanos() - startedNanos
            if (elapsed < 0L || elapsed >= LIMIT_NANOS) return 0L
            return (LIMIT_NANOS - elapsed) / 1_000_000L
        }

        fun check() {
            if (cancelled()) throw Unavailable()
            val elapsed = nowNanos() - startedNanos
            if (elapsed < 0L || elapsed >= LIMIT_NANOS) throw Unavailable()
        }

        fun <T> read(block: () -> T): T {
            check()
            val value = try {
                block()
            } catch (failure: Exception) {
                check()
                throw failure
            }
            check()
            return value
        }

        companion object {
            private const val LIMIT_NANOS = 2_500_000_000L
        }
    }

    private val invoked = AtomicBoolean(false)
    // Only a completed prepare-null denial before fence/receipt admission can
    // authorize ONE read-only replan handoff, never a second action attempt.
    private val prepareNoReceipt = AtomicBoolean(false)
    internal fun consumePrepareNoReceipt(candidateDriver: Driver<B>, result: Result): Boolean {
        if (!allowPrepareNoReceipt || ticket.kind != Kind.CLICK || !prepareNoReceipt.compareAndSet(true, false)) return false
        return candidateDriver === driver && result === Result.NoDispatch
    }

    // An arbitrary Admitted object is not a settlement capability. Hold
    // only the exact result this runner returned after verified marker proof;
    // use referent identity and the same private driver/cancellation state.
    private class VerifiedMarkerSettlement(
        val result: Result.Admitted,
        private val isStopped: () -> Boolean
    ) {
        private val revoked = AtomicBoolean(false)
        fun stillCurrent(): Boolean {
            if (isStopped()) revoked.set(true)
            return !revoked.get()
        }
    }
    private val verifiedMarker = AtomicReference<VerifiedMarkerSettlement?>(null)

    internal fun consumeVerifiedMarkerSettlement(candidateDriver: Driver<B>,
                                                   result: Result.Admitted): (() -> Boolean)? {
        val settlement = verifiedMarker.getAndSet(null) ?: return null
        if (candidateDriver !== driver || settlement.result !== result ||
            result.effect != Effect.VERIFIED_PROGRESS || !settlement.stillCurrent()) return null
        return settlement::stillCurrent
    }

    fun run(
        exactPayload: String? = null,
        // Pure atomic/monotonic cancellation check; callable inside the caller's fence.
        cancelled: () -> Boolean,
        fence: AdmissionFence,
        nowNanos: () -> Long = { System.nanoTime() }
    ): Result {
        fun diagnostic(stage: Diagnostic) {
            diagnosticObserver?.let { observer -> runCatching { observer(stage) } }
        }
        if (!invoked.compareAndSet(false, true)) {
            prepareNoReceipt.set(false)
            diagnostic(Diagnostic.ALREADY_INVOKED)
            return Result.AlreadyInvoked
        }

        // The actual driver may still be doing its final strict reproof
        // after the caller fence returns. Propagate any observable callback
        // violation through the same cancellation predicate into that read.
        val invalidCallback = AtomicBoolean(false)
        fun stopped(): Boolean = invalidCallback.get() || Thread.currentThread().isInterrupted ||
            runCatching { cancelled() }.getOrDefault(true)

        fun deny(stage: Diagnostic): Result.NoDispatch {
            // A failed preflight consumes this ticket as a denial; it can never
            // become an old successful claim after focus/ownership changes.
            StrictGenericActionGate.claim(ticket, null, exactPayload, serviceConnected = false,
                policyAndApprovalCurrent = false, checkpointCurrent = false, cancelled = true)
            diagnostic(stage)
            return Result.NoDispatch
        }

        if (stopped()) return deny(Diagnostic.STOPPED_BEFORE_PREPARE)
        if (!ticket.payloadMatches(exactPayload)) return deny(Diagnostic.PAYLOAD_DENIED)
        val capability = when (ticket.kind) {
            Kind.CLICK -> Capability.ACTION_CLICK
            Kind.TYPE -> Capability.ACTION_SET_TEXT
            Kind.SCROLL -> return deny(Diagnostic.UNSUPPORTED_KIND) // no direct scroll integration in this stage
        }
        val prepared = try {
            driver.prepare(ticket, ::stopped)
        } catch (_: Exception) {
            return deny(Diagnostic.PREPARE_EXCEPTION)
        } ?: run {
            if (!allowPrepareNoReceipt || ticket.kind != Kind.CLICK) return deny(Diagnostic.PREPARE_DENIED)
            // Only the first explicit local Search CLICK opts in. Atomically
            // consume a genuinely fresh old ticket with no prior receipt.
            val consumedWithoutReceipt = ticket.consumeUnclaimedForPrepareDenial()
            diagnostic(Diagnostic.PREPARE_DENIED)
            if (consumedWithoutReceipt) prepareNoReceipt.set(true)
            return Result.NoDispatch
        }
        if (stopped()) return deny(Diagnostic.STOPPED_AFTER_PREPARE)
        if (prepared.nodeKey != ticket.nodeKey) return deny(Diagnostic.KEY_DENIED)
        if (capability !in prepared.capabilities) return deny(Diagnostic.CAPABILITY_DENIED)

        // Referent identity prevents a fence from supplying an unrelated
        // receipt. Only a synchronous same-thread callback may claim it.
        val callerThread = Thread.currentThread()
        var commitOpen = true
        var commitCalled = false
        var issued: AttemptReceipt? = null
        val admitted = try {
            fence.admit { state ->
                if (Thread.currentThread() !== callerThread || !commitOpen || commitCalled || invalidCallback.get()) {
                    invalidCallback.set(true)
                    null
                } else {
                    commitCalled = true
                    val receipt = StrictGenericActionGate.claim(ticket, prepared.ready, exactPayload,
                        serviceConnected = state.serviceConnected,
                        policyAndApprovalCurrent = state.policyAndApprovalCurrent,
                        checkpointCurrent = state.checkpointCurrent,
                        cancelled = state.cancelled || stopped())
                    if (receipt != null && receipt.beginAttempt(state.cancelled || stopped(), exactPayload)) {
                        issued = receipt
                        receipt
                    } else null
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            commitOpen = false
        }

        val receipt = issued ?: return deny(Diagnostic.FENCE_NO_RECEIPT)
        fun uncertain() = Result.Admitted(receipt, Effect.UNCERTAIN)
        // A begun receipt already marks possible effect. Even if this action
        // is skipped because Stop wins after claim, settlement stays uncertain.
        if (admitted !== receipt || !receipt.wasBegun() || stopped() || invalidCallback.get()) return uncertain()

        val acknowledged = try {
            when (ticket.kind) {
                Kind.CLICK -> driver.click(prepared.rawBinding, receipt)
                Kind.TYPE -> driver.setText(prepared.rawBinding, checkNotNull(exactPayload), receipt)
                Kind.SCROLL -> return uncertain()
            }
        } catch (_: Exception) {
            false
        }
        if (!acknowledged || !receipt.wasDirectConsumed()) return uncertain()
        val returnedAt = try { nowNanos() } catch (_: Exception) { return uncertain() }
        if (stopped() || invalidCallback.get()) return uncertain()

        // Only a successful direct acknowledgement permits one bounded
        // postcondition observation. No alternate target or action retry.
        val observed = try {
            val budget = PostconditionBudget(nowNanos, { stopped() || invalidCallback.get() }, returnedAt)
            budget.read { driver.observeAfter(prepared, receipt, budget) }
        } catch (_: Exception) {
            null
        } ?: return uncertain()
        if (stopped() || invalidCallback.get()) return uncertain()
        val effect = StrictGenericActionGate.classifyEffect(receipt, Attempt.ACKNOWLEDGED,
            observed.ready, observed.proof, cancelled = stopped() || invalidCallback.get())
        // Pure classification never settles storage or task success. The
        // caller consumes this exact receipt once under its existing fence.
        // An asynchronously invoked callback is a contract violation. If
        // observable before return, never promote its result. A callback after
        // return cannot undo a platform action; the caller must not retain it.
        val result = Result.Admitted(receipt, if (effect == Effect.VERIFIED_PROGRESS && !invalidCallback.get())
            effect else Effect.UNCERTAIN)
        // The platform's raw continuation stays private to the actual driver.
        // Only this verified marker settlement may unlock that continuation.
        if (result.effect == Effect.VERIFIED_PROGRESS && observed.proof is Proof.ClickMarker &&
            !stopped()) verifiedMarker.compareAndSet(null, VerifiedMarkerSettlement(result, ::stopped))
        return result
    }
}
