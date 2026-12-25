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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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

    internal fun ensureAgentContext4K(): Boolean = llamaEngine.ensureAgentContext4K()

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
        val validationError = llamaEngine.validateModelFile(modelFile)
        if (validationError != null) return Result.failure(IllegalStateException(validationError))
        if (llamaEngine.isLoadedFor(modelFile)) return Result.success(Unit)
        // The synchronous runtime API is already invoked by an owning worker.
        return llamaEngine.loadModelOnCurrentWorker(modelFile, threads)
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
        return llamaEngine.generateChatStreamCancellable(
            prompt = prompt,
            maxTokens = maxTokens,
            temperature = temperature,
            onToken = onToken,
            isCancelled = isCancelled
        )
    }

    override fun generateActionJson(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String,
        maxTokens: Int
    ): Result<String> = generateActionJsonCancellable(systemPrompt, userPrompt, grammarText, maxTokens) { false }

    internal fun generateActionJsonCancellable(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String,
        maxTokens: Int,
        isCancelled: () -> Boolean
    ): Result<String> {
        val prompt = PromptFormatter.buildChatMLPrompt(
            systemPrompt = systemPrompt,
            userQuery = userPrompt,
            enableThinking = false,
            jsonPrefill = true
        )
        return llamaEngine.inferActionCommandCancellable(
            userQuery = prompt,
            grammarText = grammarText,
            maxTokens = maxTokens,
            isCancelled = isCancelled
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
    private val dispatcher = executor.asCoroutineDispatcher()
    private val terminalClosure = TerminalRuntimeClosure()
    @Volatile private var releaseUncertain = false

    @Volatile
    private var engine: Engine? = null

    @Volatile
    private var conversation: Conversation? = null

    @Volatile
    private var activeModelStamp: GgufFileStamp? = null

    @Volatile
    private var loadedContextSize: Int = 4096

    private val generationCancellation = RuntimeCancellationEpoch()

    private val lock = Any()
    private val isClosing = AtomicBoolean(false)

    override fun isLoaded(): Boolean = engine != null && !isClosing.get() && !terminalClosure.started && !releaseUncertain

    internal fun isLoadedFor(file: File): Boolean {
        val observedEngine = engine ?: return false
        val observedStamp = activeModelStamp ?: return false
        return isLiteRtModelMatch(file, observedStamp) &&
            engine === observedEngine && activeModelStamp === observedStamp && !isClosing.get() &&
            !terminalClosure.started && !releaseUncertain
    }

    override fun activeContextLimit(): Int = loadedContextSize
    override fun modelMaxContext(): Int = loadedContextSize

    override fun loadModel(modelFile: File, threads: Int, contextSize: Int): Result<Unit> = runCatching {
        check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
        val requestedStamp = GgufFileStamp.read(modelFile)?.takeIf { modelFile.canRead() }
            ?: throw IllegalArgumentException("LiteRT-LM model file is missing, empty or unreadable")
        releaseForBackendSwitch().getOrThrow()
        check(!terminalClosure.started && !releaseUncertain) { "Previous LiteRT-LM cleanup is uncertain" }
        isClosing.set(false)
        loadedContextSize = contextSize.coerceIn(1024, 32768)

        runBlocking(dispatcher) {
            synchronized(lock) {
                val selectedBackend = if (preferGpu) Backend.GPU() else Backend.CPU()
                val initialized = try {
                    val cfg = EngineConfig(
                        modelPath = modelFile.absolutePath,
                        backend = selectedBackend
                    )
                    initializeEngine(cfg)
                } catch (gpuErr: Throwable) {
                    if (preferGpu && !releaseUncertain) {
                        CrashDiagnosticStore.recordEvent(
                            "LITERTLM",
                            "GPU backend init failed (${gpuErr.message}), falling back to CPU"
                        )
                        val cpuCfg = EngineConfig(
                            modelPath = modelFile.absolutePath,
                            backend = Backend.CPU()
                        )
                        initializeEngine(cpuCfg)
                    } else {
                        throw gpuErr
                    }
                }
                if (!isLiteRtModelMatch(modelFile, requestedStamp)) {
                    runCatching { initialized.close() }.onFailure { releaseUncertain = true }
                    throw IllegalStateException("LiteRT-LM model changed during initialization")
                }
                activeModelStamp = requestedStamp
                engine = initialized
                CrashDiagnosticStore.recordEvent("LITERTLM", "Loaded ${modelFile.name}")
            }
        }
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
        check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
        val request = generationCancellation.begin(isCancelled)
        request.requireActive()
        val activeEngine = engine ?: throw IllegalStateException("LiteRT-LM model is not loaded")

        runBlocking(dispatcher) {
            request.requireActive()
            val convConfig = ConversationConfig(
                systemInstruction = if (systemPrompt.isNotBlank()) Contents.of(systemPrompt) else null,
                samplerConfig = SamplerConfig(
                    temperature = temperature.coerceIn(0.0f, 1.5f).toDouble(),
                    topK = 40,
                    topP = 0.95
                )
            )
            // Recreate conversation cleanly with latest systemPrompt + turn context
            request.requireActive()
            closeConversationSafely()
            request.requireActive()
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
            request.requireActive()
            conv.sendMessageAsync(contents).collect { chunk ->
                // Suppress stale output but do not abort the owning native
                // stream waiter: the actual worker lease stays held until drain.
                if (request.isCancelled()) {
                    return@collect
                }
                val textChunk = chunk.toString()
                if (textChunk.isNotEmpty()) {
                    sb.append(textChunk)
                    onToken(textChunk)
                }
            }
            request.requireActive()
            sb.toString()
        }
    }

    override fun generateActionJson(
        systemPrompt: String,
        userPrompt: String,
        grammarText: String,
        maxTokens: Int
    ): Result<String> = generateActionJsonCancellable(systemPrompt, userPrompt, maxTokens) { false }

    internal fun generateActionJsonCancellable(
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
        generationCancellation.cancel()
    }

    private fun initializeEngine(config: EngineConfig): Engine {
        val candidate = Engine(config)
        try {
            candidate.initialize()
            return candidate
        } catch (failure: Throwable) {
            // The pinned 0.18.0 API has no handle if initialization failed
            // before nativeCreateEngine returned; close() requires a handle.
            try { if (candidate.isInitialized()) candidate.close() } catch (cleanup: Throwable) {
                releaseUncertain = true
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun closeConversationSafely() {
        val conv = conversation
        conversation = null
        try {
            conv?.close()
        } catch (failure: Throwable) {
            releaseUncertain = true
            throw failure
        }
    }

    // Called only under lock after generation has drained. Still attempt the
    // engine close if conversation cleanup failed; retain failure evidence.
    private fun releaseEngineResources() {
        val eng = engine
        engine = null
        activeModelStamp = null
        try {
            runAllRuntimeCleanupSteps(
                { closeConversationSafely() },
                { eng?.close() }
            )
        } catch (failure: Throwable) {
            releaseUncertain = true
            throw failure
        }
    }

    override fun unload() {
        releaseForBackendSwitch()
    }

    /** Called by an owning worker after prior inference has drained. */
    internal fun releaseForBackendSwitch(): Result<Unit> = runCatching {
        synchronized(lock) {
            check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
            isClosing.set(true)
            generationCancellation.cancel()
            if (engine != null || conversation != null) {
                releaseEngineResources()
            }
            check(!releaseUncertain) { "Previous LiteRT-LM cleanup is uncertain" }
        }
    }

    /**
     * Final retirement only. Close the conversation/engine on their own
     * dispatcher, then close and drain the dispatcher from the cleanup worker.
     * Previous swallowed/uncertain release errors must not admit a new owner.
     */
    internal fun closeAfterOwnerDrain(): Result<Unit> = terminalClosure.close(
        {
            isClosing.set(true)
            generationCancellation.cancel()
            // The owner has drained every worker. If no resource was ever
            // created (or reusable unload already released it), there is no
            // backend call to dispatch. Still close the owning executor and
            // fail closed if any earlier release was uncertain.
            if (engine != null || conversation != null) {
                runBlocking(dispatcher) {
                    synchronized(lock) {
                        releaseEngineResources()
                    }
                }
            }
            check(!releaseUncertain) { "Prior LiteRT-LM release was uncertain" }
        },
        { closeRuntimeDispatcherAfterDrain(dispatcher, executor) }
    )
}

// Only a stable observed file may reuse an initialized engine. This is a
// reload identity hint, not a cryptographic verification of model contents.
internal fun isLiteRtModelMatch(file: File, loaded: GgufFileStamp?): Boolean =
    loaded != null && runCatching { file.canRead() && GgufFileStamp.read(file) == loaded }.getOrDefault(false)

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
