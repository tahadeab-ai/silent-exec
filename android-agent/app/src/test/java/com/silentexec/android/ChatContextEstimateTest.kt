package com.silentexec.android

import com.silentexec.android.ui.components.chatContextEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatContextEstimateTest {
    @Test fun offlineBeforeRuntimeReportDoesNotInventAnActive4096Context() {
        val estimate = chatContextEstimate(129, 131072, 0, 262144, isOffline = true)
        assertEquals(129, estimate.transcriptTokens)
        assertEquals(131072, estimate.requestedTokens)
        assertNull(estimate.reportedLocalTokens)
        assertNull(estimate.reportedModelMaxTokens)
        assertNull(estimate.estimateRatio)
    }

    @Test fun offlineSeparatesReportedLocalCapacityFromRequestedAndModelMaximum() {
        val estimate = chatContextEstimate(512, 131072, 4096, 262144, isOffline = true)
        assertEquals(131072, estimate.requestedTokens)
        assertEquals(4096, estimate.reportedLocalTokens)
        assertEquals(262144, estimate.reportedModelMaxTokens)
        assertEquals(0.125f, estimate.estimateRatio!!, 0.0001f)
    }

    @Test fun cloudDoesNotReuseLastLocalCapacityOrModelMaximum() {
        val estimate = chatContextEstimate(512, 8192, 4096, 262144, isOffline = false)
        assertEquals(8192, estimate.requestedTokens)
        assertNull(estimate.reportedLocalTokens)
        assertNull(estimate.reportedModelMaxTokens)
        assertEquals(0.0625f, estimate.estimateRatio!!, 0.0001f)
    }

    @Test fun estimatesStayBoundedWithoutClaimingOverflowOrUnknownCapacity() {
        val saturated = chatContextEstimate(Int.MAX_VALUE, 4096, 1024, 1024, isOffline = true)
        assertEquals(1f, saturated.estimateRatio!!, 0.0001f)
        assertNull(saturated.reportedModelMaxTokens)
        val unknown = chatContextEstimate(-1, 0, -1, -1, isOffline = true)
        assertEquals(0, unknown.transcriptTokens)
        assertNull(unknown.requestedTokens)
        assertNull(unknown.estimateRatio)
    }
}
