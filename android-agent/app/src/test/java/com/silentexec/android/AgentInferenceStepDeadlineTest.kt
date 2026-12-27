package com.silentexec.android.exec

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.nlp.InferenceEngine
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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

    @Test fun postSubmissionWaitUsesOnlyRemainingOriginalBudget() {
        var now = 0L
        val deadline = AgentInferenceStepDeadline(90_000L) { now }
        // Model submission/queueing already consumed one minute.
        now = nanos(60_000)
        var waits = 0
        assertEquals("fixture result", awaitInferenceRemaining(deadline) { remaining ->
            waits++
            assertEquals(30_000L, remaining)
            "fixture result"
        })
        now = nanos(90_000)
        assertTrue(runCatching {
            awaitInferenceRemaining(deadline) { waits++; "must not wait" }
        }.exceptionOrNull() is TimeoutException)
        assertEquals(1, waits)
    }

    private data class LanResult(
        val calls: Int,
        val actions: List<ActionType>,
        val events: List<AgentTraceEvent>,
        val admitted: Boolean
    )

    private fun exerciseLan(
        language: String = "en",
        expireBeforeWorkerAdmission: Boolean = false,
        cancelOnReasoned: Boolean = false,
        goal: String = "Read synthetic fixture status",
        changeRouteOnReasoned: Boolean = false,
        remote: (AgentOrchestrator, AtomicLong) -> kotlin.Result<String>
    ): LanResult {
        val clock = AtomicLong(0L)
        val calls = AtomicInteger(0)
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var runner: AgentOrchestrator
        val settings = AppSettings().apply {
            this.language = language
            executionMode = ExecutionMode.INTERACTIVE
            inferenceSource = InferenceSource.LAN_BRIDGE
        }
        runner = AgentOrchestrator(
            settings = settings,
            observer = ScreenObserver { ScreenObservation("fixture.smoke", listOf("2:Result ready(txt)")) },
            verifiedPerformer = { action, _ ->
                actions.add(action.action)
                ActionExecutionResult.Success("synthetic local reply", verified = true)
            },
            maxSteps = 1,
            settleDelayMs = 0L,
            inferenceClockNanos = {
                if (expireBeforeWorkerAdmission && Thread.currentThread().name == "agent-infer") {
                    clock.set(nanos(90_000))
                }
                clock.get()
            },
            lanExecuteOverride = { _, dryRun ->
                assertFalse(dryRun)
                calls.incrementAndGet()
                remote(runner, clock)
            }
        )
        runner.run(goal) { event ->
            events.add(event)
            if (cancelOnReasoned && event is AgentTraceEvent.Reasoned) runner.cancel()
            if (changeRouteOnReasoned && event is AgentTraceEvent.Reasoned)
                settings.executionMode = ExecutionMode.DRY_RUN
        }
        return LanResult(calls.get(), actions, events, runner.mayHaveDispatchedLanExecution())
    }

    @Test fun lanExpiredBeforeWorkerAdmissionCannotSendAndReportsNotAdmitted() {
        val result = exerciseLan(expireBeforeWorkerAdmission = true) { _, _ ->
            error("Expired LAN call reached fake transport")
        }
        assertEquals(0, result.calls)
        assertFalse(result.admitted)
        assertTrue(result.actions.isEmpty())
        val failure = result.events.last() as AgentTraceEvent.Failed
        assertTrue(failure.message.contains("No PC execution request was sent"))
        assertFalse(failure.message.contains("may have reached"))
    }

    @Test fun admittedLateLanResponseRequiresPcReviewAndNeverRepairsOrDispatches() {
        for (language in listOf("en", "ar")) {
            val result = exerciseLan(language) { _, clock ->
                clock.set(nanos(90_000))
                kotlin.Result.success("Synthetic PC response")
            }
            assertEquals(1, result.calls)
            assertTrue(result.admitted)
            assertTrue(result.actions.isEmpty())
            assertTrue(result.events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
            assertEquals(lanExecutionUncertainNotice(language != "en"), (result.events.last() as AgentTraceEvent.Failed).message)
        }
    }

    @Test fun admittedLanFailureBlankReplyOrCancellationDoesNotSendAgain() {
        val results = listOf(
            exerciseLan { _, _ -> kotlin.Result.failure(IllegalStateException("SYNTHETIC_PRIVATE_PC_PAYLOAD")) },
            exerciseLan { _, _ -> kotlin.Result.success("") },
            exerciseLan { runner, _ -> runner.cancel(); kotlin.Result.success("Synthetic PC result") },
            exerciseLan(cancelOnReasoned = true) { _, _ -> kotlin.Result.success("Synthetic PC result") },
            exerciseLan(changeRouteOnReasoned = true) { _, _ -> kotlin.Result.success("Synthetic PC result") }
        )
        for (result in results) {
            assertEquals(1, result.calls)
            assertTrue(result.admitted)
            assertTrue(result.actions.isEmpty())
            assertTrue(result.events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
            assertEquals(lanExecutionUncertainNotice(false), (result.events.last() as AgentTraceEvent.Failed).message)
            assertFalse(result.events.any { it is AgentTraceEvent.Failed && it.message.contains("SYNTHETIC_PRIVATE_PC_PAYLOAD") })
        }
    }

    @Test fun onTimeValidLanResponseRetainsExistingLocalReplyBehavior() {
        val result = exerciseLan { _, _ -> kotlin.Result.success("Synthetic PC result") }
        assertEquals(1, result.calls)
        assertTrue(result.admitted)
        assertEquals(listOf(ActionType.REPLY), result.actions)
        val finished = result.events.last() as AgentTraceEvent.Finished
        assertEquals("Synthetic PC result", finished.summary)
        assertEquals(AgentCompletionSource.MODEL_REPORTED, finished.source)
    }
    @Test fun mutableSourceOrDryRunCannotRedirectCapturedRoute() {
        // Inject at concrete worker admission checks, not a real transport.
        // Read 3 is the final preflight before execution; for LAN read 4
        // is the lock-protected logical admission itself.
        for (initial in listOf(InferenceSource.OFFLINE, InferenceSource.LAN_BRIDGE)) {
            for (flipAt in if (initial == InferenceSource.LAN_BRIDGE) listOf(1, 2, 3, 4) else listOf(1, 2, 3)) {
                for (flipMode in if (initial == InferenceSource.LAN_BRIDGE) listOf(false, true) else listOf(false)) {
                    val settings = AppSettings().apply {
                        language = "en"
                        executionMode = ExecutionMode.INTERACTIVE
                        inferenceSource = initial
                    }
                    val workerReads = AtomicInteger(0)
                    val nativeCalls = AtomicInteger(0)
                    val lanCalls = AtomicInteger(0)
                    val localActions = AtomicInteger(0)
                    val events = mutableListOf<AgentTraceEvent>()
                    val engine = object : InferenceEngine {
                        override val engineName = "fixture-no-model"
                        override fun isLoaded() = true
                        override fun setModelFile(modelFile: File?, threads: Int) = Unit
                        override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (kotlin.Result<Unit>) -> Unit): Unit =
                            error("No function test model may load")
                        override fun inferActionCommand(userQuery: String, grammarText: String, maxTokens: Int): kotlin.Result<ActionCommand> {
                            nativeCalls.incrementAndGet()
                            return kotlin.Result.failure(IllegalStateException("Unexpected local inference"))
                        }
                        override fun unload() = Unit
                    }
                    val runner = AgentOrchestrator(
                        settings = settings,
                        observer = ScreenObserver { ScreenObservation("fixture.smoke", listOf("2:Result ready(txt)")) },
                        verifiedPerformer = { _, _ ->
                            localActions.incrementAndGet()
                            ActionExecutionResult.Success("synthetic", verified = true)
                        },
                        inferenceEngine = engine,
                        maxSteps = 1,
                        settleDelayMs = 0L,
                        inferenceClockNanos = {
                            if (Thread.currentThread().name == "agent-infer" &&
                                workerReads.incrementAndGet() == flipAt) {
                                if (flipMode) settings.executionMode = ExecutionMode.DRY_RUN
                                else settings.inferenceSource =
                                    if (initial == InferenceSource.OFFLINE) InferenceSource.LAN_BRIDGE else InferenceSource.OFFLINE
                            }
                            0L
                        },
                        lanExecuteOverride = { _, _ ->
                            lanCalls.incrementAndGet()
                            kotlin.Result.success("Unexpected PC result")
                        }
                    )
                    runner.run("Read synthetic fixture status") { events.add(it) }
                    assertTrue("Worker reached injection", workerReads.get() >= flipAt)
                    assertEquals(0, nativeCalls.get())
                    assertEquals(0, lanCalls.get())
                    assertEquals(0, localActions.get())
                    assertFalse(runner.mayHaveDispatchedLanExecution())
                    assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
                    val failure = events.last() as AgentTraceEvent.Failed
                    if (initial == InferenceSource.LAN_BRIDGE)
                        assertTrue(failure.message.contains("No PC execution request was sent"))
                    else assertFalse(failure.message.contains("may have reached"))
                }
            }
        }
    }

    @Test fun admittedWhatsAppLaneSanitizerRejectionRequiresPcReview() {
        for ((language, goal) in listOf("en" to "open WhatsApp", "ar" to "افتح واتساب")) {
            val result = exerciseLan(language = language, goal = goal) { _, _ ->
                kotlin.Result.success("Synthetic PC result")
            }
            assertEquals(1, result.calls)
            assertTrue(result.admitted)
            assertTrue(result.actions.isEmpty())
            assertTrue(result.events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
            assertEquals(lanExecutionUncertainNotice(language != "en"), (result.events.last() as AgentTraceEvent.Failed).message)
        }
    }

}
