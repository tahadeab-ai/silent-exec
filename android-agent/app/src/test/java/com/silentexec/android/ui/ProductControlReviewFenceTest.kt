package com.silentexec.android.ui

import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class ProductControlReviewFenceTest {
    @Test fun actualTouchRequiresFreshBeforeAndAfterProofAndConsumesOnce() {
        val f = ProductControlReviewFence()
        assertNull(f.beginTouch(true, 100))
        assertTrue(f.recordActiveProof(100))
        val touch = requireNotNull(f.beginTouch(true, 200))
        assertFalse(f.beginRefresh(201))
        assertFalse(f.consumeVerified(touch, 202))
        assertEquals(ProductControlReviewFence.Phase.TERMINAL, f.phase())
        val ok = ProductControlReviewFence()
        assertTrue(ok.recordActiveProof(100))
        val exact = requireNotNull(ok.beginTouch(true, 200))
        assertTrue(ok.finishTouch(exact, 230))
        assertSame(exact, ok.pendingTouch())
        assertTrue(ok.recordPostTouchProof(exact, 260))
        assertTrue(ok.consumeVerified(exact, 270))
        assertFalse(ok.consumeVerified(exact, 271))
    }

    @Test fun observedMismatchBurnsReviewAndCannotReviveAfterReturn() {
        val f = ProductControlReviewFence()
        assertTrue(f.recordActiveProof(100))
        assertTrue(f.beginRefresh(350))
        // Worker saw changed target/state during the actual active review.
        f.invalidate()
        assertFalse(f.recordActiveProof(351))
        assertNull(f.beginTouch(true, 352))
        val after = ProductControlReviewFence()
        assertTrue(after.recordActiveProof(100))
        val exact = requireNotNull(after.beginTouch(true, 200))
        assertTrue(after.finishTouch(exact, 230))
        // Actual post-UP proof detects mutation even if it later returns.
        after.invalidate()
        assertFalse(after.recordPostTouchProof(exact, 260))
        assertFalse(after.consumeVerified(exact, 270))
    }

    @Test fun stalePreproofStalePostproofAndLongTouchNeverApprove() {
        val f = ProductControlReviewFence()
        assertTrue(f.recordActiveProof(100))
        assertNull(f.beginTouch(true, 601))
        assertTrue(f.beginRefresh(602))
        assertTrue(f.recordActiveProof(603))
        val exact = requireNotNull(f.beginTouch(true, 604))
        assertTrue(f.expireTouch(1605))
        assertFalse(f.finishTouch(exact, 1606))
        val g = ProductControlReviewFence()
        assertTrue(g.recordActiveProof(100))
        val t = requireNotNull(g.beginTouch(true, 200))
        assertTrue(g.finishTouch(t, 230))
        assertTrue(g.recordPostTouchProof(t, 260))
        assertFalse(g.consumeVerified(t, 761))
    }

    @Test fun foreignGestureCannotFinishOrConsumeAndNegativeRemainsNegative() {
        val f = ProductControlReviewFence()
        assertTrue(f.recordActiveProof(100))
        val t = requireNotNull(f.beginTouch(false, 200))
        val foreign = ProductControlReviewFence.Touch(true, 200)
        assertFalse(f.finishTouch(foreign, 210))
        assertFalse(f.finishTouch(t, 211))
        val g = ProductControlReviewFence()
        assertTrue(g.recordActiveProof(100))
        val negative = requireNotNull(g.beginTouch(false, 200))
        assertFalse(negative.positive)
        assertTrue(g.finishTouch(negative, 230))
        assertTrue(g.recordPostTouchProof(negative, 260))
        assertTrue(g.consumeVerified(negative, 270))
        assertFalse(g.consumeVerified(negative, 271))
    }

    @Test fun exactCustodyOrphanIsTerminalEvenAfterReplacementAndForeignClear() {
        val gate = ProductOverlayCustody()
        val owner = Any()
        assertTrue(gate.reserve(owner))
        assertTrue(gate.blocked())
        assertFalse(gate.reserve(Any()))
        assertFalse(gate.releaseVerified(Any()))
        assertFalse(gate.markUncertain(Any()))
        assertTrue(gate.markUncertain(owner))
        assertTrue(gate.orphaned())
        assertFalse(gate.releaseVerified(owner))
        assertFalse(gate.reserve(Any()))
        assertTrue(gate.blocked())
        val clean = ProductOverlayCustody()
        assertTrue(clean.reserve(owner))
        assertTrue(clean.releaseVerified(owner))
        assertFalse(clean.blocked())
        val next = Any()
        assertTrue(clean.reserve(next))
        assertFalse(clean.releaseVerified(owner))
        assertTrue(clean.releaseVerified(next))
    }

    @Test fun actualRetainedWorkAdmissionsSeeProcessOwnedReviewUntilExactRemoval() {
        val token = Any()
        assertTrue(ProductOverlayAdmissionFence.reserve(token))
        val work = AgentModelWork()
        val chat = AgentModelWork()
        val job = Job()
        try {
            assertTrue(work.blocksDiagnostic(false))
            assertTrue(work.blocksRuntimeMutation(false, false, chat))
            assertTrue(work.blocksRuntimeMutationForChooserRead(Any(), null, false, false, chat))
            assertFalse(work.track(job))
            assertNull(work.trackChooserRead(Any(), job))
            assertFalse(work.hasOutstandingWork())
        } finally {
            job.cancel()
            assertTrue(ProductOverlayAdmissionFence.releaseVerified(token))
        }
        assertFalse(work.blocksDiagnostic(false))
        val next = Job()
        try { assertTrue(work.track(next)) } finally { next.cancel() }
    }
}
