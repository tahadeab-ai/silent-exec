package com.silentexec.android.nlp

import android.app.ActivityManager
import android.content.Context
import com.silentexec.android.BuildConfig
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.exec.StrictForegroundProposalContract
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** The native Chat path could not preserve the serialized prompt and decoding reserve. */
internal class ChatContextOverflowException : IllegalStateException("CHAT_CONTEXT_OVERFLOW")

enum class KvCacheQuant(val modeId: Int, val label: String, val bytesPerElem: Double) {
    FP16(0, "FP16", 2.0),
    Q8_0(1, "Q8_0", 1.0),
    Q4_0(2, "Q4_0", 0.5);

    companion object {
        fun fromString(value: String): KvCacheQuant =
            entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) } ?: Q8_0
    }
}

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
        fun onTokenBytes(bytes: ByteArray)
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
        const val SAFE_UNLIMITED_MOBILE_CAP = 2048

        fun resolveChatMaxTokens(maxTokens: Int): Int {
            return if (maxTokens <= 0) SAFE_UNLIMITED_MOBILE_CAP else maxTokens.coerceIn(64, 8192)
        }

        data class GgufKvMetadata(
            val nLayer: Int,
            val nHeadKv: Int,
            val headDim: Int
        )

        /**
         * Reads real GGUF v2/v3 header metadata (`*.block_count`, `*.attention.head_count_kv`,
         * `*.attention.key_length`) for accurate KV-cache RAM estimation without loading the model.
         */
        fun readGgufKvMetadata(file: File?): GgufKvMetadata? {
            if (file == null || !file.exists() || !file.isFile || file.length() < 24L) return null
            return runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(file), 65536)).use { dis ->
                    fun readUIntLE(): Int {
                        val b = ByteArray(4)
                        dis.readFully(b)
                        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
                    }
                    fun readULongLE(): Long {
                        val b = ByteArray(8)
                        dis.readFully(b)
                        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).long
                    }
                    fun readGgufString(): String {
                        val len = readULongLE()
                        if (len < 0 || len > 1_048_576L) throw IllegalStateException("Invalid GGUF string len $len")
                        val bytes = ByteArray(len.toInt())
                        dis.readFully(bytes)
                        return String(bytes, Charsets.UTF_8)
                    }
                    fun readScalarValue(type: Int): Any? = when (type) {
                        0, 1, 7 -> dis.readByte().toInt() and 0xFF
                        2, 3 -> { val b = ByteArray(2); dis.readFully(b); ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).short.toInt() }
                        4, 5, 6 -> readUIntLE()
                        8 -> readGgufString()
                        10, 11, 12 -> readULongLE()
                        9 -> {
                            val elemType = readUIntLE()
                            val count = readULongLE()
                            if (count < 0 || count > 2_000_000L) throw IllegalStateException("Invalid array count $count")
                            for (idx in 0 until count.toInt()) readScalarValue(elemType)
                            null
                        }
                        else -> throw IllegalStateException("Unknown GGUF value type $type")
                    }

                    val magic = ByteArray(4)
                    dis.readFully(magic)
                    if (String(magic, Charsets.US_ASCII) != "GGUF") return@use null
                    val version = readUIntLE()
                    if (version !in 2..3) return@use null
                    readULongLE() // tensor_count
                    val kvCount = readULongLE().coerceAtMost(2048L).toInt()

                    var nLayer: Int? = null
                    var nHeadKv: Int? = null
                    var headDim: Int? = null
                    var nHead: Int? = null
                    var nEmbd: Int? = null

                    for (i in 0 until kvCount) {
                        val key = readGgufString()
                        val vType = readUIntLE()
                        val value = readScalarValue(vType)
                        val intVal = (value as? Number)?.toInt()
                        if (intVal != null && intVal > 0) {
                            when {
                                key.endsWith(".block_count") -> nLayer = intVal
                                key.endsWith(".attention.head_count_kv") -> nHeadKv = intVal
                                key.endsWith(".attention.key_length") -> headDim = intVal
                                key.endsWith(".attention.head_count") -> nHead = intVal
                                key.endsWith(".embedding_length") -> nEmbd = intVal
                            }
                        }
                        if (nLayer != null && nHeadKv != null && headDim != null) break
                    }

                    val resolvedLayers = nLayer ?: return@use null
                    val resolvedHeadsKv = nHeadKv ?: nHead ?: 8
                    val resolvedHeadDim = headDim ?: if (nEmbd != null && nHead != null && nHead > 0) (nEmbd / nHead) else 128
                    GgufKvMetadata(resolvedLayers, resolvedHeadsKv, resolvedHeadDim)
                }
            }.getOrNull()
        }

        fun shouldSkipReload(
            isCurrentlyLoaded: Boolean,
            currentModelFile: File?,
            targetModelFile: File,
            currentActiveCtx: Int,
            targetCtx: Int,
            currentKvQuant: KvCacheQuant,
            targetKvQuant: KvCacheQuant
        ): Boolean {
            if (!isCurrentlyLoaded || currentModelFile == null) return false
            return currentModelFile.absolutePath == targetModelFile.absolutePath &&
                currentActiveCtx == targetCtx &&
                currentKvQuant == targetKvQuant
        }

        /**
         * Resolves the canonical absolute model path under the unified models directory.
         */
        fun resolveCanonicalModelFile(context: Context, fileName: String): File {
            val baseName = File(fileName.trim()).name
            return File(com.silentexec.android.net.ModelDownloader.resolveModelsDir(context), baseName).absoluteFile
        }

        fun resolveCanonicalModelFile(filesOrModelsDir: File, fileName: String): File {
            val baseName = File(fileName.trim()).name
            val modelsDir = if (filesOrModelsDir.name == "models") {
                filesOrModelsDir
            } else {
                File(filesOrModelsDir, "models")
            }
            return File(modelsDir, baseName).absoluteFile
        }
    }

    @Volatile
    private var cachedLoaded: Boolean = false

    @Volatile
    private var loadedFileStamp: GgufFileStamp? = null

    // Last successful JNI request, not the effective native cache type:
    // native initialization can fall back to FP16.
    @Volatile
    internal var loadedKvRequest: KvCacheQuant? = null
        private set

    // Effective successful native initialization mode (not an introspection
    // of backend tensor allocation or a measured memory guarantee).
    @Volatile
    internal var loadedEffectiveKvQuant: KvCacheQuant? = null
        private set

    @Volatile
    private var configuredModelFile: File? = null

    @Volatile
    private var configuredThreads: Int = 4

    @Volatile
    var configuredContextSize: Int = 4096

    @Volatile
    var activeRuntimeCtx: Int = 4096

    @Volatile
    private var savedChatContextBeforeAgent: Int? = null

    @Volatile
    private var agentContextAdmissionConfirmed = false

    private data class StampedKvMetadata(val stamp: GgufFileStamp, val metadata: GgufKvMetadata?)
    @Volatile
    private var cachedModelKvMeta: StampedKvMetadata? = null
    private data class StampedStrictFp16Metadata(val stamp: GgufFileStamp, val metadata: StrictFp16KvMetadata?)
    @Volatile
    private var cachedStrictFp16Metadata: StampedStrictFp16Metadata? = null

    @Volatile
    var configuredKvQuant: KvCacheQuant = KvCacheQuant.Q8_0

    @Volatile
    var strictGbnfGrammar: Boolean = false

    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "llama-inference").apply { isDaemon = true }
    }
    private val inferenceDispatcher = inferenceExecutor.asCoroutineDispatcher()
    private val terminalClosure = TerminalRuntimeClosure()
    @Volatile private var releaseUncertain = false
    @Volatile private var nativeStateMayNeedRelease = false

    fun attachContext(context: Context?) {
        appContext = context?.applicationContext ?: context
    }

    private external fun nativeLoadClassifiedModel(
        modelPath: String,
        threads: Int,
        nCtx: Int,
        kvQuantMode: Int,
        fp16FallbackCap: Int,
        araReason: Boolean
    ): Boolean
    external fun nativeGetModelTrainCtx(): Int
    external fun nativeGetActiveCtx(): Int
    private external fun nativeGetActiveKvMode(): Int
    external fun nativeGetChatTemplate(): String
    external fun nativeGetLastError(): String
    external fun nativeIsLoaded(): Boolean
    external fun nativeCancelGeneration()
    // Debug JNI exports only; called exclusively by the opt-in native instrumentation fixture.
    external fun nativeVerifyAbortStateForTest(): Boolean
    external fun nativeArmPrefillAbortProbeForTest(): Boolean
    external fun nativePrefillAbortProbeStateForTest(): Int
    external fun nativeResetPrefillAbortProbeForTest(): Boolean
    // Debug-only synthetic private-proposal cache invariant observation.
    // No state bytes or chat tokens are exported through these JNI hooks.
    private external fun nativeProposalFixtureCaptureChatStateForTest(
        modelPath: String, generation: Long, expectedContext: Int
    ): Boolean
    private external fun nativeProposalFixtureVerifyChatStateForTest(): Boolean
    private external fun nativeProposalFixtureActiveEpochForTest(): Long
    private external fun nativeProposalFixtureStopOverlapEpochForTest(): Long
    private external fun nativeProposalFixtureDiscardChatStateForTest(): Boolean
    private external fun nativeGetCancellationEpoch(): Long
    external fun nativeUnload()
    private external fun nativeGenerateJsonAtEpoch(
        prompt: String, grammarText: String, maxTokens: Int, expectedCancelEpoch: Long
    ): ByteArray
    // Dormant proposal-only JNI. No lazy model load, provider switch, cached
    // Chat generation state or arbitrary grammar/backend configuration.
    private external fun nativeGenerateIsolatedProposalAtEpoch(
        prompt: String, stage: Int, optionCount: Int, expectedModelPath: String,
        expectedModelGeneration: Long, expectedActiveContext: Int,
        observedFreeMib: Long, expectedCancelEpoch: Long
    ): ByteArray
    private external fun nativeGenerateStreamAtEpoch(
        prompt: String, grammarText: String, maxTokens: Int, callback: TokenCallback?, expectedCancelEpoch: Long
    ): ByteArray
    external fun nativeGetLoadedModelGeneration(expectedModelPath: String): Long
    private external fun nativeGenerateStreamWithTempAtEpoch(
        prompt: String,
        grammarText: String,
        maxTokens: Int,
        temperature: Float,
        araReasonMode: Int,
        expectedModelPath: String?,
        expectedModelGeneration: Long,
        callback: TokenCallback?,
        expectedCancelEpoch: Long
    ): ByteArray

    // Preserve legacy direct callers. Owned logical requests use the same
    // captured epoch across all attempts, rather than taking one per JNI call.
    fun nativeGenerateJson(prompt: String, grammarText: String, maxTokens: Int): ByteArray =
        nativeGenerateJsonAtEpoch(prompt, grammarText, maxTokens, nativeGetCancellationEpoch())

    fun nativeGenerateStream(
        prompt: String, grammarText: String, maxTokens: Int, callback: TokenCallback?
    ): ByteArray = nativeGenerateStreamAtEpoch(prompt, grammarText, maxTokens, callback, nativeGetCancellationEpoch())

    fun nativeGenerateStreamWithTemp(
        prompt: String,
        grammarText: String,
        maxTokens: Int,
        temperature: Float,
        araReasonMode: Int,
        expectedModelPath: String?,
        expectedModelGeneration: Long,
        callback: TokenCallback?
    ): ByteArray = nativeGenerateStreamWithTempAtEpoch(
        prompt, grammarText, maxTokens, temperature, araReasonMode,
        expectedModelPath, expectedModelGeneration, callback, nativeGetCancellationEpoch()
    )

    @Volatile
    internal var beforeGenerationForTest: (() -> Unit)? = null
        set(value) {
            check(BuildConfig.DEBUG || value == null)
            field = value
        }

    private fun beginGeneration(isCancelled: () -> Boolean, preserveLoadDiagnostics: Boolean = true): Long {
        if (!isNativeLoaded) {
            // Preserve the existing closed/missing-model/native-library diagnostics.
            // isLoaded() is false here and ensureLoadedBlocking() cannot enter JNI.
            if (preserveLoadDiagnostics) ensureLoadedBlocking()
            error("المكتبة الأصلية للنموذج غير محملة")
        }
        val epoch = nativeGetCancellationEpoch()
        // Capture first, then check the caller's Stop predicate. If Stop
        // follows this check, JNI rejects the now-stale epoch.
        ensureGenerationActive(epoch, isCancelled)
        return epoch
    }

    private fun ensureGenerationActive(epoch: Long, isCancelled: () -> Boolean) {
        check(!isCancelled() && nativeGetCancellationEpoch() == epoch) { "تم إيقاف التوليد المحلي" }
    }

    override fun cancel() {
        if (isNativeLoaded && !terminalClosure.started) {
            runCatching { nativeCancelGeneration() }
        }
    }

    /**
     * Configures the active GGUF model file for lazy background loading.
     */
    override fun setModelFile(modelFile: File?, threads: Int) {
        check(!terminalClosure.started) { "Local runtime has closed" }
        configuredModelFile = modelFile
        configuredThreads = threads
        val stamp = modelFile?.let { GgufFileStamp.read(it) }
        if (modelFile != null && stamp != null) metadataForStamp(modelFile, stamp)
        else {
            cachedModelKvMeta = null
            cachedStrictFp16Metadata = null
        }
    }

    fun getConfiguredModelName(): String = configuredModelFile?.name.orEmpty()

    @Volatile
    private var loadedAraReasonFilename: String? = null

    fun requiresAraReasonReload(filename: String): Boolean =
        (loadedAraReasonFilename != null || ModelCatalog.isAraReasonGguf(filename)) &&
            loadedAraReasonFilename != filename

    private fun requireAgentCompatibleModel() {
        check(loadedAraReasonFilename == null && !ModelCatalog.isAraReasonGguf(getConfiguredModelName())) {
            "Ara-Reason is Chat only. Select another model for Agent."
        }
    }

    private fun ensureAgentLoadedBlocking() {
        // After bounded Agent admission, a lost runtime must fail closed.
        // A generic lazy Chat reload would allocate the original large context
        // before generateAgentJson() can reject it.
        if (savedChatContextBeforeAgent != null) {
            check(isLoaded()) { "The bounded local Agent runtime is no longer loaded" }
        } else {
            ensureLoadedBlocking()
        }
    }

    private fun generateAgentJson(
        prompt: String, grammar: String, maxTokens: Int, epoch: Long, isCancelled: () -> Boolean
    ): ByteArray {
        requireAgentCompatibleModel()
        ensureGenerationActive(epoch, isCancelled)
        // A caller that entered the temporary Agent context policy must not
        // generate after failed admission or a lazy reload into a larger context.
        if (savedChatContextBeforeAgent != null) {
            check(agentContextAdmissionConfirmed && (readVerifiedNativeContext()?.let { it in 1..4096 } == true)) {
                "Agent context could not be verified"
            }
        }
        if (BuildConfig.DEBUG) beforeGenerationForTest?.invoke()
        val result = nativeGenerateJsonAtEpoch(prompt, grammar, maxTokens, epoch)
        ensureGenerationActive(epoch, isCancelled)
        return result
    }

    fun getEmbeddedChatTemplate(): String {
        if (!isNativeLoaded) return ""
        return runCatching { nativeGetChatTemplate() }.getOrDefault("")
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
     * Estimates KV-cache RAM in MB using real GGUF metadata (`n_layer`, `n_head_kv`, `head_dim`)
     * when available, falling back to 28 x 8 x 128 only if metadata is unavailable.
     */
    private fun metadataForStamp(file: File, stamp: GgufFileStamp): GgufKvMetadata? {
        cachedModelKvMeta?.takeIf { it.stamp == stamp }?.let { return it.metadata }
        val metadata = readGgufKvMetadata(file)
        if (GgufFileStamp.read(file) != stamp) return null
        cachedModelKvMeta = StampedKvMetadata(stamp, metadata)
        return metadata
    }

    private fun strictFp16MetadataForStamp(file: File, stamp: GgufFileStamp): StrictFp16KvMetadata? {
        cachedStrictFp16Metadata?.takeIf { it.stamp == stamp }?.let { return it.metadata }
        // Separate bounded metadata-only read. The primary estimator retains
        // its historical heuristic; only the FP16 fallback requires strict
        // architecture-scoped, fully explicit K and V dimensions.
        val metadata = runCatching { FileInputStream(file).use { readStrictFp16KvMetadata(it) } }.getOrNull()
        if (GgufFileStamp.read(file) != stamp) return null
        cachedStrictFp16Metadata = StampedStrictFp16Metadata(stamp, metadata)
        return metadata
    }

    fun estimateKvCacheRamMb(nCtx: Int, kvQuant: KvCacheQuant): Long {
        val file = configuredModelFile
        val stamp = file?.let { GgufFileStamp.read(it) }
        val meta = if (file != null && stamp != null) metadataForStamp(file, stamp) else null
        return estimateKvCacheRamMb(nCtx, kvQuant, meta)
    }

    private fun estimateKvCacheRamMb(nCtx: Int, kvQuant: KvCacheQuant, meta: GgufKvMetadata?): Long {
        val layers = (meta?.nLayer ?: 28).toDouble()
        val headsKv = (meta?.nHeadKv ?: 8).toDouble()
        val headDim = (meta?.headDim ?: 128).toDouble()
        val bytesPerToken = 2.0 * layers * headsKv * headDim * kvQuant.bytesPerElem
        return ((nCtx.toDouble() * bytesPerToken) / (1024.0 * 1024.0)).toLong().coerceAtLeast(8L)
    }

    /**
     * Selects a context whose estimated KV cache fits the 70% free-RAM budget.
     * A null context means neither the request nor a supported fallback fits.
     */
    private fun clampContextForAvailableRam(requestedCtx: Int, kvQuant: KvCacheQuant): Pair<Int?, String?> {
        val requested = requestedCtx.coerceIn(512, 262144)
        val availableMb = getFreeRamMb() ?: return requested to null
        val budgetMb = (availableMb * 0.70).toLong()
        val estimatedMb = estimateKvCacheRamMb(requested, kvQuant)
        val selected = selectGgufContextForBudget(requested, budgetMb) { estimateKvCacheRamMb(it, kvQuant) }
        if (selected == requested) return selected to null
        val warning = if (selected == null) {
            "Not enough free RAM for the estimated GGUF KV cache. Close other apps and try again."
        } else {
            "Requested ${requested} tokens (~${estimatedMb}MB KV) exceeds the ${budgetMb}MB KV budget. Reduced to ${selected} tokens."
        }
        CrashDiagnosticStore.recordEvent("RAM_GUARD", warning)
        return selected to warning
    }

    fun getActiveContextSize(): Int {
        if (!isNativeLoaded || !isLoaded()) return activeRuntimeCtx
        return runCatching { nativeGetActiveCtx() }.getOrDefault(activeRuntimeCtx).let {
            if (it > 0) it else activeRuntimeCtx
        }
    }

    fun getModelTrainContextSize(): Int {
        if (!isNativeLoaded || !isLoaded()) return 0
        return runCatching { nativeGetModelTrainCtx() }.getOrDefault(0)
    }

    /**
     * Reloads the active GGUF model with updated context size and KV cache quantization.
     * Preserves `configuredContextSize` (the user's requested setting) even when RAM-clamped;
     * updates `activeRuntimeCtx` to the actual clamped runtime value.
     */
    private fun effectiveKvWarning(requested: KvCacheQuant, warning: String?): String? {
        val effective = loadedEffectiveKvQuant
        return if (effective != null && effective != requested) {
            listOfNotNull(warning, "Requested ${requested.label} KV; the GGUF runtime is using ${effective.label}.").joinToString(" ")
        } else warning
    }

    fun reloadContextConfig(nCtx: Int, kvQuant: KvCacheQuant): Result<Pair<Int, String?>> =
        reloadContextConfig(nCtx, kvQuant, ::clampContextForAvailableRam)

    @Synchronized
    internal fun reloadContextConfig(
        nCtx: Int,
        kvQuant: KvCacheQuant,
        budget: (Int, KvCacheQuant) -> Pair<Int?, String?>
    ): Result<Pair<Int, String?>> = runCatching {
        check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
        val requested = nCtx.coerceIn(512, 262144)
        configuredContextSize = requested
        configuredKvQuant = kvQuant
        if (savedChatContextBeforeAgent != null) savedChatContextBeforeAgent = requested
        val activeFile = configuredModelFile
        // A matching context is already allocated. Free RAM is relevant only
        // when selecting a context for a new allocation/reload.
        if (activeFile != null && isLoadedFor(activeFile) &&
            getActiveContextSize() == requested && loadedKvRequest == kvQuant) {
            activeRuntimeCtx = requested
            return@runCatching (requested to effectiveKvWarning(kvQuant, null))
        }
        val (safeCtx, warning) = budget(requested, kvQuant)
        if (safeCtx == null) throw IllegalStateException(checkNotNull(warning))
        if (activeFile == null) {
            activeRuntimeCtx = safeCtx
            return@runCatching (safeCtx to warning)
        }
        if (isLoaded()) {
            if (isLoadedFor(activeFile) && getActiveContextSize() == safeCtx && loadedKvRequest == kvQuant) {
                activeRuntimeCtx = safeCtx
                return@runCatching (safeCtx to effectiveKvWarning(kvQuant, warning))
            }
            activeRuntimeCtx = safeCtx
            val ok = loadModelLocked(activeFile, configuredThreads, safeCtx, kvQuant, updateContextRequest = false)
            if (!ok) {
                val err = runCatching { nativeGetLastError() }.getOrDefault("Failed to reload context")
                throw IllegalStateException(err)
            }
            return@runCatching loadedGgufContextResult(safeCtx, getActiveContextSize(), effectiveKvWarning(kvQuant, warning))
        }
        activeRuntimeCtx = safeCtx
        safeCtx to warning
    }

    /** Temporarily cap the Agent's native context without replacing Chat's request.
     *  A planned (unloaded) cap is not an admitted native runtime.
     */
    fun ensureAgentContext4K(): Boolean = ensureAgentContext4K(
        loaded = ::isLoaded,
        readNativeContext = ::readVerifiedNativeContext,
        reloadAt4K = { file ->
            loadModelLocked(file, configuredThreads, 4096, configuredKvQuant, updateContextRequest = false)
        }
    )

    private fun readVerifiedNativeContext(): Int? =
        if (isNativeLoaded && isLoaded()) runCatching { nativeGetActiveCtx() }.getOrNull()?.takeIf { it > 0 }
        else null

    @Synchronized
    internal fun ensureAgentContext4K(
        loaded: () -> Boolean,
        readNativeContext: () -> Int?,
        reloadAt4K: (File) -> Boolean
    ): Boolean {
        agentContextAdmissionConfirmed = false
        if (terminalClosure.started || releaseUncertain) return false
        if (savedChatContextBeforeAgent == null) {
            savedChatContextBeforeAgent = configuredContextSize
        }
        fun fail(): Boolean {
            CrashDiagnosticStore.recordEvent("LLAMA_AGENT_CTX", "Agent context admission unavailable; Chat restore pending")
            return false
        }
        fun actual(): Int? = runCatching {
            if (loaded()) readNativeContext()?.takeIf { it > 0 } else null
        }.getOrNull()
        if (!runCatching { loaded() }.getOrDefault(false)) {
            // Preserve the temporary planned size for headless/no-runtime
            // policy callers, but never offer admission without native proof.
            activeRuntimeCtx = minOf(activeRuntimeCtx, 4096)
            return fail()
        }
        val current = actual() ?: return fail()
        activeRuntimeCtx = current
        if (current > 4096) {
            val file = configuredModelFile ?: return fail()
            val reloaded = runCatching { reloadAt4K(file) }.getOrDefault(false)
            val verified = actual()
            if (verified != null) activeRuntimeCtx = verified
            if (!reloaded || verified == null || verified > 4096) return fail()
        }
        agentContextAdmissionConfirmed = true
        CrashDiagnosticStore.recordEvent("LLAMA_AGENT_CTX", "Runtime n_ctx=$activeRuntimeCtx (saved=$configuredContextSize)")
        return true
    }

    /**
     * Restores Chat's requested `n_ctx` when a subsequent Chat request needs it.
     */
    fun restoreChatContextAfterAgent(): Boolean = restoreChatContextAfterAgent(::reloadContextConfig)

    @Synchronized
    internal fun restoreChatContextAfterAgent(
        restore: (Int, KvCacheQuant) -> Result<Pair<Int, String?>>
    ): Boolean {
        if (terminalClosure.started || releaseUncertain) return false
        val targetChatCtx = savedChatContextBeforeAgent ?: return true
        val result = restore(targetChatCtx, configuredKvQuant)
        if (result.isSuccess) {
            savedChatContextBeforeAgent = null
            agentContextAdmissionConfirmed = false
            return true
        }
        CrashDiagnosticStore.recordEvent("LLAMA_AGENT_CTX", "Chat context restore pending")
        return false
    }

    /**
     * Loads a quantized GGUF model into memory for fast inference.
     * Guarded with file checks (>= 5 MB) and JNI exception safety.
     */
    @Synchronized
    fun loadModel(
        modelFile: File,
        threads: Int = 4,
        nCtx: Int = configuredContextSize,
        kvQuant: KvCacheQuant = configuredKvQuant
    ): Boolean = loadModelLocked(modelFile, threads, nCtx, kvQuant, updateContextRequest = true)

    // Called only under the engine monitor. Temporary runtime changes must
    // not replace the user's Chat context request with an effective size.
    private fun loadModelLocked(
        modelFile: File,
        threads: Int,
        nCtx: Int,
        kvQuant: KvCacheQuant,
        updateContextRequest: Boolean
    ): Boolean {
        if (terminalClosure.started || releaseUncertain) return false
        if (!isNativeLoaded) {
            CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Native library libllama_jni.so not loaded")
            return false
        }
        if (validateModelFile(modelFile) != null) {
            return false
        }
        val requested = nCtx.coerceIn(512, 262144)
        val targetStamp = GgufFileStamp.read(modelFile) ?: return false
        // Exact warm reuse needs no new memory admission.
        if (isLoaded() && loadedFileStamp == targetStamp && getActiveContextSize() == requested && loadedKvRequest == kvQuant) {
            if (updateContextRequest) configuredContextSize = requested
            return true
        }
        val metadata = metadataForStamp(modelFile, targetStamp)
        if (GgufFileStamp.read(modelFile) != targetStamp) return false
        // Both estimates share a measured RAM snapshot and exact target
        // file stamp. Only strict, complete architecture metadata can
        // authorize FP16 retries; no legacy guesses qualify.
        val strictFp16 = if (appContext != null) strictFp16MetadataForStamp(modelFile, targetStamp) else null
        if (GgufFileStamp.read(modelFile) != targetStamp) return false
        // Sample available RAM after both bounded metadata reads, not
        // before potentially slow provider/filesystem work.
        val budgetMb = getFreeRamMb()?.let { (it * 0.70).toLong() }
        val plan = selectGgufLoadContextPlan(
            requested, budgetMb,
            estimateRequestedMb = { estimateKvCacheRamMb(it, kvQuant, metadata) },
            estimateFp16Mb = strictFp16?.let { meta -> { size: Int -> meta.estimateMb(size) ?: Long.MAX_VALUE } }
        )
        val safeCtx = plan.primaryContext
        if (safeCtx == null) {
            CrashDiagnosticStore.recordEvent("LLAMA_CTX_CLAMP", "Not enough free RAM for estimated GGUF KV cache")
            return false
        }
        if (safeCtx != requested) {
            CrashDiagnosticStore.recordEvent("LLAMA_CTX_CLAMP", "Reduced requested context from $requested to $safeCtx tokens")
        }
        if (updateContextRequest) configuredContextSize = requested
        if (isLoaded() && loadedFileStamp == targetStamp && getActiveContextSize() == safeCtx && loadedKvRequest == kvQuant) {
            return true
        }
        configuredModelFile = modelFile
        configuredThreads = threads
        activeRuntimeCtx = safeCtx
        configuredKvQuant = kvQuant
        CrashDiagnosticStore.updateRuntimeSnapshot(activeModel = modelFile.name)
        CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Loading ${modelFile.name} (threads=$threads, n_ctx=$safeCtx, kv=${kvQuant.label})")
        return try {
            // Bind the catalog's classification to this native load; the runtime retains it
            // under its process-wide model lock for both Chat and Agent admission.
            val araReason = ModelCatalog.isAraReasonGguf(modelFile.name)
            cachedLoaded = false
            loadedFileStamp = null
            loadedKvRequest = null
            loadedEffectiveKvQuant = null
            loadedAraReasonFilename = null
            nativeStateMayNeedRelease = true
            val initialized = nativeLoadClassifiedModel(modelFile.absolutePath, threads, safeCtx, kvQuant.modeId, plan.fp16FallbackCap, araReason)
            val ok = initialized && GgufFileStamp.read(modelFile) == targetStamp
            if (initialized && !ok) {
                try {
                    nativeUnload()
                    check(!nativeIsLoaded()) { "GGUF native state is still loaded" }
                    nativeStateMayNeedRelease = false
                } catch (failure: Throwable) {
                    releaseUncertain = true
                    throw failure
                }
                CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Model file changed during load")
                return false
            }
            if (ok) {
                val actualCtx = runCatching { nativeGetActiveCtx() }.getOrNull()
                val effectiveMode = runCatching { nativeGetActiveKvMode() }.getOrNull()
                val effective = KvCacheQuant.entries.firstOrNull { it.modeId == effectiveMode }
                val effectiveCap = when {
                    effective == kvQuant -> safeCtx
                    effective == KvCacheQuant.FP16 -> plan.fp16FallbackCap
                    else -> 0
                }
                if (actualCtx == null || actualCtx !in 1..effectiveCap || effective == null) {
                    // Do not publish a runtime whose actual admission cannot
                    // be independently read back. Same conservative unload
                    // ownership as a changed model during native load.
                    try {
                        nativeUnload()
                        check(!nativeIsLoaded()) { "GGUF native state is still loaded" }
                        nativeStateMayNeedRelease = false
                    } catch (failure: Throwable) {
                        releaseUncertain = true
                        throw failure
                    }
                    CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Native context or KV admission could not be verified")
                    return false
                }
                loadedFileStamp = targetStamp
                loadedKvRequest = kvQuant
                loadedEffectiveKvQuant = effective
                loadedAraReasonFilename = modelFile.name.takeIf { araReason }
                activeRuntimeCtx = actualCtx
                cachedLoaded = true
                CrashDiagnosticStore.recordEvent("LLAMA_LOAD", "Loaded ${modelFile.name} OK (n_ctx=$actualCtx, requested_kv=${kvQuant.label}, effective_kv=${effective.label})")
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
        if (terminalClosure.started || releaseUncertain) {
            onComplete(Result.failure(IllegalStateException("Local runtime is unavailable")))
            return
        }
        val validationError = validateModelFile(modelFile)
        if (validationError != null) {
            onComplete(Result.failure(IllegalStateException(validationError)))
            return
        }
        if (isLoadedFor(modelFile)) {
            onComplete(Result.success(Unit))
            return
        }
        thread(name = "llama-model-loader") {
            onComplete(loadModelOnCurrentWorker(modelFile, threads))
        }
    }

    /**
     * Cold Agent preparation must not allocate the larger requested Chat context
     * first: it may be unsafe even if the subsequent bounded reload would fit.
     * The caller owns the serialized model-preparation worker.
     */
    internal fun loadAgentModelOnCurrentWorker(modelFile: File, threads: Int = 4): Result<Unit> =
        loadAgentModelAtBoundedContext(
            loadAtContext = { nCtx ->
                loadModelLocked(modelFile, threads, nCtx, configuredKvQuant, updateContextRequest = false)
            },
            readNativeContext = ::readVerifiedNativeContext
        )

    @Synchronized
    internal fun loadAgentModelAtBoundedContext(
        loadAtContext: (Int) -> Boolean,
        readNativeContext: () -> Int?
    ): Result<Unit> = runCatching {
        check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
        if (savedChatContextBeforeAgent == null) savedChatContextBeforeAgent = configuredContextSize
        agentContextAdmissionConfirmed = false
        val boundedRequest = configuredContextSize.coerceIn(512, 4096)
        check(loadAtContext(boundedRequest)) { "The bounded local Agent model could not be loaded" }
        val effective = readNativeContext()
        check(effective != null && effective in 1..4096) { "Agent context could not be verified" }
        activeRuntimeCtx = effective
        agentContextAdmissionConfirmed = true
        CrashDiagnosticStore.recordEvent("LLAMA_AGENT_CTX", "Cold Agent n_ctx=$activeRuntimeCtx (saved=$configuredContextSize)")
    }

    internal fun hasPendingChatContextRestore(): Boolean = savedChatContextBeforeAgent != null

    /** Used by serialized model preparation without starting a second worker. */
    internal fun loadModelOnCurrentWorker(modelFile: File, threads: Int = 4): Result<Unit> {
        if (terminalClosure.started || releaseUncertain) return Result.failure(IllegalStateException("Local runtime is unavailable"))
        if (loadModel(modelFile, threads)) return Result.success(Unit)
        val nativeErr = runCatching {
            if (isNativeLoaded) nativeGetLastError() else "Native library not loaded"
        }.getOrDefault("")
        val detail = if (nativeErr.isNotBlank()) " ($nativeErr)" else ""
        return Result.failure(IllegalStateException("فشل تحميل النموذج المحلي: ${modelFile.name}$detail"))
    }

    /**
     * Checks if the model is currently loaded in memory without blocking on g_llama_mutex.
     */
    override fun isLoaded(): Boolean = isNativeLoaded && cachedLoaded && !terminalClosure.started && !releaseUncertain

    internal fun isLoadedFor(file: File): Boolean {
        val requested = GgufFileStamp.read(file) ?: return false
        return isLoaded() && loadedFileStamp == requested
    }

    /**
     * Releases model and context memory safely.
     */
    override fun unload() {
        releaseForBackendSwitch()
    }

    /** A backend switch must not proceed after uncertain native release. */
    @Synchronized
    internal fun releaseForBackendSwitch(): Result<Unit> = runCatching {
        check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
        cachedLoaded = false
        loadedFileStamp = null
        loadedKvRequest = null
        loadedEffectiveKvQuant = null
        loadedAraReasonFilename = null
        if (nativeStateMayNeedRelease) {
            try {
                check(isNativeLoaded) { "GGUF native library unavailable" }
                nativeUnload()
                check(!nativeIsLoaded()) { "GGUF native state is still loaded" }
                nativeStateMayNeedRelease = false
                CrashDiagnosticStore.recordEvent("LLAMA_UNLOAD", "Model unloaded")
            } catch (failure: Throwable) {
                releaseUncertain = true
                throw failure
            }
        }
    }

    /**
     * Final retirement only, after the full process-owner worker drain.
     * Unlike reusable unload, never conceal a native close failure or allow
     * this instance to dispatch work again. This is a background-only API.
     */
    internal fun closeAfterOwnerDrain(): Result<Unit> = terminalClosure.close(
        {
            synchronized(this) {
                cachedLoaded = false
                loadedFileStamp = null
                loadedKvRequest = null
                loadedEffectiveKvQuant = null
                loadedAraReasonFilename = null
                configuredModelFile = null
                cachedModelKvMeta = null
                cachedStrictFp16Metadata = null
                if (isNativeLoaded && nativeStateMayNeedRelease) {
                    nativeUnload()
                    check(!nativeIsLoaded()) { "GGUF native state is still loaded" }
                    nativeStateMayNeedRelease = false
                }
                check(!releaseUncertain) { "Prior GGUF unload was uncertain" }
            }
        },
        { closeRuntimeDispatcherAfterDrain(inferenceDispatcher, inferenceExecutor) }
    )

    private fun ensureLoadedBlocking() {
        check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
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
        // The inference caller already owns a background worker. A nested
        // async loader could survive its 60-second waiter and mutate native
        // state after the inference owner was considered drained.
        loadModelOnCurrentWorker(activeFile, configuredThreads).getOrThrow()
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

    // A native failure (including invalid grammar) must not be parsed as an
    // action or retried unconstrained by the JSON-repair fallback.
    private fun failOnNativeActionError(rawOutput: String) {
        if (rawOutput.trimStart().startsWith("{\"error\":")) {
            val cancelled = rawOutput.contains("\"Generation cancelled\"")
            throw IllegalStateException(if (cancelled) "تم إيقاف التوليد المحلي" else "Native Agent generation failed")
        }
    }

    private fun prependPrefilledBraceIfNeeded(prompt: String, rawOutput: String): String {
        if (!prompt.endsWith("{")) return rawOutput
        val trimmed = rawOutput.trimStart()
        if (trimmed.startsWith("{\"error\":") || trimmed.startsWith("{")) return rawOutput
        return "{$rawOutput"
    }

    /**
     * Formats user query with zero-chatter ChatML prompt and `<think></think>\n{` prefill,
     * runs mobile-safe inference, extracts clean JSON, and parses into typed ActionCommand.
     */
    override fun inferActionCommand(
        userQuery: String,
        grammarText: String,
        maxTokens: Int
    ): Result<ActionCommand> = inferActionCommandCancellable(userQuery, grammarText, maxTokens) { false }

    internal fun inferActionCommandCancellable(
        userQuery: String,
        grammarText: String,
        maxTokens: Int,
        isCancelled: () -> Boolean
    ): Result<ActionCommand> = inferActionCommandInternal(
        userQuery, grammarText, maxTokens, null, isCancelled
    )

    internal fun inferPreparedAgentActionCommandCancellable(
        prepared: PreparedCompactAgentPrompt,
        grammarText: String,
        maxTokens: Int,
        isCancelled: () -> Boolean
    ): Result<ActionCommand> = inferActionCommandInternal(
        prepared.render(), grammarText, maxTokens, prepared.repair().render(), isCancelled
    )

    private fun inferActionCommandInternal(
        userQuery: String,
        grammarText: String,
        maxTokens: Int,
        preparedRetryPrompt: String?,
        isCancelled: () -> Boolean
    ): Result<ActionCommand> {
        return runCatching {
            requireAgentCompatibleModel()
            val epoch = beginGeneration(isCancelled)
            ensureAgentLoadedBlocking()
            checkAvailableRamOrThrow()

            val effectiveMaxTokens = if (maxTokens > 0) maxTokens.coerceIn(64, 512) else 256
            val effectiveGrammar = resolveEffectiveGrammar(grammarText)
            val prompt = if (userQuery.contains("<|im_start|>")) {
                userQuery
            } else {
                PromptFormatter.buildChatMLPrompt(
                    userQuery = userQuery,
                    enableThinking = false,
                    jsonPrefill = true
                )
            }
            val startMs = System.currentTimeMillis()
            CrashDiagnosticStore.recordEvent(
                "LLAMA_INFER",
                "Start inferActionCommand (chars=${prompt.length}, gbnf=${effectiveGrammar.isNotEmpty()}, maxTok=$effectiveMaxTokens, prefillBrace=${prompt.endsWith("{")})"
            )
            val parsed = runBlocking(inferenceDispatcher) {
                val rawNativeOutput = try {
                    String(generateAgentJson(prompt, effectiveGrammar, effectiveMaxTokens, epoch, isCancelled), Charsets.UTF_8)
                } catch (t: Throwable) {
                    CrashDiagnosticStore.recordEvent("LLAMA_ERR", "nativeGenerateJson threw: ${t.message}")
                    throw IllegalStateException("فشل تشغيل النموذج المحلي: ${t.message ?: "Unknown error"}", t)
                }
                // Restore the brace for parsing/error handling, but test the
                // actual generated continuation for empty/think-only output.
                // Otherwise the synthetic brace hides the empty-output retry.
                var rawOutput = prependPrefilledBraceIfNeeded(prompt, rawNativeOutput)
                failOnNativeActionError(rawOutput)
                val retryPrompt = PromptFormatter.selectAgentNonThinkingRetryPrompt(
                    rawNativeOutput, userQuery, preparedRetryPrompt
                )
                if (retryPrompt != null) {
                    rawOutput = try {
                        prependPrefilledBraceIfNeeded(
                            retryPrompt,
                            String(generateAgentJson(retryPrompt, effectiveGrammar, effectiveMaxTokens, epoch, isCancelled), Charsets.UTF_8)
                        )
                    } catch (t: Throwable) {
                        throw IllegalStateException("فشل إعادة المحاولة للنموذج المحلي: ${t.message ?: "Unknown error"}", t)
                    }
                    failOnNativeActionError(rawOutput)
                }
                val firstParse = runCatching { PromptFormatter.parsePlanOrSingleAction(rawOutput) }.getOrNull()
                if (firstParse != null) {
                    firstParse
                } else {
                    val fallbackOutput = try {
                        prependPrefilledBraceIfNeeded(
                            prompt,
                            String(generateAgentJson(prompt, "", effectiveMaxTokens, epoch, isCancelled), Charsets.UTF_8)
                        )
                    } catch (t: Throwable) {
                        throw IllegalStateException("فشل تشغيل النموذج المحلي بدون GBNF: ${t.message ?: "Unknown error"}", t)
                    }
                    failOnNativeActionError(fallbackOutput)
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
     * Generates raw JSON for either a single ActionCommand or a MultiStepPlan without collapsing steps.
     */
    fun inferPlanOrActionJson(
        userQuery: String,
        grammarText: String = PromptFormatter.ACTION_COMMAND_GBNF,
        maxTokens: Int = 320
    ): Result<String> = inferPlanOrActionJsonCancellable(userQuery, grammarText, maxTokens) { false }

    internal fun inferPlanOrActionJsonCancellable(
        userQuery: String,
        grammarText: String,
        maxTokens: Int,
        isCancelled: () -> Boolean
    ): Result<String> {
        return runCatching {
            requireAgentCompatibleModel()
            val epoch = beginGeneration(isCancelled)
            ensureAgentLoadedBlocking()
            checkAvailableRamOrThrow()

            val effectiveMaxTokens = maxTokens.coerceIn(64, 512)
            val prompt = if (userQuery.contains("<|im_start|>")) {
                userQuery
            } else {
                PromptFormatter.buildChatMLPrompt(
                    systemPrompt = PromptFormatter.DEFAULT_SYSTEM_PROMPT,
                    userQuery = userQuery,
                    enableThinking = false,
                    jsonPrefill = true
                )
            }
            val effectiveGrammar = grammarText
            val rawOutput = try {
                prependPrefilledBraceIfNeeded(
                    prompt,
                    String(generateAgentJson(prompt, effectiveGrammar, effectiveMaxTokens, epoch, isCancelled), Charsets.UTF_8)
                )
            } catch (t: Throwable) {
                throw IllegalStateException("فشل تشغيل النموذج المحلي: ${t.message ?: "Unknown error"}", t)
            }
            if (rawOutput.contains("\"Generation cancelled\"")) {
                throw IllegalStateException("تم إيقاف التوليد المحلي")
            }
            if (rawOutput.startsWith("{\"error\":")) {
                throw IllegalStateException(rawOutput)
            }
            rawOutput
        }
    }

    /**
     * Unwired synchronous proposal seam. Caller must own the actual runtime
     * worker, a freshly consented exact request and the foreground owner
     * fence. Stop signals the caller predicate AND existing native epoch
     * cancellation, then waits for the real private-context worker to drain.
     * No Chat history/context restore, model preparation or reload here.
     */
    internal fun inferIsolatedProposal(request: StrictForegroundProposalContract.ModelRequest,
                                       isCancelled: () -> Boolean): Result<ByteArray> {
        return runCatching {
            check(request.takeNativeClaim()) { "Proposal unavailable" }
            val expected = request.expectedModel
            val file = File(expected.stamp.canonicalPath)
            val cancelled = { !request.isLiveClaim() || isCancelled() || Thread.currentThread().isInterrupted }
            fun sameModel(): Boolean =
                !cancelled() && isLoaded() && expected.valid() &&
                    expected.nativeContext in 1024..4096 &&
                    loadedFileStamp == expected.stamp && GgufFileStamp.read(file) == expected.stamp &&
                    loadedAraReasonFilename == null && !ModelCatalog.isAraReasonGguf(file.name) &&
                    (loadedEffectiveKvQuant == KvCacheQuant.Q8_0 || loadedEffectiveKvQuant == KvCacheQuant.Q4_0)
            check(sameModel()) { "Proposal unavailable" }
            check(request.prompt.isNotEmpty() &&
                request.prompt.toByteArray(Charsets.UTF_8).size <= StrictForegroundProposalContract.MAX_PROMPT_BYTES &&
                request.offeredCount in 1..StrictForegroundProposalContract.MAX_OPTIONS) { "Proposal unavailable" }
            // The ordinary KV heuristic is not a total memory bound (and
            // hybrid model architectures differ); first lane is deliberately
            // conservative. Native independently bounds model, context and KV.
            val memory = ActivityManager.MemoryInfo()
            val manager = checkNotNull(appContext?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager) {
                "Proposal unavailable"
            }
            manager.getMemoryInfo(memory)
            val freeMib = memory.availMem / (1024L * 1024L)
            check(!memory.lowMemory && freeMib >= 1536L) { "Proposal unavailable" }
            val epoch = beginGeneration(cancelled, preserveLoadDiagnostics = false)
            check(sameModel()) { "Proposal unavailable" }
            val stage = when (request.kind) {
                StrictForegroundProposalContract.Kind.APP -> 0
                StrictForegroundProposalContract.Kind.CONTROL -> 1
            }
            val raw = nativeGenerateIsolatedProposalAtEpoch(
                request.prompt, stage, request.offeredCount, expected.stamp.canonicalPath,
                expected.nativeGeneration, expected.nativeContext, freeMib, epoch)
            ensureGenerationActive(epoch, cancelled)
            check(sameModel() && nativeGetLoadedModelGeneration(expected.stamp.canonicalPath) == expected.nativeGeneration &&
                nativeGetActiveCtx() == expected.nativeContext && raw.isNotEmpty() &&
                raw.size <= StrictForegroundProposalContract.MAX_OUTPUT_BYTES &&
                raw.all { it.toInt() in 32..126 }) { "Proposal unavailable" }
            val output = String(raw, Charsets.US_ASCII)
            // Native validates the finite result and the session independently
            // parses it. Do not return native error messages or partial text.
            check(output == "{\"abstain\":true}" || (1..request.offeredCount).any {
                output == "{\"${request.kind.field}\":$it}"
            }) { "Proposal unavailable" }
            ensureGenerationActive(epoch, cancelled)
            check(sameModel()) { "Proposal unavailable" }
            raw
        }.recoverCatching {
            request.revoke()
            throw IllegalStateException("Proposal unavailable")
        }
    }

    /**
     * Streams chat tokens in real time from native `llama.cpp` via `nativeGenerateStreamWithTemp`.
     * `maxTokens <= 0` means unlimited (bounded by active context window).
     */
    fun generateChatStream(
        prompt: String,
        maxTokens: Int = 2048,
        temperature: Float = 0.7f,
        expectAraReason: Boolean? = null,
        expectedModelPath: String? = null,
        expectedModelGeneration: Long = 0,
        onToken: (String) -> Unit
    ): Result<String> = generateChatStreamCancellable(
        prompt, maxTokens, temperature, expectAraReason, expectedModelPath, expectedModelGeneration,
        onToken, { false }
    )

    internal fun generateChatStreamCancellable(
        prompt: String,
        maxTokens: Int = 2048,
        temperature: Float = 0.7f,
        expectAraReason: Boolean? = null,
        expectedModelPath: String? = null,
        expectedModelGeneration: Long = 0,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean
    ): Result<String> {
        return runCatching {
            check(!terminalClosure.started && !releaseUncertain) { "Local runtime is unavailable" }
            if (expectedModelPath != null) {
                check(expectedModelGeneration > 0) { "The local chat model changed. Retry the message." }
            }
            val epoch = beginGeneration(isCancelled, preserveLoadDiagnostics = expectedModelPath == null)
            if (expectedModelPath == null) ensureLoadedBlocking()
            checkAvailableRamOrThrow()

            val effectiveMaxTokens = resolveChatMaxTokens(maxTokens)
            val effectiveTemp = temperature.coerceIn(0.0f, 1.5f)
            val startMs = System.currentTimeMillis()
            CrashDiagnosticStore.recordEvent(
                "LLAMA_CHAT",
                "Start stream (promptChars=${prompt.length}, maxTok=$effectiveMaxTokens, temp=$effectiveTemp)"
            )
            val raw = runBlocking(inferenceDispatcher) {
                ensureGenerationActive(epoch, isCancelled)
                if (BuildConfig.DEBUG) beforeGenerationForTest?.invoke()
                val bytes = nativeGenerateStreamWithTempAtEpoch(
                    prompt = prompt,
                    grammarText = "",
                    maxTokens = effectiveMaxTokens,
                    temperature = effectiveTemp,
                    araReasonMode = when (expectAraReason) {
                        true -> 1
                        false -> 0
                        null -> -1
                    },
                    expectedModelPath = expectedModelPath,
                    expectedModelGeneration = expectedModelGeneration,
                    callback = TokenCallback { tokBytes ->
                        val decoded = String(tokBytes, Charsets.UTF_8)
                        if (decoded.isNotEmpty() && !isCancelled() && nativeGetCancellationEpoch() == epoch) {
                            onToken(decoded)
                        }
                    },
                    expectedCancelEpoch = epoch
                )
                ensureGenerationActive(epoch, isCancelled)
                String(bytes, Charsets.UTF_8)
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            CrashDiagnosticStore.recordEvent("LLAMA_CHAT", "Stream finished in ${elapsedMs}ms (${raw.length} chars)")
            if (raw.contains("\"Generation cancelled\"")) {
                throw IllegalStateException("تم إيقاف التوليد المحلي")
            }
            if (raw == "{\"error\":\"CHAT_CONTEXT_OVERFLOW\"}") {
                throw ChatContextOverflowException()
            }
            if (raw.startsWith("{\"error\":")) {
                throw IllegalStateException(raw)
            }
            raw
        }
    }
}
