package com.silentexec.android

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStopBoundaryTest {
    @Test
    fun controlRunReachesTheNextFakeActionAndFinishes() {
        val (actions, terminal) = runFixture(stopAfterFirst = false)
        assertEquals(listOf(ActionType.UI_BACK, ActionType.REPLY), actions)
        assertTrue(terminal is AgentTraceEvent.Finished && terminal.source == AgentCompletionSource.SIMULATED_REPLY)
    }

    @Test
    fun cancellationAfterFirstFakeActionDoesNotDispatchTheNextOne() {
        val (actions, terminal) = runFixture(stopAfterFirst = true)
        assertEquals(listOf(ActionType.UI_BACK), actions)
        assertEquals(AgentTraceEvent.Cancelled, terminal)
    }

    @Test
    fun reachingStepLimitDoesNotReportSuccess() {
        val terminal = terminalFor(
            """{"action":"ui_back","platform":"android","confidence":1.0}""",
            ActionExecutionResult.Success("fixture", verified = true)
        )
        assertTrue(terminal is AgentTraceEvent.Failed && terminal.message.contains("Step limit"))
    }

    @Test
    fun failedReplyCannotReportSuccess() {
        val terminal = terminalFor(
            """{"action":"reply","target":"fixture response","platform":"android","confidence":1.0}""",
            ActionExecutionResult.ExecutionFailed("fixture reply rejected")
        )
        assertTrue(terminal is AgentTraceEvent.Failed && terminal.message.contains("fixture reply rejected"))
    }

    private fun terminalFor(json: String, result: ActionExecutionResult): AgentTraceEvent {
        val events = mutableListOf<AgentTraceEvent>()
        var dispatches = 0
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { _, _ ->
                dispatches++
                result
            },
            customDecider = { json },
            maxSteps = 1,
            settleDelayMs = 0L
        ).run("Run one isolated fixture step") { events.add(it) }
        assertEquals(1, dispatches)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        return events.last()
    }

    private fun runFixture(stopAfterFirst: Boolean): Pair<List<ActionType>, AgentTraceEvent> {
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        var decisions = 0
        val agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { command, _ ->
                // Never instantiate an Android executor or grant any device permission.
                actions.add(command.action)
                ActionExecutionResult.Success("fixture", verified = true)
            },
            customDecider = {
                when (++decisions) {
                    1 -> """{"action":"ui_back","platform":"android","confidence":1.0}"""
                    2 -> """{"action":"reply","target":"fixture complete","platform":"android","confidence":1.0}"""
                    else -> error("Unexpected extra planning step")
                }
            },
            maxSteps = 3,
            settleDelayMs = 0L
        )
        agent.run("Run the isolated fixture") { event ->
            events.add(event)
            if (stopAfterFirst && event is AgentTraceEvent.Acted && event.step == 1) agent.cancel()
        }
        assertEquals(if (stopAfterFirst) 1 else 2, decisions)
        assertEquals(1, events.count {
            it is AgentTraceEvent.Finished || it is AgentTraceEvent.Failed || it == AgentTraceEvent.Cancelled
        })
        return actions to events.last()
    }
}
