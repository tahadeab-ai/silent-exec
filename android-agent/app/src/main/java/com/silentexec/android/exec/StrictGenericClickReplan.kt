package com.silentexec.android.exec

import java.util.concurrent.atomic.AtomicReference

/**
 * One local, pre-fence geometry-only handoff. This is read-only evidence,
 * never authority to claim a receipt. A caller must consume the old runner's
 * exact prepare-denial proof, re-resolve owner/stamp, rebuild all policy,
 * marker, ticket and driver admission, and still perform full strict reproof.
 */
internal class StrictGenericClickReplan<N : Any>(
    initial: StrictGenericDetailedResult.Ready<N>,
    witness: StrictGenericGeometryWitness,
    private val sourceId: Int,
    val budget: StrictGenericObservationBudget
) {
    enum class Qualification { QUALIFIED, ALREADY_USED, IDENTITY_CHANGED, NO_WITNESS,
        NON_GEOMETRY_CHANGED, NOT_CHANGED, SOURCE_DENIED }

    class Candidate<N : Any> internal constructor(
        val frame: StrictGenericDetailedResult.Ready<N>,
        val sourceId: Int
    ) {
        override fun toString() = "ClickReplanCandidate(redacted)"
    }
    private class Pending<N : Any>(val owner: Any, val ticket: StrictGenericActionGate.Ticket,
                                   val candidate: Candidate<N>)
    private val initialPlan = initial.planningWindow
    private val initialOfferedId = initial.offeredSourceIds.entries.singleOrNull { it.value == sourceId }?.key
    val expected = StrictGenericWindowIdentity(initialPlan.packageName, initialPlan.windowId, initialPlan.orientation)
    private val baseline = AtomicReference<StrictGenericGeometryWitness?>(witness)
    private val pending = AtomicReference<Pending<N>?>(null)

    /** Consume the witness even on a refusal. Only the exact original CLICK ticket is accepted. */
    fun propose(owner: Any, oldTicket: StrictGenericActionGate.Ticket,
                fresh: StrictGenericDetailedResult.Ready<N>,
                time: StrictGenericObservationBudget): Qualification {
        val first = baseline.getAndSet(null) ?: return Qualification.ALREADY_USED
        time.check()
        val window = fresh.planningWindow
        if (oldTicket.kind != StrictGenericActionGate.Kind.CLICK || oldTicket.planned != initialPlan ||
            oldTicket.offeredId != initialOfferedId ||
            window.packageName != expected.packageName || window.windowId != expected.windowId ||
            window.orientation != expected.orientation) return Qualification.IDENTITY_CHANGED
        if (window == initialPlan) return Qualification.NOT_CHANGED
        val next = fresh.geometryWitness ?: return Qualification.NO_WITNESS
        if (!first.differsOnlyInBounds(next, time)) return Qualification.NON_GEOMETRY_CHANGED
        val id = fresh.offeredSourceIds.entries.singleOrNull { it.value == sourceId }?.key
            ?: return Qualification.SOURCE_DENIED
        val source = fresh.preDedupBindings.singleOrNull { it.sourceId == sourceId }
            ?: return Qualification.SOURCE_DENIED
        val offered = window.elements.singleOrNull { it.index == id } ?: return Qualification.SOURCE_DENIED
        if (!source.header.visible || !source.header.enabled || source.header.password ||
            !source.rawSnapshot.isClickable || !offered.isClickable ||
            source.candidate.copy(index = id) != offered) return Qualification.SOURCE_DENIED
        time.check()
        val stripped = StrictGenericDetailedResult.Ready(window, fresh.preDedupBindings,
            fresh.offeredSourceIds, fresh.visibleRecognitionInventory)
        if (!pending.compareAndSet(null, Pending(owner, oldTicket, Candidate(stripped, sourceId))))
            return Qualification.ALREADY_USED
        return Qualification.QUALIFIED
    }

    /** Caller supplies the exact runner's consumed prepare-only NoDispatch proof. */
    fun take(owner: Any, ticket: StrictGenericActionGate.Ticket, noReceipt: Boolean): Candidate<N>? {
        val value = pending.getAndSet(null) ?: return null
        if (!noReceipt || value.owner !== owner || value.ticket !== ticket) return null
        budget.check()
        return value.candidate
    }

    fun discard() {
        baseline.set(null)
        pending.set(null)
    }
    override fun toString() = "StrictGenericClickReplan(redacted)"
}
