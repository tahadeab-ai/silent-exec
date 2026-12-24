package com.silentexec.android.exec

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class AgentInferenceWorkerDrainTest {
    @Test fun futureCancellationDoesNotReleaseOwnerBeforeWorkerReturns() {
        val worker = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drainEntered = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val workerInterrupted = AtomicBoolean(false)
        val waiterInterruptRestored = AtomicBoolean(false)
        val future = worker.submit {
            entered.countDown()
            try {
                check(release.await(10, TimeUnit.SECONDS))
            } catch (_: InterruptedException) {
                workerInterrupted.set(true)
            }
        }
        val owner = Thread {
            Thread.currentThread().interrupt()
            drainEntered.countDown()
            drainAgentInferenceWorker(worker)
            waiterInterruptRestored.set(Thread.currentThread().isInterrupted)
            drained.countDown()
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(future.cancel(false))
            assertTrue(future.isDone) // Actual work is still blocked on release.
            owner.start()
            assertTrue(drainEntered.await(5, TimeUnit.SECONDS))
            assertFalse(drained.await(100, TimeUnit.MILLISECONDS))
            assertFalse(worker.isTerminated)
            assertFalse(workerInterrupted.get())
            release.countDown()
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            assertTrue(worker.isTerminated)
            assertTrue(waiterInterruptRestored.get())
            assertFalse(workerInterrupted.get())
        } finally {
            release.countDown()
            owner.join(5000)
            worker.shutdownNow()
        }
    }

    @Test fun idleWorkerTerminatesWithoutWaitingForNonexistentWork() {
        val worker = Executors.newSingleThreadExecutor()
        drainAgentInferenceWorker(worker)
        assertTrue(worker.isTerminated)
        assertFalse(Thread.currentThread().isInterrupted)
    }
}
