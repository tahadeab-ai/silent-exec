package com.silentexec.android

import android.os.Bundle
import android.os.SystemClock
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
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelAgentFixtureTest {
    @Test
    fun localModelPlansAcrossTwoFixtureStates() {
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
        var details = false
        var observedDetails = false
        val marker = "GREEN-742"
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("local_model_fixture", stage) })

        try {
            runtime.strictGbnfGrammar = true
            runtime.configuredContextSize = 8192
            val loadedAt = SystemClock.elapsedRealtime()
            assertTrue("Actual native cold GGUF load failed", runtime.loadColdAgentModel(modelFile, threads = 2))
            val loadElapsedMs = SystemClock.elapsedRealtime() - loadedAt
            assertTrue("Native GGUF did not report readiness", runtime.isLoaded())
            val activeContext = runtime.getActiveContextSize()
            assertTrue("Expected measured native context between 1 and 4096: $activeContext", activeContext in 1..4096)
            assertEquals("Cold agent must preserve Chat's requested context", 8192, runtime.configuredContextSize)
            assertTrue("Chat context restoration should be pending", runtime.needsChatContextRestore)
            evidence("native_model_loaded")
            evidence("native_cold_load_ms=${loadElapsedMs};n_ctx=$activeContext")
            val agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    inferenceSource = InferenceSource.OFFLINE
                    executionMode = ExecutionMode.DRY_RUN
                },
                llamaEngine = runtime,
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
                            replyPayload(command.target, command.args as? JsonObject) == marker -> {
                            applied.add("reply")
                            ActionExecutionResult.Success(marker, verified = true)
                        }
                        else -> ActionExecutionResult.Blocked("Not an allowed action for the current fixture state")
                    }
                },
                maxSteps = 3,
                settleDelayMs = 0L
            )
            val startedAt = SystemClock.elapsedRealtime()
            agent.run("Open the sample by clicking its button. After opening, report only the sample code as your reply.") {
                trace.add(it)
            }
            val actions = trace.filterIsInstance<AgentTraceEvent.Reasoned>().map { it.command.action.wireName }
            // Classify the synthetic reply without logging model text or tool arguments.
            trace.filterIsInstance<AgentTraceEvent.Reasoned>()
                .lastOrNull { it.command.action == ActionType.REPLY }
                ?.command?.let { reply ->
                    val args = reply.args as? JsonObject
                    val transport = if (args?.containsKey("text") == true) "args_text" else "target"
                    val payload = replyPayload(reply.target, args)
                    val result = when {
                        payload.isNullOrEmpty() -> "missing"
                        payload == marker -> "exact"
                        payload.contains(marker) -> "with_extra_text"
                        else -> "different"
                    }
                    evidence("reply_${transport}_$result")
                }
            if (actions.isNotEmpty()) evidence("model_action_parsed")
            if (observedDetails) evidence("new_fixture_state_observed")
            val terminal = trace.lastOrNull()
            val failure = (terminal as? AgentTraceEvent.Failed)?.message.orEmpty()
            val failureKind = when {
                terminal is AgentTraceEvent.Finished -> "finished"
                terminal == AgentTraceEvent.Cancelled -> "cancelled"
                failure.contains("timed out", ignoreCase = true) -> "inference_timeout"
                failure.contains("invalid action json", ignoreCase = true) -> "invalid_action_json"
                failure.contains("Not an allowed action", ignoreCase = true) -> "fixture_policy_rejection"
                terminal is AgentTraceEvent.Failed -> "other_failure"
                else -> "missing_terminal_event"
            }
            evidence("terminal_$failureKind")
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            assertEquals("Planner did not complete fixture: terminal=$failureKind, durationMs=$elapsedMs, actions=$actions",
                listOf("open", "reply"), applied)
            val end = trace.filterIsInstance<AgentTraceEvent.Finished>().single()
            assertEquals(marker, end.summary)
            assertEquals(AgentCompletionSource.SIMULATED_REPLY, end.source)
            assertTrue(trace.none { it is AgentTraceEvent.Failed || it == AgentTraceEvent.Cancelled })
            evidence("dependent_fixture_verified")
        } finally {
            runtime.unload()
        }
    }

    private fun replyPayload(target: String?, args: JsonObject?): String? {
        // Mirror the production reply handler's args.text precedence.
        val text = args?.get("text")
        return (if (text == null) target else (text as? JsonPrimitive)?.takeIf { it.isString }?.content)?.trim()
    }
}
