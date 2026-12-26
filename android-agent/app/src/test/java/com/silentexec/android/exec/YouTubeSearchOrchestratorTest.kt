package com.silentexec.android.exec

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ActionType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class YouTubeSearchOrchestratorTest {
    private val goal = "open YouTube and search for llms"
    private fun settings() = AppSettings().apply {
        language = "en"
        fastRouterEnabled = true
        inferenceSource = InferenceSource.OFFLINE
        executionMode = ExecutionMode.INTERACTIVE
    }

    @Test fun freshLiteralBypassesModelAndNeverClaimsSearchCompletion() {
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList(), "fixture-window") },
            customDecider = { error("The model must not be called") },
            fastLaunchForeground = { YouTubeSearchHarness.PACKAGE },
            youtubeSearchIntent = { cmd, _ ->
                calls++
                assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                assertEquals(YouTubeSearchHarness.PACKAGE, cmd.target)
                assertEquals("llms", ((cmd.args as JsonObject)["query"] as JsonPrimitive).content)
                true
            })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(1, calls)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("Search results were not verified"))
    }

    @Test fun driftStopsBeforeDispatchWithoutModelOrRecovery() {
        var observations = 0
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList(), "window-${++observations}") },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _ -> error("Stale window dispatched") })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(2, observations)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("no search was dispatched"))
    }

    @Test fun unavailableIntentNeverRetriesOrFallsBackToModel() {
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _ -> calls++; false })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(1, calls)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("no browser was opened"))
    }
}
