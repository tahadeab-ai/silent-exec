package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

/**
 * Deterministic microbenchmark of the existing timestamp-based IdleWaiter.
 * These virtual wait times and timestamp reads are not device latency, UI
 * observations, model calls, or end-to-end task results.
 */
class IdleWaiterReceiptCharacterizationTest {
    private data class Receipt(val receivedAt: Long, val eventAt: Long, val packageLabel: String)
    private data class Result(val settled: Boolean, val elapsedMs: Long, val timestampReads: Int, val sleeps: Int)

    private fun measure(receipts: List<Receipt>, stopAt: Long? = null): Result {
        val start = 10_000L
        var now = start
        var reads = 0
        var sleeps = 0
        val settled = IdleWaiter.awaitSettled(
            maxWaitMs = IdleWaiter.DEFAULT_MAX_WAIT_MS,
            quietWindowMs = IdleWaiter.DEFAULT_QUIET_WINDOW_MS,
            pollIntervalMs = 25L,
            isCancelled = { stopAt != null && now - start >= stopAt },
            nowMs = { now },
            lastEventTimeProvider = {
                reads++
                // The production service publishes callback receipt time only,
                // not eventTime, sequence identity, source package or window.
                receipts.lastOrNull { it.receivedAt <= now - start }
                    ?.let { start + it.receivedAt } ?: 0L
            },
            sleepFn = { duration ->
                check(duration in 1L..25L)
                sleeps++
                now += duration
            }
        )
        return Result(settled, now - start, reads, sleeps)
    }

    @Test fun delayedDuplicateAndOutOfOrderReceiptsExtendGlobalQuietWindow() {
        val one = measure(listOf(Receipt(50, 50, "owned-target")))
        val burst = listOf(
            Receipt(50, 50, "owned-target"),
            Receipt(100, 50, "owned-target"), // delayed duplicate
            Receipt(225, 25, "owned-target") // older event, later callback
        )
        val delayed = measure(burst)
        val unrelated = measure(burst.map { it.copy(packageLabel = "owned-overlay") })

        assertEquals(Result(true, 300, 13, 12), one)
        assertEquals(Result(true, 475, 20, 19), delayed)
        // Receipt-only API cannot distinguish target and overlay sequences.
        assertEquals(delayed, unrelated)
        assertEquals(175L, delayed.elapsedMs - one.elapsedMs)
        assertEquals(1_025L, IdleWaiter.DEFAULT_MAX_WAIT_MS - delayed.elapsedMs)
    }

    @Test fun stopUnderSustainedUnrelatedReceiptsIsBoundedByOnePoll() {
        val receipts = (0L..1_500L step 50L).map { Receipt(it, it, "owned-overlay") }
        val stopAt = 113L
        val stopped = measure(receipts, stopAt)
        assertEquals(Result(false, 125, 5, 5), stopped)
        assertTrue(stopped.elapsedMs - stopAt in 0L..25L)
        assertTrue(stopped.elapsedMs < IdleWaiter.DEFAULT_MAX_WAIT_MS)
    }
}
