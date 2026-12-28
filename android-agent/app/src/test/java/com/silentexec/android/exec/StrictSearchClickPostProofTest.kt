package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The post-click generation spans the entire strict sample and reproof. */
class StrictSearchClickPostProofTest {
    private val host = "fixture.host"
    private val target = "fixture.target"
    private val window = 7
    private fun lease() = StrictSearchEventLease(host, target).also {
        assertTrue(it.launchGranted())
        assertTrue(it.targetVerified())
    }
    private fun budget() = StrictGenericObservationBudget(nowNanos = { 0L })
    private fun candidate() = StrictSearchClickPostProof.Candidate(target, window, "verified fixture")

    @Test fun expectedTargetContentBeforeFreshProofRequiresNoOldAcceptance() {
        val lease = lease()
        lease.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        assertFalse(lease.cleanTarget())
        var reads = 0
        val result = StrictSearchClickPostProof.verify<String>(lease, budget(), lease::isLive, sample = {
            assertFalse(lease.cleanTarget())
            reads++
            candidate()
        })
        assertEquals("verified fixture", result)
        assertEquals(1, reads)
        assertTrue(lease.cleanTarget())
        val token = checkNotNull(lease.beginTargetProof())
        assertTrue(lease.acceptTargetProof(token, target, window))
        assertFalse(lease.acceptTargetProof(token, target, window))
    }

    @Test fun anyDeliveredEventDuringWholeSampleRejectsAndNeverRetries() {
        for ((event, pkg, id) in listOf(
            Triple(StrictSearchEventLease.Event.CONTENT, target, window),
            Triple(StrictSearchEventLease.Event.CONTENT, "foreign.app", window),
            Triple(StrictSearchEventLease.Event.CONTENT, null, -1),
            Triple(StrictSearchEventLease.Event.STATE, target, window),
            Triple(StrictSearchEventLease.Event.STATE, "foreign.app", window),
            Triple(StrictSearchEventLease.Event.STATE, null, -1)
        )) {
            val lease = lease()
            var reads = 0
            var denial: StrictSearchClickPostProof.Denial? = null
            val result = StrictSearchClickPostProof.verify<String>(lease, budget(), lease::isLive,
                sample = {
                    reads++
                    lease.observe(event, pkg, id)
                    candidate()
                }, denied = { denial = it })
            assertNull(result)
            assertEquals(1, reads)
            assertTrue(denial == StrictSearchClickPostProof.Denial.PROOF_STALE ||
                denial == StrictSearchClickPostProof.Denial.OWNER_OR_SERVICE)
            assertFalse(lease.isLive())
            assertFalse(lease.cleanTarget())
        }
    }

    @Test fun targetHostTargetAbaAndExplicitRevocationCannotBeRepairedBySample() {
        val aba = lease()
        val result = StrictSearchClickPostProof.verify<String>(aba, budget(), aba::isLive, sample = {
            aba.observe(StrictSearchEventLease.Event.STATE, target, window)
            aba.observe(StrictSearchEventLease.Event.STATE, host, window)
            aba.observe(StrictSearchEventLease.Event.STATE, target, window)
            candidate()
        })
        assertNull(result)
        assertFalse(aba.isLive())
        assertFalse(aba.cleanTarget())

        val revoked = lease()
        var reads = 0
        revoked.close()
        assertNull(StrictSearchClickPostProof.verify<String>(revoked, budget(), revoked::isLive, sample = {
            reads++
            candidate()
        }))
        assertEquals(0, reads)
        assertFalse(revoked.cleanTarget())
    }

    @Test fun noSampleWrongTargetStopOrExpiredProofNeverLeavesCleanLease() {
        val incomplete = lease()
        assertNull(StrictSearchClickPostProof.verify<String>(incomplete, budget(), incomplete::isLive,
            sample = { null }))
        assertFalse(incomplete.cleanTarget())
        val wrong = lease()
        assertNull(StrictSearchClickPostProof.verify<String>(wrong, budget(), wrong::isLive,
            sample = { StrictSearchClickPostProof.Candidate("foreign.app", window, "fixture") }))
        assertFalse(wrong.cleanTarget())
        val invalidWindow = lease()
        assertNull(StrictSearchClickPostProof.verify<String>(invalidWindow, budget(), invalidWindow::isLive,
            sample = { StrictSearchClickPostProof.Candidate(target, -1, "fixture") }))
        assertFalse(invalidWindow.cleanTarget())

        val stopped = lease()
        var stop = false
        var reads = 0
        assertNull(StrictSearchClickPostProof.verify<String>(stopped, budget(), { !stop && stopped.isLive() },
            sample = { reads++; stop = true; candidate() }))
        assertEquals(1, reads)
        assertFalse(stopped.cleanTarget())
        assertFalse(stopped.isLive())

        val expired = lease()
        var sawAcceptance = false
        var denial: StrictSearchClickPostProof.Denial? = null
        reads = 0
        val result = StrictSearchClickPostProof.verify<String>(expired, StrictGenericObservationBudget(nowNanos = {
            if (expired.cleanTarget()) {
                sawAcceptance = true
                2_500_000_000L
            } else 0L
        }), expired::isLive, sample = { reads++; candidate() }, denied = { denial = it })
        assertNull(result)
        assertTrue(sawAcceptance)
        assertEquals(StrictSearchClickPostProof.Denial.TIME_BUDGET, denial)
        assertEquals(1, reads)
        assertFalse(expired.isLive())
        assertFalse(expired.cleanTarget())
    }
    @Test fun oneFreshProofOnlyForExactTargetContentAndIdenticalWitness() {
        val l = lease()
        var reads = 0
        var retries = 0
        var stampChecks = 0
        val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive,
            sample = { previous ->
                reads++
                if (previous == null) {
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    assertFalse(l.cleanTarget())
                } else assertEquals("verified fixture", previous.value)
                candidate()
            }, retryCurrent = {
                if (++stampChecks == 1) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                true
            }, matches = { before, after -> before == after }, onRetry = { retries++ })
        assertEquals("verified fixture", result)
        assertEquals(2, reads); assertEquals(1, retries); assertEquals(2, stampChecks)
        assertTrue(l.cleanTarget())
    }

    @Test fun contaminatingEventDuringFirstProofOrGapCannotQualifyRetry() {
        for ((event, pkg, id) in listOf(
            Triple(StrictSearchEventLease.Event.CONTENT, target, window + 1),
            Triple(StrictSearchEventLease.Event.CONTENT, "foreign.app", window),
            Triple(StrictSearchEventLease.Event.CONTENT, null, -1),
            Triple(StrictSearchEventLease.Event.STATE, target, window),
            Triple(StrictSearchEventLease.Event.STATE, host, window),
            Triple(StrictSearchEventLease.Event.STATE, "foreign.app", window)
        )) {
            for (duringGap in listOf(false, true)) {
                val l = lease()
                var reads = 0
                var retries = 0
                val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = {
                    reads++
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    if (!duringGap) {
                        l.observe(event, pkg, id)
                        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    }
                    candidate()
                }, retryCurrent = {
                    if (duringGap) {
                        l.observe(event, pkg, id)
                        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    }
                    true
                }, matches = { x, y -> x == y }, onRetry = { retries++ })
                assertNull(result)
                assertEquals(1, reads); assertEquals(0, retries)
                assertFalse(l.isLive()); assertFalse(l.cleanTarget())
            }
        }
    }

    @Test fun secondDirtyOrMismatchedWitnessNeverGetsThirdSample() {
        for (mismatch in listOf(false, true)) {
            val l = lease()
            var reads = 0
            var retries = 0
            var denial: StrictSearchClickPostProof.Denial? = null
            val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = { previous ->
                reads++
                if (previous == null || !mismatch)
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                if (previous != null && mismatch)
                    StrictSearchClickPostProof.Candidate(target, window, "changed witness")
                else candidate()
            }, retryCurrent = { true }, matches = { x, y -> x == y }, onRetry = { retries++ },
                denied = { denial = it })
            assertNull(result)
            assertEquals(2, reads); assertEquals(1, retries)
            assertEquals(if (mismatch) StrictSearchClickPostProof.Denial.RETRY_WITNESS_MISMATCH
                else StrictSearchClickPostProof.Denial.RETRY_PROOF_STALE, denial)
            assertFalse(l.cleanTarget())
        }
    }

    @Test fun retryStopDeadlineOrUnavailableCannotReturnCandidate() {
        for (failure in 0..2) {
            val l = lease()
            var stopped = false
            var now = 0L
            var reads = 0
            var retries = 0
            val result = StrictSearchClickPostProof.verify<String>(l, StrictGenericObservationBudget(nowNanos = { now }),
                { !stopped && l.isLive() }, sample = { previous ->
                    reads++
                    if (previous == null) {
                        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                        candidate()
                    } else null
                }, retryCurrent = {
                    when (failure) {
                        0 -> stopped = true
                        1 -> now = 2_500_000_000L
                    }
                    true
                }, matches = { x, y -> x == y }, onRetry = { retries++ })
            assertNull(result)
            assertEquals(if (failure == 2) 2 else 1, reads)
            assertEquals(if (failure == 2) 1 else 0, retries)
            assertFalse(l.cleanTarget())
        }
    }

    @Test fun typedRetryPermitPrivateIssuerOneUseAndExactSecondWindow() {
        val l = lease()
        val proof = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permitted = l.acceptClickPostProof(proof, target, window, allowPostRetry = true)
            as StrictSearchEventLease.PostProofResult.RetryEligible
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(proof, target, window, allowPostRetry = true))
        val second = checkNotNull(l.beginClickPostRetry(permitted.permit))
        assertNull(l.beginClickPostRetry(permitted.permit))
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(second, target, window + 1, allowPostRetry = true))
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(second, target, window, allowPostRetry = true))

        val other = lease()
        val otherProof = checkNotNull(other.beginTargetProof())
        other.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val otherPermit = (other.acceptClickPostProof(otherProof, target, window, allowPostRetry = true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        assertNull(l.beginClickPostRetry(otherPermit))
        assertNull(other.beginClickPostRetry(otherPermit))
    }

    @Test fun leaseNeverIssuesSecondRetryEvenIfAskedWithFreshGenericProof() {
        val l = lease()
        val first = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permit = (l.acceptClickPostProof(first, target, window, true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        val second = checkNotNull(l.beginClickPostRetry(permit))
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(second, target, window, true))
        val third = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(third, target, window, true))
        assertFalse(l.cleanTarget())
    }

    @Test fun changedReviewedStampAfterSecondFullSamplePreventsAcceptAndPublication() {
        val l = lease()
        var reads = 0
        var checks = 0
        var compared = false
        var denial: StrictSearchClickPostProof.Denial? = null
        val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = { previous ->
            reads++
            if (previous == null) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            candidate()
        }, retryCurrent = { ++checks == 1 },
            matches = { x, y -> compared = true; x == y }, denied = { denial = it })
        assertNull(result)
        assertTrue(compared)
        assertEquals(2, reads); assertEquals(2, checks)
        assertEquals(StrictSearchClickPostProof.Denial.RETRY_CURRENT_DENIED, denial)
        assertFalse(l.isLive()); assertFalse(l.cleanTarget())
    }

}
