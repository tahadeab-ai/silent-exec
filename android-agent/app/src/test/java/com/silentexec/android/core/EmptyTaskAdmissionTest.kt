package com.silentexec.android.core

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class EmptyTaskAdmissionTest {
    private val ordinary = "active_task_json"
    private val local = "active_model_free_task_v1_json"

    // No Android method runs in these JVM tests. Only the actual preferences
    // transaction protocol of TaskStateStore is emulated.
    private class FakePreferences {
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

    private fun task(id: String, modelFree: Boolean) = PersistedTaskState(
        goal = id, workingMemory = AgentWorkingMemory(id), checkpointId = id, modelFree = modelFree
    )

    @Test fun preservedOrdinaryAndModelFreeSlotsAndMalformedRawValue() {
        for (modelFree in listOf(false, true)) {
            val fake = FakePreferences()
            val existing = task("existing", modelFree)
            assertTrue(TaskStateStore.saveToPreferences(fake.prefs, existing))
            val snapshot = fake.values.toMap()
            val edits = fake.edits
            assertEquals(EmptyTaskSaveResult.OCCUPIED,
                TaskStateStore.saveIfEmptyToPreferences(fake.prefs, task("new", true)))
            assertEquals(snapshot, fake.values)
            assertEquals(edits, fake.edits)
            assertEquals(existing, TaskStateStore.loadFromPreferences(fake.prefs))
        }
        val malformed = FakePreferences().apply { values[ordinary] = 42 }
        assertEquals(EmptyTaskSaveResult.UNREADABLE,
            TaskStateStore.saveIfEmptyToPreferences(malformed.prefs, task("new", true)))
        assertEquals(mapOf(ordinary to 42), malformed.values)
        assertEquals(0, malformed.edits)
    }

    @Test fun simultaneousFreshAdmissionsHaveOneWinner() {
        val fake = FakePreferences()
        val start = CountDownLatch(1)
        val r1 = AtomicReference<EmptyTaskSaveResult>()
        val r2 = AtomicReference<EmptyTaskSaveResult>()
        val first = task("one", true)
        val second = task("two", true)
        val t1 = thread { start.await(); r1.set(TaskStateStore.saveIfEmptyToPreferences(fake.prefs, first)) }
        val t2 = thread { start.await(); r2.set(TaskStateStore.saveIfEmptyToPreferences(fake.prefs, second)) }
        start.countDown()
        t1.join(5000); t2.join(5000)
        assertFalse(t1.isAlive || t2.isAlive)
        assertEquals(setOf(EmptyTaskSaveResult.SAVED, EmptyTaskSaveResult.OCCUPIED), setOf(r1.get(), r2.get()))
        assertEquals(if (r1.get() == EmptyTaskSaveResult.SAVED) first else second,
            TaskStateStore.loadFromPreferences(fake.prefs))
        assertEquals(1, fake.edits)
    }

    @Test fun failedCommitFencesNewAdmissionUntilExplicitCleanup() {
        val fake = FakePreferences()
        val first = task("pending", true)
        try {
            assertEquals(EmptyTaskSaveResult.UNCERTAIN,
                TaskStateStore.saveIfEmptyToPreferences(fake.prefs, first) { it.commit(); false })
            val snapshot = fake.values.toMap()
            val edits = fake.edits
            val cleanup = TaskStateStore.cleanupRetryFromPreferences(fake.prefs)!!
            assertEquals(EmptyTaskSaveResult.UNCERTAIN,
                TaskStateStore.saveIfEmptyToPreferences(fake.prefs, task("second", true)))
            assertEquals(snapshot, fake.values)
            assertEquals(edits, fake.edits)
            assertEquals(cleanup, TaskStateStore.cleanupRetryFromPreferences(fake.prefs))
            assertEquals(TaskCleanupResult.CLEARED, TaskStateStore.retryCleanupFromPreferences(fake.prefs, cleanup))
            assertEquals(EmptyTaskSaveResult.SAVED,
                TaskStateStore.saveIfEmptyToPreferences(fake.prefs, task("second", true)))
            assertTrue(fake.values.containsKey(local))
        } finally {
            // Ensure even a failing assertion cannot leave the global store's
            // process-map fence set for unrelated tests.
            TaskStateStore.cleanupRetryFromPreferences(fake.prefs)?.let {
                TaskStateStore.retryCleanupFromPreferences(fake.prefs, it)
            }
        }
    }
}
