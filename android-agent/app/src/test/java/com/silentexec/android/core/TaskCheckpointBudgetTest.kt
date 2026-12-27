package com.silentexec.android.core

import android.content.SharedPreferences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class TaskCheckpointBudgetTest {
    private val active = "active_task_json"
    private val local = "active_model_free_task_v1_json"
    private val limit = TaskStateStore.MAX_CHECKPOINT_ENCODED_CHARS
    // Simulate an earlier build which could persist an arbitrary encoded length.
    private val legacyJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private class CountingPreferences {
        val values = mutableMapOf<String, Any?>()
        var edits = 0
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getAll" -> values.toMap()
                "edit" -> {
                    edits++
                    val changes = mutableMapOf<String, Any?>()
                    val removals = mutableSetOf<String>()
                    Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java)
                    ) { proxy, op, args ->
                        when (op.name) {
                            "putString" -> { changes[args[0] as String] = args[1]; proxy }
                            "remove" -> { removals.add(args[0] as String); proxy }
                            "commit" -> { removals.forEach { values.remove(it) }; values.putAll(changes); true }
                            else -> error("Unexpected editor operation: ${op.name}")
                        }
                    }
                }
                else -> error("Unexpected preference operation: ${method.name}")
            }
        } as SharedPreferences
    }

    private fun state(goal: String = "small", modelFree: Boolean = true) = PersistedTaskState(
        goal = goal,
        workingMemory = AgentWorkingMemory(goal),
        updatedAtMs = 1L,
        checkpointId = "budget-test",
        modelFree = modelFree
    )

    @Test fun legitimateMaxEscapedDuplicatedGoalFitsSeparateParserBudget() {
        val goal = "\u0000".repeat(65_536)
        val current = state(goal)
        val fake = CountingPreferences()
        assertTrue(TaskStateStore.saveToPreferences(fake.prefs, current))
        val raw = fake.values[local] as String
        // Control code units are six encoded characters each; the same
        // maximum-length goal appears in both persisted and working memory.
        assertTrue(raw.length >= 2 * 6 * goal.length)
        assertTrue(raw.length < limit)
        assertTrue(raw.length > 65_536)
        assertEquals(current, TaskStateStore.loadFromPreferences(fake.prefs))
        assertNull(TaskStateStore.unreadableRecoveryFromPreferences(fake.prefs))
        assertTrue(TaskStateStore.retireFromPreferences(fake.prefs, current))
    }

    @Test fun exactBudgetSavesButOneMoreEncodedCharacterCannotMutatePriorCheckpoint() {
        val template = state().copy(stepHistory = listOf(""))
        val padding = limit - legacyJson.encodeToString(template).length
        assertTrue(padding > 0)
        val exact = template.copy(stepHistory = listOf("x".repeat(padding)))
        val oversized = template.copy(stepHistory = listOf("x".repeat(padding + 1)))
        assertEquals(limit, legacyJson.encodeToString(exact).length)
        assertEquals(limit + 1, legacyJson.encodeToString(oversized).length)
        val fake = CountingPreferences()
        assertTrue(TaskStateStore.saveToPreferences(fake.prefs, exact))
        val before = fake.values.toMap()
        val editsBefore = fake.edits
        var commitAttempted = false
        assertFalse(TaskStateStore.saveToPreferences(fake.prefs, oversized) {
            commitAttempted = true
            it.commit()
        })
        assertFalse(commitAttempted)
        assertEquals(editsBefore, fake.edits)
        assertEquals(before, fake.values)
        assertNull(TaskStateStore.cleanupRetryFromPreferences(fake.prefs))
        assertNull(TaskStateStore.unreadableRecoveryFromPreferences(fake.prefs))
        assertEquals(exact, TaskStateStore.loadFromPreferences(fake.prefs))
        assertTrue(TaskStateStore.retireFromPreferences(fake.prefs, exact))
    }

    @Test fun validAndMalformedOversizedOldSlotsRemainReadOnlyBeforeExplicitFileIsolation() {
        val ordinary = state(modelFree = false).copy(stepHistory = listOf("x".repeat(limit)))
        val modelFree = ordinary.copy(modelFree = true)
        val cases = listOf(
            Triple(active, legacyJson.encodeToString(ordinary), ordinary),
            Triple(local, legacyJson.encodeToString(modelFree), modelFree),
            // A valid former local checkpoint persisted in the legacy key
            // would normally be migrated on read; the budget must refuse it.
            Triple(active, legacyJson.encodeToString(modelFree), modelFree),
            Triple(active, "!".repeat(limit + 1), ordinary),
            Triple(local, "!".repeat(limit + 1), modelFree)
        )
        for ((slot, raw, attemptedOwner) in cases) {
            assertTrue(raw.length > limit)
            val fake = CountingPreferences().apply { values[slot] = raw }
            val before = fake.values.toMap()
            var mutationAttempted = false
            assertNull(TaskStateStore.loadFromPreferences(fake.prefs) {
                mutationAttempted = true
                it.commit()
            })
            val recovery = checkNotNull(TaskStateStore.unreadableRecoveryFromPreferences(fake.prefs))
            assertEquals(UnreadableTaskKind.ISOLATABLE, recovery.kind)
            val handle = checkNotNull(recovery.handleId)
            assertEquals(EmptyTaskSaveResult.UNREADABLE,
                TaskStateStore.saveIfEmptyToPreferences(fake.prefs, state("fresh")) {
                    mutationAttempted = true
                    it.commit()
                })
            assertFalse(TaskStateStore.saveToPreferences(fake.prefs, state("ordinary", false)) {
                mutationAttempted = true
                it.commit()
            })
            assertFalse(TaskStateStore.retireFromPreferences(fake.prefs, attemptedOwner) {
                mutationAttempted = true
                it.commit()
            })
            assertEquals(TaskQuarantineResult.CHANGED,
                TaskStateStore.quarantineUnreadableFromPreferences(fake.prefs, handle) {
                    mutationAttempted = true
                    it.commit()
                })
            assertFalse(mutationAttempted)
            assertEquals(0, fake.edits)
            assertEquals(before, fake.values)
            assertNull(TaskStateStore.cleanupRetryFromPreferences(fake.prefs))
            // Repeated reads still require explicit file isolation; no replay.
            assertNull(TaskStateStore.loadFromPreferences(fake.prefs))
            assertEquals(UnreadableTaskKind.ISOLATABLE,
                TaskStateStore.unreadableRecoveryFromPreferences(fake.prefs)?.kind)
        }
    }

    @Test fun oversizedFreshSaveLeavesEmptyStoreAndContextNullFallbackUnchanged() {
        val oversized = state().copy(stepHistory = listOf("x".repeat(limit)))
        val fake = CountingPreferences()
        var commitAttempted = false
        assertEquals(EmptyTaskSaveResult.UNCERTAIN,
            TaskStateStore.saveIfEmptyToPreferences(fake.prefs, oversized) {
                commitAttempted = true
                it.commit()
            })
        assertFalse(commitAttempted)
        assertEquals(0, fake.edits)
        assertTrue(fake.values.isEmpty())
        val prior = state("prior")
        // A prospective oversize rejection does not create a failed-write fence.
        assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmptyToPreferences(fake.prefs, prior))
        assertTrue(TaskStateStore.retireFromPreferences(fake.prefs, prior))
        TaskStateStore.clear(null)
        try {
            assertTrue(TaskStateStore.save(null, prior))
            assertFalse(TaskStateStore.save(null, oversized))
            assertEquals(prior, TaskStateStore.load(null))
        } finally {
            TaskStateStore.clear(null)
        }
    }
}
