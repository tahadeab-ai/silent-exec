package com.silentexec.android.exec

import com.silentexec.android.nlp.CompactAgentTargetAdmission
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure, unwired generic UI action boundary. A Ready value must originate
 * from the strict active-window collector; its constructor is not itself a
 * security capability. No Android action, storage, permission or policy
 * mutation occurs here. The future direct executor must independently prove
 * one unique actual node in the FULL active tree and provide raw scoped evidence.
 */
internal object StrictGenericActionGate {
    // Local factory provenance only; not an authorization/security capability.
    private val ticketSeal = Any()
    enum class Kind { CLICK, TYPE, SCROLL }
    enum class Direction { FORWARD, BACKWARD }
    sealed interface Target {
        data class Id(val id: Int) : Target
        data class Semantic(val label: String) : Target {
            override fun toString() = "Semantic([redacted])"
        }
    }

    /** An opaque trusted marker ID is selected before dispatch, never from model prose. */
    data class ExpectedClickMarker(val key: String, val requiresNewWindow: Boolean) {
        override fun toString() = "ExpectedClickMarker([redacted])"
    }

    data class Request(
        val kind: Kind,
        val target: Target,
        val direction: Direction? = null,
        val pressEnter: Boolean = false,
        val expectedClickMarker: ExpectedClickMarker? = null,
        val typedPayload: String? = null
    ) {
        override fun toString() = "Request($kind)"
    }

    /** Index-independent local identity; not a coordinate dispatch instruction. */
    data class NodeKey internal constructor(private val element: CompressedUiElement) {
        internal val isCheckable: Boolean get() = element.isCheckable
        override fun toString() = "NodeKey([redacted])"
    }

    class Ticket internal constructor(
        internal val planned: IndexedPlanningWindow,
        val kind: Kind,
        val offeredId: Int,
        val nodeKey: NodeKey,
        val direction: Direction?,
        internal val expectedClickMarker: ExpectedClickMarker?,
        private val exactTypedPayload: String?,
        private val exactSemanticLabel: String?,
        private val factorySeal: Any
    ) {
        private val claimUsed = AtomicBoolean(false)
        private val receipt = AtomicReference<AttemptReceipt?>(null)

        internal fun payloadMatches(candidate: String?) = candidate == exactTypedPayload

        /**
         * The actual direct adapter supplies every FULL pre-dedup eligible
         * candidate, not merely the offered subset. A semantic choice must be
         * unique there too; numeric identity retains its separate exact check.
         */
        internal fun semanticUniqueAmongEligible(candidates: List<CompressedUiElement>): Boolean {
            val label = exactSemanticLabel ?: return true
            return candidates.count {
                val role = when (kind) {
                    Kind.CLICK -> it.isClickable
                    Kind.TYPE -> it.isEditable
                    Kind.SCROLL -> false
                }
                role && StrictGenericActionGate.wholeOfferedLabel(it) == label
            } == 1
        }

        internal fun ownsReceipt(value: AttemptReceipt): Boolean = receipt.get() === value

        /** Atomically consume a still-fresh ticket without ever issuing a receipt. */
        internal fun consumeUnclaimedForPrepareDenial(): Boolean =
            factorySeal === StrictGenericActionGate.ticketSeal && claimUsed.compareAndSet(false, true)


        internal fun takeClaim(
            freshStrict: StrictGenericPlanningResult.Ready?,
            exactPayload: String?,
            serviceConnected: Boolean,
            policyAndApprovalCurrent: Boolean,
            checkpointCurrent: Boolean,
            cancelled: Boolean
        ): AttemptReceipt? {
            if (factorySeal !== StrictGenericActionGate.ticketSeal || !claimUsed.compareAndSet(false, true)) return null
            if (cancelled || !serviceConnected || !policyAndApprovalCurrent || !checkpointCurrent ||
                !payloadMatches(exactPayload)) return null
            val fresh = freshStrict?.planningWindow?.let(StrictGenericActionGate::freeze) ?: return null
            if (!StrictGenericActionGate.valid(fresh) || !StrictGenericActionGate.sameWindow(planned, fresh) || planned != fresh ||
                fresh.elements.singleOrNull { StrictGenericActionGate.key(it) == nodeKey }?.index != offeredId) return null
            val issued = AttemptReceipt(this, fresh)
            return issued.takeIf { receipt.compareAndSet(null, it) }
        }
        override fun toString() = "Ticket($kind)"
    }

    /**
     * Ephemeral one-shot receipt bound to the exact consumed ticket and strict
     * pre-action snapshot. Call beginAttempt under the same existing caller
     * Stop/approval/checkpoint fence, immediately before the one direct action.
     * Once begun, an exception/false return is uncertain, never an invitation to retry.
     */
    class AttemptReceipt internal constructor(
        internal val ticket: Ticket,
        internal val before: IndexedPlanningWindow
    ) {
        private enum class BeginState { UNUSED, DENIED, BEGUN }
        private val beginState = AtomicReference(BeginState.UNUSED)

        fun beginAttempt(cancelled: Boolean, exactPayload: String? = null): Boolean {
            val desired = if (cancelled || !ticket.ownsReceipt(this) || !ticket.payloadMatches(exactPayload))
                BeginState.DENIED else BeginState.BEGUN
            return beginState.compareAndSet(BeginState.UNUSED, desired) && desired == BeginState.BEGUN
        }

        internal fun wasBegun() = beginState.get() == BeginState.BEGUN

        private enum class DirectState { UNUSED, DENIED, CONSUMED }
        private val directState = AtomicReference(DirectState.UNUSED)

        /**
         * Direct platform adapter must consume this receipt exactly once at
         * entry, even on denial. One begun receipt cannot be reused across
         * prepared bindings or driver instances. This is local replay defense,
         * not proof that the platform call happened.
         */
        fun consumeDirectAttempt(exactPayload: String? = null): Boolean {
            val desired = if (ticket.ownsReceipt(this) && wasBegun() && ticket.payloadMatches(exactPayload))
                DirectState.CONSUMED else DirectState.DENIED
            return directState.compareAndSet(DirectState.UNUSED, desired) && desired == DirectState.CONSUMED
        }

        internal fun wasDirectConsumed() = directState.get() == DirectState.CONSUMED
        override fun toString() = "AttemptReceipt(${ticket.kind})"
    }

    private fun freeze(window: IndexedPlanningWindow): IndexedPlanningWindow =
        window.copy(elements = Collections.unmodifiableList(window.elements.map { it.copy() }))

    private fun key(element: CompressedUiElement) = NodeKey(element.copy(index = 0))
    private fun normalizedLabel(value: String) =
        value.replace(Regex("\\s+"), " ").trim().lowercase(Locale.ROOT)

    // Only the whole label genuinely present in the ultra-compact record may
    // be named semantically. A truncation or generated resource/item fallback
    // must instead be referred to by its offered numeric ID.
    private fun wholeOfferedLabel(element: CompressedUiElement): String? {
        val whole = element.label.replace(Regex("\\s+"), " ").trim()
        return whole.takeIf { it.isNotBlank() && it.length <= 32 }?.let(::normalizedLabel)
    }

    private fun valid(window: IndexedPlanningWindow): Boolean =
        window.packageName.isNotBlank() && window.windowId >= 0 &&
            window.orientation in setOf(1, 2) && window.foldChildLabels &&
            window.elements.size in 1..TreeCompressor.MAX_AGENT_ELEMENTS &&
            window.elements.all { it.index > 0 } &&
            window.elements.map { it.index }.toSet().size == window.elements.size

    private fun sameWindow(a: IndexedPlanningWindow, b: IndexedPlanningWindow): Boolean =
        a.packageName == b.packageName && a.windowId == b.windowId && a.orientation == b.orientation

    private fun eligible(element: CompressedUiElement, request: Request, offered: CompactAgentTargetAdmission): Boolean =
        element.index in offered.visibleIds && (element.label.isNotBlank() || element.resourceId.isNotBlank()) && when (request.kind) {
            Kind.CLICK -> element.isClickable && element.index in offered.clickableIds
            Kind.TYPE -> element.isEditable && element.index in offered.editableIds && !request.pressEnter
            Kind.SCROLL -> element.isScrollable && !element.isClickable && !element.isEditable &&
                !element.isCheckable && request.target is Target.Id && when (request.direction) {
                    Direction.FORWARD -> element.canScrollForward
                    Direction.BACKWARD -> element.canScrollBackward
                    null -> false
                }
        }

    fun bind(
        strictPlanning: StrictGenericPlanningResult.Ready,
        offeredByActualPrompt: CompactAgentTargetAdmission,
        request: Request,
        directIndexedScrollEnabled: Boolean = false
    ): Ticket? {
        // Scroll is intentionally opt-in for a future exact-ID grammar/driver.
        // Today's generic direction-only scroll cannot enter this boundary.
        if (request.kind == Kind.SCROLL && !directIndexedScrollEnabled) return null
        val planned = freeze(strictPlanning.planningWindow)
        val offered = CompactAgentTargetAdmission(
            offeredByActualPrompt.visibleIds.toSet(),
            offeredByActualPrompt.clickableIds.toSet(),
            offeredByActualPrompt.editableIds.toSet()
        )
        if (!valid(planned)) return null
        if (offered.clickableIds.any { it !in offered.visibleIds } ||
            offered.editableIds.any { it !in offered.visibleIds }) return null
        if (offered.visibleIds.any { id -> planned.elements.none { it.index == id } }) return null
        if (request.pressEnter || (request.kind != Kind.SCROLL && request.direction != null) ||
            (request.kind != Kind.CLICK && request.expectedClickMarker != null) ||
            request.expectedClickMarker?.key?.let { !it.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) } == true ||
            (request.kind == Kind.TYPE) != (request.typedPayload != null)) return null
        val target = when (val ref = request.target) {
            is Target.Id -> planned.elements.singleOrNull { it.index == ref.id && eligible(it, request, offered) }
            is Target.Semantic -> {
                val label = normalizedLabel(ref.label)
                if (label.isBlank() || ref.label.length > 128) return null
                planned.elements.singleOrNull {
                    eligible(it, request, offered) && wholeOfferedLabel(it) == label
                }
            }
        } ?: return null
        val targetKey = key(target)
        // Compression can hide duplicate nodes. Reject visible ambiguity here;
        // the real direct executor must still prove uniqueness in the FULL tree.
        if (planned.elements.count { key(it) == targetKey } != 1) return null
        return Ticket(planned, request.kind, target.index, targetKey, request.direction,
            request.expectedClickMarker, request.typedPayload,
            (request.target as? Target.Semantic)?.label?.let(::normalizedLabel), ticketSeal)
    }

    /**
     * Final pure claim, not authorization. Consume the ticket even on denial,
     * so an old stale/aborted claim can never become usable again (ABA).
     * The existing caller must own its real Stop/checkpoint/approval fence.
     */
    fun claim(
        ticket: Ticket,
        freshStrict: StrictGenericPlanningResult.Ready?,
        exactPayload: String? = null,
        serviceConnected: Boolean,
        policyAndApprovalCurrent: Boolean,
        checkpointCurrent: Boolean,
        cancelled: Boolean
    ): AttemptReceipt? {
        return ticket.takeClaim(freshStrict, exactPayload, serviceConnected,
            policyAndApprovalCurrent, checkpointCurrent, cancelled)
    }

    enum class Attempt { NOT_ATTEMPTED, ACKNOWLEDGED, FAILED_OR_UNKNOWN }
    enum class Effect { NO_DISPATCH, VERIFIED_PROGRESS, UNCERTAIN }

    /**
     * The platform adapter must collect these raw observations independently
     * from the admitted exact node/marker/container. Pure code cannot verify
     * their platform provenance; arbitrary model/caller declarations are not
     * evidence. Every proof is tied to the same one-shot receipt and exact
     * strict before/after snapshots. No proof logs text or marker content.
     */
    data class ToggleState(val checked: Boolean?, val selected: Boolean?) {
        fun differsFrom(other: ToggleState, checkable: Boolean): Boolean =
            (checkable && checked != null && other.checked != null && checked != other.checked) ||
                (selected != null && other.selected != null && selected != other.selected)
    }

    sealed class Proof(
        internal val receipt: AttemptReceipt,
        before: StrictGenericPlanningResult.Ready,
        after: StrictGenericPlanningResult.Ready
    ) {
        internal val before = StrictGenericActionGate.freeze(before.planningWindow)
        internal val after = StrictGenericActionGate.freeze(after.planningWindow)

        class ClickState(
            receipt: AttemptReceipt,
            before: StrictGenericPlanningResult.Ready,
            after: StrictGenericPlanningResult.Ready,
            internal val target: NodeKey,
            internal val beforeState: ToggleState,
            internal val afterState: ToggleState
        ) : Proof(receipt, before, after)

        /** Sets of independently matched trusted marker IDs, from complete scoped observations. */
        class ClickMarker(
            receipt: AttemptReceipt,
            before: StrictGenericPlanningResult.Ready,
            after: StrictGenericPlanningResult.Ready,
            beforeMatches: Set<String>,
            afterMatches: Set<String>
        ) : Proof(receipt, before, after) {
            internal val beforeMatches = Collections.unmodifiableSet(beforeMatches.toSet())
            internal val afterMatches = Collections.unmodifiableSet(afterMatches.toSet())
        }

        /** Exact selected node's readback, privately compared to bound payload. */
        class TypeReadback(
            receipt: AttemptReceipt,
            before: StrictGenericPlanningResult.Ready,
            after: StrictGenericPlanningResult.Ready,
            internal val target: NodeKey,
            private val actualText: String
        ) : Proof(receipt, before, after) {
            internal fun matchesPayload(ticket: Ticket) = ticket.payloadMatches(actualText)
        }

        /** SHA-256 of independently observed exact same container's scoped viewport, not screen-wide hash. */
        class ScrollViewport(
            receipt: AttemptReceipt,
            before: StrictGenericPlanningResult.Ready,
            after: StrictGenericPlanningResult.Ready,
            internal val target: NodeKey,
            internal val direction: Direction,
            private val beforeViewportSha256: String,
            private val afterViewportSha256: String
        ) : Proof(receipt, before, after) {
            internal fun changed(): Boolean {
                val digest = Regex("[0-9a-f]{64}")
                return beforeViewportSha256.matches(digest) && afterViewportSha256.matches(digest) &&
                    beforeViewportSha256 != afterViewportSha256
            }
        }

        final override fun toString() = "Proof([redacted])"
    }

    /**
     * Repeatable pure evidence classification, not terminal settlement. The
     * future runtime must consume its result exactly once under the existing
     * checkpoint/Stop fence; classification never authorizes another attempt.
     */
    fun classifyEffect(
        receipt: AttemptReceipt,
        attempt: Attempt,
        afterStrict: StrictGenericPlanningResult.Ready?,
        proof: Proof?,
        cancelled: Boolean
    ): Effect {
        val ticket = receipt.ticket
        if (!ticket.ownsReceipt(receipt)) return Effect.UNCERTAIN
        if (!receipt.wasBegun()) {
            return if (attempt == Attempt.NOT_ATTEMPTED) Effect.NO_DISPATCH else Effect.UNCERTAIN
        }
        // Once begun, even NOT_ATTEMPTED claims are inconsistent and uncertain.
        if (cancelled || attempt != Attempt.ACKNOWLEDGED || !receipt.wasDirectConsumed()) return Effect.UNCERTAIN
        val after = afterStrict?.planningWindow?.let(::freeze) ?: return Effect.UNCERTAIN
        if (proof == null || proof.receipt !== receipt || proof.before != receipt.before || proof.after != after ||
            !valid(after) || after.packageName != ticket.planned.packageName ||
            after.orientation != ticket.planned.orientation) return Effect.UNCERTAIN
        val same = sameWindow(receipt.before, after)
        val verified = when (ticket.kind) {
            Kind.CLICK -> when (proof) {
                is Proof.ClickState -> same && proof.target == ticket.nodeKey &&
                    proof.beforeState.differsFrom(proof.afterState, ticket.nodeKey.isCheckable)
                is Proof.ClickMarker -> ticket.expectedClickMarker?.let { expected ->
                    expected.key !in proof.beforeMatches && expected.key in proof.afterMatches &&
                        (!expected.requiresNewWindow || !same)
                } == true
                else -> false
            }
            Kind.TYPE -> same && proof is Proof.TypeReadback &&
                proof.target == ticket.nodeKey && proof.matchesPayload(ticket)
            Kind.SCROLL -> same && proof is Proof.ScrollViewport &&
                proof.target == ticket.nodeKey && proof.direction == ticket.direction && proof.changed()
        }
        return if (verified) Effect.VERIFIED_PROGRESS else Effect.UNCERTAIN
    }
}
