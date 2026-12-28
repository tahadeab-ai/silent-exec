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

/** Fixed local test diagnostics only; no raw identity, node, text or payload. */
internal enum class StrictGenericDirectDiagnostic {
    DRIVER_ENTERED, DRIVER_ONE_SHOT_DENIED, DRIVER_BINDING_DENIED, DRIVER_CANCELLED_OR_SERVICE_LOST,
    REPROOF_OFFER_DENIED, REPROOF_CAPABILITY_DENIED, REPROOF_WINDOW_UNAVAILABLE,
    REPROOF_TREE_INCOMPLETE, REPROOF_UNSAFE_CONTENT, REPROOF_WINDOW_CHANGED, REPROOF_NO_TARGETS,
    REPROOF_TIME_BUDGET, REPROOF_FRAME_CHANGED, REPROOF_RECOGNITION_CHANGED,
    REPROOF_BINDINGS_CHANGED, REPROOF_SOURCE_MISSING, REPROOF_ACTIVE_PATH_DENIED,
    REPROOF_HANDLE_CHANGED, REPROOF_NODE_CHANGED, REPROOF_FINAL_WINDOW_CHANGED,
    REPROOF_EXCEPTION, REPROOF_READY, DRIVER_HANDLE_CHANGED, DRIVER_BUDGET_EXCEEDED,
    CLICK_STATE_DENIED, DRIVER_PRE_ACTION_EXCEPTION, ACTION_ENTERED, ACTION_ACKNOWLEDGED, ACTION_NOT_ACKNOWLEDGED,
    ACTION_EXCEPTION, POST_SEARCH_FIELD_UNVERIFIED,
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
    PREPARE_REPLAN_QUALIFIED, PREPARE_REPLAN_ALREADY_USED, PREPARE_REPLAN_IDENTITY_CHANGED,
    PREPARE_REPLAN_NO_WITNESS, PREPARE_REPLAN_NON_GEOMETRY_CHANGED,
    PREPARE_REPLAN_NOT_CHANGED, PREPARE_REPLAN_SOURCE_DENIED,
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
    RUNNER_ALREADY_INVOKED,
    RUNNER_STOPPED_BEFORE_PREPARE,
    RUNNER_PAYLOAD_DENIED,
    RUNNER_UNSUPPORTED_KIND,
    RUNNER_PREPARE_DENIED,
    RUNNER_PREPARE_EXCEPTION,
    RUNNER_STOPPED_AFTER_PREPARE,
    RUNNER_KEY_DENIED,
    RUNNER_CAPABILITY_DENIED,
    RUNNER_FENCE_NO_RECEIPT
}
internal fun emitStrictGenericDirectDiagnostic(
    observer: ((StrictGenericDirectDiagnostic) -> Unit)?, stage: StrictGenericDirectDiagnostic
) {
    if (observer != null) runCatching { observer(stage) }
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
    private val diagnosticObserver: ((StrictGenericDirectDiagnostic) -> Unit)? = null,
    private val clickReplan: StrictGenericClickReplan<AccessibilityNodeInfo>? = null,
    private val allowReplan: Boolean = false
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
        val continuity: StrictGenericSearchInputContinuity<AccessibilityNodeInfo>
    ) : VerifiedSearchInput {
        private val settlement = AtomicReference<(() -> Boolean)?>(null)
        override val offeredId get() = continuity.offeredId

        fun attachVerifiedSettlement(current: () -> Boolean): Boolean =
            current() && continuity.isLive() && settlement.compareAndSet(null, current)

        fun isCurrent(): Boolean = settlement.get()?.invoke() == true &&
            continuity.isLive() && SilentExecAccessibilityService.get() === service

        override fun toString() = "VerifiedSearchInput([redacted])"
    }

    private val pendingSearchInput = AtomicReference<ActualVerifiedSearchInput?>(null)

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
            diagnosticObserver: ((StrictGenericDirectDiagnostic) -> Unit)? = null,
            clickReplan: StrictGenericClickReplan<AccessibilityNodeInfo>? = null,
            allowReplan: Boolean = false
        ): StrictGenericAndroidDirectDriver? {
            if ((allowReplan && clickReplan == null) ||
                (clickReplan != null && (ticket.kind != Kind.CLICK || searchEntryMarker == null))) return null
            if (SilentExecAccessibilityService.get() !== service ||
                ticket.kind !in setOf(Kind.CLICK, Kind.TYPE)) return null
            val selected = selectExact(initial, ticket) ?: return null
            // A model or arbitrary caller marker is not accepted by this adapter.
            if (searchEntryMarker == null) {
                if (ticket.expectedClickMarker != null) return null
            } else if (!searchEntryMarker.matchesTicket(ticket) || !searchEntryMarker.matchesBefore(initial)) return null
            return StrictGenericAndroidDirectDriver(service, ticket, selected, goal, searchEntryMarker,
                diagnosticObserver = diagnosticObserver, clickReplan = clickReplan, allowReplan = allowReplan)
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
            diagnosticObserver: ((StrictGenericDirectDiagnostic) -> Unit)? = null
        ): StrictGenericAndroidDirectDriver? {
            val token = continuation as? ActualVerifiedSearchInput ?: return null
            if (!token.continuity.consume(fresh, ticket) {
                    token.service !== service || !token.isCurrent()
                }) return null
            val selected = selectExact(fresh, ticket) ?: return null
            return StrictGenericAndroidDirectDriver(service, ticket, selected, goal, null, token, diagnosticObserver)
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
        (searchContinuation?.isCurrent() != false)

    /** One-shot, exact driver/runner handoff after prepare returned null before the fence. */
    fun takeClickReplan(attempt: StrictGenericDirectAttempt<Binding>, result: StrictGenericDirectAttempt.Result):
        StrictGenericClickReplan.Candidate<AccessibilityNodeInfo>? {
        if (!allowReplan) return null
        val session = clickReplan ?: return null
        return session.take(this, expectedTicket, attempt.consumePrepareNoReceipt(this, result))
    }

    private fun diagnostic(stage: StrictGenericDirectDiagnostic) =
        emitStrictGenericDirectDiagnostic(diagnosticObserver, stage)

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
        val activeCheck = { check(!cancelled() && currentService()) }
        val time = clickReplan?.budget?.restrictedBy(activeCheck)
            ?: StrictGenericObservationBudget(externalCheck = activeCheck)
        return try {
            // Both local Search CLICK prepares read only the exact intended
            // window under one deadline. Only the first may propose a replan;
            // both strip the opt-in witness before producing a raw binding.
            val replan = clickReplan?.takeIf { allowReplan }
            val observed = if (clickReplan != null)
                service.observeStrictGenericDetailedForIdentity(clickReplan.expected, goal, time)
            else service.observeStrictGenericDetailed(goal, time)
            val fresh = observed as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> ?: run {
                val unavailable = if (diagnosticObserver != null)
                    (observed as? StrictGenericDetailedResult.Unavailable)?.result else null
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
                return null
            }
            if (replan != null && fresh.planningWindow != ticket.planned) {
                // Never prepare this old ticket using a different frame. At
                // most expose read-only proof for the enclosing mission to
                // create a wholly fresh ticket AFTER NoDispatch.
                val qualification = replan.propose(this, ticket, fresh, time)
                diagnostic(when (qualification) {
                    StrictGenericClickReplan.Qualification.QUALIFIED -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_QUALIFIED
                    StrictGenericClickReplan.Qualification.ALREADY_USED -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_ALREADY_USED
                    StrictGenericClickReplan.Qualification.IDENTITY_CHANGED -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_IDENTITY_CHANGED
                    StrictGenericClickReplan.Qualification.NO_WITNESS -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_NO_WITNESS
                    StrictGenericClickReplan.Qualification.NON_GEOMETRY_CHANGED -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_NON_GEOMETRY_CHANGED
                    StrictGenericClickReplan.Qualification.NOT_CHANGED -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_NOT_CHANGED
                    StrictGenericClickReplan.Qualification.SOURCE_DENIED -> StrictGenericDirectDiagnostic.PREPARE_REPLAN_SOURCE_DENIED
                })
                return denied(StrictGenericDirectDiagnostic.PREPARE_PLANNED_WINDOW_CHANGED)
            }
            // Do not retain the extra witness in a prepared raw node binding.
            val detailed = if (fresh.geometryWitness == null) fresh else StrictGenericDetailedResult.Ready(
                fresh.planningWindow, fresh.preDedupBindings, fresh.offeredSourceIds,
                fresh.visibleRecognitionInventory)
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
        diagnostic(StrictGenericDirectDiagnostic.DRIVER_ENTERED)
        val unusedBinding = binding.actionUsed.compareAndSet(false, true)
        val unusedReceipt = receipt.consumeDirectAttempt(exactPayload)
        if (!unusedBinding || !unusedReceipt) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_ONE_SHOT_DENIED)
            return null
        }
        if (issuedBinding.get() !== binding || binding.driver !== this || expectedTicket.kind != kind ||
            receipt.ticket !== expectedTicket || !expectedTicket.ownsReceipt(receipt) || !receipt.wasBegun() ||
            receipt.before != binding.detailed.planningWindow || !expectedTicket.payloadMatches(exactPayload) ||
            selectExact(binding.detailed, expectedTicket) !== binding.selected ||
            !exactOriginal(original, binding.selected)) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_BINDING_DENIED)
            return null
        }
        if (binding.cancelled() || !currentService()) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_CANCELLED_OR_SERVICE_LOST)
            return null
        }
        // Full reproof uses the SAME pre-dispatch monotonic budget as prepare;
        // no new clock, no Binder under checkpoint/Stop admission locks.
        val node = service.revalidateStrictGenericNode(
            binding.detailed, binding.selected, actionId(), binding.time, goal, diagnosticObserver
        ) ?: return null
        if (node != binding.selected.handle) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_HANDLE_CHANGED)
            return null
        }
        checkTime(binding.time)
        if (binding.cancelled() || !currentService()) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_CANCELLED_OR_SERVICE_LOST)
            return null
        }
        return node
    }

    private fun checkTime(time: StrictGenericObservationBudget) {
        try { time.check() } catch (failure: StrictGenericObservationBudget.Exceeded) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_BUDGET_EXCEEDED)
            throw failure
        }
    }

    override fun click(binding: Binding, receipt: AttemptReceipt): Boolean {
        val node = currentNode(binding, Kind.CLICK, receipt) ?: return false
        val before = try {
            binding.time.call {
                if (node.isCheckable != binding.selected.rawSnapshot.isCheckable) return@call null
                ToggleState(if (node.isCheckable) node.isChecked else null, node.isSelected)
            }
        } catch (failure: Throwable) {
            diagnostic(if (failure is StrictGenericObservationBudget.Exceeded) StrictGenericDirectDiagnostic.DRIVER_BUDGET_EXCEEDED
                else StrictGenericDirectDiagnostic.DRIVER_PRE_ACTION_EXCEPTION)
            throw failure
        } ?: run {
            diagnostic(StrictGenericDirectDiagnostic.CLICK_STATE_DENIED)
            return false
        }
        checkTime(binding.time)
        if (binding.cancelled() || !currentService()) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_CANCELLED_OR_SERVICE_LOST)
            return false
        }
        binding.beforeClick = before
        binding.actionReceipt = receipt
        binding.actionNode = node
        // Exactly one direct action. Do not treat a false result as no effect;
        // the pure runner classifies it uncertain after admission.
        val acknowledged = recordAction {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        binding.acknowledged = acknowledged
        return acknowledged
    }

    override fun setText(binding: Binding, exactPayload: String, receipt: AttemptReceipt): Boolean {
        val node = currentNode(binding, Kind.TYPE, receipt, exactPayload) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, exactPayload)
        }
        checkTime(binding.time)
        if (binding.cancelled() || !currentService()) {
            diagnostic(StrictGenericDirectDiagnostic.DRIVER_CANCELLED_OR_SERVICE_LOST)
            return false
        }
        binding.actionReceipt = receipt
        binding.actionNode = node
        // No Enter, shell input, focus or alternative target.
        val acknowledged = recordAction {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        binding.acknowledged = acknowledged
        return acknowledged
    }

    private inline fun recordAction(action: () -> Boolean): Boolean {
        diagnostic(StrictGenericDirectDiagnostic.ACTION_ENTERED)
        val acknowledged = try { action() } catch (failure: Throwable) {
            diagnostic(StrictGenericDirectDiagnostic.ACTION_EXCEPTION)
            throw failure
        }
        diagnostic(if (acknowledged) StrictGenericDirectDiagnostic.ACTION_ACKNOWLEDGED
            else StrictGenericDirectDiagnostic.ACTION_NOT_ACKNOWLEDGED)
        return acknowledged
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
            local.cancelled() || !currentService()) return null
        val actionNode = local.actionNode ?: return null
        return try {
            // Own collector's clock is a stricter local limit, never a new
            // postcondition allowance: every Binder read invokes the original
            // runner deadline + cancellation + service identity check.
            val time = StrictGenericObservationBudget(externalCheck = {
                budget.check()
                check(!local.cancelled() && currentService())
            })
            val detailed = service.observeStrictGenericDetailed(goal, time) as?
                StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> ?: return null
            val beforeWindow = binding.ready.planningWindow
            val afterWindow = detailed.planningWindow
            if (beforeWindow.packageName != afterWindow.packageName ||
                beforeWindow.orientation != afterWindow.orientation) return null
            val after = StrictGenericPlanningResult.Ready(afterWindow)
            val marker = searchEntryMarker
            if (marker != null) {
                if (!marker.matchesTicket(expectedTicket) || !marker.matchesBefore(local.detailed)) return null
                val field = marker.findAfterField(detailed) { candidate ->
                    time.call { candidate.handle.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } }
                } ?: run {
                    diagnostic(StrictGenericDirectDiagnostic.POST_SEARCH_FIELD_UNVERIFIED)
                    return null
                }
                // Full independent reproof of the actual newly offered field, under
                // the existing shared postcondition deadline. No action on it here.
                val verifiedField = service.revalidateStrictGenericNode(
                    detailed, field, AccessibilityNodeInfo.ACTION_SET_TEXT, time, goal
                ) ?: return null
                if (verifiedField != field.handle || !time.call {
                        verifiedField.isEditable && verifiedField.isEnabled && verifiedField.isVisibleToUser &&
                            !verifiedField.isPassword && verifiedField.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
                    }) return null
                time.check()
                val continuation = StrictGenericSearchInputContinuity.capture(marker, receipt, detailed, field)
                    ?: return null
                time.check()
                if (!pendingSearchInput.compareAndSet(null, ActualVerifiedSearchInput(service, continuation))) return null
                return PostObservation(after, Proof.ClickMarker(receipt, binding.ready, after,
                    emptySet(), setOf(marker.expectedClickMarker.key)))
            }
            if (beforeWindow.windowId != afterWindow.windowId) return null
            // The after label may change; never search by that label or choose
            // a matching different field. Require the same actual handle/path.
            val selected = detailed.preDedupBindings.singleOrNull {
                sameStructuralNode(local.selected, it, actionNode)
            } ?: return null
            val node = service.revalidateStrictGenericNode(detailed, selected, actionId(), time, goal)
                ?: return null
            if (node != actionNode) return null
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
                    val actual = time.call { node.text?.toString() } ?: return null
                    Proof.TypeReadback(receipt, binding.ready, after, expectedTicket.nodeKey, actual)
                }
                Kind.SCROLL -> return null
            }
            time.check()
            PostObservation(after, proof)
        } catch (_: Exception) {
            null
        }
    }
}
