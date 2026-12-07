package com.silentexec.android

import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.TokenBatcher
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.ui.SmartScrollLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class V580PerformanceAndScrollTest {

    @Before
    fun setup() {
        PerformanceMetrics.reset()
        CrashDiagnosticStore.clearEvents()
    }

    @Test
    fun testA_tokenBatcherFlushesAt60msCadenceAndOnFlushNow() {
        var fakeClockMs = 1000L
        val flushes = mutableListOf<String>()
        val batcher = TokenBatcher(
            flushIntervalMs = 60L,
            nowMs = { fakeClockMs },
            onFlush = { flushes.add(it) }
        )

        // Tokens within first 40ms must stay buffered
        batcher.append("Hel")
        fakeClockMs += 20L
        batcher.append("lo ")
        fakeClockMs += 20L
        batcher.append("wor")
        assertEquals(0, flushes.size)

        // Crossing 60ms triggers flush
        fakeClockMs += 25L // +65ms total
        batcher.append("ld!")
        assertEquals(1, flushes.size)
        assertEquals("Hello world!", flushes[0])

        // Trailing tokens flushed immediately on completion/cancellation
        fakeClockMs += 10L
        batcher.append(" Done.")
        assertEquals(1, flushes.size)
        batcher.flushNow()
        assertEquals(2, flushes.size)
        assertEquals(" Done.", flushes[1])

        // Empty flushNow is a no-op
        batcher.flushNow()
        assertEquals(2, flushes.size)
    }

    @Test
    fun testB_smartScrollLatchDisengagesOnUpwardScrollAndReengagesOnJump() {
        val latch = SmartScrollLatch(initialEngaged = true)
        val thresholdPx = 240
        assertTrue(latch.isAutoScrollEngaged)

        // Near bottom (within 80dp) while streaming -> stays engaged
        latch.onScrollStateChanged(isScrollInProgress = false, isProgrammaticScroll = false, distanceFromBottomPx = 100, thresholdPx = thresholdPx)
        assertTrue(latch.isAutoScrollEngaged)

        // Programmatic token-flush scroll does not disengage latch
        latch.onScrollStateChanged(isScrollInProgress = true, isProgrammaticScroll = true, distanceFromBottomPx = 600, thresholdPx = thresholdPx)
        assertTrue(latch.isAutoScrollEngaged)

        // User drags upward beyond 80dp -> immediately disengages
        latch.onScrollStateChanged(isScrollInProgress = true, isProgrammaticScroll = false, distanceFromBottomPx = 450, thresholdPx = thresholdPx)
        assertFalse(latch.isAutoScrollEngaged)

        // Streaming continues while user stopped dragging -> stays disengaged!
        latch.onScrollStateChanged(isScrollInProgress = false, isProgrammaticScroll = false, distanceFromBottomPx = 550, thresholdPx = thresholdPx)
        assertFalse(latch.isAutoScrollEngaged)

        // User taps Jump to latest -> re-engages
        latch.onJumpToLatest()
        assertTrue(latch.isAutoScrollEngaged)
    }

    @Test
    fun testC_performanceMetricsAggregationAndDiagnosticReport() {
        PerformanceMetrics.markAppOnCreate(nowMs = 1000L)
        PerformanceMetrics.markFirstFrameDrawn(nowMs = 1280L)
        assertEquals(280L, PerformanceMetrics.appStartupMs)

        PerformanceMetrics.recordModelLoadMs(1450L, "qwen3-1.7b.gguf")
        assertEquals(1450L, PerformanceMetrics.modelLoadMs)

        PerformanceMetrics.recordFirstTokenMs(320L, "Local (llama.cpp)")
        PerformanceMetrics.recordFirstTokenMs(480L, "Local (llama.cpp)")
        assertEquals(480L, PerformanceMetrics.lastFirstTokenMs)
        assertEquals(400L, PerformanceMetrics.avgFirstTokenMs())

        PerformanceMetrics.recordAgentStep(step = 1, observeMs = 50L, inferMs = 800L, actMs = 100L, verifyMs = 150L)
        PerformanceMetrics.recordAgentStep(step = 2, observeMs = 40L, inferMs = 700L, actMs = 90L, verifyMs = 170L)
        assertEquals(1000L, PerformanceMetrics.lastAgentStep()?.totalMs ?: 0L)
        assertEquals(1050L, PerformanceMetrics.avgAgentStepMs())

        assertTrue(PerformanceMetrics.estimateKvCacheMb(4096, KvCacheQuant.Q8_0) > 0.0)
        val summary = PerformanceMetrics.formatSummary(4096, KvCacheQuant.Q8_0)
        assertTrue(summary.contains("appStartupMs: 280ms"))
        assertTrue(summary.contains("modelLoadMs: 1450ms"))
        assertTrue(summary.contains("firstTokenMs: last=480ms avg=400ms"))
        assertTrue(summary.contains("agentStepMs:"))

        val report = CrashDiagnosticStore.buildDiagnosticReport(
            context = null,
            appVersion = "5.8.0 (23)",
            activeModel = "qwen3-1.7b.gguf",
            inferenceSource = "OFFLINE"
        )
        assertTrue(report.contains("--- Performance Telemetry ---"))
        assertTrue(report.contains("appStartupMs: 280ms"))
    }
}
