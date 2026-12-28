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
    private class QuietClock {
        var now = 0L
        var slices = 0
        fun read(): Long = now
        fun sleep(ms: Long) { now += ms * 1_000_000L; slices++ }
    }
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
        val quiet = QuietClock()
        var quietStatus: StrictSearchClickPostProof.QuietDiagnostic? = null
        val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive,
            sample = { previous ->
                reads++
                if (previous == null) {
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                    assertFalse(l.cleanTarget())
                } else assertEquals("verified fixture", previous.value)
                candidate()
            }, retryCurrent = { stampChecks++; true },
            matches = { before, after -> before == after }, onRetry = { retries++ },
            quietWorker = { true }, quietNowNanos = quiet::read, quietPause = { ms ->
                quiet.sleep(ms)
                if (quiet.slices == 1) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            }, onQuiet = { quietStatus = it })
        assertEquals("verified fixture", result)
        assertEquals(2, reads); assertEquals(1, retries); assertEquals(2, stampChecks)
        assertEquals(175_000_000L, quiet.now)
        assertEquals(StrictSearchClickPostProof.QuietState.SATISFIED, quietStatus?.state)
        assertEquals(StrictSearchClickPostProof.QuietGap.AT_LEAST_150, quietStatus?.gap)
        assertEquals(StrictSearchClickPostProof.QuietChurn.ONE, quietStatus?.churn)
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
                val quiet = QuietClock()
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
                }, matches = { x, y -> x == y }, onRetry = { retries++ },
                    quietWorker = { true }, quietNowNanos = quiet::read, quietPause = quiet::sleep)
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
            val quiet = QuietClock()
            var denial: StrictSearchClickPostProof.Denial? = null
            val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = { previous ->
                reads++
                if (previous == null || !mismatch)
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                if (previous != null && mismatch)
                    StrictSearchClickPostProof.Candidate(target, window, "changed witness")
                else candidate()
            }, retryCurrent = { true }, matches = { x, y -> x == y }, onRetry = { retries++ },
                quietWorker = { true }, quietNowNanos = quiet::read, quietPause = quiet::sleep,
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
            val quiet = QuietClock()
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
                }, matches = { x, y -> x == y }, onRetry = { retries++ },
                quietWorker = { true }, quietNowNanos = quiet::read, quietPause = quiet::sleep)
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
        val quiet = checkNotNull(l.retryQuietGeneration(permitted.permit))
        val second = checkNotNull(l.beginClickPostRetry(permitted.permit, quiet))
        assertNull(l.beginClickPostRetry(permitted.permit, quiet))
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(second, target, window + 1, allowPostRetry = true))
        assertEquals(StrictSearchEventLease.PostProofResult.Denied,
            l.acceptClickPostProof(second, target, window, allowPostRetry = true))

        val other = lease()
        val otherProof = checkNotNull(other.beginTargetProof())
        other.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val otherPermit = (other.acceptClickPostProof(otherProof, target, window, allowPostRetry = true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        val otherQuiet = checkNotNull(other.retryQuietGeneration(otherPermit))
        assertNull(l.retryQuietGeneration(otherPermit))
        assertNull(l.beginClickPostRetry(otherPermit, otherQuiet))
        assertNull(other.retryQuietGeneration(otherPermit))
        assertNull(other.beginClickPostRetry(otherPermit, otherQuiet))
    }

    @Test fun leaseNeverIssuesSecondRetryEvenIfAskedWithFreshGenericProof() {
        val l = lease()
        val first = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permit = (l.acceptClickPostProof(first, target, window, true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        val quiet = checkNotNull(l.retryQuietGeneration(permit))
        val second = checkNotNull(l.beginClickPostRetry(permit, quiet))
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
        val quiet = QuietClock()
        var denial: StrictSearchClickPostProof.Denial? = null
        val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = { previous ->
            reads++
            if (previous == null) l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            candidate()
        }, retryCurrent = { ++checks == 1 },
            matches = { x, y -> compared = true; x == y },
            quietWorker = { true }, quietNowNanos = quiet::read, quietPause = quiet::sleep,
            denied = { denial = it })
        assertNull(result)
        assertTrue(compared)
        assertEquals(2, reads); assertEquals(2, checks)
        assertEquals(StrictSearchClickPostProof.Denial.RETRY_CURRENT_DENIED, denial)
        assertFalse(l.isLive()); assertFalse(l.cleanTarget())
    }

    @Test fun continuedExactTargetChurnTimesOutAt300WithoutSecondSample() {
        val l = lease()
        val quiet = QuietClock()
        var reads = 0
        var stamps = 0
        var evidence: StrictSearchClickPostProof.QuietDiagnostic? = null
        val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive,
            sample = {
                reads++
                l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                candidate()
            }, retryCurrent = { stamps++; true }, matches = { x, y -> x == y },
            quietWorker = { true }, quietNowNanos = quiet::read, quietPause = { ms ->
                quiet.sleep(ms)
                l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            }, onQuiet = { evidence = it })
        assertNull(result)
        assertEquals(1, reads); assertEquals(0, stamps)
        assertEquals(12, quiet.slices); assertEquals(300_000_000L, quiet.now)
        assertEquals(StrictSearchClickPostProof.QuietState.TIMEOUT, evidence?.state)
        assertEquals(StrictSearchClickPostProof.QuietElapsed.FROM_225_TO_300, evidence?.elapsed)
        assertEquals(StrictSearchClickPostProof.QuietGap.UNDER_150, evidence?.gap)
        assertEquals(StrictSearchClickPostProof.QuietChurn.MULTIPLE, evidence?.churn)
        assertFalse(l.isLive()); assertFalse(l.cleanTarget())
    }

    @Test fun contaminationDuringQuietWaitStopsBeforeStampOrSecondSample() {
        for ((event, pkg, id) in listOf(
            Triple(StrictSearchEventLease.Event.CONTENT, target, window + 1),
            Triple(StrictSearchEventLease.Event.CONTENT, "foreign.app", window),
            Triple(StrictSearchEventLease.Event.CONTENT, null, -1),
            Triple(StrictSearchEventLease.Event.STATE, target, window),
            Triple(StrictSearchEventLease.Event.STATE, host, window),
            Triple(StrictSearchEventLease.Event.STATE, "foreign.app", window)
        )) {
            val l = lease()
            val quiet = QuietClock()
            var reads = 0
            var stamps = 0
            var evidence: StrictSearchClickPostProof.QuietDiagnostic? = null
            assertNull(StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = {
                reads++
                l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                candidate()
            }, retryCurrent = { stamps++; true }, matches = { x, y -> x == y },
                quietWorker = { true }, quietNowNanos = quiet::read, quietPause = { ms ->
                    quiet.sleep(ms)
                    l.observe(event, pkg, id)
                    l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                }, onQuiet = { evidence = it }))
            assertEquals(1, reads); assertEquals(0, stamps); assertEquals(1, quiet.slices)
            assertTrue(evidence?.state == StrictSearchClickPostProof.QuietState.CONTAMINATED ||
                evidence?.state == StrictSearchClickPostProof.QuietState.OWNER_DENIED)
            assertFalse(l.isLive()); assertFalse(l.cleanTarget())
        }
    }

    @Test fun lateSameTargetContentDuringStampDeniesExactQuietTokenWithoutNewWait() {
        val l = lease()
        val quiet = QuietClock()
        var reads = 0
        var stamps = 0
        var evidence: StrictSearchClickPostProof.QuietDiagnostic? = null
        val result = StrictSearchClickPostProof.verify<String>(l, budget(), l::isLive, sample = {
            reads++
            l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            candidate()
        }, retryCurrent = {
            stamps++
            l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
            true
        }, matches = { x, y -> x == y }, quietWorker = { true }, quietNowNanos = quiet::read,
            quietPause = quiet::sleep, onQuiet = { evidence = it })
        assertNull(result)
        assertEquals(1, reads); assertEquals(1, stamps)
        assertEquals(6, quiet.slices); assertEquals(150_000_000L, quiet.now)
        assertEquals(StrictSearchClickPostProof.QuietState.LATE_CHANGE, evidence?.state)
        assertFalse(l.isLive()); assertFalse(l.cleanTarget())
    }

    @Test fun quietWorkerStopAndOriginalDeadlineAllDenyWithoutSecondSample() {
        for (failure in 0..2) {
            val l = lease()
            val quiet = QuietClock()
            var reads = 0
            var stamps = 0
            var stopped = false
            val deadline = StrictGenericObservationBudget(nowNanos = quiet::read)
            var evidence: StrictSearchClickPostProof.QuietDiagnostic? = null
            val result = StrictSearchClickPostProof.verify<String>(l, deadline, { !stopped && l.isLive() }, sample = {
                reads++
                if (failure == 2) quiet.now = 2_400_000_000L
                l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
                candidate()
            }, retryCurrent = { stamps++; true }, matches = { x, y -> x == y },
                quietWorker = { failure != 0 }, quietNowNanos = quiet::read, quietPause = { ms ->
                    quiet.sleep(ms)
                    if (failure == 1) stopped = true
                }, onQuiet = { evidence = it })
            assertNull(result)
            assertEquals(1, reads); assertEquals(0, stamps)
            assertEquals(when (failure) { 0 -> 0; 1 -> 1; else -> 4 }, quiet.slices)
            assertEquals(when (failure) {
                0 -> StrictSearchClickPostProof.QuietState.WORKER_DENIED
                1 -> StrictSearchClickPostProof.QuietState.OWNER_DENIED
                else -> StrictSearchClickPostProof.QuietState.DEADLINE
            }, evidence?.state)
            assertFalse(l.isLive()); assertFalse(l.cleanTarget())
        }
    }

    @Test fun oldQuietGenerationCannotBeReusedAfterExactTargetContent() {
        val l = lease()
        val first = checkNotNull(l.beginTargetProof())
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val permit = (l.acceptClickPostProof(first, target, window, true)
            as StrictSearchEventLease.PostProofResult.RetryEligible).permit
        val quiet = checkNotNull(l.retryQuietGeneration(permit))
        assertTrue(quiet === l.retryQuietGeneration(permit))
        l.observe(StrictSearchEventLease.Event.CONTENT, target, window)
        val changed = checkNotNull(l.retryQuietGeneration(permit))
        assertFalse(quiet === changed)
        assertNull(l.beginClickPostRetry(permit, quiet))
        assertNull(l.retryQuietGeneration(permit))
        assertNull(l.beginClickPostRetry(permit, changed))
    }

}
