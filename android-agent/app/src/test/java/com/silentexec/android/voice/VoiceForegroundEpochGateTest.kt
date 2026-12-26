package com.silentexec.android.voice

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class VoiceForegroundEpochGateTest {
    @Test fun replacementRevokesExactOwnerAndOldPauseIsHarmless() {
        val gate = VoiceForegroundEpochGate()
        val first = checkNotNull(gate.resume())
        val firstWork = Any()
        val cancelled = AtomicInteger()
        assertTrue(first.bindCancellation(firstWork) { cancelled.incrementAndGet() })
        assertFalse(first.bindCancellation(firstWork) { error("duplicate") })
        val second = checkNotNull(gate.resume())
        assertFalse(first.isActive())
        assertFalse(gate.owns(first))
        assertEquals(1, cancelled.get())
        assertFalse(first.bindCancellation(Any()) { error("stale") })
        gate.pause(first)
        assertTrue(gate.owns(second))
        val newWork = Any()
        assertTrue(second.bindCancellation(newWork) { cancelled.incrementAndGet() })
        second.detachCancellation(firstWork)
        gate.pause(second)
        gate.pause(second)
        assertEquals(2, cancelled.get())
        assertFalse(second.isActive())
    }

    @Test fun exactCompletionDetachesOnceAndCancellationFailureQuarantinesOnlyVoiceGate() {
        val gate = VoiceForegroundEpochGate()
        val epoch = checkNotNull(gate.resume())
        val work = Any()
        assertTrue(epoch.bindCancellation(work) { fail("completed work must not be cancelled again") })
        epoch.detachCancellation(work)
        epoch.detachCancellation(work)
        val other = AtomicInteger()
        assertTrue(epoch.bindCancellation(Any()) { throw IllegalStateException("fixture") })
        assertTrue(epoch.bindCancellation(Any()) { other.incrementAndGet() })
        assertFalse(epoch.bindCancellation(Any()) {})
        gate.pause(epoch)
        assertEquals(1, other.get())
        assertFalse(epoch.isActive())
        assertNull(gate.resume())
    }

}
