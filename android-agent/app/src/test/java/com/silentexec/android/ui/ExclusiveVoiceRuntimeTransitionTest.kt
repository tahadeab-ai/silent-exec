package com.silentexec.android.ui

import com.silentexec.android.nlp.ExclusiveVoicePreparation
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import com.silentexec.android.nlp.ProcessRuntimeOwnership
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Deterministic owner/worker tests, not native-context release evidence. */
class ExclusiveVoiceRuntimeTransitionTest {
    private fun owner(gate: ProcessRuntimeOwnership) = SessionRuntimeOwner(gate, Executor { it.run() }).also {
        check(it.tryAcquire())
    }

    @Test fun ordinarySemanticsPreservedAndExclusiveRequiresTrueIdle() {
        val gate = ProcessRuntimeOwnership()
        val owner = owner(gate)
        val ordinary = AgentModelWork(owner::reserve, owner::isExclusiveBusy)
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        assertTrue(ordinary.track(first))
        assertTrue(ordinary.track(second))
        assertNull(owner.reserveExclusive())
        first.cancel()
        assertNull(owner.reserveExclusive()) // the other worker is still alive
        second.complete(Unit)
        val exclusive = checkNotNull(owner.reserveExclusive())
        assertTrue(exclusive.isActive())
        assertTrue(owner.isActive())
        assertTrue(ordinary.blocksDiagnostic(false))
        assertTrue(ordinary.blocksRuntimeMutation(false, false, AgentModelWork()))
        assertFalse(ordinary.track(CompletableDeferred<Unit>()))
        assertNull(owner.reserve())
        assertNull(owner.reserveExclusive())
        exclusive.finish(cleanupSucceeded = true)
        assertFalse(ordinary.blocksDiagnostic(false))
        val after = CompletableDeferred<Unit>()
        assertTrue(ordinary.track(after))
        after.complete(Unit)
        assertFalse(ordinary.hasOutstandingWork())
    }

    @Test fun cancellationBeforeStartReleasesWithoutResidentOrVoiceCalls() {
        val gate = ProcessRuntimeOwnership()
        val owner = owner(gate)
        var releases = 0
        var finished = 0
        val transition = ExclusiveVoiceRuntimeTransition(
            checkNotNull(owner.reserveExclusive()),
            { releases++; Result.success(Unit) },
            { finished++ }
        )
        transition.cancel()
        assertEquals(ExclusiveVoicePreparation.CANCELLED, transition.prepareOnWorker())
        assertFalse(transition.canLoadOnCurrentWorker())
        assertFalse(transition.finishAfterVoiceCleanup(true))
        assertEquals(0, releases)
        assertEquals(1, finished)
        val replacement = checkNotNull(owner.reserveExclusive())
        transition.cancel() // stale transition cannot release replacement
        assertTrue(replacement.isActive())
        assertNull(owner.reserve())
        replacement.finish(true)
        checkNotNull(owner.reserve()).close()
    }

    @Test fun cancellationDuringReleaseDoesNotOpenAdmissionUntilWorkerReturns() {
        val gate = ProcessRuntimeOwnership()
        val owner = owner(gate)
        val entered = CountDownLatch(1)
        val allowRelease = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val finished = AtomicInteger()
        val transition = ExclusiveVoiceRuntimeTransition(
            checkNotNull(owner.reserveExclusive()),
            {
                entered.countDown()
                check(allowRelease.await(5, TimeUnit.SECONDS))
                Result.success(Unit)
            },
            { finished.incrementAndGet() }
        )
        try {
            val result = worker.submit(Callable { transition.prepareOnWorker() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            transition.cancel()
            assertTrue(transition.isCancelled())
            assertFalse(result.isDone)
            assertNull(owner.reserve())
            assertNull(owner.reserveExclusive())
            assertEquals(0, finished.get())
            allowRelease.countDown()
            assertEquals(ExclusiveVoicePreparation.CANCELLED, result.get(5, TimeUnit.SECONDS))
            assertEquals(1, finished.get())
            checkNotNull(owner.reserve()).close()
        } finally {
            allowRelease.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun readyPermitRequiresSameWorkerAndCancellationStillWaitsCleanup() {
        val gate = ProcessRuntimeOwnership()
        val owner = owner(gate)
        val ready = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val releases = AtomicInteger()
        val transition = ExclusiveVoiceRuntimeTransition(
            checkNotNull(owner.reserveExclusive()),
            { releases.incrementAndGet(); Result.success(Unit) }
        )
        try {
            val result = worker.submit(Callable {
                assertEquals(ExclusiveVoicePreparation.READY, transition.prepareOnWorker())
                assertEquals(1, releases.get())
                assertTrue(transition.canLoadOnCurrentWorker())
                ready.countDown()
                check(allowClose.await(5, TimeUnit.SECONDS))
                assertFalse(transition.canLoadOnCurrentWorker())
                // Fixture attestation: no actual native voice resource opened.
                transition.finishAfterVoiceCleanup(true)
            })
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertFalse(transition.canLoadOnCurrentWorker())
            assertFalse(transition.finishAfterVoiceCleanup(true)) // wrong thread
            transition.cancel()
            assertNull(owner.reserve())
            assertNull(owner.reserveExclusive())
            allowClose.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS))
            checkNotNull(owner.reserve()).close()
            assertFalse(transition.finishAfterVoiceCleanup(false))
        } finally {
            allowClose.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun failedResidentReleaseQuarantinesOwnerEvenAfterRetirementCleanup() {
        val gate = ProcessRuntimeOwnership()
        val owner = owner(gate)
        val transition = ExclusiveVoiceRuntimeTransition(
            checkNotNull(owner.reserveExclusive()),
            { Result.failure(IllegalStateException("fixture failed release")) }
        )
        assertEquals(ExclusiveVoicePreparation.RELEASE_FAILED, transition.prepareOnWorker())
        assertFalse(transition.canLoadOnCurrentWorker())
        assertFalse(owner.isActive())
        assertTrue(owner.isExclusiveBusy())
        assertNull(owner.reserve())
        assertNull(owner.reserveExclusive())
        var completed: Result<Unit>? = null
        assertTrue(owner.retire(
            { transition.cancel() }, { Result.success(Unit) },
            { completed = it }
        ))
        assertTrue(checkNotNull(completed).isFailure)
        assertNull(gate.tryAcquire())
    }

    @Test fun uncertainVoiceCleanupAlsoQuarantinesAndStaleReleaseCannotClearIt() {
        val gate = ProcessRuntimeOwnership()
        val owner = owner(gate)
        val transition = ExclusiveVoiceRuntimeTransition(
            checkNotNull(owner.reserveExclusive()),
            { Result.success(Unit) }
        )
        assertEquals(ExclusiveVoicePreparation.READY, transition.prepareOnWorker())
        assertTrue(transition.finishAfterVoiceCleanup(false))
        assertFalse(owner.isActive())
        assertFalse(transition.finishAfterVoiceCleanup(true))
        assertNull(owner.reserve())
        assertNull(owner.reserveExclusive())
        var completed: Result<Unit>? = null
        assertTrue(owner.retire({ }, { Result.success(Unit) }, { completed = it }))
        assertTrue(checkNotNull(completed).isFailure)
        assertNull(gate.tryAcquire())
    }

    @Test fun retirementHoldOutlivesExclusiveWorkerReturnDuringCancellation() {
        val gate = ProcessRuntimeOwnership()
        val scheduled = mutableListOf<Runnable>()
        val owner = SessionRuntimeOwner(gate, Executor { synchronized(scheduled) { scheduled.add(it) } })
        val next = SessionRuntimeOwner(gate, Executor { it.run() })
        assertTrue(owner.tryAcquire())
        val ready = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val transition = ExclusiveVoiceRuntimeTransition(
            checkNotNull(owner.reserveExclusive()),
            { Result.success(Unit) }
        )
        try {
            val result = worker.submit(Callable {
                assertEquals(ExclusiveVoicePreparation.READY, transition.prepareOnWorker())
                ready.countDown()
                check(allowFinish.await(5, TimeUnit.SECONDS))
                assertTrue(transition.isCancelled())
                assertFalse(transition.canLoadOnCurrentWorker())
                transition.finishAfterVoiceCleanup(true)
            })
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            var cleanup = 0
            assertTrue(owner.retire(
                cancelOwnedWork = {
                    transition.cancel()
                    assertNull(owner.reserve())
                    assertFalse(next.tryAcquire())
                    allowFinish.countDown()
                    assertTrue(result.get(5, TimeUnit.SECONDS))
                    // Exclusive worker returned DURING cancellation, but the
                    // lifecycle hold still prevents cleanup dispatch.
                    assertTrue(synchronized(scheduled) { scheduled.isEmpty() })
                },
                closeOwnedRuntimes = { cleanup++; Result.success(Unit) }
            ))
            assertEquals(1, synchronized(scheduled) { scheduled.size })
            assertFalse(next.tryAcquire())
            synchronized(scheduled) { scheduled.single() }.run()
            assertEquals(1, cleanup)
            assertTrue(next.tryAcquire())
            assertFalse(transition.finishAfterVoiceCleanup(false))
        } finally {
            allowFinish.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun simultaneousSharedAndExclusiveAdmissionCannotOverlap() {
        val gate = ProcessRuntimeOwnership()
        val owner = checkNotNull(gate.tryAcquire())
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(16) {
                val start = CountDownLatch(1)
                val shared = pool.submit(Callable { start.await(); gate.tryStartWork(owner) })
                val exclusive = pool.submit(Callable { start.await(); gate.tryStartExclusiveWork(owner) })
                start.countDown()
                val first = shared.get(5, TimeUnit.SECONDS)
                val second = exclusive.get(5, TimeUnit.SECONDS)
                assertTrue((first == null) != (second == null))
                first?.close()
                second?.finish(cleanupSucceeded = true)
            }
        } finally {
            pool.shutdownNow()
        }
        val old = checkNotNull(gate.tryStartExclusiveWork(owner))
        old.finish(true)
        val replacement = checkNotNull(gate.tryStartExclusiveWork(owner))
        old.finish(false) // duplicate/stale finish must not poison the new token
        assertTrue(replacement.isActive())
        assertNull(gate.tryStartWork(owner))
        replacement.finish(true)
        checkNotNull(gate.tryStartWork(owner)).close()
    }
}
