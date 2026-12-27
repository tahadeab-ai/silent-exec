package com.silentexec.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.YouTubeSearchHarness
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Synthetic handoffs only, with real disposable Android checkpoint storage. */
class YouTubeUnknownHandoffRetentionTest {
    private val compound = "open YouTube and search for llms and open First video"
    private val searchOnly = "open YouTube and search for llms"

    private enum class Outcome { NO_ACK, EXCEPTION, NOT_VISIBLE, VISIBLE, STOP_AFTER_CLAIM }

    private fun fixture(block: (Context) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "test_youtube_unknown_handoff_${UUID.randomUUID()}"
        val ctx = object : ContextWrapper(target) {
            override fun getSharedPreferences(nameIgnored: String?, mode: Int): SharedPreferences =
                target.getSharedPreferences(name, mode)
        }
        try { block(ctx) }
        finally { TaskStateStore.clear(ctx); target.deleteSharedPreferences(name) }
    }

    private fun settings() = AppSettings().apply {
        language = "en"
        fastRouterEnabled = true
        inferenceSource = InferenceSource.OFFLINE
        executionMode = ExecutionMode.INTERACTIVE
    }

    private fun run(agent: AgentOrchestrator, goal: String): List<AgentTraceEvent> {
        val events = mutableListOf<AgentTraceEvent>()
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(1, events.count { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished ||
            it == AgentTraceEvent.Cancelled })
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        return events
    }

    @Test fun possibleEffectsKeepExactOwnedRecordAndBlockReplay() = fixture { ctx ->
        for (goal in listOf(compound, searchOnly)) {
            for (outcome in Outcome.entries) {
                var calls = 0
                var modelCalls = 0
                var recorded: PersistedTaskState? = null
                lateinit var runner: AgentOrchestrator
                runner = AgentOrchestrator(
                    context = ctx,
                    settings = settings(),
                    observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
                    fastLaunchForeground = { if (outcome == Outcome.VISIBLE) YouTubeSearchHarness.PACKAGE else "" },
                    customDecider = { modelCalls++; error("No model on the one-shot route") },
                    youtubeSearchIntent = { _, _, admit ->
                        calls++
                        recorded = checkNotNull(TaskStateStore.load(ctx))
                        assertTrue(admit())
                        assertTrue(runner.mayHaveDispatchedYouTubeSearch())
                        when (outcome) {
                            Outcome.NO_ACK -> false
                            Outcome.EXCEPTION -> error("Synthetic adapter failure after admission")
                            Outcome.STOP_AFTER_CLAIM -> { runner.cancel(); false }
                            Outcome.NOT_VISIBLE, Outcome.VISIBLE -> true
                        }
                    }
                )
                val failure = run(runner, goal).last() as AgentTraceEvent.Failed
                assertEquals(1, calls)
                assertEquals(0, modelCalls)
                assertTrue(failure.message.contains("no automatic replay"))
                val saved = checkNotNull(recorded)
                assertEquals(goal, saved.goal)
                assertTrue(saved.modelFree)
                assertTrue(YouTubeSearchHarness.isNonReplayableCheckpoint(saved.goal, saved.modelFree))
                assertEquals(saved, TaskStateStore.load(ctx))

                // Neither a fresh request against the occupied record nor an
                // attempted explicit resume may send a second handoff.
                for (resume in listOf(null, saved)) {
                    val retry = AgentOrchestrator(
                        context = ctx, settings = settings(), resumedCheckpoint = resume,
                        observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
                        customDecider = { modelCalls++; error("No model retry") },
                        youtubeSearchIntent = { _, _, _ -> calls++; error("Unexpected replay") }
                    )
                    assertTrue(run(retry, goal).last() is AgentTraceEvent.Failed)
                    assertFalse(retry.mayHaveDispatchedYouTubeSearch())
                    assertEquals(1, calls)
                    assertEquals(0, modelCalls)
                    assertEquals(saved, TaskStateStore.load(ctx))
                }
                // Explicit fixture-only dismissal of this exact review record.
                assertTrue(TaskStateStore.clearIfCurrent(ctx, saved))
                assertNull(TaskStateStore.load(ctx))
            }
        }
    }

    @Test fun cleanNoClaimAndCancelledBeforeAdmissionRetireOwnRecord() = fixture { ctx ->
        for (cancel in listOf(false, true)) {
            var calls = 0
            var modelCalls = 0
            lateinit var runner: AgentOrchestrator
            runner = AgentOrchestrator(
                context = ctx, settings = settings(),
                observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
                customDecider = { modelCalls++; error("No model may run") },
                phaseObserver = { phase -> if (cancel && phase == AgentPhase.DISPATCH) runner.cancel() },
                youtubeSearchIntent = { _, _, _ -> calls++; assertNotNull(TaskStateStore.load(ctx)); false }
            )
            val terminal = run(runner, compound).last()
            if (cancel) assertEquals(AgentTraceEvent.Cancelled, terminal)
            else assertTrue((terminal as AgentTraceEvent.Failed).message.contains("no browser was opened"))
            assertEquals(if (cancel) 0 else 1, calls)
            assertEquals(0, modelCalls)
            assertFalse(runner.mayHaveDispatchedYouTubeSearch())
            assertNull(TaskStateStore.load(ctx))
        }
    }

    @Test fun stopDuringInitialObservationIsCancellationEvenWithBlankScreen() = fixture { ctx ->
        val phases = mutableListOf<AgentPhase>()
        var modelCalls = 0
        var calls = 0
        lateinit var runner: AgentOrchestrator
        runner = AgentOrchestrator(
            context = ctx, settings = settings(),
            observer = ScreenObserver { runner.cancel(); ScreenObservation("", emptyList()) },
            phaseObserver = { phases.add(it) },
            customDecider = { modelCalls++; error("Cancelled request must not infer") },
            youtubeSearchIntent = { _, _, _ -> calls++; error("Cancelled request must not dispatch") }
        )
        assertEquals(AgentTraceEvent.Cancelled, run(runner, compound).last())
        assertEquals(listOf(AgentPhase.OBSERVING), phases)
        assertEquals(0, modelCalls)
        assertEquals(0, calls)
        assertFalse(runner.mayHaveDispatchedYouTubeSearch())
        assertNull(TaskStateStore.load(ctx))
    }
}
