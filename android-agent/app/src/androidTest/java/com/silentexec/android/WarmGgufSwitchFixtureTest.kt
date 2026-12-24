package com.silentexec.android

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.CompletableDeferred
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.LocalModelPreparation
import com.silentexec.android.ui.awaitLocalModelPreparation
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
            prepare(a).getOrThrow()
            assertTrue(runtime.isLoadedFor(a) && runtime.nativeGetModelTrainCtx() > 0)
            evidence("native_a_loaded")
            val firstGeneration = runtime.nativeGetLoadedModelGeneration(a.absolutePath)
            assertTrue(firstGeneration > 0L)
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
            runtime.ensureAgentContext4K()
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
        } finally {
            runtime.unload()
        }
        assertFalse(runtime.isLoadedFor(b))
        assertNull(runtime.loadedKvRequest)
        verifyFinalActivityOwnerRetirement(a, ::evidence)
    }

    /**
     * Real retained ViewModels and final Activity destruction. The JNI model
     * load runs on a tracked fixture worker which intentionally has not returned
     * when the original Activity finishes. No simulated native state.
     */
    private fun verifyFinalActivityOwnerRetirement(a: File, evidence: (String) -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        fun launch(): MainActivity = inst.startActivitySync(
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ) as MainActivity
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun onMain(condition: () -> Boolean): Boolean {
            var result = false
            inst.runOnMainSync { result = condition() }
            return result
        }

        val worker = Executors.newSingleThreadExecutor()
        val releaseOld = CountDownLatch(1)
        val loadedOld = CountDownLatch(1)
        val cleanedOld = CountDownLatch(1)
        val cleanedNext = CountDownLatch(1)
        val oldLease = CompletableDeferred<Unit>()
        val nextLease = CompletableDeferred<Unit>()
        val loadResult = AtomicReference<Result<Unit>>()
        var oldActivity: MainActivity? = null
        var nextActivity: MainActivity? = null
        lateinit var oldVm: SilentExecSessionViewModel
        lateinit var nextVm: SilentExecSessionViewModel
        try {
            val old = launch()
            oldActivity = old
            inst.runOnMainSync {
                oldVm = ViewModelProvider(old)[SilentExecSessionViewModel::class.java]
                assertTrue(oldVm.hasRuntimeAdmission())
                oldVm.onClearedHookForTest = { cleanedOld.countDown() }
                oldVm.chatState.composerText = "fixture old draft"
                assertTrue(oldVm.agentModelWork.track(oldLease))
            }
            worker.execute {
                try {
                    val result = runCatching {
                        oldVm.llamaEngine.configuredContextSize = 2048
                        oldVm.llamaEngine.configuredKvQuant = KvCacheQuant.FP16
                        oldVm.llamaEngine.setModelFile(a, 2)
                        oldVm.llamaEngine.loadModelOnCurrentWorker(a, 2).getOrThrow()
                    }
                    loadResult.set(result)
                    loadedOld.countDown()
                    // Deliberately keep the actual worker alive beyond UI destruction.
                    check(releaseOld.await(60, TimeUnit.SECONDS))
                } finally {
                    oldLease.complete(Unit)
                }
            }
            assertTrue("Old actual GGUF load did not return", loadedOld.await(45, TimeUnit.SECONDS))
            checkNotNull(loadResult.get()).getOrThrow()
            assertTrue(oldVm.llamaEngine.isLoadedFor(a))
            val oldGeneration = oldVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath)
            assertTrue(oldGeneration > 0L)
            inst.runOnMainSync { old.finish() }
            await("Old Activity did not finally retire") {
                onMain { old.isDestroyed && !old.isChangingConfigurations && !oldVm.hasRuntimeAdmission() }
            }
            assertEquals(1L, cleanedOld.count)
            assertTrue(oldVm.agentModelWork.hasOutstandingWork())
            // JNI proof probe only: while the tracked worker owns the loaded model,
            // final teardown must not have unloaded its real native context.
            assertTrue(oldVm.llamaEngine.nativeIsLoaded())
            assertEquals(oldGeneration, oldVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath))

            val next = launch()
            nextActivity = next
            inst.runOnMainSync {
                nextVm = ViewModelProvider(next)[SilentExecSessionViewModel::class.java]
                assertTrue(nextVm !== oldVm)
                assertFalse(nextVm.hasRuntimeAdmission())
                nextVm.chatState.composerText = "fixture replacement draft"
                assertFalse(next.tryStartFloatingAgentGoal("Open Settings"))
                assertFalse(nextVm.agentModelWork.track(nextLease))
                assertEquals("fixture replacement draft", nextVm.chatState.composerText)
                assertFalse(nextVm.uiState.isRunning)
            }
            assertFalse("Cleanup overtook the held worker", cleanedOld.await(300, TimeUnit.MILLISECONDS))
            assertTrue(oldVm.llamaEngine.nativeIsLoaded())
            evidence("retired_activity_blocks_new_owner_while_real_model_held")

            releaseOld.countDown()
            assertTrue("Actual native cleanup did not complete", cleanedOld.await(30, TimeUnit.SECONDS))
            await("Replacement Activity did not acquire owner") {
                onMain { nextVm.hasRuntimeAdmission() && MainActivity.activeInstance === next }
            }
            assertFalse(nextVm.llamaEngine.nativeIsLoaded())
            assertEquals(0L, nextVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath))
            assertFalse(oldVm.hasRuntimeAdmission())
            inst.runOnMainSync {
                assertEquals("fixture replacement draft", nextVm.chatState.composerText)
                assertFalse(oldVm.agentModelWork.track(CompletableDeferred<Unit>()))
                assertFalse(old.tryStartFloatingAgentGoal("Open Settings"))
                assertTrue(nextVm.agentModelWork.track(nextLease))
                nextVm.onClearedHookForTest = { cleanedNext.countDown() }
            }
            evidence("actual_gguf_unloaded_before_replacement_admission")

            // The replacement owns a fresh model instance; require genuine JNI load.
            try {
                nextVm.llamaEngine.configuredContextSize = 2048
                nextVm.llamaEngine.configuredKvQuant = KvCacheQuant.FP16
                nextVm.llamaEngine.setModelFile(a, 2)
                nextVm.llamaEngine.loadModelOnCurrentWorker(a, 2).getOrThrow()
                assertTrue(nextVm.llamaEngine.isLoadedFor(a))
                val newGeneration = nextVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath)
                assertTrue(newGeneration > oldGeneration)
                assertTrue(oldVm.llamaEngine.loadModelOnCurrentWorker(a, 2).isFailure)
                assertEquals(newGeneration, nextVm.llamaEngine.nativeGetLoadedModelGeneration(a.absolutePath))
                evidence("replacement_gguf_loaded_stale_owner_rejected")
            } finally {
                nextLease.complete(Unit)
            }
            inst.runOnMainSync { next.finish() }
            assertTrue("Replacement cleanup did not finish", cleanedNext.await(30, TimeUnit.SECONDS))
            assertFalse(nextVm.llamaEngine.nativeIsLoaded())
            evidence("replacement_final_native_cleanup_verified")
        } finally {
            releaseOld.countDown()
            nextLease.complete(Unit)
            inst.runOnMainSync {
                oldActivity?.let { if (!it.isDestroyed) it.finish() }
                nextActivity?.let { if (!it.isDestroyed) it.finish() }
            }
            worker.shutdown()
            assertTrue("Fixture worker must terminate", worker.awaitTermination(45, TimeUnit.SECONDS))
        }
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
