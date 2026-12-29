package com.silentexec.android.ui

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ChatAttachment
import com.silentexec.android.core.ChatAttachmentEvidenceBatch
import com.silentexec.android.nlp.PromptFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale
import java.util.UUID

@Serializable
enum class ChatRole {
    USER,
    ASSISTANT,
    SYSTEM_ERROR
}

@Serializable
data class ChatTelemetry(
    val tokensPerSec: Double,
    val ttftSec: Double,
    val tokenCount: Int,
    val freeRamGb: String,
    val engineLabel: String
) {
    fun formatBadge(): String {
        val tokSec = String.format(Locale.US, "%.1f", tokensPerSec)
        val ttft = String.format(Locale.US, "%.1f", ttftSec)
        return "⚡ $tokSec tok/s · TTFT ${ttft}s · $tokenCount tokens · Free RAM: $freeRamGb · Engine: $engineLabel"
    }
}

@Serializable
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: ChatRole,
    val content: String,
    val reasoningContent: String = "",
    val isThinking: Boolean = false,
    val thinkingDurationSec: Double? = null,
    val attachmentNames: List<String> = emptyList(),
    val usedSkills: List<String> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis(),
    val telemetry: ChatTelemetry? = null,
    val isStreaming: Boolean = false,
    val attachmentEvidence: ChatAttachmentEvidenceBatch? = null,
    val localOnlyEvidence: Boolean = false
)

@Serializable
data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New Chat",
    val updatedAtMs: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList()
)

object ChatHistoryStore {
    private const val FILE_NAME = "chat_sessions.json"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    // One queue per private history path for the process lifetime. No Activity
    // or Context is captured by the writer; recreation cannot create a competing writer.
    private val savers = mutableMapOf<File, DebouncedSessionSaver<List<ChatSession>>>()

    private fun historyFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME).absoluteFile

    @Synchronized
    internal fun saver(context: Context): DebouncedSessionSaver<List<ChatSession>> {
        val file = historyFile(context)
        return savers.getOrPut(file) {
            DebouncedSessionSaver(debounceMs = 450L) { sessions -> writeSessions(file, sessions) }
        }
    }

    private fun readSessions(file: File): List<ChatSession> =
        HistoryPreservation.readCommitted(file)?.let { json.decodeFromString<List<ChatSession>>(it) } ?: emptyList()

    internal fun queueLoad(context: Context): java.util.concurrent.Future<List<ChatSession>> {
        val file = historyFile(context)
        return saver(context).readAfterWrites { readSessions(file) }
    }

    fun loadSessions(context: Context?): List<ChatSession> =
        if (context == null) emptyList() else queueLoad(context).get()

    internal data class Recovery(val sessions: List<ChatSession>, val startedFresh: Boolean)

    /** Only after explicit confirmation; queue once before an owner can retire/reload. */
    internal fun queueRecovery(context: Context): java.util.concurrent.Future<Recovery> {
        val app = context.applicationContext
        val file = historyFile(app)
        val privateRoot = File(app.noBackupFilesDir, "chat_history_recovery")
        return saver(app).readAfterWrites {
            // If this was a transient load failure, do not replace readable history.
            val readable = try { readSessions(file) } catch (_: Exception) { null }
            if (readable != null) return@readAfterWrites Recovery(readable, startedFresh = false)
            HistoryPreservation.preserveThenReset(file, privateRoot, ::syncDirectory) {
                // Exact original bytes survived independent readback and
                // directory fsync. AtomicFile may retire active components.
                writeSessions(file, emptyList())
                syncDirectory(requireNotNull(file.parentFile))
                check(readSessions(file).isEmpty()) { "Fresh history could not be verified" }
            }
            Recovery(emptyList(), startedFresh = true)
        }
    }

    private fun syncDirectory(directory: File) {
        check(java.nio.file.Files.isDirectory(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "Invalid recovery directory"
        }
        val descriptor = android.system.Os.open(directory.absolutePath,
            android.system.OsConstants.O_RDONLY, 0)
        try {
            android.system.Os.fsync(descriptor)
        } finally {
            android.system.Os.close(descriptor)
        }
    }

    /** Synchronous compatibility entry point, serialized with production writes. */
    fun saveSessions(context: Context?, sessions: List<ChatSession>) {
        if (context == null) return
        saver(context).writeNow(sessions.toList()).get()
    }

    @OptIn(ExperimentalSerializationApi::class)
    internal fun writeSessions(
        file: File,
        sessions: List<ChatSession>,
        maxWriteBytes: Long = HistoryPreservation.MAX_READ_BYTES
    ) {
        require(maxWriteBytes in 1..HistoryPreservation.MAX_READ_BYTES)
        val cleaned = sessions.take(30).map { session ->
            session.copy(messages = session.messages.map { if (it.isStreaming) it.copy(isStreaming = false) else it })
        }
        // A bounded streaming preflight avoids touching any active history
        // component on rejection, including a legacy .bak or interrupted .new.
        val preflight = BoundedHistoryOutputStream(null, maxWriteBytes)
        json.encodeToStream(cleaned, preflight)
        val expected = preflight.fingerprint()
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            val bounded = BoundedHistoryOutputStream(stream, maxWriteBytes)
            json.encodeToStream(cleaned, bounded)
            bounded.flush()
            check(expected.matches(bounded.fingerprint())) { "History changed while encoding" }
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            atomic.failWrite(stream)
            throw failure
        }
        syncDirectory(requireNotNull(file.parentFile))
        // AtomicFile.finishWrite can log a failed rename instead of throwing.
        // Verify the exact committed bytes without openRead's recovery mutations.
        verifyCommittedHistoryBytes(file, expected)
    }
}

class SmartScrollLatch(initialEngaged: Boolean = true) {
    var isAutoScrollEngaged: Boolean = initialEngaged
        private set

    fun onScrollStateChanged(
        isScrollInProgress: Boolean,
        isProgrammaticScroll: Boolean,
        distanceFromBottomPx: Int,
        thresholdPx: Int
    ) {
        if (isProgrammaticScroll) return
        val isNearBottom = distanceFromBottomPx <= thresholdPx
        if (isScrollInProgress && !isNearBottom) {
            isAutoScrollEngaged = false
        } else if (isNearBottom) {
            isAutoScrollEngaged = true
        }
    }

    fun onScrollStateChanged(isScrollInProgress: Boolean, lastVisibleIndex: Int, totalItems: Int) {
        val isNearBottom = totalItems <= 0 || lastVisibleIndex >= (totalItems - 2)
        if (isScrollInProgress && !isNearBottom) {
            isAutoScrollEngaged = false
        } else if (isNearBottom) {
            isAutoScrollEngaged = true
        }
    }

    fun onJumpToLatest() {
        isAutoScrollEngaged = true
    }

    fun shouldShowJumpButton(lastVisibleIndex: Int, totalItems: Int, isStreaming: Boolean): Boolean {
        if (totalItems <= 0) return false
        val isNearBottom = lastVisibleIndex >= (totalItems - 2)
        return !isAutoScrollEngaged && (!isNearBottom || isStreaming)
    }
}

/**
 * Debounces chat session serialization onto a single background scheduler
 * so rapid token/message updates never block the main thread.
 */
class DebouncedSessionSaver<T>(
    private val debounceMs: Long = 400L,
    private val writer: (T) -> Unit
) {
    private val executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "chat-session-saver").apply { isDaemon = true }
    }
    private val lock = Any()
    private var pendingTask: java.util.concurrent.ScheduledFuture<*>? = null
    private data class Pending<T>(val snapshot: T, val completion: ((Result<Unit>) -> Unit)?)
    private var latestSnapshot: Pending<T>? = null
    private var generation = 0L

    private fun writePending(pending: Pending<T>) {
        val result = try {
            writer(pending.snapshot)
            Result.success(Unit)
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        val completion = pending.completion
        if (completion != null) completion(result) else result.getOrThrow()
    }

    fun schedule(snapshot: T, completion: ((Result<Unit>) -> Unit)? = null) {
        synchronized(lock) {
            latestSnapshot = Pending(snapshot, completion)
            pendingTask?.cancel(false)
            val token = ++generation
            pendingTask = executor.schedule(task@{
                val toWrite = synchronized(lock) {
                    if (token != generation) return@task
                    val current = latestSnapshot
                    latestSnapshot = null
                    pendingTask = null
                    current
                }
                if (toWrite != null) writePending(toWrite)
            }, debounceMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    // Must enqueue while holding the lock: a later clear/read/save cannot
    // overtake an older pending snapshot between extraction and enqueue.
    private fun flushLocked() {
        ++generation
        pendingTask?.cancel(false)
        pendingTask = null
        val snapshot = latestSnapshot
        latestSnapshot = null
        if (snapshot != null && !executor.isShutdown) {
            executor.execute { writePending(snapshot) }
        }
    }

    fun flushNow() = synchronized(lock) { flushLocked() }

    /** The Future resolves only when this exact snapshot's writer returns. */
    fun writeNow(snapshot: T): java.util.concurrent.Future<Unit> = synchronized(lock) {
        flushLocked()
        executor.submit(java.util.concurrent.Callable { writer(snapshot) })
    }

    fun <R> readAfterWrites(reader: () -> R): java.util.concurrent.Future<R> = synchronized(lock) {
        flushLocked()
        executor.submit(java.util.concurrent.Callable { reader() })
    }

    fun shutdown() = synchronized(lock) {
        flushLocked()
        executor.shutdown()
    }
}

class ChatUiState {
    private var selectedSessionId by mutableStateOf(UUID.randomUUID().toString())
    // A new identity on each true change fences A -> B -> A callbacks as
    // well as ordinary selection. Never reuse this across a fresh VM.
    internal var attachmentDraftScopeId by mutableStateOf(UUID.randomUUID().toString())
        private set
    var activeSessionId: String
        get() = selectedSessionId
        set(value) {
            if (value == selectedSessionId) return
            // Unsent files may hold large decoded images. Do not retain them
            // in inactive sessions or implicitly move them into a new chat.
            pendingAttachments.clear()
            attachmentDraftScopeId = UUID.randomUUID().toString()
            selectedSessionId = value
        }
    internal fun ownsAttachmentDraftScope(scopeId: String?): Boolean =
        scopeId != null && scopeId == attachmentDraftScopeId && !historyInteractionBlocked
    val sessions = mutableStateListOf<ChatSession>()
    val messages = mutableStateListOf<ChatMessage>()
    // History belongs to the retained VM. A new launcher starts a blank chat;
    // Android saved-instance restoration may reopen the exact prior selection.
    private var historyHydrated by mutableStateOf(false)
    internal var historyLoadFailed by mutableStateOf(false)
        private set
    internal var historyLoadPending by mutableStateOf(false)
        private set
    internal var historyRecoveryPending by mutableStateOf(false)
        private set
    private var historyRecoveryFailed by mutableStateOf(false)
    internal var historyRecoveredFresh by mutableStateOf(false)
        private set
    internal val historyRecoveryAvailable: Boolean
        get() = historyLoadFailed && !historyLoadPending && !historyRecoveryPending

    internal fun beginHistoryLoad(retry: Boolean): Boolean {
        if (historyHydrated || historyLoadPending || historyRecoveryPending || retry != historyLoadFailed) return false
        historyLoadPending = true
        return true
    }

    internal fun beginHistoryRecovery(): Boolean {
        if (!historyRecoveryAvailable || historyHydrated) return false
        historyRecoveryPending = true
        return true
    }

    internal fun markHistoryLoadFailed() {
        if (!historyHydrated) historyLoadFailed = true
        historyLoadPending = false
    }

    internal fun markHistoryRecoveryFailed() {
        if (!historyHydrated) {
            historyLoadFailed = true
            historyRecoveryFailed = true
        }
        historyRecoveryPending = false
    }

    internal fun markHistoryRecoveredFresh() { historyRecoveredFresh = true }
    internal fun dismissHistoryRecoveredNotice() { historyRecoveredFresh = false }
    internal var historyClearPending by mutableStateOf(false)
        private set
    internal var historyClearFailed by mutableStateOf(false)
        private set
    internal val historyClearBlocked: Boolean get() = historyClearPending || historyClearFailed
    internal val historyInteractionBlocked: Boolean get() =
        historyClearBlocked || historyLoadFailed || historyRecoveryPending
    internal val historyLoaded: Boolean get() = historyHydrated && !historyInteractionBlocked
    internal val canClearHistory: Boolean get() = historyHydrated && !historyClearPending

    private var historySaveGeneration = 0L
    internal var historySavePending by mutableStateOf(false)
        private set
    internal var historySaveFailure by mutableStateOf<HistorySaveFailure?>(null)
        private set
    internal val canRetryHistorySave: Boolean
        get() = historyLoaded && !historySavePending && historySaveFailure != null && !isStreaming

    internal fun beginHistorySave(): Long {
        historySavePending = true
        return ++historySaveGeneration
    }

    internal fun finishHistorySave(generation: Long, failure: HistorySaveFailure?) {
        if (generation != historySaveGeneration || !historySavePending) return
        historySavePending = false
        historySaveFailure = failure
    }

    internal fun historySaveStatusLabel(isArabic: Boolean): String = when {
        historySavePending -> if (isArabic) "جارٍ حفظ السجل والتحقق منه. لا تغلق التطبيق قبل انتهاء الحفظ."
            else "Saving and verifying history. Keep the app open until saving finishes."
        historySaveFailure == HistorySaveFailure.TOO_LARGE -> if (isArabic)
            "السجل الحالي أكبر من حد الحفظ الآمن. لم يُستبدل آخر سجل محفوظ. التغييرات المعروضة لم تُحفظ وقد تُفقد عند إغلاق التطبيق. احذف فقط المحادثات التي لا تحتاجها لتقليل حجمه، ثم أعد الحفظ."
            else "Current history exceeds the safe save limit. The last saved history was not replaced. Displayed changes are not saved and may be lost if you close the app. Remove only conversations you no longer need, then retry."
        else -> if (isArabic)
            "تعذّر تأكيد حفظ السجل. التغييرات المعروضة قد تُفقد عند إغلاق التطبيق. تحقّق من مساحة التطبيق وأعد الحفظ."
            else "History saving could not be confirmed. Displayed changes may be lost if you close the app. Check app storage and retry."
    }

    internal fun beginHistoryClear(): Boolean {
        if (!canClearHistory) return false
        // Ignore a delayed ordinary-save result while the ordered clear owns the history.
        ++historySaveGeneration
        // Pending extraction or provider confirmation cannot cross an
        // explicit clear attempt, even if the ordered disk clear fails.
        attachmentDraftScopeId = UUID.randomUUID().toString()
        historySavePending = false
        historyClearPending = true
        historyClearFailed = false
        return true
    }

    internal fun finishHistoryClear(success: Boolean) {
        check(historyClearPending)
        historyClearFailed = !success
        historyClearPending = false
        if (!success) return
        historySaveFailure = null
        sessions.clear()
        messages.clear()
        activeSessionId = UUID.randomUUID().toString()
    }

    internal fun historyStatusLabel(isArabic: Boolean): String = when {
        historyClearPending -> if (isArabic) "جارٍ مسح سجل المحادثات والتحقق منه…" else "Clearing and verifying chat history…"
        historyClearFailed -> if (isArabic) "تعذّر تأكيد مسح السجل. احتُفظ بالمحادثات المعروضة. اضغط مسح الكل لإعادة المحاولة." else "History deletion could not be verified. Displayed conversations were retained. Use Clear all to retry."
        historyRecoveryPending -> if (isArabic) "جارٍ حفظ نسخة خاصة من السجل والتحقق منها…" else "Preserving and verifying private history…"
        historyLoadPending -> chatHistoryLoadingLabel(isArabic)
        historyRecoveryFailed -> if (isArabic) "تعذّر تأكيد الاسترداد الآمن. السجل الأصلي باقٍ أو محفوظ في نسخة خاصة متحققة. الكتابة متوقفة. تحقّق من مساحة التطبيق وأعد المحاولة." else "Safe history recovery could not be confirmed. Original history remains in place or in a verified private copy. Writing is blocked. Check available app storage and retry."
        historyLoadFailed -> if (isArabic) "تعذّر تحميل سجل المحادثات؛ قد يكون أكبر من حدّ القراءة الآمن. أعد المحاولة أو احفظه في مساحة خاصة كافية قبل بدء سجل جديد." else "Chat history could not be loaded; it may exceed the safe read limit. Retry or preserve it in sufficient private storage before starting fresh."
        else -> chatHistoryLoadingLabel(isArabic)
    }
    private var historyRestorePrepared = false
    private var restoredHistoryId: String? = null
    private var initialHistoryId: String? = null

    internal fun prepareHistoryRestore(savedSessionId: String?) {
        if (historyRestorePrepared) return
        historyRestorePrepared = true
        restoredHistoryId = savedSessionId
        initialHistoryId = activeSessionId
    }

    // Merge disk history behind any new messages persisted while startup I/O
    // was pending. Never switch away from a user's newly selected conversation.
    internal fun hydrateHistory(loaded: List<ChatSession>, allowRestore: Boolean = true): Boolean {
        if (historyHydrated) return false
        historyHydrated = true
        historyLoadFailed = false
        historyLoadPending = false
        historyRecoveryPending = false
        historyRecoveryFailed = false
        val hadPendingWrites = sessions.isNotEmpty()
        val existingIds = sessions.mapTo(mutableSetOf()) { it.id }
        sessions.addAll(loaded.filter { existingIds.add(it.id) })
        if (allowRestore && activeSessionId == initialHistoryId && messages.isEmpty() && !isStreaming && !hadPendingWrites) {
            sessions.firstOrNull { it.id == restoredHistoryId }?.let {
                activeSessionId = it.id
                messages.addAll(it.messages)
            }
        }
        restoredHistoryId = null
        return hadPendingWrites
    }
    val pendingAttachments = mutableStateListOf<ChatAttachment>()
    private var acceptedComposerText by mutableStateOf("")
    var composerText: String
        get() = acceptedComposerText
        set(value) { acceptComposerText(value) }
    var composerLimitExceeded by mutableStateOf(false)
        private set
    var composerRestoreRejected by mutableStateOf(false)
        private set
    var requiresComposerModeReview by mutableStateOf(false)
        private set

    /** All typed and programmatic writes share one bounded, exact-string admission. */
    fun acceptComposerText(value: String): Boolean {
        if (value.length > MAX_COMPOSER_CHARS) {
            reportComposerLimitExceeded()
            return false
        }
        acceptedComposerText = value
        composerLimitExceeded = false
        composerRestoreRejected = false
        return true
    }

    fun reportComposerLimitExceeded() { composerLimitExceeded = true }
    internal fun reportComposerRestoreRejected() {
        composerLimitExceeded = true
        composerRestoreRejected = true
    }
    internal fun requireComposerModeReview() { requiresComposerModeReview = true }
    /** Explicit user choice only; ordinary programmatic mode updates do not clear review. */
    fun chooseComposerMode(agent: Boolean) {
        isAgentMode = agent
        requiresComposerModeReview = false
    }
    /**
     * Navigation chooses a route only for an empty draft. Changing destination
     * must not reclassify text, attachments, or a restored ambiguous draft.
     */
    internal fun enterConversationDestination(agent: Boolean) {
        if (agent == isAgentMode) return
        if (composerText.isNotBlank() || pendingAttachments.isNotEmpty() || requiresComposerModeReview) {
            requireComposerModeReview()
        } else {
            chooseComposerMode(agent)
        }
    }
    /** Every rendered conversation action must re-check the live owner and route. */
    internal fun ownsConversationDestination(expected: AgentTab, current: AgentTab, renderedSessionId: String): Boolean =
        expected == current && activeSessionId == renderedSessionId &&
            (expected == AgentTab.CHAT || expected == AgentTab.AGENT)

    internal fun matchesConversationDestination(expected: AgentTab, current: AgentTab, renderedSessionId: String): Boolean =
        ownsConversationDestination(expected, current, renderedSessionId) &&
            isAgentMode == (expected == AgentTab.AGENT) && !requiresComposerModeReview

    internal fun canSubmitConversationDestination(
        expected: AgentTab,
        current: AgentTab,
        renderedSessionId: String,
        agentRunning: Boolean,
        agentModelBlocked: Boolean
    ): Boolean = matchesConversationDestination(expected, current, renderedSessionId) &&
        !agentRunning && !isStreaming && !isModelLoading && !historyInteractionBlocked &&
        (if (expected == AgentTab.AGENT) !agentModelBlocked && pendingAttachments.isEmpty() else historyLoaded)

    var isStreaming by mutableStateOf(false)
    internal var activeReplyId: String? = null
        private set
    var isModelLoading by mutableStateOf(false)
    var isAgentMode by mutableStateOf(false)
    var showSessionSwitcher by mutableStateOf(false)
    var showParametersSheet by mutableStateOf(false)
    var contextWindowSize by mutableStateOf(AppSettings.DEFAULT_CONTEXT_WINDOW_SIZE)
    var activeEngineContextLimit by mutableStateOf(0)
    var activeModelMaxContext by mutableStateOf(0)
    var maxOutputTokens by mutableStateOf(AppSettings.DEFAULT_MAX_OUTPUT_TOKENS)
    var kvCacheQuant by mutableStateOf(AppSettings.DEFAULT_KV_CACHE_QUANT)
    var chatTemperature by mutableStateOf(AppSettings.DEFAULT_CHAT_TEMPERATURE)
    var chatSystemPrompt by mutableStateOf(AppSettings.DEFAULT_CHAT_SYSTEM_PROMPT)
    var contextWarning by mutableStateOf<String?>(null)

    // The unique assistant placeholder is the reply generation. Main-thread
    // callbacks must own it before changing either its text or the busy flag.
    internal fun beginStreamingReply(message: ChatMessage) {
        check(!isStreaming && message.isStreaming)
        activeReplyId = message.id
        isStreaming = true
        messages.add(message)
    }

    internal fun ownedStreamingReplyIndex(id: String): Int =
        if (isStreaming && activeReplyId == id) messages.indexOfFirst { it.id == id && it.isStreaming }
        else -1

    internal fun finishStreamingReply(
        id: String,
        replace: (ChatMessage) -> ChatMessage = { it }
    ): Boolean {
        val index = ownedStreamingReplyIndex(id)
        if (index < 0) return false
        messages[index] = replace(messages[index]).copy(isStreaming = false, isThinking = false)
        activeReplyId = null
        isStreaming = false
        return true
    }

    val cachedEstimatedUsedTokens: Int by derivedStateOf {
        estimatedUsedTokens()
    }

    fun estimatedUsedTokens(): Int {
        val sysTok = PromptFormatter.estimateTokens(chatSystemPrompt)
        val msgTok = messages
            .filter { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }
            .sumOf { PromptFormatter.estimateTokens(it.content) + 8 }
        val attachTok = pendingAttachments.sumOf {
            PromptFormatter.estimateTokens(it.extractedText.orEmpty())
        }
        return sysTok + msgTok + attachTok
    }
}

internal fun chatHistoryLoadingLabel(isArabic: Boolean): String =
    if (isArabic) "جارٍ تحميل سجل المحادثات. يمكنك كتابة مسودة الآن." else "Loading chat history. You can write a draft now."
