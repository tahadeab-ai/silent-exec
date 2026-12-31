package com.silentexec.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.UnreadableTaskRecovery
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.PlanStep
import com.silentexec.android.net.OtaManifest
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.ModelReleaseItem
import java.util.UUID
import java.util.Locale

enum class AgentTab {
    CHAT,
    AGENT,
    MODELS,
    SETTINGS
}

internal enum class ModelsSection(val labelEn: String, val labelAr: String) {
    INSTALLED("Installed", "مثبّتة"),
    DISCOVER("Discover", "استكشاف"),
    PROVIDERS("Providers", "المزوّدون");

    val tag get() = "models_section_${name.lowercase(Locale.ROOT)}"
}

internal enum class ProviderFeedbackKind {
    NOTICE, NEEDS_TEST, TESTING, INVALID_CONFIG, TEST_FAILED, TEST_PASSED,
    CANCELLED, ACTIVATED, ACTIVATION_FAILED
}

private data class ProviderFeedback(val kind: ProviderFeedbackKind, val message: String)

internal fun AgentCompletionSource.displayLabel(isArabic: Boolean): String = when (this) {
    AgentCompletionSource.SEARCH_ENTERED ->
        if (isArabic) "أُدخل الاسم في البحث، راجع النتائج في واتساب" else "Search entered · Check matches in WhatsApp"
    AgentCompletionSource.APP_VISIBLE ->
        if (isArabic) "تم التحقق من التطبيق المفتوح" else "Foreground app verified"
    AgentCompletionSource.LAUNCH_PREVIEW ->
        if (isArabic) "محاكاة فقط، لم يتم فتح التطبيق" else "Preview only · No app was opened"
    AgentCompletionSource.MODEL_REPORTED ->
        if (isArabic) "أعلن النموذج الانتهاء؛ النتيجة غير مؤكدة" else "Model reported completion; result unverified"
    AgentCompletionSource.VERIFIED_REPLY ->
        if (isArabic) "الرد المحلي جاهز" else "Local reply ready"
    AgentCompletionSource.SIMULATED_REPLY ->
        if (isArabic) "رد تجريبي، لم يُنفّذ إجراء حقيقي" else "Simulated reply; no real action taken"
}

sealed interface TraceItem {
    val id: String

    data class UserGoal(
        override val id: String = UUID.randomUUID().toString(),
        val text: String
    ) : TraceItem

    data class Observation(
        override val id: String = UUID.randomUUID().toString(),
        val step: Int,
        val packageName: String,
        val elementCount: Int,
        val screenChanged: Boolean?,
        val elapsedMs: Long? = null,
        val technicalDetails: String? = null
    ) : TraceItem

    data class Reasoning(
        override val id: String = UUID.randomUUID().toString(),
        val step: Int,
        val thought: String,
        val actionWire: String,
        val target: String,
        val elapsedMs: Long? = null,
        val technicalDetails: String? = null
    ) : TraceItem

    data class ActionResult(
        override val id: String = UUID.randomUUID().toString(),
        val step: Int,
        val success: Boolean,
        val message: String,
        val elapsedMs: Long? = null,
        val technicalDetails: String? = null
    ) : TraceItem

    data class Confirmation(
        override val id: String = UUID.randomUUID().toString(),
        val step: Int,
        val command: ActionCommand,
        val reason: String,
        val resolved: Boolean = false,
        val approved: Boolean? = null,
        val tookOver: Boolean = false,
        val onRespond: (Boolean) -> Unit
    ) : TraceItem

    data class Summary(
        override val id: String = UUID.randomUUID().toString(),
        val text: String,
        val stepsTaken: Int,
        val source: AgentCompletionSource = AgentCompletionSource.MODEL_REPORTED
    ) : TraceItem

    data class Error(
        override val id: String = UUID.randomUUID().toString(),
        val message: String,
        val technicalDetails: String? = null,
        val step: Int = 0
    ) : TraceItem
}

data class TakeOverPromptState(
    val step: Int,
    val title: String,
    val reason: String,
    val onApprove: () -> Unit,
    val onTakeOver: () -> Unit,
    val onCancel: () -> Unit
)

data class ModelCardState(
    val release: ModelReleaseItem,
    val isDownloaded: Boolean,
    val isActive: Boolean,
    val status: DownloadStatus? = null,
    val progressPercent: Int = 0,
    val speedMBps: Double = 0.0,
    val etaSeconds: Long = 0L,
    val errorMessage: String? = null
)

class AgentUiState {
    private var selectedTab by mutableStateOf(AgentTab.CHAT)
    internal var modelsSection by mutableStateOf(ModelsSection.INSTALLED)

    var activeTab: AgentTab
        get() = selectedTab
        set(value) {
            if (selectedTab == value) return
            // Ordinary entry always starts at the local inventory. Explicit
            // setup uses openProviderSetup() rather than a transient UI event.
            if (value == AgentTab.MODELS) modelsSection = ModelsSection.INSTALLED
            selectedTab = value
        }

    internal fun openProviderSetup(needsTestMessage: String) {
        activeTab = AgentTab.MODELS
        modelsSection = ModelsSection.PROVIDERS
        // Missing persisted Cloud receipt is not evidence that the current
        // editable draft is untested. Keep its current verified result or
        // pending budget notice; stale in-flight tests never verify this draft.
        // Draft edits already clear feedback, so a non-null result is current.
        // Preserve a real failure or incomplete result as well as a passed test.
        if (providerFeedback == null && !canActivateProvider && !isTestingCurrentProviderDraft) {
            setProviderFeedback(ProviderFeedbackKind.NEEDS_TEST, needsTestMessage)
        }
    }

    var isArabic by mutableStateOf(true)
    var themeMode by mutableStateOf(ThemeMode.SYSTEM)
    var executionMode by mutableStateOf(ExecutionMode.SILENT)
    var fastRouterEnabled by mutableStateOf(true)

    var activeProviderLabel by mutableStateOf("Local GGUF")
    private var providerFeedback by mutableStateOf<ProviderFeedback?>(null)
    // Keep the localized text contract for existing consumers, with one
    // backing snapshot for its typed status and message.
    var connectionTestMessage: String?
        get() = providerFeedback?.message
        set(value) {
            providerFeedback = value?.let { ProviderFeedback(ProviderFeedbackKind.NOTICE, it) }
        }
    internal val providerFeedbackKind: ProviderFeedbackKind?
        get() = providerFeedback?.kind

    internal fun setProviderFeedback(kind: ProviderFeedbackKind, message: String) {
        providerFeedback = ProviderFeedback(kind, message)
    }

    var isTestingConnection by mutableStateOf(false)
        private set
    internal var storedCloudVerified by mutableStateOf(false)
    internal var storedCloudModel by mutableStateOf("")
    internal var providerDraftRevision by mutableStateOf(0L)
        private set
    internal var providerDiscoveryRevision by mutableStateOf(0L)
        private set
    private var verifiedProviderRevision by mutableStateOf<Long?>(null)
    internal val canActivateProvider: Boolean
        get() = !isTestingConnection && verifiedProviderRevision == providerDraftRevision

    private var presetDraft by mutableStateOf("GEMINI")
    private var baseDraft by mutableStateOf("https://generativelanguage.googleapis.com/v1beta/openai")
    private var modelDraft by mutableStateOf("")
    private var keyDraft by mutableStateOf("")
    // Owned by the retained session ViewModel's UI state, never its saved-state Bundle.
    // A fresh owner reloads stored values; a replaced Activity keeps the exact
    // unsaved draft, test ticket/revision, feedback and editable credentials.
    private var providerDraftHydrated = false

    internal fun hydrateProviderDraftOnce(preset: String, base: String, model: String, key: String) {
        if (providerDraftHydrated) return
        // Keep the existing setter order and invalidation rules: the last
        // assignment supplies only the key belonging to this stored endpoint.
        selectedPresetId = preset
        apiBaseUrl = base
        apiModel = model
        apiKey = key
        providerDraftHydrated = true
    }

    var selectedPresetId: String
        get() = presetDraft
        set(value) {
            if (presetDraft == value) return
            presetDraft = value
            keyDraft = "" // Never carry credentials into another provider.
            invalidateProviderDraft(discoveryChanged = true)
        }
    var apiBaseUrl: String
        get() = baseDraft
        set(value) {
            if (baseDraft == value) return
            baseDraft = value
            keyDraft = "" // Re-enter explicitly for a different endpoint.
            invalidateProviderDraft(discoveryChanged = true)
        }
    var apiModel: String
        get() = modelDraft
        set(value) {
            if (modelDraft == value) return
            modelDraft = value
            invalidateProviderDraft(discoveryChanged = false)
        }
    var apiKey: String
        get() = keyDraft
        set(value) {
            if (keyDraft == value) return
            keyDraft = value
            invalidateProviderDraft(discoveryChanged = true)
        }

    private fun invalidateProviderDraft(discoveryChanged: Boolean) {
        providerDraftRevision++
        if (discoveryChanged) providerDiscoveryRevision++
        verifiedProviderRevision = null
        connectionTestMessage = null
    }

    internal data class ProviderTestTicket internal constructor(val sequence: Long, val revision: Long)
    private var providerTestSequence = 0L
    private var activeProviderTest: ProviderTestTicket? = null
    internal val isTestingCurrentProviderDraft: Boolean
        get() = isTestingConnection && activeProviderTest?.revision == providerDraftRevision

    internal fun beginProviderTest(): ProviderTestTicket? {
        if (isTestingConnection) return null
        verifiedProviderRevision = null
        connectionTestMessage = null
        isTestingConnection = true
        return ProviderTestTicket(++providerTestSequence, providerDraftRevision).also { activeProviderTest = it }
    }

    internal fun completeProviderTest(ticket: ProviderTestTicket, success: Boolean): Boolean {
        if (activeProviderTest != ticket) return false
        activeProviderTest = null
        isTestingConnection = false
        if (ticket.revision != providerDraftRevision) return false
        verifiedProviderRevision = if (success) ticket.revision else null
        return true
    }

    var accessibilityEnabled by mutableStateOf(false)
    var shizukuAuthorized by mutableStateOf(false)
    var shizukuInstalled by mutableStateOf(false)
    var shizukuRunning by mutableStateOf(false)
    var overlayEnabled by mutableStateOf(false)
    var batteryUnrestricted by mutableStateOf(false)
    var notificationsEnabled by mutableStateOf(false)
    var microphoneEnabled by mutableStateOf(false)
    var showPermissionsHub by mutableStateOf(false)
    var resumableTask by mutableStateOf<PersistedTaskState?>(null)
    internal var unreadableCheckpoint by mutableStateOf<UnreadableTaskRecovery?>(null)
    var developerDebugOverlay by mutableStateOf(false)

    var executionEngine by mutableStateOf("llama.cpp")
    var inferenceSource by mutableStateOf(InferenceSource.OFFLINE)
    var activeModelFile by mutableStateOf("")
    var thinkingModeEnabled by mutableStateOf(false)
    var safeModeEnabled by mutableStateOf(true)
    var strictGbnfGrammar by mutableStateOf(false)
    var showEngineSwitcherSheet by mutableStateOf(false)
    var hasCrashLogBanner by mutableStateOf(false)
    var diagnosticReportPreview by mutableStateOf("")
    var thinkingElapsedSeconds by mutableStateOf<Int?>(null)
    var bridgeHost by mutableStateOf("")
    var bridgePort by mutableStateOf("8765")
    var bridgeToken by mutableStateOf("")

    var composerText by mutableStateOf("")
    var isRunning by mutableStateOf(false)
    var currentPhase by mutableStateOf<AgentPhase?>(null)
    var runningSessionId by mutableStateOf<String?>(null)
    var isListening by mutableStateOf(false)
    var activeTakeOverPrompt by mutableStateOf<TakeOverPromptState?>(null)

    var activeSessionId by mutableStateOf<String?>(null)
    private val sessionTraces = mutableMapOf<String, List<TraceItem>>()
    private val sessionPlanSteps = mutableMapOf<String, List<PlanStep>>()

    val planSteps = mutableStateListOf<PlanStep>()
    val traceItems = mutableStateListOf<TraceItem>()
    val models = mutableStateListOf<ModelCardState>()

    fun bindSession(sessionId: String) {
        activeSessionId = sessionId
    }

    fun switchSession(newSessionId: String) {
        activeSessionId?.let { currentId ->
            sessionTraces[currentId] = traceItems.toList()
            sessionPlanSteps[currentId] = planSteps.toList()
        }
        activeSessionId = newSessionId
        traceItems.clear()
        planSteps.clear()
        sessionTraces[newSessionId]?.let { traceItems.addAll(it) }
        sessionPlanSteps[newSessionId]?.let { planSteps.addAll(it) }
    }

    /** Main-thread only. Runtime trace callbacks belong to the session that admitted the run. */
    internal fun ownsRunTrace(originSessionId: String): Boolean =
        isRunning && runningSessionId == originSessionId

    internal fun appendRunTrace(originSessionId: String, item: TraceItem) {
        mutateRunTraces(originSessionId) { add(item) }
    }

    internal fun resolveRunConfirmation(originSessionId: String, id: String, approved: Boolean) {
        mutateRunTraces(originSessionId) {
            val index = indexOfFirst { it.id == id }
            val item = getOrNull(index) as? TraceItem.Confirmation
            if (item != null && !item.resolved) this[index] = item.copy(resolved = true, approved = approved)
        }
    }

    /** Terminal events cannot leave an actionable confirmation on a retired run. */
    internal fun dismissRunConfirmations(originSessionId: String) {
        mutateRunTraces(originSessionId) {
            for (index in indices) {
                val item = this[index]
                if (item is TraceItem.Confirmation && !item.resolved) {
                    this[index] = item.copy(resolved = true, approved = false)
                }
            }
        }
    }

    private fun mutateRunTraces(originSessionId: String, update: MutableList<TraceItem>.() -> Unit) {
        if (!ownsRunTrace(originSessionId)) return
        if (activeSessionId == originSessionId) {
            traceItems.update()
        } else {
            // Switch stores the visible origin's snapshot before showing another
            // conversation. Update only that saved origin, not the visible list.
            val traces = sessionTraces[originSessionId].orEmpty().toMutableList()
            traces.update()
            sessionTraces[originSessionId] = traces.toList()
        }
    }

    internal fun updateRunPlan(originSessionId: String, update: MutableList<PlanStep>.() -> Unit) {
        if (!ownsRunTrace(originSessionId)) return
        if (activeSessionId == originSessionId) {
            planSteps.update()
        } else {
            val plan = sessionPlanSteps[originSessionId].orEmpty().toMutableList()
            plan.update()
            sessionPlanSteps[originSessionId] = plan.toList()
        }
    }

    internal fun canDeleteTraceSession(sessionId: String): Boolean =
        !ownsRunTrace(sessionId)

    fun clearSession(sessionId: String) {
        sessionTraces.remove(sessionId)
        sessionPlanSteps.remove(sessionId)
        if (activeSessionId == sessionId) {
            traceItems.clear()
            planSteps.clear()
        }
    }

    fun clearAllSessions() {
        sessionTraces.clear()
        sessionPlanSteps.clear()
        traceItems.clear()
        planSteps.clear()
    }

    var isCheckingUpdate by mutableStateOf(false)
    var updateMessage by mutableStateOf<String?>(null)
    var availableRelease by mutableStateOf<OtaManifest?>(null)
    var updateReady by mutableStateOf(false)
    var updateCleanupRequired by mutableStateOf(false)
    var autoUpdateDiscovery by mutableStateOf(false)
    var updateDownloadProgress by mutableStateOf<Int?>(null)
}
