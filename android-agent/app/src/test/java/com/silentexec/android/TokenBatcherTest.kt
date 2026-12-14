package com.silentexec.android

import com.silentexec.android.core.TokenBatcher
import org.junit.Assert.assertEquals
import org.junit.Test

class TokenBatcherTest {
    @Test
    fun firstBatchFlushesAtTheCadenceEvenWhenTheClockStartsAtZero() {
        var now = 0L
        val emitted = mutableListOf<String>()
        val batcher = TokenBatcher(nowMs = { now }) { emitted.add(it) }

        batcher.append("one")
        now = 59L
        batcher.append(" two")
        assertEquals(emptyList<String>(), emitted)
        now = 60L
        batcher.append(" three")
        assertEquals(listOf("one two three"), emitted)
        now = 61L
        batcher.append(" four")
        batcher.flushNow()
        batcher.flushNow()
        assertEquals(listOf("one two three", " four"), emitted)
    }
}
