package com.silentexec.android.exec

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.NodeKey
import com.silentexec.android.exec.StrictGenericActionGate.Proof
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import com.silentexec.android.exec.StrictGenericActionGate.ToggleState
import com.silentexec.android.exec.StrictGenericDirectAttempt.Capability
import com.silentexec.android.exec.StrictGenericDirectAttempt.PostObservation
import com.silentexec.android.exec.StrictGenericDirectAttempt.PostconditionBudget
import com.silentexec.android.exec.StrictGenericDirectAttempt.PreparedUnique
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Fixed local pre-fence fixture diagnostics; no raw identity, node, text or payload. */
internal enum class StrictGenericDirectDiagnostic {
    PREPARE_ENTERED,
    PREPARE_ONE_SHOT_DENIED,
    PREPARE_TICKET_DENIED,
    PREPARE_CANCELLED,
    PREPARE_SERVICE_LOST,
    PREPARE_PLANNED_WINDOW_CHANGED,
    PREPARE_SELECTION_DENIED,
    PREPARE_ORIGINAL_CHANGED,
    PREPARE_MARKER_BEFORE_DENIED,
    PREPARE_CONTINUATION_DENIED,
    PREPARE_ACTION_UNAVAILABLE,
    PREPARE_UNSUPPORTED_KIND,
    PREPARE_ISSUED_BINDING_DENIED,
    PREPARE_BUDGET_EXCEEDED,
    PREPARE_EXCEPTION,
    PREPARE_READY,
    PREPARE_STAGE_NONE,
    PREPARE_READ_WINDOW_UNAVAILABLE,
    PREPARE_READ_TREE_INCOMPLETE,
    PREPARE_READ_UNSAFE_CONTENT,
    PREPARE_READ_WINDOW_CHANGED,
    PREPARE_READ_NO_TARGETS,
    PREPARE_READ_TIME_BUDGET,
    PREPARE_STAGE_ACTIVE_AFTER_STRUCTURE,
    PREPARE_STAGE_CONTENT_HEADER,
    PREPARE_STAGE_CONTENT_COUNT,
    PREPARE_STAGE_CONTENT_POST_READ_HEADER,
    PREPARE_STAGE_CONTENT_DATA,
    PREPARE_STAGE_FINAL_HEADER,
    PREPARE_STAGE_FINAL_COUNT,
    PREPARE_STAGE_FINAL_CHILD_ID,
    PREPARE_STAGE_FINAL_VISIBLE_REFRESH,
    PREPARE_STAGE_FINAL_VISIBLE_MISSING,
    PREPARE_STAGE_FINAL_VISIBLE_DATA,
    PREPARE_STAGE_FINAL_POST_READ_HEADER,
    PREPARE_STAGE_ACTIVE_BEFORE_GUARD,
    PREPARE_STAGE_ACTIVE_BEFORE_RETURN,
    PREPARE_LEASE_PROOF_UNAVAILABLE, PREPARE_LEASE_PROOF_STALE,
    POST_OWNER_OR_SERVICE, POST_PROOF_UNAVAILABLE, POST_SAMPLE_UNAVAILABLE,
    POST_PROOF_STALE, POST_FINAL_OWNER_OR_DIRTY, POST_TIME_BUDGET, POST_EXCEPTION,
    POST_STRICT_UNAVAILABLE, POST_WINDOW_MISMATCH, POST_MARKER_MISMATCH,
    POST_FIELD_UNAVAILABLE, POST_FIELD_REPROOF_DENIED, POST_FIELD_CAPABILITY_DENIED,
    POST_CONTINUATION_DENIED, POST_PUBLICATION_DENIED, POST_READY,
    POST_RETRY_ENTERED, POST_RETRY_CURRENT_DENIED, POST_RETRY_PROOF_DENIED,
    POST_RETRY_WITNESS_MISMATCH, POST_RETRY_PROOF_STALE, POST_RETRY_QUIET_DENIED,
    POST_RETRY_QUIET_ENTERED, POST_RETRY_QUIET_SATISFIED, POST_RETRY_QUIET_TIMEOUT,
    POST_RETRY_QUIET_CONTAMINATED, POST_RETRY_QUIET_OWNER_DENIED, POST_RETRY_QUIET_WORKER_DENIED,
    POST_RETRY_QUIET_DEADLINE, POST_RETRY_QUIET_INTERRUPTED, POST_RETRY_QUIET_LATE_CHANGE,
    POST_RETRY_QUIET_ELAPSED_UNDER_150, POST_RETRY_QUIET_ELAPSED_FROM_150_TO_224,
    POST_RETRY_QUIET_ELAPSED_FROM_225_TO_300, POST_RETRY_QUIET_ELAPSED_OVER_300,
    POST_RETRY_QUIET_GAP_UNDER_150, POST_RETRY_QUIET_GAP_AT_LEAST_150,
    POST_RETRY_QUIET_CHURN_NONE, POST_RETRY_QUIET_CHURN_ONE, POST_RETRY_QUIET_CHURN_MULTIPLE,
    TYPE_ACTION_PRE_DISPATCH_DENIED, TYPE_ACTION_ENTERED, TYPE_ACTION_ACK_TRUE,
    TYPE_ACTION_ACK_FALSE, TYPE_ACTION_EXCEPTION,
    TYPE_POST_ENTRY_DENIED, TYPE_POST_ENTERED, TYPE_POST_ACTION_NODE_MISSING,
    TYPE_POST_READ_PROOF_UNAVAILABLE, TYPE_POST_READ_STRICT_UNAVAILABLE,
    TYPE_POST_READ_LEASE_STALE, TYPE_POST_READ_LEASE_ACCEPTED,
    TYPE_POST_READ_REASON_WINDOW_UNAVAILABLE, TYPE_POST_READ_REASON_TREE_INCOMPLETE,
    TYPE_POST_READ_REASON_UNSAFE_CONTENT, TYPE_POST_READ_REASON_WINDOW_CHANGED,
    TYPE_POST_READ_REASON_NO_TARGETS, TYPE_POST_READ_REASON_TIME_BUDGET,
    TYPE_POST_READ_STAGE_NONE, TYPE_POST_READ_STAGE_ACTIVE_AFTER_STRUCTURE,
    TYPE_POST_READ_STAGE_CONTENT_HEADER, TYPE_POST_READ_STAGE_CONTENT_COUNT,
    TYPE_POST_READ_STAGE_CONTENT_POST_READ_HEADER, TYPE_POST_READ_STAGE_CONTENT_DATA,
    TYPE_POST_READ_STAGE_FINAL_HEADER, TYPE_POST_READ_STAGE_FINAL_COUNT,
    TYPE_POST_READ_STAGE_FINAL_CHILD_ID, TYPE_POST_READ_STAGE_FINAL_VISIBLE_REFRESH,
    TYPE_POST_READ_STAGE_FINAL_VISIBLE_MISSING, TYPE_POST_READ_STAGE_FINAL_VISIBLE_DATA,
    TYPE_POST_READ_STAGE_FINAL_POST_READ_HEADER, TYPE_POST_READ_STAGE_ACTIVE_BEFORE_GUARD,
    TYPE_POST_READ_STAGE_ACTIVE_BEFORE_RETURN,
    TYPE_POST_WINDOW_MISMATCH, TYPE_POST_FIELD_NOT_UNIQUE, TYPE_POST_HANDLE_MISMATCH,
    TYPE_POST_REPROOF_PROOF_UNAVAILABLE, TYPE_POST_REPROOF_STRICT_DENIED,
    TYPE_POST_REPROOF_LEASE_STALE, TYPE_POST_REPROOF_LEASE_ACCEPTED,
    TYPE_POST_READBACK_UNAVAILABLE, TYPE_POST_READBACK_MATCH, TYPE_POST_READBACK_MISMATCH,
    TYPE_POST_FINAL_DIRTY, TYPE_POST_READY, TYPE_POST_EXCEPTION,
    TYPE_POST_READ_STRICT_READY, TYPE_POST_REPROOF_STRICT_READY,
    TYPE_POST_REVIEW_STAMP_DENIED, TYPE_POST_PROOF_UNAVAILABLE,
    TYPE_POST_PROOF_STALE, TYPE_POST_OWNER_OR_SERVICE, TYPE_POST_TIME_BUDGET,
    TYPE_POST_RETRY_ENTERED, TYPE_POST_RETRY_QUIET_DENIED, TYPE_POST_RETRY_PROOF_DENIED,
    TYPE_POST_RETRY_WITNESS_MISMATCH, TYPE_POST_RETRY_PROOF_STALE,
    TYPE_POST_RETRY_QUIET_ENTERED, TYPE_POST_RETRY_QUIET_SATISFIED, TYPE_POST_RETRY_QUIET_TIMEOUT,
    TYPE_POST_RETRY_QUIET_CONTAMINATED, TYPE_POST_RETRY_QUIET_OWNER_DENIED, TYPE_POST_RETRY_QUIET_WORKER_DENIED,
    TYPE_POST_RETRY_QUIET_DEADLINE, TYPE_POST_RETRY_QUIET_INTERRUPTED, TYPE_POST_RETRY_QUIET_LATE_CHANGE,
    TYPE_POST_RETRY_QUIET_ELAPSED_UNDER_150, TYPE_POST_RETRY_QUIET_ELAPSED_FROM_150_TO_224,
    TYPE_POST_RETRY_QUIET_ELAPSED_FROM_225_TO_300, TYPE_POST_RETRY_QUIET_ELAPSED_OVER_300,
    TYPE_POST_RETRY_QUIET_GAP_UNDER_150, TYPE_POST_RETRY_QUIET_GAP_AT_LEAST_150,
    TYPE_POST_RETRY_QUIET_CHURN_NONE, TYPE_POST_RETRY_QUIET_CHURN_ONE, TYPE_POST_RETRY_QUIET_CHURN_MULTIPLE
}

/**
 * Service-local, unwired strict direct node driver. It retains only the
 * selected original binding (never the initial full raw inventory), then
 * obtains independent bounded strict detailed frames for preparation, final
 * reproof after logical admission, and action-specific readback.
 *
 * Android exposes no atomic tree + action transaction. A replacement with an
 * indistinguishable platform source identity remains a platform limitation;
 * any detectable window/node/role/path/content change rejects before dispatch.
 * No fallback, shell, gesture, parent action, implicit Enter or runtime routing.
 */
internal class StrictGenericAndroidDirectDriver private constructor(
    private val service: SilentExecAccessibilityService,
    private val expectedTicket: Ticket,
    private val original: StrictGenericRawBinding<AccessibilityNodeInfo>,
    private val goal: String,
    private val searchEntryMarker: StrictGenericSearchEntryMarker?,
    private val searchContinuation: ActualVerifiedSearchInput? = null,
    private val eventLease: StrictSearchEventLease? = null,
    private val diagnosticObserver: ((StrictGenericDirectDiagnostic) -> Unit)? = null
) : StrictGenericDirectAttempt.Driver<StrictGenericAndroidDirectDriver.Binding> {

    /** Ephemeral per-attempt local state; never exported to model or diagnostics. */
    class Binding internal constructor(
        internal val driver: StrictGenericAndroidDirectDriver,
        internal val detailed: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        internal val selected: StrictGenericRawBinding<AccessibilityNodeInfo>,
        internal val time: StrictGenericObservationBudget,
        internal val cancelled: () -> Boolean
    ) {
        internal val actionUsed = AtomicBoolean(false)
        internal var actionNode: AccessibilityNodeInfo? = null
        internal var actionReceipt: AttemptReceipt? = null
        internal var beforeClick: ToggleState? = null
        internal var acknowledged = false
        override fun toString() = "StrictGenericAndroidBinding([redacted])"
    }

    /** Opaque, local one-shot handle; caller sees only the exact offered TYPE ID. */
    sealed interface VerifiedSearchInput {
        val offeredId: Int
    }

    private class ActualVerifiedSearchInput(
        val service: SilentExecAccessibilityService,
        val continuity: StrictGenericSearchInputContinuity<AccessibilityNodeInfo>,
        val eventLease: StrictSearchEventLease?
    ) : VerifiedSearchInput {
        private val settlement = AtomicReference<(() -> Boolean)?>(null)
        override val offeredId get() = continuity.offeredId

        fun attachVerifiedSettlement(current: () -> Boolean): Boolean =
            current() && continuity.isLive() && settlement.compareAndSet(null, current)

        fun isCurrent(): Boolean = settlement.get()?.invoke() == true &&
            continuity.isLive() && SilentExecAccessibilityService.get() === service &&
            (eventLease?.let(service::ownsStrictSearchEventLease) != false)

        override fun toString() = "VerifiedSearchInput([redacted])"
    }

    private val pendingSearchInput = AtomicReference<ActualVerifiedSearchInput?>(null)
    private var gatedPostRetryCurrent: (() -> Boolean)? = null
    private var gatedTypePostReviewedCurrent: (() -> Boolean)? = null

    /** Exact viewed-install check from the owning continuation-only mission. */
    internal fun attachGatedTypePostReviewedCurrent(current: () -> Boolean) {
        if (eventLease != null && searchContinuation != null &&
            expectedTicket.kind == Kind.TYPE && !preparedOnce.get()) gatedTypePostReviewedCurrent = current
    }

    /** Only the actual marked, leased mission supplies its exact stamp check. */
    internal fun attachGatedPostRetryCurrent(current: () -> Boolean) {
        if (eventLease != null && searchEntryMarker != null &&
            expectedTicket.kind == Kind.CLICK && !preparedOnce.get()) gatedPostRetryCurrent = current
    }

    /**
     * Exactly the result referent returned by the same actual runner unlocks
     * its privately captured field proof. A handoff attempt consumes the
     * pending candidate even if result/driver/cancellation is wrong.
     */
    fun takeVerifiedSearchInput(
        attempt: StrictGenericDirectAttempt<Binding>,
        result: StrictGenericDirectAttempt.Result.Admitted
    ): VerifiedSearchInput? {
        val pending = pendingSearchInput.getAndSet(null) ?: return null
        val current = attempt.consumeVerifiedMarkerSettlement(this, result) ?: return null
        if (pending.continuity.clickReceipt !== result.receipt || !currentService() ||
            !pending.attachVerifiedSettlement(current)) return null
        return pending
    }

    companion object {
        /** Only the exact original offered source may bind this driver. */
        fun create(
            service: SilentExecAccessibilityService,
            ticket: Ticket,
            initial: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
            goal: String = "",
            searchEntryMarker: StrictGenericSearchEntryMarker? = null,
            eventLease: StrictSearchEventLease? = null,
            diagnosticObserver: ((StrictGenericDirectDiagnostic) -> Unit)? = null
        ): StrictGenericAndroidDirectDriver? {
            if (SilentExecAccessibilityService.get() !== service ||
                (eventLease != null && (searchEntryMarker == null ||
                    !service.ownsStrictSearchEventLease(eventLease))) ||
                ticket.kind !in setOf(Kind.CLICK, Kind.TYPE)) return null
            val selected = selectExact(initial, ticket) ?: return null
            // A model or arbitrary caller marker is not accepted by this adapter.
            if (searchEntryMarker == null) {
                if (ticket.expectedClickMarker != null) return null
            } else if (!searchEntryMarker.matchesTicket(ticket) || !searchEntryMarker.matchesBefore(initial)) return null
            return StrictGenericAndroidDirectDriver(service, ticket, selected, goal, searchEntryMarker,
                eventLease = eventLease, diagnosticObserver = diagnosticObserver)
        }

        /**
         * The continuation-only TYPE factory. Any attempted use consumes it,
         * including wrong service, ticket, fresh frame or expired/cancelled
         * handoff. No arbitrary field lookup or fallback. The ordinary direct
         * factory remains unchanged for unrelated standalone direct actions.
         */
        fun createForVerifiedSearchInput(
            service: SilentExecAccessibilityService,
            ticket: Ticket,
            fresh: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
            continuation: VerifiedSearchInput,
            goal: String = "",
            eventLease: StrictSearchEventLease? = null,
            diagnosticObserver: ((StrictGenericDirectDiagnostic) -> Unit)? = null
        ): StrictGenericAndroidDirectDriver? {
            val token = continuation as? ActualVerifiedSearchInput ?: return null
            if (!token.continuity.consume(fresh, ticket) {
                    token.service !== service || token.eventLease !== eventLease || !token.isCurrent()
                }) return null
            val selected = selectExact(fresh, ticket) ?: return null
            return StrictGenericAndroidDirectDriver(service, ticket, selected, goal, null, token, eventLease, diagnosticObserver)
        }

        private fun key(binding: StrictGenericRawBinding<AccessibilityNodeInfo>) =
            NodeKey(binding.candidate.copy(index = 0))

        /**
         * Offered ID -> sourceId is authoritative, never list position or a
         * fresh compressed index. Reject duplicate pre-dedup identity even if
         * compression hid all but one occurrence.
         */
        private fun selectExact(
            detailed: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
            ticket: Ticket
        ): StrictGenericRawBinding<AccessibilityNodeInfo>? {
            if (detailed.planningWindow != ticket.planned) return null
            val source = detailed.offeredSourceIds[ticket.offeredId] ?: return null
            val offered = detailed.planningWindow.elements.singleOrNull { it.index == ticket.offeredId } ?: return null
            val selected = detailed.preDedupBindings.singleOrNull { it.sourceId == source } ?: return null
            if (selected.candidate.copy(index = ticket.offeredId) != offered ||
                key(selected) != ticket.nodeKey ||
                detailed.preDedupBindings.count { key(it) == ticket.nodeKey } != 1 ||
                !ticket.semanticUniqueAmongEligible(detailed.preDedupBindings.filter { candidate ->
                    candidate.header.visible && candidate.header.enabled && !candidate.header.password &&
                        when (ticket.kind) {
                            Kind.CLICK -> candidate.rawSnapshot.isClickable
                            Kind.TYPE -> candidate.rawSnapshot.isEditable
                            Kind.SCROLL -> false
                        }
                }.map { it.candidate }) ||
                !selected.header.visible || !selected.header.enabled || selected.header.password) return null
            return selected.takeIf {
                when (ticket.kind) {
                    Kind.CLICK -> it.rawSnapshot.isClickable
                    Kind.TYPE -> it.rawSnapshot.isEditable
                    Kind.SCROLL -> false
                }
            }
        }

        private fun exactOriginal(
            a: StrictGenericRawBinding<AccessibilityNodeInfo>,
            b: StrictGenericRawBinding<AccessibilityNodeInfo>
        ): Boolean = a.sourceId == b.sourceId && a.childPath == b.childPath &&
            a.header == b.header && a.rawSnapshot == b.rawSnapshot &&
            a.candidate == b.candidate && a.handle == b.handle

        /**
         * Post-action labels/text may legitimately change (especially SET_TEXT).
         * Same actual source identity/path, exact structural roles/geometry/
         * class/resource and active window are still required.
         */
        private fun sameStructuralNode(
            before: StrictGenericRawBinding<AccessibilityNodeInfo>,
            after: StrictGenericRawBinding<AccessibilityNodeInfo>,
            actionNode: AccessibilityNodeInfo
        ): Boolean {
            val a = before.rawSnapshot
            val b = after.rawSnapshot
            return before.childPath == after.childPath && before.handle == actionNode &&
                after.handle == actionNode && before.header == after.header &&
                after.header.visible && after.header.enabled && !after.header.password &&
                a.className == b.className && a.resourceId == b.resourceId &&
                a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom &&
                a.isVisible == b.isVisible && a.isClickable == b.isClickable &&
                a.isEditable == b.isEditable && a.isScrollable == b.isScrollable &&
                a.isCheckable == b.isCheckable
        }
    }

    private val preparedOnce = AtomicBoolean(false)
    private val issuedBinding = AtomicReference<Binding?>(null)
    private fun currentService() = SilentExecAccessibilityService.get() === service &&
        (searchContinuation?.isCurrent() != false) &&
        (eventLease?.let(service::ownsStrictSearchEventLease) != false)

    // The optional mission lease can only reject a strict read/reproof. It
    // never substitutes for the existing independent collector or node proof.
    private fun diagnostic(stage: StrictGenericDirectDiagnostic) {
        diagnosticObserver?.let { observer -> runCatching { observer(stage) } }
    }

    private fun gatedTypeDiagnostic(stage: StrictGenericDirectDiagnostic) {
        if (eventLease != null && searchContinuation != null && expectedTicket.kind == Kind.TYPE)
            diagnostic(stage)
    }

    private fun reportTypePostReadUnavailable(observed: StrictGenericDetailedResult<AccessibilityNodeInfo>) {
        if (diagnosticObserver != null) {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READ_STRICT_UNAVAILABLE)
            val unavailable = (observed as? StrictGenericDetailedResult.Unavailable)?.result
            if (unavailable != null) {
                gatedTypeDiagnostic(when (unavailable.reason) {
                    StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE -> StrictGenericDirectDiagnostic.TYPE_POST_READ_REASON_WINDOW_UNAVAILABLE
                    StrictGenericPlanningResult.Denial.TREE_INCOMPLETE -> StrictGenericDirectDiagnostic.TYPE_POST_READ_REASON_TREE_INCOMPLETE
                    StrictGenericPlanningResult.Denial.UNSAFE_CONTENT -> StrictGenericDirectDiagnostic.TYPE_POST_READ_REASON_UNSAFE_CONTENT
                    StrictGenericPlanningResult.Denial.WINDOW_CHANGED -> StrictGenericDirectDiagnostic.TYPE_POST_READ_REASON_WINDOW_CHANGED
                    StrictGenericPlanningResult.Denial.NO_TARGETS -> StrictGenericDirectDiagnostic.TYPE_POST_READ_REASON_NO_TARGETS
                    StrictGenericPlanningResult.Denial.TIME_BUDGET -> StrictGenericDirectDiagnostic.TYPE_POST_READ_REASON_TIME_BUDGET
                })
                gatedTypeDiagnostic(when (unavailable.stage) {
                    StrictGenericPlanningResult.FailureStage.ACTIVE_AFTER_STRUCTURE -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_ACTIVE_AFTER_STRUCTURE
                    StrictGenericPlanningResult.FailureStage.CONTENT_HEADER -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_CONTENT_HEADER
                    StrictGenericPlanningResult.FailureStage.CONTENT_COUNT -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_CONTENT_COUNT
                    StrictGenericPlanningResult.FailureStage.CONTENT_POST_READ_HEADER -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_CONTENT_POST_READ_HEADER
                    StrictGenericPlanningResult.FailureStage.CONTENT_DATA -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_CONTENT_DATA
                    StrictGenericPlanningResult.FailureStage.FINAL_HEADER -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_HEADER
                    StrictGenericPlanningResult.FailureStage.FINAL_COUNT -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_COUNT
                    StrictGenericPlanningResult.FailureStage.FINAL_CHILD_ID -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_CHILD_ID
                    StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_REFRESH -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_VISIBLE_REFRESH
                    StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_MISSING -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_VISIBLE_MISSING
                    StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_DATA -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_VISIBLE_DATA
                    StrictGenericPlanningResult.FailureStage.FINAL_POST_READ_HEADER -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_FINAL_POST_READ_HEADER
                    StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_GUARD -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_ACTIVE_BEFORE_GUARD
                    StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_RETURN -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_ACTIVE_BEFORE_RETURN
                    null -> StrictGenericDirectDiagnostic.TYPE_POST_READ_STAGE_NONE
                })

            }
        }

    }

    private fun readDetailed(time: StrictGenericObservationBudget, reportPrepare: Boolean = false,
                             reportTypePost: Boolean = false):
        StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? {
        fun observe(): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? {
            val observed = service.observeStrictGenericDetailed(goal, time)
            val ready = observed as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
            if (ready == null && reportPrepare && diagnosticObserver != null) {
                val unavailable = (observed as? StrictGenericDetailedResult.Unavailable)?.result
                if (unavailable != null) {
                    diagnostic(when (unavailable.reason) {
                        StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE -> StrictGenericDirectDiagnostic.PREPARE_READ_WINDOW_UNAVAILABLE
                        StrictGenericPlanningResult.Denial.TREE_INCOMPLETE -> StrictGenericDirectDiagnostic.PREPARE_READ_TREE_INCOMPLETE
                        StrictGenericPlanningResult.Denial.UNSAFE_CONTENT -> StrictGenericDirectDiagnostic.PREPARE_READ_UNSAFE_CONTENT
                        StrictGenericPlanningResult.Denial.WINDOW_CHANGED -> StrictGenericDirectDiagnostic.PREPARE_READ_WINDOW_CHANGED
                        StrictGenericPlanningResult.Denial.NO_TARGETS -> StrictGenericDirectDiagnostic.PREPARE_READ_NO_TARGETS
                        StrictGenericPlanningResult.Denial.TIME_BUDGET -> StrictGenericDirectDiagnostic.PREPARE_READ_TIME_BUDGET
                    })
                    diagnostic(when (unavailable.stage) {
                        StrictGenericPlanningResult.FailureStage.ACTIVE_AFTER_STRUCTURE -> StrictGenericDirectDiagnostic.PREPARE_STAGE_ACTIVE_AFTER_STRUCTURE
                        StrictGenericPlanningResult.FailureStage.CONTENT_HEADER -> StrictGenericDirectDiagnostic.PREPARE_STAGE_CONTENT_HEADER
                        StrictGenericPlanningResult.FailureStage.CONTENT_COUNT -> StrictGenericDirectDiagnostic.PREPARE_STAGE_CONTENT_COUNT
                        StrictGenericPlanningResult.FailureStage.CONTENT_POST_READ_HEADER -> StrictGenericDirectDiagnostic.PREPARE_STAGE_CONTENT_POST_READ_HEADER
                        StrictGenericPlanningResult.FailureStage.CONTENT_DATA -> StrictGenericDirectDiagnostic.PREPARE_STAGE_CONTENT_DATA
                        StrictGenericPlanningResult.FailureStage.FINAL_HEADER -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_HEADER
                        StrictGenericPlanningResult.FailureStage.FINAL_COUNT -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_COUNT
                        StrictGenericPlanningResult.FailureStage.FINAL_CHILD_ID -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_CHILD_ID
                        StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_REFRESH -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_VISIBLE_REFRESH
                        StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_MISSING -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_VISIBLE_MISSING
                        StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_DATA -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_VISIBLE_DATA
                        StrictGenericPlanningResult.FailureStage.FINAL_POST_READ_HEADER -> StrictGenericDirectDiagnostic.PREPARE_STAGE_FINAL_POST_READ_HEADER
                        StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_GUARD -> StrictGenericDirectDiagnostic.PREPARE_STAGE_ACTIVE_BEFORE_GUARD
                        StrictGenericPlanningResult.FailureStage.ACTIVE_BEFORE_RETURN -> StrictGenericDirectDiagnostic.PREPARE_STAGE_ACTIVE_BEFORE_RETURN
                        null -> StrictGenericDirectDiagnostic.PREPARE_STAGE_NONE
                    })
                }
            }
            if (ready == null && reportTypePost) reportTypePostReadUnavailable(observed)
            return ready
        }
        val lease = eventLease ?: return observe()
        val proof = lease.beginTargetProof() ?: run {
            if (reportPrepare) diagnostic(StrictGenericDirectDiagnostic.PREPARE_LEASE_PROOF_UNAVAILABLE)
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READ_PROOF_UNAVAILABLE)
            return null
        }
        val frame = observe() ?: return null
        if (!lease.acceptTargetProof(proof,
                frame.planningWindow.packageName, frame.planningWindow.windowId)) {
            if (reportPrepare) diagnostic(StrictGenericDirectDiagnostic.PREPARE_LEASE_PROOF_STALE)
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READ_LEASE_STALE)
            return null
        }
        if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READ_LEASE_ACCEPTED)
        time.check()
        return frame
    }

    private fun reproveNode(
        frame: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        binding: StrictGenericRawBinding<AccessibilityNodeInfo>,
        action: Int, time: StrictGenericObservationBudget, reportTypePost: Boolean = false
    ): AccessibilityNodeInfo? {
        val lease = eventLease ?: return service.revalidateStrictGenericNode(frame, binding, action, time, goal)
        val proof = lease.beginTargetProof() ?: run {
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REPROOF_PROOF_UNAVAILABLE)
            return null
        }
        val node = service.revalidateStrictGenericNode(frame, binding, action, time, goal) ?: run {
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REPROOF_STRICT_DENIED)
            return null
        }
        if (!lease.acceptTargetProof(proof,
                frame.planningWindow.packageName, frame.planningWindow.windowId)) {
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REPROOF_LEASE_STALE)
            return null
        }
        if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REPROOF_LEASE_ACCEPTED)
        time.check()
        return node
    }

    private fun eventProofClean() = eventLease?.cleanTarget() != false

    private fun actionId(): Int = when (expectedTicket.kind) {
        Kind.CLICK -> AccessibilityNodeInfo.ACTION_CLICK
        Kind.TYPE -> AccessibilityNodeInfo.ACTION_SET_TEXT
        Kind.SCROLL -> error("Strict scroll is not implemented")
    }

    override fun prepare(ticket: Ticket, cancelled: () -> Boolean): PreparedUnique<Binding>? {
        diagnostic(StrictGenericDirectDiagnostic.PREPARE_ENTERED)
        fun denied(stage: StrictGenericDirectDiagnostic): PreparedUnique<Binding>? {
            diagnostic(stage)
            return null
        }
        if (!preparedOnce.compareAndSet(false, true)) return denied(StrictGenericDirectDiagnostic.PREPARE_ONE_SHOT_DENIED)
        if (ticket !== expectedTicket) return denied(StrictGenericDirectDiagnostic.PREPARE_TICKET_DENIED)
        if (cancelled()) return denied(StrictGenericDirectDiagnostic.PREPARE_CANCELLED)
        if (!currentService()) return denied(StrictGenericDirectDiagnostic.PREPARE_SERVICE_LOST)
        val time = StrictGenericObservationBudget(externalCheck = {
            check(!cancelled() && currentService())
        })
        return try {
            val detailed = readDetailed(time, reportPrepare = true) ?: return null
            val selected = selectExact(detailed, ticket) ?: return denied(
                if (diagnosticObserver != null && detailed.planningWindow != ticket.planned) StrictGenericDirectDiagnostic.PREPARE_PLANNED_WINDOW_CHANGED
                else StrictGenericDirectDiagnostic.PREPARE_SELECTION_DENIED)
            if (!exactOriginal(original, selected)) return denied(StrictGenericDirectDiagnostic.PREPARE_ORIGINAL_CHANGED)
            if (searchEntryMarker?.matchesBefore(detailed) == false) return denied(StrictGenericDirectDiagnostic.PREPARE_MARKER_BEFORE_DENIED)
            if (searchContinuation?.continuity?.matchesFresh(detailed) == false) return denied(StrictGenericDirectDiagnostic.PREPARE_CONTINUATION_DENIED)
            val actions = time.call { selected.handle.actionList.map { it.id } }
            val capability = when (ticket.kind) {
                Kind.CLICK -> Capability.ACTION_CLICK
                Kind.TYPE -> Capability.ACTION_SET_TEXT
                Kind.SCROLL -> return denied(StrictGenericDirectDiagnostic.PREPARE_UNSUPPORTED_KIND)
            }
            if (actionId() !in actions) return denied(StrictGenericDirectDiagnostic.PREPARE_ACTION_UNAVAILABLE)
            time.check()
            val binding = Binding(this, detailed, selected, time, cancelled)
            if (!issuedBinding.compareAndSet(null, binding)) return denied(StrictGenericDirectDiagnostic.PREPARE_ISSUED_BINDING_DENIED)
            diagnostic(StrictGenericDirectDiagnostic.PREPARE_READY)
            PreparedUnique(StrictGenericPlanningResult.Ready(detailed.planningWindow), ticket.nodeKey,
                binding, setOf(capability))
        } catch (failure: Exception) {
            denied(if (failure is StrictGenericObservationBudget.Exceeded)
                StrictGenericDirectDiagnostic.PREPARE_BUDGET_EXCEEDED else StrictGenericDirectDiagnostic.PREPARE_EXCEPTION)
        }
    }

    /** Called only after the pure attempt's caller fence unlocks. */
    private fun currentNode(
        binding: Binding,
        kind: Kind,
        receipt: AttemptReceipt,
        exactPayload: String? = null
    ): AccessibilityNodeInfo? {
        // Consume even a denied use. A prepared raw node is never itself an
        // admission capability, and a different/unbegun receipt is rejected.
        val unusedBinding = binding.actionUsed.compareAndSet(false, true)
        val unusedReceipt = receipt.consumeDirectAttempt(exactPayload)
        if (!unusedBinding || !unusedReceipt) return null
        if (issuedBinding.get() !== binding || binding.driver !== this || expectedTicket.kind != kind ||
            receipt.ticket !== expectedTicket || !expectedTicket.ownsReceipt(receipt) || !receipt.wasBegun() ||
            receipt.before != binding.detailed.planningWindow || !expectedTicket.payloadMatches(exactPayload) ||
            selectExact(binding.detailed, expectedTicket) !== binding.selected ||
            !exactOriginal(original, binding.selected) || binding.cancelled() || !currentService()) return null
        // Full reproof uses the SAME pre-dispatch monotonic budget as prepare;
        // no new clock, no Binder under checkpoint/Stop admission locks.
        val node = reproveNode(binding.detailed, binding.selected, actionId(), binding.time) ?: return null
        if (node != binding.selected.handle) return null
        binding.time.check()
        if (binding.cancelled() || !currentService() || !eventProofClean()) return null
        return node
    }

    override fun click(binding: Binding, receipt: AttemptReceipt): Boolean {
        val node = currentNode(binding, Kind.CLICK, receipt) ?: return false
        val before = binding.time.call {
            if (node.isCheckable != binding.selected.rawSnapshot.isCheckable) return@call null
            ToggleState(if (node.isCheckable) node.isChecked else null, node.isSelected)
        } ?: return false
        binding.time.check()
        if (binding.cancelled() || !currentService() || !eventProofClean()) return false
        binding.beforeClick = before
        binding.actionReceipt = receipt
        binding.actionNode = node
        // Exactly one direct action. Do not treat a false result as no effect;
        // the pure runner classifies it uncertain after admission.
        val acknowledged = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        binding.acknowledged = acknowledged
        return acknowledged
    }

    override fun setText(binding: Binding, exactPayload: String, receipt: AttemptReceipt): Boolean {
        val node = currentNode(binding, Kind.TYPE, receipt, exactPayload) ?: run {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_ACTION_PRE_DISPATCH_DENIED)
            return false
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, exactPayload)
        }
        binding.time.check()
        if (binding.cancelled() || !currentService() || !eventProofClean()) {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_ACTION_PRE_DISPATCH_DENIED)
            return false
        }
        binding.actionReceipt = receipt
        binding.actionNode = node
        // No Enter, shell input, focus or alternative target.
        gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_ACTION_ENTERED)
        val acknowledged = try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (failure: Throwable) {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_ACTION_EXCEPTION)
            throw failure
        }
        binding.acknowledged = acknowledged
        gatedTypeDiagnostic(if (acknowledged) StrictGenericDirectDiagnostic.TYPE_ACTION_ACK_TRUE
            else StrictGenericDirectDiagnostic.TYPE_ACTION_ACK_FALSE)
        return acknowledged
    }

    private class MarkedPostCandidate(
        val post: PostObservation,
        val input: ActualVerifiedSearchInput,
        val frame: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        val field: StrictGenericRawBinding<AccessibilityNodeInfo>
    ) {
        override fun toString() = "MarkedPostCandidate(redacted)"
    }

    private fun sameMarkedPostWitness(first: MarkedPostCandidate, second: MarkedPostCandidate,
                                      time: StrictGenericObservationBudget): Boolean {
        return sameExactPostWitness(first.frame, first.field, second.frame, second.field, time)
    }

    private fun sameExactPostWitness(a: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
                                     firstField: StrictGenericRawBinding<AccessibilityNodeInfo>,
                                     b: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
                                     secondField: StrictGenericRawBinding<AccessibilityNodeInfo>,
                                     time: StrictGenericObservationBudget): Boolean {
        val aw = a.geometryWitness ?: return false
        val bw = b.geometryWitness ?: return false
        // Full normalized structural witness includes invisible source handles;
        // exact visible raw inventory/plan/bindings includes actual geometry.
        // This is deliberately stricter than the pre-CLICK geometry replan.
        if (!aw.matches(bw, time) || a.planningWindow != b.planningWindow ||
            a.offeredSourceIds != b.offeredSourceIds ||
            a.visibleRecognitionInventory.size != b.visibleRecognitionInventory.size ||
            a.preDedupBindings.size != b.preDedupBindings.size ||
            !exactOriginal(firstField, secondField)) return false
        for (index in a.visibleRecognitionInventory.indices) {
            time.check()
            if (a.visibleRecognitionInventory[index] != b.visibleRecognitionInventory[index]) return false
        }
        for (index in a.preDedupBindings.indices) {
            time.check()
            if (!exactOriginal(a.preDedupBindings[index], b.preDedupBindings[index])) return false
        }
        time.check()
        return true
    }

    private fun observeGatedSearchClick(
        binding: PreparedUnique<Binding>, receipt: AttemptReceipt, local: Binding,
        marker: StrictGenericSearchEntryMarker, lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget
    ): PostObservation? {
        fun current() = !local.cancelled() && currentService()
        fun sampleDenied(reason: StrictGenericDirectDiagnostic): StrictSearchClickPostProof.Candidate<MarkedPostCandidate>? {
            diagnostic(reason)
            return null
        }
        val candidate = StrictSearchClickPostProof.verify<MarkedPostCandidate>(lease, time, ::current, sample = sample@{ previous ->
            val beforeWindow = binding.ready.planningWindow
            val observed = if (previous == null) service.observeStrictGenericDetailedWithWitness(
                beforeWindow.packageName, beforeWindow.orientation, goal, time)
            else {
                val oldWindow = previous.value.frame.planningWindow
                service.observeStrictGenericDetailedForIdentity(
                    StrictGenericWindowIdentity(oldWindow.packageName, oldWindow.windowId, oldWindow.orientation), goal, time)
            }
            val detailed = observed as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
                ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_STRICT_UNAVAILABLE)
            if (detailed.geometryWitness == null)
                return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_STRICT_UNAVAILABLE)
            val afterWindow = detailed.planningWindow
            if (beforeWindow.packageName != afterWindow.packageName ||
                beforeWindow.orientation != afterWindow.orientation)
                return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_WINDOW_MISMATCH)
            if (!marker.matchesTicket(expectedTicket) || !marker.matchesBefore(local.detailed))
                return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_MARKER_MISMATCH)
            val field = marker.findAfterField(detailed) { node ->
                time.call { node.handle.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } }
            } ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_FIELD_UNAVAILABLE)
            // Exactly the existing full independent raw field reproof,
            // without an intermediate lease acceptance. A same-package new
            // window is allowed only by the existing trusted marker rules.
            val verified = service.revalidateStrictGenericNode(
                detailed, field, AccessibilityNodeInfo.ACTION_SET_TEXT, time, goal,
                pinActiveBeforeContent = true)
                ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_FIELD_REPROOF_DENIED)
            if (verified != field.handle || !time.call {
                    verified.isEditable && verified.isEnabled && verified.isVisibleToUser &&
                        !verified.isPassword && verified.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
                }) return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_FIELD_CAPABILITY_DENIED)
            time.check()
            val continuation = StrictGenericSearchInputContinuity.capture(marker, receipt, detailed, field)
                ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.POST_CONTINUATION_DENIED)
            time.check()
            val after = StrictGenericPlanningResult.Ready(afterWindow)
            StrictSearchClickPostProof.Candidate(afterWindow.packageName, afterWindow.windowId,
                MarkedPostCandidate(PostObservation(after, Proof.ClickMarker(receipt, binding.ready, after,
                    emptySet(), setOf(marker.expectedClickMarker.key))),
                    ActualVerifiedSearchInput(service, continuation, lease), detailed, field))
        }, retryCurrent = gatedPostRetryCurrent,
            matches = { first, second -> sameMarkedPostWitness(first, second, time) },
            onRetry = { diagnostic(StrictGenericDirectDiagnostic.POST_RETRY_ENTERED) },
            quietWorker = { android.os.Looper.myLooper() != android.os.Looper.getMainLooper() },
            onQuiet = { quiet ->
                diagnostic(when (quiet.state) {
                    StrictSearchClickPostProof.QuietState.ENTERED -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_ENTERED
                    StrictSearchClickPostProof.QuietState.SATISFIED -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_SATISFIED
                    StrictSearchClickPostProof.QuietState.TIMEOUT -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_TIMEOUT
                    StrictSearchClickPostProof.QuietState.CONTAMINATED -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_CONTAMINATED
                    StrictSearchClickPostProof.QuietState.OWNER_DENIED -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_OWNER_DENIED
                    StrictSearchClickPostProof.QuietState.WORKER_DENIED -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_WORKER_DENIED
                    StrictSearchClickPostProof.QuietState.DEADLINE -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_DEADLINE
                    StrictSearchClickPostProof.QuietState.INTERRUPTED -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_INTERRUPTED
                    StrictSearchClickPostProof.QuietState.LATE_CHANGE -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_LATE_CHANGE
                })
                diagnostic(when (quiet.elapsed) {
                    StrictSearchClickPostProof.QuietElapsed.UNDER_150 -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_ELAPSED_UNDER_150
                    StrictSearchClickPostProof.QuietElapsed.FROM_150_TO_224 -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_ELAPSED_FROM_150_TO_224
                    StrictSearchClickPostProof.QuietElapsed.FROM_225_TO_300 -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_ELAPSED_FROM_225_TO_300
                    StrictSearchClickPostProof.QuietElapsed.OVER_300 -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_ELAPSED_OVER_300
                })
                diagnostic(when (quiet.gap) {
                    StrictSearchClickPostProof.QuietGap.UNDER_150 -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_GAP_UNDER_150
                    StrictSearchClickPostProof.QuietGap.AT_LEAST_150 -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_GAP_AT_LEAST_150
                })
                diagnostic(when (quiet.churn) {
                    StrictSearchClickPostProof.QuietChurn.NONE -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_CHURN_NONE
                    StrictSearchClickPostProof.QuietChurn.ONE -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_CHURN_ONE
                    StrictSearchClickPostProof.QuietChurn.MULTIPLE -> StrictGenericDirectDiagnostic.POST_RETRY_QUIET_CHURN_MULTIPLE
                })
            }, denied = { reason ->
            // Preserve the more precise sample denial already emitted.
            when (reason) {
                StrictSearchClickPostProof.Denial.OWNER_OR_SERVICE -> diagnostic(StrictGenericDirectDiagnostic.POST_OWNER_OR_SERVICE)
                StrictSearchClickPostProof.Denial.PROOF_UNAVAILABLE -> diagnostic(StrictGenericDirectDiagnostic.POST_PROOF_UNAVAILABLE)
                StrictSearchClickPostProof.Denial.SAMPLE_UNAVAILABLE -> Unit
                StrictSearchClickPostProof.Denial.PROOF_STALE -> diagnostic(StrictGenericDirectDiagnostic.POST_PROOF_STALE)
                StrictSearchClickPostProof.Denial.RETRY_CURRENT_DENIED -> diagnostic(StrictGenericDirectDiagnostic.POST_RETRY_CURRENT_DENIED)
                StrictSearchClickPostProof.Denial.RETRY_QUIET_DENIED -> diagnostic(StrictGenericDirectDiagnostic.POST_RETRY_QUIET_DENIED)
                StrictSearchClickPostProof.Denial.RETRY_PROOF_DENIED -> diagnostic(StrictGenericDirectDiagnostic.POST_RETRY_PROOF_DENIED)
                StrictSearchClickPostProof.Denial.RETRY_WITNESS_MISMATCH -> diagnostic(StrictGenericDirectDiagnostic.POST_RETRY_WITNESS_MISMATCH)
                StrictSearchClickPostProof.Denial.RETRY_PROOF_STALE -> diagnostic(StrictGenericDirectDiagnostic.POST_RETRY_PROOF_STALE)
                StrictSearchClickPostProof.Denial.FINAL_OWNER_OR_DIRTY -> diagnostic(StrictGenericDirectDiagnostic.POST_FINAL_OWNER_OR_DIRTY)
                StrictSearchClickPostProof.Denial.TIME_BUDGET -> diagnostic(StrictGenericDirectDiagnostic.POST_TIME_BUDGET)
                StrictSearchClickPostProof.Denial.EXCEPTION -> diagnostic(StrictGenericDirectDiagnostic.POST_EXCEPTION)
            }
        }) ?: return null
        // Nothing from a failed proof is published. Recheck the same
        // installed lease immediately around local continuation publication.
        var published = false
        var returned = false
        try {
            time.check()
            if (!current() || !lease.cleanTarget() ||
                !pendingSearchInput.compareAndSet(null, candidate.input)) {
                diagnostic(StrictGenericDirectDiagnostic.POST_PUBLICATION_DENIED)
                return null
            }
            published = true
            time.check()
            if (!current() || !lease.cleanTarget()) {
                diagnostic(StrictGenericDirectDiagnostic.POST_FINAL_OWNER_OR_DIRTY)
                return null
            }
            diagnostic(StrictGenericDirectDiagnostic.POST_READY)
            returned = true
            return candidate.post
        } catch (_: StrictGenericObservationBudget.Exceeded) {
            diagnostic(StrictGenericDirectDiagnostic.POST_TIME_BUDGET)
            return null
        } catch (_: Exception) {
            diagnostic(StrictGenericDirectDiagnostic.POST_EXCEPTION)
            return null
        } finally {
            if (!returned) {
                if (published) pendingSearchInput.compareAndSet(candidate.input, null)
                lease.close()
            }
        }
    }

    /**
     * Gated continuation-only TYPE after an already acknowledged direct
     * receipt. Exactly one complete spanning observation proof; no retries.
     */
    private fun reportTypeQuiet(quiet: StrictSearchClickPostProof.QuietDiagnostic) {
        gatedTypeDiagnostic(when (quiet.state) {
            StrictSearchClickPostProof.QuietState.ENTERED -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_ENTERED
            StrictSearchClickPostProof.QuietState.SATISFIED -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_SATISFIED
            StrictSearchClickPostProof.QuietState.TIMEOUT -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_TIMEOUT
            StrictSearchClickPostProof.QuietState.CONTAMINATED -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_CONTAMINATED
            StrictSearchClickPostProof.QuietState.OWNER_DENIED -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_OWNER_DENIED
            StrictSearchClickPostProof.QuietState.WORKER_DENIED -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_WORKER_DENIED
            StrictSearchClickPostProof.QuietState.DEADLINE -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_DEADLINE
            StrictSearchClickPostProof.QuietState.INTERRUPTED -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_INTERRUPTED
            StrictSearchClickPostProof.QuietState.LATE_CHANGE -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_LATE_CHANGE
        })
        gatedTypeDiagnostic(when (quiet.elapsed) {
            StrictSearchClickPostProof.QuietElapsed.UNDER_150 -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_ELAPSED_UNDER_150
            StrictSearchClickPostProof.QuietElapsed.FROM_150_TO_224 -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_ELAPSED_FROM_150_TO_224
            StrictSearchClickPostProof.QuietElapsed.FROM_225_TO_300 -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_ELAPSED_FROM_225_TO_300
            StrictSearchClickPostProof.QuietElapsed.OVER_300 -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_ELAPSED_OVER_300
        })
        gatedTypeDiagnostic(when (quiet.gap) {
            StrictSearchClickPostProof.QuietGap.UNDER_150 -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_GAP_UNDER_150
            StrictSearchClickPostProof.QuietGap.AT_LEAST_150 -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_GAP_AT_LEAST_150
        })
        gatedTypeDiagnostic(when (quiet.churn) {
            StrictSearchClickPostProof.QuietChurn.NONE -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_CHURN_NONE
            StrictSearchClickPostProof.QuietChurn.ONE -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_CHURN_ONE
            StrictSearchClickPostProof.QuietChurn.MULTIPLE -> StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_CHURN_MULTIPLE
        })
    }

    private class TypePostCandidate(val post: PostObservation,
                                    val frame: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
                                    val field: StrictGenericRawBinding<AccessibilityNodeInfo>,
                                    val actual: String) {
        override fun toString() = "TypePostCandidate(redacted)"
    }

    private fun observeGatedSearchType(
        binding: PreparedUnique<Binding>, receipt: AttemptReceipt, local: Binding,
        actionNode: AccessibilityNodeInfo, lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget
    ): PostObservation? {
        fun current() = !local.cancelled() && currentService()
        val reviewedCheck = gatedTypePostReviewedCurrent ?: run {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REVIEW_STAMP_DENIED)
            lease.close()
            return null
        }
        fun sampleDenied(reason: StrictGenericDirectDiagnostic):
                StrictSearchTypePostProof.Candidate<TypePostCandidate>? {
            gatedTypeDiagnostic(reason)
            return null
        }
        val beforeWindow = binding.ready.planningWindow
        val expected = StrictGenericWindowIdentity(beforeWindow.packageName, beforeWindow.windowId,
            beforeWindow.orientation)
        return StrictSearchTypePostProof.verify<TypePostCandidate>(lease, time, expected, this, receipt, ::current, reviewedCheck,
            sample = sample@{
                // Scope exact original active app/window/orientation before
                // reading any tree content. Unavailable (even geometry-only)
                // is terminal. The complete strict witness is local only.
                val observed = service.observeStrictGenericDetailedForIdentity(expected, goal, time)
                val detailed = observed as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
                    ?: run { reportTypePostReadUnavailable(observed); return@sample null }
                if (detailed.geometryWitness == null)
                    return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_READ_STRICT_UNAVAILABLE)
                val afterWindow = detailed.planningWindow
                if (afterWindow.packageName != expected.packageName || afterWindow.windowId != expected.windowId ||
                    afterWindow.orientation != expected.orientation)
                    return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_WINDOW_MISMATCH)
                gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READ_STRICT_READY)

                val selected = detailed.preDedupBindings.singleOrNull {
                    sameStructuralNode(local.selected, it, actionNode)
                } ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_FIELD_NOT_UNIQUE)
                // Existing full raw independent reproof; do not consume a
                // generation here, even if the platform node is confirmed.
                val node = service.revalidateStrictGenericNode(
                    detailed, selected, AccessibilityNodeInfo.ACTION_SET_TEXT, time, goal,
                    pinActiveBeforeContent = true)
                    ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_REPROOF_STRICT_DENIED)
                if (node != actionNode)
                    return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_HANDLE_MISMATCH)
                gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REPROOF_STRICT_READY)
                val actual = time.call { node.text?.toString() }
                    ?: return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_READBACK_UNAVAILABLE)
                if (!expectedTicket.payloadMatches(actual))
                    return@sample sampleDenied(StrictGenericDirectDiagnostic.TYPE_POST_READBACK_MISMATCH)
                gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READBACK_MATCH)
                time.check()
                val after = StrictGenericPlanningResult.Ready(afterWindow)
                StrictSearchTypePostProof.Candidate(
                    StrictGenericWindowIdentity(afterWindow.packageName, afterWindow.windowId, afterWindow.orientation),
                    TypePostCandidate(PostObservation(after, Proof.TypeReadback(receipt, binding.ready, after,
                        expectedTicket.nodeKey, actual)), detailed, selected, actual))
            }, matches = { first, second ->
                first.actual == second.actual && sameExactPostWitness(first.frame, first.field,
                    second.frame, second.field, time)
            }, quietWorker = { android.os.Looper.myLooper() != android.os.Looper.getMainLooper() },
            onQuiet = { quiet -> reportTypeQuiet(quiet) },
            onRetry = { gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_RETRY_ENTERED) },
            denied = { reason ->
                when (reason) {
                    StrictSearchTypePostProof.Denial.OWNER_OR_SERVICE -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_OWNER_OR_SERVICE)
                    StrictSearchTypePostProof.Denial.REVIEW_STAMP_DENIED -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_REVIEW_STAMP_DENIED)
                    StrictSearchTypePostProof.Denial.PROOF_UNAVAILABLE -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_PROOF_UNAVAILABLE)
                    StrictSearchTypePostProof.Denial.SAMPLE_UNAVAILABLE -> Unit // exact sample reason already recorded
                    StrictSearchTypePostProof.Denial.IDENTITY_MISMATCH -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_WINDOW_MISMATCH)
                    StrictSearchTypePostProof.Denial.PROOF_STALE -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_PROOF_STALE)
                    StrictSearchTypePostProof.Denial.RETRY_QUIET_DENIED -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_DENIED)
                    StrictSearchTypePostProof.Denial.RETRY_PROOF_DENIED -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_RETRY_PROOF_DENIED)
                    StrictSearchTypePostProof.Denial.RETRY_WITNESS_MISMATCH -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_RETRY_WITNESS_MISMATCH)
                    StrictSearchTypePostProof.Denial.RETRY_PROOF_STALE -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_RETRY_PROOF_STALE)
                    StrictSearchTypePostProof.Denial.FINAL_OWNER_OR_DIRTY -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_FINAL_DIRTY)
                    StrictSearchTypePostProof.Denial.TIME_BUDGET -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_TIME_BUDGET)
                    StrictSearchTypePostProof.Denial.EXCEPTION -> gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_EXCEPTION)
                }
            })?.also { gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READY) }?.post
    }

    override fun observeAfter(
        binding: PreparedUnique<Binding>,
        receipt: AttemptReceipt,
        budget: PostconditionBudget
    ): PostObservation? {
        val local = binding.rawBinding
        if (issuedBinding.get() !== local || local.driver !== this || receipt.ticket !== expectedTicket ||
            !expectedTicket.ownsReceipt(receipt) || local.actionReceipt !== receipt ||
            !receipt.wasBegun() || !receipt.wasDirectConsumed() || !local.acknowledged ||
            binding.ready.planningWindow != receipt.before || binding.nodeKey != expectedTicket.nodeKey ||
            selectExact(local.detailed, expectedTicket) !== local.selected ||
            !exactOriginal(original, local.selected) ||
            local.cancelled() || !currentService()) {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_ENTRY_DENIED)
            return null
        }
        val actionNode = local.actionNode ?: run {
            gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_ACTION_NODE_MISSING)
            return null
        }
        val reportTypePost = diagnosticObserver != null && eventLease != null &&
            searchContinuation != null && expectedTicket.kind == Kind.TYPE
        if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_ENTERED)
        return try {
            // Own collector's clock is a stricter local limit, never a new
            // postcondition allowance: every Binder read invokes the original
            // runner deadline + cancellation + service identity check.
            val time = StrictGenericObservationBudget(externalCheck = {
                budget.check()
                check(!local.cancelled() && currentService())
            })
            val lease = eventLease
            val markedSearch = searchEntryMarker
            if (lease != null && markedSearch != null) {
                // The marked gated CLICK has a single proof spanning every
                // postcondition read, with no intermediate generation accept.
                // Existing null-lease path below is unchanged.
                return observeGatedSearchClick(binding, receipt, local, markedSearch, lease, time)
            }
            if (lease != null && searchContinuation != null && expectedTicket.kind == Kind.TYPE)
                return observeGatedSearchType(binding, receipt, local, actionNode, lease, time)
            val detailed = readDetailed(time, reportTypePost = reportTypePost) ?: return null
            val beforeWindow = binding.ready.planningWindow
            val afterWindow = detailed.planningWindow
            if (beforeWindow.packageName != afterWindow.packageName ||
                beforeWindow.orientation != afterWindow.orientation) {
                if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_WINDOW_MISMATCH)
                return null
            }
            val after = StrictGenericPlanningResult.Ready(afterWindow)
            val marker = searchEntryMarker
            if (marker != null) {
                if (!marker.matchesTicket(expectedTicket) || !marker.matchesBefore(local.detailed)) return null
                val field = marker.findAfterField(detailed) { candidate ->
                    time.call { candidate.handle.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } }
                } ?: return null
                // Full independent reproof of the actual newly offered field, under
                // the existing shared postcondition deadline. No action on it here.
                val verifiedField = reproveNode(detailed, field, AccessibilityNodeInfo.ACTION_SET_TEXT, time) ?: return null
                if (verifiedField != field.handle || !time.call {
                        verifiedField.isEditable && verifiedField.isEnabled && verifiedField.isVisibleToUser &&
                            !verifiedField.isPassword && verifiedField.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
                    }) return null
                time.check()
                val continuation = StrictGenericSearchInputContinuity.capture(marker, receipt, detailed, field)
                    ?: return null
                time.check()
                if (!eventProofClean() ||
                    !pendingSearchInput.compareAndSet(null, ActualVerifiedSearchInput(service, continuation, eventLease))) return null
                return PostObservation(after, Proof.ClickMarker(receipt, binding.ready, after,
                    emptySet(), setOf(marker.expectedClickMarker.key)))
            }
            if (beforeWindow.windowId != afterWindow.windowId) {
                if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_WINDOW_MISMATCH)
                return null
            }
            // The after label may change; never search by that label or choose
            // a matching different field. Require the same actual handle/path.
            val selected = detailed.preDedupBindings.singleOrNull {
                sameStructuralNode(local.selected, it, actionNode)
            } ?: run {
                if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_FIELD_NOT_UNIQUE)
                return null
            }
            val node = reproveNode(detailed, selected, actionId(), time, reportTypePost = reportTypePost) ?: return null
            if (node != actionNode) {
                if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_HANDLE_MISMATCH)
                return null
            }
            val proof = when (expectedTicket.kind) {
                Kind.CLICK -> {
                    val before = local.beforeClick ?: return null
                    val state = time.call {
                        if (node.isCheckable != local.selected.rawSnapshot.isCheckable) return@call null
                        ToggleState(if (node.isCheckable) node.isChecked else null, node.isSelected)
                    } ?: return null
                    // No arbitrary window/content/hash this action may have
                    // changed. A plain click without the trusted search marker
                    // or actual same-node state change remains unverified.
                    Proof.ClickState(receipt, binding.ready, after, expectedTicket.nodeKey, before, state)
                }
                Kind.TYPE -> {
                    val actual = time.call { node.text?.toString() } ?: run {
                        if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READBACK_UNAVAILABLE)
                        return null
                    }
                    // Diagnostic-only exact comparison of the already-read
                    // value. Classification/settlement still owns the outcome.
                    if (reportTypePost) gatedTypeDiagnostic(if (expectedTicket.payloadMatches(actual))
                        StrictGenericDirectDiagnostic.TYPE_POST_READBACK_MATCH
                        else StrictGenericDirectDiagnostic.TYPE_POST_READBACK_MISMATCH)
                    Proof.TypeReadback(receipt, binding.ready, after, expectedTicket.nodeKey, actual)
                }
                Kind.SCROLL -> return null
            }
            time.check()
            if (!eventProofClean()) {
                if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_FINAL_DIRTY)
                return null
            }
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_READY)
            PostObservation(after, proof)
        } catch (_: Exception) {
            if (reportTypePost) gatedTypeDiagnostic(StrictGenericDirectDiagnostic.TYPE_POST_EXCEPTION)
            null
        }
    }
}
