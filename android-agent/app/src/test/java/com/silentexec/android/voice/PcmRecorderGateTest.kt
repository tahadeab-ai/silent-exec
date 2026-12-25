package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PcmRecorderGateTest {
    private fun denied(gate: PcmRecorderGate, reason: PcmRecorderAdmissionFailure) {
        try {
            gate.acquire().finish(releaseConfirmed = true)
            fail("Recorder unexpectedly admitted")
        } catch (failure: PcmRecorderAdmissionException) {
            assertEquals(reason, failure.reason)
        }
    }

    @Test fun onlyOneOwnerAndStaleReleaseCannotFreeOrPoisonReplacement() {
        val gate = PcmRecorderGate()
        val first = gate.acquire()
        denied(gate, PcmRecorderAdmissionFailure.BUSY)
        first.finish(releaseConfirmed = true)
        val replacement = gate.acquire()
        first.finish(releaseConfirmed = true)
        first.finish(releaseConfirmed = false)
        denied(gate, PcmRecorderAdmissionFailure.BUSY)
        replacement.finish(releaseConfirmed = true)
        gate.acquire().finish(releaseConfirmed = true)
    }

    @Test fun uncertainConstructionOrReleaseQuarantinesUntilNewProcessGate() {
        val gate = PcmRecorderGate()
        val owner = gate.acquire()
        owner.finish(releaseConfirmed = false)
        // A later duplicate or optimistic success cannot clear quarantine.
        owner.finish(releaseConfirmed = true)
        repeat(3) { denied(gate, PcmRecorderAdmissionFailure.QUARANTINED) }
        PcmRecorderGate().acquire().finish(releaseConfirmed = true)
    }

    @Test fun simultaneousAttemptsAdmitExactlyOne() {
        val gate = PcmRecorderGate()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val winner = AtomicReference<PcmRecorderGate.Lease?>()
        try {
            val futures = (1..8).map {
                pool.submit(Callable {
                    check(start.await(3, TimeUnit.SECONDS))
                    try {
                        val lease = gate.acquire()
                        check(winner.compareAndSet(null, lease))
                        true
                    } catch (failure: PcmRecorderAdmissionException) {
                        check(failure.reason == PcmRecorderAdmissionFailure.BUSY)
                        false
                    }
                })
            }
            start.countDown()
            assertEquals(1, futures.count { it.get(3, TimeUnit.SECONDS) })
            denied(gate, PcmRecorderAdmissionFailure.BUSY)
        } finally {
            start.countDown()
            pool.shutdownNow()
            winner.get()?.finish(releaseConfirmed = true)
        }
        gate.acquire().finish(releaseConfirmed = true)
    }

    @Test fun cancellingWorkerDoesNotReleaseUntilSourceCloseActuallyReturns() {
        val gate = PcmRecorderGate()
        val closing = CountDownLatch(1)
        val permitClose = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        lateinit var capture: BoundedPcm16Capture
        capture = BoundedPcm16Capture({
            val lease = gate.acquire()
            object : Pcm16Source {
                override fun start() = Unit
                override fun read(destination: ShortArray, count: Int): Int {
                    destination[0] = 1
                    capture.requestStop()
                    return 1
                }
                override fun close() {
                    closing.countDown()
                    check(permitClose.await(3, TimeUnit.SECONDS))
                    lease.finish(releaseConfirmed = true)
                }
            }
        }, { 0L }, maxSamples = 8)
        try {
            val result = worker.submit(Callable { capture.capture() })
            assertTrue(closing.await(3, TimeUnit.SECONDS))
            capture.cancel()
            assertFalse(result.isDone)
            denied(gate, PcmRecorderAdmissionFailure.BUSY)
            permitClose.countDown()
            assertSame(PcmCaptureOutcome.Cancelled, result.get(3, TimeUnit.SECONDS))
            gate.acquire().finish(releaseConfirmed = true)
        } finally {
            permitClose.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun startFailureClosesOwnedSourceBeforeAnotherCanAcquire() {
        val gate = PcmRecorderGate()
        var closes = 0
        val result = BoundedPcm16Capture({
            val lease = gate.acquire()
            object : Pcm16Source {
                override fun start() { throw IllegalStateException("fixture start") }
                override fun read(destination: ShortArray, count: Int): Int = error("unexpected read")
                override fun close() {
                    denied(gate, PcmRecorderAdmissionFailure.BUSY)
                    closes++
                    lease.finish(releaseConfirmed = true)
                }
            }
        }, { 0L }).capture()
        assertEquals(PcmCaptureOutcome.Failed(PcmCaptureFailure.SOURCE), result)
        assertEquals(1, closes)
        gate.acquire().finish(releaseConfirmed = true)
    }
}
