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
}
