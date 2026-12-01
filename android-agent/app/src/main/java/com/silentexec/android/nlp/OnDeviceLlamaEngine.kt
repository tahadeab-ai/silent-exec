package com.silentexec.android.nlp

import android.app.ActivityManager
import android.content.Context
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.CrashDiagnosticStore
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Real On-Device llama.cpp Inference Engine for SilentExec Android.
 * Communicates with `libllama_jni.so` compiled via NDK for fast arm64-v8a offline execution.
 */
class OnDeviceLlamaEngine(
    context: Context? = null
) : InferenceEngine {

    @Volatile
    private var appContext: Context? = context?.applicationContext ?: context

    override val engineName: String = "llama.cpp"

    fun interface TokenCallback {
        fun onToken(token: String)
    }

    companion object {
        val isNativeLoaded: Boolean = try {
            System.loadLibrary("llama_jni")
            true
        } catch (_: Throwable) {
            false
        }
        const val MIN_MODEL_SIZE_BYTES = 5_000_000L // 5 MB
        const val MIN_FREE_RAM_MB = 350L

        /**
         * Resolves the canonical absolute model path under filesDir/models/<fileName>.
         */
        fun resolveCanonicalModelFile(filesDir: File, fileName: String): File {
            val baseName = File(fileName.trim()).name
            return File(File(filesDir, "models"), baseName).absoluteFile
        }
    }

    @Volatile
    private var configuredModelFile: File? = null

    @Volatile
    private var configuredThreads: Int = 4

    @Volatile
    var strictGbnfGrammar: Boolean = false

    private val inferenceDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "llama-inference").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    fun attachContext(context: Context?) {
        appContext = context?.applicationContext ?: context
    }

    external fun nativeLoadModel(modelPath: String, threads: Int): Boolean
    external fun nativeGetLastError(): String
    external fun nativeIsLoaded(): Boolean
    external fun nativeCancelGeneration()
    external fun nativeUnload()
    external fun nativeGenerateJson(prompt: String, grammarText: String, maxTokens: Int): String
    external fun nativeGenerateStream(
        prompt: String,
        grammarText: String,
        maxTokens: Int,
        callback: TokenCallback?
    ): String

    override fun cancel() {
        if (isNativeLoaded) {
            runCatching { nativeCancelGeneration() }
        }
    }

    /**
     * Configures the active GGUF model file for lazy background loading.
     */
    override fun setModelFile(modelFile: File?, threads: Int) {
        configuredModelFile = modelFile
        configuredThreads = threads
    }

    /**
     * Returns free device RAM in MB if Context is attached, or null in headless unit tests.
     */
    fun getFreeRamMb(): Long? {
        val ctx = appContext ?: return null
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            memInfo.availMem / (1024L * 1024L)
        }.getOrNull()
    }

    /**
     * Pre-inference RAM guard: prevents OS LMK/OOM kills on mobile when foreground apps
     * (e.g. YouTube, WhatsApp) consume available memory.
     */
    fun checkAvailableRamOrThrow() {
        val ctx = appContext ?: return
        val am = runCatching {
            ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }.getOrNull() ?: return

        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / (1024L * 1024L)
        if (memInfo.lowMemory || availMb < MIN_FREE_RAM_MB) {
            val msg = "Low device RAM (${availMb}MB free). Switch to Cloud API or close background apps."
            CrashDiagnosticStore.recordEvent("RAM_GUARD", msg)
            throw IllegalStateException(msg)
        }
    }

    /**
     * Validates that the model file exists and is at least 5 MB.
     * Returns null if valid, or a clean user-facing error message if invalid.
     */
    fun validateModelFile(modelFile: File?): String? {
        if (modelFile == null || !modelFile.exists()) {
            return "ملف النموذج غير موجود. يرجى تحميل نموذج من تبويب النماذج أو اختيار Cloud API من الإعدادات"
        }
        if (!modelFile.canRead()) {
            return "تعذر قراءة ملف النموذج (${modelFile.absolutePath}). يرجى إعادة تحميله من تبويب النماذج"
        }
        if (modelFile.length() <= MIN_MODEL_SIZE_BYTES) {
            return "ملف النموذج غير صالح أو أصغر من 5 ميجابايت (${modelFile.name}). يرجى إعادة تحميله من تبويب النماذج"
        }
        return null
    }

    /**
     * Loads a quantized GGUF model into memory for fast inference.
     * Guarded with file checks (>= 5 MB) and JNI exception safety.
     */
    @Synchronized
    fun loadModel(modelFile: File, threads: Int = 4): Boolean {
        if (!isNativeLoaded) {
            CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Native library libllama_jni.so not loaded")
            return false
        }
        if (validateModelFile(modelFile) != null) {
            return false
        }
        configuredModelFile = modelFile
        configuredThreads = threads
        CrashDiagnosticStore.updateRuntimeSnapshot(activeModel = modelFile.name)
        CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Loading ${modelFile.name} (threads=$threads)")
        return try {
            val ok = nativeLoadModel(modelFile.absolutePath, threads)
            if (ok) {
                CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Loaded ${modelFile.name} OK (n_ctx=2048, n_batch=256)")
            } else {
                val err = runCatching { nativeGetLastError() }.getOrDefault("unknown")
                CrashDiagnosticStore.recordEvent("LLAMA_ERR", "Load failed for ${modelFile.name}: $err")
            }
            ok
        } catch (t: Throwable) {
            CrashDiagnosticStore.recordEvent("LLAMA_ERR", "Load exception: ${t.message}")
            false
        }
    }

    /**
     * Lazily loads the active GGUF file on a background thread if not yet loaded.
     */
    override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (Result<Unit>) -> Unit) {
        val validationError = validateModelFile(modelFile)
        if (validationError != null) {
            onComplete(Result.failure(IllegalStateException(validationError)))
            return
        }
        if (isLoaded()) {
            onComplete(Result.success(Unit))
            return
        }
        thread(name = "llama-model-loader") {
            val ok = loadModel(modelFile, threads)
            if (ok) {
                onComplete(Result.success(Unit))
            } else {
                val nativeErr = runCatching {
                    if (isNativeLoaded) nativeGetLastError() else "Native library not loaded"
                }.getOrDefault("")
                val detail = if (nativeErr.isNotBlank()) " ($nativeErr)" else ""
                onComplete(Result.failure(IllegalStateException("فشل تحميل النموذج المحلي: ${modelFile.name}$detail")))
            }
        }
    }

    /**
     * Checks if the model is currently loaded in memory.
     */
    override fun isLoaded(): Boolean {
        if (!isNativeLoaded) return false
        return try {
            nativeIsLoaded()
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Releases model and context memory safely.
     */
    @Synchronized
    override fun unload() {
        if (isNativeLoaded) {
            try {
                nativeUnload()
                CrashDiagnosticStore.recordEvent("LLAMA_UNLOAD", "Model unloaded")
            } catch (_: Throwable) {}
        }
    }

    private fun ensureLoadedBlocking() {
        if (isLoaded()) return
        val activeFile = configuredModelFile
            ?: throw IllegalStateException("يرجى تحميل نموذج من تبويب النماذج أو اختيار Cloud API من الإعدادات")
        val validationError = validateModelFile(activeFile)
        if (validationError != null) {
            throw IllegalStateException(validationError)
        }
        if (!isNativeLoaded) {
            throw IllegalStateException("المكتبة الأصلية للنموذج غير محملة")
        }
        val latch = CountDownLatch(1)
        var loadResult: Result<Unit> = Result.failure(IllegalStateException("انتهت مهلة تحميل النموذج"))
        loadModelAsync(activeFile, configuredThreads) { res ->
            loadResult = res
            latch.countDown()
        }
        latch.await(60, TimeUnit.SECONDS)
        loadResult.getOrThrow()
    }

    /**
     * Resolves the effective GBNF grammar string.
     * GBNF is disabled by default on mobile (`strictGbnfGrammar == false`) because
     * grammar compilation frequently stalls or aborts on LFM / Qwen3 ARM tokenizers.
     */
    fun resolveEffectiveGrammar(requestedGrammar: String): String {
        if (!strictGbnfGrammar) return ""
        return requestedGrammar.ifBlank { PromptFormatter.ACTION_COMMAND_GBNF }
    }

    /**
     * Formats user query with zero-chatter ChatML prompt, runs mobile-safe inference
     * (with GBNF disabled by default), extracts clean JSON, and parses into typed ActionCommand.
     */
    override fun inferActionCommand(
        userQuery: String,
        grammarText: String,
        maxTokens: Int
    ): Result<ActionCommand> {
        return runCatching {
            ensureLoadedBlocking()
            checkAvailableRamOrThrow()

            val effectiveMaxTokens = if (maxTokens > 0) maxTokens.coerceIn(64, 256) else 192
            val effectiveGrammar = resolveEffectiveGrammar(grammarText)
            val prompt = if (userQuery.contains("<|im_start|>")) {
                userQuery
            } else {
                PromptFormatter.buildChatMLPrompt(
                    userQuery = userQuery,
                    enableThinking = false
                )
            }
            val startMs = System.currentTimeMillis()
            CrashDiagnosticStore.recordEvent(
                "LLAMA_INFER",
                "Start inferActionCommand (chars=${prompt.length}, gbnf=${effectiveGrammar.isNotEmpty()}, maxTok=$effectiveMaxTokens)"
            )
            val parsed = runBlocking(inferenceDispatcher) {
                var rawOutput = try {
                    nativeGenerateJson(prompt, effectiveGrammar, effectiveMaxTokens)
                } catch (t: Throwable) {
                    CrashDiagnosticStore.recordEvent("LLAMA_ERR", "nativeGenerateJson threw: ${t.message}")
                    throw IllegalStateException("فشل تشغيل النموذج المحلي: ${t.message ?: "Unknown error"}", t)
                }
                if (rawOutput.contains("\"Generation cancelled\"")) {
                    throw IllegalStateException("تم إيقاف التوليد المحلي")
                }
                if (PromptFormatter.needsNonThinkingRetry(rawOutput)) {
                    val retryPrompt = PromptFormatter.buildNonThinkingPrompt(userQuery)
                    rawOutput = try {
                        nativeGenerateJson(retryPrompt, effectiveGrammar, effectiveMaxTokens)
                    } catch (t: Throwable) {
                        throw IllegalStateException("فشل إعادة المحاولة للنموذج المحلي: ${t.message ?: "Unknown error"}", t)
                    }
                }
                val firstParse = runCatching { PromptFormatter.parsePlanOrSingleAction(rawOutput) }.getOrNull()
                if (firstParse != null) {
                    firstParse
                } else {
                    val fallbackOutput = try {
                        nativeGenerateJson(prompt, "", effectiveMaxTokens)
                    } catch (t: Throwable) {
                        throw IllegalStateException("فشل تشغيل النموذج المحلي بدون GBNF: ${t.message ?: "Unknown error"}", t)
                    }
                    if (fallbackOutput.contains("\"Generation cancelled\"")) {
                        throw IllegalStateException("تم إيقاف التوليد المحلي")
                    }
                    PromptFormatter.parsePlanOrSingleAction(fallbackOutput)
                }
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            CrashDiagnosticStore.recordEvent("LLAMA_INFER", "Completed in ${elapsedMs}ms")
            when (parsed) {
                is PlanOrAction.Action -> parsed.actionCommand
                is PlanOrAction.Plan -> parsed.multiStepPlan.steps.first()
            }
        }
    }

    /**
     * Streams chat tokens in real time from native `llama.cpp` via `nativeGenerateStream`.
     */
    fun generateChatStream(
        prompt: String,
        maxTokens: Int = 512,
        onToken: (String) -> Unit
    ): Result<String> {
        return runCatching {
            ensureLoadedBlocking()
            checkAvailableRamOrThrow()

            val effectiveMaxTokens = maxTokens.coerceIn(64, 1024)
            val startMs = System.currentTimeMillis()
            CrashDiagnosticStore.recordEvent(
                "LLAMA_CHAT",
                "Start stream (promptChars=${prompt.length}, maxTok=$effectiveMaxTokens)"
            )
            val raw = runBlocking(inferenceDispatcher) {
                nativeGenerateStream(
                    prompt = prompt,
                    grammarText = "",
                    maxTokens = effectiveMaxTokens,
                    callback = TokenCallback { tok -> onToken(tok) }
                )
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            CrashDiagnosticStore.recordEvent("LLAMA_CHAT", "Stream finished in ${elapsedMs}ms (${raw.length} chars)")
            if (raw.contains("\"Generation cancelled\"")) {
                throw IllegalStateException("تم إيقاف التوليد المحلي")
            }
            if (raw.startsWith("{\"error\":")) {
                throw IllegalStateException(raw)
            }
            raw
        }
    }
}
