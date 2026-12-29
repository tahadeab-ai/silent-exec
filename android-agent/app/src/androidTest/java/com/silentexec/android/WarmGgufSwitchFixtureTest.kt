package com.silentexec.android

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.nlp.LlamaCppRuntime
import com.silentexec.android.nlp.ChatContextOverflowException
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.LocalModelPreparation
import com.silentexec.android.ui.awaitLocalModelPreparation
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmGgufSwitchFixtureTest {
    @Test
    fun warmGgufRejectsMissingSelectionAndLoadsDifferentFile() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertTrue(InstrumentationRegistry.getArguments().getString("warmGgufFixture") == "true")
        assertNull(SilentExecAccessibilityService.get())
        val context = inst.targetContext
        val a = File(context.filesDir, "ci-warm-gguf-a.gguf")
        val b = File(context.filesDir, "ci-warm-gguf-b.gguf")
        val missing = File(context.filesDir, "ci-warm-gguf-missing.gguf")
        assertTrue(a.isFile && b.isFile && !missing.exists())
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)

        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("warm_gguf", value) })
        val runtime = OnDeviceLlamaEngine(context)
        runtime.configuredContextSize = 2048
        runtime.configuredKvQuant = KvCacheQuant.FP16

        fun prepare(target: File): Result<Unit> {
            val outcome = AtomicReference<Result<Unit>>()
            val done = CountDownLatch(1)
            runtime.setModelFile(target, 2)
            runtime.loadModelAsync(target, 2) { result ->
                outcome.set(result)
                done.countDown()
            }
            assertTrue("Timed out preparing fixture", done.await(60, TimeUnit.SECONDS))
            return checkNotNull(outcome.get())
        }

        try {
            assertTrue("Native abort epoch state contract", runtime.nativeVerifyAbortStateForTest())
            evidence("native_abort_epoch_state_contract")
            prepare(a).getOrThrow()
            assertTrue(runtime.isLoadedFor(a) && runtime.nativeGetModelTrainCtx() > 0)
            evidence("native_a_loaded")
            verifyGrammarSampler(runtime, ::evidence)
            val firstGeneration = runtime.nativeGetLoadedModelGeneration(a.absolutePath)
            assertTrue(firstGeneration > 0L)
            verifyChatPromptOverflow(runtime, a, firstGeneration, ::evidence)
            fun rejects(path: File, generation: Long) {
                var tokens = 0
                val output = String(runtime.nativeGenerateStreamWithTemp(
                    "Synthetic fixture", "", 1, 0f, 0, path.absolutePath, generation,
                    OnDeviceLlamaEngine.TokenCallback { tokens++ }
                ), Charsets.UTF_8)
                assertTrue(output.contains("The local chat model changed"))
                assertEquals(0, tokens)
            }

            val ctx = runtime.getActiveContextSize()
            assertEquals(KvCacheQuant.FP16, runtime.loadedKvRequest)
            // Simulate a RAM budget with no fitting context. Exact warm reuse
            // must not consult that budget or change the native generation.
            var budgetCalls = 0
            val reused = runtime.reloadContextConfig(ctx, KvCacheQuant.FP16) { _, _ ->
                budgetCalls++
                null to "Synthetic no-fit RAM"
            }.getOrThrow()
            assertEquals(ctx, reused.first)
            assertNull(reused.second)
            assertEquals(0, budgetCalls)
            assertEquals(firstGeneration, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            assertTrue(runtime.isLoadedFor(a))
            // A different KV request really requires a new allocation, so the
            // same no-fit budget still refuses it without evicting the model.
            assertTrue(runtime.reloadContextConfig(ctx, KvCacheQuant.Q8_0) { _, _ ->
                budgetCalls++
                null to "Synthetic no-fit RAM"
            }.isFailure)
            assertEquals(1, budgetCalls)
            assertEquals(firstGeneration, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            assertEquals(KvCacheQuant.FP16, runtime.loadedKvRequest)
            evidence("matching_context_reused_before_budget")
            val (kvReloadCtx, _) = runtime.reloadContextConfig(ctx, KvCacheQuant.Q8_0).getOrThrow()
            assertEquals(runtime.getActiveContextSize(), kvReloadCtx)
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(ctx, runtime.getActiveContextSize())
            // This records a successful native reload request, not the cache type
            // ultimately selected inside llama.cpp after any native fallback.
            assertEquals(KvCacheQuant.Q8_0, runtime.loadedKvRequest)
            evidence("same_context_kv_request_reloaded")
            assertTrue(runtime.nativeGetLoadedModelGeneration(a.absolutePath) != firstGeneration)
            rejects(a, firstGeneration)
            evidence("same_path_stale_generation_rejected")

            val chatCtx = 6144
            val (chatReloadCtx, _) = runtime.reloadContextConfig(chatCtx, KvCacheQuant.Q8_0).getOrThrow()
            assertEquals(runtime.getActiveContextSize(), chatReloadCtx)
            assertEquals(chatCtx, runtime.getActiveContextSize())
            // A failed native cap reload must stop the Agent before observation
            // or generation, even while the old larger native model survives.
            val largerGeneration = runtime.nativeGetLoadedModelGeneration(a.absolutePath)
            runtime.setModelFile(missing, 2)
            val rejected = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { inferenceSource = InferenceSource.OFFLINE },
                runtimeEngine = LlamaCppRuntime(runtime),
                observer = ScreenObserver { error("Agent observed without a verified context") },
                customDecider = { error("Agent generated without a verified context") }
            ).run("Synthetic model-dependent action") { rejected.add(it) }
            assertTrue(rejected.first() is AgentTraceEvent.Started)
            assertTrue(rejected.last() is AgentTraceEvent.Failed)
            assertEquals(2, rejected.size)
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(chatCtx, runtime.nativeGetActiveCtx())
            assertEquals(largerGeneration, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            runtime.setModelFile(a, 2)
            assertTrue(runtime.restoreChatContextAfterAgent())
            assertTrue(runtime.ensureAgentContext4K())
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(4096, runtime.getActiveContextSize())
            assertEquals(chatCtx, runtime.configuredContextSize)
            assertTrue(runtime.restoreChatContextAfterAgent())
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(chatCtx, runtime.getActiveContextSize())
            assertEquals(chatCtx, runtime.configuredContextSize)
            evidence("agent_runtime_context_preserves_chat_request")

            assertTrue(prepare(missing).isFailure)
            assertFalse(runtime.isLoadedFor(missing))
            assertTrue("A missing selection must not evict a valid loaded model", runtime.isLoadedFor(a))
            evidence("missing_rejected_a_retained")

            runtime.unload()
            runtime.configuredContextSize = 2048
            runtime.configuredKvQuant = KvCacheQuant.FP16
            verifyLateNativePreparation(runtime, a, b)
            evidence("timed_out_native_a_completed_before_b")
            assertTrue(runtime.isLoadedFor(b) && runtime.nativeGetModelTrainCtx() > 0)
            assertFalse("Previous model must no longer count as ready", runtime.isLoadedFor(a))
            evidence("native_b_loaded")
            assertEquals(0L, runtime.nativeGetLoadedModelGeneration(a.absolutePath))
            assertTrue(runtime.nativeGetLoadedModelGeneration(b.absolutePath) > firstGeneration)
            rejects(a, firstGeneration)
            evidence("replaced_model_generation_rejected")
            verifyCancellationBeforeNativeEntry(runtime, ::evidence)
            verifyCancellationInsideNativePrefill(runtime, b, ::evidence)
        } finally {
            runtime.unload()
        }
        assertFalse(runtime.isLoadedFor(b))
        assertNull(runtime.loadedKvRequest)
    }

    /** Actual tokenizer and generation admission, not a character estimate. */
    private fun verifyChatPromptOverflow(
        runtime: OnDeviceLlamaEngine, model: File, generation: Long, evidence: (String) -> Unit
    ) {
        assertEquals(2048, runtime.nativeGetActiveCtx())
        val longPrompt = "BEGIN FIXTURE " + "apple orange banana cherry ".repeat(4096) +
            " MIDDLE FIXTURE " + "grape lemon peach pear ".repeat(4096) + " END FIXTURE"
        var callbacks = 0
        val rejected = runtime.generateChatStreamCancellable(
            prompt = longPrompt, maxTokens = 64, temperature = 0f,
            expectAraReason = false, expectedModelPath = model.absolutePath,
            expectedModelGeneration = generation, onToken = { callbacks++ }, isCancelled = { false }
        )
        assertTrue(rejected.exceptionOrNull() is ChatContextOverflowException)
        assertEquals("Oversized Chat must not stream partial prompt output", 0, callbacks)
        assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
        evidence("chat_native_overflow_rejected_zero_callbacks")
        // Verify the same native generation remains usable without a model reload.
        val expected = "OK"
        val output = String(runtime.nativeGenerateStreamWithTemp(
            "Synthetic short chat: reply OK.", "root ::= \"OK\"", 64, 0f, 0,
            model.absolutePath, generation, OnDeviceLlamaEngine.TokenCallback { callbacks++ }
        ), Charsets.UTF_8)
        assertEquals(expected, output)
        assertTrue(callbacks > 0)
        assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
        evidence("chat_native_short_after_overflow_verified")
    }

    /** Actual JNI constrained generation. A token may only be accepted once. */
    private fun verifyGrammarSampler(runtime: OnDeviceLlamaEngine, evidence: (String) -> Unit) {
        val prompt = "Synthetic grammar sampler fixture."
        val expected = """{"action":"done","msg":"native sampler verified"}"""
        val literalGrammar = "root ::= \"" + expected.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val invalidGrammar = "root ::= nonexistent-rule"
        fun generate(grammar: String): String =
            String(runtime.nativeGenerateJson(prompt, grammar, 96), Charsets.UTF_8)

        assertEquals(expected, generate(literalGrammar))
        // A malformed grammar must fail rather than silently sample freely.
        assertEquals("""{"error":"Grammar initialization failed"}""", generate(invalidGrammar))
        var attempts = 0
        try {
            runtime.strictGbnfGrammar = true
            runtime.beforeGenerationForTest = { attempts++ }
            val rejected = runtime.inferActionCommandCancellable(prompt, invalidGrammar, 64) { false }
            assertTrue(rejected.isFailure)
            assertEquals("Native error must not trigger an unconstrained repair attempt", 1, attempts)
        } finally {
            runtime.beforeGenerationForTest = null
            runtime.strictGbnfGrammar = false
        }
        assertTrue(runtime.isLoaded())
        assertEquals("Chain must remain reusable after malformed grammar", expected, generate(literalGrammar))
        evidence("grammar_sampler_single_accept")
    }

    /** Real fixture model, no actual Android actions or provider requests. */
    private fun verifyCancellationBeforeNativeEntry(runtime: OnDeviceLlamaEngine, evidence: (String) -> Unit) {
        val worker = Executors.newSingleThreadExecutor()
        val attempts = AtomicInteger()
        val tokens = AtomicInteger()
        val stopped = AtomicBoolean(false)
        val prompt = "Hello, this is a synthetic local inference fixture."
        fun holdNext(entered: CountDownLatch, release: CountDownLatch) {
            runtime.beforeGenerationForTest = {
                attempts.incrementAndGet()
                entered.countDown()
                check(release.await(12, TimeUnit.SECONDS)) { "Native admission fixture barrier timed out" }
            }
        }
        try {
            // A Stop before the engine samples the fresh epoch must still win via the caller predicate.
            stopped.set(true)
            runtime.cancel()
            runtime.beforeGenerationForTest = { attempts.incrementAndGet() }
            assertTrue(runtime.generateChatStreamCancellable(
                prompt, maxTokens = 64, temperature = 0f, onToken = { tokens.incrementAndGet() },
                isCancelled = stopped::get
            ).isFailure)
            assertEquals(0, attempts.get())
            assertEquals(0, tokens.get())
            stopped.set(false)

            // Stop after the final request predicate/native epoch check but before JNI entry.
            val chatEntered = CountDownLatch(1)
            val chatRelease = CountDownLatch(1)
            holdNext(chatEntered, chatRelease)
            try {
                val chat = worker.submit<Result<String>> {
                    runtime.generateChatStreamCancellable(
                        prompt, maxTokens = 64, temperature = 0f, onToken = { tokens.incrementAndGet() },
                        isCancelled = stopped::get
                    )
                }
                assertTrue(chatEntered.await(8, TimeUnit.SECONDS))
                stopped.set(true)
                runtime.cancel()
                assertFalse(chat.isDone)
                chatRelease.countDown()
                assertTrue(chat.get(20, TimeUnit.SECONDS).isFailure)
                assertEquals(1, attempts.get())
                assertEquals(0, tokens.get())
                evidence("chat_pre_jni_stop_no_tokens")
            } finally {
                chatRelease.countDown()
            }

            val agentEntered = CountDownLatch(1)
            val agentRelease = CountDownLatch(1)
            attempts.set(0)
            holdNext(agentEntered, agentRelease)
            val trace = mutableListOf<AgentTraceEvent>()
            val agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    inferenceSource = InferenceSource.OFFLINE
                    executionMode = ExecutionMode.DRY_RUN
                },
                observer = ScreenObserver { ScreenObservation("isolated.fixture", emptyList()) },
                verifiedPerformer = { _, _ -> error("Cancelled fixture must not perform an action") },
                runtimeEngine = LlamaCppRuntime(runtime),
                maxSteps = 1,
                settleDelayMs = 0L
            )
            try {
                val done = worker.submit { agent.run("Inspect the isolated fixture and report its result", { trace.add(it) }) }
                assertTrue(agentEntered.await(8, TimeUnit.SECONDS))
                agent.cancel()
                assertFalse(done.isDone)
                agentRelease.countDown()
                done.get(20, TimeUnit.SECONDS)
                assertEquals(1, attempts.get())
                assertTrue(trace.last() is AgentTraceEvent.Cancelled)
                assertTrue(trace.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
                evidence("agent_pre_jni_stop_no_repair")
            } finally {
                agentRelease.countDown()
            }

            // A later owner samples a new epoch; old cancellation is not sticky.
            runtime.beforeGenerationForTest = null
            val fresh = runtime.generateChatStream(
                prompt, maxTokens = 64, temperature = 0f, onToken = {}
            )
            assertTrue("Fresh native generation failed: ${fresh.exceptionOrNull()?.javaClass?.simpleName}", fresh.isSuccess)
            evidence("fresh_generation_after_cancel_succeeded")
        } finally {
            runtime.beforeGenerationForTest = null
            worker.shutdown()
            assertTrue(worker.awaitTermination(20, TimeUnit.SECONDS))
        }
    }


    /**
     * The debug probe is armed only here. Its entry is reported by llama.cpp's
     * actual CPU callback during synchronous prefill, not a pre-JNI latch.
     * Require native decode status 2 (aborted), then a fresh generation.
     */
    private fun verifyCancellationInsideNativePrefill(
        runtime: OnDeviceLlamaEngine,
        model: File,
        evidence: (String) -> Unit
    ) {
        val probeEntered = 2
        val probeDecodeAborted = 4
        val worker = Executors.newSingleThreadExecutor()
        val trace = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.DRY_RUN
            },
            observer = ScreenObserver { ScreenObservation("isolated.fixture", emptyList()) },
            verifiedPerformer = { _, _ -> error("Cancelled prefill must never perform an action") },
            runtimeEngine = LlamaCppRuntime(runtime),
            maxSteps = 1,
            settleDelayMs = 0L
        )
        val generation = runtime.nativeGetLoadedModelGeneration(model.absolutePath)
        val context = runtime.nativeGetActiveCtx()
        assertTrue(generation > 0L && context in 1..4096)
        try {
            assertTrue("Arm native prefill abort probe", runtime.nativeArmPrefillAbortProbeForTest())
            val done = worker.submit {
                agent.run("Inspect the isolated fixture and report its distinct prefill result") { trace.add(it) }
            }
            val deadline = android.os.SystemClock.uptimeMillis() + 12_000L
            while (runtime.nativePrefillAbortProbeStateForTest() != probeEntered &&
                !done.isDone && android.os.SystemClock.uptimeMillis() < deadline) {
                android.os.SystemClock.sleep(20L)
            }
            assertEquals("CPU callback must be inside native prefill", probeEntered,
                runtime.nativePrefillAbortProbeStateForTest())
            assertFalse("The actual synchronous inference worker still owns the request", done.isDone)
            evidence("native_prefill_abort_callback_entered")
            val stopStart = android.os.SystemClock.elapsedRealtime()
            agent.cancel()
            done.get(20, TimeUnit.SECONDS)
            evidence("native_prefill_abort_drain_ms=${android.os.SystemClock.elapsedRealtime() - stopStart}")
            assertEquals("Pinned llama_decode must return aborted status 2",
                probeDecodeAborted, runtime.nativePrefillAbortProbeStateForTest())
            assertTrue(trace.lastOrNull() is AgentTraceEvent.Cancelled)
            assertTrue(trace.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
            assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
            assertEquals(context, runtime.nativeGetActiveCtx())
            assertTrue(runtime.isLoadedFor(model))
            evidence("native_prefill_abort_callback_verified")
        } finally {
            agent.cancel()
            worker.shutdown()
            assertTrue("Actual native inference must drain", worker.awaitTermination(25, TimeUnit.SECONDS))
            assertTrue("Clear debug probe only after drain", runtime.nativeResetPrefillAbortProbeForTest())
        }
        val expected = """{"action":"done","msg":"fresh after aborted prefill"}"""
        val grammar = "root ::= \"" + expected.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val fresh = String(runtime.nativeGenerateJson("Synthetic post-abort fixture", grammar, 96), Charsets.UTF_8)
        assertTrue("Fresh native generation must succeed with clean KV after prefill abort", fresh == expected)
        assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
        assertEquals(context, runtime.nativeGetActiveCtx())
        evidence("fresh_generation_after_native_prefill_abort_succeeded")
    }

    private fun verifyLateNativePreparation(runtime: OnDeviceLlamaEngine, a: File, b: File) = runBlocking {
        val worker = Executors.newSingleThreadExecutor()
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bStarted = CountDownLatch(1)
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                awaitLocalModelPreparation(worker, timeoutMs = 2_000) {
                    waiting.countDown()
                    // Hold immediately before the real JNI load. This simulates a
                    // preparation that continues even if its caller stops waiting.
                    while (true) {
                        try {
                            check(release.await(12, TimeUnit.SECONDS))
                            break
                        } catch (_: InterruptedException) {
                            // Deliberately continue; the caller timed out, not the worker.
                        }
                    }
                    runtime.setModelFile(a, 2)
                    runtime.loadModelOnCurrentWorker(a, 2).getOrThrow()
                    runtime.isLoadedFor(a)
                }
            }
            assertTrue("First request reached the worker", waiting.await(5, TimeUnit.SECONDS))
            assertEquals("A long load must report timeout, not unavailability", LocalModelPreparation.TIMED_OUT, first.await())
            assertFalse("A must still be unloaded while its preparation is held", runtime.isLoadedFor(a))

            val second = async(start = CoroutineStart.UNDISPATCHED) {
                awaitLocalModelPreparation(worker, timeoutMs = 100_000) {
                    bStarted.countDown()
                    if (!runtime.isLoadedFor(a)) false else {
                        runtime.setModelFile(b, 2)
                        runtime.loadModelOnCurrentWorker(b, 2).getOrThrow()
                        runtime.isLoadedFor(b)
                    }
                }
            }
            assertFalse("B cannot overtake the held preparation", bStarted.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertEquals("B must load after late A completed", LocalModelPreparation.READY, second.await())
        } finally {
            release.countDown()
            worker.shutdownNow()
            assertTrue("Fixture worker must terminate", worker.awaitTermination(45, TimeUnit.SECONDS))
        }
    }
}
