package com.silentexec.android.core

import org.junit.Assert.*
import org.junit.Test

class UnreadableCheckpointRecoveryTest {
    private val active = "active_task_json"
    private val local = "active_model_free_task_v1_json"
    private val quarantine = "unreadable_task_quarantine_raw_v1"
    private val slotKey = "unreadable_task_quarantine_slot_v1"
    private val hashKey = "unreadable_task_quarantine_sha256_v1"

    private fun task(id: String, modelFree: Boolean = true) = PersistedTaskState(
        goal = id, workingMemory = AgentWorkingMemory(id), checkpointId = id, modelFree = modelFree
    )

    @Test fun malformedStringIsPreservedUntilExplicitExactIsolation() {
        for (slot in listOf(active, local)) {
            val prefs = InMemorySharedPreferences()
            val raw = "invalid JSON: محفوظة\n🧪"
            assertTrue(prefs.edit().putString(slot, raw).commit())
            val snapshot = prefs.all
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            assertEquals(EmptyTaskSaveResult.UNREADABLE,
                TaskStateStore.saveIfEmptyToPreferences(prefs, task("fresh")))
            assertFalse(TaskStateStore.saveToPreferences(prefs, task("ordinary", false)))
            val recovery = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs))
            assertEquals(UnreadableTaskKind.ISOLATABLE, recovery.kind)
            val handle = checkNotNull(recovery.handleId)
            assertEquals(snapshot, prefs.all)
            assertEquals(TaskQuarantineResult.CHANGED,
                TaskStateStore.quarantineUnreadableFromPreferences(prefs, "wrong-version"))
            assertEquals(snapshot, prefs.all)
            assertEquals(TaskQuarantineResult.ISOLATED,
                TaskStateStore.quarantineUnreadableFromPreferences(prefs, handle))
            assertEquals(raw, prefs.all[quarantine])
            assertEquals(slot, prefs.all[slotKey])
            assertTrue((prefs.all[hashKey] as String).matches(Regex("[0-9a-f]{64}")))
            assertFalse(prefs.all.containsKey(active) || prefs.all.containsKey(local))
            assertNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs))
            val archived = prefs.all
            val fresh = task("fresh")
            assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(prefs, fresh))
            assertEquals(fresh, TaskStateStore.loadFromPreferences(prefs))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, fresh))
            assertEquals(archived, prefs.all)
            assertEquals(TaskQuarantineResult.CHANGED,
                TaskStateStore.quarantineUnreadableFromPreferences(prefs, handle))
        }
    }

    @Test fun wrongTypeOversizeDualSlotsAndPriorQuarantineAreReadOnly() {
        val wrong = InMemorySharedPreferences().apply { edit().putInt(active, 7).commit() }
        val oversized = InMemorySharedPreferences().apply {
            edit().putString(local, "x".repeat(TaskStateStore.MAX_FILE_QUARANTINE_CHARS + 1)).commit()
        }
        val dual = InMemorySharedPreferences().apply {
            assertTrue(TaskStateStore.saveToPreferences(this, task("ordinary", false)))
            edit().putString(local, "broken").commit()
        }
        val prior = InMemorySharedPreferences().apply {
            edit().putString(quarantine, "older private copy").putString(active, "another bad value").commit()
        }
        for (prefs in listOf(wrong, oversized, dual, prior)) {
            val before = prefs.all
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            val recovery = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs))
            assertEquals(UnreadableTaskKind.PRESERVE_ONLY, recovery.kind)
            assertNull(recovery.handleId)
            assertEquals(EmptyTaskSaveResult.UNREADABLE, TaskStateStore.saveIfEmptyToPreferences(prefs, task("new")))
            assertFalse(TaskStateStore.saveToPreferences(prefs, task("ordinary", false)))
            assertEquals(TaskQuarantineResult.CHANGED, TaskStateStore.quarantineUnreadableFromPreferences(prefs, "unknown"))
            assertEquals(before, prefs.all)
        }
    }

    @Test fun staleConfirmationCannotTouchReplacementOrAbaRestoredRaw() {
        val other = InMemorySharedPreferences()
        val valid = task("newer", false)
        assertTrue(TaskStateStore.saveToPreferences(other, valid))
        val validRaw = other.getString(active, null)
        val prefs = InMemorySharedPreferences()
        val raw = "bad first"
        assertTrue(prefs.edit().putString(active, raw).commit())
        val oldHandle = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.handleId)
        assertTrue(prefs.edit().putString(active, validRaw).commit())
        val before = prefs.all
        assertEquals(TaskQuarantineResult.CHANGED, TaskStateStore.quarantineUnreadableFromPreferences(prefs, oldHandle))
        assertEquals(before, prefs.all)
        assertEquals(valid, TaskStateStore.loadFromPreferences(prefs))
        assertTrue(prefs.edit().putString(active, raw).commit())
        assertEquals(TaskQuarantineResult.CHANGED, TaskStateStore.quarantineUnreadableFromPreferences(prefs, oldHandle))
        val newHandle = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.handleId)
        assertNotEquals(oldHandle, newHandle)
        assertEquals(raw, prefs.all[active])
    }

    @Test fun falseOrThrownCommitFencesAdmissionAndDoesNotClaimIsolation() {
        for (changedMap in listOf(false, true)) {
            val prefs = InMemorySharedPreferences()
            val raw = "bad raw"
            assertTrue(prefs.edit().putString(local, raw).commit())
            val handle = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.handleId)
            val result = TaskStateStore.quarantineUnreadableFromPreferences(prefs, handle) { editor ->
                if (changedMap) { editor.commit(); false } else throw IllegalStateException("fixture")
            }
            assertEquals(TaskQuarantineResult.UNCERTAIN, result)
            val snapshot = prefs.all
            assertEquals(raw, snapshot[if (changedMap) quarantine else local])
            assertEquals(UnreadableTaskKind.UNCERTAIN,
                TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.kind)
            assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(prefs, task("new")))
            assertFalse(TaskStateStore.saveToPreferences(prefs, task("ordinary", false)))
            assertEquals(TaskQuarantineResult.CHANGED, TaskStateStore.quarantineUnreadableFromPreferences(prefs, handle))
            assertEquals(snapshot, prefs.all)
        }
    }

    @Test fun validInterruptedTaskStillHasNormalRecoveryAndNoIsolationOption() {
        for (modelFree in listOf(false, true)) {
            val prefs = InMemorySharedPreferences()
            val existing = task("valid", modelFree)
            assertTrue(TaskStateStore.saveToPreferences(prefs, existing))
            val before = prefs.all
            assertNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs))
            assertEquals(existing, TaskStateStore.loadFromPreferences(prefs))
            assertEquals(EmptyTaskSaveResult.OCCUPIED,
                TaskStateStore.saveIfEmptyToPreferences(prefs, task("new")))
            assertEquals(before, prefs.all)
            assertTrue(TaskStateStore.retireFromPreferences(prefs, existing))
        }
    }

    @Test fun largeIsolationFencesAllWritesDuringStagingAndRetiresOnlyAfterVerifiedCopy() {
        val prefs = InMemorySharedPreferences()
        val raw = "!" + "x".repeat(TaskStateStore.MAX_CHECKPOINT_ENCODED_CHARS) + "\uD800"
        assertTrue(prefs.edit().putString(local, raw).commit())
        val original = prefs.all
        val handle = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.handleId)
        assertEquals(UnreadableTaskKind.ISOLATABLE, TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.kind)
        assertEquals(TaskQuarantineResult.PRESERVATION_FAILED,
            TaskStateStore.quarantineLargeUnreadableFromPreferences(prefs, handle, { slot, value ->
                assertEquals(local, slot); assertEquals(raw, value)
                assertEquals(UnreadableTaskKind.UNCERTAIN, TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.kind)
                assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(prefs, task("fresh")))
                assertFalse(TaskStateStore.saveToPreferences(prefs, task("ordinary", false)))
                assertNull(TaskStateStore.loadFromPreferences(prefs))
                false
            }) { error("Failed staging cannot authorize an editor") })
        assertEquals(original, prefs.all)
        assertEquals(TaskQuarantineResult.CHANGED,
            TaskStateStore.quarantineLargeUnreadableFromPreferences(prefs, handle, { _, _ -> error("Old handle reused") }))
        val retry = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.handleId)
        var staged = false
        val result = TaskStateStore.quarantineLargeUnreadableFromPreferences(prefs, retry, { slot, value ->
            assertEquals(local, slot); assertEquals(raw, value)
            assertEquals(original, prefs.all)
            staged = true
            true
        }) {
            assertTrue(staged)
            it.commit()
        }
        assertEquals(TaskQuarantineResult.ISOLATED, result)
        assertFalse(prefs.all.containsKey(local))
        assertFalse(prefs.all.containsKey(quarantine))
        assertEquals(LegacyCheckpointArchive.FILE_NAME, prefs.all["unreadable_task_quarantine_file_v2"])
        assertEquals(local, prefs.all[slotKey])
        assertTrue((prefs.all[hashKey] as String).matches(Regex("[0-9a-f]{64}")))
        val archived = prefs.all
        val fresh = task("ordinary after isolation", false)
        assertTrue(TaskStateStore.saveToPreferences(prefs, fresh))
        assertEquals(fresh, TaskStateStore.loadFromPreferences(prefs))
        assertTrue(TaskStateStore.retireFromPreferences(prefs, fresh))
        assertEquals(archived, prefs.all)
    }

    @Test fun largeIsolationNeverRetiresReplacementAndFencesUncertainCommit() {
        val prefs = InMemorySharedPreferences()
        val raw = "!".repeat(65_537)
        assertTrue(prefs.edit().putString(local, raw).commit())
        val handle = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(prefs)?.handleId)
        assertEquals(TaskQuarantineResult.CHANGED,
            TaskStateStore.quarantineLargeUnreadableFromPreferences(prefs, handle, { _, _ ->
                assertTrue(prefs.edit().putString(local, "changed raw").commit())
                true
            }) { error("Changed value cannot be retired") })
        assertEquals("changed raw", prefs.all[local])
        assertEquals(TaskQuarantineResult.CHANGED,
            TaskStateStore.quarantineLargeUnreadableFromPreferences(prefs, handle, { _, _ -> error("Old handle reused") }))

        for (mapChanged in listOf(false, true)) {
            val uncertain = InMemorySharedPreferences()
            assertTrue(uncertain.edit().putString(active, raw).commit())
            val confirmed = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(uncertain)?.handleId)
            assertEquals(TaskQuarantineResult.UNCERTAIN,
                TaskStateStore.quarantineLargeUnreadableFromPreferences(uncertain, confirmed, { _, _ -> true }) {
                    if (mapChanged) it.commit()
                    false
                })
            val snapshot = uncertain.all
            if (mapChanged) assertEquals(LegacyCheckpointArchive.FILE_NAME, snapshot["unreadable_task_quarantine_file_v2"])
            else assertEquals(raw, snapshot[active])
            assertEquals(UnreadableTaskKind.UNCERTAIN, TaskStateStore.unreadableRecoveryFromPreferences(uncertain)?.kind)
            assertEquals(EmptyTaskSaveResult.UNCERTAIN, TaskStateStore.saveIfEmptyToPreferences(uncertain, task("new")))
            assertFalse(TaskStateStore.saveToPreferences(uncertain, task("other", false)))
            assertEquals(snapshot, uncertain.all)
        }
    }
}
