package com.silentexec.android.ui

import androidx.lifecycle.ViewModel
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.nlp.LiteRtLmRuntime
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lifecycle-aware session ViewModel that survives screen rotations (`isChangingConfigurations`)
 * so active GGUF/LiteRT-LM models, streaming replies, and agent runs are never torn down on rotate.
 */
class SilentExecSessionViewModel : ViewModel() {
    val uiState = AgentUiState()
    val chatState = ChatUiState()
    val llamaEngine = OnDeviceLlamaEngine()
    val liteRtLmRuntime = LiteRtLmRuntime()

    private val _agentStateFlow = MutableStateFlow(uiState)
    val agentStateFlow: StateFlow<AgentUiState> = _agentStateFlow.asStateFlow()

    var activeEngine: AgentOrchestrator? = null
    var activeAgentJob: Job? = null
    var activeChatJob: Job? = null

    internal var onClearedHookForTest: (() -> Unit)? = null

    fun handleActivityDestroy(isChangingConfigurations: Boolean) {
        if (!isChangingConfigurations) {
            activeAgentJob?.cancel()
            activeAgentJob = null
            activeEngine?.cancel()
            llamaEngine.unload()
            onClearedHookForTest?.invoke()
        }
    }

    override fun onCleared() {
        super.onCleared()
        handleActivityDestroy(isChangingConfigurations = false)
    }
}
