package com.silentexec.android

import com.silentexec.android.core.PerformanceMetrics
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ActivityStartupMetricsTest {
    @Before
    fun setUp() = PerformanceMetrics.reset()

    @After
    fun tearDown() = PerformanceMetrics.reset()

    @Test
    fun recordsOnlyTheFirstActivitySampleNotProcessAgeOrRecreation() {
        PerformanceMetrics.recordFirstActivityPreDraw(125_000, 125_053)
        PerformanceMetrics.recordFirstActivityPreDraw(200_000, 200_125)
        assertEquals(53L, PerformanceMetrics.appStartupMs)
    }

    @Test
    fun rejectsInvertedTimesAndRecordsSameTickSeparatelyFromNoSample() {
        PerformanceMetrics.recordFirstActivityPreDraw(101, 100)
        assertEquals(0L, PerformanceMetrics.appStartupMs)
        PerformanceMetrics.recordFirstActivityPreDraw(200, 200)
        assertEquals(1L, PerformanceMetrics.appStartupMs)
    }
}
