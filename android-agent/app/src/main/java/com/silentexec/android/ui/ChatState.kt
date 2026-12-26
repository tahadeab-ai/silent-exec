package com.silentexec.android.ui

import android.content.Context
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ChatAttachment
import com.silentexec.android.nlp.PromptFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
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
    val isStreaming: Boolean = false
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

    fun loadSessions(context: Context?): List<ChatSession> {
        if (context == null) return emptyList()
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText()
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<ChatSession>>(raw)
        }.getOrDefault(emptyList())
    }

    fun saveSessions(context: Context?, sessions: List<ChatSession>) {
        if (context == null) return
        runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val cleaned = sessions.take(30).map { session ->
                session.copy(
                    messages = session.messages.map { it.copy(isStreaming = false) }
                )
            }
            file.writeText(json.encodeToString(cleaned))
        }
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
    @Volatile
    private var latestSnapshot: T? = null

    fun schedule(snapshot: T) {
        synchronized(lock) {
            latestSnapshot = snapshot
            pendingTask?.cancel(false)
            pendingTask = executor.schedule({
                val toWrite = synchronized(lock) {
                    val s = latestSnapshot
                    latestSnapshot = null
                    pendingTask = null
                    s
                }
                if (toWrite != null) writer(toWrite)
            }, debounceMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    fun flushNow() {
        val toWrite = synchronized(lock) {
            pendingTask?.cancel(false)
            pendingTask = null
            val s = latestSnapshot
            latestSnapshot = null
            s
        }
        if (toWrite != null && !executor.isShutdown) {
            executor.execute { writer(toWrite) }
        }
    }

    fun shutdown() {
        flushNow()
        executor.shutdown()
    }
}

class ChatUiState {
    var activeSessionId by mutableStateOf(UUID.randomUUID().toString())
    val sessions = mutableStateListOf<ChatSession>()
    val messages = mutableStateListOf<ChatMessage>()
    // History belongs to the retained VM. A new launcher starts a blank chat;
    // Android saved-instance restoration may reopen the exact prior selection.
    internal var historyLoaded by mutableStateOf(false)
        private set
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
        if (historyLoaded) return false
        historyLoaded = true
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
