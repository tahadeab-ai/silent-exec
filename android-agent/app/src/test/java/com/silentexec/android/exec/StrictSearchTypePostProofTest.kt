package com.silentexec.android.exec

import com.silentexec.android.nlp.CompactAgentTargetAdmission
import org.junit.Assert.*
import org.junit.Test

/** Pure receipt-bound TYPE postcondition; no platform action or replay. */
class StrictSearchTypePostProofTest {
    private val target = "fixture.target"
    private val window = 7
    private val expected = StrictGenericWindowIdentity(target, window, 1)
    private val literal = "exact fixture"
    private val owner = Any()
    private fun lease() = StrictSearchEventLease("fixture.host", target).also {
        assertTrue(it.launchGranted())
        assertTrue(it.targetVerified())
    }
    private fun budget() = StrictGenericObservationBudget(nowNanos = { 0L })
    private fun candidate() = StrictSearchTypePostProof.Candidate(expected, literal)
    private class FakeQuiet {
        var now = 0L
        var slices = 0
        fun read() = now
        fun pause(ms: Long) { now += ms * 1_000_000L; slices++ }
    }

    private fun receipt(kind: StrictGenericActionGate.Kind = StrictGenericActionGate.Kind.TYPE,
                        begun: Boolean = true, consumed: Boolean = true): StrictGenericActionGate.AttemptReceipt {
        val click = CompressedUiElement(1, "Button", "Fixture search", 20, 40,
            true, false, false, false, false, false, "fixture:id/button")
        val input = CompressedUiElement(2, "EditText", "Fixture query", 20, 80,
            false, true, false, false, false, false, "fixture:id/input")
        val before = StrictGenericPlanningResult.Ready(IndexedPlanningWindow(target, window, 1, listOf(click, input)))
        val payload = if (kind == StrictGenericActionGate.Kind.TYPE) literal else null
        val ticket = checkNotNull(StrictGenericActionGate.bind(before,
            CompactAgentTargetAdmission(setOf(1, 2), setOf(1), setOf(2)),
            StrictGenericActionGate.Request(kind, StrictGenericActionGate.Target.Id(if (payload != null) 2 else 1),
                typedPayload = payload)))
        val receipt = checkNotNull(StrictGenericActionGate.claim(ticket, before, payload,
            serviceConnected = true, policyAndApprovalCurrent = true, checkpointCurrent = true, cancelled = false))
        if (begun) assertTrue(receipt.beginAttempt(false, payload))
        if (consumed) assertTrue(receipt.consumeDirectAttempt(payload))
        return receipt
    }

    @Test fun currentExactCandidateUsesOneSampleAndNoQuietOrRetry() {
        val l = lease()
        var samples = 0
        var stamps = 0
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val result = StrictSearchTypePostProof.verify<String>(l, budget(), expected, owner, receipt(), l::isLive,
            reviewedCurrent = { stamps++; assertFalse(l.cleanTarget()); true },
            sample = { samples++; assertEquals(1, stamps); assertFalse(l.cleanTarget()); candidate() },
            matches = { _, _ -> error("No second witness") }, quietWorker = { error("No quiet") })
        assertEquals(literal, result)
        assertEquals(1, samples); assertEquals(2, stamps)
        assertTrue(l.cleanTarget())
    }

    @Test fun separateTypeRetrySucceedsAfterActualCompleteFirstSampleAndQuiet() {
        val l = lease()
        // Consume the independent CLICK permit first, as in the real route.
        val click = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val clickPermit = (l.acceptClickPostProof(click, target, window, true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        val clickQuiet = checkNotNull(l.retryQuietGeneration(clickPermit))
        val clickSecond = checkNotNull(l.beginClickPostRetry(clickPermit, clickQuiet))
        assertEquals(StrictSearchEventLease.PostProofResult.Accepted,
            l.acceptClickPostProof(clickSecond, target, window, false))
        val quiet = FakeQuiet()
        var reads = 0
        var stamps = 0
        var retries = 0
        var matched = false
        val result = StrictSearchTypePostProof.verify<String>(l, budget(), expected, owner, receipt(), l::isLive,
            reviewedCurrent = { stamps++; true }, sample = {
                if (++reads == 1) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                candidate()
            }, matches = { a, b -> matched = true; a == b }, quietWorker = { true },
            quietNowNanos = quiet::read, quietPause = quiet::pause, onRetry = { retries++ })
        assertEquals(literal, result)
        assertTrue(matched)
        assertEquals(2, reads); assertEquals(4, stamps); assertEquals(1, retries)
        assertEquals(150_000_000L, quiet.now); assertEquals(6, quiet.slices)
        assertTrue(l.cleanTarget())
    }

    @Test fun incompleteOrWrongIdentityCannotAuthorizeRetryEvenIfDirty() {
        for (wrong in listOf(false, true)) {
            val l = lease()
            var reads = 0
            var stamps = 0
            assertNull(StrictSearchTypePostProof.verify<String>(l, budget(), expected, owner, receipt(), l::isLive,
                reviewedCurrent = { stamps++; true }, sample = {
                    reads++
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    if (wrong) StrictSearchTypePostProof.Candidate(expected.copy(windowId = window + 1), literal)
                    else null
                }, matches = { _, _ -> error("No retry") }, quietWorker = { error("No quiet") }))
            assertEquals(1, reads); assertEquals(1, stamps)
            assertFalse(l.cleanTarget()); assertFalse(l.isLive())
        }
    }

    @Test fun mixedForeignUnknownOrStateContaminationCannotAuthorizeRetry() {
        for ((event, pkg, id) in listOf(
            Triple(StrictSearchEventLease.Event.CONTENT, target, window + 1),
            Triple(StrictSearchEventLease.Event.CONTENT, "other.app", window),
            Triple(StrictSearchEventLease.Event.CONTENT, null, -1),
            Triple(StrictSearchEventLease.Event.STATE, target, window),
            Triple(StrictSearchEventLease.Event.STATE, "fixture.host", window)
        )) {
            val l = lease()
            var samples = 0
            assertNull(StrictSearchTypePostProof.verify<String>(l, budget(), expected, owner, receipt(), l::isLive,
                reviewedCurrent = { true }, sample = {
                    samples++
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    l.observe(event, pkg, id)
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    candidate()
                }, matches = { _, _ -> error("No retry") }, quietWorker = { error("No quiet") }))
            assertEquals(1, samples); assertFalse(l.isLive()); assertFalse(l.cleanTarget())
        }
    }

    @Test fun secondDifferentWitnessOrSecondDirtyNeverGetsThirdSample() {
        for (mismatch in listOf(false, true)) {
            val l = lease()
            val quiet = FakeQuiet()
            var reads = 0
            var retries = 0
            var denial: StrictSearchTypePostProof.Denial? = null
            val result = StrictSearchTypePostProof.verify<String>(l, budget(), expected, owner, receipt(), l::isLive,
                reviewedCurrent = { true }, sample = {
                    reads++
                    if (reads == 1 || !mismatch) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    if (reads == 2 && mismatch) StrictSearchTypePostProof.Candidate(expected, "different witness")
                    else candidate()
                }, matches = { a, b -> a == b }, quietWorker = { true }, quietNowNanos = quiet::read,
                quietPause = quiet::pause, onRetry = { retries++ }, denied = { denial = it })
            assertNull(result)
            assertEquals(2, reads); assertEquals(1, retries)
            assertEquals(if (mismatch) StrictSearchTypePostProof.Denial.RETRY_WITNESS_MISMATCH
                else StrictSearchTypePostProof.Denial.RETRY_PROOF_STALE, denial)
            assertFalse(l.cleanTarget()); assertFalse(l.isLive())
        }
    }

    @Test fun lateStampOrDeliveredEventPreventsSecondProofAndFinalChangedStampDenies() {
        for (failAt in 2..4) {
            val l = lease()
            val quiet = FakeQuiet()
            var reads = 0
            var stamps = 0
            var denial: StrictSearchTypePostProof.Denial? = null
            val result = StrictSearchTypePostProof.verify<String>(l, budget(), expected, owner, receipt(), l::isLive,
                reviewedCurrent = {
                    stamps++
                    if (failAt == 3 && stamps == 3) {
                        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                        true
                    } else stamps != failAt
                }, sample = {
                    if (++reads == 1) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    candidate()
                }, matches = { a, b -> a == b }, quietWorker = { true }, quietNowNanos = quiet::read,
                quietPause = quiet::pause, denied = { denial = it })
            assertNull(result)
            assertEquals(if (failAt == 4) 2 else 1, reads)
            assertEquals(if (failAt == 3) StrictSearchTypePostProof.Denial.RETRY_PROOF_DENIED
                else StrictSearchTypePostProof.Denial.REVIEW_STAMP_DENIED, denial)
            assertFalse(l.isLive()); assertFalse(l.cleanTarget())
        }
    }

    @Test fun continuedContentChurnOrStopOrDeadlineDuringQuietCannotReadAgain() {
        for (failure in 0..2) {
            val l = lease()
            val quiet = FakeQuiet()
            var reads = 0
            var stopped = false
            var state: StrictSearchClickPostProof.QuietState? = null
            val result = StrictSearchTypePostProof.verify<String>(l,
                StrictGenericObservationBudget(nowNanos = quiet::read), expected, owner, receipt(),
                { !stopped && l.isLive() }, reviewedCurrent = { true }, sample = {
                    reads++
                    if (failure == 2) quiet.now = 2_400_000_000L
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    candidate()
                }, matches = { a, b -> a == b }, quietWorker = { true }, quietNowNanos = quiet::read,
                quietPause = { ms ->
                    quiet.pause(ms)
                    if (failure == 0) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    if (failure == 1) stopped = true
                }, onQuiet = { state = it.state })
            assertNull(result)
            assertEquals(1, reads)
            assertEquals(when (failure) {
                0 -> StrictSearchClickPostProof.QuietState.TIMEOUT
                1 -> StrictSearchClickPostProof.QuietState.OWNER_DENIED
                else -> StrictSearchClickPostProof.QuietState.DEADLINE
            }, state)
            assertFalse(l.isLive()); assertFalse(l.cleanTarget())
        }
    }

    @Test fun contextRejectsWrongOwnerReceiptKindAndUnconsumedReceipt() {
        val click = lease()
        assertNull(click.beginTypePostProof(owner, receipt(StrictGenericActionGate.Kind.CLICK), expected))
        val unused = lease()
        assertNull(unused.beginTypePostProof(owner, receipt(consumed = false), expected))
        val unbegun = lease()
        assertNull(unbegun.beginTypePostProof(owner, receipt(begun = false, consumed = false), expected))
        val wrongWindow = lease()
        assertNull(wrongWindow.beginTypePostProof(owner, receipt(), expected.copy(windowId = window + 1)))
        for (wrongOwner in listOf(false, true)) {
            val l = lease()
            val r = receipt()
            val start = checkNotNull(l.beginTypePostProof(owner, r, expected))
            l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            assertEquals(StrictSearchEventLease.TypePostResult.Denied, l.acceptTypePostProof(start.context, start.proof,
                if (wrongOwner) Any() else owner, if (wrongOwner) r else receipt(), expected, true))
            assertEquals(StrictSearchEventLease.TypePostResult.Denied,
                l.acceptTypePostProof(start.context, start.proof, owner, r, expected, true))
            assertNull(l.beginTypePostProof(owner, r, expected))
        }
    }

    @Test fun typePermitBoundToExactContextOwnerReceiptAndQuietTokenOneUse() {
        val l = lease()
        val r = receipt()
        val start = checkNotNull(l.beginTypePostProof(owner, r, expected))
        val fabricated = StrictSearchEventLease.TypePostProof(Any(), start.context, 2L, false)
        assertEquals(StrictSearchEventLease.TypePostResult.Denied,
            l.acceptTypePostProof(start.context, fabricated, owner, r, expected, true))
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permit = (l.acceptTypePostProof(start.context, start.proof, owner, r, expected, true)
            as StrictSearchEventLease.TypePostResult.RetryEligible).permit
        assertNull(l.typeRetryQuietGeneration(start.context, Any(), r, permit))
        assertNull(l.typeRetryQuietGeneration(start.context, owner, receipt(), permit))
        val fakeContext = StrictSearchEventLease.TypePostContext(Any())
        assertNull(l.typeRetryQuietGeneration(fakeContext, owner, r, permit))
        val quiet = checkNotNull(l.typeRetryQuietGeneration(start.context, owner, r, permit))
        val second = checkNotNull(l.beginTypePostRetry(start.context, owner, r, permit, quiet))
        assertNull(l.beginTypePostRetry(start.context, owner, r, permit, quiet))
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        assertEquals(StrictSearchEventLease.TypePostResult.Denied,
            l.acceptTypePostProof(start.context, second, owner, r, expected, true))
        assertNull(l.beginTypePostProof(owner, r, expected))
        assertFalse(l.cleanTarget())
    }

    @Test fun typeStaleAfterQuietOrForeignLeasePermitCannotBeReused() {
        val l = lease()
        val r = receipt()
        val start = checkNotNull(l.beginTypePostProof(owner, r, expected))
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permit = (l.acceptTypePostProof(start.context, start.proof, owner, r, expected, true)
            as StrictSearchEventLease.TypePostResult.RetryEligible).permit
        val quiet = checkNotNull(l.typeRetryQuietGeneration(start.context, owner, r, permit))
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        assertNull(l.beginTypePostRetry(start.context, owner, r, permit, quiet))
        assertNull(l.typeRetryQuietGeneration(start.context, owner, r, permit))

        val other = lease()
        val otherReceipt = receipt()
        val otherStart = checkNotNull(other.beginTypePostProof(owner, otherReceipt, expected))
        other.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val otherPermit = (other.acceptTypePostProof(otherStart.context, otherStart.proof, owner, otherReceipt,
            expected, true) as StrictSearchEventLease.TypePostResult.RetryEligible).permit
        val otherQuiet = checkNotNull(other.typeRetryQuietGeneration(otherStart.context, owner, otherReceipt, otherPermit))
        assertNull(l.typeRetryQuietGeneration(otherStart.context, owner, otherReceipt, otherPermit))
        assertNull(l.beginTypePostRetry(otherStart.context, owner, otherReceipt, otherPermit, otherQuiet))
        assertNull(other.typeRetryQuietGeneration(otherStart.context, owner, otherReceipt, otherPermit))
    }

    @Test fun postacceptDeadlineClosesExactLease() {
        val l = lease()
        var sawAccepted = false
        val result = StrictSearchTypePostProof.verify<String>(l, StrictGenericObservationBudget(nowNanos = {
            if (l.cleanTarget()) { sawAccepted = true; 2_500_000_000L } else 0L
        }), expected, owner, receipt(), l::isLive, reviewedCurrent = { true }, sample = { candidate() },
            matches = { _, _ -> error("No retry") })
        assertNull(result)
        assertTrue(sawAccepted)
        assertFalse(l.isLive()); assertFalse(l.cleanTarget())
    }
    @Test fun pendingClickPermitDeniesTypeStartAndNoGenericPhaseCanContinue() {
        val l = lease()
        val clickProof = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permit = (l.acceptClickPostProof(clickProof, target, window, true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        val quiet = checkNotNull(l.retryQuietGeneration(permit))
        // The invalid cross-phase TYPE start consumes its opportunity and
        // cannot leave a usable CLICK permit or a fresh generic proof.
        assertNull(l.beginTypePostProof(owner, receipt(), expected))
        assertNull(l.retryQuietGeneration(permit))
        assertNull(l.beginClickPostRetry(permit, quiet))
        assertNull(l.beginClickPostRetry(permit, quiet))
        assertNull(l.beginTargetProof())
        assertFalse(l.cleanTarget())
        assertFalse(l.sealVerifiedTerminal { true })
    }

    @Test fun oldGenericProofCannotBecomeAcceptedAfterTypeStartsAndTypedAcceptCanSeal() {
        val l = lease()
        val previous = checkNotNull(l.beginTargetProof())
        assertTrue(l.acceptTargetProof(previous, target, window))
        assertTrue(l.cleanTarget())
        val old = checkNotNull(l.beginTargetProof())
        val oldClick = checkNotNull(l.beginTargetProof())
        val r = receipt()
        val start = checkNotNull(l.beginTypePostProof(owner, r, expected))
        // The old accepted generation is not TYPE terminal evidence.
        assertFalse(l.cleanTarget())
        assertFalse(l.sealVerifiedTerminal { true })
        assertNull(l.beginTargetProof())
        assertFalse(l.acceptTargetProof(old, target, window))
        assertFalse(l.acceptTargetProof(old, target, window))
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(oldClick, target, window, true))
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(oldClick, target, window, true))
        assertFalse(l.sealVerifiedTerminal { true })
        assertEquals(StrictSearchEventLease.TypePostResult.Accepted,
            l.acceptTypePostProof(start.context, start.proof, owner, r, expected, false))
        assertTrue(l.cleanTarget())
        assertNull(l.beginTargetProof())
        assertTrue(l.sealVerifiedTerminal { true })
    }

    @Test fun preTypeGenericTerminalUnchangedButWrongKindTypeAttemptCannotSealOldProof() {
        val ordinary = lease()
        assertTrue(ordinary.acceptTargetProof(checkNotNull(ordinary.beginTargetProof()), target, window))
        assertTrue(ordinary.sealVerifiedTerminal { true })

        val wrongKind = lease()
        assertTrue(wrongKind.acceptTargetProof(checkNotNull(wrongKind.beginTargetProof()), target, window))
        val stale = checkNotNull(wrongKind.beginTargetProof())
        assertNull(wrongKind.beginTypePostProof(owner, receipt(StrictGenericActionGate.Kind.CLICK), expected))
        assertFalse(wrongKind.acceptTargetProof(stale, target, window))
        assertNull(wrongKind.beginTargetProof())
        assertFalse(wrongKind.cleanTarget())
        assertFalse(wrongKind.sealVerifiedTerminal { true })
    }

}
