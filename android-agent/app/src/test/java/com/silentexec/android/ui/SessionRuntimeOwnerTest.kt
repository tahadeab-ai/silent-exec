package com.silentexec.android.ui

import com.silentexec.android.nlp.ProcessRuntimeOwnership
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executor

class SessionRuntimeOwnerTest {
    @Test fun activeWorkerAndStopRequestFenceReplacementUntilCleanup() {
        val gate = ProcessRuntimeOwnership()
        val scheduled = mutableListOf<Runnable>()
        val executor = Executor { scheduled.add(it) }
        val old = SessionRuntimeOwner(gate, executor)
        val next = SessionRuntimeOwner(gate, executor)
        assertTrue(old.tryAcquire())
        assertTrue(old.tryAcquire()) // same VM survives recreation
        assertFalse(next.tryAcquire())
        val work = AgentModelWork(old::reserve)
        val actualLoad = CompletableDeferred<Unit>()
        assertTrue(work.track(actualLoad))
        var stopped = 0
        var closed = 0
        var results = 0
        assertTrue(old.retire(
            cancelOwnedWork = {
                stopped++
                assertFalse(old.isActive())
                assertFalse(next.tryAcquire())
                assertTrue(scheduled.isEmpty())
                assertFalse(work.track(CompletableDeferred<Unit>()))
            },
            closeOwnedRuntimes = { closed++; Result.success(Unit) },
            completed = { it.getOrThrow(); results++ }
        ))
        assertEquals(1, stopped)
        assertFalse(old.retire({ fail("Duplicate cancel") }, { error("Duplicate close") }))
        assertTrue(scheduled.isEmpty())
        assertTrue(work.hasOutstandingWork())
        assertFalse(next.tryAcquire())
        actualLoad.complete(Unit)
        assertFalse(work.hasOutstandingWork())
        assertEquals(1, scheduled.size)
        assertFalse(next.tryAcquire())
        scheduled.single().run()
        assertEquals(1, closed)
        assertEquals(1, results)
        assertTrue(next.tryAcquire())
        assertFalse(old.tryAcquire())
        assertFalse(work.track(CompletableDeferred<Unit>()))
    }

    @Test fun idleStopSentinelAndFailedCleanupKeepProcessClosed() {
        val gate = ProcessRuntimeOwnership()
        val scheduled = mutableListOf<Runnable>()
        val executor = Executor { scheduled.add(it) }
        val owner = SessionRuntimeOwner(gate, executor)
        val waiting = SessionRuntimeOwner(gate, executor)
        assertTrue(owner.tryAcquire())
        assertFalse(waiting.tryAcquire())
        // Closing an unowned Activity/VM must not cancel or unload the owner.
        assertTrue(waiting.retire({ fail("Unowned native cancel") }, { error("Unowned native close") }))
        assertTrue(owner.isActive())
        val failure = IllegalStateException("fixture cleanup error")
        var observed: Throwable? = null
        assertTrue(owner.retire(
            cancelOwnedWork = { assertTrue(scheduled.isEmpty()) },
            closeOwnedRuntimes = { Result.failure(failure) },
            completed = { observed = it.exceptionOrNull() }
        ))
        assertEquals(1, scheduled.size)
        scheduled.single().run()
        assertSame(failure, observed)
        assertFalse(SessionRuntimeOwner(gate, executor).tryAcquire())
    }
}
