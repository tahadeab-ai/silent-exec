package com.silentexec.android

import android.os.Bundle
import android.os.SystemClock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelAgentFixtureTest {
    @Test
    fun localModelPlansAcrossTwoFixtureStates() = runLocalFixture(startsWithVisibleCode = false)

    @Test
    fun localModelReadsAlreadyVisibleCode() = runLocalFixture(startsWithVisibleCode = true)

    @Test
    fun localModelReadsVisibleCodeWithReplyExample() =
        runLocalFixture(startsWithVisibleCode = true, includeReplyExample = true)

    private fun runLocalFixture(startsWithVisibleCode: Boolean, includeReplyExample: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertTrue("Only the explicit CI fixture may run this case",
            InstrumentationRegistry.getArguments().getString("offlineModelFixture") == "true")
        assertNull(SilentExecAccessibilityService.get())
        val modelFile = File(context.filesDir, "ci-agent-fixture.gguf")
        assertTrue("Pinned GGUF fixture was not staged", modelFile.isFile)
        val runtime = OnDeviceLlamaEngine(context)
        val trace = mutableListOf<AgentTraceEvent>()
        val applied = mutableListOf<String>()
        var details = startsWithVisibleCode
        var observedDetails = false
        val marker = "GREEN-742"
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("local_model_fixture", stage) })

        try {
            assertTrue("Actual native GGUF load failed", runtime.loadModel(modelFile, threads = 2, nCtx = 2048))
            assertTrue("Native GGUF did not report readiness", runtime.isLoaded())
            evidence("native_model_loaded")
            val agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    inferenceSource = InferenceSource.OFFLINE
                    executionMode = ExecutionMode.DRY_RUN
                },
                llamaEngine = runtime,
                customDecider = if (includeReplyExample) {
                    { prompt ->
                        val system = PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT
                        check(prompt.indexOf(system) >= 0 && prompt.indexOf(system) == prompt.lastIndexOf(system))
                        val example = """Reply format example only: {"action":"reply","target":"EXAMPLE-193"}"""
                        val variant = prompt.replaceFirst(system, "$system\n$example")
                        runtime.inferPlanOrActionJson(
                            userQuery = variant,
                            grammarText = "",
                            maxTokens = AgentOrchestrator.AGENT_MAX_TOKENS
                        ).getOrThrow()
                    }
                } else null,
                observer = ScreenObserver {
                    if (details) observedDetails = true
                    val nodes = if (details) listOf("[2] t:Sample code $marker") else listOf("[1] b:Open sample")
                    ScreenObservation("isolated.fixture", nodes,
                        indexedTargets = setOf(if (details) 2 else 1),
                        clickableTargets = if (details) emptySet() else setOf(1))
                },
                verifiedPerformer = { command, _ ->
                    // Allowlisted in-memory fixture only. No Android or network actions are dispatched.
                    val target = command.target.orEmpty().trim()
                    when {
                        command.action == ActionType.UI_CLICK && !details &&
                            (target == "#1" || target.equals("Open sample", ignoreCase = true)) -> {
                            details = true
                            applied.add("open")
                            ActionExecutionResult.Success("Opened sample in fixture", verified = true)
                        }
                        command.action == ActionType.REPLY && details && observedDetails &&
                            fixtureReplyText(command.target, command.args) == marker -> {
                            applied.add("reply")
                            ActionExecutionResult.Success(marker, verified = true)
                        }
                        else -> ActionExecutionResult.Blocked("Not an allowed action for the current fixture state")
                    }
                },
                maxSteps = if (startsWithVisibleCode) 1 else 3,
                settleDelayMs = 0L
            )
            val startedAt = SystemClock.elapsedRealtime()
            val goal = if (startsWithVisibleCode) {
                "What sample code is visible? Reply with only that code."
            } else {
                "Open the sample by clicking its button. After opening, report only the sample code as your reply."
            }
            agent.run(goal) {
                trace.add(it)
            }
            val actions = trace.filterIsInstance<AgentTraceEvent.Reasoned>().map { it.command.action.wireName }
            if (actions.isNotEmpty()) evidence("model_action_parsed")
            trace.filterIsInstance<AgentTraceEvent.Reasoned>()
                .lastOrNull { it.command.action == ActionType.REPLY }
                ?.command?.let { reply ->
                    val source = if ((reply.args as? JsonObject)?.containsKey("text") == true) "args_text" else "target"
                    val category = when (fixtureReplyText(reply.target, reply.args)) {
                        marker -> "exact"
                        "EXAMPLE-193" -> "format_example"
                        null, "" -> "missing"
                        else -> "other"
                    }
                    evidence("reply_${source}_$category")
                }
            if (observedDetails) evidence("new_fixture_state_observed")
            val terminal = trace.lastOrNull()
            val failure = (terminal as? AgentTraceEvent.Failed)?.message.orEmpty()
            val failureKind = when {
                terminal is AgentTraceEvent.Finished -> "finished"
                terminal == AgentTraceEvent.Cancelled -> "cancelled"
                failure.contains("timed out", ignoreCase = true) -> "inference_timeout"
                failure.contains("invalid action json", ignoreCase = true) -> "invalid_action_json"
                failure.contains("Not an allowed action", ignoreCase = true) -> "fixture_policy_rejection"
                failure.contains("Step limit", ignoreCase = true) -> "step_limit"
                failure.contains("No current UI target", ignoreCase = true) -> "invalid_target_retry_limit"
                terminal is AgentTraceEvent.Failed -> "other_failure"
                else -> "missing_terminal_event"
            }
            evidence("terminal_$failureKind")
            if (failureKind == "invalid_action_json" && terminal is AgentTraceEvent.Failed) {
                // Never emit the model response or the exception text: both can contain raw output.
                val source = if (failure.contains("after repair retry:", ignoreCase = true)) {
                    "repaired_output"
                } else {
                    "initial_output_reported"
                }
                evidence("json_step_${terminal.step}_${source}_${classifyRejectedOutput(terminal.rawOutput)}")
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            assertEquals("Planner did not complete fixture: terminal=$failureKind, durationMs=$elapsedMs, actions=$actions",
                if (startsWithVisibleCode) listOf("reply") else listOf("open", "reply"), applied)
            val end = trace.filterIsInstance<AgentTraceEvent.Finished>().single()
            assertEquals(marker, end.summary)
            assertEquals(AgentCompletionSource.SIMULATED_REPLY, end.source)
            assertTrue(trace.none { it is AgentTraceEvent.Failed || it == AgentTraceEvent.Cancelled })
            evidence(when {
                includeReplyExample -> "visible_code_reply_example_verified"
                startsWithVisibleCode -> "visible_code_baseline_verified"
                else -> "dependent_fixture_verified"
            })
        } finally {
            runtime.unload()
        }
    }
}

// Mirror AgentOrchestrator's REPLY precedence without relaxing the exact fixture oracle.
private fun fixtureReplyText(target: String?, args: JsonElement?): String? {
    val textArg = (args as? JsonObject)?.get("text")
    return (if (textArg == null) target
        else (textArg as? JsonPrimitive)?.takeIf { it.isString }?.content)?.trim()
}

// Classify using the same extraction path as the planner. A successful extraction means
// syntactically valid JSON was found, not that it decoded as an accepted action or plan.
private fun classifyRejectedOutput(output: String?): String {
    if (output.isNullOrBlank()) return "missing_or_blank"
    val clean = PromptFormatter.stripThinkBlocks(output).cleanContent
    if (clean.isBlank()) return "no_visible_output"
    return if (runCatching { PromptFormatter.extractActionJson(clean) }.isSuccess) {
        "json_extracted_action_rejected"
    } else {
        "no_extractable_json"
    }
}

class LocalModelFixtureJsonDiagnosticsTest {
    @Test
    fun fixtureReplyUsesExecutorFieldPrecedence() {
        val code = "synthetic-code"
        assertEquals(code, fixtureReplyText(" $code ", null))
        assertEquals(code, fixtureReplyText("wrong", JsonObject(mapOf("text" to JsonPrimitive(" $code ")))))
        assertEquals("wrong", fixtureReplyText(code, JsonObject(mapOf("text" to JsonPrimitive("wrong")))))
        assertNull(fixtureReplyText(code, JsonObject(mapOf("text" to JsonPrimitive(7)))))
        assertNull(fixtureReplyText(code, JsonObject(mapOf("text" to JsonNull))))
    }

    @Test
    fun classifiesRejectedModelJsonWithoutLoadingModel() {
        assertEquals("missing_or_blank", classifyRejectedOutput(null))
        assertEquals("missing_or_blank", classifyRejectedOutput("   "))
        assertEquals("no_visible_output", classifyRejectedOutput("<think>synthetic thought</think>"))
        assertEquals("no_extractable_json", classifyRejectedOutput("""{"action":"""))
        val rejected = """{"action":"not_a_supported_action"}"""
        assertTrue(runCatching { PromptFormatter.parsePlanOrSingleAction(rejected) }.isFailure)
        assertEquals("json_extracted_action_rejected", classifyRejectedOutput(rejected))
    }
}
