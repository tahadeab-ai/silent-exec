package com.silentexec.android.nlp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ProcessRuntimeOwnershipTest {
    @Test fun retiringOwnerBlocksReplacementUntilWorkersAndCleanupActuallyFinish() {
        val gate = ProcessRuntimeOwnership()
        val old = checkNotNull(gate.tryAcquire())
        val first = checkNotNull(gate.tryStartWork(old))
        val second = checkNotNull(gate.tryStartWork(old))
        val dispatches = AtomicInteger(0)

        assertNull(gate.tryAcquire())
        assertTrue(gate.isActive(old))
        assertTrue(gate.beginRetirement(old) { dispatches.incrementAndGet() })
        assertFalse(gate.isActive(old))
        assertNull(gate.tryStartWork(old))
        assertFalse(gate.beginRetirement(old) { fail("Duplicate cleanup") })
        assertFalse(gate.finishRetirement(old, true))
        first.close()
        first.close()
        assertEquals(0, dispatches.get())
        assertNull(gate.tryAcquire())
        second.close()
        assertEquals(1, dispatches.get())
        assertNull(gate.tryAcquire())
        assertFalse(gate.finishRetirement(old, false))
        assertNull(gate.tryAcquire())
        assertTrue(gate.finishRetirement(old, true))

        val replacement = checkNotNull(gate.tryAcquire())
        second.close()
        assertFalse(gate.finishRetirement(old, true))
        assertFalse(gate.beginRetirement(old) { fail("Stale cleanup") })
        assertNull(gate.tryStartWork(old))
        assertTrue(gate.isActive(replacement))
        assertNull(gate.tryAcquire())
    }

    @Test fun alreadyIdleOwnerPostsExactlyOneCleanupAndCannotBeReacquiredEarly() {
        val gate = ProcessRuntimeOwnership()
        val owner = checkNotNull(gate.tryAcquire())
        val posts = AtomicInteger()
        assertFalse(gate.finishRetirement(owner, true))
        assertTrue(gate.beginRetirement(owner) { posts.incrementAndGet() })
        assertEquals(1, posts.get())
        assertNull(gate.tryAcquire())
        assertFalse(gate.beginRetirement(owner) { posts.incrementAndGet() })
        assertEquals(1, posts.get())
        assertTrue(gate.finishRetirement(owner, true))
        assertNotNull(gate.tryAcquire())
    }

    @Test fun simultaneousWorkerReturnsDispatchOnlyOneCleanupOutsideMonitor() {
        val gate = ProcessRuntimeOwnership()
        val owner = checkNotNull(gate.tryAcquire())
        val first = checkNotNull(gate.tryStartWork(owner))
        val second = checkNotNull(gate.tryStartWork(owner))
        val pool = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val dispatched = AtomicInteger()
        val allowReturn = CountDownLatch(1)
        try {
            assertTrue(gate.beginRetirement(owner) {
                dispatched.incrementAndGet()
                entered.countDown()
                check(allowReturn.await(5, TimeUnit.SECONDS))
            })
            val a = pool.submit { start.await(); first.close() }
            val b = pool.submit { start.await(); second.close() }
            start.countDown()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // If the callback held the monitor, this admission probe would hang.
            val probe = pool.submit<ProcessRuntimeOwnership.Owner?> { gate.tryAcquire() }
            assertNull(probe.get(5, TimeUnit.SECONDS))
            allowReturn.countDown()
            a.get(5, TimeUnit.SECONDS)
            b.get(5, TimeUnit.SECONDS)
            assertEquals(1, dispatched.get())
            assertTrue(gate.finishRetirement(owner, true))
            assertNotNull(gate.tryAcquire())
        } finally {
            allowReturn.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun failedCleanupSchedulingKeepsAdmissionClosed() {
        val gate = ProcessRuntimeOwnership()
        val owner = checkNotNull(gate.tryAcquire())
        try {
            gate.beginRetirement(owner) { throw IllegalStateException("Fixture rejection") }
            fail("Expected rejection")
        } catch (_: IllegalStateException) { }
        assertNull(gate.tryAcquire())
        assertFalse(gate.isActive(owner))
        assertFalse(gate.finishRetirement(owner, false))
        assertNull(gate.tryAcquire())
    }
}
