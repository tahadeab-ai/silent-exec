package com.silentexec.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.SilentExecAccessibilityService
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Actual Android persistence only. Synthetic observations and performers never touch another app. */
class CompactAgentGroundingStoreFixtureTest {
    @Test fun realCheckpointAdmissionRejectsUngroundedTargetsAndRetiresOnlyVerifiedRun() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("compactGroundingStoreFixture"))
        val target = inst.targetContext
        assertEquals("com.silentexec.android.debug", target.packageName)
        val automation = inst.uiAutomation
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun offline() {
            assertEquals("1", shell("settings get global airplane_mode_on"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            assertTrue(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
            assertTrue(shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
            assertNull(SilentExecAccessibilityService.get())
        }
        fun mark(stage: String) {
            inst.sendStatus(2, Bundle().apply { putString("compact_grounding_store", stage) })
        }
        fun config() = AppSettings().apply {
            language = "en"
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.INTERACTIVE
        }
        fun old(goal: String) = PersistedTaskState(
            goal = goal, workingMemory = AgentWorkingMemory(goal),
            stepHistory = listOf("Earlier synthetic action; outcome uncertain"),
            checkpointId = UUID.randomUUID().toString(), modelFree = false
        )
        fun fixture(seed: PersistedTaskState?, block: (Context, SharedPreferences, Map<String, *>, AtomicInteger) -> Unit) {
            // A unique real SharedPreferences file belongs only to this fixture.
            val name = "grounding_store_fixture_${UUID.randomUUID()}"
            val prefs = target.getSharedPreferences(name, Context.MODE_PRIVATE)
            assertTrue(prefs.all.isEmpty())
            val context = object : ContextWrapper(target) {
                override fun getSharedPreferences(nameIgnored: String?, mode: Int): SharedPreferences = prefs
            }
            val changes = AtomicInteger(0)
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> changes.incrementAndGet() }
            try {
                if (seed != null) {
                    assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmpty(context, seed))
                    assertEquals(seed, TaskStateStore.load(context))
                }
                inst.waitForIdleSync()
                val before = prefs.all.toMap()
                prefs.registerOnSharedPreferenceChangeListener(listener)
                block(context, prefs, before, changes)
            } finally {
                prefs.unregisterOnSharedPreferenceChangeListener(listener)
                target.deleteSharedPreferences(name)
            }
        }
        fun rejected(
            goal: String,
            seed: PersistedTaskState?,
            observation: ScreenObservation,
            proposed: String,
            requireOmittedRecord: String? = null,
            expectedFailure: String? = null
        ) {
            fixture(seed) { context, prefs, before, changes ->
                val events = mutableListOf<AgentTraceEvent>()
                var modelCalls = 0
                var dispatches = 0
                var omittedOnEveryPrompt = true
                AgentOrchestrator(
                    settings = config(), context = context, resumedCheckpoint = seed,
                    observer = ScreenObserver { observation },
                    screenControlAvailable = { true }, // synthetic observation capability, no device control.
                    customDecider = { prompt ->
                        modelCalls++
                        if (requireOmittedRecord != null)
                            omittedOnEveryPrompt = omittedOnEveryPrompt && !prompt.contains(requireOmittedRecord)
                        proposed
                    },
                    verifiedPerformer = { _, _ ->
                        dispatches++
                        ActionExecutionResult.Success("unexpected fixture dispatch", verified = true)
                    }, settleDelayMs = 0L
                ).run(goal) { events.add(it) }
                inst.waitForIdleSync()
                assertTrue("The model proposal must actually be parsed", modelCalls > 0 && events.any { it is AgentTraceEvent.Reasoned })
                assertTrue(omittedOnEveryPrompt)
                assertEquals(0, dispatches)
                val failure = events.last() as AgentTraceEvent.Failed
                if (expectedFailure != null) assertTrue(failure.message.contains(expectedFailure))
                assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.ConfirmRequired || it is AgentTraceEvent.Finished })
                assertEquals("No checkpoint write/clear callbacks for invalid proposals", 0, changes.get())
                assertEquals("Exact prior preference bytes must remain unchanged", before, prefs.all)
                assertEquals(seed, TaskStateStore.load(context))
            }
        }

        offline()
        val ids = (1..40).toSet()
        val rows = (1..40).map { "$it:${"x".repeat(31)}z(btn)" }
        rejected("Inspect synthetic fixture details " + "g".repeat(200), null,
            ScreenObservation("fixture.app", rows, indexedTargets = ids, clickableTargets = ids),
            """{"action":"ui_click","target":"#40"}""", requireOmittedRecord = rows.last())
        mark("omitted_id_no_checkpoint_or_action")

        val roleGoal = "Review the earlier synthetic field"
        val roleObservation = ScreenObservation("fixture.app", listOf("1:Button(btn)", "2:Field(input)"),
            indexedTargets = setOf(1, 2), clickableTargets = setOf(1), editableTargets = setOf(2))
        rejected(roleGoal, old(roleGoal), roleObservation,
            """{"action":"type","id":1,"text":"synthetic"}""")
        mark("role_mismatch_preserves_exact_old_checkpoint")

        val batchGoal = "Review earlier synthetic controls"
        rejected(batchGoal, old(batchGoal), roleObservation,
            """{"action":"batch_actions","batch":[{"action":"ui_click","target":"#1"}]}""",
            expectedFailure = "numeric UI IDs")
        mark("numeric_batch_preserves_exact_old_checkpoint")

        fixture(null) { context, prefs, before, changes ->
            assertTrue(before.isEmpty())
            val goal = "Inspect the synthetic first control"
            val events = mutableListOf<AgentTraceEvent>()
            val calls = mutableListOf<String?>()
            var observed = 0
            var modelCalls = 0
            var checkpointId: String? = null
            var current = roleObservation
            AgentOrchestrator(
                settings = config(), context = context,
                observer = ScreenObserver { observed++; current },
                screenControlAvailable = { true },
                customDecider = {
                    if (++modelCalls == 1) """{"steps":[{"action":"ui_click","target":"#1"},{"action":"ui_type","target":"old","args":{"field":"#2"}}]}"""
                    else """{"action":"done","target":"Synthetic fixture result"}"""
                },
                verifiedPerformer = { cmd, _ ->
                    calls += cmd.target
                    // The actual durable write and exact second observation must precede the only action.
                    assertTrue(observed >= 2)
                    val saved = checkNotNull(TaskStateStore.load(context))
                    assertEquals(goal, saved.goal)
                    assertFalse(saved.modelFree)
                    assertFalse(saved.checkpointId.isNullOrBlank())
                    assertTrue(prefs.all.isNotEmpty())
                    checkpointId = saved.checkpointId
                    current = ScreenObservation("fixture.app", listOf("3:Verified state(txt)"), indexedTargets = setOf(3),
                        clickableTargets = emptySet(), editableTargets = emptySet())
                    ActionExecutionResult.Success("synthetic verified action", verified = true)
                },
                settleDelayMs = 0L
            ).run(goal) { events.add(it) }
            inst.waitForIdleSync()
            assertEquals(listOf("#1"), calls)
            assertEquals(2, modelCalls)
            assertEquals(2, events.filterIsInstance<AgentTraceEvent.Reasoned>().size)
            assertEquals(1, events.filterIsInstance<AgentTraceEvent.Acted>().size)
            assertTrue(events.last() is AgentTraceEvent.Finished)
            assertNotNull(checkpointId)
            assertTrue("Actual preference change callbacks must prove persistence occurred", changes.get() > 0)
            assertNull(TaskStateStore.load(context))
            assertNull(TaskStateStore.cleanupRetry(context))
        }
        mark("valid_offered_once_durable_before_dispatch_and_no_stale_suffix")
        offline()
    }
}
