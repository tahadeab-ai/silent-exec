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

    @Test
    fun changedScreenDiscardsOldElementIdAndReplansBeforeDispatch() {
        val targets = mutableListOf<String>()
        val events = mutableListOf<AgentTraceEvent>()
        var screenChanged = false
        var decisions = 0
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver {
                if (screenChanged) ScreenObservation("fixture", listOf("[2] b:Current target"))
                else ScreenObservation("fixture", listOf("[1] b:Expired target"))
            },
            verifiedPerformer = { command, _ ->
                if (command.action == ActionType.UI_CLICK) targets.add(command.target.orEmpty())
                ActionExecutionResult.Success("fixture", verified = true)
            },
            customDecider = { prompt ->
                when (++decisions) {
                    1 -> {
                        screenChanged = true
                        """{"action":"tap","id":1}"""
                    }
                    2 -> {
                        assertTrue(prompt.contains("Choose a fresh target from the latest UI"))
                        """{"action":"tap","id":2}"""
                    }
                    3 -> """{"action":"reply","target":"fixture complete"}"""
                    else -> error("Unexpected extra planning step")
                }
            },
            maxSteps = 3,
            settleDelayMs = 0L
        ).run("Select the current test item") { events.add(it) }
        assertEquals(listOf("#2"), targets)
        assertEquals(listOf(2, 3), events.filterIsInstance<AgentTraceEvent.Acted>().map { it.step })
        val terminal = events.last()
        assertTrue(terminal is AgentTraceEvent.Finished && terminal.source == AgentCompletionSource.SIMULATED_REPLY)
    }

    @Test
    fun foregroundSwitchRejectsAnIdenticalElementInAnotherApp() {
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        var foreground = "fixture.intended"
        var decisions = 0
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation(foreground, listOf("[1] b:Continue")) },
            verifiedPerformer = { command, _ ->
                actions.add(command.action)
                ActionExecutionResult.Success("fixture reply", verified = true)
            },
            customDecider = { prompt ->
                when (++decisions) {
                    1 -> {
                        // A foreground change during planning can reuse the same label and ID.
                        foreground = "fixture.unrelated"
                        """{"action":"tap","id":1}"""
                    }
                    2 -> {
                        assertTrue(prompt.contains("Choose a fresh target from the latest UI"))
                        """{"action":"reply","target":"The foreground app changed"}"""
                    }
                    else -> error("Unexpected extra planning step")
                }
            },
            maxSteps = 3,
            settleDelayMs = 0L
        ).run("Select Continue in the intended fixture") { events.add(it) }
        assertEquals(2, decisions)
        assertEquals(listOf(ActionType.REPLY), actions)
        val terminal = events.last()
        assertTrue(terminal is AgentTraceEvent.Finished && terminal.source == AgentCompletionSource.SIMULATED_REPLY)
    }

    @Test
    fun absentIdOnUnchangedScreenIsNotDispatched() {
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        var decisions = 0
        var recoveryPrompt: String? = null
        AgentOrchestrator(
            settings = AppSettings().apply { language = "en"; executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver {
                ScreenObservation("fixture", listOf("2:Current target(btn)"), indexedTargets = setOf(2))
            },
            verifiedPerformer = { command, _ ->
                actions.add(command.action)
                ActionExecutionResult.Success("fixture", verified = true)
            },
            customDecider = { prompt ->
                when (++decisions) {
                    1 -> """{"action":"tap","id":7}"""
                    2 -> {
                        // Capture instead of asserting inside the callback:
                        // the runtime treats callback exceptions as inference failure.
                        recoveryPrompt = prompt
                        """{"action":"reply","target":"fixture recovered"}"""
                    }
                    else -> error("Unexpected extra planning step")
                }
            },
            maxSteps = 2,
            settleDelayMs = 0L
        ).run("Inspect the current test screen") { events.add(it) }
        // The absent target was also never offered in the grounded prompt.
        // A different, safe non-UI reply remains an allowed recovery.
        assertEquals(2, decisions)
        assertTrue(checkNotNull(recoveryPrompt).contains("That element ID was not offered in the model prompt."))
        assertEquals(listOf(ActionType.REPLY), actions)
        assertEquals(listOf(ActionType.REPLY), events.filterIsInstance<AgentTraceEvent.Acted>().map { it.command.action })
        assertTrue(events.none { it is AgentTraceEvent.Failed || it == AgentTraceEvent.Cancelled })
        val terminal = events.last() as AgentTraceEvent.Finished
        assertEquals(AgentCompletionSource.SIMULATED_REPLY, terminal.source)
        assertEquals("fixture recovered", terminal.summary)
    }

    @Test
    fun readOnlyElementRejectsClicksWithoutDispatch() {
        val events = mutableListOf<AgentTraceEvent>()
        var decisions = 0
        var dispatches = 0
        AgentOrchestrator(
            settings = AppSettings().apply { language = "en"; executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver {
                ScreenObservation("fixture", listOf("2:Result ready(txt)"),
                    indexedTargets = setOf(2), clickableTargets = emptySet())
            },
            verifiedPerformer = { _, _ ->
                dispatches++
                ActionExecutionResult.Success("unexpected dispatch", verified = true)
            },
            customDecider = { prompt ->
                when (++decisions) {
                    1 -> """{"action":"tap","id":2}"""
                    2 -> {
                        assertTrue(prompt.contains("not a clickable element"))
                        // A different spelling/confidence still targets the
                        // same rejected read-only element on this unchanged screen.
                        """{"action":"ui_click","target":"[2]","confidence":0.99}"""
                    }
                    else -> error("Repeated rejected target should have stopped")
                }
            },
            maxSteps = 6,
            settleDelayMs = 0L
        ).run("Read the synthetic result") { events.add(it) }
        // No click, Back, Home or other action was dispatched, and neither an
        // unchanged screen nor the repeated model proposal is verified success.
        assertEquals(0, dispatches)
        assertEquals(2, decisions)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        val failure = events.last() as AgentTraceEvent.Failed
        assertEquals(2, failure.step)
        assertTrue(failure.message.contains("the same action was proposed again on an unchanged screen"))
        assertTrue(failure.message.contains("No repeat action was dispatched"))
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
