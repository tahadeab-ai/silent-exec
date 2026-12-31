package com.silentexec.android.ui

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class ProductOpenPermitFenceTest {
    private fun otherThread(block: () -> Unit) {
        val job = FutureTask { block() }
        Thread(job, "product-open-fence-test").start()
        job.get(3, TimeUnit.SECONDS)
    }

    @Test fun actualFocusLossBetweenCaptureAndCasCannotAdmitLaunch() {
        val fence = ProductOpenPermitFence()
        val engine = Any(); val lock = Any(); val service = Any()
        assertTrue(fence.bind(engine, lock, service))
        synchronized(lock) {
            val old = requireNotNull(fence.captureClaim(engine, lock, service))
            // This completes despite the actual engine lock being held.
            otherThread { fence.focusChanged(false) }
            assertFalse(fence.commitClaim(engine, lock, service, old))
        }
        fence.focusChanged(true)
        assertFalse(fence.current())
        assertFalse(fence.claimedLaunch())
        synchronized(lock) { assertNull(fence.captureClaim(engine, lock, service)) }
    }

    @Test fun actualRevocationBetweenCaptureAndCasCannotAdmitLaunch() {
        val fence = ProductOpenPermitFence()
        val engine = Any(); val lock = Any(); val service = Any()
        assertTrue(fence.bind(engine, lock, service))
        synchronized(lock) {
            val old = requireNotNull(fence.captureClaim(engine, lock, service))
            otherThread { fence.revoke() }
            assertFalse(fence.commitClaim(engine, lock, service, old))
        }
        assertFalse(fence.current())
        assertFalse(fence.claimedLaunch())
    }

    @Test fun claimFirstAllowsOnlyExpectedPostclaimFocusTransferAndStillRevokes() {
        val fence = ProductOpenPermitFence()
        val engine = Any(); val lock = Any(); val service = Any()
        assertTrue(fence.bind(engine, lock, service))
        synchronized(lock) {
            val old = requireNotNull(fence.captureClaim(engine, lock, service))
            assertTrue(fence.commitClaim(engine, lock, service, old))
            assertFalse(fence.commitClaim(engine, lock, service, old))
            assertNull(fence.captureClaim(engine, lock, service))
        }
        otherThread { fence.focusChanged(false) }
        assertTrue(fence.claimedLaunch())
        assertTrue(fence.current())
        assertFalse(fence.hostFocused())
        otherThread { fence.revoke() }
        assertFalse(fence.current())
        assertTrue(fence.claimedLaunch())
    }

    @Test fun exactServiceReplacementOrDisconnectBurnsOldHostEvidence() {
        for (replacement in listOf(null, Any())) {
            val fence = ProductOpenPermitFence()
            val engine = Any(); val lock = Any(); val service = Any()
            assertTrue(fence.bind(engine, lock, service))
            synchronized(lock) {
                val old = requireNotNull(fence.captureClaim(engine, lock, service))
                assertFalse(fence.commitClaim(engine, lock, replacement, old))
                assertFalse("Old singleton may not revive the permit", fence.serviceCurrent(service))
                assertFalse(fence.commitClaim(engine, lock, service, old))
                assertNull(fence.captureClaim(engine, lock, service))
            }
            assertFalse(fence.current())
            assertFalse(fence.claimedLaunch())
        }
    }

    @Test fun foreignEngineLockAndForgedSnapshotFailWithoutClaim() {
        val fence = ProductOpenPermitFence()
        val engine = Any(); val lock = Any(); val service = Any()
        val foreignLock = Any()
        assertTrue(fence.bind(engine, lock, service))
        assertFalse(fence.bind(Any(), Any(), service))
        assertNull(fence.captureClaim(engine, lock, service))
        synchronized(foreignLock) { assertNull(fence.captureClaim(engine, foreignLock, service)) }
        synchronized(lock) {
            assertNull(fence.captureClaim(Any(), lock, service))
            assertFalse(fence.commitClaim(engine, lock, service, ProductOpenPermitFence.ClaimSnapshot(Any())))
            val exact = requireNotNull(fence.captureClaim(engine, lock, service))
            assertTrue(fence.commitClaim(engine, lock, service, exact))
        }
        fence.finish()
        assertFalse(fence.current())
    }

    @Test fun revokedOrReboundPermitCannotSettleVerified() {
        for (replaceService in listOf(false, true)) {
            val fence = ProductOpenPermitFence()
            val engine = Any(); val lock = Any(); val service = Any()
            assertTrue(fence.bind(engine, lock, service))
            synchronized(lock) {
                val exact = requireNotNull(fence.captureClaim(engine, lock, service))
                assertTrue(fence.commitClaim(engine, lock, service, exact))
                otherThread {
                    if (replaceService) assertFalse(fence.serviceCurrent(Any())) else fence.revoke()
                }
                assertFalse(fence.settleVerified(engine, lock, service))
            }
        }
    }

    @Test fun exactVerifiedSettlementCannotBeRepeatedAndCanSurviveLaterStop() {
        val fence = ProductOpenPermitFence()
        val engine = Any(); val lock = Any(); val service = Any()
        assertTrue(fence.bind(engine, lock, service))
        synchronized(lock) {
            val exact = requireNotNull(fence.captureClaim(engine, lock, service))
            assertTrue(fence.commitClaim(engine, lock, service, exact))
            assertFalse(fence.settleVerified(Any(), lock, service))
            assertTrue(fence.settleVerified(engine, lock, service))
            assertFalse(fence.settleVerified(engine, lock, service))
        }
        otherThread { fence.revoke() }
        assertFalse(fence.current())
        assertTrue(fence.claimedLaunch())
    }
}
