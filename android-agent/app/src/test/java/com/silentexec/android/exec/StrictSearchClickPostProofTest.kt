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
        val result = StrictSearchClickPostProof.verify(lease, budget(), lease::isLive, sample = {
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
            val result = StrictSearchClickPostProof.verify(lease, budget(), lease::isLive,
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
        val result = StrictSearchClickPostProof.verify(aba, budget(), aba::isLive, sample = {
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
        assertNull(StrictSearchClickPostProof.verify(revoked, budget(), revoked::isLive, sample = {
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
        assertNull(StrictSearchClickPostProof.verify(wrong, budget(), wrong::isLive,
            sample = { StrictSearchClickPostProof.Candidate("foreign.app", window, "fixture") }))
        assertFalse(wrong.cleanTarget())
        val invalidWindow = lease()
        assertNull(StrictSearchClickPostProof.verify(invalidWindow, budget(), invalidWindow::isLive,
            sample = { StrictSearchClickPostProof.Candidate(target, -1, "fixture") }))
        assertFalse(invalidWindow.cleanTarget())

        val stopped = lease()
        var stop = false
        var reads = 0
        assertNull(StrictSearchClickPostProof.verify(stopped, budget(), { !stop && stopped.isLive() },
            sample = { reads++; stop = true; candidate() }))
        assertEquals(1, reads)
        assertFalse(stopped.cleanTarget())
        assertFalse(stopped.isLive())

        val expired = lease()
        var sawAcceptance = false
        var denial: StrictSearchClickPostProof.Denial? = null
        reads = 0
        val result = StrictSearchClickPostProof.verify(expired, StrictGenericObservationBudget(nowNanos = {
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
}
