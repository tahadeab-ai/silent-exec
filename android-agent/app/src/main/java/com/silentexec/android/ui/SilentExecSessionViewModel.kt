package com.silentexec.android.ui

import androidx.lifecycle.ViewModel
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.nlp.LiteRtLmRuntime
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.runAllRuntimeCleanupSteps
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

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
    internal val agentModelWork = AgentModelWork(runtimeOwner::reserve)
    internal val chatModelWork = AgentModelWork(runtimeOwner::reserve)
    var activeChatJob: Job? = null
    // A blocking file move may finish after its Activity is recreated.
    internal var legacyMigrationJob: Job? = null

    internal var onClearedHookForTest: (() -> Unit)? = null

    fun handleActivityDestroy(isChangingConfigurations: Boolean) {
        if (isChangingConfigurations) return
        runtimeOwner.retire(
            cancelOwnedWork = {
                // Admission is already closed; current worker leases remain
                // held until their real return, not just UI cancellation.
                val engine = activeEngine
                activeEngine = null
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
                runCatching {
                    CrashDiagnosticStore.recordEvent("RUNTIME_RETIRE", if (result.isSuccess)
                        "Session runtime released" else "Session runtime release failed; restart required")
                }
                onClearedHookForTest?.invoke()
            }
        )
    }

    override fun onCleared() {
        drawerFilter.close()
        drawerFilterExecutor.shutdownNow()
        super.onCleared()
        handleActivityDestroy(isChangingConfigurations = false)
    }
}

/** Tracks execution and cleanup that can outlive a stopped task's UI. */
internal class AgentModelWork(private val reserve: (() -> AutoCloseable?)? = null) {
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
        agentRunning || hasOutstandingWork()

    fun blocksRuntimeMutation(agentRunning: Boolean, chatBusy: Boolean, chatWork: AgentModelWork): Boolean =
        blocksDiagnostic(agentRunning) || chatBusy || chatWork.hasOutstandingWork()

    fun blocksAraReasonSelection(filename: String, agentRunning: Boolean): Boolean =
        ModelCatalog.isAraReasonGguf(filename) && (agentRunning || hasOutstandingWork())
}
