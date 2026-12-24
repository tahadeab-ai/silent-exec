package com.silentexec.android.ui

import androidx.lifecycle.ViewModel
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.nlp.LiteRtLmRuntime
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Retains session state and model instances across Activity recreation.
 * Activity-owned agent jobs stop on recreation and are not automatically replayed.
 */
class SilentExecSessionViewModel : ViewModel() {
    val uiState = AgentUiState()
    val chatState = ChatUiState()
    val llamaEngine = OnDeviceLlamaEngine()
    val liteRtLmRuntime = LiteRtLmRuntime()

    private val _agentStateFlow = MutableStateFlow(uiState)
    val agentStateFlow: StateFlow<AgentUiState> = _agentStateFlow.asStateFlow()

    private val _filteredDrawerSessions = MutableStateFlow<List<ChatSession>>(emptyList())
    val filteredDrawerSessions: StateFlow<List<ChatSession>> = _filteredDrawerSessions.asStateFlow()
    private val drawerFilterExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "drawer-filter").apply { isDaemon = true }
    }

    fun updateDrawerSessions(sessions: List<ChatSession>, query: String) {
        val snapshot = sessions.toList()
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            _filteredDrawerSessions.value = snapshot
            return
        }
        drawerFilterExecutor.execute {
            _filteredDrawerSessions.value = snapshot.filter {
                it.title.lowercase().contains(q) ||
                    it.messages.any { m -> m.content.lowercase().contains(q) }
            }
        }
    }

    var activeEngine: AgentOrchestrator? = null
    var activeAgentJob: Job? = null
    internal val agentModelWork = AgentModelWork()
    internal val chatModelWork = AgentModelWork()
    var activeChatJob: Job? = null
    // A blocking file move may finish after its Activity is recreated.
    internal var legacyMigrationJob: Job? = null

    internal var onClearedHookForTest: (() -> Unit)? = null

    fun handleActivityDestroy(isChangingConfigurations: Boolean) {
        if (!isChangingConfigurations) {
            activeAgentJob?.cancel()
            activeAgentJob = null
            activeEngine?.cancel()
            llamaEngine.cancel()
            llamaEngine.unload()
            onClearedHookForTest?.invoke()
        }
    }

    override fun onCleared() {
        super.onCleared()
        handleActivityDestroy(isChangingConfigurations = false)
    }
}

/** Tracks execution and cleanup that can outlive a stopped task's UI. */
internal class AgentModelWork {
    private val outstanding = ConcurrentHashMap.newKeySet<Job>()

    fun track(job: Job) {
        outstanding.add(job)
        job.invokeOnCompletion { outstanding.remove(job) }
    }

    // isActive becomes false at cancellation, before synchronous work has drained.
    fun hasOutstandingWork(): Boolean = outstanding.any { !it.isCompleted }

    // Diagnostic admission and Agent admission are called from the main
    // thread. The tracked work also survives UI Stop and Activity recreation.
    fun blocksDiagnostic(agentRunning: Boolean): Boolean =
        agentRunning || hasOutstandingWork()

    fun blocksRuntimeMutation(agentRunning: Boolean, chatBusy: Boolean, chatWork: AgentModelWork): Boolean =
        blocksDiagnostic(agentRunning) || chatBusy || chatWork.hasOutstandingWork()

    fun blocksAraReasonSelection(filename: String, agentRunning: Boolean): Boolean =
        ModelCatalog.isAraReasonGguf(filename) && (agentRunning || outstanding.isNotEmpty())
}
