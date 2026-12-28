package com.silentexec.android

import com.silentexec.android.nlp.GgufLoadContextPlan
import com.silentexec.android.nlp.selectGgufLoadContextPlan
import com.silentexec.android.nlp.loadedGgufContextResult
import com.silentexec.android.nlp.selectGgufContextForBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GgufContextBudgetTest {
    private fun estimate(tokens: Int): Long = tokens.toLong() / 8

    @Test
    fun preservesNonPresetRequestWhenItFits() {
        assertEquals(1500, selectGgufContextForBudget(1500, 187, ::estimate))
    }

    @Test
    fun neverEnlargesASmallRequestWhenItDoesNotFit() {
        assertNull(selectGgufContextForBudget(1500, 150, ::estimate))
        assertNull(selectGgufContextForBudget(1024, 64, ::estimate))
    }

    @Test
    fun doesNotAutomaticallyChooseBelowExistingChatBudgetFloor() {
        assertNull(selectGgufContextForBudget(4096, 255, ::estimate))
        assertEquals(2048, selectGgufContextForBudget(4096, 256, ::estimate))
    }

    @Test
    fun preservesNonPresetChatContextOrChoosesTheNextSupportedLowerContext() {
        assertEquals(6144, selectGgufContextForBudget(6144, 768, ::estimate))
        assertEquals(4096, selectGgufContextForBudget(6144, 767, ::estimate))
        assertEquals(2048, selectGgufContextForBudget(6144, 511, ::estimate))
        assertNull(selectGgufContextForBudget(6144, 255, ::estimate))
    }

    @Test
    fun reportsObservedNativeFallbackInsteadOfPreparedContext() {
        val (effective, warning) = loadedGgufContextResult(6144, 2048, null)
        assertEquals(2048, effective)
        assertEquals("The GGUF runtime is using 2048 tokens (prepared for 6144).", warning)
    }

    @Test
    fun keepsBudgetWarningWhenNativeContextMatchesPlan() {
        assertEquals(4096 to "RAM guard.", loadedGgufContextResult(4096, 4096, "RAM guard."))
        assertEquals(4096 to null, loadedGgufContextResult(4096, 4096, null))
    }

    @Test
    fun reportsBothBudgetAndRuntimeAdjustments() {
        assertEquals(
            2048 to "RAM guard. The GGUF runtime is using 2048 tokens (prepared for 4096).",
            loadedGgufContextResult(4096, 2048, "RAM guard.")
        )
    }

    @Test
    fun preservesExistingFourKFallbackWhenItFits() {
        assertEquals(4096, selectGgufContextForBudget(8192, 512, ::estimate))
    }

    @Test fun unmeasuredRamOrMissingMetadataNeverAuthorizesFp16Fallback() {
        assertEquals(GgufLoadContextPlan(1280, 0),
            selectGgufLoadContextPlan(1500, null, ::estimate, ::estimate))
        assertEquals(GgufLoadContextPlan(4096, 0),
            selectGgufLoadContextPlan(4096, 512, ::estimate, null))
    }

    @Test fun quantizedLoadCanFitWhenNoFp16FallbackFits() {
        assertEquals(GgufLoadContextPlan(4096, 0),
            selectGgufLoadContextPlan(4096, 512, ::estimate, { it.toLong() / 2 }))
    }

    @Test fun fp16FallbackFitsSameBudgetAndNeverExceedsPrimaryContext() {
        assertEquals(GgufLoadContextPlan(8192, 4096),
            selectGgufLoadContextPlan(8192, 1024, { it.toLong() / 16 }, { it.toLong() / 4 }))
        assertEquals(GgufLoadContextPlan(4096, 4096),
            selectGgufLoadContextPlan(4096, 1024, ::estimate, { it.toLong() / 4 }))
        assertEquals(GgufLoadContextPlan(4096, 2048),
            selectGgufLoadContextPlan(8192, 512, ::estimate, { it.toLong() / 4 }))
    }

    @Test fun deniedPrimaryDoesNotAuthorizeAnyNativeAttempt() {
        assertEquals(GgufLoadContextPlan(null, 0),
            selectGgufLoadContextPlan(4096, 255, ::estimate, ::estimate))
    }

    @Test fun newAllocationsAlignDownBeforeBothEstimatesToAvoidNativePadding() {
        val observed = mutableListOf<Int>()
        val plan = selectGgufLoadContextPlan(1500, 320,
            { observed.add(it); it.toLong() / 8 },
            { observed.add(it); it.toLong() / 4 })
        assertEquals(GgufLoadContextPlan(1280, 1280), plan)
        assertEquals(listOf(1280, 1280), observed)
        assertEquals(GgufLoadContextPlan(1024, 0),
            selectGgufLoadContextPlan(1025, 128, ::estimate, { it.toLong() / 4 }))
    }

    @Test fun existingFp16RequestRemainsBoundedBySameEstimate() {
        assertEquals(GgufLoadContextPlan(2048, 2048),
            selectGgufLoadContextPlan(4096, 512, { it.toLong() / 4 }, { it.toLong() / 4 }))
    }
}
