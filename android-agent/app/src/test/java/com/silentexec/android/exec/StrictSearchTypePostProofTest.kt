package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

/** Pure one-observation boundary; no platform action or TYPE replay. */
class StrictSearchTypePostProofTest {
    private val target = "fixture.target"
    private val window = 7
    private val expected = StrictGenericWindowIdentity(target, window, 1)
    private fun lease() = StrictSearchEventLease("fixture.host", target).also {
        assertTrue(it.launchGranted())
        assertTrue(it.targetVerified())
    }
    private fun budget() = StrictGenericObservationBudget(nowNanos = { 0L })
    private fun candidate() = StrictSearchTypePostProof.Candidate(expected, "exact fixture")

    @Test fun singleProofAcceptsOnlyAfterCompleteCandidateAndFinalReviewedStamp() {
        val l = lease()
        var samples = 0
        var stamps = 0
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val result = StrictSearchTypePostProof.verify<String>(l, budget(), expected, l::isLive,
            reviewedCurrent = { stamps++; assertFalse(l.cleanTarget()); true },
            sample = {
                samples++
                assertEquals(1, stamps)
                assertFalse(l.cleanTarget())
                candidate()
            })
        assertEquals("exact fixture", result)
        assertEquals(1, samples)
        assertEquals(2, stamps)
        assertTrue(l.cleanTarget())
    }

    @Test fun completeExactCandidateButDirtyGenerationDeniesWithoutSecondObservation() {
        for ((event, pkg, id) in listOf(
            Triple(StrictSearchEventLease.Event.CONTENT, target, window),
            Triple(StrictSearchEventLease.Event.CONTENT, "other.app", window),
            Triple(StrictSearchEventLease.Event.CONTENT, null, -1),
            Triple(StrictSearchEventLease.Event.STATE, target, window),
            Triple(StrictSearchEventLease.Event.STATE, "fixture.host", window)
        )) {
            val l = lease()
            var samples = 0
            var denial: StrictSearchTypePostProof.Denial? = null
            val result = StrictSearchTypePostProof.verify<String>(l, budget(), expected, l::isLive,
                reviewedCurrent = { true }, sample = {
                    samples++
                    l.observe(event, pkg, id)
                    candidate()
                }, denied = { denial = it })
            assertNull(result)
            assertEquals(1, samples)
            assertTrue(denial == StrictSearchTypePostProof.Denial.PROOF_STALE ||
                denial == StrictSearchTypePostProof.Denial.OWNER_OR_SERVICE)
            assertFalse(l.isLive()); assertFalse(l.cleanTarget())
        }
    }

    @Test fun missingCandidateOrChangedReviewedInstallNeverAcceptsGeneration() {
        val missing = lease()
        var stamps = 0
        assertNull(StrictSearchTypePostProof.verify<String>(missing, budget(), expected, missing::isLive,
            reviewedCurrent = { stamps++; true }, sample = { null }))
        assertEquals(1, stamps)
        assertFalse(missing.isLive()); assertFalse(missing.cleanTarget())

        val changed = lease()
        var samples = 0
        stamps = 0
        var denial: StrictSearchTypePostProof.Denial? = null
        assertNull(StrictSearchTypePostProof.verify<String>(changed, budget(), expected, changed::isLive,
            reviewedCurrent = { ++stamps == 1 }, sample = { samples++; candidate() },
            denied = { denial = it }))
        assertEquals(1, samples); assertEquals(2, stamps)
        assertEquals(StrictSearchTypePostProof.Denial.REVIEW_STAMP_DENIED, denial)
        assertFalse(changed.isLive()); assertFalse(changed.cleanTarget())
    }

    @Test fun stopWrongWindowAndPostacceptDeadlineAllFailClosed() {
        val stopped = lease()
        var stop = false
        assertNull(StrictSearchTypePostProof.verify<String>(stopped, budget(), expected, { !stop && stopped.isLive() },
            reviewedCurrent = { true }, sample = { stop = true; candidate() }))
        assertFalse(stopped.cleanTarget())
        val wrong = lease()
        assertNull(StrictSearchTypePostProof.verify<String>(wrong, budget(), expected, wrong::isLive,
            reviewedCurrent = { true }, sample = { StrictSearchTypePostProof.Candidate(expected.copy(windowId = window + 1), "fixture") }))
        assertFalse(wrong.cleanTarget())
        val expired = lease()
        var sawAccepted = false
        var samples = 0
        var denial: StrictSearchTypePostProof.Denial? = null
        val result = StrictSearchTypePostProof.verify<String>(expired, StrictGenericObservationBudget(nowNanos = {
            if (expired.cleanTarget()) { sawAccepted = true; 2_500_000_000L } else 0L
        }), expected, expired::isLive, reviewedCurrent = { true }, sample = { samples++; candidate() },
            denied = { denial = it })
        assertNull(result)
        assertTrue(sawAccepted)
        assertEquals(1, samples)
        assertEquals(StrictSearchTypePostProof.Denial.TIME_BUDGET, denial)
        assertFalse(expired.isLive()); assertFalse(expired.cleanTarget())
    }
}
