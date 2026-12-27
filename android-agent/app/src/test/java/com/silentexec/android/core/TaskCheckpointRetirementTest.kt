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
            // Restore the fixture's known raw snapshot explicitly. A normal
            // save must not overwrite the foreign malformed value.
            assertFalse(TaskStateStore.saveToPreferences(prefs, owned))
            assertTrue(prefs.edit().putString(original.keys.single(), original.values.single() as String).commit())
            assertTrue(TaskStateStore.saveToPreferences(prefs, owned))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, owned))
        }
    }

    @Test fun failedOrdinarySaveFencesResumeAndRequiresExplicitCleanup() {
        val prefs = InMemorySharedPreferences()
        val rejected = checkpoint("rejected-ordinary", false)
        assertFalse(TaskStateStore.saveToPreferences(prefs, rejected) { editor ->
            editor.commit()
            false
        })
        assertNotNull(prefs.all.values.singleOrNull())
        assertNull(TaskStateStore.loadFromPreferences(prefs))
        val retry = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        assertEquals(TaskCleanupResult.UNCERTAIN,
            TaskStateStore.retryCleanupFromPreferences(prefs, retry) { editor ->
                editor.commit()
                false
            })
        assertNull(TaskStateStore.loadFromPreferences(prefs))
        assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(prefs, retry))
        assertNull(TaskStateStore.loadFromPreferences(prefs))
    }

    @Test fun failedReplacementRotatesCleanupAuthorityForEitherSlot() {
        for (local in listOf(false, true)) {
            val prefs = InMemorySharedPreferences()
            val original = checkpoint("terminal", local)
            assertTrue(TaskStateStore.saveToPreferences(prefs, original))
            assertFalse(TaskStateStore.retireFromPreferences(prefs, original) { false })
            val stale = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
            assertFalse(TaskStateStore.saveToPreferences(prefs, checkpoint("replacement", !local)) {
                it.commit()
                false
            })
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            val current = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
            assertNotEquals(stale, current)
            val snapshot = prefs.all
            assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, stale))
            assertEquals(snapshot, prefs.all)
            assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(prefs, current))
            assertNull(TaskStateStore.loadFromPreferences(prefs))
        }
    }

    @Test fun unchangedAndEmptyFailedSaveSnapshotsRequireExplicitAcknowledgedDiscard() {
        for (withOld in listOf(false, true)) {
            val prefs = InMemorySharedPreferences()
            val old = checkpoint("previous", false)
            if (withOld) assertTrue(TaskStateStore.saveToPreferences(prefs, old))
            assertFalse(TaskStateStore.saveToPreferences(prefs, checkpoint("attempted")) { false })
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            val retry = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
            assertEquals(TaskCleanupResult.UNCERTAIN, TaskStateStore.retryCleanupFromPreferences(prefs, retry) { true })
            assertEquals(retry, TaskStateStore.cleanupRetryFromPreferences(prefs))
            assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(prefs, retry))
            assertNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        }
    }

    @Test fun uncertainReplacementHandleCannotRemoveLaterAcknowledgedOrForeignValue() {
        val prefs = InMemorySharedPreferences()
        assertFalse(TaskStateStore.saveToPreferences(prefs, checkpoint("attempted", false)) {
            it.commit()
            false
        })
        val retry = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        val slot = prefs.all.keys.single()
        val knownRaw = prefs.getString(slot, null)
        assertTrue(prefs.edit().putString(slot, "foreign").commit())
        val foreign = prefs.all
        assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, retry))
        assertFalse(TaskStateStore.saveToPreferences(prefs, checkpoint("another")) { false })
        assertNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        assertNull(TaskStateStore.loadFromPreferences(prefs))
        assertEquals(foreign, prefs.all)
        val newer = checkpoint("acknowledged", false)
        // Both unsuccessful and otherwise successful saves must preserve
        // unknown state. Restore the test fixture's known raw value explicitly.
        assertFalse(TaskStateStore.saveToPreferences(prefs, newer))
        assertEquals(foreign, prefs.all)
        assertTrue(prefs.edit().putString(slot, knownRaw).commit())
        assertTrue(TaskStateStore.saveToPreferences(prefs, newer))
        assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, retry))
        assertEquals(newer, TaskStateStore.loadFromPreferences(prefs))
        assertTrue(TaskStateStore.retireFromPreferences(prefs, newer))
    }

    @Test fun mismatchedCurrentCleanupRevokesAuthorityEvenIfRawReturns() {
        val prefs = InMemorySharedPreferences()
        val old = checkpoint("old")
        assertTrue(TaskStateStore.saveToPreferences(prefs, old))
        assertFalse(TaskStateStore.retireFromPreferences(prefs, old) { false })
        val handle = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        val slot = prefs.all.keys.single()
        val raw = prefs.getString(slot, null)
        assertTrue(prefs.edit().putString(slot, "foreign").commit())
        assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, handle))
        assertNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        assertTrue(prefs.edit().putString(slot, raw).commit())
        assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, handle))
        assertEquals(raw, prefs.getString(slot, null))
        assertNull(TaskStateStore.loadFromPreferences(prefs))
        assertTrue(TaskStateStore.saveToPreferences(prefs, checkpoint("new")))
        assertFalse(TaskStateStore.retireFromPreferences(prefs, checkpoint("new")) { false })
        val newer = checkNotNull(TaskStateStore.cleanupRetryFromPreferences(prefs))
        assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, handle))
        assertEquals(newer, TaskStateStore.cleanupRetryFromPreferences(prefs))
        assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(prefs, newer))
    }
}
