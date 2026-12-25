package com.silentexec.android.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModel
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.ModelSelectionStamp
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.nlp.LiteRtLmRuntime
import com.silentexec.android.nlp.GgufFileStamp
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.runAllRuntimeCleanupSteps
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelDownloader
import com.silentexec.android.net.ModelImportCleanupException
import com.silentexec.android.net.installNewModelFile
import com.silentexec.android.net.requireModelImportActive
import java.io.File
import java.io.InputStream
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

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
    private var composerRestoreAttempted = false

    // A retained VM is authoritative during Activity recreation. A fresh VM
    // restores the prior visible composer once before processing launch intents.
    internal fun restoreComposerOnce(savedDraft: String?, savedAgentMode: Boolean? = null,
                                     savedModeReview: Boolean = false,
                                     savedTabName: String? = null) {
        if (composerRestoreAttempted) return
        composerRestoreAttempted = true
        if (savedDraft != null && !chatState.acceptComposerText(savedDraft)) {
            chatState.reportComposerRestoreRejected()
        }
        if (savedAgentMode != null) {
            chatState.isAgentMode = savedAgentMode
        }
        restoredNavigationTab(savedTabName, savedAgentMode)?.let { uiState.activeTab = it }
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
    var activeAgentJob: Job? = null
    internal val agentModelWork = AgentModelWork(runtimeOwner::reserve, runtimeOwner::isExclusiveBusy)
    internal val chatModelWork = AgentModelWork(runtimeOwner::reserve)
    var activeChatJob: Job? = null
    private val voiceRuntimeTransition = AtomicReference<ExclusiveVoiceRuntimeTransition?>()

    /**
     * Future explicit offline voice admission, never called by the current UI.
     * Reserve on main before dispatch so existing Chat/Agent prechecks cannot
     * race a worker reservation. No ASR model, asset or native voice is loaded.
     * The eventual voice caller must separately verify both pinned assets,
     * foreground permission and explicit user choice, cancel on Activity
     * pause/recreation, then prepare on its
     * owning worker and attest actual voice cleanup on that same worker.
     */
    @androidx.annotation.MainThread
    internal fun reserveExclusiveVoiceRuntime(explicitOptIn: Boolean): ExclusiveVoiceRuntimeTransition? {
        if (!explicitOptIn || Looper.myLooper() != Looper.getMainLooper() || !hasRuntimeAdmission()) return null
        if (agentModelWork.blocksRuntimeMutation(
                uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, chatModelWork
            ) || activeAgentJob?.isActive == true || activeChatJob?.isActive == true) return null
        val lease = runtimeOwner.reserveExclusive() ?: return null
        lateinit var transition: ExclusiveVoiceRuntimeTransition
        transition = ExclusiveVoiceRuntimeTransition(
            work = lease,
            releaseResidentRuntimes = {
                runCatching {
                    check(Looper.myLooper() != Looper.getMainLooper()) { "Voice runtime preparation requires a worker" }
                    // Both cleanup operations attempted even if one fails.
                    // Only the existing synchronous native/SDK release
                    // contracts plus empty model/context state authorize a handoff.
                    runAllRuntimeCleanupSteps(
                        {
                            llamaEngine.releaseForBackendSwitch().getOrThrow()
                            check(llamaEngine.hasConfirmedExclusiveRelease()) { "GGUF release could not be confirmed" }
                        },
                        {
                            liteRtLmRuntime.releaseForBackendSwitch().getOrThrow()
                            check(liteRtLmRuntime.hasConfirmedExclusiveRelease()) { "LiteRT release could not be confirmed" }
                        }
                    )
                }
            },
            onFinished = { voiceRuntimeTransition.compareAndSet(transition, null) }
        )
        if (!voiceRuntimeTransition.compareAndSet(null, transition)) {
            transition.cancel()
            return null
        }
        // A concurrent final retirement may have occurred between reserve
        // and publication. Do not expose a stale preparation to the caller.
        if (!hasRuntimeAdmission()) {
            transition.cancel()
            return null
        }
        return transition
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

    // Main-thread owner admission. Only the actual worker retains the URI,
    // using the application resolver and the existing temporary picker grant.
    // The optional stream seam is for deterministic synthetic-copy tests.
    internal fun startModelImport(
        context: Context,
        uri: Uri,
        selection: ModelSelectionStamp,
        openInputForTest: (() -> InputStream)? = null
    ): Boolean {
        if (!hasRuntimeAdmission() || agentModelWork.blocksRuntimeMutation(
                uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, chatModelWork
            )) return false
        val appContext = context.applicationContext ?: return false
        val request = modelImport.begin(selection) ?: return false
        val lease = CompletableDeferred<Unit>()
        if (!agentModelWork.track(lease)) {
            modelImport.discardUnstarted(request)
            return false
        }
        fun finish(outcome: RetainedModelImport.Outcome) {
            // Main handoff happens after the blocking copy truly returns.
            lease.complete(Unit)
            if (hasRuntimeAdmission() && outcome is RetainedModelImport.Outcome.Installed) modelInventoryRevision++
            modelImport.complete(request, outcome)
        }
        try {
            val downloader = modelDownloader(appContext)
            thread(name = "model-import") {
                val outcome = runCatching<RetainedModelImport.Outcome> {
                    requireModelImportActive(request::isCancelled)
                    val resolver = appContext.contentResolver
                    var displayName = "imported_model.gguf"
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) displayName = cursor.getString(idx) ?: displayName
                        }
                    }
                    val filename = File(displayName).name
                    val lower = filename.lowercase(Locale.ROOT)
                    require(lower.endsWith(".gguf") || lower.endsWith(".litertlm") || lower.endsWith(".task")) {
                        "Unsupported model file"
                    }
                    val open = openInputForTest ?: {
                        checkNotNull(resolver.openInputStream(uri)) { "Unable to read selected file" }
                    }
                    val dest = if (ModelCatalog.isAraReasonGguf(filename)) {
                        downloader.importAraReasonModel(filename.trim(), request::isCancelled, open)
                    } else {
                        installNewModelFile(downloader.modelsDir, filename, request::isCancelled, open)
                    }
                    val stamp = checkNotNull(GgufFileStamp.read(dest)) { "Installed model is unavailable" }
                    RetainedModelImport.Outcome.Installed(request, dest, stamp)
                }.getOrElse { failure ->
                    RetainedModelImport.Outcome.Failed(request, failure is ModelImportCleanupException)
                }
                // No Activity callback. If the main looper is shutting down,
                // release the already-returned worker lease without UI work.
                if (!downloadHandler.post { finish(outcome) }) lease.complete(Unit)
            }
        } catch (_: Throwable) {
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
                // Admission is already closed; current worker leases remain
                // held until their real return, not just UI cancellation.
                // No new Activity can acquire while the real transfer drains.
                val exclusiveWasHeld = runtimeOwner.isExclusiveBusy()
                voiceRuntimeTransition.get()?.cancel()
                activeDownloads.forEach { retainedDownloader?.cancel(it) }
                modelImport.retire()
                val engine = activeEngine
                activeEngine = null
                runCatching { activeAgentJob?.cancel() }
                activeAgentJob = null
                runCatching { activeChatJob?.cancel() }
                activeChatJob = null
                runCatching { engine?.cancel() }
                // An exclusive worker already drained ordinary LLM work.
                // Do not race its synchronous release with another native call.
                if (!exclusiveWasHeld) {
                    runCatching { llamaEngine.cancel() }
                    runCatching { liteRtLmRuntime.cancel() }
                }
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

/** Tracks execution and cleanup that can outlive a stopped task's UI. */
internal class AgentModelWork(
    private val reserve: (() -> AutoCloseable?)?,
    private val exclusiveRuntimeBusy: () -> Boolean
) {
    // Preserve all existing ordinary constructors, including trailing-lambda
    // tests/callers where the single lambda is the worker reservation.
    constructor(reserve: (() -> AutoCloseable?)? = null) : this(reserve, { false })

    private val lock = Any()
    private val outstanding = mutableSetOf<Job>()

    /** Reserve the actual worker before dispatching it. */
    fun track(job: Job): Boolean {
        val lease: AutoCloseable?
        synchronized(lock) {
            if (job in outstanding) return true
            lease = reserve?.invoke()
            if (reserve != null && lease == null) return false
            outstanding.add(job)
        }
        job.invokeOnCompletion {
            synchronized(lock) { outstanding.remove(job) }
            lease?.close()
        }
        return true
    }

    // Cancellation is not drain. Keep the reservation until completion runs.
    fun hasOutstandingWork(): Boolean = synchronized(lock) { outstanding.isNotEmpty() }

    // Diagnostic admission and Agent admission are called from the main
    // thread. The tracked work also survives UI Stop and Activity recreation.
    fun blocksDiagnostic(agentRunning: Boolean): Boolean =
        agentRunning || hasOutstandingWork() || exclusiveRuntimeBusy()

    fun blocksRuntimeMutation(agentRunning: Boolean, chatBusy: Boolean, chatWork: AgentModelWork): Boolean =
        blocksDiagnostic(agentRunning) || chatBusy || chatWork.hasOutstandingWork()

    fun blocksAraReasonSelection(filename: String, agentRunning: Boolean): Boolean =
        ModelCatalog.isAraReasonGguf(filename) && (agentRunning || hasOutstandingWork() || exclusiveRuntimeBusy())
}
