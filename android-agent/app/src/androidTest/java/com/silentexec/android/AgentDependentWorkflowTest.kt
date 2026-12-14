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

class AgentDependentWorkflowTest {
    @Test
    fun dependentStepsRecoverFromMissingTargetAndReadFixtureResult() =
        runDependentFixture(stopDuringRecovery = false)

    @Test
    fun stoppingAfterAMissingTargetSkipsDependentRecoveryAndReply() =
        runDependentFixture(stopDuringRecovery = true)

    private fun runDependentFixture(stopDuringRecovery: Boolean) {
        var screen = "Start"
        var turn = 0
        val dispatched = mutableListOf<String>()
        val trace = mutableListOf<AgentTraceEvent>()

        fun observedElements(): List<String> = when (screen) {
            "Start" -> listOf("[1] b:Items")
            "Catalog" -> listOf("[2] b:Available item")
            "Details" -> listOf("[3] t:Fixture result GREEN-742")
            else -> error("Unexpected fixture screen")
        }
        fun click(target: String) = """{"action":"ui_click","target":"$target","platform":"android","confidence":1.0}"""
        val agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("isolated.fixture", observedElements()) },
            customDecider = { prompt ->
                when (++turn) {
                    1 -> {
                        assertTrue(prompt.contains("Items"))
                        click("#1")
                    }
                    2 -> {
                        assertTrue(prompt.contains("Available item"))
                        click("#9")
                    }
                    3 -> {
                        assertTrue(prompt.contains("TargetNotFound"))
                        assertTrue(prompt.contains("Available item"))
                        click("#2")
                    }
                    4 -> {
                        assertTrue(prompt.contains("GREEN-742"))
                        """{"action":"reply","target":"GREEN-742","platform":"android","confidence":1.0}"""
                    }
                    else -> error("Unexpected extra planning step")
                }
            },
            verifiedPerformer = { command, _ ->
                // No Android executor, providers, external apps, or real data.
                val target = command.target.orEmpty()
                dispatched.add(target)
                when {
                    command.action == ActionType.UI_CLICK && screen == "Start" && target == "#1" -> {
                        screen = "Catalog"
                        ActionExecutionResult.Success("fixture catalog", verified = true)
                    }
                    command.action == ActionType.UI_CLICK && screen == "Catalog" && target == "#9" ->
                        ActionExecutionResult.TargetNotFound("#9")
                    command.action == ActionType.UI_CLICK && screen == "Catalog" && target == "#2" -> {
                        screen = "Details"
                        ActionExecutionResult.Success("fixture details", verified = true)
                    }
                    command.action == ActionType.REPLY && screen == "Details" && target == "GREEN-742" ->
                        ActionExecutionResult.Success(target, verified = true)
                    else -> error("Unexpected action in fixture: ${command.action} / $target at $screen")
                }
            },
            settleDelayMs = 0L,
            maxSteps = 6
        )
        agent.run("Open fixture items, recover missing selection, and report the detail marker") { event ->
            trace.add(event)
            if (stopDuringRecovery && event is AgentTraceEvent.Acted && event.step == 2 && !event.result.success) {
                agent.cancel()
            }
        }
        if (stopDuringRecovery) {
            assertEquals(2, turn)
            assertEquals(listOf("#1", "#9"), dispatched)
            assertEquals(listOf(true, false), trace.filterIsInstance<AgentTraceEvent.Acted>().map { it.result.success })
            assertEquals(AgentTraceEvent.Cancelled, trace.last())
            assertTrue(trace.none { it is AgentTraceEvent.Finished || it is AgentTraceEvent.Failed })
            return
        }
        assertEquals(listOf("#1", "#9", "#2", "GREEN-742"), dispatched)
        assertEquals(listOf(true, false, true, true), trace.filterIsInstance<AgentTraceEvent.Acted>().map { it.result.success })
        val finished = trace.filterIsInstance<AgentTraceEvent.Finished>().single()
        assertEquals("GREEN-742", finished.summary)
        assertEquals(AgentCompletionSource.SIMULATED_REPLY, finished.source)
        assertTrue(trace.none { it is AgentTraceEvent.Failed || it == AgentTraceEvent.Cancelled })
    }
}
