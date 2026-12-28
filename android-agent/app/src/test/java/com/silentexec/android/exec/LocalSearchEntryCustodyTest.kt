package com.silentexec.android.exec

import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.exec.LocalSearchEntryCustody.Outcome
import com.silentexec.android.exec.LocalSearchEntryCustody.Step
import org.junit.Assert.*
import org.junit.Test

class LocalSearchEntryCustodyTest {
    private class Store : LocalSearchEntryCustody.Store {
        var reservation = EmptyTaskSaveResult.SAVED
        var current = true
        var retirement = true
        var failAfterCallback = false
        var saves = 0
        var claims = 0
        var retires = 0
        override fun reserve(): EmptyTaskSaveResult { saves++; return reservation }
        override fun claimCurrent(claim: () -> Unit): Boolean {
            claims++
            if (!current) return false
            claim()
            return !failAfterCallback
        }
        override fun retireCurrent(): Boolean { retires++; return current && retirement }
    }

    @Test fun exactOrderAndOnlyVerifiedTypeRetiresOnceStopReadsCommittedOutcome() {
        val store = Store()
        val mission = LocalSearchEntryCustody(Any(), store, { true }, { false })
        assertNull(mission.begin())
        assertEquals(Outcome.ALREADY_USED, mission.begin())
        assertNull(mission.claim(Step.SEARCH_CLICK, true) { Any() })
        assertFalse(mission.verified(Step.LAUNCH))
        assertFalse(mission.hasGrantedLaunchClaim())
        for (step in Step.entries) {
            val receipt = Any()
            assertSame(receipt, mission.claim(step, true) { receipt })
            assertTrue(mission.hasGrantedLaunchClaim())
            assertNull(mission.claim(step, true) { error("Repeated claim") })
            assertTrue(mission.verified(step))
            assertFalse(mission.verified(step))
            assertEquals(0, store.retires)
        }
        assertEquals(Outcome.FIELD_FILLED, mission.finish())
        assertEquals(Outcome.FIELD_FILLED, mission.markCancelledOrReadCommitted())
        assertEquals(Outcome.FIELD_FILLED, mission.finish())
        assertEquals(1, store.saves)
        assertEquals(3, store.claims)
        assertEquals(1, store.retires)
    }

    @Test fun stoppedBeforeAdmissionCleansOnlyUnusedMarkerButPartialEffectsStayReviewOnly() {
        val before = Store()
        val unused = LocalSearchEntryCustody(Any(), before, { true }, { false })
        assertNull(unused.begin())
        assertNull(unused.markCancelledOrReadCommitted())
        assertNull(unused.claim(Step.LAUNCH, true) { error("No dispatch") })
        assertEquals(Outcome.NO_DISPATCH, unused.finish())
        assertEquals(1, before.retires)

        for (verifiedSteps in 0..3) {
            val store = Store()
            val mission = LocalSearchEntryCustody(Any(), store, { true }, { false })
            assertNull(mission.begin())
            for (step in Step.entries.take(verifiedSteps)) {
                assertEquals(true, mission.claim(step, true) { true })
                assertTrue(mission.verified(step))
            }
            if (verifiedSteps == 0) assertEquals(true, mission.claim(Step.LAUNCH, true) { true })
            assertNull(mission.markCancelledOrReadCommitted())
            assertFalse(mission.verified(Step.SEARCH_TYPE))
            assertEquals(Outcome.REVIEW_REQUIRED, mission.finish())
            assertEquals(0, store.retires)
        }
    }

    @Test fun lostOwnerAndSlotNeverContinueOrRetireNewerMarker() {
        val store = Store()
        var owner = true
        val mission = LocalSearchEntryCustody(Any(), store, { owner }, { false })
        assertNull(mission.begin())
        assertEquals(true, mission.claim(Step.LAUNCH, true) { true })
        assertTrue(mission.verified(Step.LAUNCH))
        owner = false
        assertTrue(mission.stopped())
        owner = true
        assertNull(mission.claim(Step.SEARCH_CLICK, true) { error("Cannot revive") })
        assertEquals(Outcome.REVIEW_REQUIRED, mission.finish())
        assertEquals(0, store.retires)

        val changed = Store()
        val other = LocalSearchEntryCustody(Any(), changed, { true }, { false })
        assertNull(other.begin())
        assertEquals(true, other.claim(Step.LAUNCH, true) { true })
        assertTrue(other.verified(Step.LAUNCH))
        changed.current = false
        assertNull(other.claim(Step.SEARCH_CLICK, true) { error("Different slot") })
        assertEquals(Outcome.REVIEW_REQUIRED, other.finish())
        assertEquals(0, changed.retires)
    }

    @Test fun unknownReservationAndCleanupNeverReportSuccessfulFill() {
        val unknown = Store().apply { reservation = EmptyTaskSaveResult.UNCERTAIN }
        val failed = LocalSearchEntryCustody(Any(), unknown, { true }, { false })
        assertEquals(Outcome.CLEANUP_UNCERTAIN, failed.begin())
        assertEquals(Outcome.ALREADY_USED, failed.begin())
        assertEquals(0, unknown.claims)
        assertEquals(0, unknown.retires)

        val store = Store().apply { retirement = false }
        val mission = LocalSearchEntryCustody(Any(), store, { true }, { false })
        assertNull(mission.begin())
        for (step in Step.entries) {
            assertEquals(true, mission.claim(step, true) { true })
            assertTrue(mission.verified(step))
        }
        assertEquals(Outcome.CLEANUP_UNCERTAIN, mission.finish())
        assertNull(mission.markCancelledOrReadCommitted())
        assertEquals(1, store.retires)
    }

    @Test fun everyCurrentStageClaimOpportunityIsConsumedEvenIfDeniedOrStoreReturnsFalse() {
        for (failure in listOf("admission", "null", "throw", "storeBefore", "storeAfter")) {
            val store = Store()
            val mission = LocalSearchEntryCustody(Any(), store, { true }, { false })
            assertNull(mission.begin())
            if (failure == "storeBefore") store.current = false
            if (failure == "storeAfter") store.failAfterCallback = true
            var callbacks = 0
            assertNull(mission.claim<Any>(Step.LAUNCH, failure != "admission") {
                callbacks++
                // A callback cannot report verified progress before the
                // actual store claim has returned success to its caller.
                assertFalse(mission.verified(Step.LAUNCH))
                when (failure) {
                    "null" -> null
                    "throw" -> error("Synthetic failure")
                    else -> Any()
                }
            })
            assertFalse(mission.verified(Step.LAUNCH))
            assertFalse(mission.hasGrantedLaunchClaim())
            store.current = true
            store.failAfterCallback = false
            assertNull(mission.claim<Any>(Step.LAUNCH, true) { error("No new claim opportunity") })
            assertNull(mission.claim<Any>(Step.SEARCH_CLICK, true) { error("No next stage") })
            assertEquals(if (failure in setOf("null", "throw", "storeAfter")) 1 else 0, callbacks)
            assertEquals(if (callbacks != 0) Outcome.REVIEW_REQUIRED else Outcome.NO_DISPATCH, mission.finish())
        }
    }

    @Test fun DirtyEventGenerationAtFinalSettlementKeepsReviewOnlyMarker() {
        val store = Store()
        val mission = LocalSearchEntryCustody(Any(), store, { true }, { false })
        assertNull(mission.begin())
        for (step in Step.entries) {
            assertEquals(true, mission.claim(step, true) { true })
            assertTrue(mission.verified(step))
        }
        assertEquals(Outcome.REVIEW_REQUIRED, mission.finish { false })
        assertEquals(0, store.retires)
        assertNull(mission.markCancelledOrReadCommitted())
    }

    @Test fun callbackOrDriverUncertaintyRetainsRedactedMarkerWithoutRetry() {
        for (throwing in listOf(false, true)) {
            val store = Store()
            val mission = LocalSearchEntryCustody(Any(), store, { true }, { false })
            assertNull(mission.begin())
            if (throwing) {
                assertNull(mission.claim<Any>(Step.LAUNCH, true) { error("Injected failure") })
            } else mission.markUncertain()
            assertEquals(Outcome.REVIEW_REQUIRED, mission.finish())
            assertEquals(0, store.retires)
            assertNull(mission.claim(Step.LAUNCH, true) { error("Terminal") })
        }
    }
}
