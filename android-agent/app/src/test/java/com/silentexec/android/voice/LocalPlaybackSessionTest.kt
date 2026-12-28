package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Test

class LocalPlaybackSessionTest {
    private class FakeEngine {
        var rateCalls = 0
        var speakCalls = 0
        var rateOk = true
        var queueOk = true
        var throwOnRate = false
        var throwOnSpeak = false
        var id: String? = null

        fun queue(session: LocalPlaybackSession, length: Int = 10, max: Int = 20) =
            session.queue(length, max, {
                rateCalls++
                if (throwOnRate) error("fake")
                rateOk
            }, {
                speakCalls++
                id = it
                if (throwOnSpeak) error("fake")
                queueOk
            })
    }

    @Test fun initPendingAndFailedNeverReachEngine() {
        val session = LocalPlaybackSession()
        val engine = FakeEngine()
        assertEquals(LocalPlaybackSession.Failure.INITIALIZING, engine.queue(session))
        session.initialize(false)
        session.initialize(true) // duplicate init cannot revive a failed engine
        assertEquals(LocalPlaybackSession.Failure.ENGINE_UNAVAILABLE, engine.queue(session))
        assertEquals(0, engine.rateCalls)
        assertEquals(0, engine.speakCalls)
    }

    @Test fun inputRateAndQueueFailuresAreDistinctAndFailClosed() {
        val session = LocalPlaybackSession()
        session.initialize(true)
        val engine = FakeEngine()
        assertEquals(LocalPlaybackSession.Failure.INPUT_TOO_LONG, engine.queue(session, 21))
        assertEquals(0, engine.rateCalls)
        engine.rateOk = false
        assertEquals(LocalPlaybackSession.Failure.RATE_REJECTED, engine.queue(session))
        engine.throwOnRate = true
        assertEquals(LocalPlaybackSession.Failure.RATE_REJECTED, engine.queue(session))
        assertEquals(0, engine.speakCalls)
        engine.throwOnRate = false
        engine.rateOk = true
        engine.queueOk = false
        assertEquals(LocalPlaybackSession.Failure.QUEUE_REJECTED, engine.queue(session, 20))
        assertFalse(session.finish(engine.id, LocalPlaybackSession.Terminal.ERROR) { fail("rejected queue callback") })
        engine.throwOnSpeak = true
        assertEquals(LocalPlaybackSession.Failure.QUEUE_REJECTED, engine.queue(session))
        assertFalse(session.finish(engine.id, LocalPlaybackSession.Terminal.DONE) { fail("rejected queue callback") })
    }

    @Test fun callbackCurrentOnlyAndTerminalKindsAreDistinct() {
        val session = LocalPlaybackSession()
        session.initialize(true)
        val engine = FakeEngine()
        val delivered = mutableListOf<LocalPlaybackSession.Failure?>()
        assertNull(engine.queue(session))
        val old = engine.id
        assertNull(engine.queue(session))
        val current = engine.id
        assertNotEquals(old, current)
        assertFalse(session.finish(old, LocalPlaybackSession.Terminal.ERROR) { delivered.add(it) })
        assertTrue(session.finish(current, LocalPlaybackSession.Terminal.ERROR) { delivered.add(it) })
        assertFalse(session.finish(current, LocalPlaybackSession.Terminal.DONE) { delivered.add(it) })
        assertNull(engine.queue(session))
        assertTrue(session.finish(engine.id, LocalPlaybackSession.Terminal.STOPPED) { delivered.add(it) })
        assertNull(engine.queue(session))
        assertTrue(session.finish(engine.id, LocalPlaybackSession.Terminal.DONE) { delivered.add(it) })
        assertEquals(listOf(LocalPlaybackSession.Failure.SYNTHESIS_ERROR, LocalPlaybackSession.Failure.INTERRUPTED, null), delivered)
    }

    @Test fun explicitCancelAndDestroyFenceOutstandingCallbacksAndLateInitialization() {
        val session = LocalPlaybackSession()
        session.initialize(true)
        val engine = FakeEngine()
        assertNull(engine.queue(session))
        session.cancel()
        assertFalse(session.finish(engine.id, LocalPlaybackSession.Terminal.STOPPED) { fail("cancelled") })
        assertNull(engine.queue(session))
        session.destroy()
        assertFalse(session.finish(engine.id, LocalPlaybackSession.Terminal.ERROR) { fail("destroyed") })
        session.initialize(true)
        assertEquals(LocalPlaybackSession.Readiness.DESTROYED, session.readiness)
        assertEquals(LocalPlaybackSession.Failure.ENGINE_UNAVAILABLE, engine.queue(session))
        val pending = LocalPlaybackSession()
        pending.destroy()
        pending.initialize(true)
        assertEquals(LocalPlaybackSession.Readiness.DESTROYED, pending.readiness)
    }

    @Test fun fixedMessagesUseUiLanguageNotPayload() {
        LocalPlaybackSession.Failure.values().forEach {
            assertTrue(it.message(true).any { ch -> ch in '\u0600'..'\u06ff' })
            assertFalse(it.message(false).any { ch -> ch in '\u0600'..'\u06ff' })
        }
        assertEquals(LocalPlaybackSession.Failure.values().size,
            LocalPlaybackSession.Failure.values().map { it.message(false) }.toSet().size)
    }
}
