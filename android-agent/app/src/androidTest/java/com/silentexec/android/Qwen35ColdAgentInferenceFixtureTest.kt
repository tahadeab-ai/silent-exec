package com.silentexec.android

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exact catalog Qwen35 2B quantization, one non-dispatching native JSON inference.
 * No Activity, AccessibilityService, agent orchestrator, network, or action performer.
 */
class Qwen35ColdAgentInferenceFixtureTest {
    @Test
    fun coldAgentOneSyntheticJsonNoDispatch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("qwen2bColdFixture") == "true")
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.SUPPORTED_ABIS.first() == "x86_64")
        check(Build.VERSION.SDK_INT == 35)
        check(Build.FINGERPRINT.contains("generic", ignoreCase = true) ||
            Build.FINGERPRINT.contains("sdk_gphone", ignoreCase = true) ||
            Build.MODEL.contains("sdk_gphone", ignoreCase = true))
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertNull("Disposable emulator must remain offline", connectivity.activeNetwork)
        val model = File(context.filesDir, "Qwen3.5-2B-Q4_K_M.gguf")
        // Workflow independently verifies both the host bytes and app-private
        // destination SHA-256, before launching this sole test.
        assertTrue(model.isFile && model.canRead())
        assertEquals(1_280_835_840L, model.length())
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)
        val memory = checkNotNull(context.getSystemService(ActivityManager::class.java))
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("qwen2b", stage) })
        fun metrics(stage: String) {
            val info = ActivityManager.MemoryInfo().also(memory::getMemoryInfo)
            val peakKb = runCatching {
                File("/proc/self/status").useLines { lines ->
                    lines.firstOrNull { it.startsWith("VmHWM:") }
                        ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
                }
            }.getOrNull() ?: -1L
            inst.sendStatus(2, Bundle().apply {
                putString("qwen2b_metric",
                    "$stage avail_mib=${info.availMem / (1024L * 1024L)} total_mib=${info.totalMem / (1024L * 1024L)} pss_kib=${Debug.getPss()} peak_rss_kib=$peakKb low_memory=${info.lowMemory}")
            })
        }
        val before = ActivityManager.MemoryInfo().also(memory::getMemoryInfo)
        assertTrue("Require at least 3 GiB available before this representative cloud load",
            !before.lowMemory && before.availMem >= 3L * 1024L * 1024L * 1024L)
        metrics("before_load")
        val runtime = OnDeviceLlamaEngine(context)
        try {
            assertFalse("Cold native fixture must not reuse an existing model", runtime.nativeIsLoaded())
            runtime.configuredContextSize = 32768
            runtime.configuredKvQuant = KvCacheQuant.Q8_0
            runtime.setModelFile(model, 2)
            val loadStart = SystemClock.elapsedRealtime()
            runtime.loadAgentModelOnCurrentWorker(model, 2).getOrThrow()
            val loadMs = SystemClock.elapsedRealtime() - loadStart
            assertTrue(runtime.isLoadedFor(model))
            val bounded = runtime.nativeGetActiveCtx()
            assertTrue("Cold native Agent context must be bounded", bounded in 1..4096)
            assertEquals(32768, runtime.configuredContextSize)
            assertTrue(runtime.hasPendingChatContextRestore())
            val generation = runtime.nativeGetLoadedModelGeneration(model.absolutePath)
            assertTrue(generation > 0L)
            assertTrue(runtime.ensureAgentContext4K())
            assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
            assertEquals(bounded, runtime.nativeGetActiveCtx())
            evidence("cold_bound_verified")
            inst.sendStatus(2, Bundle().apply { putString("qwen2b_timing", "load_ms=$loadMs active_ctx=$bounded") })
            metrics("after_load")

            val userPrompt = PromptFormatter.buildCompactAgentPrompt(
                userGoal = "Find the Fixture item.",
                foregroundPkg = "com.example.fixture",
                compactScreen = "[1] b:Fixture"
            )
            val prompt = PromptFormatter.buildChatMLPrompt(
                systemPrompt = PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT,
                userQuery = userPrompt,
                enableThinking = false,
                jsonPrefill = true
            )
            // Direct raw Agent JSON path runs one JNI generation, without the
            // higher-level parser's fallback retries or any executor.
            val calls = AtomicInteger()
            val timedOut = AtomicBoolean(false)
            val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "qwen2b-fixture-timeout").apply { isDaemon = true }
            }
            runtime.beforeGenerationForTest = { calls.incrementAndGet() }
            val generateStart = SystemClock.elapsedRealtime()
            val timeout = watchdog.schedule(Runnable {
                timedOut.set(true)
                runtime.cancel()
            }, 120, TimeUnit.SECONDS)
            val raw = try {
                runtime.inferPlanOrActionJsonCancellable(
                    userQuery = prompt,
                    grammarText = "",
                    maxTokens = 96,
                    isCancelled = timedOut::get
                ).getOrElse { failure ->
                    throw AssertionError("Synthetic native inference failed (${failure.javaClass.simpleName})")
                }
            } finally {
                timeout.cancel(false)
                watchdog.shutdownNow()
                check(watchdog.awaitTermination(5, TimeUnit.SECONDS))
                runtime.beforeGenerationForTest = null
            }
            assertFalse("Native inference exceeded 120-second watchdog", timedOut.get())
            assertEquals("Exactly one JNI generation; no retry", 1, calls.get())
            assertTrue("Native output must contain actual generated content",
                raw.trim().removePrefix("{").removeSuffix("}").trim().isNotEmpty() && !raw.trimStart().startsWith("{\"error\":"))
            val generateMs = SystemClock.elapsedRealtime() - generateStart
            // A parse failure is recorded separately, never claimed as a
            // successful GUI action. This is native-crash reproduction only.
            val parsed = runCatching { PromptFormatter.parsePlanOrSingleAction(raw) }.isSuccess
            inst.sendStatus(2, Bundle().apply {
                putString("qwen2b_timing", "generate_ms=$generateMs native_calls=${calls.get()} parsed=$parsed")
            })
            evidence("one_nonempty_native_result_no_dispatch")
            metrics("after_generation")
            assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
            assertEquals(bounded, runtime.nativeGetActiveCtx())
            assertTrue(runtime.hasPendingChatContextRestore())
            runtime.cancel()
            assertEquals(generation, runtime.nativeGetLoadedModelGeneration(model.absolutePath))
            assertEquals(bounded, runtime.nativeGetActiveCtx())
            assertTrue(runtime.hasPendingChatContextRestore())
            assertEquals(32768, runtime.configuredContextSize)
            assertNull("No network may become active", connectivity.activeNetwork)
            evidence("cancel_kept_bounded_context")
        } finally {
            runtime.closeAfterOwnerDrain().getOrThrow()
            assertFalse("Native model must be released", runtime.nativeIsLoaded())
        }
        metrics("after_release")
        evidence("native_released_no_chat_reallocation")
    }
}
