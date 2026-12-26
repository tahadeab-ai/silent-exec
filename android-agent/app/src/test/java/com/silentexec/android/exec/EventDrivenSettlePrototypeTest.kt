package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Test-only reference contract for an event-assisted settle/resnapshot gate.
 *
 * Accessibility events carry no content and never prove a postcondition.
 * A timer covers dropped/coalesced events; Stop wakes the condition. Only
 * the fresh observation obtained afterwards can be used by an independent
 * verifier. No runtime/service/Android action is wired to this prototype.
 */
class EventDrivenSettlePrototypeTest {
    private enum class Outcome { QUIET, TIMEOUT, CANCELLED }
    private data class Decision(val outcome: Outcome? = null, val waitNanos: Long = 0)

    // elapsed offsets are monotonic nanoseconds, not wall-clock timestamps.
    private fun decide(
        elapsed: Long, latestEventOffset: Long, quietNanos: Long,
        maxNanos: Long, cancelled: Boolean
    ): Decision {
        if (cancelled) return Decision(Outcome.CANCELLED)
        val quietRemaining = quietNanos - (elapsed - latestEventOffset.coerceAtLeast(0))
        if (quietRemaining <= 0) return Decision(Outcome.QUIET)
        val remaining = maxNanos - elapsed
        if (remaining <= 0) return Decision(Outcome.TIMEOUT)
        return Decision(waitNanos = minOf(quietRemaining, remaining))
    }

    // A single-waiter reference implementation. Real integration would require
    // service-epoch ownership and separate cancellation per running mission.
    private inner class Signal(private val beforeWait: (Boolean) -> Unit = {}) {
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private var lastEvent: Long? = null
        private var cancelled = false

        fun publish() = lock.withLock {
            lastEvent = System.nanoTime()
            changed.signalAll()
        }

        fun cancel() = lock.withLock {
            cancelled = true
            changed.signalAll()
        }

        fun await(quietMs: Long, maxMs: Long): Outcome {
            val start = System.nanoTime()
            try {
                lock.lockInterruptibly()
                try {
                    while (true) {
                        val elapsed = System.nanoTime() - start
                        val latest = lastEvent?.let { it - start } ?: 0L
                        val decision = decide(elapsed, latest, TimeUnit.MILLISECONDS.toNanos(quietMs),
                            TimeUnit.MILLISECONDS.toNanos(maxMs), cancelled)
                        decision.outcome?.let { return it }
                        beforeWait(lastEvent != null) // test coordination only; never an external observer
                        changed.awaitNanos(decision.waitNanos)
                    }
                } finally {
                    lock.unlock()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return Outcome.CANCELLED
            }
        }

        fun stopped(): Boolean = lock.withLock { cancelled } || Thread.currentThread().isInterrupted
    }

    private data class Simulated(val outcome: Outcome, val elapsed: Long, val wakeups: Int)

    // Deterministic app-owned synthetic event clock, not real latency telemetry.
    // An event burst is consumed as the newest timestamp, never as evidence.
    private fun simulate(eventsMs: List<Long>, quietMs: Long = 250, maxMs: Long = 1500): Simulated {
        require(eventsMs == eventsMs.sorted())
        var elapsed = 0L
        var latest = 0L
        var index = 0
        var wakes = 0
        while (true) {
            while (index < eventsMs.size && eventsMs[index] <= elapsed) {
                latest = eventsMs[index++].coerceAtLeast(0)
            }
            // Here every offset uses the same virtual unit (milliseconds).
            val result = decide(elapsed, latest, quietMs, maxMs, false)
            result.outcome?.let { return Simulated(it, elapsed, wakes) }
            val due = elapsed + result.waitNanos
            val nextEvent = eventsMs.getOrNull(index) ?: Long.MAX_VALUE
            elapsed = minOf(due, nextEvent)
            ++wakes
        }
    }

    private data class FreshIdentity(val pkg: String, val window: Int, val rotation: Int, val target: String)
    private data class Verification(val outcome: Outcome, val matched: Boolean)

    // This equality is deliberately stronger than trusting event metadata.
    // It is illustrative only; actual integration retains all existing guards.
    private fun resnapshot(
        outcome: Outcome, stopped: () -> Boolean, expected: FreshIdentity,
        observe: () -> FreshIdentity?
    ): Verification {
        if (outcome == Outcome.CANCELLED || stopped()) return Verification(Outcome.CANCELLED, false)
        val fresh = observe()
        if (stopped()) return Verification(Outcome.CANCELLED, false)
        return Verification(outcome, fresh == expected)
    }

    @Test fun quietWithoutEventUsesOneTimerAndRetainsFallbackObservation() {
        val result = simulate(emptyList())
        assertEquals(Simulated(Outcome.QUIET, 250, 1), result)
        var snapshots = 0
        val expected = FreshIdentity("fixture", 8, 0, "search")
        assertTrue(resnapshot(result.outcome, { false }, expected) { snapshots++; expected }.matched)
        assertEquals(1, snapshots)
    }

    @Test fun burstCoalescesLatestEventWithoutTakingIntermediateSnapshots() {
        val result = simulate(listOf(20, 20, 20, 21, 200))
        assertEquals(Simulated(Outcome.QUIET, 450, 4), result)
        var snapshots = 0
        val expected = FreshIdentity("fixture", 8, 0, "search")
        assertTrue(resnapshot(result.outcome, { false }, expected) { snapshots++; expected }.matched)
        assertEquals(1, snapshots)
    }

    @Test fun continuousEventsCannotExtendHardDeadlineAndTimeoutStillRequiresFreshEvidence() {
        val result = simulate((100L..1500L step 100L).toList())
        assertEquals(Outcome.TIMEOUT, result.outcome)
        assertEquals(1500L, result.elapsed)
        val expected = FreshIdentity("fixture", 8, 0, "search")
        var snapshots = 0
        val observed = resnapshot(result.outcome, { false }, expected) { snapshots++; null }
        assertFalse(observed.matched)
        assertEquals(Outcome.TIMEOUT, observed.outcome)
        assertEquals(1, snapshots)
    }

    @Test fun eventAndQuietWindowCannotProvePackageWindowRotationOrTarget() {
        val expected = FreshIdentity("fixture", 8, 0, "search")
        for (changed in listOf(expected.copy(pkg = "unrelated"), expected.copy(window = 9),
            expected.copy(rotation = 1), expected.copy(target = "different"))) {
            assertFalse(resnapshot(Outcome.QUIET, { false }, expected) { changed }.matched)
        }
        assertFalse(resnapshot(Outcome.QUIET, { false }, expected) { null }.matched)
    }

    @Test fun earlyOrOldEventsNeverShortenInitialQuietPeriod() {
        assertEquals(Simulated(Outcome.QUIET, 250, 1), simulate(listOf(-5, 0)))
        assertEquals(Decision(waitNanos = 250), decide(0, -50, 250, 1500, false))
    }

    @Test fun publicationBetweenDecisionAndConditionWaitIsNotLost() {
        val firstWait = CountDownLatch(1)
        val rechecked = CountDownLatch(1)
        val signal = Signal { eventSeen ->
            if (eventSeen) rechecked.countDown() else firstWait.countDown()
        }
        val job = FutureTask { signal.await(quietMs = 30_000, maxMs = 60_000) }
        val worker = Thread(job, "fixture-condition-event").apply { isDaemon = true; start() }
        try {
            assertTrue(firstWait.await(2, TimeUnit.SECONDS))
            // Publication must acquire the same lock the wait releases
            // atomically; otherwise this notification can be lost.
            signal.publish()
            assertTrue(rechecked.await(2, TimeUnit.SECONDS))
            assertFalse(job.isDone)
            signal.cancel()
            assertEquals(Outcome.CANCELLED, job.get(2, TimeUnit.SECONDS))
        } finally {
            signal.cancel()
            worker.interrupt()
        }
    }

    @Test fun stopWhileWaitingWakesWithoutResnapshotOrReplay() {
        val waiting = CountDownLatch(1)
        val signal = Signal { waiting.countDown() }
        val snapshots = AtomicInteger()
        val expected = FreshIdentity("fixture", 8, 0, "search")
        val job = FutureTask {
            val outcome = signal.await(quietMs = 30_000, maxMs = 60_000)
            resnapshot(outcome, signal::stopped, expected) { snapshots.incrementAndGet(); expected }
        }
        val worker = Thread(job, "fixture-condition-stop").apply { isDaemon = true; start() }
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            signal.cancel()
            assertEquals(Verification(Outcome.CANCELLED, false), job.get(2, TimeUnit.SECONDS))
            assertEquals(0, snapshots.get())
        } finally {
            signal.cancel()
            worker.interrupt()
        }
    }

    @Test fun stopBeforeWaitOrDuringFreshReadCannotProduceMatch() {
        val signal = Signal()
        signal.cancel()
        assertEquals(Outcome.CANCELLED, signal.await(quietMs = 250, maxMs = 1500))
        val expected = FreshIdentity("fixture", 8, 0, "search")
        val duringRead = Signal()
        val result = resnapshot(Outcome.QUIET, duringRead::stopped, expected) {
            duringRead.cancel()
            expected
        }
        assertEquals(Verification(Outcome.CANCELLED, false), result)
    }

    @Test fun interruptWakesConditionAndPreservesThreadInterruptStatus() {
        val waiting = CountDownLatch(1)
        val signal = Signal { waiting.countDown() }
        val job = FutureTask {
            signal.await(quietMs = 30_000, maxMs = 60_000) to Thread.currentThread().isInterrupted
        }
        val worker = Thread(job, "fixture-condition-interrupt").apply { isDaemon = true; start() }
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            worker.interrupt()
            assertEquals(Outcome.CANCELLED to true, job.get(2, TimeUnit.SECONDS))
        } finally {
            signal.cancel()
            worker.interrupt()
        }
    }
}
