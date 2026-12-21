package com.silentexec.android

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
    fun preservesExistingFourKFallbackWhenItFits() {
        assertEquals(4096, selectGgufContextForBudget(8192, 512, ::estimate))
    }
}
