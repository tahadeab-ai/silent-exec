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
 * Exact catalog Qwen35 2B quantization, one non-dispatching native JSON token microprobe.
 * No Activity, AccessibilityService, agent orchestrator, network, or action performer.
 */
class Qwen35FirstTokenDiagnosticFixtureTest {
    @Test
    fun coldAgentFirstTokenNoDispatch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("qwen2bFirstTokenFixture") == "true")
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
            assertTrue("Cold native load failed", runtime.loadAgentModelOnCurrentWorker(model, 2).isSuccess)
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

            // Same synthetic goal/UI as baseline run 52091167963. Only the
            // prepared local request is serialized, once, with the new source.
            val prepared = PromptFormatter.prepareCompactAgentPrompt(
                userGoal = "Find the Fixture item.",
                foregroundPkg = "com.example.fixture",
                compactScreen = "[1] b:Fixture"
            )
            assertEquals(PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT, prepared.systemPrompt)
            assertEquals("Goal: Find the Fixture item.\nForeground: com.example.fixture\nUI: [1] b:Fixture", prepared.userQuery)
            assertTrue(prepared.jsonPrefill)
            val prompt = prepared.render()
            assertEquals(889, prompt.length)
            for (role in listOf("system", "user", "assistant")) {
                assertEquals(1, Regex(Regex.escape("<|im_start|>$role\n")).findAll(prompt).count())
            }
            assertTrue(prompt.endsWith("<|im_start|>assistant\n<think></think>\n{"))
            inst.sendStatus(2, Bundle().apply {
                putString("qwen2b_prompt", "single_chatml chars=889 baseline_double_chars=1700")
            })
            // Deliberately bypass the production min-64-token policy only in
            // this isolated debug test, after verified cold context admission.
            // No Activity, parser, planner, output sink or action performer.
            val calls = AtomicInteger()
            val timedOut = AtomicBoolean(false)
            val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "qwen2b-first-token-watchdog").apply { isDaemon = true }
            }
            val generateStart = SystemClock.elapsedRealtime()
            val timeout = watchdog.schedule(Runnable {
                timedOut.set(true)
                runtime.cancel()
            }, 120, TimeUnit.SECONDS)
            var result = "UNCLASSIFIED_NATIVE_ERROR"
            try {
                check(!timedOut.get())
                check(calls.incrementAndGet() == 1)
                val bytes = runtime.nativeGenerateJson(prompt, "", 1)
                try {
                    // Exact metadata/error allowlist only. Never emit generated
                    // bytes, token values, prompt, or exception messages.
                    fun exactError(message: String): Boolean =
                        bytes.contentEquals("""{"error":"$message"}""".toByteArray(Charsets.UTF_8))
                    val isError = """{"error":""".toByteArray(Charsets.UTF_8).let { prefix ->
                        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }
                    }
                    result = when {
                        timedOut.get() -> "WATCHDOG_CANCELLED"
                        exactError("Generation cancelled") -> "NATIVE_CANCELLED_WITHOUT_WATCHDOG"
                        exactError("Prompt decode failed") -> "PREFILL_DECODE_FAILED"
                        isError -> "NATIVE_ERROR"
                        bytes.isEmpty() -> "NO_TOKEN_CONTENT"
                        else -> "ONE_TOKEN_CONTENT"
                    }
                } finally {
                    bytes.fill(0)
                }
            } catch (_: Throwable) {
                // Exception detail is not admissible in logs.
                result = if (timedOut.get()) "WATCHDOG_CANCELLED" else "NATIVE_CALL_EXCEPTION"
            } finally {
                timeout.cancel(false)
                watchdog.shutdownNow()
                check(watchdog.awaitTermination(5, TimeUnit.SECONDS))
            }
            val generateMs = SystemClock.elapsedRealtime() - generateStart
            if (timedOut.get()) result = "WATCHDOG_CANCELLED"
            assertEquals("Exactly one direct JNI invocation", 1, calls.get())
            inst.sendStatus(2, Bundle().apply {
                putString("qwen2b_first_token", "status=$result elapsed_ms=$generateMs native_calls=1 watchdog=${timedOut.get()}")
            })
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
            assertTrue("Bounded native release failed", runtime.closeAfterOwnerDrain().isSuccess)
            assertFalse("Native model must be released", runtime.nativeIsLoaded())
        }
        metrics("after_release")
        evidence("native_released_no_chat_reallocation")
    }
}
