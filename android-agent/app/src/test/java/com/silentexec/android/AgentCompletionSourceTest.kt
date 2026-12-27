package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.Platform
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.IndexedPlanningWindow
import com.silentexec.android.exec.CompressedUiElement
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.nlp.InferenceEngine
import com.silentexec.android.nlp.ModelRuntimeEngine
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.nlp.RuntimeCapabilities
import com.silentexec.android.nlp.RuntimeMessage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCompletionSourceTest {
    @Test
    fun cancellingDuringScreenObservationSkipsPlanningAndDispatch() {
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver {
                agent.cancel()
                ScreenObservation("fixture", emptyList())
            },
            verifiedPerformer = { _, _ -> error("A cancelled task must not dispatch") },
            customDecider = { error("A cancelled task must not plan") },
            settleDelayMs = 0L
        )
        agent.run("Inspect the synthetic fixture") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Cancelled)
        assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
    }

    @Test
    fun completeInvalidJsonCannotStartRepairAfterStopAndRepairStopNeverReportsFailure() {
        val invalid = """{"unrelated":"complete JSON object without an action"}"""
        val valid = """{"action":"reply","target":"FIXTURE-REPAIR"}"""
        assertTrue("Fixture must be complete but invalid action JSON",
            runCatching { PromptFormatter.parsePlanOrSingleAction(invalid) }.isFailure)
        val orchestrationThread = Thread.currentThread()
        for (stopOnCall in listOf(0, 1, 2)) {
            val calls = AtomicInteger()
            val cancels = AtomicInteger()
            val events = mutableListOf<AgentTraceEvent>()
            var dispatches = 0
            lateinit var agent: AgentOrchestrator
            val runtime = object : ModelRuntimeEngine {
                override val runtimeType = ModelRuntimeType.LITERT_LM
                override val engineName = "synthetic repair fixture"
                override val capabilities = RuntimeCapabilities(false, false, true, true)
                override fun isLoaded() = true
                override fun activeContextLimit() = 4096
                override fun modelMaxContext() = 4096
                override fun loadModel(modelFile: File, threads: Int, contextSize: Int): Result<Unit> =
                    error("No model load in fixture")
                override fun generateStream(messages: List<RuntimeMessage>, systemPrompt: String,
                    temperature: Float, maxTokens: Int, enableThinking: Boolean, onToken: (String) -> Unit,
                    isCancelled: () -> Boolean): Result<String> = error("No chat stream in fixture")
                override fun generateActionJson(systemPrompt: String, userPrompt: String,
                    grammarText: String, maxTokens: Int): Result<String> {
                    assertNotSame(orchestrationThread, Thread.currentThread())
                    val call = calls.incrementAndGet()
                    if (call == stopOnCall) agent.cancel()
                    // Even a stopped runtime can return complete invalid JSON.
                    return Result.success(if (stopOnCall == 0 && call == 2) valid else invalid)
                }
                override fun cancel() { cancels.incrementAndGet() }
                override fun unload() = Unit
            }
            agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    executionMode = ExecutionMode.INTERACTIVE
                    inferenceSource = InferenceSource.OFFLINE
                },
                observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
                verifiedPerformer = { _, _ ->
                    dispatches++
                    ActionExecutionResult.Success("FIXTURE-REPAIR", verified = true)
                },
                runtimeEngine = runtime,
                maxSteps = 1,
                settleDelayMs = 0L
            )
            agent.run("Inspect the isolated sample and report its result") { events.add(it) }

            if (stopOnCall == 0) {
                // Control: the ordinary single repair remains functional.
                assertEquals(2, calls.get())
                assertEquals(0, cancels.get())
                assertEquals(1, dispatches)
                assertEquals("FIXTURE-REPAIR", (events.last() as AgentTraceEvent.Finished).summary)
            } else {
                assertEquals("No extra generation after Stop", stopOnCall, calls.get())
                assertEquals(1, cancels.get())
                assertEquals(0, dispatches)
                assertTrue(events.last() is AgentTraceEvent.Cancelled)
                assertTrue(events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
            }
        }
    }

    @Test
    fun cancellationAfterAnActionPreventsFurtherObservationOrCompletion() {
        val events = mutableListOf<AgentTraceEvent>()
        var observations = 0
        var actions = 0
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver {
                observations++
                ScreenObservation("fixture", emptyList())
            },
            verifiedPerformer = { _, _ ->
                actions++
                agent.cancel()
                ActionExecutionResult.Success("Synthetic launch accepted", verified = true)
            },
            customDecider = { """{"action":"open_android_app","target":"com.example.fixture","platform":"android","confidence":1.0}""" },
            settleDelayMs = 0L
        )
        agent.run("Open the synthetic fixture") { events.add(it) }
        assertEquals(1, observations)
        assertEquals(1, actions)
        assertTrue(events.any { it is AgentTraceEvent.Acted })
        assertTrue(events.last() is AgentTraceEvent.Cancelled)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
    }

    @Test
    fun stalledScreenRecoveryDoesNotDispatchImplicitNavigation() {
        val screen = ScreenObservation("fixture", listOf("4:Details(btn)"),
            indexedTargets = setOf(4), clickableTargets = setOf(4))
        val events = mutableListOf<AgentTraceEvent>()
        val dispatched = mutableListOf<ActionType>()
        var proposals = 0
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver { screen },
            verifiedPerformer = { command, _ ->
                dispatched.add(command.action)
                ActionExecutionResult.Success("accepted by fixture, screen unchanged", verified = false)
            },
            customDecider = {
                proposals++
                """{"action":"tap","id":4}"""
            },
            settleDelayMs = 0L
        ).run("Open the fixture details") { events.add(it) }
        assertEquals(listOf(ActionType.UI_CLICK), dispatched)
        assertEquals("One bounded recovery proposal; no repeated inference loop", 2, proposals)
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
    }

    @Test
    fun whatsappSearchStaysInAppAndNeverSendsOrGoesBack() {
        for (missingField in listOf(false, true)) {
            val events = mutableListOf<AgentTraceEvent>()
            val actions = mutableListOf<ActionType>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
                observer = ScreenObserver {
                    when (actions.size) {
                        0 -> ScreenObservation("fixture", emptyList())
                        1 -> ScreenObservation("com.whatsapp", listOf("4:بحث(btn)"), indexedTargets = setOf(4), clickableTargets = setOf(4))
                        else -> ScreenObservation("com.whatsapp", listOf("2:Search(input)"))
                    }
                },
                verifiedPerformer = { command, _ ->
                    actions.add(command.action)
                    if (command.action == ActionType.UI_TYPE) {
                        assertEquals("احمد", command.target)
                        assertTrue(command.args.toString().contains("whatsapp:search-only"))
                    }
                    if (missingField && command.action == ActionType.UI_TYPE)
                        ActionExecutionResult.TargetNotFound("search")
                    else ActionExecutionResult.Success("verified", verified = true)
                },
                customDecider = {
                    when (actions.size) {
                        0 -> """{"action":"open_android_app","target":"WhatsApp"}"""
                        1 -> """{"action":"tap","id":4}"""
                        else -> """{"action":"type","id":2,"text":"احمد","enter":true}"""
                    }
                },
                settleDelayMs = 0L
            ).run("افتح الواتساب و ابحث عن احمد") { events.add(it) }
            assertEquals(listOf(ActionType.OPEN_ANDROID_APP, ActionType.UI_CLICK, ActionType.UI_TYPE), actions)
            if (missingField) assertTrue(events.last() is AgentTraceEvent.Failed)
            else assertEquals(AgentCompletionSource.SEARCH_ENTERED, (events.last() as AgentTraceEvent.Finished).source)
        }
    }

    @Test
    fun arabicLaunchPreviewUsesExecutorAndDoesNotClaimSuccess() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { command, mode ->
                assertEquals(ExecutionMode.DRY_RUN, mode)
                assertEquals(ActionType.OPEN_ANDROID_APP, command.action)
                assertEquals("com.whatsapp", command.target)
                ActionExecutionResult.Success("DRY_RUN simulated: open_app", verified = true)
            },
            customDecider = { """{"action":"open_android_app","target":"WhatsApp"}""" },
            settleDelayMs = 0L
        ).run("افتح الواتساب") { events.add(it) }
        assertEquals(AgentCompletionSource.LAUNCH_PREVIEW, (events.last() as AgentTraceEvent.Finished).source)
    }

    @Test
    fun compoundRequestDoesNotFinishOnCopiedExample() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { _, _ -> error("Unexpected dispatch") },
            customDecider = { """{"action":"reply","target":"value read from the UI"}""" },
            settleDelayMs = 0L
        ).run("افتح التطبيق و اقرأ النتيجة") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
    }

    @Test
    fun realReplyDeliveryDoesNotVerifyScreenEvidence() {
        val payload = """{"action":"reply","target":"fallback","args":{"text":"FIXTURE-99"}}"""
        var dispatches = 0
        val events = runReplyFixture(payload, ExecutionMode.INTERACTIVE) {
            dispatches++
            ActionExecutionResult.Success("FIXTURE-99", verified = true)
        }
        assertEquals(1, dispatches)
        val finished = events.filterIsInstance<AgentTraceEvent.Finished>().single()
        assertEquals("FIXTURE-99", finished.summary)
        assertEquals(AgentCompletionSource.MODEL_REPORTED, finished.source)
    }

    @Test
    fun matchingPreviewReplyRemainsExplicitlySimulated() {
        val events = runReplyFixture(
            """{"action":"reply","target":"FIXTURE-72"}""",
            ExecutionMode.DRY_RUN
        ) { ActionExecutionResult.Success("fixture reply delivered", verified = true) }
        val finished = events.last() as AgentTraceEvent.Finished
        assertEquals("FIXTURE-72", finished.summary)
        assertEquals(AgentCompletionSource.SIMULATED_REPLY, finished.source)
    }

    @Test
    fun invalidEffectiveReplyTextNeverDispatches() {
        for (args in listOf("""{"text":" VALUE READ FROM THE UI "}""", """{"text":" "}""", """{"text":null}""")) {
            val events = runReplyFixture(
                """{"action":"reply","target":"plausible fallback","args":$args}""",
                ExecutionMode.INTERACTIVE
            ) { error("Invalid reply must never dispatch") }
            assertTrue(events.last() is AgentTraceEvent.Failed)
            assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        }
    }

    private fun runReplyFixture(
        payload: String,
        mode: ExecutionMode,
        performer: () -> ActionExecutionResult
    ): List<AgentTraceEvent> {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = mode },
            observer = ScreenObserver { ScreenObservation("fixture", listOf("4:FIXTURE-72(txt)")) },
            verifiedPerformer = { _, _ -> performer() },
            customDecider = { payload },
            maxSteps = 1,
            settleDelayMs = 0L
        ).run("Read the result from the isolated sample") { events.add(it) }
        return events
    }

    @Test
    fun aQueuedTapIsNotReusedWhenTheNextScreenHasTheSameId() {
        var detailsOpen = false
        var decisions = 0
        val performed = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver {
                val elements = if (detailsOpen) listOf("[1] b:Other item", "[2] t:Fixture result")
                    else listOf("[1] b:Open sample")
                ScreenObservation("fixture", elements,
                    indexedTargets = if (detailsOpen) setOf(1, 2) else setOf(1),
                    clickableTargets = setOf(1))
            },
            verifiedPerformer = { command, _ ->
                performed.add(command.action)
                if (command.action == ActionType.UI_CLICK) {
                    check(!detailsOpen) { "A tap from the old screen was dispatched" }
                    detailsOpen = true
                }
                ActionExecutionResult.Success(command.target.orEmpty(), verified = true)
            },
            customDecider = { prompt ->
                if (++decisions == 1) {
                    """{"steps":[{"action":"tap","id":1},{"action":"tap","id":1}]}"""
                } else {
                    assertTrue(prompt.contains("Fixture result"))
                    """{"action":"reply","target":"Fixture result"}"""
                }
            },
            maxSteps = 3,
            settleDelayMs = 0L
        )
        agent.run("Open the isolated sample and report its result") { events.add(it) }
        assertEquals(2, decisions)
        assertEquals(listOf(ActionType.UI_CLICK, ActionType.REPLY), performed)
        assertEquals("Fixture result", (events.last() as AgentTraceEvent.Finished).summary)
    }

    @Test
    fun identicalCompactLabelsCannotHideReplacedIndexedTargets() {
        val first = CompressedUiElement(1, "Button", "Search", 100, 200,
            true, false, false, false, false, false, "fixture:id/original")
        val original = IndexedPlanningWindow("fixture", 12, 1, listOf(first))
        val replacements = listOf(
            original.copy(windowId = 13),
            original.copy(orientation = 2),
            original.copy(elements = listOf(first.copy(resourceId = "fixture:id/replacement"))),
            original.copy(elements = listOf(first.copy(centerX = 300)))
        )
        for (replacement in replacements + original) {
            var observations = 0
            var decisions = 0
            var taps = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
                observer = ScreenObserver {
                    ScreenObservation("fixture", listOf(first.formatUltraCompact()),
                        indexedTargets = setOf(1), clickableTargets = setOf(1),
                        planningWindow = if (++observations == 1) original else replacement)
                },
                verifiedPerformer = { cmd, _ ->
                    if (cmd.action == ActionType.UI_CLICK) taps++
                    ActionExecutionResult.Success("Synthetic fixture only", verified = true)
                },
                customDecider = {
                    if (++decisions == 1) """{"action":"tap","id":1}"""
                    else """{"action":"reply","target":"Search"}"""
                },
                maxSteps = 3,
                settleDelayMs = 0L
            ).run("Inspect the synthetic fixture") { events.add(it) }
            assertEquals(if (replacement == original) 1 else 0, taps)
            assertTrue(events.last() is AgentTraceEvent.Finished)
        }
    }

    @Test
    fun typeValidatesExplicitFieldRatherThanNumericContent() {
        val field = CompressedUiElement(1, "EditText", "Search", 100, 200,
            false, true, false, false, false, false, "fixture:id/input")
        val original = IndexedPlanningWindow("fixture", 12, 1, listOf(field))
        data class Trial(val first: String, val editable: Set<Int>, val moved: Boolean, val expected: Int)
        val trials = listOf(
            Trial("""{"action":"type","id":1,"text":"999"}""", setOf(1), false, 1),
            Trial("""{"action":"type","id":1,"text":"hello"}""", setOf(1), true, 0),
            Trial("""{"action":"type","id":1,"text":"hello"}""", emptySet(), false, 0),
            Trial("""{"action":"type","id":8,"text":"hello"}""", setOf(1), false, 0),
            Trial("""{"action":"type","text":"999"}""", setOf(1), false, 1)
        )
        for (trial in trials) {
            var observations = 0
            var decisions = 0
            var typed = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
                observer = ScreenObserver {
                    ScreenObservation("fixture", listOf(field.formatUltraCompact()),
                        indexedTargets = setOf(1), clickableTargets = emptySet(),
                        planningWindow = if (++observations > 1 && trial.moved)
                            original.copy(windowId = 13) else original,
                        editableTargets = trial.editable)
                },
                verifiedPerformer = { cmd, _ ->
                    if (cmd.action == ActionType.UI_TYPE) typed++
                    ActionExecutionResult.Success("Synthetic input only", verified = true)
                },
                customDecider = {
                    if (++decisions == 1) trial.first
                    else """{"action":"reply","target":"Search"}"""
                },
                maxSteps = 3,
                settleDelayMs = 0L
            ).run("Inspect the synthetic input fixture") { events.add(it) }
            assertEquals(trial.first, trial.expected, typed)
            assertTrue(events.last() is AgentTraceEvent.Finished)
        }
    }

    @Test
    fun inferenceWorkerExitsAfterEachRunIncludingFailures() {
        val currentWorker = AtomicReference<Thread>()
        var failInference = false
        val engine = object : InferenceEngine {
            override val engineName = "Fixture"
            override fun isLoaded() = true
            override fun setModelFile(modelFile: File?, threads: Int) = Unit
            override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (Result<Unit>) -> Unit) =
                onComplete(Result.success(Unit))
            override fun unload() = Unit
            override fun inferActionCommand(userQuery: String, grammarText: String, maxTokens: Int): Result<ActionCommand> {
                currentWorker.set(Thread.currentThread())
                return if (failInference) Result.failure(IllegalStateException("Fixture inference failure"))
                else Result.success(ActionCommand(action = ActionType.DONE, target = "Fixture done",
                    platform = Platform.ANDROID, confidence = 1.0))
            }
        }
        val agent = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.DRY_RUN
            },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            inferenceEngine = engine,
            maxSteps = 1,
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        agent.run("Complete isolated fixture") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Finished)
        val successfulWorker = requireNotNull(currentWorker.get())
        successfulWorker.join(2000)
        assertFalse("Worker must exit after completion", successfulWorker.isAlive)

        failInference = true
        events.clear()
        agent.run("Fail isolated fixture") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Failed)
        val failedWorker = requireNotNull(currentWorker.get())
        assertNotSame(successfulWorker, failedWorker)
        failedWorker.join(2000)
        assertFalse("Worker must exit after failure", failedWorker.isAlive)
    }

    @Test
    fun modelDoneIsNotAnIndependentlyVerifiedResult() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { _, _ -> error("No action expected for a model Done signal") },
            customDecider = { """{"action":"done","target":"fixture done claim","platform":"android","confidence":1.0}""" },
            maxSteps = 1,
            settleDelayMs = 0L
        ).run("Run the isolated fixture") { events.add(it) }
        val terminal = events.filterIsInstance<AgentTraceEvent.Finished>().single()
        assertEquals(AgentCompletionSource.MODEL_REPORTED, terminal.source)
        assertTrue(events.none { it is AgentTraceEvent.Acted })
    }
}
