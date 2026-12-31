package com.silentexec.android.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.snapshotFlow
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.ModelSelectionStamp
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.StrictClickFixtureEvidence
import com.silentexec.android.exec.StrictClickFixtureProfile
import com.silentexec.android.exec.StrictMainActionCommand
import java.util.concurrent.atomic.AtomicReference
import com.silentexec.android.nlp.LiteRtLmRuntime
import com.silentexec.android.nlp.GgufFileStamp
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.runAllRuntimeCleanupSteps
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelDownloader
import com.silentexec.android.net.ModelImportCleanupException
import com.silentexec.android.net.ModelImportTransferGate
import com.silentexec.android.net.StagedModelImport
import com.silentexec.android.net.stageModelImport
import com.silentexec.android.net.supportedLocalModelFilename
import com.silentexec.android.net.requireModelImportActive
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

data class DrawerFilterState(
    val source: List<ChatSession> = emptyList(),
    val query: String = "",
    val matches: List<ChatSession>? = null
)

/**
 * Retains session state and model instances across Activity recreation.
 * Activity-owned agent jobs stop on recreation and are not automatically replayed.
 */
class SilentExecSessionViewModel : ViewModel() {
    val uiState = AgentUiState()
    val chatState = ChatUiState()
    internal val pendingIncomingDraft = PendingIncomingDraft()

    /** Retained load ownership prevents an old Activity callback from racing an explicit retry/reset. */
    internal fun loadChatHistory(context: Context, retry: Boolean = false) {
        if (!chatState.beginHistoryLoad(retry)) return
        val app = context.applicationContext
        val future = try { ChatHistoryStore.queueLoad(app) }
            catch (_: Exception) { chatState.markHistoryLoadFailed(); return }
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) { runCatching { future.get() } }
            loaded.fold(
                onSuccess = { publishLoadedHistory(app, it) },
                onFailure = { chatState.markHistoryLoadFailed() }
            )
        }
    }

    internal fun preserveUnreadableHistoryAndStartFresh(context: Context) {
        if (!chatState.beginHistoryRecovery()) return
        val app = context.applicationContext
        val future = try { ChatHistoryStore.queueRecovery(app) }
            catch (_: Exception) { chatState.markHistoryRecoveryFailed(); return }
        viewModelScope.launch {
            val recovered = withContext(Dispatchers.IO) { runCatching { future.get() } }
            recovered.fold(
                onSuccess = {
                    publishLoadedHistory(app, it.sessions)
                    if (it.startedFresh) chatState.markHistoryRecoveredFresh()
                },
                onFailure = { chatState.markHistoryRecoveryFailed() }
            )
        }
    }

    private fun publishLoadedHistory(app: Context, history: List<ChatSession>) {
        val previousChatId = chatState.activeSessionId
        val pendingHistoryWrites = chatState.hydrateHistory(history,
            allowRestore = !uiState.isRunning && uiState.traceItems.isEmpty())
        if (previousChatId != chatState.activeSessionId) uiState.switchSession(chatState.activeSessionId)
        if (pendingHistoryWrites) scheduleChatHistory(app)
    }

    /** Ordinary writes share the retained owner and receive an exact, generation-fenced result. */
    internal fun scheduleChatHistory(context: Context) {
        if (!chatState.historyLoaded) return
        val app = context.applicationContext
        val snapshot = chatState.sessions.toList()
        val generation = chatState.beginHistorySave()
        try {
            ChatHistoryStore.saver(app).schedule(snapshot) { result ->
                val failure = result.exceptionOrNull()?.let { error ->
                    if (error is HistorySnapshotTooLargeException) HistorySaveFailure.TOO_LARGE
                    else HistorySaveFailure.UNCONFIRMED
                }
                // Compose state belongs to the retained main-thread owner.
                // A retired VM is cancelled; a newer write/clear fences old results.
                viewModelScope.launch { chatState.finishHistorySave(generation, failure) }
            }
        } catch (_: Exception) {
            chatState.finishHistorySave(generation, HistorySaveFailure.UNCONFIRMED)
        }
    }

    /** Retained across Activity recreation; the path-owned writer also survives VM retirement. */
    internal fun clearChatHistory(context: Context) {
        if (!chatState.beginHistoryClear()) return
        // Queue the exact deletion on main, before another owner can queue its load.
        val deletion = try {
            ChatHistoryStore.saver(context.applicationContext).writeNow(emptyList())
        } catch (_: Exception) {
            chatState.finishHistoryClear(success = false)
            return
        }
        viewModelScope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching { deletion.get() }.isSuccess
            }
            // No reference to the requesting Activity. This retained owner
            // publishes success only after the disk writer's verification.
            chatState.finishHistoryClear(success)
            if (success) {
                uiState.clearAllSessions()
                uiState.bindSession(chatState.activeSessionId)
            }
        }
    }
    private var composerRestoreAttempted = false

    // A retained VM is authoritative during Activity recreation. A fresh VM
    // restores the prior visible composer once before processing launch intents.
    internal fun restoreComposerOnce(savedDraft: String?, savedAgentMode: Boolean? = null,
                                     savedModeReview: Boolean = false,
                                     savedTabName: String? = null,
                                     savedModelsSectionName: String? = null) {
        if (composerRestoreAttempted) return
        composerRestoreAttempted = true
        if (savedDraft != null && !chatState.acceptComposerText(savedDraft)) {
            chatState.reportComposerRestoreRejected()
        }
        if (savedAgentMode != null) {
            chatState.isAgentMode = savedAgentMode
        }
        restoredNavigationTab(savedTabName, savedAgentMode)?.let { uiState.activeTab = it }
        if (uiState.activeTab == AgentTab.MODELS) {
            ModelsSection.entries.firstOrNull { it.name == savedModelsSectionName }?.let { uiState.modelsSection = it }
        }
        // A legacy non-empty draft has no trustworthy routing mode. Never infer
        // Chat (possibly cloud) or Agent; require an explicit user selection.
        if (savedModeReview || (savedAgentMode == null && !savedDraft.isNullOrBlank())) {
            chatState.requireComposerModeReview()
        }
    }
    val llamaEngine = OnDeviceLlamaEngine()
    val liteRtLmRuntime = LiteRtLmRuntime()
    private val runtimeOwner = SessionRuntimeOwner(SessionProcessRuntime.gate, SessionProcessRuntime.cleanupExecutor)

    internal fun tryAcquireRuntimeOwner(): Boolean = runtimeOwner.tryAcquire()
    internal fun hasRuntimeAdmission(): Boolean = runtimeOwner.isActive()

    private val _agentStateFlow = MutableStateFlow(uiState)
    val agentStateFlow: StateFlow<AgentUiState> = _agentStateFlow.asStateFlow()

    private val _drawerFilterState = MutableStateFlow(DrawerFilterState())
    val drawerFilterState: StateFlow<DrawerFilterState> = _drawerFilterState.asStateFlow()
    private val drawerFilterExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "drawer-filter").apply { isDaemon = true }
    }

    private val drawerFilter = LatestQueryFilter<ChatSession>(
        executor = drawerFilterExecutor,
        matches = { session, query ->
            session.title.lowercase().contains(query) ||
                session.messages.any { it.content.lowercase().contains(query) }
        },
        publish = { _drawerFilterState.value = _drawerFilterState.value.copy(matches = it) },
        onSubmitted = { sessions, query -> _drawerFilterState.value = DrawerFilterState(sessions, query) }
    )

    fun updateDrawerSessions(sessions: List<ChatSession>, query: String) {
        drawerFilter.submit(sessions, query)
    }

    var activeEngine: AgentOrchestrator? = null
    // Exact retained strict-route identity; never reused by legacy runs.
    internal var strictMainActionEngine: AgentOrchestrator? = null
    internal val strictMainFixtureEvidence = AtomicReference<StrictClickFixtureEvidence?>(null)
    internal val strictMainFixtureStopAdmitted = java.util.concurrent.atomic.AtomicBoolean(false)
    internal val strictMainFixtureStopTerminal = java.util.concurrent.atomic.AtomicBoolean(false)
    internal val strictMainPreparationEngine = AtomicReference<AgentOrchestrator?>(null)
    internal val strictMainFixtureRetirement = AtomicReference<Boolean?>(null)
    private val pendingStrictFixtureHold = AtomicReference<StrictMainFixturePreparationHold?>(null)
    internal val activeStrictFixtureHold = AtomicReference<StrictMainFixturePreparationHold?>(null)

    /** Only the signed disposable synthetic profile can arm a one-shot hold. */
    internal fun armStrictMainPreparationHoldForTest(context: Context, exactDraft: String): StrictMainFixturePreparationHold? {
        if (!StrictClickFixtureProfile.enabled(context) || !hasRuntimeAdmission() ||
            activeEngine != null || agentModelWork.hasOutstandingWork() || activeStrictFixtureHold.get() != null ||
            chatState.composerText != exactDraft || StrictMainActionCommand.parse(exactDraft) == null) return null
        val hold = StrictMainFixturePreparationHold(exactDraft)
        return hold.takeIf { pendingStrictFixtureHold.compareAndSet(null, it) }
    }

    internal fun takeStrictMainPreparationHold(context: Context, exactDraft: String): StrictMainFixturePreparationHold? =
        if (StrictClickFixtureProfile.enabled(context)) pendingStrictFixtureHold.getAndSet(null)?.takeIf { it.matches(exactDraft) } else null

    internal fun discardStrictMainPreparationHold() { pendingStrictFixtureHold.set(null) }
    internal fun reserveStrictMainActionCancel(engine: AgentOrchestrator): AutoCloseable? =
        if (activeEngine === engine && strictMainActionEngine === engine) runtimeOwner.reserve() else null
    var activeAgentJob: Job? = null
    internal val agentModelWork = AgentModelWork(runtimeOwner::reserve)
    internal val chatModelWork = AgentModelWork(runtimeOwner::reserve)
    var activeChatJob: Job? = null
    // Explicit notes have one retained, bounded IO lane. They are not a
    // cancellable Activity-owned generation: a disk save may commit while a
    // cancellation is pending, and must not be silently replayed.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val noteIo = Dispatchers.IO.limitedParallelism(1)
    private data class NoteHistoryWrite(val generation: Long, val future: Future<Unit>)

    /** Main-thread admission. No file read, serialization, or await here. */
    internal fun submitExplicitLocalNote(context: Context, raw: String, ar: Boolean): Boolean {
        if (!hasRuntimeAdmission() || !chatState.historyLoaded || chatState.isAgentMode ||
            chatState.requiresComposerModeReview || chatState.pendingAttachments.isNotEmpty() ||
            chatState.isStreaming || chatState.isModelLoading || chatModelWork.hasOutstandingWork() ||
            agentModelWork.blocksDiagnostic(uiState.isRunning) || !SkillRegistry.isExplicitNoteCommand(raw)) return false

        // The writer stores only its first 30 entries. Do not claim a
        // durable admission from an existing origin outside that prefix.
        if (chatState.sessions.indexOfFirst { it.id == chatState.activeSessionId } >= 30) return false
        val app = context.applicationContext
        val request = ExplicitNoteChatReceipt.create(chatState.activeSessionId, raw.trim(), ar)
        var admissionWrite: NoteHistoryWrite? = null
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            // A process death may leave an unconfirmed receipt, never a false
            // success. Once running, keep ownership until blocking work and
            // ordered terminal history admission resolve; do not auto-retry.
            withContext(NonCancellable) {
                val admitted = awaitNoteHistory(admissionWrite)
                val live = originNoteMessages(request)
                val result = if (!admitted || !hasRuntimeAdmission() ||
                    live == null || !request.owns(request.originSessionId, live)) {
                    notRunNote(ar)
                } else {
                    withContext(noteIo) {
                        try {
                            // The reservation drains blocking work; it does
                            // not grant a retired owner new disk dispatch.
                            if (!hasRuntimeAdmission()) notRunNote(ar)
                            else SkillRegistry.resolveExplicitLocalNote(app, raw, ar)
                                ?: unconfirmedNote(ar)
                        } catch (_: Exception) {
                            unconfirmedNote(ar)
                        }
                    }
                }
                // A retired owner still holds this job's runtime reservation;
                // the successor cannot acquire before its ordered write is
                // queued. Never resurrect an origin deleted/cleared meanwhile.
                val current = originNoteMessages(request)
                val completed = current?.let {
                    request.complete(request.originSessionId, it, result.text, result.succeeded)
                }
                if (completed != null) {
                    updateNoteOrigin(request.originSessionId, completed)
                    awaitNoteHistory(queueNoteHistory(app))
                }
            }
        }
        if (!chatModelWork.track(job)) {
            job.cancel()
            return false
        }
        chatState.messages.add(request.user)
        chatState.messages.add(request.pending)
        updateNoteOrigin(request.originSessionId, chatState.messages.toList())
        // Queue submission only. writeNow performs the verified disk write on
        // ChatHistoryStore's serialized writer, and the future is awaited on IO.
        // Queue synchronously before navigation or another writer can overtake.
        admissionWrite = queueNoteHistory(app)
        job.start()
        return true
    }

    private fun notRunNote(ar: Boolean) = SkillRegistry.LocalChatResult(
        "memory_notes",
        if (ar) "لم تُنفّذ الملاحظة؛ تعذر تأكيد سجل الطلب أو انتهت ملكية المحادثة."
        else "Note command was not run: request history or conversation ownership could not be confirmed.",
        false
    )

    private fun unconfirmedNote(ar: Boolean) = SkillRegistry.LocalChatResult(
        "memory_notes",
        if (ar) "تعذر تأكيد تنفيذ الملاحظة. ابحث قبل إعادة الحفظ."
        else "Note outcome could not be confirmed. Search before retrying a save.",
        false
    )

    private fun originNoteMessages(request: ExplicitNoteChatReceipt): List<ChatMessage>? {
        if (!chatState.historyLoaded) return null
        return if (chatState.activeSessionId == request.originSessionId) chatState.messages.toList()
        else chatState.sessions.firstOrNull { it.id == request.originSessionId }?.messages
    }

    private fun updateNoteOrigin(sessionId: String, messages: List<ChatMessage>) {
        if (chatState.activeSessionId == sessionId) {
            chatState.messages.clear()
            chatState.messages.addAll(messages)
        }
        val index = chatState.sessions.indexOfFirst { it.id == sessionId }
        val title = chatState.sessions.getOrNull(index)?.title ?: messages
            .firstOrNull { it.role == ChatRole.USER }?.content?.take(42)?.trim()
            ?.ifEmpty { "New Chat" } ?: "New Chat"
        val updated = ChatSession(sessionId, title, System.currentTimeMillis(), messages)
        // Preserve the established ordering/retention policy and avoid
        // moving an older existing session into the retained prefix.
        if (index >= 0) chatState.sessions[index] = updated
        else chatState.sessions.add(0, updated)
    }

    private fun queueNoteHistory(app: Context): NoteHistoryWrite? {
        if (!chatState.historyLoaded) return null
        val generation = chatState.beginHistorySave()
        return try {
            NoteHistoryWrite(generation, ChatHistoryStore.saver(app).writeNow(chatState.sessions.toList()))
        } catch (_: Exception) {
            chatState.finishHistorySave(generation, HistorySaveFailure.UNCONFIRMED)
            null
        }
    }

    private suspend fun awaitNoteHistory(write: NoteHistoryWrite?): Boolean {
        if (write == null) return false
        val failure = withContext(noteIo) {
            try {
                write.future.get(15, TimeUnit.SECONDS)
                null
            } catch (error: Exception) {
                val cause = (error as? ExecutionException)?.cause ?: error
                if (cause is HistorySnapshotTooLargeException) HistorySaveFailure.TOO_LARGE
                else HistorySaveFailure.UNCONFIRMED
            }
        }
        chatState.finishHistorySave(write.generation, failure)
        return failure == null
    }

    // Downloader controls and the actual blocking worker share this retained
    // owner. No network worker or callback retains an Activity or view.
    private var retainedDownloader: ModelDownloader? = null
    private val activeDownloads = mutableSetOf<String>()
    private val downloadHandler by lazy { Handler(Looper.getMainLooper()) }
    internal var modelInventoryRevision = 0L

    internal fun modelDownloader(context: Context): ModelDownloader =
        retainedDownloader ?: ModelDownloader(context.applicationContext).also { retainedDownloader = it }

    internal fun isDownloadActive(filename: String): Boolean = filename in activeDownloads

    internal fun pauseModelDownload(filename: String) {
        if (!hasRuntimeAdmission() || !isDownloadActive(filename)) return
        retainedDownloader?.pause(filename)
        updateDownloadCard(filename) { it.copy(status = DownloadStatus.PAUSED, speedMBps = 0.0, etaSeconds = 0L) }
    }

    internal fun cancelModelDownload(filename: String) {
        if (!hasRuntimeAdmission()) return
        retainedDownloader?.cancel(filename)
        // Keep the live card and reservation until the real worker exits.
        // Cancelling an already paused/failed card can clear its controls.
        if (!isDownloadActive(filename)) {
            updateDownloadCard(filename) { it.copy(status = null, errorMessage = null, progressPercent = 0, speedMBps = 0.0, etaSeconds = 0L) }
        }
    }

    private fun updateDownloadCard(filename: String, transform: (ModelCardState) -> ModelCardState) {
        modelInventoryRevision++
        val idx = uiState.models.indexOfFirst { it.release.filename == filename }
        if (idx >= 0) uiState.models[idx] = transform(uiState.models[idx])
    }

    // Caller is the current admitted Activity on main. Callback is permitted
    // only for legacy, non-pinned auto-activation and must not retain Activity.
    internal fun startModelDownload(
        context: Context,
        model: ModelCardState,
        onLegacyInstalled: () -> Unit = {}
    ): Boolean {
        val downloader = modelDownloader(context)
        val filename = model.release.filename
        val pinned = model.release.expectedSha256 != null
        if (!hasRuntimeAdmission() || activeDownloads.isNotEmpty() ||
            (pinned && downloader.isPinnedDownloadInProgress(filename))) return false
        val lease = CompletableDeferred<Unit>()
        if (!agentModelWork.track(lease)) return false
        activeDownloads.add(filename)
        downloader.resume(filename)
        updateDownloadCard(filename) {
            it.copy(status = DownloadStatus.DOWNLOADING, progressPercent = 0, speedMBps = 0.0, etaSeconds = 0L, errorMessage = null)
        }
        fun finish(result: Result<java.io.File>) {
            // Posted regardless of admission, including after final retirement.
            // The worker has returned before releasing its actual reservation.
            activeDownloads.remove(filename)
            lease.complete(Unit)
            if (!hasRuntimeAdmission()) return
            result.fold(
                onSuccess = {
                    updateDownloadCard(filename) {
                        it.copy(isDownloaded = true, status = null, progressPercent = 100,
                            speedMBps = 0.0, etaSeconds = 0L, errorMessage = null)
                    }
                    if (!pinned && !downloader.isCancelled(filename) && !downloader.isPaused(filename)) onLegacyInstalled()
                },
                onFailure = { error ->
                    updateDownloadCard(filename) {
                        it.copy(
                            status = when {
                                downloader.isCancelled(filename) -> null
                                downloader.isPaused(filename) -> DownloadStatus.PAUSED
                                else -> DownloadStatus.ERROR
                            },
                            isDownloaded = downloader.isModelDownloaded(filename),
                            progressPercent = if (downloader.isCancelled(filename)) 0 else it.progressPercent,
                            speedMBps = 0.0, etaSeconds = 0L,
                            errorMessage = if (downloader.isCancelled(filename) || downloader.isPaused(filename)) null else error.message
                        )
                    }
                }
            )
        }
        try {
            thread(name = "gguf-download") {
                val result = runCatching {
                    downloader.downloadPreparedModelItemWithState(model.release) { state ->
                        downloadHandler.post {
                            if (!hasRuntimeAdmission() || !isDownloadActive(filename) ||
                                downloader.isCancelled(filename) || downloader.isPaused(filename)) return@post
                            val percent = if (state.totalBytes > 0) ((state.downloadedBytes * 100) / state.totalBytes).toInt().coerceIn(0, 100) else 0
                            updateDownloadCard(filename) {
                                // Only the worker return can publish terminal
                                // status or release controls/ownership.
                                it.copy(
                                    status = if (state.status == DownloadStatus.COMPLETED) DownloadStatus.VERIFYING else state.status,
                                    progressPercent = percent, speedMBps = state.speedMBps,
                                    etaSeconds = state.etaSeconds, errorMessage = null
                                )
                            }
                        }
                    }.getOrThrow()
                }
                downloadHandler.post { finish(result) }
            }
        } catch (failure: Throwable) {
            finish(Result.failure(failure))
        }
        return true
    }

    private val modelImport = RetainedModelImport()
    internal val modelImportOutcome = modelImport.outcome
    internal fun isModelImportCleanupBlocked(): Boolean = modelImport.isCleanupBlocked()

    internal fun isModelImportTransferBusy(): Boolean = ModelImportTransferGate.isOccupied()

    /** Main-thread-only slot. Never owns a runtime lease while waiting. */
    private class PreparedImportWait(val request: RetainedModelImport.Request, val discard: () -> Unit) {
        var job: Job? = null
    }
    private var preparedImportWait: PreparedImportWait? = null
    private val _modelImportWaiting = MutableStateFlow(false)
    internal val modelImportWaiting = _modelImportWaiting.asStateFlow()
    private var modelImportWaitingNoticeShown = false

    internal fun takeModelImportWaitingNotice(): Boolean {
        val wait = preparedImportWait ?: return false
        if (!hasRuntimeAdmission() || !modelImport.isCurrent(wait.request) || modelImportWaitingNoticeShown) return false
        modelImportWaitingNoticeShown = true
        return true
    }

    private fun discardPreparedImportWait(expected: PreparedImportWait) {
        if (preparedImportWait !== expected) return
        preparedImportWait = null
        _modelImportWaiting.value = false
        expected.job?.cancel()
        expected.discard()
    }

    // Provider access is deliberately NOT admitted as native/runtime work.
    // It can hang in query/open/read indefinitely, but it owns only a unique
    // private .part file. Promotion to the models directory is a separate,
    // current-owner main-thread decision followed by a real install lease.
    internal fun startModelImport(
        context: Context,
        uri: Uri,
        selection: ModelSelectionStamp,
        displayNameForTest: (() -> String)? = null,
        openInputForTest: (() -> InputStream)? = null
    ): Boolean {
        if (!hasRuntimeAdmission() || agentModelWork.blocksRuntimeMutation(
                uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, chatModelWork
            )) return false
        val appContext = context.applicationContext ?: return false
        val request = modelImport.begin(selection) ?: return false
        modelImportWaitingNoticeShown = false
        if (!ModelImportTransferGate.tryEnter()) {
            modelImport.discardUnstarted(request)
            return false
        }

        fun finish(outcome: RetainedModelImport.Outcome) {
            if (hasRuntimeAdmission() && outcome is RetainedModelImport.Outcome.Installed) modelInventoryRevision++
            modelImport.complete(request, outcome)
        }

        fun discardPrepared(staged: StagedModelImport): RetainedModelImport.Outcome.Failed {
            val cleanupFailed = runCatching { staged.discard() }.isFailure
            return RetainedModelImport.Outcome.Failed(request, cleanupFailed)
        }

        fun admitInstall(downloader: ModelDownloader, staged: StagedModelImport) {
            // Serialized with retirement and normal runtime admission on main.
            // A retired stage callback never gets a lease or touches a target.
            if (!hasRuntimeAdmission() || !modelImport.isCurrent(request)) {
                finish(discardPrepared(staged))
                return
            }
            if (agentModelWork.blocksRuntimeMutation(
                    uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, chatModelWork
                )) {
                // Preserve the one exact sealed stage when a task begins
                // during transfer. Wait for actual runtime/UI idle events, not
                // a polling loop or a native lease. The StateFlows replay
                // their current values even if work ended before subscription.
                check(preparedImportWait == null)
                val wait = PreparedImportWait(request) { finish(discardPrepared(staged)) }
                preparedImportWait = wait
                _modelImportWaiting.value = true
                val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        combine(
                            snapshotFlow { uiState.isRunning || chatState.isStreaming || chatState.isModelLoading },
                            agentModelWork.outstandingState,
                            chatModelWork.outstandingState
                        ) { uiBusy, agentBusy, chatBusy -> !uiBusy && !agentBusy && !chatBusy }
                            .first { it }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Completion below discards the exact unpromoted slot.
                        return@launch
                    }
                    if (preparedImportWait === wait) {
                        preparedImportWait = null
                        _modelImportWaiting.value = false
                        // Recheck current owner, request and actual runtime
                        // state on main before taking the install lease.
                        admitInstall(downloader, staged)
                    }
                }
                wait.job = job
                job.invokeOnCompletion {
                    // Covers collector cancellation even before it starts.
                    // A successful promotion has already removed this slot.
                    downloadHandler.post { discardPreparedImportWait(wait) }
                }
                if (!job.start()) discardPreparedImportWait(wait)
                return
            }
            val lease = CompletableDeferred<Unit>()
            if (!agentModelWork.track(lease)) {
                finish(discardPrepared(staged))
                return
            }
            fun installed(outcome: RetainedModelImport.Outcome) {
                // Preserve ownership until the actual model-directory worker returns.
                lease.complete(Unit)
                finish(outcome)
            }
            try {
                thread(name = "model-import-install") {
                    val outcome = runCatching<RetainedModelImport.Outcome> {
                        try {
                            val dest = downloader.publishPreparedImport(staged, request::isCancelled)
                            val stamp = checkNotNull(GgufFileStamp.read(dest)) { "Installed model is unavailable" }
                            RetainedModelImport.Outcome.Installed(request, dest, stamp)
                        } finally {
                            staged.discard()
                        }
                    }.getOrElse { RetainedModelImport.Outcome.Failed(request, it is ModelImportCleanupException) }
                    if (!downloadHandler.post { installed(outcome) }) lease.complete(Unit)
                }
            } catch (_: Throwable) {
                installed(discardPrepared(staged))
            }
        }

        try {
            val downloader = modelDownloader(appContext)
            thread(name = "model-import-transfer") {
                val prepared = try {
                    runCatching {
                        requireModelImportActive(request::isCancelled)
                        val resolver = appContext.contentResolver
                        val displayName = displayNameForTest?.invoke() ?: run {
                            var name = "imported_model.gguf"
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                                if (cursor.moveToFirst()) {
                                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                    if (idx >= 0) name = cursor.getString(idx) ?: name
                                }
                            }
                            name
                        }
                        requireModelImportActive(request::isCancelled)
                        val filename = File(displayName).name
                        require(supportedLocalModelFilename(filename)) { "Unsupported model file" }
                        val open = openInputForTest ?: {
                            checkNotNull(resolver.openInputStream(uri)) { "Unable to read selected file" }
                        }
                        val staged = stageModelImport(downloader.modelsDir, filename, request::isCancelled, open)
                        try {
                            staged.requireUnchanged()
                            if (ModelCatalog.isAraReasonGguf(filename)) {
                                downloader.validateAraReasonStagedImport(staged.file, filename, request::isCancelled)
                            }
                            staged.requireUnchanged()
                            requireModelImportActive(request::isCancelled)
                            staged
                        } catch (failure: Throwable) {
                            staged.discard()
                            throw failure
                        }
                    }
                } finally {
                    // Even if the original Activity retired, don't free the
                    // single provider slot before actual transfer return.
                    ModelImportTransferGate.leave()
                }
                if (!downloadHandler.post {
                    prepared.fold(
                        onSuccess = { admitInstall(downloader, it) },
                        onFailure = { finish(RetainedModelImport.Outcome.Failed(request, it is ModelImportCleanupException)) }
                    )
                }) prepared.getOrNull()?.let { runCatching { it.discard() } }
            }
        } catch (_: Throwable) {
            ModelImportTransferGate.leave()
            finish(RetainedModelImport.Outcome.Failed(request, cleanupUncertain = false))
        }
        return true
    }

    internal fun takeModelImport(expected: RetainedModelImport.Outcome): RetainedModelImport.Outcome? =
        if (hasRuntimeAdmission()) modelImport.take(expected) else null

    // A blocking file move may finish after its Activity is recreated.
    internal var legacyMigrationJob: Job? = null

    internal var onClearedHookForTest: (() -> Unit)? = null

    fun handleActivityDestroy(isChangingConfigurations: Boolean) {
        if (isChangingConfigurations) return
        runtimeOwner.retire(
            cancelOwnedWork = {
                // Admission is already closed; real mutation/runtime leases
                // drain before a successor acquires. Isolated provider stages
                // are cancelled without holding native/runtime ownership.
                activeDownloads.forEach { retainedDownloader?.cancel(it) }
                modelImport.retire()
                preparedImportWait?.let { discardPreparedImportWait(it) }
                val engine = activeEngine
                activeEngine = null
                strictMainActionEngine = null
                strictMainPreparationEngine.set(null)
                pendingStrictFixtureHold.set(null)
                strictMainFixtureEvidence.set(null)
                runCatching { activeAgentJob?.cancel() }
                activeAgentJob = null
                runCatching { activeChatJob?.cancel() }
                activeChatJob = null
                runCatching { engine?.cancel() }
                runCatching { llamaEngine.cancel() }
                runCatching { liteRtLmRuntime.cancel() }
            },
            closeOwnedRuntimes = {
                runCatching {
                    runAllRuntimeCleanupSteps(
                        { llamaEngine.closeAfterOwnerDrain().getOrThrow() },
                        { liteRtLmRuntime.closeAfterOwnerDrain().getOrThrow() }
                    )
                }
            },
            completed = { result ->
                strictMainFixtureRetirement.set(result.isSuccess)
                runCatching {
                    CrashDiagnosticStore.recordEvent("RUNTIME_RETIRE", if (result.isSuccess)
                        "Session runtime released" else "Session runtime release failed; restart required")
                }
                onClearedHookForTest?.invoke()
            }
        )
    }

    override fun onCleared() {
        pendingIncomingDraft.clear()
        drawerFilter.close()
        drawerFilterExecutor.shutdownNow()
        super.onCleared()
        handleActivityDestroy(isChangingConfigurations = false)
    }
}

/**
 * Deliberate fixture-only timing barrier before native model loading.
 * It grants no consent, invokes no action, and can release only when the
 * real same-engine Stop was admitted. Timeout is a failed qualification.
 */
internal class StrictMainFixturePreparationHold(private val exactDraft: String) {
    internal fun matches(draft: String): Boolean = exactDraft == draft
    private val waiting = AtomicReference<AgentOrchestrator?>(null)
    private val release = java.util.concurrent.CountDownLatch(1)
    internal fun awaitStop(engine: AgentOrchestrator): Boolean {
        if (!waiting.compareAndSet(null, engine)) return false
        return release.await(20, java.util.concurrent.TimeUnit.SECONDS)
    }
    internal fun isWaiting(engine: AgentOrchestrator?): Boolean =
        engine != null && waiting.get() === engine && release.count == 1L
    internal fun releaseAfterAdmittedStop(engine: AgentOrchestrator) {
        if (waiting.get() === engine) release.countDown()
    }
}

/** Tracks execution and cleanup that can outlive a stopped task's UI. */
internal class AgentModelWork(private val reserve: (() -> AutoCloseable?)? = null) {
    private val lock = Any()
    private val outstanding = mutableSetOf<Job>()
    private val _outstandingState = MutableStateFlow(false)
    internal val outstandingState = _outstandingState.asStateFlow()

    /** Reserve the actual worker before dispatching it. */
    fun track(job: Job): Boolean {
        val lease: AutoCloseable?
        synchronized(lock) {
            if (job in outstanding) return true
            lease = reserve?.invoke()
            if (reserve != null && lease == null) return false
            outstanding.add(job)
            _outstandingState.value = true
        }
        job.invokeOnCompletion {
            try {
                lease?.close()
            } finally {
                synchronized(lock) {
                    outstanding.remove(job)
                    _outstandingState.value = outstanding.isNotEmpty()
                }
            }
        }
        return true
    }

    // Cancellation is not drain. Keep the reservation until completion runs.
    fun hasOutstandingWork(): Boolean = synchronized(lock) { outstanding.isNotEmpty() }

    // Diagnostic admission and Agent admission are called from the main
    // thread. The tracked work also survives UI Stop and Activity recreation.
    fun blocksDiagnostic(agentRunning: Boolean): Boolean =
        agentRunning || hasOutstandingWork()

    fun blocksRuntimeMutation(agentRunning: Boolean, chatBusy: Boolean, chatWork: AgentModelWork): Boolean =
        blocksDiagnostic(agentRunning) || chatBusy || chatWork.hasOutstandingWork()

    fun blocksAraReasonSelection(filename: String, agentRunning: Boolean): Boolean =
        ModelCatalog.isAraReasonGguf(filename) && (agentRunning || hasOutstandingWork())
}
