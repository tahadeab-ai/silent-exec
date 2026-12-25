package com.silentexec.android.core

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.CompressedUiElement
import com.silentexec.android.exec.IndexedPlanningWindow
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.*
import org.junit.Test

/** Real app-private preferences with injected commit acknowledgment faults and synthetic UI only. */
class TaskCheckpointFaultFixtureTest {
    @Test fun failedWriteAndRetirementNeverAuthorizeAdditionalOrStaleDispatch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("taskCheckpointFaultFixture"))
        assertEquals("com.silentexec.android.debug", context.packageName)
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertNull(connectivity.activeNetwork)
        val goal = "Open WhatsApp and search for Ahmad"
        val prefs = context.getSharedPreferences("fixture_checkpoint_fault", Context.MODE_PRIVATE)
        check(prefs.edit().clear().commit())
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("task_checkpoint_fault", value) })
        fun settings() = AppSettings().apply {
            language = "en"
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.INTERACTIVE
        }
        // Real app-private SharedPreferences; reject an explicit commit
        // before applying it so the older durable checkpoint remains. Unit
        // tests separately cover false acknowledgments after map mutation.
        class FaultPrefs(private val delegate: SharedPreferences, private val failAt: Int?) : SharedPreferences by delegate {
            var commits = 0
                private set
            override fun edit(): SharedPreferences.Editor {
                val editor = delegate.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun remove(key: String?): SharedPreferences.Editor {
                        editor.remove(key)
                        return this
                    }
                    override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        commits++
                        if (commits == failAt) return false
                        return editor.commit()
                    }
                }
            }
        }
        fun owner(store: FaultPrefs): Context = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = store
        }
        val pkg = "com.whatsapp"
        fun screen(field: Boolean, value: String = ""): ScreenObservation {
            val element = CompressedUiElement(1, "View", if (field) value else "Search", 10, 20,
                !field, field, false, false, false, false,
                "$pkg:id/${if (field) "search_src_text" else "menuitem_search"}")
            return ScreenObservation(
                packageName = pkg,
                elements = listOf(element.formatUltraCompact()),
                indexedTargets = setOf(1),
                clickableTargets = if (field) emptySet() else setOf(1),
                editableTargets = if (field) setOf(1) else emptySet(),
                planningWindow = IndexedPlanningWindow(pkg, 9, 1, listOf(element)),
                exactSearchFieldText = if (field) value else null
            )
        }
        try {
            val failingWrite = FaultPrefs(prefs, failAt = 2)
            val writer = owner(failingWrite)
            var foreground = ScreenObservation(context.packageName, emptyList())
            var actions = 0
            lateinit var durable: PersistedTaskState
            val failedWrite = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = settings(),
                observer = ScreenObserver { foreground },
                verifiedPerformer = { command, _ ->
                    assertEquals(ActionType.OPEN_ANDROID_APP, command.action)
                    assertEquals(pkg, command.target)
                    actions++
                    durable = checkNotNull(TaskStateStore.load(writer))
                    assertTrue(durable.modelFree)
                    foreground = screen(field = false)
                    ActionExecutionResult.Success("Synthetic launch only; no external app", true)
                },
                customDecider = { error("Deterministic search unexpectedly used model") },
                context = writer,
                deterministicSearchEnabled = true,
                settleDelayMs = 0L
            ).run(goal) { failedWrite += it }
            assertEquals(2, failingWrite.commits)
            assertEquals(1, actions)
            assertTrue((failedWrite.last() as AgentTraceEvent.Failed).message.contains("No further action"))
            assertNull(TaskStateStore.load(writer))
            assertTrue(prefs.all.isNotEmpty())
            // Test-only cleanup of the actual previously acknowledged raw token.
            assertTrue(TaskStateStore.retireFromPreferences(prefs, durable))
            assertTrue(prefs.all.isEmpty())
            mark("failed_second_write_no_additional_dispatch_old_token_retirable")

            fun runFinal(store: FaultPrefs, replaceAtDispatch: PersistedTaskState? = null):
                Pair<PersistedTaskState, List<AgentTraceEvent>> {
                val ctx = owner(store)
                var observation = screen(field = true)
                var dispatched = 0
                lateinit var acknowledged: PersistedTaskState
                val events = mutableListOf<AgentTraceEvent>()
                AgentOrchestrator(
                    settings = settings(),
                    observer = ScreenObserver { observation },
                    verifiedPerformer = { command, _ ->
                        assertEquals(ActionType.UI_TYPE, command.action)
                        assertEquals("Ahmad", command.target)
                        dispatched++
                        acknowledged = checkNotNull(TaskStateStore.load(ctx))
                        observation = screen(field = true, value = "Ahmad")
                        replaceAtDispatch?.let { assertTrue(TaskStateStore.saveToPreferences(prefs, it)) }
                        ActionExecutionResult.Success("Synthetic exact indexed input", true)
                    },
                    customDecider = { error("Deterministic search unexpectedly used model") },
                    context = ctx,
                    deterministicSearchEnabled = true,
                    settleDelayMs = 0L
                ).run(goal) { events += it }
                assertEquals(1, dispatched)
                assertTrue(events.none { it is AgentTraceEvent.Finished })
                assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("screen state was verified"))
                assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("checkpoint cleanup is uncertain"))
                return acknowledged to events
            }

            val failingClear = FaultPrefs(prefs, failAt = 2)
            val (verifiedOwner, _) = runFinal(failingClear)
            assertEquals(2, failingClear.commits)
            assertNull(TaskStateStore.loadFromPreferences(prefs))
            assertTrue(prefs.all.isNotEmpty())
            assertTrue(TaskStateStore.retireFromPreferences(prefs, verifiedOwner))
            assertTrue(prefs.all.isEmpty())
            mark("verified_effect_clear_false_reported_uncertain_not_finished")

            val newer = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = "newer-fixture", modelFree = true)
            val staleClear = FaultPrefs(prefs, failAt = null)
            val (oldOwner, _) = runFinal(staleClear, replaceAtDispatch = newer)
            assertNotEquals(oldOwner.checkpointId, newer.checkpointId)
            assertEquals(1, staleClear.commits) // No attempted remove of newer token.
            assertEquals(newer, TaskStateStore.loadFromPreferences(prefs))
            assertTrue(TaskStateStore.retireFromPreferences(prefs, newer))
            assertNull(connectivity.activeNetwork)
            mark("stale_terminal_owner_preserves_newer_checkpoint")
        } finally {
            // Reset the singleton's test-only fence and remove isolated prefs.
            val cleanup = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = "cleanup-fixture", modelFree = true)
            TaskStateStore.saveToPreferences(prefs, cleanup)
            TaskStateStore.retireFromPreferences(prefs, cleanup)
            prefs.edit().clear().commit()
        }
    }
}
