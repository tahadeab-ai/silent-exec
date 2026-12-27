package com.silentexec.android.exec

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.nlp.InferenceEngine
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AgentInferenceStepDeadlineTest {
    private fun nanos(ms: Long) = TimeUnit.MILLISECONDS.toNanos(ms)

    @Test fun monotonicRemainingBudgetNeverRestartsForRepair() {
        for (limit in listOf(90_000L, 120_000L)) {
            var clock = -nanos(5_000)
            val start = clock
            val deadline = AgentInferenceStepDeadline(limit) { clock }
            assertEquals(limit, deadline.remainingMillis())
            clock = start + nanos(60_000)
            assertEquals(limit - 60_000, deadline.remainingMillis())
            assertFalse(deadline.isExpired())
            clock = start + nanos(limit - 1)
            assertEquals(1L, deadline.remainingMillis())
            clock = start + nanos(limit) - 1
            assertEquals(0L, deadline.remainingMillis())
            assertFalse(deadline.isExpired()) // Sub-ms time may finish, but not admit another wait.
            clock = start + nanos(limit)
            assertEquals(0L, deadline.remainingMillis())
            assertTrue(deadline.isExpired())
            clock += nanos(5_000)
            assertEquals(0L, deadline.remainingMillis())
            assertTrue(deadline.isExpired())
        }
    }

    private class FakeClock(var value: Long = 0L) {
        var advanceAfterRead: Long? = null
        var interruptAfterRead = false
        val scheduledSamples = ArrayDeque<Long>()
        fun read(): Long {
            if (scheduledSamples.isNotEmpty()) value = scheduledSamples.removeFirst()
            val sampled = value
            advanceAfterRead?.let { value = it; advanceAfterRead = null }
            if (interruptAfterRead) {
                interruptAfterRead = false
                Thread.currentThread().interrupt()
            }
            return sampled
        }
    }
    private data class Result(
        val prompts: List<String>,
        val actions: List<ActionType>,
        val events: List<AgentTraceEvent>
    )

    private fun exercise(
        indexed: Boolean,
        clock: FakeClock,
        maxSteps: Int = 1,
        decide: (AgentOrchestrator, Int) -> String
    ): Result {
        val prompts = mutableListOf<String>()
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var runner: AgentOrchestrator
        runner = AgentOrchestrator(
            settings = AppSettings().apply { language = "en"; executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver {
                ScreenObservation("fixture.smoke", listOf("2:Result ready(txt)"),
                    indexedTargets = if (indexed) setOf(2) else null,
                    clickableTargets = if (indexed) emptySet() else null)
            },
            verifiedPerformer = { command, _ ->
                actions.add(command.action)
                ActionExecutionResult.Success("synthetic", verified = true)
            },
            customDecider = { prompt -> prompts.add(prompt); decide(runner, prompts.size) },
            maxSteps = maxSteps,
            settleDelayMs = 0L,
            inferenceClockNanos = clock::read
        )
        runner.run("Read the visible fixture status") { events.add(it) }
        return Result(prompts, actions, events)
    }

    private fun assertDeadlineStop(result: Result, calls: Int) {
        assertEquals(calls, result.prompts.size)
        assertTrue(result.actions.isEmpty())
        assertTrue(result.events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        val failed = result.events.last() as AgentTraceEvent.Failed
        assertEquals(1, failed.step)
        assertTrue(failed.message.contains("The inference time budget expired"))
        assertTrue(failed.message.contains("No further action was dispatched"))
    }

    @Test fun malformedOutputCanRepairOnceWithinOriginalBudgetOnBothPromptPaths() {
        for (indexed in listOf(false, true)) {
            val clock = FakeClock()
            val result = exercise(indexed, clock) { _, call ->
                when (call) {
                    1 -> { clock.value = nanos(60_000); "malformed output" }
                    2 -> { clock.value = nanos(89_999); """{"action":"reply","target":"ready"}""" }
                    else -> error("Unexpected extra repair")
                }
            }
            assertEquals(2, result.prompts.size)
            assertTrue(result.prompts[1].contains("Previous output was invalid"))
            assertEquals(listOf(ActionType.REPLY), result.actions)
            val finished = result.events.last() as AgentTraceEvent.Finished
            assertEquals(AgentCompletionSource.SIMULATED_REPLY, finished.source)
            assertEquals("ready", finished.summary)
        }
    }

    @Test fun exhaustedOrSubMillisecondBudgetNeverStartsRepair() {
        for (indexed in listOf(false, true)) {
            for (elapsed in listOf(nanos(90_000) - 1, nanos(90_000), nanos(95_000))) {
                val clock = FakeClock()
                val result = exercise(indexed, clock) { _, call ->
                    assertEquals(1, call)
                    clock.value = elapsed
                    "malformed output"
                }
                assertDeadlineStop(result, 1)
            }
        }
    }

    @Test fun validInitialResultReturnedAtDeadlineCannotDispatch() {
        val clock = FakeClock()
        val result = exercise(true, clock) { _, _ ->
            clock.value = nanos(90_000)
            """{"action":"reply","target":"ready"}"""
        }
        assertDeadlineStop(result, 1)
    }

    @Test fun validRepairReturnedAtDeadlineCannotDispatch() {
        val clock = FakeClock()
        val result = exercise(true, clock) { _, call ->
            if (call == 1) {
                clock.value = nanos(89_000)
                "malformed output"
            } else {
                clock.value = nanos(90_000)
                """{"action":"reply","target":"ready"}"""
            }
        }
        assertDeadlineStop(result, 2)
    }

    @Test fun validInitialOrRepairParsingCannotCrossOriginalDeadline() {
        for (repair in listOf(false, true)) {
            val clock = FakeClock()
            val result = exercise(true, clock) { _, call ->
                if (repair && call == 1) {
                    clock.value = nanos(60_000)
                    "malformed output"
                } else {
                    // The raw-result boundary sees unexpired time. The next
                    // monotonic sample after parsing is exactly the deadline.
                    clock.value = nanos(89_999)
                    clock.advanceAfterRead = nanos(90_000)
                    """{"action":"reply","target":"ready"}"""
                }
            }
            assertDeadlineStop(result, if (repair) 2 else 1)
        }
    }

    @Test fun interruptionWhileParsingTakesPrecedenceOverExpiredBudget() {
        val clock = FakeClock()
        try {
            val result = exercise(true, clock) { _, _ ->
                clock.value = nanos(89_999)
                clock.advanceAfterRead = nanos(90_000)
                clock.interruptAfterRead = true
                """{"action":"reply","target":"ready"}"""
            }
            assertEquals(1, result.prompts.size)
            assertTrue(result.actions.isEmpty())
            assertEquals(AgentTraceEvent.Cancelled, result.events.last())
            assertTrue(result.events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished })
        } finally {
            // Do not leak the deliberately injected flag to the JUnit worker.
            Thread.interrupted()
        }
    }

    @Test fun cancellationAtDeadlineTakesPrecedenceAndNeverRepairs() {
        val clock = FakeClock()
        val result = exercise(true, clock) { runner, _ ->
            clock.value = nanos(90_000)
            runner.cancel()
            "malformed output"
        }
        assertEquals(1, result.prompts.size)
        assertTrue(result.actions.isEmpty())
        assertEquals(AgentTraceEvent.Cancelled, result.events.last())
        assertTrue(result.events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished })
    }

    @Test fun cancellationDuringRepairTakesPrecedenceAtDeadline() {
        val clock = FakeClock()
        val result = exercise(false, clock) { runner, call ->
            if (call == 1) {
                clock.value = nanos(60_000)
                "malformed output"
            } else {
                clock.value = nanos(90_000)
                runner.cancel()
                """{"action":"reply","target":"ready"}"""
            }
        }
        assertEquals(2, result.prompts.size)
        assertTrue(result.actions.isEmpty())
        assertEquals(AgentTraceEvent.Cancelled, result.events.last())
        assertTrue(result.events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished })
    }

    @Test fun callerBudgetCanExpireBetweenInitialCheckAndSubmission() {
        val clock = FakeClock()
        clock.scheduledSamples.addAll(listOf(0L, nanos(89_999), nanos(90_000)))
        val result = exercise(true, clock) { _, _ -> error("Expired initial request was admitted") }
        assertDeadlineStop(result, 0)
    }

    @Test fun callerBudgetCanExpireBetweenRepairCheckAndSubmission() {
        val clock = FakeClock()
        val result = exercise(false, clock) { _, call ->
            assertEquals(1, call)
            // Raw result, repair's caller check, and the repair admission
            // check observe the same monotonically diminishing budget.
            clock.scheduledSamples.addAll(listOf(nanos(60_000), nanos(89_999), nanos(90_000)))
            "malformed output"
        }
        assertDeadlineStop(result, 1)
    }

    @Test fun interruptedBeforeInitialSubmissionNeverCallsInference() {
        val clock = FakeClock()
        clock.interruptAfterRead = true // The initial deadline's start sample.
        try {
            val result = exercise(true, clock) { _, _ -> error("Interrupted initial request was admitted") }
            assertTrue(result.prompts.isEmpty())
            assertTrue(result.actions.isEmpty())
            assertEquals(AgentTraceEvent.Cancelled, result.events.last())
            assertTrue(result.events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished })
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun interruptionDuringMalformedParseCannotSubmitRepair() {
        val clock = FakeClock()
        try {
            val result = exercise(true, clock) { _, call ->
                assertEquals(1, call)
                clock.value = nanos(60_000)
                clock.interruptAfterRead = true
                "malformed output"
            }
            assertEquals(1, result.prompts.size)
            assertTrue(result.actions.isEmpty())
            assertEquals(AgentTraceEvent.Cancelled, result.events.last())
            assertTrue(result.events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished })
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun workerQueueDelayAndEnginePreflightCannotAdmitExpiredInference() {
        // 1: worker's first admission check.
        // 3: final engine preflight after the worker and decideNextJson checks.
        for (expireOnWorkerRead in listOf(1, 3)) {
            val now = AtomicLong(0L)
            val workerReads = AtomicInteger(0)
            val engineCalls = AtomicInteger(0)
            val engine = object : InferenceEngine {
                override val engineName = "fixture-no-model"
                override fun isLoaded() = true
                override fun setModelFile(modelFile: File?, threads: Int) = Unit
                override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (kotlin.Result<Unit>) -> Unit): Unit =
                    error("No function test model may load")
                override fun inferActionCommand(userQuery: String, grammarText: String, maxTokens: Int): kotlin.Result<ActionCommand> {
                    engineCalls.incrementAndGet()
                    return kotlin.Result.failure(IllegalStateException("Expired request reached engine"))
                }
                override fun unload() = Unit
            }
            val actions = mutableListOf<ActionType>()
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { language = "en"; executionMode = ExecutionMode.DRY_RUN },
                observer = ScreenObserver { ScreenObservation("fixture.smoke", listOf("2:Result ready(txt)")) },
                verifiedPerformer = { command, _ ->
                    actions.add(command.action)
                    ActionExecutionResult.Success("synthetic", verified = true)
                },
                inferenceEngine = engine,
                maxSteps = 1,
                settleDelayMs = 0L,
                inferenceClockNanos = {
                    if (Thread.currentThread().name == "agent-infer" &&
                        workerReads.incrementAndGet() == expireOnWorkerRead) {
                        now.set(nanos(90_000))
                    }
                    now.get()
                }
            ).run("Read the visible fixture status") { events.add(it) }
            assertTrue(workerReads.get() >= expireOnWorkerRead)
            assertEquals(0, engineCalls.get())
            assertDeadlineStop(Result(emptyList(), actions, events), 0)
        }
    }

    @Test fun distinctRejectedTargetsStillUseFourBoundedRecoverySteps() {
        val clock = FakeClock()
        val result = exercise(true, clock, maxSteps = 6) { _, call ->
            clock.value += nanos(89_000)
            """{"action":"ui_click","target":"#${100 + call}"}"""
        }
        assertEquals(AgentOrchestrator.MAX_RECOVERY_RETRIES, result.prompts.size)
        assertTrue(result.actions.isEmpty())
        assertTrue(result.events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        val terminal = result.events.last() as AgentTraceEvent.Failed
        assertEquals(AgentOrchestrator.MAX_RECOVERY_RETRIES, terminal.step)
        assertTrue(terminal.message.contains("no invalid action was dispatched"))
    }
}
