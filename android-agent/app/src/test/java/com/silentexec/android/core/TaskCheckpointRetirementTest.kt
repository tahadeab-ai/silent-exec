package com.silentexec.android.core

import org.junit.Assert.*
import org.junit.Test

class TaskCheckpointRetirementTest {
    private val goal = "Open WhatsApp and search for Ahmad"
    private fun checkpoint(id: String, modelFree: Boolean = true) = PersistedTaskState(
        goal, AgentWorkingMemory(goal), checkpointId = id, modelFree = modelFree
    )

    @Test fun failedSaveAcknowledgmentFencesResumeEvenIfProcessMapChanged() {
        val prefs = InMemorySharedPreferences()
        val old = checkpoint("old")
        val attempted = checkpoint("attempted")
        assertTrue(TaskStateStore.saveToPreferences(prefs, old))
        try {
            // A real editor updates its process map before reporting failure.
            // Failure is not proof the old disk value disappeared.
            assertFalse(TaskStateStore.saveToPreferences(prefs, attempted) { editor ->
                editor.commit()
                false
            })
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            val raw = prefs.all
            var clearCalled = false
            assertFalse(TaskStateStore.retireFromPreferences(prefs, old) {
                clearCalled = true
                it.commit()
            })
            assertFalse(clearCalled)
            assertEquals(raw, prefs.all)
        } finally {
            // Restore a known acknowledged state; this preference instance is isolated.
            assertTrue(TaskStateStore.saveToPreferences(prefs, attempted))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, attempted))
        }
    }

    @Test fun terminalOwnerCanRetireExactCheckpointDespiteFencedResumeRead() {
        val prefs = InMemorySharedPreferences()
        val owned = checkpoint("owned")
        assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
        try {
            // A failed subsequent write can also leave the previous map
            // and durable checkpoint untouched. Resume stays fenced, but the
            // exact previously acknowledged owner may retire that raw token.
            assertFalse(TaskStateStore.saveToPreferences(prefs, checkpoint("attempted")) { false })
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
            assertTrue(prefs.all.isEmpty())
            assertNull(TaskStateStore.loadFromPreferences(prefs))
        } finally {
            assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
        }
    }

    @Test fun terminalRetirementMustNotClearNewerOrDifferentModeCheckpoint() {
        val prefs = InMemorySharedPreferences()
        val old = checkpoint("old")
        val newer = checkpoint("newer")
        assertTrue(TaskStateStore.saveToPreferences(prefs, old))
        assertTrue(TaskStateStore.saveToPreferences(prefs, newer))
        assertFalse(TaskStateStore.retireFromPreferences(prefs, old))
        assertEquals(newer, TaskStateStore.loadFromPreferences(prefs))
        val ordinary = newer.copy(modelFree = false)
        assertTrue(TaskStateStore.saveToPreferences(prefs, ordinary))
        assertFalse(TaskStateStore.retireFromPreferences(prefs, newer))
        assertEquals(ordinary, TaskStateStore.loadFromPreferences(prefs))
        assertTrue(TaskStateStore.retireFromPreferences(prefs, ordinary))
    }

    @Test fun clearFailureDoesNotAcknowledgeRetirementEvenIfMapLooksEmpty() {
        val prefs = InMemorySharedPreferences()
        val owned = checkpoint("owned")
        assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
        try {
            assertFalse(TaskStateStore.retireFromPreferences(prefs, owned) { editor ->
                editor.commit()
                false
            })
            assertTrue(prefs.all.isEmpty())
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            // No raw matching token remains in the process map; absence is
            // not proof the failed disk retirement succeeded.
            assertFalse(TaskStateStore.retireFromPreferences(prefs, owned))
        } finally {
            assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
        }
    }

    @Test fun cleanupRetryRemovesOnlyOwnedSlotEvenAfterFailedClearChangedMap() {
        for (modelFree in listOf(true, false)) {
            val prefs = InMemorySharedPreferences()
            val owned = checkpoint("owned-cleanup", modelFree)
            assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
            try {
                assertFalse(TaskStateStore.retireFromPreferences(prefs, owned) { editor ->
                    editor.commit()
                    false
                })
                assertTrue(prefs.all.isEmpty())
                val handle = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
                assertNull(TaskStateStore.loadFromPreferences(prefs))
                assertEquals(TaskCleanupResult.UNCERTAIN,
                    TaskStateStore.retryCleanupFromPreferences(prefs, handle) { editor ->
                        editor.commit()
                        false
                    })
                val markerAfterFailedRetry = prefs.all
                assertEquals(1, markerAfterFailedRetry.size)
                assertEquals(handle, TaskStateStore.cleanupRetryFromPreferences(prefs))
                assertNull(TaskStateStore.loadFromPreferences(prefs))
                assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(prefs, handle))
                assertNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
                assertNull(TaskStateStore.loadFromPreferences(prefs))
                // One non-sensitive marker is replaced, not accumulated; the
                // new marker proves the successful retry was a real mutation.
                assertEquals(markerAfterFailedRetry.keys, prefs.all.keys)
                assertNotEquals(markerAfterFailedRetry, prefs.all)
                assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, handle))
            } finally {
                assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
                assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
            }
        }
    }

    @Test fun cleanupRetryFencesOrdinaryAsWellAsLocalAndCannotDeleteNewerSave() {
        for (modelFree in listOf(true, false)) {
            val prefs = InMemorySharedPreferences()
            val owned = checkpoint("owned-before-clear", modelFree)
            val newer = checkpoint("newer", !modelFree)
            assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
            try {
                assertFalse(TaskStateStore.retireFromPreferences(prefs, owned) { false })
                val handle = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
                assertNull(TaskStateStore.loadFromPreferences(prefs))
                assertTrue(TaskStateStore.saveToPreferences(prefs, newer))
                var attempted = false
                assertEquals(TaskCleanupResult.CHANGED,
                    TaskStateStore.retryCleanupFromPreferences(prefs, handle) {
                        attempted = true
                        it.commit()
                    })
                assertFalse(attempted)
                assertNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
                assertEquals(newer, TaskStateStore.loadFromPreferences(prefs))
                assertTrue(TaskStateStore.retireFromPreferences(prefs, newer))
            } finally {
                assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
                assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
            }
        }
    }

    @Test fun cleanupRetryRejectsUnknownRawReplacementAndOtherPreferenceStore() {
        val prefs = InMemorySharedPreferences()
        val unrelated = InMemorySharedPreferences()
        val owned = checkpoint("old")
        assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
        val original = prefs.all
        try {
            assertFalse(TaskStateStore.retireFromPreferences(prefs, owned) { false })
            val handle = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
            assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(unrelated, handle))
            // Simulate unexpected raw mutation bypassing the store. The retry
            // must not remove malformed/newer/foreign content or resume it.
            val slot = original.keys.single()
            assertTrue(prefs.edit().putString(slot, "unrecognized replacement").commit())
            val replaced = prefs.all
            var attempted = false
            assertEquals(TaskCleanupResult.CHANGED,
                TaskStateStore.retryCleanupFromPreferences(prefs, handle) {
                    attempted = true
                    it.commit()
                })
            assertFalse(attempted)
            assertEquals(replaced, prefs.all)
            assertNull(TaskStateStore.loadFromPreferences(prefs))
        } finally {
            assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
        }
    }
}
