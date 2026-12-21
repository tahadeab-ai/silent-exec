package com.silentexec.android

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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

            val ctx = runtime.getActiveContextSize()
            assertEquals(KvCacheQuant.FP16, runtime.loadedKvRequest)
            runtime.reloadContextConfig(ctx, KvCacheQuant.Q8_0).getOrThrow()
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(ctx, runtime.getActiveContextSize())
            // This records a successful native reload request, not the cache type
            // ultimately selected inside llama.cpp after any native fallback.
            assertEquals(KvCacheQuant.Q8_0, runtime.loadedKvRequest)
            evidence("same_context_kv_request_reloaded")

            val chatCtx = 6144
            runtime.reloadContextConfig(chatCtx, KvCacheQuant.Q8_0).getOrThrow()
            assertEquals(chatCtx, runtime.getActiveContextSize())
            runtime.ensureAgentContext4K()
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(4096, runtime.getActiveContextSize())
            assertEquals(chatCtx, runtime.configuredContextSize)
            runtime.restoreChatContextAfterAgent()
            assertTrue(runtime.isLoadedFor(a))
            assertEquals(chatCtx, runtime.getActiveContextSize())
            assertEquals(chatCtx, runtime.configuredContextSize)
            evidence("agent_runtime_context_preserves_chat_request")

            assertTrue(prepare(missing).isFailure)
            assertFalse(runtime.isLoadedFor(missing))
            assertTrue("A missing selection must not evict a valid loaded model", runtime.isLoadedFor(a))
            evidence("missing_rejected_a_retained")

            prepare(b).getOrThrow()
            assertTrue(runtime.isLoadedFor(b) && runtime.nativeGetModelTrainCtx() > 0)
            assertFalse("Previous model must no longer count as ready", runtime.isLoadedFor(a))
            evidence("native_b_loaded")
        } finally {
            runtime.unload()
        }
        assertFalse(runtime.isLoadedFor(b))
        assertNull(runtime.loadedKvRequest)
    }
}
