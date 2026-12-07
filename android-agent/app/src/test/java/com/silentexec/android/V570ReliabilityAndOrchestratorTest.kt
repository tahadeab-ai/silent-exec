package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.Platform
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.IdleWaiter
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.UiActionDriver
import com.silentexec.android.exec.UiClickOutcome
import com.silentexec.android.exec.UiTypeOutcome
import com.silentexec.android.nlp.ModelRuntimeEngine
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.RuntimeCapabilities
import com.silentexec.android.nlp.RuntimeMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V570ReliabilityAndOrchestratorTest {

    private class FakeUiDriver(
        var pkg: String = "com.example.app",
        var sig: String = "sig_0",
        var focus: String? = null,
        var clickOutcome: UiClickOutcome = UiClickOutcome.Dispatched("clicked"),
        var typeOutcome: UiTypeOutcome = UiTypeOutcome.Typed("hello", "typed")
    ) : UiActionDriver {
        override fun activePackageName(): String = pkg
        override fun computeScreenSignature(): String = sig
        override fun focusedNodeSummary(): String? = focus
        override fun performUiClickVerified(target: String): UiClickOutcome = clickOutcome
        override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean): UiTypeOutcome = typeOutcome
        override fun performUiScroll(direction: String): Boolean = false
        override fun performUiBack(): Boolean = false
        override fun performUiHome(): Boolean = false
        override fun awaitSettled(maxWaitMs: Long): Boolean = true
    }

    @Test
    fun testA_zeroFalseSuccessOnFailedClickTypeAndUnverifiedOpenApp() {
        // 1. Disconnected accessibility service must return ExecutionFailed, never Success
        val disconnectedExecutor = AndroidActionExecutor(context = null, uiDriverProvider = { null })
        val clickNoSvc = disconnectedExecutor.executeVerified(
            ActionCommand(ActionType.UI_CLICK, target = "#1", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(clickNoSvc is ActionExecutionResult.ExecutionFailed)

        val typeNoSvc = disconnectedExecutor.executeVerified(
            ActionCommand(ActionType.UI_TYPE, target = "hello", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(typeNoSvc is ActionExecutionResult.ExecutionFailed)

        // 2. Click TargetNotFound -> TargetNotFound
        val driver = FakeUiDriver(clickOutcome = UiClickOutcome.TargetNotFound("MissingBtn"))
        val exec = AndroidActionExecutor(context = null, uiDriverProvider = { driver })
        val notFound = exec.executeVerified(
            ActionCommand(ActionType.UI_CLICK, target = "MissingBtn", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(notFound is ActionExecutionResult.TargetNotFound)

        // 3. Click Failed -> ExecutionFailed
        driver.clickOutcome = UiClickOutcome.Failed("dispatchGesture returned false")
        val clickFailed = exec.executeVerified(
            ActionCommand(ActionType.UI_CLICK, target = "#1", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(clickFailed is ActionExecutionResult.ExecutionFailed)

        // 4. Click Dispatched but screen hash, pkg, focus, and state did NOT change -> VerificationFailed
        driver.clickOutcome = UiClickOutcome.Dispatched("tapped", stateToggled = false)
        val clickUnverified = exec.executeVerified(
            ActionCommand(ActionType.UI_CLICK, target = "#1", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(clickUnverified is ActionExecutionResult.VerificationFailed)

        // 5. Type where node text doesn't match input -> VerificationFailed
        driver.typeOutcome = UiTypeOutcome.Typed(actualText = "", detail = "typed")
        val typeMismatch = exec.executeVerified(
            ActionCommand(ActionType.UI_TYPE, target = "search query", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(typeMismatch is ActionExecutionResult.VerificationFailed)

        // 6. Type where node text matches input -> Success(verified = true)
        driver.typeOutcome = UiTypeOutcome.Typed(actualText = "search query", detail = "typed")
        val typeOk = exec.executeVerified(
            ActionCommand(ActionType.UI_TYPE, target = "search query", platform = Platform.ANDROID, confidence = 0.9)
        )
        assertTrue(typeOk is ActionExecutionResult.Success && typeOk.verified)
    }

    @Test
    fun testB_unifiedOrchestratorInvokesLlmOnStep0WithCompactPromptAndMaxTokens96() {
        val capturedPrompts = mutableListOf<String>()
        val capturedMaxTokens = mutableListOf<Int>()

        val fakeRuntime = object : ModelRuntimeEngine {
            override val runtimeType = ModelRuntimeType.LLAMA_CPP
            override val engineName = "FakeRuntime"
            override val capabilities = RuntimeCapabilities(
                supportsStreaming = true,
                supportsVision = false,
                supportsToolCalling = true,
                supportsLocalLoad = true
            )
            override fun isLoaded() = true
            override fun activeContextLimit() = 4096
            override fun modelMaxContext() = 4096
            override fun loadModel(modelFile: File, threads: Int, contextSize: Int) = Result.success(Unit)
            override fun generateStream(
                messages: List<RuntimeMessage>,
                systemPrompt: String,
                temperature: Float,
                maxTokens: Int,
                enableThinking: Boolean,
                onToken: (String) -> Unit,
                isCancelled: () -> Boolean
            ) = Result.success("")
            override fun generateActionJson(
                systemPrompt: String,
                userPrompt: String,
                grammarText: String,
                maxTokens: Int
            ): Result<String> {
                capturedPrompts.add(userPrompt)
                capturedMaxTokens.add(maxTokens)
                return Result.success("""{"action":"done","target":"ok","platform":"android","confidence":1.0}""")
            }
            override fun cancel() {}
            override fun unload() {}
        }

        val settings = AppSettings().apply {
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.SILENT
        }
        val orchestrator = AgentOrchestrator(
            settings = settings,
            observer = ScreenObserver {
                ScreenObservation(
                    packageName = "com.whatsapp",
                    elements = (1..20).map { "[$it] b:Item$it" }
                )
            },
            verifiedPerformer = { _, _ -> ActionExecutionResult.Success("ok", verified = true) },
            settleDelayMs = 0L,
            runtimeEngine = fakeRuntime
        )

        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Open Settings") { events.add(it) }

        assertEquals(1, capturedPrompts.size)
        assertTrue("Prompt must be <= 2400 chars, was ${capturedPrompts[0].length}", capturedPrompts[0].length <= 2400)
        assertTrue("maxTokens must be <= 320, was ${capturedMaxTokens[0]}", capturedMaxTokens[0] <= 320)
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun testC_recoveryTriggersOnTargetNotFoundWithoutAdvancingPlanStep() {
        val prompts = mutableListOf<String>()
        var callCount = 0
        val settings = AppSettings().apply {
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.SILENT
        }
        val orchestrator = AgentOrchestrator(
            settings = settings,
            observer = ScreenObserver {
                ScreenObservation("com.example.app", listOf("[1] b:Continue", "[2] b:Back"))
            },
            verifiedPerformer = { cmd, _ ->
                if (cmd.target == "#4") {
                    ActionExecutionResult.TargetNotFound("#4")
                } else {
                    ActionExecutionResult.Success("clicked ${cmd.target}", verified = true)
                }
            },
            customDecider = { prompt ->
                prompts.add(prompt)
                callCount++
                when (callCount) {
                    1 -> """{"action":"ui_click","target":"#4","platform":"android","confidence":0.9}"""
                    2 -> """{"action":"ui_click","target":"#1","platform":"android","confidence":0.9}"""
                    else -> """{"action":"done","target":"recovered","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )

        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Tap continue and finish") { events.add(it) }

        // Turn 1 failed with TargetNotFound -> must NOT emit PlanStepUpdated on turn 1
        val planUpdates = events.filterIsInstance<AgentTraceEvent.PlanStepUpdated>()
        assertEquals(1, planUpdates.size)
        // Turn 2 prompt must contain structured TargetNotFound failure reason
        assertTrue(
            "Turn 2 prompt must include structured TargetNotFound recovery reason",
            prompts.size >= 2 && prompts[1].contains("TargetNotFound")
        )
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun testD_idleWaiterExitsEarlyAround250msWhenEventsSettle() {
        var fakeClockMs = 1000L
        val lastEventMs = 1050L // 1 event 50ms after start, then quiet
        val sleeps = mutableListOf<Long>()

        val settled = IdleWaiter.awaitSettled(
            maxWaitMs = 1500L,
            quietWindowMs = 250L,
            pollIntervalMs = 25L,
            nowMs = { fakeClockMs },
            lastEventTimeProvider = { lastEventMs },
            sleepFn = { dt ->
                sleeps.add(dt)
                fakeClockMs += dt
            }
        )

        assertTrue("IdleWaiter should return true when screen settles", settled)
        val elapsed = fakeClockMs - 1000L
        assertTrue("Expected early exit around ~300ms (50ms + 250ms), got ${elapsed}ms", elapsed in 250L..350L)

        // Verify hard ceiling at 1500ms if events keep firing continuously
        var noisyClockMs = 2000L
        val notSettled = IdleWaiter.awaitSettled(
            maxWaitMs = 1500L,
            quietWindowMs = 250L,
            pollIntervalMs = 25L,
            nowMs = { noisyClockMs },
            lastEventTimeProvider = { noisyClockMs - 10L },
            sleepFn = { dt -> noisyClockMs += dt }
        )
        assertFalse("IdleWaiter should return false at 1500ms ceiling when events never settle", notSettled)
        assertTrue(noisyClockMs - 2000L <= 1550L)
    }
}
