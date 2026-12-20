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
    fun choosesSmallerPresetForLowContextRequests() {
        assertEquals(1024, selectGgufContextForBudget(1500, 150, ::estimate))
        assertEquals(512, selectGgufContextForBudget(1024, 64, ::estimate))
    }

    @Test
    fun rejectsWhenMinimumContextDoesNotFit() {
        assertNull(selectGgufContextForBudget(4096, 63, ::estimate))
        assertNull(selectGgufContextForBudget(512, 63, ::estimate))
    }

    @Test
    fun preservesExistingFourKFallbackWhenItFits() {
        assertEquals(4096, selectGgufContextForBudget(8192, 512, ::estimate))
    }
}
