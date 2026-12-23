package com.silentexec.android.nlp

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.silentexec.android.core.CrashDiagnosticStore
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ModelRuntimeType(val id: String, val badgeLabel: String) {
    LLAMA_CPP("llama_cpp", "GGUF (llama.cpp)"),
    LITERT_LM("litert_lm", "LiteRT-LM"),
    REMOTE_OPENAI("remote_openai", "Cloud / LAN API");

    companion object {
        fun fromFilename(fileName: String): ModelRuntimeType {
            val lower = fileName.trim().lowercase(Locale.ROOT)
            return when {
                lower.endsWith(".litertlm") || lower.endsWith(".task") -> LITERT_LM
                else -> LLAMA_CPP
            }
        }

        fun fromString(value: String): ModelRuntimeType =
            entries.firstOrNull {
                it.id.equals(value.trim(), ignoreCase = true) ||
                    it.name.equals(value.trim(), ignoreCase = true)
            } ?: LLAMA_CPP
    }
}

data class RuntimeCapabilities(
    val supportsStreaming: Boolean,
    val supportsVision: Boolean,
    val supportsToolCalling: Boolean,
    val supportsLocalLoad: Boolean
)

data class RuntimeMessage(
    val role: String,
    val text: String,
    val imageBytesList: List<ByteArray> = emptyList(),
    val imageDataUrls: List<String> = emptyList()
)

/**
 * Clean, extensible multi-runtime inference interface supporting:
 * 1) LlamaCppRuntime (.gguf via llama.cpp JNI)
 * 2) LiteRtLmRuntime (.litertlm via Google AI Edge LiteRT-LM)
 * 3) RemoteOpenAiRuntime (Cloud APIs + Local LAN Ollama / LM Studio)
 */
interface ModelRuntimeEngine : AutoCloseable {
    val runtimeType: ModelRuntimeType
    val engineName: String
    val capabilities: RuntimeCapabilities

    fun isLoaded(): Boolean
    fun activeContextLimit(): Int
    fun modelMaxContext(): Int

    fun loadModel(modelFile: File, threads: Int = 4, contextSize: Int = 4096): Result<Unit>

    fun generateStream(
        messages: List<RuntimeMessage>,
        systemPrompt: String,
        temperature: Float = 0.7f,
        maxTokens: Int = 1024,
        enableThinking: Boolean = false,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean = { false }
    ): Result<String>

    fun generateActionJson(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String = "",
        maxTokens: Int = 96
    ): Result<String>

    fun cancel()
    fun unload()

    override fun close() {
        unload()
    }
}

/**
 * Runtime 1: GGUF via OnDeviceLlamaEngine (libllama_jni.so).
 */
class LlamaCppRuntime(
    private val llamaEngine: OnDeviceLlamaEngine
) : ModelRuntimeEngine {

    override val runtimeType: ModelRuntimeType = ModelRuntimeType.LLAMA_CPP
    override val engineName: String = "llama.cpp"
    override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
        supportsStreaming = true,
        supportsVision = false,
        supportsToolCalling = true,
        supportsLocalLoad = true
    )

    override fun isLoaded(): Boolean = llamaEngine.isLoaded()

    override fun activeContextLimit(): Int {
        val active = if (OnDeviceLlamaEngine.isNativeLoaded && llamaEngine.isLoaded()) {
            runCatching { llamaEngine.nativeGetActiveCtx() }.getOrDefault(0)
        } else 0
        return if (active > 0) active else llamaEngine.configuredContextSize
    }

    override fun modelMaxContext(): Int {
        val train = if (OnDeviceLlamaEngine.isNativeLoaded && llamaEngine.isLoaded()) {
            runCatching { llamaEngine.nativeGetModelTrainCtx() }.getOrDefault(0)
        } else 0
        return if (train > 0) train else llamaEngine.configuredContextSize
    }

    override fun loadModel(modelFile: File, threads: Int, contextSize: Int): Result<Unit> {
        llamaEngine.configuredContextSize = contextSize
        var outcome: Result<Unit> = Result.failure(IllegalStateException("Load did not complete"))
        val latch = java.util.concurrent.CountDownLatch(1)
        llamaEngine.loadModelAsync(modelFile, threads) { res ->
            outcome = res
            latch.countDown()
        }
        latch.await()
        return outcome
    }

    override fun generateStream(
        messages: List<RuntimeMessage>,
        systemPrompt: String,
        temperature: Float,
        maxTokens: Int,
        enableThinking: Boolean,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<String> {
        val history = messages.dropLast(1).map { it.role to it.text }
        val current = messages.lastOrNull()?.text.orEmpty()
        val prompt = PromptFormatter.buildMultiTurnChatMLPrompt(
            systemPrompt = systemPrompt,
            history = history,
            currentUserQuery = current,
            enableThinking = enableThinking,
            contextLimitTokens = activeContextLimit()
        )
        return llamaEngine.generateChatStream(
            prompt = prompt,
            maxTokens = maxTokens,
            temperature = temperature,
            onToken = onToken
        )
    }

    override fun generateActionJson(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String,
        maxTokens: Int
    ): Result<String> {
        val prompt = PromptFormatter.buildChatMLPrompt(
            systemPrompt = systemPrompt,
            userQuery = userPrompt,
            enableThinking = false,
            jsonPrefill = true
        )
        return llamaEngine.inferActionCommand(
            userQuery = prompt,
            grammarText = grammarText,
            maxTokens = maxTokens
        ).map { com.silentexec.android.core.ActionJson.toJson(it) }
    }

    override fun cancel() {
        llamaEngine.cancel()
    }

    override fun unload() {
        llamaEngine.unload()
    }
}

/**
 * Runtime 2: LiteRT-LM (.litertlm) via Google AI Edge (`com.google.ai.edge.litertlm:litertlm-android`).
 * Runs on a dedicated single-thread executor with safe AutoCloseable lifecycle (never closes twice).
 * Supports streaming text generation and multimodal image input.
 */
class LiteRtLmRuntime(
    private val preferGpu: Boolean = false
) : ModelRuntimeEngine {

    override val runtimeType: ModelRuntimeType = ModelRuntimeType.LITERT_LM
    override val engineName: String = "LiteRT-LM"
    override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
        supportsStreaming = true,
        supportsVision = true,
        supportsToolCalling = true,
        supportsLocalLoad = true
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "litertlm-runtime").apply { isDaemon = true }
    }

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var activeModelStamp: GgufFileStamp? = null

    @Volatile
    private var loadedContextSize: Int = 4096

    // A queued request cannot clear a cancellation belonging to an earlier one.
    private val cancellationEpoch = AtomicLong(0L)

    private val isClosing = AtomicBoolean(false)

    override fun isLoaded(): Boolean = engine != null && !isClosing.get()

    override fun activeContextLimit(): Int = loadedContextSize
    override fun modelMaxContext(): Int = loadedContextSize

    /** Return an identity only for a live engine whose source file is still unchanged. */
    internal fun loadedStamp(): GgufFileStamp? {
        val observedEngine = engine ?: return null
        val stamp = activeModelStamp ?: return null
        return stamp.takeIf {
            isLoaded() && liteRtModelStamp(File(it.canonicalPath)) == it &&
                engine === observedEngine && activeModelStamp === stamp && !isClosing.get()
        }
    }

    internal fun isLoadedFor(file: File): Boolean =
        liteRtModelStamp(file)?.let { loadedStamp() == it } == true

    // Model replacement and unload are serialized. Keep at most one initialized
    // engine, and preserve a known-good engine when preflight fails.
    override fun loadModel(modelFile: File, threads: Int, contextSize: Int): Result<Unit> = runCatching {
        val requested = liteRtModelStamp(modelFile)
            ?: throw IllegalArgumentException("LiteRT-LM model file is missing, unreadable or empty")
        awaitLiteRtWorker(executor) {
            // All lifecycle decisions belong to the worker, not an outer
            // monitor held while waiting for it.
            check(liteRtModelStamp(modelFile) == requested) { "LiteRT-LM model file changed before load" }
            if (loadedStamp() == requested) return@awaitLiteRtWorker Unit
            val previous = loadedStamp()
            val previousContext = loadedContextSize
            releaseEngineOnDispatcher()
            try {
                initializeOnDispatcher(requested, contextSize)
            } catch (loadError: Throwable) {
                // No simultaneous heavyweight engines. If native initialization
                // rejects the candidate, restore the old file only if it still
                // has its original identity. The new request still fails.
                if (previous != null && liteRtModelStamp(File(previous.canonicalPath)) == previous) {
                    runCatching { initializeOnDispatcher(previous, previousContext) }
                        .onFailure { CrashDiagnosticStore.recordEvent("LITERTLM", "Previous model restoration failed") }
                }
                throw loadError
            }
        }
    }

    private fun initializeOnDispatcher(stamp: GgufFileStamp, contextSize: Int) {
        val file = File(stamp.canonicalPath)
        check(liteRtModelStamp(file) == stamp) { "LiteRT-LM model file changed before initialization" }
        fun init(backend: Backend): Engine {
            val candidate = Engine(EngineConfig(modelPath = stamp.canonicalPath, backend = backend))
            try {
                candidate.initialize()
                return candidate
            } catch (error: Throwable) {
                runCatching { candidate.close() }
                throw error
            }
        }
        val selectedBackend = if (preferGpu) Backend.GPU() else Backend.CPU()
        val initialized = try {
            init(selectedBackend)
        } catch (gpuErr: Throwable) {
            if (preferGpu) {
                CrashDiagnosticStore.recordEvent(
                    "LITERTLM", "GPU backend init failed; falling back to CPU"
                )
                init(Backend.CPU())
            } else throw gpuErr
        }
        if (liteRtModelStamp(file) != stamp) {
            runCatching { initialized.close() }
            throw IllegalStateException("LiteRT-LM model file changed during initialization")
        }
        loadedContextSize = contextSize.coerceIn(1024, 32768)
        activeModelStamp = stamp
        engine = initialized
        isClosing.set(false)
        CrashDiagnosticStore.recordEvent("LITERTLM", "Loaded ${file.name}")
    }

    override fun generateStream(
        messages: List<RuntimeMessage>,
        systemPrompt: String,
        temperature: Float,
        maxTokens: Int,
        enableThinking: Boolean,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<String> = runCatching {
        val requestEpoch = cancellationEpoch.get()
        fun cancelled() = cancellationEpoch.get() != requestEpoch || isCancelled()
        val activeEngine = engine ?: throw IllegalStateException("LiteRT-LM model is not loaded")
        val expectedStamp = loadedStamp() ?: throw IllegalStateException("LiteRT-LM model identity changed")

        awaitLiteRtStream(executor) {
            // A queued generation cannot use a newer engine or a changed file.
            check(engine === activeEngine && loadedStamp() == expectedStamp) {
                "LiteRT-LM model changed before generation"
            }
            check(!cancelled()) { "LiteRT-LM generation cancelled before start" }
            val convConfig = ConversationConfig(
                systemInstruction = if (systemPrompt.isNotBlank()) Contents.of(systemPrompt) else null,
                samplerConfig = SamplerConfig(
                    temperature = temperature.coerceIn(0.0f, 1.5f).toDouble(),
                    topK = 40,
                    topP = 0.95
                )
            )
            // Recreate conversation cleanly with latest systemPrompt + turn context
            closeConversationSafely()
            val conv = activeEngine.createConversation(convConfig)
            conversation = conv

            val lastMsg = messages.lastOrNull()
                ?: throw IllegalArgumentException("No user message provided")

            // Build multimodal contents if image bytes are attached, otherwise text
            val parts = mutableListOf<Content>()
            for (imgBytes in lastMsg.imageBytesList) {
                parts.add(Content.ImageBytes(imgBytes))
            }
            val historyContext = if (messages.size > 1) {
                messages.dropLast(1).takeLast(6).joinToString("\n") { m ->
                    "${m.role}: ${m.text.take(600)}"
                } + "\nuser: ${lastMsg.text}"
            } else {
                lastMsg.text
            }
            parts.add(Content.Text(historyContext))
            val contents = Contents.of(*parts.toTypedArray())

            val sb = StringBuilder()
            conv.sendMessageAsync(contents).collect { chunk ->
                // Suppress output immediately on cancellation but drain the
                // native stream before another load or close can start.
                if (cancelled()) {
                    return@collect
                }
                val textChunk = chunk.toString()
                if (textChunk.isNotEmpty()) {
                    sb.append(textChunk)
                    onToken(textChunk)
                }
            }
            sb.toString()
        }
    }

    override fun generateActionJson(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String,
        maxTokens: Int
    ): Result<String> = generateActionJsonForOwner(systemPrompt, userPrompt, maxTokens) { false }

    internal fun generateActionJsonForOwner(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        isCancelled: () -> Boolean
    ): Result<String> {
        val result = generateStream(
            messages = listOf(RuntimeMessage(role = "user", text = userPrompt)),
            systemPrompt = systemPrompt,
            temperature = 0.1f,
            maxTokens = maxTokens,
            enableThinking = false,
            onToken = {},
            isCancelled = isCancelled
        )
        return result.map { PromptFormatter.extractActionJson(it) }
    }

    override fun cancel() {
        cancellationEpoch.incrementAndGet()
    }

    private fun closeConversationSafely() {
        val conv = conversation
        conversation = null
        if (conv != null) {
            runCatching { conv.close() }
        }
    }

    private fun releaseEngineOnDispatcher() {
        isClosing.set(true)
        closeConversationSafely()
        val eng = engine
        engine = null
        activeModelStamp = null
        if (eng != null) runCatching { eng.close() }
    }

    override fun unload() {
        // Cancel is nonblocking. Native close waits on the same worker as
        // generation and initialization; no monitor is held by the waiter.
        cancel()
        awaitLiteRtWorker(executor) {
            releaseEngineOnDispatcher()
        }
    }
}

/**
 * Runtime 3: Remote OpenAI-compatible Cloud APIs (Gemini, Groq, OpenRouter, OpenAI)
 * and Local LAN servers (Ollama, LM Studio) with `/v1/models` discovery.
 */
class RemoteOpenAiRuntime(
    var baseUrl: String,
    var modelId: String,
    var apiKey: String,
    var contextLimit: Int = 128_000
) : ModelRuntimeEngine {

    override val runtimeType: ModelRuntimeType = ModelRuntimeType.REMOTE_OPENAI
    override val engineName: String get() = modelId.ifBlank { "Cloud API" }
    override val capabilities: RuntimeCapabilities = RuntimeCapabilities(
        supportsStreaming = true,
        supportsVision = true,
        supportsToolCalling = true,
        supportsLocalLoad = false
    )

    @Volatile
    private var cancelRequested: Boolean = false

    private fun buildClient(): CloudApiClient = CloudApiClient(
        baseUrl = baseUrl,
        model = modelId,
        apiKey = apiKey
    )

    override fun isLoaded(): Boolean = baseUrl.isNotBlank() && modelId.isNotBlank()
    override fun activeContextLimit(): Int = contextLimit
    override fun modelMaxContext(): Int = contextLimit

    override fun loadModel(modelFile: File, threads: Int, contextSize: Int): Result<Unit> =
        Result.success(Unit)

    fun discoverModels(): Result<List<String>> = buildClient().fetchModels()

    override fun generateStream(
        messages: List<RuntimeMessage>,
        systemPrompt: String,
        temperature: Float,
        maxTokens: Int,
        enableThinking: Boolean,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<String> {
        cancelRequested = false
        val pairs = messages.map { it.role to it.text }
        val dataUrls = messages.lastOrNull()?.imageDataUrls.orEmpty()
        return buildClient().generateChatStream(
            messages = pairs,
            systemPrompt = systemPrompt,
            temperature = temperature,
            maxTokens = maxTokens,
            imageDataUrls = dataUrls,
            onToken = onToken,
            isCancelled = { cancelRequested || isCancelled() }
        )
    }

    override fun generateActionJson(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String,
        maxTokens: Int
    ): Result<String> {
        return buildClient().generateCompletion(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            useToolCalling = true
        ).map { PromptFormatter.extractActionJson(it) }
    }

    override fun cancel() {
        cancelRequested = true
    }

    override fun unload() {
        // Stateless HTTP client; nothing to close
    }
}
