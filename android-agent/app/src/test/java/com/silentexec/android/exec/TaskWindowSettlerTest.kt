package com.silentexec.android.exec

import com.silentexec.android.exec.TaskWindowSettler.EventKind
import com.silentexec.android.exec.TaskWindowSettler.Result
import com.silentexec.android.exec.TaskWindowSettler.WindowKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class TaskWindowSettlerTest {
    private val appWindow = WindowKey("com.example.target", 3, 1)
    private val otherWindow = WindowKey("com.example.other", 8, 1)

    @Test
    fun noTaskNoRouteAndOnlyOneExplicitTaskMayOwnIt() {
        val router = TaskWindowSettler { 100L }
        assertNull(router.activeStep())
        val owner = router.beginTask()!!
        assertNull(router.beginTask())
        assertNull(router.arm(TaskWindowSettler.TaskLease(), appWindow))
        val lease = router.arm(owner, appWindow)!!
        assertSame(lease, router.activeStep())
        assertTrue(router.endTask(owner))
        assertNull(router.activeStep())
        assertEquals(Result.INVALIDATED, router.inspect(lease))
        assertNotNull(router.beginTask())
    }

    @Test
    fun targetEventExtendsQuietIntervalFromDeliveryOnly() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val step = router.arm(router.beginTask()!!, appWindow)!!
        now = 300
        assertTrue(router.offer(step, appWindow, EventKind.WINDOW_CONTENT, 280))
        now = 549
        assertEquals(Result.PENDING, router.inspect(step))
        now = 550
        assertEquals(Result.SETTLED, router.inspect(step))
    }

    @Test
    fun unrelatedNoiseCannotExtendQuietWindow() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val step = router.arm(router.beginTask()!!, appWindow)!!
        now = 320
        assertFalse(router.offer(step, otherWindow, EventKind.WINDOW_CONTENT, 320))
        assertFalse(router.offer(step, appWindow.copy(windowId = 4), EventKind.WINDOW_STATE, 320))
        assertFalse(router.offer(step, appWindow.copy(orientation = 2), EventKind.WINDOW_STATE, 320))
        assertFalse(router.offer(step, appWindow, EventKind.OTHER, 320))
        now = 350
        assertEquals(Result.SETTLED, router.inspect(step))
    }

    @Test
    fun staleDuplicateOutOfOrderAndFutureEventsDoNotExtendQuietWindow() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val step = router.arm(router.beginTask()!!, appWindow)!!
        now = 200
        assertFalse(router.offer(step, appWindow, EventKind.WINDOW_STATE, 100))
        assertFalse(router.offer(step, appWindow, EventKind.WINDOW_STATE, 99))
        assertFalse(router.offer(step, appWindow, EventKind.WINDOW_STATE, 201))
        assertTrue(router.offer(step, appWindow, EventKind.WINDOW_STATE, 150))
        now = 449
        assertFalse(router.offer(step, appWindow, EventKind.WINDOW_CONTENT, 150))
        assertFalse(router.offer(step, appWindow, EventKind.WINDOW_CONTENT, 149))
        assertEquals(Result.PENDING, router.inspect(step))
        now = 450
        assertEquals(Result.SETTLED, router.inspect(step))
    }

    @Test
    fun eventStormStopsAtHardDeadlineAndQuietTieIsTimeout() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val owner = router.beginTask()!!
        val step = router.arm(owner, appWindow)!!
        for (time in 200L..1500L step 100L) {
            now = time
            assertTrue(router.offer(step, appWindow, EventKind.WINDOW_CONTENT, time))
            assertEquals(Result.PENDING, router.inspect(step))
        }
        now = 1600
        assertFalse(router.offer(step, appWindow, EventKind.WINDOW_CONTENT, now))
        assertEquals(Result.TIMED_OUT, router.inspect(step))
        val tie = router.arm(owner, appWindow, quietMs = 20, maxWaitMs = 20)!!
        now += 20
        assertEquals(Result.TIMED_OUT, router.inspect(tie))
    }

    @Test
    fun rearmAndTaskReplacementFenceDelayedCallbacksAndStaleCancellation() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val first = router.beginTask()!!
        val firstStep = router.arm(first, appWindow)!!
        now = 200
        val secondStep = router.arm(first, appWindow)!!
        assertEquals(Result.INVALIDATED, router.inspect(firstStep))
        now = 210
        assertFalse(router.offer(firstStep, appWindow, EventKind.WINDOW_STATE, 210))
        assertFalse(router.invalidate(firstStep))
        assertFalse(router.offer(secondStep, appWindow, EventKind.WINDOW_STATE, 199))
        assertTrue(router.endTask(first))
        val second = router.beginTask()!!
        val thirdStep = router.arm(second, appWindow)!!
        assertFalse(router.endTask(first))
        assertFalse(router.invalidate(secondStep))
        assertFalse(router.offer(secondStep, appWindow, EventKind.WINDOW_CONTENT, 210))
        assertEquals(Result.PENDING, router.inspect(thirdStep))
        assertTrue(router.invalidate(thirdStep))
        assertEquals(Result.INVALIDATED, router.inspect(thirdStep))
    }

    @Test
    fun clockRegressionFailsClosedWithinAndAcrossSteps() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val owner = router.beginTask()!!
        val step = router.arm(owner, appWindow)!!
        now = 110
        assertEquals(Result.PENDING, router.inspect(step))
        now = 109
        assertEquals(Result.CLOCK_INVALID, router.inspect(step))
        assertNull(router.arm(owner, appWindow))
        assertEquals(Result.INVALIDATED, router.inspect(step))
        now = 200
        assertNotNull(router.arm(owner, appWindow))
    }

    @Test
    fun stopWakesConditionWaitAndInvalidatesLease() {
        val started = CountDownLatch(1)
        val waiterResult = AtomicReference<Result>()
        val workerRef = AtomicReference<Thread>()
        val router = TaskWindowSettler {
            if (Thread.currentThread() === workerRef.get()) started.countDown()
            100L
        }
        val owner = router.beginTask()!!
        val step = router.arm(owner, appWindow)!!
        val worker = Thread { waiterResult.set(router.await(step)) }
        workerRef.set(worker)
        worker.start()
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertTrue(router.endTask(owner))
            worker.join(1000)
            assertFalse(worker.isAlive)
            assertEquals(Result.INVALIDATED, waiterResult.get())
        } finally {
            worker.interrupt()
            worker.join(2000)
        }
    }

    @Test
    fun interruptRestoresFlagAndInvalidatesOnlyCurrentStep() {
        val started = CountDownLatch(1)
        val waiterResult = AtomicReference<Result>()
        val preserved = AtomicBoolean()
        val workerRef = AtomicReference<Thread>()
        val router = TaskWindowSettler {
            if (Thread.currentThread() === workerRef.get()) started.countDown()
            100L
        }
        val owner = router.beginTask()!!
        val step = router.arm(owner, appWindow)!!
        val worker = Thread {
            waiterResult.set(router.await(step))
            preserved.set(Thread.currentThread().isInterrupted)
        }
        workerRef.set(worker)
        worker.start()
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(1000)
            assertFalse(worker.isAlive)
            assertEquals(Result.INTERRUPTED, waiterResult.get())
            assertTrue(preserved.get())
            assertEquals(Result.INVALIDATED, router.inspect(step))
            assertNotNull(router.arm(owner, appWindow))
        } finally {
            worker.interrupt()
            worker.join(2000)
        }
    }

    @Test
    fun preDispatchLivenessDoesNotConsumeQuietAndRejectsExpiredOrStaleLease() {
        var now = 100L
        val router = TaskWindowSettler { now }
        val owner = router.beginTask()!!
        val step = router.arm(owner, appWindow)!!
        now = 400
        // Quiet duration elapsed before dispatch. Liveness is an admission
        // check, not a settlement result and must not consume the lease.
        assertTrue(router.isLive(step))
        now = 401
        assertTrue(router.offer(step, appWindow, EventKind.WINDOW_CONTENT, 401))
        assertEquals(Result.PENDING, router.inspect(step))
        now = 1600
        assertFalse(router.isLive(step))
        assertEquals(Result.TIMED_OUT, router.inspect(step))
        val replacement = router.arm(owner, appWindow)!!
        assertFalse(router.isLive(step))
        assertTrue(router.isLive(replacement))
        assertTrue(router.endTask(owner))
        assertFalse(router.isLive(replacement))
    }

    @Test(timeout = 1000)
    fun ordinaryMonotonicClockCompletesConditionWaitWithoutPollingCallback() {
        val anchor = System.nanoTime()
        val router = TaskWindowSettler { (System.nanoTime() - anchor) / 1_000_000L }
        val step = router.arm(router.beginTask()!!, appWindow, quietMs = 20, maxWaitMs = 500)!!
        assertEquals(Result.SETTLED, router.await(step))
    }

    @Test(timeout = 1000)
    fun frozenInjectedClockCannotBlockWaitIndefinitely() {
        val frozenClock = AtomicLong(100L)
        val router = TaskWindowSettler { frozenClock.get() }
        val step = router.arm(router.beginTask()!!, appWindow, quietMs = 20, maxWaitMs = 60)!!
        assertEquals(Result.TIMED_OUT, router.await(step))
        assertEquals(Result.TIMED_OUT, router.inspect(step))
    }
}
