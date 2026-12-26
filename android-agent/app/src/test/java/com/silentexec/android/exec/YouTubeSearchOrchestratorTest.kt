package com.silentexec.android.exec

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AgentPhase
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
        val phases = mutableListOf<AgentPhase>()
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList(), "fixture-window") },
            customDecider = { error("The model must not be called") },
            fastLaunchForeground = { YouTubeSearchHarness.PACKAGE },
            phaseObserver = { phases.add(it) },
            youtubeSearchIntent = { cmd, _, admit ->
                assertTrue(admit())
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
        assertEquals(listOf(AgentPhase.OBSERVING, AgentPhase.APPROVAL, AgentPhase.OBSERVING,
            AgentPhase.DISPATCH, AgentPhase.VERIFYING), phases)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("Search results were not verified"))
    }

    @Test fun driftStopsBeforeDispatchWithoutModelOrRecovery() {
        var observations = 0
        val phases = mutableListOf<AgentPhase>()
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList(), "window-${++observations}") },
            customDecider = { error("The model must not be called") },
            phaseObserver = { phases.add(it) },
            youtubeSearchIntent = { _, _, _ -> error("Stale window dispatched") })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(2, observations)
        assertEquals(listOf(AgentPhase.OBSERVING, AgentPhase.APPROVAL, AgentPhase.OBSERVING), phases)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("no search was dispatched"))
    }

    @Test fun unavailableIntentNeverRetriesOrFallsBackToModel() {
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _, _ -> calls++; false })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(1, calls)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("no browser was opened"))
    }
    @Test fun cancellationBeforeDispatchNeverRecordsDispatchOrVerification() {
        var observations = 0
        val phases = mutableListOf<AgentPhase>()
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver {
                if (++observations == 2) agent.cancel()
                ScreenObservation("fixture.host", emptyList(), "fixture-window")
            },
            customDecider = { error("The model must not be called") },
            phaseObserver = { phases.add(it) },
            youtubeSearchIntent = { _, _, _ -> error("Cancelled search dispatched") })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertTrue(events.last() == AgentTraceEvent.Cancelled)
        assertEquals(listOf(AgentPhase.OBSERVING, AgentPhase.APPROVAL, AgentPhase.OBSERVING), phases)
    }

    @Test fun stopDuringDispatchPhaseNeverInvokesAdapter() {
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        val phases = mutableListOf<AgentPhase>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
            customDecider = { error("The model must not be called") },
            phaseObserver = { phase -> phases.add(phase); if (phase == AgentPhase.DISPATCH) agent.cancel() },
            youtubeSearchIntent = { _, _, _ -> calls++; true })
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        assertEquals(0, calls)
        assertEquals(AgentTraceEvent.Cancelled, events.last())
        assertTrue(AgentPhase.DISPATCH in phases)
        assertFalse(AgentPhase.VERIFYING in phases)
        assertFalse(agent.mayHaveDispatchedYouTubeSearch())
    }

    @Test fun stopDuringAdapterResolutionRejectsHandoffAndNeverRetries() {
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _, admit ->
                calls++
                agent.cancel()
                assertFalse(admit())
                false
            })
        agent.run(goal) { events.add(it) }
        assertEquals(1, calls)
        assertEquals(AgentTraceEvent.Cancelled, events.last())
        assertFalse(agent.mayHaveDispatchedYouTubeSearch())
    }

    @Test fun stopAfterHandoffReportsUnverifiedRatherThanNoDispatch() {
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _, admit ->
                assertFalse(agent.mayHaveDispatchedYouTubeSearch())
                assertTrue(admit())
                agent.cancel()
                assertTrue(agent.mayHaveDispatchedYouTubeSearch())
                true
            })
        agent.run(goal) { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("Search dispatched"))
        assertTrue(events.none { it is AgentTraceEvent.Finished })
    }
    @Test fun stopAfterHandoffWithoutAcknowledgementIsUncertain() {
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList()) },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _, admit ->
                assertFalse(agent.mayHaveDispatchedYouTubeSearch())
                assertTrue(admit())
                agent.cancel()
                assertTrue(agent.mayHaveDispatchedYouTubeSearch())
                false
            })
        agent.run(goal) { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("dispatch is uncertain"))
        assertTrue(events.none { it == AgentTraceEvent.Cancelled })
    }
    @Test fun driftDuringResolutionRejectsFinalHandoff() {
        var observations = 0
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.host", emptyList(),
                if (++observations >= 3) "new-window" else "old-window") },
            customDecider = { error("The model must not be called") },
            youtubeSearchIntent = { _, _, admit -> assertFalse(admit()); false })
        agent.run(goal) { events.add(it) }
        assertEquals(3, observations)
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("no search was dispatched"))
    }
}
