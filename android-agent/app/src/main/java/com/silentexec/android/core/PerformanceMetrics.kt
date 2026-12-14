package com.silentexec.android.core

import android.os.Debug
import com.silentexec.android.nlp.KvCacheQuant
import java.util.Locale

data class AgentStepBreakdown(
    val step: Int,
    val observeMs: Long,
    val inferMs: Long,
    val actMs: Long,
    val verifyMs: Long
) {
    val totalMs: Long get() = observeMs + inferMs + actMs + verifyMs
}

/**
 * Real 4-metric performance telemetry:
 * 1. appStartupMs (Application.onCreate -> first frame drawn)
 * 2. modelLoadMs (local GGUF / LiteRT-LM load time)
 * 3. firstTokenMs (TTFT per response)
 * 4. agentStepMs (per-step observe + infer + act + verify breakdown)
 */
object PerformanceMetrics {

    private val lock = Any()

    @Volatile
    private var appOnCreateMs: Long = 0L

    @Volatile
    var appStartupMs: Long = 0L
        private set

    @Volatile
    var modelLoadMs: Long = 0L
        private set

    @Volatile
    var lastLoadedModelName: String = ""
        private set

    @Volatile
    var lastFirstTokenMs: Long = 0L
        private set

    private val firstTokenSamples = mutableListOf<Long>()
    private val agentStepBreakdowns = mutableListOf<AgentStepBreakdown>()

    fun markAppOnCreate(nowMs: Long = System.currentTimeMillis()) {
        appOnCreateMs = nowMs
    }

    fun markFirstFrameDrawn(nowMs: Long = System.currentTimeMillis()) {
        val start = appOnCreateMs
        if (start > 0L && appStartupMs == 0L) {
            appStartupMs = (nowMs - start).coerceAtLeast(1L)
            CrashDiagnosticStore.recordEvent("PERF_STARTUP", "appStartupMs=${appStartupMs}ms")
        }
    }

    fun recordAppStartupMs(ms: Long) {
        appStartupMs = ms.coerceAtLeast(0L)
    }

    fun recordModelLoadMs(ms: Long, modelName: String = "") {
        modelLoadMs = ms.coerceAtLeast(0L)
        if (modelName.isNotBlank()) {
            lastLoadedModelName = modelName
        }
        CrashDiagnosticStore.recordEvent("PERF_MODEL_LOAD", "modelLoadMs=${modelLoadMs}ms")
    }

    fun recordFirstTokenMs(ms: Long, engineLabel: String = "") {
        val clamped = ms.coerceAtLeast(0L)
        lastFirstTokenMs = clamped
        synchronized(lock) {
            if (firstTokenSamples.size >= 50) firstTokenSamples.removeAt(0)
            firstTokenSamples.add(clamped)
        }
        CrashDiagnosticStore.recordEvent("PERF_TTFT", "firstTokenMs=${clamped}ms")
    }

    fun recordAgentStep(
        step: Int,
        observeMs: Long,
        inferMs: Long,
        actMs: Long,
        verifyMs: Long
    ) {
        val breakdown = AgentStepBreakdown(
            step = step,
            observeMs = observeMs.coerceAtLeast(0L),
            inferMs = inferMs.coerceAtLeast(0L),
            actMs = actMs.coerceAtLeast(0L),
            verifyMs = verifyMs.coerceAtLeast(0L)
        )
        synchronized(lock) {
            if (agentStepBreakdowns.size >= 50) agentStepBreakdowns.removeAt(0)
            agentStepBreakdowns.add(breakdown)
        }
        CrashDiagnosticStore.recordEvent(
            "PERF_AGENT_STEP",
            "step=$step total=${breakdown.totalMs}ms (obs=${breakdown.observeMs}, inf=${breakdown.inferMs}, act=${breakdown.actMs}, ver=${breakdown.verifyMs})"
        )
    }

    fun avgFirstTokenMs(): Long {
        synchronized(lock) {
            if (firstTokenSamples.isEmpty()) return 0L
            return firstTokenSamples.sum() / firstTokenSamples.size
        }
    }

    fun lastAgentStep(): AgentStepBreakdown? {
        synchronized(lock) {
            return agentStepBreakdowns.lastOrNull()
        }
    }

    fun avgAgentStepMs(): Long {
        synchronized(lock) {
            if (agentStepBreakdowns.isEmpty()) return 0L
            return agentStepBreakdowns.sumOf { it.totalMs } / agentStepBreakdowns.size
        }
    }

    fun nativeHeapAllocatedMb(): Double {
        return runCatching {
            Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
        }.getOrDefault(0.0)
    }

    fun estimateKvCacheMb(contextSize: Int, kvQuant: KvCacheQuant): Double {
        val bytesPerToken = when (kvQuant) {
            KvCacheQuant.FP16 -> 131_072.0 // ~128 KB/token for ~1.5B-2B model
            KvCacheQuant.Q8_0 -> 65_536.0
            KvCacheQuant.Q4_0 -> 32_768.0
        }
        return (contextSize.coerceAtLeast(0) * bytesPerToken) / (1024.0 * 1024.0)
    }

    fun formatSummary(
        contextSize: Int = 4096,
        kvQuant: KvCacheQuant = KvCacheQuant.Q8_0,
        includeModelName: Boolean = true
    ): String {
        val effectiveCtx = contextSize.coerceIn(512, 262144)
        val lastStep = lastAgentStep()
        val stepStr = if (lastStep != null) {
            "${lastStep.totalMs}ms (obs=${lastStep.observeMs}ms, inf=${lastStep.inferMs}ms, act=${lastStep.actMs}ms, ver=${lastStep.verifyMs}ms)"
        } else {
            "none"
        }
        val nativeMb = String.format(Locale.US, "%.1f", nativeHeapAllocatedMb())
        val kvMb = String.format(Locale.US, "%.1f", estimateKvCacheMb(effectiveCtx, kvQuant))
        return buildString {
            appendLine("appStartupMs: ${appStartupMs}ms")
            appendLine("modelLoadMs: ${modelLoadMs}ms${if (includeModelName && lastLoadedModelName.isNotBlank()) " ($lastLoadedModelName)" else ""}")
            appendLine("firstTokenMs: last=${lastFirstTokenMs}ms avg=${avgFirstTokenMs()}ms")
            appendLine("agentStepMs: last=$stepStr avg=${avgAgentStepMs()}ms")
            appendLine("nativeHeapMb: ${nativeMb}MB | kvCacheEstMb: ${kvMb}MB (${kvQuant.name} @ ${effectiveCtx})")
        }.trimEnd()
    }

    fun reset() {
        appOnCreateMs = 0L
        appStartupMs = 0L
        modelLoadMs = 0L
        lastLoadedModelName = ""
        lastFirstTokenMs = 0L
        synchronized(lock) {
            firstTokenSamples.clear()
            agentStepBreakdowns.clear()
        }
    }
}
