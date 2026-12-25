package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Test

class BoundedPcm16CaptureTest {
    private class FakeSource(
        val onStart: () -> Unit = {},
        val onRead: (ShortArray, Int) -> Int,
        val onClose: () -> Unit = {}
    ) : Pcm16Source {
        var starts = 0
        var reads = 0
        var closes = 0
        override fun start() { starts++; onStart() }
        override fun read(destination: ShortArray, count: Int): Int {
            reads++
            return onRead(destination, count)
        }
        override fun close() { closes++; onClose() }
    }

    @Test fun partialReadsAndStopKeepOnlyRecordedSamples() {
        lateinit var capture: BoundedPcm16Capture
        var read = 0
        val source = FakeSource(onRead = { out, _ ->
            if (++read == 1) {
                out[0] = 11; out[1] = -22; 2
            } else {
                out[0] = 33
                capture.requestStop()
                1
            }
        })
        capture = BoundedPcm16Capture({ source }, { 0L }, maxSamples = 8)
        val outcome = capture.capture() as PcmCaptureOutcome.Completed
        assertArrayEquals(shortArrayOf(11, -22, 33), outcome.samples)
        assertEquals(PcmCaptureEnd.STOPPED, outcome.end)
        assertEquals(1, source.starts)
        assertEquals(1, source.closes)
        outcome.wipe()
        assertArrayEquals(shortArrayOf(0, 0, 0), outcome.samples)
        try { capture.capture(); fail("capture reused") } catch (_: IllegalStateException) { }
    }

    @Test fun exactBufferCapNeverRequestsExcessSamples() {
        val requests = mutableListOf<Int>()
        val source = FakeSource(onRead = { out, count ->
            requests += count
            out[0] = 7
            1
        })
        val outcome = BoundedPcm16Capture({ source }, { 0L }, maxSamples = 3).capture()
            as PcmCaptureOutcome.Completed
        assertArrayEquals(shortArrayOf(7, 7, 7), outcome.samples)
        assertEquals(PcmCaptureEnd.BUFFER_LIMIT, outcome.end)
        assertEquals(listOf(3, 2, 1), requests)
        assertEquals(1, source.closes)
        outcome.wipe()
    }

    @Test fun elapsedDeadlineBoundsZeroReadsWithoutSpinning() {
        var time = 0L
        var waits = 0
        val source = FakeSource(onRead = { _, _ -> 0 })
        val outcome = BoundedPcm16Capture(
            { source }, { time }, { waits++; time += 10 }, maxSamples = 8, maxMillis = 30L
        ).capture()
        assertSame(PcmCaptureOutcome.Empty, outcome)
        assertEquals(3, waits)
        assertEquals(3, source.reads)
        assertEquals(1, source.closes)
    }

    @Test fun deadlineReturnsExplicitlyBoundedPartialAudio() {
        var time = 0L
        val source = FakeSource(onRead = { out, _ -> out[0] = 9; time += 20; 1 })
        val outcome = BoundedPcm16Capture(
            { source }, { time }, maxSamples = 8, maxMillis = 20L
        ).capture() as PcmCaptureOutcome.Completed
        assertArrayEquals(shortArrayOf(9), outcome.samples)
        assertEquals(PcmCaptureEnd.TIME_LIMIT, outcome.end)
        outcome.wipe()
    }

    @Test fun cancelBeforeCaptureNeverOpensSource() {
        var opens = 0
        val capture = BoundedPcm16Capture({ opens++; error("unexpected open") }, { 0L })
        capture.cancel()
        assertSame(PcmCaptureOutcome.Cancelled, capture.capture())
        assertEquals(0, opens)
    }

    @Test fun cancellationDuringReadDiscardsAllAudio() {
        lateinit var capture: BoundedPcm16Capture
        var read = 0
        val source = FakeSource(onRead = { out, _ ->
            out[0] = 123
            if (++read == 2) capture.cancel()
            1
        })
        capture = BoundedPcm16Capture({ source }, { 0L }, maxSamples = 8)
        assertSame(PcmCaptureOutcome.Cancelled, capture.capture())
        assertEquals(1, source.closes)
    }

    @Test fun cancellationDuringCloseWinsOverEarlierStop() {
        lateinit var capture: BoundedPcm16Capture
        val source = FakeSource(
            onRead = { out, _ -> out[0] = 1; capture.requestStop(); 1 },
            onClose = { capture.cancel() }
        )
        capture = BoundedPcm16Capture({ source }, { 0L }, maxSamples = 8)
        assertSame(PcmCaptureOutcome.Cancelled, capture.capture())
        assertEquals(1, source.closes)
    }

    @Test fun negativeOrOversizeReadDiscardsPartialAndCloses() {
        for (bad in listOf(-3, 9)) {
            var read = 0
            val source = FakeSource(onRead = { out, _ ->
                if (++read == 1) { out[0] = 5; 1 } else bad
            })
            val outcome = BoundedPcm16Capture({ source }, { 0L }, maxSamples = 8).capture()
            assertEquals(PcmCaptureOutcome.Failed(PcmCaptureFailure.READ), outcome)
            assertEquals(1, source.closes)
        }
    }

    @Test fun startAndCloseFailuresFailClosed() {
        val startFailed = FakeSource(
            onStart = { throw IllegalStateException("fixture") },
            onRead = { _, _ -> error("unexpected read") }
        )
        assertEquals(PcmCaptureOutcome.Failed(PcmCaptureFailure.SOURCE),
            BoundedPcm16Capture({ startFailed }, { 0L }).capture())
        assertEquals(1, startFailed.closes)

        val cleanupFailed = FakeSource(
            onRead = { out, _ -> out[0] = 1; 1 },
            onClose = { throw IllegalStateException("fixture") }
        )
        assertEquals(PcmCaptureOutcome.Failed(PcmCaptureFailure.CLEANUP),
            BoundedPcm16Capture({ cleanupFailed }, { 0L }, maxSamples = 1).capture())
        assertEquals(1, cleanupFailed.closes)
    }

    @Test fun unexpectedFatalReadStillClosesAndWipesScratch() {
        var observedScratch: ShortArray? = null
        val source = FakeSource(onRead = { out, _ ->
            observedScratch = out
            out[0] = 123
            throw AssertionError("fixture fatal read")
        })
        val failure = try {
            BoundedPcm16Capture({ source }, { 0L }, maxSamples = 8).capture()
            null
        } catch (failure: AssertionError) {
            failure
        }
        assertEquals("fixture fatal read", failure?.message)
        assertEquals(1, source.closes)
        assertTrue(checkNotNull(observedScratch).all { it == 0.toShort() })
    }
}
