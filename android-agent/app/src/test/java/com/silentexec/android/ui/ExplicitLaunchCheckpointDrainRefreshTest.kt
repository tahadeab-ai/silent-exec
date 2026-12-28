package com.silentexec.android.ui

import org.junit.Assert.*
import org.junit.Test

class ExplicitLaunchCheckpointDrainRefreshTest {
    private data class Recovery(val checkpoint: String?, val cleanupRetry: String?, val unreadable: String?)

    @Test fun stoppedOwnerReloadsCurrentStoreAfterNoDispatchRetirement() {
        val owner = Any()
        var store = Recovery("review-only", null, null)
        var card = store // Stop read before the worker's actual settlement.
        var reads = 0
        store = Recovery(null, null, null) // exact clean retirement on worker
        assertTrue(refreshExplicitLaunchCheckpointAfterDrain(owner, owner, true, false) {
            reads++
            card = store
        })
        assertEquals(1, reads)
        assertEquals(Recovery(null, null, null), card)
    }

    @Test fun failedRetirementShowsCurrentCleanupRetryRatherThanAssumingEmpty() {
        val owner = Any()
        var store = Recovery("review-only", null, null)
        var card = store
        store = Recovery(null, "exact-cleanup-retry", "uncertain")
        assertTrue(refreshExplicitLaunchCheckpointAfterDrain(owner, owner, true, false) {
            card = store
        })
        assertEquals(store, card)
    }

    @Test fun replacementActivityWithSameOwnerReadsOnlyCurrentRecord() {
        val retainedOwner = Any()
        val oldCard = Recovery("old-review-only", null, null)
        var replacementCard = oldCard
        val currentDurable = Recovery("newer-record", "current-cleanup", null)
        assertTrue(refreshExplicitLaunchCheckpointAfterDrain(
            retainedOwner, retainedOwner, true, false
        ) { replacementCard = currentDurable })
        assertEquals(currentDurable, replacementCard)
        assertEquals("old-review-only", oldCard.checkpoint)
    }

    @Test fun newerRunDifferentOwnerOrLostAdmissionNeverInvokesReload() {
        val old = Any()
        val replacement = Any()
        var reads = 0
        val read = { reads++; Unit }
        assertFalse(refreshExplicitLaunchCheckpointAfterDrain(old, old, true, true, read))
        assertFalse(refreshExplicitLaunchCheckpointAfterDrain(old, replacement, true, false, read))
        assertFalse(refreshExplicitLaunchCheckpointAfterDrain(old, old, false, false, read))
        assertFalse(refreshExplicitLaunchCheckpointAfterDrain(old, null, false, false, read))
        assertEquals(0, reads)
    }
}
