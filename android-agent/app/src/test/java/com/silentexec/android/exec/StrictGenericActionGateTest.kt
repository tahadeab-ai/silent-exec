package com.silentexec.android.exec

import com.silentexec.android.exec.StrictGenericActionGate.Attempt
import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Direction
import com.silentexec.android.exec.StrictGenericActionGate.Effect
import com.silentexec.android.exec.StrictGenericActionGate.ExpectedClickMarker
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.Proof
import com.silentexec.android.exec.StrictGenericActionGate.Request
import com.silentexec.android.exec.StrictGenericActionGate.Target
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import com.silentexec.android.exec.StrictGenericActionGate.ToggleState
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import org.junit.Assert.*
import org.junit.Test

class StrictGenericActionGateTest {
    private val gate = StrictGenericActionGate
    private fun element(id: Int, label: String, clickable: Boolean = false, editable: Boolean = false,
                        scroll: Boolean = false, forward: Boolean = false, backward: Boolean = false,
                        resource: String = "fixture:id/control$id") =
        CompressedUiElement(id, "FixtureView", label, id * 30, 50,
            clickable, editable, scroll, false, forward, backward, resource)
    private val button = element(1, "Search", clickable = true)
    private val input = element(2, "Query", editable = true)
    private val scroller = element(3, "Results", scroll = true, forward = true)
    private val readOnly = element(4, "Summary")
    private val window = IndexedPlanningWindow("fixture.app", 7, 1, listOf(button, input, scroller, readOnly))
    private val offered = CompactAgentTargetAdmission(setOf(1, 2, 3, 4), setOf(1), setOf(2))
    private fun ready(w: IndexedPlanningWindow = window) = StrictGenericPlanningResult.Ready(w)
    private fun click(target: Target = Target.Id(1), marker: ExpectedClickMarker? = null) =
        Request(Kind.CLICK, target, expectedClickMarker = marker)
    private fun type(payload: String = "fixture query") = Request(Kind.TYPE, Target.Id(2), typedPayload = payload)
    private fun scroll() = Request(Kind.SCROLL, Target.Id(3), Direction.FORWARD)
    private fun bind(request: Request = click(), w: IndexedPlanningWindow = window,
                     offeredIds: CompactAgentTargetAdmission = offered, scrollEnabled: Boolean = false) =
        gate.bind(ready(w), offeredIds, request, directIndexedScrollEnabled = scrollEnabled)
    private fun claim(ticket: Ticket, fresh: IndexedPlanningWindow? = window, payload: String? = null,
                      service: Boolean = true, approval: Boolean = true,
                      checkpoint: Boolean = true, cancelled: Boolean = false) =
        gate.claim(ticket, fresh?.let(::ready), payload, service, approval, checkpoint, cancelled)
    private fun attempt(ticket: Ticket, payload: String? = null): AttemptReceipt =
        checkNotNull(claim(ticket, payload = payload)).also {
            assertTrue(it.beginAttempt(false, payload))
            assertTrue(it.consumeDirectAttempt(payload))
        }
    private fun effect(receipt: AttemptReceipt, after: IndexedPlanningWindow? = window,
                       proof: Proof? = null, status: Attempt = Attempt.ACKNOWLEDGED,
                       cancelled: Boolean = false) =
        gate.classifyEffect(receipt, status, after?.let(::ready), proof, cancelled)

    @Test fun exactOfferedIdAndRoleOnly() {
        assertNotNull(bind())
        assertNull(bind(click(Target.Id(4))))
        assertNull(bind(click(Target.Id(999))))
        assertNull(bind(offeredIds = offered.copy(clickableIds = emptySet())))
        assertNull(bind(offeredIds = offered.copy(visibleIds = setOf(2, 3, 4), clickableIds = emptySet())))
        assertNull(bind(type().copy(target = Target.Id(1))))
        assertNotNull(bind(type()))
        assertNull(bind(type().copy(typedPayload = null)))
        assertNull(bind(click().copy(typedPayload = "invalid")))
    }

    @Test fun semanticLabelExactCompleteUniqueAmongOfferedEligibleNodes() {
        assertEquals(1, bind(click(Target.Semantic(" search ")))?.offeredId)
        assertNull(bind(click(Target.Semantic("Sear"))))
        assertNull(bind(click(Target.Semantic("control1"))))
        assertNull(bind(click(Target.Semantic("Summary"))))
        val duplicate = element(5, "SEARCH", clickable = true)
        val both = window.copy(elements = window.elements + duplicate)
        val bothOffered = offered.copy(visibleIds = offered.visibleIds + 5, clickableIds = setOf(1, 5))
        assertNull(bind(click(Target.Semantic("Search")), both, bothOffered))
        assertEquals(1, bind(click(Target.Semantic("Search")), both)?.offeredId)
        val ar = element(1, "بحث", clickable = true)
        assertEquals(1, bind(click(Target.Semantic("بحث")), window.copy(elements = listOf(ar, input, scroller, readOnly)))?.offeredId)
    }

    @Test fun truncatedLabelAndCoordinateOnlyNeverBecomeSemanticAction() {
        val long = element(1, "A".repeat(32) + "suffix", clickable = true)
        val altered = window.copy(elements = listOf(long, input, scroller, readOnly))
        assertNull(bind(click(Target.Semantic("A".repeat(32))), altered))
        assertNull(bind(click(Target.Semantic(long.label)), altered))
        assertNotNull(bind(click(), altered))
        val blank = element(1, "", clickable = true, resource = "")
        assertNull(bind(click(), window.copy(elements = listOf(blank, input, scroller, readOnly))))
    }

    @Test fun frozenPlanningAndFreshExactWindowAndNodeRejectStaleIds() {
        val mutable = window.elements.toMutableList()
        val mutableIds = offered.visibleIds.toMutableSet()
        val ticket = checkNotNull(bind(w = window.copy(elements = mutable), offeredIds = offered.copy(visibleIds = mutableIds)))
        mutable[0] = button.copy(label = "Different")
        mutableIds.clear()
        assertNotNull(claim(ticket))
        fun freshTicket() = checkNotNull(bind())
        assertNull(claim(freshTicket(), window.copy(elements = mutable)))
        assertNull(claim(freshTicket(), window.copy(windowId = 8)))
        assertNull(claim(freshTicket(), window.copy(orientation = 2)))
        assertNull(claim(freshTicket(), window.copy(packageName = "other.app")))
        assertNull(claim(freshTicket(), window.copy(elements = listOf(button.copy(index = 2),
            input.copy(index = 1), scroller, readOnly))))
        assertNull(claim(freshTicket(), null))
        assertNull(claim(freshTicket(), service = false))
        assertNull(claim(freshTicket(), approval = false))
        assertNull(claim(freshTicket(), checkpoint = false))
        assertNull(claim(freshTicket(), cancelled = true))
    }

    @Test fun staleDeniedClaimAndCancelledBeginCannotBeReplayed() {
        val denied = checkNotNull(bind())
        assertNull(claim(denied, window.copy(windowId = 8)))
        assertNull(claim(denied))
        val ticket = checkNotNull(bind())
        val receipt = checkNotNull(claim(ticket))
        assertNull(claim(ticket))
        assertFalse(receipt.beginAttempt(true))
        assertFalse(receipt.beginAttempt(false))
        assertEquals(Effect.NO_DISPATCH, effect(receipt, status = Attempt.NOT_ATTEMPTED, cancelled = true))
        val begun = attempt(checkNotNull(bind()))
        assertFalse(begun.beginAttempt(false))
        assertEquals(Effect.UNCERTAIN, effect(begun, status = Attempt.NOT_ATTEMPTED))
    }

    @Test fun concurrentClaimAndBeginHaveExactlyOneWinner() {
        val ticket = checkNotNull(bind())
        val receipts = java.util.Collections.synchronizedList(mutableListOf<AttemptReceipt>())
        val threads = List(12) { Thread { claim(ticket)?.let { receipts.add(it) } } }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(1, receipts.size)
        val count = java.util.concurrent.atomic.AtomicInteger(0)
        val begin = List(12) { Thread { if (receipts.single().beginAttempt(false)) count.incrementAndGet() } }
        begin.forEach(Thread::start)
        begin.forEach(Thread::join)
        assertEquals(1, count.get())
    }

    @Test fun fullEligibleSemanticUniquenessRejectsHiddenDuplicateAtDifferentGeometry() {
        val hidden = element(5, "SEARCH", clickable = true, resource = "fixture:id/other")
        val withHidden = window.copy(elements = window.elements + hidden)
        // Actual packed prompt omitted the fifth candidate; the pure bind is
        // legal, but the complete raw adapter's eligible check must deny.
        val semantic = checkNotNull(bind(click(Target.Semantic("Search")), withHidden))
        assertFalse(semantic.semanticUniqueAmongEligible(withHidden.elements))
        assertTrue(semantic.semanticUniqueAmongEligible(window.elements))
        val numeric = checkNotNull(bind(w = withHidden))
        assertTrue(numeric.semanticUniqueAmongEligible(withHidden.elements))
        val readOnlyDuplicate = hidden.copy(isClickable = false)
        assertTrue(semantic.semanticUniqueAmongEligible(window.elements + readOnlyDuplicate))
    }

    @Test fun receiptDirectConsumptionIsAtomicAcrossAdaptersAndDenialIsIrreversible() {
        val ticket = checkNotNull(bind())
        val receipt = checkNotNull(claim(ticket))
        assertTrue(receipt.beginAttempt(false))
        val count = java.util.concurrent.atomic.AtomicInteger(0)
        val calls = List(12) { Thread { if (receipt.consumeDirectAttempt()) count.incrementAndGet() } }
        calls.forEach(Thread::start)
        calls.forEach(Thread::join)
        assertEquals(1, count.get())
        assertFalse(receipt.consumeDirectAttempt())
        val unbegun = checkNotNull(claim(checkNotNull(bind())))
        assertFalse(unbegun.consumeDirectAttempt())
        assertTrue(unbegun.beginAttempt(false))
        assertFalse(unbegun.consumeDirectAttempt())
        assertEquals(Effect.UNCERTAIN, effect(unbegun, proof = Proof.ClickState(unbegun, ready(), ready(),
            unbegun.ticket.nodeKey, ToggleState(null, false), ToggleState(null, true))))
        val mismatch = checkNotNull(claim(checkNotNull(bind(type("fixture"))), payload = "fixture"))
        assertTrue(mismatch.beginAttempt(false, "fixture"))
        assertFalse(mismatch.consumeDirectAttempt("other"))
        assertFalse(mismatch.consumeDirectAttempt("fixture"))
    }

    @Test fun strictScrollRequiresFutureOptInExactOfferedIdAndDirectionalCapability() {
        val request = scroll()
        assertNull(bind(request))
        assertNotNull(bind(request, scrollEnabled = true))
        assertNull(bind(request.copy(direction = Direction.BACKWARD), scrollEnabled = true))
        assertNull(bind(request.copy(direction = null), scrollEnabled = true))
        assertNull(bind(request.copy(target = Target.Semantic("Results")), scrollEnabled = true))
        assertNull(bind(request, offeredIds = offered.copy(visibleIds = setOf(1, 2, 4)), scrollEnabled = true))
        assertNull(bind(request.copy(target = Target.Id(1)), scrollEnabled = true))
        val wrongRole = scroller.copy(isClickable = true)
        assertNull(bind(request, window.copy(elements = listOf(button, input, wrongRole, readOnly)), scrollEnabled = true))
    }

    @Test fun exactPayloadBoundAtClaimAndReadbackEvenWhenIdempotent() {
        val request = type("fixture query")
        assertNull(bind(request.copy(pressEnter = true)))
        val mismatch = checkNotNull(bind(request))
        assertNull(claim(mismatch, payload = "changed"))
        assertNull(claim(mismatch, payload = "fixture query"))
        val omitted = checkNotNull(bind(request))
        assertNull(claim(omitted))
        val wrongAtDispatch = checkNotNull(claim(checkNotNull(bind(request)), payload = "fixture query"))
        assertFalse(wrongAtDispatch.beginAttempt(false, "changed"))
        assertFalse(wrongAtDispatch.beginAttempt(false, "fixture query"))
        val ticket = checkNotNull(bind(request))
        val receipt = attempt(ticket, "fixture query")
        val proof = Proof.TypeReadback(receipt, ready(), ready(), ticket.nodeKey, "fixture query")
        assertEquals(Effect.VERIFIED_PROGRESS, effect(receipt, proof = proof))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = Proof.TypeReadback(receipt, ready(), ready(),
            ticket.nodeKey, "Fixture query")))
        val wrong = checkNotNull(bind())
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = Proof.TypeReadback(receipt, ready(), ready(),
            wrong.nodeKey, "fixture query")))
        assertFalse(ticket.toString().contains("fixture query"))
        assertFalse(request.toString().contains("fixture query"))
        assertFalse(proof.toString().contains("fixture query"))
    }

    @Test fun proofBoundToExactReceiptAndSnapshotsAndTargetedState() {
        val ticket = checkNotNull(bind())
        val receipt = attempt(ticket)
        val other = attempt(checkNotNull(bind()))
        val unrelated = window.copy(elements = listOf(button, input, scroller, readOnly.copy(label = "Updated clock")))
        val before = ToggleState(null, false)
        val after = ToggleState(null, true)
        val proof = Proof.ClickState(receipt, ready(), ready(), ticket.nodeKey, before, after)
        assertEquals(Effect.VERIFIED_PROGRESS, effect(receipt, proof = proof))
        assertEquals(Effect.UNCERTAIN, effect(other, proof = proof))
        assertEquals(Effect.UNCERTAIN, effect(receipt, after = unrelated, proof = proof))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = Proof.ClickState(receipt, ready(unrelated),
            ready(), ticket.nodeKey, before, after)))
        assertEquals(Effect.UNCERTAIN, effect(receipt, after = unrelated, proof = Proof.ClickState(receipt,
            ready(), ready(unrelated), ticket.nodeKey, before, before)))
        assertEquals(Effect.UNCERTAIN, effect(receipt, after = unrelated))
        val wrong = checkNotNull(bind(type()))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = Proof.ClickState(receipt, ready(), ready(),
            wrong.nodeKey, before, after)))
    }

    @Test fun checkedEvidenceRequiresOriginalExactCheckableNode() {
        val ordinary = checkNotNull(bind())
        val ordinaryReceipt = attempt(ordinary)
        val before = ToggleState(false, null)
        val after = ToggleState(true, null)
        assertEquals(Effect.UNCERTAIN, effect(ordinaryReceipt,
            proof = Proof.ClickState(ordinaryReceipt, ready(), ready(), ordinary.nodeKey, before, after)))
        val checkableWindow = window.copy(elements = listOf(button.copy(isCheckable = true), input, scroller, readOnly))
        val checkable = checkNotNull(bind(w = checkableWindow))
        val checkedReceipt = checkNotNull(claim(checkable, fresh = checkableWindow))
        assertTrue(checkedReceipt.beginAttempt(false))
        assertTrue(checkedReceipt.consumeDirectAttempt())
        val proof = Proof.ClickState(checkedReceipt, ready(checkableWindow), ready(checkableWindow),
            checkable.nodeKey, before, after)
        assertEquals(Effect.VERIFIED_PROGRESS, effect(checkedReceipt, after = checkableWindow, proof = proof))
        // Classification is repeatable evidence, not a second dispatch or terminal settlement.
        assertEquals(Effect.VERIFIED_PROGRESS, effect(checkedReceipt, after = checkableWindow, proof = proof))
        assertFalse(checkedReceipt.beginAttempt(false))
    }

    @Test fun sameAppNewWindowOnlyWhenBoundExpectedMarkerAppears() {
        val expected = ExpectedClickMarker("fixture-expected-dialog", requiresNewWindow = true)
        val ticket = checkNotNull(bind(click(marker = expected)))
        val receipt = attempt(ticket)
        val next = window.copy(windowId = 8)
        fun marker(after: IndexedPlanningWindow = next, before: Set<String> = emptySet(),
                   found: Set<String> = setOf(expected.key)) =
            Proof.ClickMarker(receipt, ready(), ready(after), before, found)
        assertEquals(Effect.VERIFIED_PROGRESS, effect(receipt, next, marker()))
        assertEquals(Effect.UNCERTAIN, effect(receipt, next))
        assertEquals(Effect.UNCERTAIN, effect(receipt, window, marker(window)))
        val otherApp = next.copy(packageName = "other.app")
        assertEquals(Effect.UNCERTAIN, effect(receipt, otherApp, marker(otherApp)))
        assertEquals(Effect.UNCERTAIN, effect(receipt, next, marker(before = setOf(expected.key))))
        assertEquals(Effect.UNCERTAIN, effect(receipt, next, marker(found = setOf("other"))))
        val unbound = attempt(checkNotNull(bind()))
        assertEquals(Effect.UNCERTAIN, effect(unbound, next,
            Proof.ClickMarker(unbound, ready(), ready(next), emptySet(), setOf(expected.key))))
    }

    @Test fun scrollScopedViewportEvidenceAndCancelledAttemptRemainUncertain() {
        val ticket = checkNotNull(bind(scroll(), scrollEnabled = true))
        val receipt = attempt(ticket)
        val before = "a".repeat(64)
        val after = "b".repeat(64)
        fun proof(a: IndexedPlanningWindow = window, d: Direction = Direction.FORWARD, newHash: String = after) =
            Proof.ScrollViewport(receipt, ready(), ready(a), ticket.nodeKey, d, before, newHash)
        assertEquals(Effect.VERIFIED_PROGRESS, effect(receipt, proof = proof()))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = proof(newHash = before)))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = proof(newHash = "not-digest")))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = proof(d = Direction.BACKWARD)))
        val next = window.copy(windowId = 8)
        assertEquals(Effect.UNCERTAIN, effect(receipt, next, proof(a = next)))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = proof(), cancelled = true))
        assertEquals(Effect.UNCERTAIN, effect(receipt, proof = proof(), status = Attempt.FAILED_OR_UNKNOWN))
    }

    @Test fun constructedTicketWithoutBindingFactorySealCannotClaim() {
        val actual = checkNotNull(bind())
        val constructed = Ticket(actual.planned, actual.kind, actual.offeredId, actual.nodeKey,
            actual.direction, null, null, null, Any())
        assertNull(claim(constructed))
        assertNotNull(claim(actual))
    }

    @Test fun duplicateIdsAndKeysAndMalformedPromptSetFailClosed() {
        assertNull(bind(w = window.copy(elements = window.elements + button)))
        assertNull(bind(w = window.copy(elements = window.elements + button.copy(index = 5))))
        assertNull(bind(offeredIds = offered.copy(clickableIds = setOf(999))))
        assertNull(bind(offeredIds = offered.copy(visibleIds = offered.visibleIds + 999)))
        assertNull(bind(w = window.copy(windowId = -1)))
        assertNull(bind(w = window.copy(orientation = 0)))
        assertNull(bind(w = window.copy(foldChildLabels = false)))
    }
}
