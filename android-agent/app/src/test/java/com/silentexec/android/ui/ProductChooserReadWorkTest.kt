package com.silentexec.android.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class ProductChooserReadWorkTest {
    @Test fun exactOwnerTokenExemptsOnlyItsOwnActualTrackedRead() {
        var leases = 0
        val work = AgentModelWork {
            leases++
            AutoCloseable { leases-- }
        }
        val chat = AgentModelWork()
        val owner = Any()
        val foreign = Any()
        val actual = Job()
        val token = requireNotNull(work.trackChooserRead(owner, actual))
        assertEquals(1, leases)
        assertTrue(work.hasOutstandingWork())
        assertTrue(work.blocksRuntimeMutation(false, false, chat))
        assertFalse(work.blocksRuntimeMutationForChooserRead(owner, token, false, false, chat))
        assertTrue(work.blocksRuntimeMutationForChooserRead(foreign, token, false, false, chat))
        val forged = AgentModelWork.ChooserReadToken(owner, actual)
        assertTrue(work.blocksRuntimeMutationForChooserRead(owner, forged, false, false, chat))
        assertNull(work.trackChooserRead(owner, actual))
        val other = Job()
        assertTrue(work.track(other))
        assertTrue(work.blocksRuntimeMutationForChooserRead(owner, token, false, false, chat))
        other.cancel()
        assertFalse(work.blocksRuntimeMutationForChooserRead(owner, token, false, false, chat))
        actual.cancel()
        assertEquals(0, leases)
        assertFalse(work.hasOutstandingWork())
        val next = Job()
        assertTrue(work.track(next))
        assertTrue(work.blocksRuntimeMutationForChooserRead(owner, token, false, false, chat))
        next.cancel()
        assertEquals(0, leases)
    }

    @Test fun canceledBeforeStartedChooserReadReleasesExactReservation() {
        var acquired = 0
        var released = 0
        val work = AgentModelWork {
            acquired++
            AutoCloseable { released++ }
        }
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        val lazy = scope.launch(start = CoroutineStart.LAZY) { error("Must not start") }
        assertNotNull(work.trackChooserRead(Any(), lazy))
        assertTrue(work.hasOutstandingWork())
        lazy.cancel()
        assertTrue(lazy.isCompleted)
        assertFalse(work.hasOutstandingWork())
        assertEquals(1, acquired)
        assertEquals(1, released)
        parent.cancel()

        // Already cancelled lifecycle before registering the lazy worker.
        val alreadyCanceled = Job().apply { cancel() }
        assertNotNull(work.trackChooserRead(Any(), alreadyCanceled))
        assertFalse(work.hasOutstandingWork())
        assertEquals(2, acquired)
        assertEquals(2, released)
    }
}
