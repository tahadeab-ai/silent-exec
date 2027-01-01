package com.silentexec.android.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import android.os.SystemClock
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.core.content.ContextCompat
import com.silentexec.android.BuildConfig
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AttachmentExtractor
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachmentContext
import com.silentexec.android.core.ChatAttachmentEvidenceBatch
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.AgentPhaseJournal
import com.silentexec.android.core.AgentRuntimeKind
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.SkillManifest
import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.STRICT_GENERIC_REVIEW_GOAL
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.TaskCleanupRetry
import com.silentexec.android.core.TaskCleanupResult
import com.silentexec.android.core.TaskQuarantineResult
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.core.TokenBatcher
import com.silentexec.android.ui.components.CompactAgentStopBar
import com.silentexec.android.ui.components.CompactNavigationBar
import com.silentexec.android.ui.components.EngineSwitcherSheet
import com.silentexec.android.ui.components.ForegroundAgentApprovalDialog
import com.silentexec.android.ui.components.ForegroundAgentDecision
import com.silentexec.android.ui.components.PermissionsHubSheet
import com.silentexec.android.ui.components.SkillsManagerSheet
import com.silentexec.android.ui.components.VoiceModeOverlay
import com.silentexec.android.voice.VoiceController
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.exec.ExplicitLaunchBlock
import com.silentexec.android.exec.ExplicitAppIdentitySelector
import com.silentexec.android.exec.ExplicitAppIdentityResult
import com.silentexec.android.exec.LocalLauncherLookup
import com.silentexec.android.exec.LocalLauncherLookupRequest
import com.silentexec.android.exec.LocalLauncherReviewStamp
import com.silentexec.android.exec.ConfirmedExplicitAppLaunch
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.AgentAdmissionDiagnostics
import com.silentexec.android.exec.WhatsAppSearchPlanner
import com.silentexec.android.exec.YouTubeSearchHarness
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.CompoundIntentGuard
import com.silentexec.android.exec.PlanStepStatus
import com.silentexec.android.exec.ShizukuInputFallback
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.net.AppUpdater
import com.silentexec.android.net.OtaForegroundDiscovery
import com.silentexec.android.net.DownloadStatus
import com.silentexec.android.net.GitHubReleaseClient
import com.silentexec.android.net.ModelDownloader
import com.silentexec.android.net.ModelReleaseItem
import com.silentexec.android.net.localImportedModelReleases
import com.silentexec.android.net.AppUpdateStatus
import com.silentexec.android.net.UpdateFailure
import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ProviderFailure
import com.silentexec.android.nlp.ProviderFailureKind
import com.silentexec.android.nlp.providerErrorMessage
import com.silentexec.android.nlp.providerVerificationOutputLimit
import com.silentexec.android.nlp.verifyChatStream
import com.silentexec.android.nlp.KvCacheQuant
import com.silentexec.android.nlp.LiteRtLmRuntime
import com.silentexec.android.nlp.GgufFileStamp
import com.silentexec.android.nlp.LlamaCppRuntime
import com.silentexec.android.nlp.ModelPromptFamily
import com.silentexec.android.nlp.ModelRuntimeEngine
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.nlp.ProviderCatalog
import com.silentexec.android.nlp.ProviderPreset
import com.silentexec.android.nlp.RemoteOpenAiRuntime
import com.silentexec.android.nlp.RuntimeMessage
import com.silentexec.android.nlp.ChatThinkingPolicy
import com.silentexec.android.nlp.ChatReplyCompletionKind
import com.silentexec.android.nlp.ChatContextOverflowException
import com.silentexec.android.ui.screens.AgentScreen
import com.silentexec.android.ui.screens.ChatScreen
import com.silentexec.android.ui.screens.ConversationDrawerWidth
import com.silentexec.android.ui.screens.checkpointReviewOnlyNotice
import com.silentexec.android.ui.screens.strictGenericCheckpointReviewNotice
import com.silentexec.android.ui.screens.ModelsProvidersScreen
import com.silentexec.android.ui.screens.SettingsScreen
import com.silentexec.android.ui.theme.SilentExecTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private fun isUnknownExplicitLaunchShape(goal: String): Boolean =
    ExplicitAppIdentitySelector.preflight(goal, offline = true, interactive = true,
        fastEnabled = true, freshUserSend = true) == null

/**
 * New explicit launcher admission is a fresh-request policy only. An
 * authenticated pre-existing ordinary checkpoint keeps its existing generic
 * Resume path; review-only/model-free safeguards remain separate.
 */
internal fun shouldUseFreshExplicitLocalLaunchAdmission(
    goal: String,
    source: InferenceSource,
    mode: ExecutionMode,
    resumedTask: PersistedTaskState?,
    existingTypedRoute: Boolean
): Boolean =
    resumedTask == null && source == InferenceSource.OFFLINE &&
        mode != ExecutionMode.DRY_RUN && !existingTypedRoute &&
        isUnknownExplicitLaunchShape(goal)

/**
 * A drained one-shot launch may have settled storage after Stop detached its
 * UI owner. Read the current durable card only; never replay its terminal event.
 * A configuration replacement can retain the same session owner.
 */
internal fun refreshExplicitLaunchCheckpointAfterDrain(
    workerOwner: Any,
    currentOwner: Any?,
    currentActivityAdmitted: Boolean,
    hasActiveRun: Boolean,
    reloadCurrentStore: () -> Unit
): Boolean {
    if (workerOwner !== currentOwner || !currentActivityAdmitted || hasActiveRun) return false
    reloadCurrentStore()
    return true
}

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_TRIGGER_MIC = "com.silentexec.android.ACTION_TRIGGER_MIC"
        const val ACTION_EXECUTE_COMMAND = "com.silentexec.android.ACTION_EXECUTE_COMMAND"
        const val EXTRA_COMMAND = "extra_command"
        private const val STATE_INITIAL_DRAFT_HANDLED = "silentexec.initial_draft_handled"
        // Same user-visible composer state previously held by ChatScreen rememberSaveable.
        private const val STATE_COMPOSER_DRAFT = "silentexec.composer_draft"
        private const val STATE_INCOMING_REVIEW = "silentexec.incoming_review"
        private const val STATE_COMPOSER_AGENT_MODE = "silentexec.composer_agent_mode"
        private const val STATE_COMPOSER_MODE_REVIEW = "silentexec.composer_mode_review"
        private const val STATE_NAVIGATION_TAB = "silentexec.navigation_tab"
        private const val STATE_MODELS_SECTION = "silentexec.models_section"
        private const val STATE_ACTIVE_CHAT_ID = "silentexec.active_chat_id"

        @Volatile
        var activeInstance: MainActivity? = null
    }

    private lateinit var settings: AppSettings
    private lateinit var executor: AndroidActionExecutor
    private val modelDownloader: ModelDownloader get() = sessionVm.modelDownloader(applicationContext)
    private lateinit var appUpdater: AppUpdater
    private var appUpdateJob: Job? = null
    private var appUpdateAutomatic = false
    private var appUpdateConsent: AlertDialog? = null
    private lateinit var overlayController: LiveOverlayController
    private val releaseClient = GitHubReleaseClient()
    private val sessionVm: SilentExecSessionViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[SilentExecSessionViewModel::class.java]
    }
    private val llamaEngine: OnDeviceLlamaEngine get() = sessionVm.llamaEngine
    private val llamaRuntime by lazy { LlamaCppRuntime(llamaEngine) }
    private val liteRtLmRuntime: LiteRtLmRuntime get() = sessionVm.liteRtLmRuntime
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ownedActivityInitialized = false
    private var foregroundAgentApprovalVisible by mutableStateOf(false)

    // Callbacks queued before a final retirement cannot mutate the replacement
    // session or call native getters. Configuration recreation keeps the VM.
    private fun postOwned(update: () -> Unit) {
        mainHandler.post { if (sessionVm.hasRuntimeAdmission()) update() }
    }
    private val modelLoadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var voiceController: VoiceController? = null
    private var cloudAttachmentConfirmation: AlertDialog? = null
    private var incomingReviewDialog: AlertDialog? = null
    private var historyRecoveryConfirmation: AlertDialog? = null
    private var incomingReviewForeground = false

    // Ephemeral, owned by this Activity, never placed in a retained VM/Bundle.
    private class PendingLocalLaunchReview(
        val origin: LocalLauncherConfirmationScope,
        val request: LocalLauncherLookupRequest
    ) {
        val focusFence = LocalLauncherReviewFocusFence()
        var token: LocalLauncherConfirmation? = null
        var dialog: AlertDialog? = null
        var dialogFocusView: android.view.View? = null
        var dialogFocusListener: android.view.ViewTreeObserver.OnWindowFocusChangeListener? = null
        var work: Job? = null
        var watch: Job? = null
        var expiry: Job? = null
    }
    private var pendingLocalLaunchReview: PendingLocalLaunchReview? = null
    private var localLaunchMutationRevision by mutableStateOf(0L)
    private var localLaunchLookupWork: Job? = null
    private var activeExplicitLaunchConsent: AtomicBoolean? = null
    private var activeExplicitLaunchStop: AtomicBoolean? = null
    // Separate model-free app-open capability. Choice alone grants no execution authority.
    private var productLauncherChooser: ProductLauncherDraftChooser? = null
    private var productLauncherDraft by mutableStateOf<ProductLauncherDraftSelection?>(null)
    private var productAppOpenReview: ProductAppOpenReview.Controller? = null
    private var productAppOpenApproval by mutableStateOf<ProductAppOpenReview?>(null)
    private var activeProductOpenPermit: ProductAppOpenReview.Permit? = null
    private var productOpenTerminal: Pair<ProductAppOpenReview.Permit, AgentOrchestrator.ProductOpenOutcome>? = null
    private var productOpenHoldForTest: ProductChooserReadHold? = null
    private var productPostclaimHoldForTest: ProductChooserReadHold? = null
    // Only synthetic instrumentation may arm held reads/scroll monitoring.
    private var productQualificationEnabled = false
    private enum class ProductOpenNotice { NONE, PREREQUISITES, NEED_ANDROID, NEED_GOAL, NEED_MODE, NEED_SERVICE, BUSY, EXPIRED, UNAVAILABLE, STOPPING, NO_DISPATCH, OBSERVED, PARTIAL, CLEANUP_UNCERTAIN, PREVIOUS_PARTIAL, PREVIOUS_CLEANUP_UNCERTAIN }
    private var productOpenNotice by mutableStateOf(ProductOpenNotice.NONE)
    private var productNoticeSession: String? = null
    private var productNoticeRevision = -1L
    private var productNoticeGoal: String? = null
    private var productSelectionExpiry: Job? = null

    private fun setProductOpenNotice(notice: ProductOpenNotice,
                                     origin: LocalLauncherConfirmationScope? = null) {
        val session = origin?.sessionId ?: chatState.activeSessionId
        // Never overwrite an unresolved possible previous effect with an
        // ordinary preflight message. The explicit recovery flow owns review.
        if (productNoticeSession == session &&
            productOpenNotice in setOf(ProductOpenNotice.PARTIAL, ProductOpenNotice.CLEANUP_UNCERTAIN) &&
            notice !in setOf(ProductOpenNotice.PARTIAL, ProductOpenNotice.CLEANUP_UNCERTAIN) &&
            TaskStateStore.freshLocalLaunchAdmission(this) != FreshLocalLaunchAdmission.EMPTY) return
        productNoticeSession = session
        productNoticeRevision = origin?.mutationRevision ?: localLaunchMutationRevision
        productNoticeGoal = origin?.exactDraft ?: chatState.composerText
        productOpenNotice = notice
    }

    private fun currentProductOpenNotice(): ProductOpenNotice {
        if (productNoticeSession != chatState.activeSessionId) return ProductOpenNotice.NONE
        if (productNoticeRevision == localLaunchMutationRevision && productNoticeGoal == chatState.composerText)
            return productOpenNotice
        return when (productOpenNotice) {
            ProductOpenNotice.PARTIAL -> ProductOpenNotice.PREVIOUS_PARTIAL
            ProductOpenNotice.CLEANUP_UNCERTAIN -> ProductOpenNotice.PREVIOUS_CLEANUP_UNCERTAIN
            ProductOpenNotice.STOPPING -> if (activeProductOpenPermit != null) ProductOpenNotice.STOPPING else ProductOpenNotice.NONE
            else -> ProductOpenNotice.NONE
        }
    }

    private fun expireProductSelection(selection: ProductLauncherDraftSelection) {
        productSelectionExpiry?.cancel()
        productSelectionExpiry = lifecycleScope.launch {
            val remaining = (120_000L - (SystemClock.elapsedRealtime() - selection.staged.stagedAtMs)).coerceAtLeast(0L)
            delay(remaining)
            if (productLauncherDraft === selection) {
                cancelProductLauncherDraft()
                setProductOpenNotice(ProductOpenNotice.EXPIRED)
            }
        }
    }

    private fun cancelProductSelectionFromWorkspace() {
        cancelProductLauncherDraft()
        setProductOpenNotice(ProductOpenNotice.NONE)
    }

    private fun cancelProductLauncherDraft() {
        productSelectionExpiry?.cancel()
        productSelectionExpiry = null
        productAppOpenApproval = null
        productOpenHoldForTest = null
        productPostclaimHoldForTest = null
        productAppOpenReview?.cancel()
        productLauncherDraft = null
        productLauncherChooser?.cancel()
    }

    @androidx.annotation.VisibleForTesting
    internal fun enableProductReviewQualificationForTest(): Boolean {
        if (!BuildConfig.DEBUG || packageName != "com.silentexec.android.debug" ||
            Build.VERSION.SDK_INT != 31 || !Build.SUPPORTED_ABIS.contains("x86_64") ||
            !ownedActivityInitialized || !hasWindowFocus()) return false
        productQualificationEnabled = true
        return true
    }

    private fun openProductChooserFromWorkspace() {
        if (Build.VERSION.SDK_INT < 30) {
            setProductOpenNotice(ProductOpenNotice.NEED_ANDROID)
            return
        }
        if (activeProductOpenPermit != null || uiState.isRunning) return
        if (!openProductLauncherDraftChooser(monitorScrollForTest = productQualificationEnabled)) {
            setProductOpenNotice(when {
                chatState.composerText.isBlank() || chatState.composerText.length > 256 -> ProductOpenNotice.NEED_GOAL
                settings.inferenceSource != InferenceSource.OFFLINE ||
                    settings.executionMode != ExecutionMode.INTERACTIVE ||
                    !settings.fastRouterEnabled -> ProductOpenNotice.NEED_MODE
                SilentExecAccessibilityService.get() == null -> ProductOpenNotice.NEED_SERVICE
                sessionVm.agentModelWork.hasOutstandingWork() || uiState.isRunning -> ProductOpenNotice.BUSY
                else -> ProductOpenNotice.PREREQUISITES
            })
        } else setProductOpenNotice(ProductOpenNotice.NONE)
    }

    private fun openProductReviewFromWorkspace() {
        if (productLauncherChooser?.blocksAgent == true ||
            productAppOpenReview?.blocksAgent == true || productAppOpenApproval != null ||
            uiState.activeTab != AgentTab.AGENT || !hasWindowFocus()) return
        val selection = productLauncherDraft ?: return
        val controller = productAppOpenReview ?: ProductAppOpenReview.Controller(this, ::localLaunchScope,
            sessionVm.agentModelWork, { productLauncherDraft }, { uiState.activeTab == AgentTab.AGENT && pendingLocalLaunchReview == null &&
                productLauncherChooser?.blocksAgent != true && localLaunchLookupWork?.isCompleted != false },
            { uiState.isArabic }) { approval ->
                if (hasWindowFocus() && productLauncherDraft === approval.selection &&
                    approval.currentFor(localLaunchScope(), productLauncherDraft, SystemClock.elapsedRealtime())) {
                    productAppOpenApproval = approval
                    expireProductSelection(approval.selection)
                }
            }.also { productAppOpenReview = it }
        if (!controller.open(selection)) {
            cancelProductLauncherDraft()
            setProductOpenNotice(ProductOpenNotice.UNAVAILABLE)
        }
    }

    /** Genuine workspace Open after distinct actual positive review. */
    private fun openApprovedProductAppFromWorkspace() {
        if (activeProductOpenPermit != null ||
            productLauncherChooser?.blocksAgent == true || productAppOpenReview?.blocksAgent == true ||
            uiState.activeTab != AgentTab.AGENT || !hasWindowFocus() ||
            !sessionVm.hasRuntimeAdmission() || sessionVm.agentModelWork.hasOutstandingWork()) return
        val approval = productAppOpenApproval ?: return
        val permit = approval.issueOpenPermit(localLaunchScope(), productLauncherDraft,
            this, sessionVm, SystemClock.elapsedRealtime()) ?: run {
                cancelProductLauncherDraft()
                setProductOpenNotice(ProductOpenNotice.UNAVAILABLE)
                return
            }
        // No model engine, generic runner or action executor supplied.
        val engine = AgentOrchestrator(settings = settings, context = this, productOpenOnly = true)
        val workerOwner = sessionVm
        val originSession = chatState.activeSessionId
        val result = AtomicReference<AgentOrchestrator.ProductOpenOutcome?>(null)
        val testHold = productOpenHoldForTest
        val postclaimHold = productPostclaimHoldForTest
        productOpenHoldForTest = null
        productPostclaimHoldForTest = null
        productOpenTerminal = null
        productSelectionExpiry?.cancel()
        productSelectionExpiry = null
        setProductOpenNotice(ProductOpenNotice.NONE)
        productAppOpenApproval = null
        productLauncherDraft = null
        activeProductOpenPermit = permit
        activeEngine = engine
        uiState.isRunning = true
        uiState.runningSessionId = originSession
        uiState.currentPhase = AgentPhase.OBSERVING
        val job = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            // Isolated qualification only: actual counted worker can be held
            // before any platform read or launch admission. No fake action.
            testHold?.holdWithoutQuery()
            result.set(engine.runProductOpenObserve(permit, workerOwner, postclaimHold?.let { hold ->
                { hold.holdWithoutQuery() }
            }))
        }
        if (!workerOwner.agentModelWork.track(job)) {
            permit.revoke(); job.cancel()
            activeProductOpenPermit = null; activeEngine = null
            uiState.isRunning = false; uiState.runningSessionId = null; uiState.currentPhase = null
            setProductOpenNotice(ProductOpenNotice.NO_DISPATCH)
            return
        }
        activeAgentJob = job
        job.invokeOnCompletion {
            mainHandler.post {
                // The exact retained worker has really completed. Do not
                // publish an old result into a replacement Activity/engine.
                if (activeInstance === this && !isDestroyed && workerOwner === sessionVm &&
                    workerOwner.hasRuntimeAdmission() && activeProductOpenPermit === permit &&
                    activeEngine === engine && uiState.runningSessionId == originSession) {
                    val terminal = result.get() ?: AgentOrchestrator.ProductOpenOutcome.REVIEW_ONLY
                    productOpenTerminal = permit to terminal
                    if (chatState.activeSessionId == originSession) setProductOpenNotice(when (terminal) {
                        AgentOrchestrator.ProductOpenOutcome.NO_DISPATCH -> ProductOpenNotice.NO_DISPATCH
                        AgentOrchestrator.ProductOpenOutcome.APP_OBSERVED -> ProductOpenNotice.OBSERVED
                        AgentOrchestrator.ProductOpenOutcome.REVIEW_ONLY -> ProductOpenNotice.PARTIAL
                        AgentOrchestrator.ProductOpenOutcome.CLEANUP_UNCERTAIN -> ProductOpenNotice.CLEANUP_UNCERTAIN
                    }, permit.selection.origin)
                    activeProductOpenPermit = null
                    activeEngine = null; activeAgentJob = null
                    uiState.isRunning = false; uiState.runningSessionId = null; uiState.currentPhase = null
                    reloadInterruptedTask()
                    // No Finished event: this is an app observation, not
                    // execution or completion of the user's free goal.
                } else {
                    val current = activeInstance
                    if (current != null && !current.isDestroyed && current.sessionVm === workerOwner &&
                        workerOwner.hasRuntimeAdmission() && current.activeEngine == null)
                        current.reloadInterruptedTask()
                }
            }
        }
        if (!job.start()) {
            permit.revoke()
            job.cancel()
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun armProductOpenHoldForTest(hold: ProductChooserReadHold): Boolean {
        if (!productQualificationEnabled || !BuildConfig.DEBUG || packageName != "com.silentexec.android.debug" ||
            Build.VERSION.SDK_INT != 31 || !Build.SUPPORTED_ABIS.contains("x86_64") ||
            productOpenHoldForTest != null || productPostclaimHoldForTest != null ||
            productAppOpenApprovalForTest() == null) return false
        productOpenHoldForTest = hold
        return true
    }

    /** Only the exact owned signed synthetic launcher can hold after real APP_VISIBLE. */
    @androidx.annotation.VisibleForTesting
    internal fun armProductPostclaimHoldForTest(hold: ProductChooserReadHold): Boolean {
        val approval = productAppOpenApprovalForTest() ?: return false
        val identity = approval.selection.stamp.identity
        if (!BuildConfig.DEBUG || packageName != "com.silentexec.android.debug" ||
            Build.VERSION.SDK_INT != 31 || !Build.SUPPORTED_ABIS.contains("x86_64") ||
            productOpenHoldForTest != null || productPostclaimHoldForTest != null ||
            identity.packageName != "$packageName.test" ||
            identity.activityName != "com.silentexec.android.ProductChooserFixtureActivity") return false
        productPostclaimHoldForTest = hold
        return true
    }

    @androidx.annotation.VisibleForTesting
    internal fun productOpenOutcomeForTest(): AgentOrchestrator.ProductOpenOutcome? =
        if (productQualificationEnabled && !uiState.isRunning && !sessionVm.agentModelWork.hasOutstandingWork())
            productOpenTerminal?.second else null

    @androidx.annotation.VisibleForTesting
    internal fun productAppOpenApprovalForTest(): ProductAppOpenReview? = productAppOpenApproval?.takeIf {
        productQualificationEnabled && hasWindowFocus() &&
            it.currentFor(localLaunchScope(), productLauncherDraft, SystemClock.elapsedRealtime())
    }

    /** Synthetic fixture-only held-read seam, never used by an ordinary tap. */
    @androidx.annotation.VisibleForTesting
    internal fun openProductLauncherDraftChooserForTest(testHold: ProductChooserReadHold? = null): Boolean {
        if (!BuildConfig.DEBUG || packageName != "com.silentexec.android.debug" ||
            Build.VERSION.SDK_INT != 31 || !Build.SUPPORTED_ABIS.contains("x86_64")) return false
        return openProductLauncherDraftChooser(testHold, monitorScrollForTest = true)
    }

    private fun openProductLauncherDraftChooser(testHold: ProductChooserReadHold? = null,
                                                 monitorScrollForTest: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT < 30 || !ownedActivityInitialized || pendingLocalLaunchReview != null ||
            localLaunchLookupWork?.isCompleted == false || productLauncherChooser?.blocksAgent == true ||
            productAppOpenReview?.blocksAgent == true ||
            uiState.activeTab != AgentTab.AGENT ||
            !localLaunchScope().isEligible() || !hasWindowFocus()) return false
        productAppOpenApproval = null
        productLauncherDraft = null
        val controller = productLauncherChooser ?: ProductLauncherDraftChooser(
            this, ::localLaunchScope, sessionVm.agentModelWork, { uiState.activeTab == AgentTab.AGENT &&
                pendingLocalLaunchReview == null && localLaunchLookupWork?.isCompleted != false },
            { uiState.isArabic }) { result ->
                if (hasWindowFocus() && uiState.activeTab == AgentTab.AGENT &&
                    localLaunchScope().matchesOrigin(result.origin)) {
                    productLauncherDraft = result
                    setProductOpenNotice(ProductOpenNotice.NONE)
                    expireProductSelection(result)
                }
            }.also { productLauncherChooser = it }
        return controller.open(testHold, monitorScrollForTest)
    }

    @androidx.annotation.VisibleForTesting
    internal fun productNoticeForTest(): String? =
        if (BuildConfig.DEBUG && packageName == "com.silentexec.android.debug" &&
            Build.VERSION.SDK_INT == 31 && Build.SUPPORTED_ABIS.contains("x86_64") &&
            ownedActivityInitialized && activeInstance === this && hasWindowFocus())
            currentProductOpenNotice().name else null

    @androidx.annotation.VisibleForTesting
    internal fun productReviewPresentationForTest(): ProductReviewPresentationForTest? =
        productAppOpenReview?.presentationForTest()

    @androidx.annotation.VisibleForTesting
    internal fun productChooserSearchStateForTest(): ProductChooserSearchStateForTest? =
        productLauncherChooser?.searchStateForTest()

    @androidx.annotation.VisibleForTesting
    internal fun productChooserScrollStateForTest(): ProductChooserScrollState? =
        productLauncherChooser?.scrollStateForTest()

    @androidx.annotation.VisibleForTesting
    internal fun productLauncherDraftForTest(): ProductLauncherDraftSelection? =
        productLauncherDraft?.takeIf {
            BuildConfig.DEBUG && hasWindowFocus() &&
                localLaunchScope().matchesOrigin(it.origin)
        }

    private fun activeRuntimeEngine(): ModelRuntimeEngine {
        return when {
            settings.inferenceSource == InferenceSource.OPENAI_COMPAT -> RemoteOpenAiRuntime(
                baseUrl = settings.openAiApiBase,
                modelId = settings.openAiApiModel,
                apiKey = settings.openAiApiKey,
                contextLimit = settings.contextWindowSize
            )
            ModelRuntimeType.fromFilename(settings.activeModelFile) == ModelRuntimeType.LITERT_LM -> liteRtLmRuntime
            else -> llamaRuntime
        }
    }

    private val uiState: AgentUiState get() = sessionVm.uiState
    private var checkpointCleanupRetry by mutableStateOf<TaskCleanupRetry?>(null)
    private var checkpointIsolationJob: Job? = null
    private val chatState: ChatUiState get() = sessionVm.chatState
    private var activeEngine: AgentOrchestrator?
        get() = sessionVm.activeEngine
        set(value) { sessionVm.activeEngine = value }
    private var activeAgentJob: Job?
        get() = sessionVm.activeAgentJob
        set(value) { sessionVm.activeAgentJob = value }
    private var activeChatJob: Job?
        get() = sessionVm.activeChatJob
        set(value) { sessionVm.activeChatJob = value }
    private var thinkingTickerJob: Job? = null
    private var chatCancelled: AtomicBoolean? = null

    // Worker publication and Main-thread consumption are separate. A completed
    // reply must not be lost merely because its final UI post is still queued.
    private class PendingChatCompletion(val replyId: String) {
        private val lock = Any()
        private var closed = false
        private var terminal: ((Boolean) -> Unit)? = null

        fun publish(result: (Boolean) -> Unit): Boolean = synchronized(lock) {
            if (closed) return false
            check(terminal == null)
            terminal = result
            true
        }

        fun take(): ((Boolean) -> Unit)? = synchronized(lock) {
            val result = terminal ?: return null
            closed = true
            terminal = null
            result
        }

        fun discard() = synchronized(lock) {
            closed = true
            terminal = null
        }
    }
    private var activeChatCompletion: PendingChatCompletion? = null

    // Debug instrumentation can hold the real terminal/fallback posts to
    // exercise Activity recreation. Releasing them still uses postOwned.
    @Volatile internal var chatCompletionDispatchForTest: ((() -> Unit) -> Unit)? = null
        set(value) {
            check(value == null || BuildConfig.DEBUG)
            field = value
        }

    private fun postChatCompletion(update: () -> Unit) {
        val enqueue = { postOwned(update) }
        val hook = chatCompletionDispatchForTest
        if (hook == null) enqueue() else hook(enqueue)
    }

    private fun createChatCompletion(replyId: String): PendingChatCompletion {
        check(ownsChatReply(replyId))
        activeChatCompletion?.discard()
        return PendingChatCompletion(replyId).also { activeChatCompletion = it }
    }

    private fun queueChatCompletion(completion: PendingChatCompletion, result: (Boolean) -> Unit) {
        if (!completion.publish(result)) return
        postChatCompletion {
            if (ownsChatReply(completion.replyId)) consumeChatCompletion(completion, allowSpeech = true)
        }
    }

    // Main-thread only. The synchronous destruction path is still the admitted
    // owner even after Android has marked its Activity destroyed.
    private fun consumeChatCompletion(completion: PendingChatCompletion, allowSpeech: Boolean): Boolean {
        if (!ownedActivityInitialized || !sessionVm.hasRuntimeAdmission() || activeInstance !== this ||
            activeChatCompletion !== completion || chatState.ownedStreamingReplyIndex(completion.replyId) < 0
        ) return false
        val result = completion.take() ?: return false
        activeChatCompletion = null
        result(allowSpeech)
        return true
    }
    internal var legacyMigrationCoordinator: Job? = null
        private set
    private val sessionSaver by lazy {
        ChatHistoryStore.saver(applicationContext)
    }

    private val shizukuPermissionListener = rikka.shizuku.Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == 1002) {
            postOwned {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                uiState.shizukuAuthorized = granted && ShizukuInputFallback.isAvailable()
                Toast.makeText(
                    this,
                    if (granted) {
                        if (uiState.isArabic) "تم تصريح Shizuku بنجاح" else "Shizuku authorized"
                    } else {
                        if (uiState.isArabic) "تم رفض إذن Shizuku" else "Shizuku permission denied"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val recordAudioLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        uiState.microphoneEnabled = granted
        if (granted) {
            onVoiceButtonClicked()
        } else {
            uiState.traceItems.add(
                TraceItem.Error(
                    message = if (uiState.isArabic) "يرجى منح إذن الميكروفون للإدخال الصوتي" else "Microphone permission required for voice input"
                )
            )
        }
    }

    private val notificationsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        uiState.notificationsEnabled = granted
    }

    /** A final recognition result is draft input, never a chat submission or a task command. */
    internal fun acceptVoiceTranscript(transcript: String) {
        beforeLocalLaunchScopeMutation()
        val before = chatState.composerText
        if (voiceDraftWouldExceedLimit(before, transcript)) {
            chatState.reportComposerLimitExceeded()
        } else {
            chatState.acceptComposerText(com.silentexec.android.voice.appendVoiceDraft(before, transcript))
        }
        uiState.activeTab = AgentTab.CHAT
        voiceController?.state?.isOverlayOpen = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        settings.applyLocale()
        settings.applyTheme()
        // Restore the editable composer before reading the launch payload. Draft
        // delivery is local UI state, independent of process-wide runtime admission.
        chatState.prepareHistoryRestore(savedInstanceState?.getString(STATE_ACTIVE_CHAT_ID))
        sessionVm.restoreComposerOnce(
            savedInstanceState?.getString(STATE_COMPOSER_DRAFT),
            savedInstanceState?.get(STATE_COMPOSER_AGENT_MODE) as? Boolean,
            savedInstanceState?.getBoolean(STATE_COMPOSER_MODE_REVIEW) == true,
            savedInstanceState?.getString(STATE_NAVIGATION_TAB),
            savedInstanceState?.getString(STATE_MODELS_SECTION)
        )
        sessionVm.pendingIncomingDraft.restoreReviewOnce(savedInstanceState?.getString(STATE_INCOMING_REVIEW))
        sessionVm.pendingIncomingDraft.offerInitial(
            restoredHandled = savedInstanceState?.getBoolean(STATE_INITIAL_DRAFT_HANDLED) == true
        ) { readIncomingDraft(intent) }
        applyIncomingDraft(sessionVm.pendingIncomingDraft.take())
        sessionVm.pendingIncomingDraft.markInitialHandled()
        if (sessionVm.tryAcquireRuntimeOwner()) {
            initializeOwnedActivity()
        } else {
            // A previous VM may still be draining native work. Do not touch
            // its process-wide model, start a new model, or replay an intent.
            val ar = settings.language != "en"
            setContent {
                SilentExecTheme(themeMode = settings.themeMode, isArabic = ar) {
                    Scaffold { padding ->
                        Text(
                            if (ar) "انتظر حتى ينتهي تحرير النموذج السابق. إذا استمر الانتظار، أعد تشغيل التطبيق."
                            else "Waiting for the previous model to finish releasing. If this persists, restart the app.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(padding).padding(16.dp)
                        )
                    }
                }
            }
            lifecycleScope.launch {
                while (!sessionVm.tryAcquireRuntimeOwner()) delay(250)
                if (!isFinishing && !isDestroyed) {
                    initializeOwnedActivity()
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        refreshOwnedForeground()
                    }
                }
            }
        }
    }

    private fun initializeOwnedActivity() {
        check(sessionVm.hasRuntimeAdmission())
        ownedActivityInitialized = true
        activeInstance = this
        llamaEngine.attachContext(this)
        llamaEngine.strictGbnfGrammar = settings.strictGbnfGrammar
        CrashDiagnosticStore.installUncaughtExceptionHandler(this)

        executor = AndroidActionExecutor(this)
        sessionVm.modelDownloader(applicationContext)
        appUpdater = AppUpdater.obtain(this)
        uiState.autoUpdateDiscovery = appUpdater.autoDiscoveryEnabled()
        // The process-owned updater can already hold a status before a new Activity starts.
        uiState.isArabic = settings.language != "en"
        observeAppUpdater()
        lifecycle.addObserver(OtaForegroundDiscovery(
            isCurrentOwner = { ownedActivityInitialized && !isDestroyed && !isFinishing &&
                activeInstance === this && sessionVm.hasRuntimeAdmission() },
            due = { appUpdater.localMaintenanceDue() || appUpdater.automaticDue() },
            start = ::maybeAutoUpdateCheck,
            pause = { if (appUpdateAutomatic) appUpdateJob?.cancel() }
        ))
        overlayController = LiveOverlayController(this)
        voiceController = VoiceController(this, isArabicUi = { uiState.isArabic }, onFinalTranscript = ::acceptVoiceTranscript)
        runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }

        val initialRecoveryRevision = TaskStateStore.checkpointRecoveryRevision.value
        syncStateFromSettings()
        lifecycleScope.launch {
            var observedRevision = initialRecoveryRevision
            TaskStateStore.checkpointRecoveryRevision.collect { revision ->
                if (revision != observedRevision && ownedActivityInitialized && activeInstance === this@MainActivity &&
                    !isDestroyed && sessionVm.hasRuntimeAdmission() && !uiState.isRunning) {
                    reloadInterruptedTask()
                }
                observedRevision = revision
            }
        }
        uiState.bindSession(chatState.activeSessionId)
        observeRetainedModelImport()
        scheduleLegacyModelMigration()
        // Lazy on-demand model loading & background pre-first-frame I/O:
        // Do NOT block main thread with disk I/O or SkillRegistry asset copy before first frame.
        setContent {
            androidx.compose.runtime.LaunchedEffect(Unit) {
                PerformanceMetrics.markFirstFrameDrawn()
                runCatching { reportFullyDrawn() }
            }
            SilentExecTheme(
                themeMode = uiState.themeMode,
                isArabic = uiState.isArabic
            ) {
                SilentExecApp(
                    state = uiState,
                    chatState = chatState,
                    showForegroundAgentApproval = foregroundAgentApprovalVisible,
                    onForegroundAgentDecision = ::resolveForegroundAgentDecision,
                    drawerFilterState = sessionVm.drawerFilterState,
                    onUpdateDrawerSessions = sessionVm::updateDrawerSessions,
                    onOpenAccessibility = { beforeLocalLaunchScopeMutation(); openAccessibilitySettings() },
                    onOpenOverlay = { beforeLocalLaunchScopeMutation(); openOverlaySettings() },
                    onSendGoal = { goal -> submitAgentUiGoal(goal, freshComposerSend = false) },
                    onSendComposerGoal = { goal -> submitAgentUiGoal(goal, freshComposerSend = true) },
                    productReviewQualification = Build.VERSION.SDK_INT >= 30,
                    productSelectedApp = productLauncherDraft?.stamp?.displayedLabel,
                    productReviewApproved = productAppOpenApproval != null,
                    productOpenRunning = activeProductOpenPermit != null && uiState.isRunning,
                    productNotice = currentProductOpenNotice().name,
                    onProductCancelSelection = ::cancelProductSelectionFromWorkspace,
                    onProductSelectApp = ::openProductChooserFromWorkspace,
                    onProductReviewApp = ::openProductReviewFromWorkspace,
                    onProductOpenApp = ::openApprovedProductAppFromWorkspace,
                    onBeforeScopeMutation = ::beforeLocalLaunchScopeMutation,
                    onStop = { stopAgent() },
                    onVoiceClick = { onVoiceButtonClicked() },
                    onSelectPreset = { preset -> selectPreset(preset) },
                    onSaveCloudConfig = { saveCloudConfig() },
                    onTestConnection = { testCloudConnection() },
                    onRefreshModels = { refreshModelsList() },
                    onDownloadModel = { model -> startModelDownload(model) },
                    onPauseModel = { model -> sessionVm.pauseModelDownload(model.release.filename) },
                    onResumeModel = { model -> startModelDownload(model) },
                    onCancelModel = { model -> sessionVm.cancelModelDownload(model.release.filename) },
                    onActivateModel = { model -> activateLocalModel(model) },
                    onDeleteModel = { model -> if (!warnIfRuntimeBusy()) {
                        beforeLocalLaunchScopeMutation()
                        modelDownloader.deleteModel(model.release.filename)
                        refreshModelsList()
                    } },
                    onSetLanguage = { isAr ->
                        beforeLocalLaunchScopeMutation()
                        settings.setLanguageAndApply(if (isAr) "ar" else "en")
                        uiState.isArabic = isAr
                    },
                    onSetTheme = { mode ->
                        beforeLocalLaunchScopeMutation()
                        settings.themeMode = mode
                        uiState.themeMode = mode
                    },
                    onSetExecutionMode = onSetExecutionMode@{ mode ->
                        if (warnIfRuntimeBusy()) return@onSetExecutionMode
                        beforeLocalLaunchScopeMutation()
                        settings.executionMode = mode
                        uiState.executionMode = mode
                    },
                    onSetFastRouterEnabled = onSetFastRouterEnabled@{ enabled ->
                        if (warnIfRuntimeBusy()) return@onSetFastRouterEnabled
                        beforeLocalLaunchScopeMutation()
                        settings.fastRouterEnabled = enabled
                        uiState.fastRouterEnabled = settings.fastRouterEnabled
                    },
                    onToggleDeveloperDebugOverlay = { enabled ->
                        beforeLocalLaunchScopeMutation()
                        settings.developerDebugOverlay = enabled
                        uiState.developerDebugOverlay = enabled
                    },
                    onNewSession = {
                        stopAgent()
                        uiState.traceItems.clear()
                        uiState.planSteps.clear()
                    },
                    onSetExecutionEngine = onSetExecutionEngine@{ engineName ->
                        if (warnIfRuntimeBusy()) return@onSetExecutionEngine
                        beforeLocalLaunchScopeMutation()
                        settings.executionEngine = engineName
                        uiState.executionEngine = engineName
                    },
                    onSetThinkingMode = onSetThinkingMode@{ enabled ->
                        if (warnIfRuntimeBusy()) return@onSetThinkingMode
                        beforeLocalLaunchScopeMutation()
                        settings.thinkingModeEnabled = enabled
                        uiState.thinkingModeEnabled = enabled
                    },
                    onSetSafeMode = onSetSafeMode@{ enabled ->
                        if (warnIfRuntimeBusy()) return@onSetSafeMode
                        beforeLocalLaunchScopeMutation()
                        settings.safeModeEnabled = enabled
                        uiState.safeModeEnabled = enabled
                    },
                    onSetStrictGbnfGrammar = onSetStrictGbnfGrammar@{ enabled ->
                        if (warnIfRuntimeBusy()) return@onSetStrictGbnfGrammar
                        beforeLocalLaunchScopeMutation()
                        settings.strictGbnfGrammar = enabled
                        uiState.strictGbnfGrammar = enabled
                        llamaEngine.strictGbnfGrammar = enabled
                    },
                    onRefreshDiagnostics = { refreshDiagnostics() },
                    onRunAgentJsonTest = { runAgentJsonDiagnosticTest() },
                    onRunModelSpeedTest = { runModelSpeedTest() },
                    onCopyDiagnosticReport = { copyDiagnosticReport() },
                    onClearCrashLog = { clearCrashLog() },
                    onSendChatMessage = { text -> sendChatMessage(text) },
                    onStopChatStreaming = { stopChatStreaming() },
                    onRegenerateChatMessage = { msgId -> regenerateChatMessage(msgId) },
                    onNewChat = { newChatSession() },
                    onSelectChatSession = { id -> selectChatSession(id) },
                    onDeleteChatSession = { id -> deleteChatSession(id) },
                    onClearChatSessions = { clearChatSessions() },
                    onRetryChatHistory = { retryChatHistoryLoad() },
                    onPreserveUnreadableHistory = { confirmHistoryRecovery() },
                    onCopyText = {
                        Toast.makeText(
                            this,
                            if (uiState.isArabic) "تم النسخ ✓" else "Copied ✓",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onAttachDocument = { uri -> attachDocumentUri(uri) },
                    onAttachImage = { uri -> attachImageUri(uri) },
                    onRemoveAttachment = { id ->
                        beforeLocalLaunchScopeMutation()
                        chatState.pendingAttachments.removeAll { it.id == id }
                    },
                    onSetContextWindow = { nCtx -> beforeLocalLaunchScopeMutation(); updateContextWindow(nCtx) },
                    onSetMaxOutputTokens = { maxTok -> beforeLocalLaunchScopeMutation(); updateMaxOutputTokens(maxTok) },
                    onSetKvCacheQuant = { quant -> beforeLocalLaunchScopeMutation(); updateKvCacheQuant(quant) },
                    onSetTemperature = { temp -> beforeLocalLaunchScopeMutation(); updateChatTemperature(temp) },
                    onSetSystemPrompt = { sys -> beforeLocalLaunchScopeMutation(); updateChatSystemPrompt(sys) },
                    onDownloadCustomModel = { release -> downloadCustomHuggingFaceModel(release) },
                    onImportLocalModel = { uri -> importLocalModelUri(uri) },
                    onSelectLocalEngine = onSelectLocalEngine@{
                        if (warnIfRuntimeBusy()) return@onSelectLocalEngine
                        beforeLocalLaunchScopeMutation()
                        settings.inferenceSource = InferenceSource.OFFLINE
                        uiState.inferenceSource = InferenceSource.OFFLINE
                        uiState.activeProviderLabel = ProviderCatalog.activeDisplayLabel(settings)
                    },
                    onSelectCloudEngine = onSelectCloudEngine@{
                        if (warnIfRuntimeBusy()) return@onSelectCloudEngine
                        beforeLocalLaunchScopeMutation()
                        if (!settings.activateVerifiedCloudConfig()) {
                            // A legacy active provider remains active, but an unverified saved
                            // config cannot be activated by switching engines.
                            uiState.storedCloudVerified = false
                            uiState.openProviderSetup(if (uiState.isArabic)
                                "اختبر إعدادات المزود قبل التفعيل."
                            else "Test provider settings before activation.")
                            return@onSelectCloudEngine
                        }
                        uiState.storedCloudVerified = true
                        uiState.storedCloudModel = settings.openAiApiModel
                        uiState.inferenceSource = InferenceSource.OPENAI_COMPAT
                        uiState.activeProviderLabel = ProviderCatalog.activeDisplayLabel(settings)
                    },
                    onRequestShizuku = { beforeLocalLaunchScopeMutation(); requestShizukuPermission() },
                    onRequestBatteryUnrestricted = { beforeLocalLaunchScopeMutation(); requestBatteryOptimizationExemption() },
                    onRequestNotifications = { beforeLocalLaunchScopeMutation(); requestNotificationsPermission() },
                    onRequestMicrophone = {
                        beforeLocalLaunchScopeMutation()
                        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            uiState.microphoneEnabled = true
                        }
                    },
                    checkpointCleanupRetryId = checkpointCleanupRetry?.id,
                    onIsolateUnreadableCheckpoint = { shownId ->
                        beforeLocalLaunchScopeMutation()
                        if (ownedActivityInitialized && activeInstance === this && !isDestroyed &&
                            sessionVm.hasRuntimeAdmission() && !uiState.isRunning &&
                            !sessionVm.agentModelWork.hasOutstandingWork() &&
                            checkpointIsolationJob?.isCompleted != false) {
                            checkpointIsolationJob = lifecycleScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    // The same slot may belong to an admitted Agent whose Stop
                                    // has detached the UI. Recheck the worker at the IO boundary.
                                    if (activeInstance !== this@MainActivity ||
                                        !sessionVm.hasRuntimeAdmission() ||
                                        sessionVm.agentModelWork.hasOutstandingWork()) null
                                    else TaskStateStore.quarantineUnreadable(applicationContext, shownId)
                                } ?: return@launch
                                if (activeInstance !== this@MainActivity || isDestroyed ||
                                    !sessionVm.hasRuntimeAdmission() || uiState.isRunning) return@launch
                                reloadInterruptedTask()
                                val notice = when (result) {
                                    TaskQuarantineResult.ISOLATED -> if (uiState.isArabic) "عُزلت نقطة المهمة مع الاحتفاظ بنسخة محلية خاصة. راجع آثار المهمة السابقة قبل بدء مهمة جديدة." else "Checkpoint isolated; a private local copy was retained. Review prior effects before starting a new task."
                                    TaskQuarantineResult.CHANGED -> if (uiState.isArabic) "تغيّرت نقطة المهمة؛ لم يُحذف شيء. راجع الحالة الحالية." else "Checkpoint changed; nothing was removed. Review the current state."
                                    TaskQuarantineResult.UNCERTAIN -> if (uiState.isArabic) "لم يُؤكّد العزل. لا تبدأ مهمة جديدة؛ أعد فتح التطبيق للتحقق من الحالة." else "Isolation was not confirmed. Do not start a new task; restart the app to recheck."
                                    TaskQuarantineResult.PRESERVATION_FAILED -> if (uiState.isArabic) "تعذّر حفظ النسخة الخاصة؛ لم تُزل نقطة المهمة. تحقّق من مساحة التخزين أو نفّذ المهمة يدويًا." else "The private copy could not be preserved; the checkpoint was not removed. Check storage or perform the task manually."
                                }
                                Toast.makeText(this@MainActivity, notice, Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onRetryCheckpointCleanup = { shownId ->
                        beforeLocalLaunchScopeMutation()
                        if (ownedActivityInitialized && activeInstance === this && !isDestroyed &&
                            sessionVm.hasRuntimeAdmission() && !uiState.isRunning &&
                            !sessionVm.agentModelWork.hasOutstandingWork() &&
                            checkpointIsolationJob?.isCompleted != false) {
                            val result = TaskStateStore.retryCleanup(this, TaskCleanupRetry(shownId))
                            reloadInterruptedTask()
                            val message = when (result) {
                                TaskCleanupResult.CLEARED -> if (uiState.isArabic) "تم حذف نقطة الاستئناف بأمان." else "Checkpoint cleanup confirmed."
                                TaskCleanupResult.UNCERTAIN -> if (uiState.isArabic) "لا يزال حذف نقطة الاستئناف غير مؤكد؛ حاول مرة أخرى." else "Checkpoint cleanup remains uncertain; retry again."
                                TaskCleanupResult.CHANGED -> if (uiState.isArabic) "تغيّرت نقطة الاستئناف؛ لم يُحذف أي شيء. إذا لم تظهر نقطة استئناف، راجع آثار المهمة السابقة قبل بدء مهمة جديدة وحفظها بنجاح أو إعادة تشغيل التطبيق." else "Checkpoint changed; nothing was removed. If no checkpoint is shown, review prior effects before starting a new task with a successful save or restarting the app."
                            }
                            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                        }
                    },
                    onResumeInterruptedTask = { shown ->
                        beforeLocalLaunchScopeMutation()
                        if (!uiState.isRunning) {
                            reloadInterruptedTask()
                            val current = uiState.resumableTask
                            // Never launch a different goal than the one displayed.
                            if (current != null && shown.isSameCheckpoint(current)) {
                                if (current.isStrictGenericReviewOnly()) {
                                    Toast.makeText(this, strictGenericCheckpointReviewNotice(uiState.isArabic),
                                        Toast.LENGTH_LONG).show()
                                } else runAgentGoal(current.goal, resumedTask = current)
                            }
                        }
                    },
                    onDismissResumableTask = dismissTask@{ shown ->
                        if (shown.isStrictGenericReviewOnly()) {
                            // A stale presentation cannot retire a new run's
                            // checkpoint or dismiss one while its worker drains.
                            if (!ownedActivityInitialized || activeInstance !== this || isDestroyed ||
                                !sessionVm.hasRuntimeAdmission()) return@dismissTask
                            if (uiState.isRunning || sessionVm.agentModelWork.hasOutstandingWork()) {
                                Toast.makeText(this, if (uiState.isArabic)
                                    "انتظر حتى يتوقف تنفيذ المهمة السابقة، ثم راجع الهاتف."
                                    else "Wait for the previous task to stop, then review the phone.",
                                    Toast.LENGTH_SHORT).show()
                                return@dismissTask
                            }
                            val current = TaskStateStore.load(this)
                            if (current?.isStrictGenericReviewOnly() != true || !shown.isSameCheckpoint(current)) {
                                reloadInterruptedTask()
                                return@dismissTask
                            }
                        }
                        beforeLocalLaunchScopeMutation()
                        if (!uiState.isRunning) {
                            val cleared = TaskStateStore.clearIfCurrent(this, shown)
                            reloadInterruptedTask()
                            if (!cleared) {
                                val message = if (checkpointCleanupRetry != null) {
                                    if (uiState.isArabic) "لم يُؤكّد حذف نقطة الاستئناف؛ استخدم إعادة محاولة الحذف." else "Checkpoint removal was not confirmed; use Retry cleanup."
                                } else {
                                    if (uiState.isArabic) "تعذّر حذف نقطة الاستئناف الظاهرة؛ راجع الحالة الحالية." else "Could not remove the displayed checkpoint; review the current state."
                                }
                                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onSaveBridgeConfig = onSaveBridgeConfig@{
                        if (warnIfRuntimeBusy()) return@onSaveBridgeConfig
                        beforeLocalLaunchScopeMutation()
                        settings.bridgeHost = uiState.bridgeHost.trim()
                        settings.bridgePort = uiState.bridgePort.toIntOrNull() ?: 8765
                        settings.bridgeToken = uiState.bridgeToken.trim()
                    },
                    onCheckForUpdate = { checkForAppUpdate() },
                    onInstallUpdate = { downloadAndInstallAppUpdate() },
                    onCancelUpdate = {
                        if (appUpdateJob?.isCompleted == false) appUpdateJob?.cancel()
                        else if (appUpdater.status.value is AppUpdateStatus.Ready)
                            appUpdateJob = lifecycleScope.launch { appUpdater.discardReady() }
                        else if (appUpdater.status.value is AppUpdateStatus.CleanupRequired)
                            appUpdateJob = lifecycleScope.launch { appUpdater.retryCleanup() }
                    },
                    onToggleAutoUpdateDiscovery = { enabled ->
                        appUpdater.setAutoDiscoveryEnabled(enabled)
                        uiState.autoUpdateDiscovery = enabled
                        if (enabled) maybeAutoUpdateCheck()
                        else if (appUpdateAutomatic) appUpdateJob?.cancel()
                    },
                    voiceController = voiceController,
                    onReadAloud = { text -> voiceController?.speak(text) }
                )
            }
        }

        // The retained owner queues history once; a recreating Activity cannot
        // publish an older load over a retry or a confirmed preservation.
        sessionVm.loadChatHistory(applicationContext)
        // Defer independent diagnostics and inventory initialization off main.
        val startupInventoryRevision = sessionVm.modelInventoryRevision
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { SkillRegistry.init(applicationContext) }
            val hasCrash = CrashDiagnosticStore.hasCrashLog(applicationContext)
            val diagPreview = CrashDiagnosticStore.buildDiagnosticReport(
                context = applicationContext,
                appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                activeModel = settings.activeModelFile,
                agentConfiguration = currentAgentDiagnosticConfiguration()
            )
            val localFiles = modelDownloader.listDownloadedModels()
            postOwned {
                if (activeInstance !== this@MainActivity || isDestroyed) return@postOwned
                uiState.hasCrashLogBanner = hasCrash
                uiState.diagnosticReportPreview = diagPreview
                if (startupInventoryRevision == sessionVm.modelInventoryRevision) applyModelsList(localFiles)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (ownedActivityInitialized) refreshOwnedForeground()
    }

    override fun onPostResume() {
        super.onPostResume()
        incomingReviewForeground = true
        showIncomingReview()
    }

    private fun refreshOwnedForeground() {
        refreshPermissionStates()
        uiState.developerDebugOverlay = settings.developerDebugOverlay
        overlayController.setAppForeground(true)
        FloatingBubbleService.setAppForeground(true)
        foregroundAgentApprovalVisible = true
    }

    private fun resolveForegroundAgentDecision(prompt: TakeOverPromptState, decision: ForegroundAgentDecision) {
        // A stale UI click or a backgrounded Activity must never resolve a later run.
        if (!foregroundAgentApprovalVisible || !ownedActivityInitialized || isDestroyed || isFinishing ||
            activeInstance !== this || !sessionVm.hasRuntimeAdmission() || activeEngine == null ||
            !uiState.isRunning || uiState.activeTakeOverPrompt !== prompt) return
        when (decision) {
            ForegroundAgentDecision.APPROVE -> prompt.onApprove()
            ForegroundAgentDecision.TAKE_OVER -> prompt.onTakeOver()
            ForegroundAgentDecision.CANCEL -> prompt.onCancel()
        }
    }

    private fun refreshPermissionStates() {
        val connected = SilentExecAccessibilityService.get() != null
        if (uiState.accessibilityEnabled != connected) beforeLocalLaunchScopeMutation()
        uiState.accessibilityEnabled = connected
        uiState.overlayEnabled = Settings.canDrawOverlays(this)
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        uiState.batteryUnrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
        uiState.notificationsEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        uiState.microphoneEnabled = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        uiState.shizukuInstalled = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api") != null
        uiState.shizukuRunning = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)
        uiState.shizukuAuthorized = ShizukuInputFallback.isAvailable()
        if (settings.shouldShowFirstLaunchReadiness(uiState.accessibilityEnabled, uiState.overlayEnabled)) {
            settings.onboardingReadinessShown = true
            uiState.showPermissionsHub = true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Admission is not retained after leaving our actual host window.
        // A target launch may itself remove focus only after the core claim.
        if (!hasFocus) invalidateExplicitLaunchConsent()
        activeProductOpenPermit?.focusChanged(hasFocus)
        if (!hasFocus && productLauncherChooser?.blocksAgent != true && productAppOpenReview?.blocksAgent != true) {
            productLauncherDraft = null
            productAppOpenApproval = null
        }
        productLauncherChooser?.hostFocusChanged(hasFocus)
        productAppOpenReview?.hostFocusChanged(hasFocus)
        pendingLocalLaunchReview?.let { review ->
            if (!review.focusFence.hostFocusChanged(hasFocus))
                releaseLocalLaunchReview(review, cancelWork = true)
        }
    }

    override fun onPause() {
        activeProductOpenPermit?.let { if (!it.claimedLaunch()) it.revoke() }
        cancelPendingLocalLaunchReview()
        invalidateExplicitLaunchConsent()
        // Remove only the foreground presentation; leaving the app does not decide the pending action.
        foregroundAgentApprovalVisible = false
        incomingReviewForeground = false
        incomingReviewDialog?.dismiss()
        super.onPause()
        if (!ownedActivityInitialized) return
        voiceController?.let { controller ->
            if (controller.state.isOverlayOpen) {
                controller.cancelListening()
                controller.stopSpeaking()
                controller.state.isOverlayOpen = false
            }
        }
        overlayController.setAppForeground(false)
        FloatingBubbleService.setAppForeground(false)
    }

    override fun onNewIntent(intent: Intent) {
        activeProductOpenPermit?.revoke()
        cancelPendingLocalLaunchReview()
        invalidateExplicitLaunchConsent()
        super.onNewIntent(intent)
        // Preserve the accepted share in the editable composer even while this
        // Activity is waiting for native resources. This never starts inference.
        applyIncomingDraft(readIncomingDraft(intent))
        showIncomingReview()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_INITIAL_DRAFT_HANDLED, sessionVm.pendingIncomingDraft.initialHandled)
        // Keep the single bounded, unaccepted share distinct from the editable
        // composer. Its dialog is recreated, never automatically accepted.
        outState.putString(STATE_INCOMING_REVIEW, sessionVm.pendingIncomingDraft.review?.text)
        val draft = chatState.composerText
        // Defensive saved-state guard in addition to central composer admission.
        // The per-composer budget reduces Binder risk; it cannot bound every Bundle contributor.
        if (draft.length <= MAX_COMPOSER_CHARS) outState.putString(STATE_COMPOSER_DRAFT, draft)
        else {
            outState.remove(STATE_COMPOSER_DRAFT)
            chatState.reportComposerLimitExceeded()
        }
        outState.putBoolean(STATE_COMPOSER_AGENT_MODE, chatState.isAgentMode)
        outState.putBoolean(STATE_COMPOSER_MODE_REVIEW, chatState.requiresComposerModeReview)
        outState.putString(STATE_NAVIGATION_TAB, uiState.activeTab.name)
        outState.putString(STATE_MODELS_SECTION, uiState.modelsSection.name)
        outState.putString(STATE_ACTIVE_CHAT_ID, chatState.activeSessionId)
    }

    override fun onStop() {
        super.onStop()
        if (ownedActivityInitialized) sessionSaver.flushNow()
    }

    override fun onDestroy() {
        activeProductOpenPermit?.revoke()
        cancelPendingLocalLaunchReview()
        invalidateExplicitLaunchConsent()
        stopExplicitLaunchDriver()
        incomingReviewForeground = false
        incomingReviewDialog?.dismiss()
        historyRecoveryConfirmation?.dismiss()
        appUpdateConsent?.dismiss()
        appUpdateJob?.cancel()
        cloudAttachmentConfirmation?.dismiss()
        if (ownedActivityInitialized && sessionVm.hasRuntimeAdmission() &&
            activeInstance === this && chatState.isStreaming
        ) {
            // Finalize only the admitted Activity's current generation before
            // retirement closes admission or recreation cancels the job.
            // Android marks the Activity destroyed before onDestroy; this
            // synchronous teardown is still the admitted owner's cleanup.
            stopOwnedChatStreaming()
            sessionSaver.flushNow()
        }
        // Even an already-retired/non-current Activity owns this private
        // publication slot. Close it without mutating the replacement VM.
        activeChatCompletion?.discard()
        activeChatCompletion = null
        chatCompletionDispatchForTest = null
        if (ownedActivityInitialized && isChangingConfigurations && activeEngine != null) {
            val reason = if (uiState.isArabic) "أُوقفت المهمة عند إعادة إنشاء الشاشة. راجع ما تم قبل إعادة المحاولة."
                else "Task stopped when the screen was recreated. Review the completed steps before retrying."
            val closingProduct = activeProductOpenPermit
            if (closingProduct != null) {
                // Revoke the ephemeral Activity authority. The retained counted
                // worker still fences the replacement until actual completion.
                closingProduct.revoke()
                activeEngine?.markCancelledOrReadCommittedExplicitFinish()
                activeProductOpenPermit = null
                activeEngine = null
                activeAgentJob = null
                uiState.isRunning = false
                uiState.runningSessionId = null
                uiState.currentPhase = null
            } else stopAgent(reason)
        }
        if (!isChangingConfigurations) {
            sessionVm.pendingIncomingDraft.clear()
            chatCancelled?.set(true)
            // Close process admission before clearing the Activity or VM.
            sessionVm.handleActivityDestroy(isChangingConfigurations = false)
        }
        super.onDestroy()
        // This executor belongs to this Activity, not its retained ViewModel.
        // Let existing requests/leases drain; never interrupt native waiters.
        modelLoadExecutor.shutdown()
        if (activeInstance === this) {
            activeInstance = null
        }
        runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        voiceController?.destroy()
        if (!isChangingConfigurations && ::overlayController.isInitialized) {
            overlayController.hide()
        }
    }

    private fun syncStateFromSettings() {
        uiState.isArabic = settings.language != "en"
        uiState.themeMode = settings.themeMode
        uiState.executionMode = settings.executionMode
        uiState.fastRouterEnabled = settings.fastRouterEnabled
        uiState.hydrateProviderDraftOnce(
            preset = ProviderCatalog.inferPresetId(settings),
            base = settings.openAiApiBase,
            model = settings.openAiApiModel,
            key = settings.openAiApiKey
        )
        // Persisted active-provider state is still refreshed for each Activity.
        uiState.storedCloudVerified = settings.hasVerifiedCloudConfig()
        uiState.storedCloudModel = settings.openAiApiModel.takeIf {
            uiState.storedCloudVerified || settings.inferenceSource == InferenceSource.OPENAI_COMPAT
        }.orEmpty()
        uiState.activeProviderLabel = ProviderCatalog.activeDisplayLabel(settings)
        refreshPermissionStates()
        reloadInterruptedTask()
        uiState.developerDebugOverlay = settings.developerDebugOverlay
        uiState.executionEngine = settings.executionEngine
        uiState.inferenceSource = settings.inferenceSource
        uiState.activeModelFile = settings.activeModelFile
        uiState.thinkingModeEnabled = settings.thinkingModeEnabled
        uiState.safeModeEnabled = settings.safeModeEnabled
        uiState.strictGbnfGrammar = settings.strictGbnfGrammar
        uiState.hasCrashLogBanner = CrashDiagnosticStore.hasCrashLog(this)
        CrashDiagnosticStore.updateRuntimeSnapshot(activeModel = settings.activeModelFile)
        uiState.bridgeHost = settings.bridgeHost
        uiState.bridgePort = settings.bridgePort.toString()
        uiState.bridgeToken = settings.bridgeToken

        chatState.contextWindowSize = settings.contextWindowSize
        chatState.maxOutputTokens = settings.maxOutputTokens
        chatState.kvCacheQuant = settings.kvCacheQuant
        chatState.chatTemperature = settings.chatTemperature
        chatState.chatSystemPrompt = settings.chatSystemPrompt
        if (!sessionVm.agentModelWork.blocksRuntimeMutation(
                uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork
            )) {
            llamaEngine.configuredContextSize = settings.contextWindowSize
            llamaEngine.configuredKvQuant = KvCacheQuant.fromString(settings.kvCacheQuant)
        }
    }

    private fun requestShizukuPermission() {
        val shizukuLaunch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (shizukuLaunch == null) {
            uiState.shizukuInstalled = false
            uiState.shizukuRunning = false
            uiState.shizukuAuthorized = false
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
            }
            return
        }
        uiState.shizukuInstalled = true
        val binderAlive = runCatching { rikka.shizuku.Shizuku.pingBinder() }.getOrDefault(false)
        uiState.shizukuRunning = binderAlive
        if (!binderAlive) {
            uiState.shizukuAuthorized = false
            Toast.makeText(
                this,
                if (uiState.isArabic) {
                    "شغّل Shizuku عبر تصحيح الأخطاء اللاسلكي ثم عد إلى هنا"
                } else {
                    "Start Shizuku via Wireless Debugging, then return here"
                },
                Toast.LENGTH_LONG
            ).show()
            runCatching { startActivity(shizukuLaunch) }
            return
        }
        val alreadyGranted = runCatching {
            rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (alreadyGranted) {
            uiState.shizukuAuthorized = ShizukuInputFallback.isAvailable()
            Toast.makeText(
                this,
                if (uiState.isArabic) "Shizuku متصل ومصرّح به ✓" else "Shizuku Connected ✓",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        runCatching { rikka.shizuku.Shizuku.requestPermission(1002) }
    }

    private fun requestBatteryOptimizationExemption() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun requestNotificationsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationsPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                uiState.notificationsEnabled = true
            }
        } else {
            uiState.notificationsEnabled = true
        }
    }

    private fun isAraReasonChatSelected(): Boolean =
        settings.inferenceSource == InferenceSource.OFFLINE &&
            ModelCatalog.isAraReasonGguf(settings.activeModelFile)

    private fun araReasonAgentBlockedMessage(): String = if (uiState.isArabic) {
        "نموذج Ara-Reason مخصص للمحادثة فقط. اختر نموذجًا آخر لتشغيل الوكيل."
    } else {
        "Ara-Reason is for Chat only. Select another model to run Agent."
    }

    private fun composerModeReviewMessage(): String = if (uiState.isArabic) {
        "اختر وضع المحادثة أو الوكيل للمسودة المستعادة قبل الإرسال."
    } else {
        "Choose Chat or Agent for the restored draft before sending."
    }

    // All admissions and setting mutations run on the main thread; workers
    // keep their leases until actual completion, including after UI cancellation.
    private fun warnIfRuntimeBusy(): Boolean {
        if (productLauncherChooser?.blocksAgent == true || productAppOpenReview?.blocksAgent == true) return true
        if (!sessionVm.hasRuntimeAdmission()) return true
        if (!sessionVm.agentModelWork.blocksRuntimeMutation(
                uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork
            )) return false
        Toast.makeText(
            this,
            if (uiState.isArabic) "انتظر انتهاء المهمة أو تحميل النموذج قبل تغيير إعدادات التشغيل."
            else "Wait for the current task or model preparation to finish before changing runtime settings.",
            Toast.LENGTH_SHORT
        ).show()
        return true
    }

    private fun submitAgentUiGoal(goal: String, freshComposerSend: Boolean): Boolean {
        if (productLauncherChooser?.blocksAgent == true || productAppOpenReview?.blocksAgent == true || productLauncherDraft != null) return false
        // Keep Ara-Reason a chat-only model. A new explicit app launch must
        // never silently turn into a chat request/model fallback.
        val localExplicit = settings.inferenceSource == InferenceSource.OFFLINE &&
            settings.executionMode != ExecutionMode.DRY_RUN && isUnknownExplicitLaunchShape(goal)
        if (chatState.isAgentMode && isAraReasonChatSelected() && !localExplicit) {
            sendChatMessage(goal)
            return false
        }
        return runAgentGoal(goal, freshComposerSend = freshComposerSend)
    }

    private fun localLaunchScope(ownChooserRead: AgentModelWork.ChooserReadToken? = null): LocalLauncherConfirmationScope {
        val checkpoint = when (TaskStateStore.freshLocalLaunchAdmission(this)) {
            FreshLocalLaunchAdmission.EMPTY -> LocalLauncherConfirmationScope.Checkpoint.EMPTY
            FreshLocalLaunchAdmission.OCCUPIED -> LocalLauncherConfirmationScope.Checkpoint.OCCUPIED
            FreshLocalLaunchAdmission.UNKNOWN -> LocalLauncherConfirmationScope.Checkpoint.UNKNOWN
        }
        return LocalLauncherConfirmationScope(
            owner = this,
            sessionId = chatState.activeSessionId,
            exactDraft = chatState.composerText,
            source = settings.inferenceSource,
            mode = settings.executionMode,
            fastPathEnabled = settings.fastRouterEnabled,
            currentOwner = ownedActivityInitialized && activeInstance === this &&
                !isFinishing && !isDestroyed && sessionVm.hasRuntimeAdmission(),
            resumed = lifecycle.currentState == Lifecycle.State.RESUMED,
            agentMode = chatState.isAgentMode &&
                (uiState.activeTab == AgentTab.AGENT || uiState.activeTab == AgentTab.CHAT),
            historyReady = chatState.historyLoaded && !chatState.historyInteractionBlocked,
            composerModeReviewed = !chatState.requiresComposerModeReview,
            attachmentsEmpty = chatState.pendingAttachments.isEmpty(),
            runtimeIdle = !uiState.isRunning && activeEngine == null &&
                !sessionVm.agentModelWork.blocksRuntimeMutationForChooserRead(this, ownChooserRead, false,
                    chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork) &&
                sessionVm.pendingIncomingDraft.review == null &&
                incomingReviewDialog?.isShowing != true && cloudAttachmentConfirmation?.isShowing != true &&
                historyRecoveryConfirmation?.isShowing != true && appUpdateConsent?.isShowing != true &&
                !uiState.showPermissionsHub && !uiState.showEngineSwitcherSheet &&
                voiceController?.state?.isOverlayOpen != true,
            checkpoint = checkpoint,
            serviceConnected = SilentExecAccessibilityService.get() != null,
            mutationRevision = localLaunchMutationRevision
        )
    }

    private fun invalidateExplicitLaunchConsent() {
        activeExplicitLaunchConsent?.set(false)
        activeExplicitLaunchConsent = null
    }

    private fun stopExplicitLaunchDriver() {
        activeExplicitLaunchStop?.set(true)
        activeExplicitLaunchStop = null
    }

    // Invoke synchronously BEFORE unrelated edits and navigation, rather
    // than rely on a Compose snapshotFlow that may coalesce A -> B -> A.
    // Do not call for the intentional post-consent composer clear.
    private fun beforeLocalLaunchScopeMutation() {
        activeProductOpenPermit?.revoke()
        if (localLaunchMutationRevision < Long.MAX_VALUE) localLaunchMutationRevision++
        cancelPendingLocalLaunchReview()
        invalidateExplicitLaunchConsent()
    }

    private fun cancelPendingLocalLaunchReview() {
        cancelProductLauncherDraft()
        pendingLocalLaunchReview?.let { releaseLocalLaunchReview(it, cancelWork = true) }
    }

    private fun detachLocalLaunchDialogFocus(review: PendingLocalLaunchReview) {
        val listener = review.dialogFocusListener
        val observer = review.dialogFocusView?.viewTreeObserver
        if (listener != null && observer?.isAlive == true) observer.removeOnWindowFocusChangeListener(listener)
        review.dialogFocusListener = null
        review.dialogFocusView = null
    }

    private fun releaseLocalLaunchReview(review: PendingLocalLaunchReview, cancelWork: Boolean) {
        if (pendingLocalLaunchReview !== review) return
        pendingLocalLaunchReview = null
        review.focusFence.invalidate()
        review.token?.cancel()
        review.token = null
        review.watch?.cancel()
        review.expiry?.cancel()
        if (cancelWork) review.work?.cancel()
        detachLocalLaunchDialogFocus(review)
        review.dialog?.dismiss()
        review.dialog = null
    }

    private fun localLaunchNotice(en: String, ar: String) {
        if (ownedActivityInitialized && activeInstance === this && !isDestroyed && !isFinishing &&
            lifecycle.currentState == Lifecycle.State.RESUMED) {
            Toast.makeText(this, if (uiState.isArabic) ar else en, Toast.LENGTH_LONG).show()
        }
    }

    private fun showLocalLaunchAdmissionNotice(scope: LocalLauncherConfirmationScope) {
        when {
            !scope.fastPathEnabled -> localLaunchNotice(
                "Fast Path is off. Enable Fast Path in Settings or open the app manually. Your draft is preserved.",
                "المسار السريع متوقف. فعّله من الإعدادات أو افتح التطبيق يدويًا. تم حفظ مسودتك.")
            scope.mode != ExecutionMode.INTERACTIVE -> localLaunchNotice(
                "For a local app launch, select Interactive execution, then send the draft manually.",
                "لفتح تطبيق محلي، اختر التنفيذ التفاعلي ثم أرسل المسودة يدويًا.")
            !scope.serviceConnected -> localLaunchNotice(
                "Screen control is not connected. Enable SilentExec in Manage permissions and send this draft manually.",
                "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات وأرسل المسودة يدويًا.")
            scope.checkpoint != LocalLauncherConfirmationScope.Checkpoint.EMPTY -> localLaunchNotice(
                "Review the saved task before opening another app. Your draft is preserved.",
                "راجع المهمة المحفوظة قبل فتح تطبيق آخر. تم حفظ مسودتك.")
            else -> localLaunchNotice(
                "Send a fresh app-open request from the Agent composer while SilentExec is active, or open the app manually.",
                "أرسل طلب فتح تطبيق جديدًا من محرر الوكيل عندما يكون SilentExec نشطًا، أو افتح التطبيق يدويًا.")
        }
    }

    private fun localLaunchReviewChanged() = localLaunchNotice(
        "The app review is no longer current. No app was opened. Review the draft and send it again.",
        "لم تعد مراجعة التطبيق سارية. لم يُفتح أي تطبيق. راجع المسودة وأرسلها مرة أخرى.")

    /** Only an actual fresh composer Send can call this; lookup does not execute a task. */
    private fun requestLocalLaunchReview(clean: String, origin: LocalLauncherConfirmationScope) {
        if (pendingLocalLaunchReview != null || localLaunchLookupWork?.isCompleted == false) {
            localLaunchNotice("Wait for the current app lookup or review.", "انتظر انتهاء البحث عن التطبيق أو مراجعته.")
            return
        }
        val request = LocalLauncherLookupRequest(clean, offline = true, interactive = true,
            fastEnabled = true, freshUserSend = true, localLookupApproved = true)
        val review = PendingLocalLaunchReview(origin, request)
        pendingLocalLaunchReview = review
        // The modal prevents normal edits; also invalidate on observable scope
        // mutations while lookup or post-dismiss continuation is in progress.
        review.watch = lifecycleScope.launch {
            snapshotFlow {
                listOf(chatState.activeSessionId, chatState.composerText, chatState.isAgentMode,
                    uiState.activeTab, uiState.inferenceSource, uiState.executionMode,
                    uiState.fastRouterEnabled, chatState.historyLoaded, chatState.historyInteractionBlocked,
                    chatState.requiresComposerModeReview, chatState.pendingAttachments.size,
                    uiState.isRunning, chatState.isStreaming, chatState.isModelLoading,
                    uiState.accessibilityEnabled, uiState.resumableTask != null,
                    uiState.unreadableCheckpoint != null, checkpointCleanupRetry != null)
            }.collect {
                if (pendingLocalLaunchReview === review && !localLaunchScope().matchesOrigin(review.origin))
                    cancelPendingLocalLaunchReview()
            }
        }
        val app = applicationContext
        val work = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val response = withTimeoutOrNull(8_000L) {
                withContext(Dispatchers.IO) {
                    val result = LocalLauncherLookup.forApplication(app).resolveForReview(request)
                    val stamp = (result.result as? ExplicitAppIdentityResult.Candidate)?.let {
                        AndroidExplicitAppLaunchDriver.captureReviewStamp(app, request, it.identity)
                    }
                    result to stamp
                }
            }
            if (pendingLocalLaunchReview !== review) return@launch
            review.expiry?.cancel()
            val scope = localLaunchScope()
            if (!scope.matchesOrigin(review.origin) || !hasWindowFocus()) {
                releaseLocalLaunchReview(review, cancelWork = false)
                localLaunchReviewChanged()
                return@launch
            }
            val stamp = response?.second
            val choices = response?.first?.packageDraftChoices.orEmpty()
            if (response?.first?.result == ExplicitAppIdentityResult.Ambiguous && choices.isNotEmpty()) {
                showLocalLaunchDraftChoices(review, choices)
                return@launch
            }
            if (stamp == null) {
                releaseLocalLaunchReview(review, cancelWork = false)
                when (response?.first?.result) {
                    ExplicitAppIdentityResult.Ambiguous -> localLaunchNotice(
                        "More than one launcher matches. Use the exact package name or open the app manually.",
                        "يوجد أكثر من تطبيق مطابق. استخدم اسم الحزمة الدقيق أو افتح التطبيق يدويًا.")
                    ExplicitAppIdentityResult.NoExactMatch -> localLaunchNotice(
                        "No exact app match was found. Check the app name or open it manually.",
                        "لم يُعثر على تطبيق مطابق بالضبط. تحقق من الاسم أو افتحه يدويًا.")
                    else -> localLaunchNotice(
                        "A safe app identity could not be verified. Open the app manually.",
                        "تعذّر التحقق من هوية تطبيق آمنة. افتح التطبيق يدويًا.")
                }
                return@launch
            }
            showLocalLaunchReview(review, stamp)
        }
        review.work = work
        localLaunchLookupWork = work // canceled Binder work cannot publish or admit another lookup until drained
        work.invokeOnCompletion {
            mainHandler.post { if (localLaunchLookupWork === work) localLaunchLookupWork = null }
        }
        review.expiry = lifecycleScope.launch {
            delay(8_000L)
            if (pendingLocalLaunchReview === review && review.token == null) {
                releaseLocalLaunchReview(review, cancelWork = true)
                localLaunchNotice("App lookup timed out. Your draft is preserved.",
                    "انتهت مهلة البحث عن التطبيق. تم حفظ مسودتك.")
            }
        }
        work.start()
    }

    /**
     * The ambiguity dialog is only a draft editor. A choice is not a
     * confirmation and cannot reach runAgentGoal, a model or a driver.
     * The user must send the exact package draft separately; the ordinary
     * local lookup, stamp confirmation and strict launch path then run fresh.
     */
    private fun showLocalLaunchDraftChoices(review: PendingLocalLaunchReview, choices: List<String>) {
        val shownChoices = ExplicitAppIdentitySelector.freezePackageDraftChoices(choices, packageName)
        if (pendingLocalLaunchReview !== review ||
            !localLaunchScope().matchesOrigin(review.origin) || !hasWindowFocus() ||
            shownChoices == null || !review.focusFence.beginOwnDialog()) {
            releaseLocalLaunchReview(review, cancelWork = false)
            localLaunchReviewChanged()
            return
        }
        val ar = uiState.isArabic
        val openedAtMs = SystemClock.elapsedRealtime()
        val builder = AlertDialog.Builder(this)
        val adapter = object : android.widget.ArrayAdapter<String>(
            builder.context, android.R.layout.simple_list_item_1, shownChoices
        ) {
            override fun getView(position: Int, convertView: android.view.View?,
                                 parent: android.view.ViewGroup): android.view.View {
                val row = super.getView(position, convertView, parent)
                (row as? android.widget.TextView)?.apply {
                    setSingleLine(false)
                    setHorizontallyScrolling(false)
                    maxLines = Int.MAX_VALUE
                    ellipsize = null
                    breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
                    textDirection = android.view.View.TEXT_DIRECTION_LTR
                    contentDescription = shownChoices[position]
                }
                return row
            }
        }
        val dialog = builder
            .setTitle(if (ar) "اختر حزمة التطبيق (تعديل المسودة فقط)" else "Choose an app package (draft only)")
            .setAdapter(adapter, null)
            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
            .create()
        review.dialog = dialog
        val decor = dialog.window?.decorView
        if (decor == null) {
            releaseLocalLaunchReview(review, cancelWork = false)
            return
        }
        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (pendingLocalLaunchReview === review && review.dialog === dialog &&
                !review.focusFence.ownDialogFocusChanged(focused)) {
                releaseLocalLaunchReview(review, cancelWork = true)
            }
        }
        review.dialogFocusView = decor
        review.dialogFocusListener = listener
        try {
            val observer = decor.viewTreeObserver
            if (!observer.isAlive) {
                releaseLocalLaunchReview(review, cancelWork = false)
                return
            }
            observer.addOnWindowFocusChangeListener(listener)
        } catch (_: Exception) {
            releaseLocalLaunchReview(review, cancelWork = false)
            return
        }
        dialog.setOnDismissListener {
            if (pendingLocalLaunchReview === review && review.dialog === dialog)
                releaseLocalLaunchReview(review, cancelWork = true)
        }
        try {
            dialog.show()
        } catch (_: Exception) {
            releaseLocalLaunchReview(review, cancelWork = false)
            return
        }
        if (pendingLocalLaunchReview !== review) return
        if (decor.hasWindowFocus()) review.focusFence.ownDialogFocusChanged(true)
        val list = dialog.listView
        if (list == null) {
            releaseLocalLaunchReview(review, cancelWork = true)
            localLaunchReviewChanged()
            return
        }
        list.setOnItemClickListener { _, _, position, _ ->
            if (pendingLocalLaunchReview !== review || review.dialog !== dialog) return@setOnItemClickListener
            val selected = shownChoices.getOrNull(position)
            val focused = decor.hasWindowFocus()
            val draft = selected?.let {
                currentLocalPackageDraftChoice(review.origin, localLaunchScope(), it, shownChoices,
                    focused, openedAtMs, SystemClock.elapsedRealtime())
            }
            if (draft == null || !review.focusFence.approveOwnDialog(focused)) {
                releaseLocalLaunchReview(review, cancelWork = true)
                localLaunchReviewChanged()
                return@setOnItemClickListener
            }
            releaseLocalLaunchReview(review, cancelWork = false)
            beforeLocalLaunchScopeMutation()
            // This path only applies to whole app-open requests. No compound
            // action is truncated, and this mutation never submits the draft.
            chatState.composerText = draft
            localLaunchNotice(
                "Package added to your draft. Press Send to look up and review the exact app. No app was opened.",
                "أُضيفت الحزمة إلى المسودة. اضغط إرسال لمراجعة التطبيق المحدد. لم يُفتح أي تطبيق.")
        }
        review.expiry = lifecycleScope.launch {
            delay(LocalLauncherConfirmation.CONFIRM_WINDOW_MS)
            if (pendingLocalLaunchReview === review && review.dialog === dialog) {
                releaseLocalLaunchReview(review, cancelWork = true)
                localLaunchReviewChanged()
            }
        }
    }

    private fun showLocalLaunchReview(review: PendingLocalLaunchReview, stamp: LocalLauncherReviewStamp) {
        if (pendingLocalLaunchReview !== review || !localLaunchScope().matchesOrigin(review.origin)) {
            releaseLocalLaunchReview(review, cancelWork = false)
            return
        }
        val token = LocalLauncherConfirmation.begin(review.origin, stamp, hasWindowFocus(),
            SystemClock.elapsedRealtime())
        if (token == null) {
            releaseLocalLaunchReview(review, cancelWork = false)
            localLaunchReviewChanged()
            return
        }
        review.token = token
        if (!review.focusFence.beginOwnDialog()) {
            releaseLocalLaunchReview(review, cancelWork = false)
            localLaunchReviewChanged()
            return
        }
        val ar = uiState.isArabic
        // The only returned row is the exact selected identity. No launcher
        // inventory, install stamp, signature or local label is sent to a model.
        val packageLine = "\u2066${stamp.identity.packageName}\u2069"
        val componentLine = "\u2066${stamp.identity.activityName}\u2069"
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (ar) "فتح هذا التطبيق؟" else "Open this app?")
            .setMessage(if (ar)
                "${stamp.displayedLabel}\n\nالحزمة: $packageLine\nالمكوّن: $componentLine\n\nسيفتح هذا التطبيق فقط، دون تنفيذ إجراءات أخرى."
                else "${stamp.displayedLabel}\n\nPackage: $packageLine\nComponent: $componentLine\n\nOnly this app will be opened. No other actions will be attempted.")
            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
            .setPositiveButton(if (ar) "فتح" else "Open", null)
            .create()
        review.dialog = dialog
        val decor = dialog.window?.decorView
        if (decor == null) {
            releaseLocalLaunchReview(review, cancelWork = false)
            localLaunchReviewChanged()
            return
        }
        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (pendingLocalLaunchReview === review && review.dialog === dialog &&
                !review.focusFence.ownDialogFocusChanged(focused)) {
                releaseLocalLaunchReview(review, cancelWork = true)
            }
        }
        review.dialogFocusView = decor
        review.dialogFocusListener = listener
        try {
            val observer = decor.viewTreeObserver
            if (!observer.isAlive) {
                releaseLocalLaunchReview(review, cancelWork = false)
                return
            }
            observer.addOnWindowFocusChangeListener(listener)
        } catch (_: Exception) {
            releaseLocalLaunchReview(review, cancelWork = false)
            return
        }
        dialog.setOnDismissListener {
            if (pendingLocalLaunchReview === review && review.dialog === dialog) {
                detachLocalLaunchDialogFocus(review)
                review.dialog = null
                review.expiry?.cancel()
                if (token.onDialogDismissed(SystemClock.elapsedRealtime())) continueLocalLaunchReview(review, stamp)
                else releaseLocalLaunchReview(review, cancelWork = true)
            }
        }
        try {
            dialog.show()
        } catch (_: Exception) {
            releaseLocalLaunchReview(review, cancelWork = false)
            localLaunchReviewChanged()
            return
        }
        if (pendingLocalLaunchReview !== review) return
        if (decor.hasWindowFocus()) review.focusFence.ownDialogFocusChanged(true)
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            if (pendingLocalLaunchReview !== review || review.dialog !== dialog) return@setOnClickListener
            val focused = decor.hasWindowFocus()
            if (!token.approve(localLaunchScope(), focused, SystemClock.elapsedRealtime()) ||
                !review.focusFence.approveOwnDialog(focused)) {
                token.cancel()
                localLaunchReviewChanged()
            }
            dialog.dismiss()
        }
        review.expiry = lifecycleScope.launch {
            delay(LocalLauncherConfirmation.CONFIRM_WINDOW_MS)
            if (pendingLocalLaunchReview === review && review.dialog === dialog) {
                releaseLocalLaunchReview(review, cancelWork = true)
                localLaunchReviewChanged()
            }
        }
    }

    private fun continueLocalLaunchReview(review: PendingLocalLaunchReview, stamp: LocalLauncherReviewStamp) {
        val token = review.token ?: return
        val app = applicationContext
        val work = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            // Wait only for the same Activity to regain focus, not for a new
            // session/window. The token's original approval deadline never extends.
            while (!hasWindowFocus()) {
                if (pendingLocalLaunchReview !== review) return@launch
                // A focus loss after the first true callback is terminal even
                // if the final focus would later look identical.
                if (review.focusFence.isHostRegained()) {
                    releaseLocalLaunchReview(review, cancelWork = false)
                    return@launch
                }
                val waiting = token.consumeAfterDismiss(localLaunchScope(), false, null, SystemClock.elapsedRealtime())
                if (waiting != LocalLauncherConfirmation.AfterDismiss.WaitingForHost) {
                    releaseLocalLaunchReview(review, cancelWork = false)
                    localLaunchReviewChanged()
                    return@launch
                }
                delay(50L)
            }
            if (pendingLocalLaunchReview !== review || !localLaunchScope().matchesOrigin(review.origin) ||
                !review.focusFence.hostFocusChanged(true) || !review.focusFence.isHostRegained()) {
                releaseLocalLaunchReview(review, cancelWork = false)
                return@launch
            }
            val rechecked = withContext(Dispatchers.IO) {
                AndroidExplicitAppLaunchDriver.captureReviewStamp(app, review.request, stamp.identity)
            }
            if (pendingLocalLaunchReview !== review) return@launch
            // A fresh local read after the modal closes must match all reviewed
            // install/label/signing fields. Do not poll or reuse it if focus changed.
            val consumed = if (hasWindowFocus() && review.focusFence.isHostRegained()) token.consumeAfterDismiss(
                localLaunchScope(), true, rechecked, SystemClock.elapsedRealtime())
            else LocalLauncherConfirmation.AfterDismiss.Rejected
            if (consumed !is LocalLauncherConfirmation.AfterDismiss.Consumed) {
                releaseLocalLaunchReview(review, cancelWork = false)
                localLaunchReviewChanged()
                return@launch
            }
            val expectedDraft = review.origin.exactDraft
            val goal = review.request.goal
            releaseLocalLaunchReview(review, cancelWork = false)
            val consent = AtomicBoolean(true)
            val stopped = AtomicBoolean(false)
            activeExplicitLaunchConsent = consent
            activeExplicitLaunchStop = stopped
            val driver = AndroidExplicitAppLaunchDriver.forApplication(app, review.request, consumed.stamp,
                hostOwnedAndFocused = { consent.get() && activeInstance === this@MainActivity },
                cancelled = { stopped.get() })
            val launch = ConfirmedExplicitAppLaunch(goal, consumed.stamp.identity, driver,
                strictHostObservation = {
                    SilentExecAccessibilityService.get()?.observeFastLaunchForeground() ?: ScreenObservation("", emptyList())
                }, consentCurrent = { consent.get() })
            if (runAgentGoal(goal, freshComposerSend = true, confirmedLaunch = launch)) {
                if (chatState.composerText == expectedDraft) chatState.composerText = ""
            } else {
                invalidateExplicitLaunchConsent()
                stopExplicitLaunchDriver()
                localLaunchReviewChanged()
            }
        }
        review.work = work
        localLaunchLookupWork = work
        work.invokeOnCompletion {
            mainHandler.post { if (localLaunchLookupWork === work) localLaunchLookupWork = null }
        }
        review.expiry = lifecycleScope.launch {
            delay(LocalLauncherConfirmation.RETURN_FOCUS_WINDOW_MS)
            if (pendingLocalLaunchReview === review) {
                releaseLocalLaunchReview(review, cancelWork = true)
                localLaunchReviewChanged()
            }
        }
        work.start()
    }

    private fun runAgentGoal(
        goal: String,
        resumedTask: PersistedTaskState? = null,
        freshComposerSend: Boolean = false,
        confirmedLaunch: ConfirmedExplicitAppLaunch? = null
    ): Boolean {
        if (productLauncherChooser?.blocksAgent == true || productAppOpenReview?.blocksAgent == true || productLauncherDraft != null) return false
        if (!sessionVm.hasRuntimeAdmission()) return false
        // Do not admit a new Agent while this Activity is isolating its checkpoint.
        if (checkpointIsolationJob?.isCompleted == false) return false
        // Reserved internal recovery token is never a runnable composer goal.
        if (goal.trim() == STRICT_GENERIC_REVIEW_GOAL) {
            Toast.makeText(this, if (uiState.isArabic)
                "علامة الاسترداد الداخلية ليست أمرًا قابلًا للتنفيذ. راجع بطاقة الاسترداد إن ظهرت."
                else "This internal recovery marker is not a runnable command. Review the recovery card if present.",
                Toast.LENGTH_LONG).show()
            return false
        }
        pendingLocalLaunchReview?.let { pending ->
            if (!localLaunchScope().matchesOrigin(pending.origin)) cancelPendingLocalLaunchReview()
            else return false
        }
        if (chatState.historyInteractionBlocked && !requireChatHistory()) return false
        if (resumedTask == null && chatState.requiresComposerModeReview) {
            Toast.makeText(this, composerModeReviewMessage(), Toast.LENGTH_LONG).show()
            return false
        }
        // The explicit Resume callback supplies a stored checkpoint, not a newly
        // composed goal. Revalidate its full snapshot and exact goal before
        // exempting legacy persisted tasks from the new composer budget.
        if (resumedTask != null && !isCurrentResumeGoal(goal, resumedTask, TaskStateStore.load(this))) {
            return false
        }
        // Match the recovery card even for a stale Resume callback from an
        // older model-backed compound task. Never replay it through the fresh route.
        val reviewOnlyNotice = resumedTask?.let {
            checkpointReviewOnlyNotice(it, uiState.isArabic)
        }
        if (reviewOnlyNotice != null) {
            Toast.makeText(this, reviewOnlyNotice, Toast.LENGTH_LONG).show()
            return false
        }
        if (resumedTask == null && goal.length > MAX_COMPOSER_CHARS) {
            chatState.reportComposerLimitExceeded()
            return false
        }
        val clean = goal.trim()
        if (clean.isEmpty()) return false
        if (isAraReasonChatSelected()) {
            Toast.makeText(this, araReasonAgentBlockedMessage(), Toast.LENGTH_LONG).show()
            return false
        }
        if (chatState.pendingAttachments.isNotEmpty()) {
            val notice = if (uiState.isArabic) {
                "المرفقات لم تُرسل. استخدم وضع المحادثة لتحليلها، أو أزلها قبل تشغيل الوكيل."
            } else {
                "Attachments were not sent. Use Chat to analyze them, or remove them before starting the agent."
            }
            Toast.makeText(this, notice, Toast.LENGTH_LONG).show()
            return false
        }
        if (!uiState.isRunning && sessionVm.agentModelWork.blocksRuntimeMutation(
                false, chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork
            )) {
            // Cancellation does not stop an already dispatched synchronous action.
            val drainingMessage = if (uiState.isArabic) {
                "انتظر حتى يتوقف تنفيذ المهمة السابقة، ثم حاول مرة أخرى."
            } else {
                "Wait for the previous task to stop, then try again."
            }
            Toast.makeText(this, drainingMessage, Toast.LENGTH_SHORT).show()
            return false
        }
        if (uiState.isRunning) {
            val busyMsg = if (uiState.isArabic) {
                "الوكيل قيد التنفيذ حالياً. أوقفه أولاً أو انتظر انتهاء المهمة."
            } else {
                "Agent is already running. Stop it first or wait for the current task to finish."
            }
            uiState.traceItems.add(TraceItem.Error(message = busyMsg))
            if (chatState.isAgentMode && chatState.historyLoaded) {
                chatState.messages.add(ChatMessage(role = ChatRole.ASSISTANT, content = busyMsg))
            }
            Toast.makeText(this, busyMsg, Toast.LENGTH_SHORT).show()
            return false
        }

        // An unreadable slot stays preserved rather than being overwritten by
        // a differently routed Agent task. Keep the current editable draft.
        reloadInterruptedTask()
        if (uiState.unreadableCheckpoint != null) {
            Toast.makeText(this, if (uiState.isArabic)
                "تعذّر التحقق من نقطة المهمة المحفوظة. راجع خيارات الاسترداد أو نفّذ المهمة يدويًا."
                else "The saved checkpoint cannot be verified. Review recovery or perform the task manually.",
                Toast.LENGTH_LONG).show()
            return false
        }
        // The strict review marker may be temporarily unreadable while its
        // exact cleanup is uncertain. Ask the store, not just the UI cache,
        // before any new Agent route, composer clearing or model preparation.
        if (TaskStateStore.strictGenericReviewRequired(this)) {
            val notice = if (uiState.resumableTask?.isStrictGenericReviewOnly() == true)
                strictGenericCheckpointReviewNotice(uiState.isArabic)
            else if (checkpointCleanupRetry != null) {
                if (uiState.isArabic) "حذف نقطة الاستئناف غير مؤكد. أعد محاولة الحذف قبل بدء مهمة جديدة."
                else "Checkpoint cleanup is uncertain. Retry cleanup before starting a new task."
            } else {
                if (uiState.isArabic) "تعذّر التحقق من نقطة المهمة المحفوظة. راجع خيارات الاسترداد قبل بدء مهمة جديدة."
                else "The saved checkpoint cannot be verified. Review recovery before starting a new task."
            }
            Toast.makeText(this, notice, Toast.LENGTH_LONG).show()
            return false
        }
        val modelFreeResume = resumedTask?.modelFree == true
        val diagnosticConfig = currentAgentDiagnosticConfiguration()
        val fastPathEnabled = diagnosticConfig.fastPath
        val inferenceSource = diagnosticConfig.source
        val executionMode = diagnosticConfig.mode
        uiState.fastRouterEnabled = fastPathEnabled
        val localFastEnabled = fastPathEnabled && inferenceSource == InferenceSource.OFFLINE
        val ordinaryResume = resumedTask != null && !modelFreeResume
        fun recordRoute(route: AgentAdmissionDiagnostics.Route) = CrashDiagnosticStore.recordEvent(
            "AGENT_ADMISSION", AgentAdmissionDiagnostics.route(diagnosticConfig, route, resumedTask != null)
        )
        fun recordDenial(reason: AgentAdmissionDiagnostics.Denial) = CrashDiagnosticStore.recordEvent(
            "AGENT_ADMISSION", AgentAdmissionDiagnostics.denied(reason)
        )
        val launchBlock = FastIntentRouter.explicitLaunchBlock(clean,
            inferenceSource == InferenceSource.OFFLINE, executionMode == ExecutionMode.INTERACTIVE,
            fastPathEnabled, resumedTask != null, diagnosticConfig.serviceConnected)
        if (launchBlock != null) {
            recordRoute(AgentAdmissionDiagnostics.Route.UNAVAILABLE)
            val notice = when (launchBlock) {
                ExplicitLaunchBlock.FAST_PATH_DISABLED -> {
                    recordDenial(AgentAdmissionDiagnostics.Denial.FAST_PATH_DISABLED)
                    if (uiState.isArabic)
                        "المسار السريع متوقف. فعّله من الإعدادات لفتح التطبيق، أو افتحه يدويًا. تم حفظ مسودتك."
                    else "Fast Path is off. Enable Fast Path in Settings to open this app, or open it manually. Your draft is preserved."
                }
                ExplicitLaunchBlock.SCREEN_CONTROL_UNAVAILABLE -> {
                    recordDenial(AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED)
                    uiState.accessibilityEnabled = SilentExecAccessibilityService.get() != null
                    if (uiState.isArabic)
                        "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات وأرسل المسودة يدويًا."
                    else "Screen control is not connected. Enable SilentExec in Manage permissions and send this draft manually."
                }
            }
            Toast.makeText(this, notice, Toast.LENGTH_LONG).show()
            return false
        }
        val fastIntent = FastIntentRouter.select(clean, localFastEnabled, ordinaryResume)
        val deterministicSearch = WhatsAppSearchPlanner.parse(clean, localFastEnabled, ordinaryResume) != null
        val compoundAdmission = YouTubeSearchHarness.compoundAdmission(clean, inferenceSource,
            executionMode, fastPathEnabled, resumedTask != null)
        val youtubeRequest = if (compoundAdmission != null) compoundAdmission.admitted else
            YouTubeSearchHarness.parseTask(clean, localFastEnabled && executionMode == ExecutionMode.INTERACTIVE,
                resumedTask != null)
        val youtubeSearch = youtubeRequest != null
        val compoundNotice = compoundAdmission?.notice(uiState.isArabic)
        if (compoundAdmission != null && compoundNotice != null) {
            recordRoute(AgentAdmissionDiagnostics.Route.UNAVAILABLE)
            compoundAdmission.blockers.forEach { reason ->
                recordDenial(when (reason) {
                    YouTubeSearchHarness.CompoundBlocker.REVIEW_ONLY_RESUME -> AgentAdmissionDiagnostics.Denial.FRESH_TASK_REQUIRED
                    YouTubeSearchHarness.CompoundBlocker.OFFLINE_REQUIRED -> AgentAdmissionDiagnostics.Denial.OFFLINE_REQUIRED
                    YouTubeSearchHarness.CompoundBlocker.INTERACTIVE_REQUIRED -> AgentAdmissionDiagnostics.Denial.INTERACTIVE_REQUIRED
                    YouTubeSearchHarness.CompoundBlocker.FAST_PATH_DISABLED -> AgentAdmissionDiagnostics.Denial.FAST_PATH_DISABLED
                })
            }
            Toast.makeText(this, compoundNotice, Toast.LENGTH_LONG).show()
            return false
        }
        // A fresh explicit unknown-app launch never falls back to a generic
        // local model on this self-window. Authenticated ordinary Resume and
        // remote/preview routes retain their earlier admission policy.
        val explicitLocalShape = shouldUseFreshExplicitLocalLaunchAdmission(clean,
            inferenceSource, executionMode, resumedTask,
            existingTypedRoute = fastIntent != null || deterministicSearch || youtubeSearch)
        if (confirmedLaunch != null && (!explicitLocalShape || confirmedLaunch.exactGoal != clean ||
                !confirmedLaunch.consentCurrent() || !freshComposerSend ||
                !localLaunchScope().isEligible() || !hasWindowFocus() || resumedTask != null)) return false
        if (explicitLocalShape && confirmedLaunch == null) {
            val scope = localLaunchScope()
            if (!freshComposerSend || resumedTask != null || scope.exactDraft.trim() != clean ||
                !scope.isEligible() || !hasWindowFocus()) {
                recordRoute(AgentAdmissionDiagnostics.Route.UNAVAILABLE)
                recordDenial(when {
                    !fastPathEnabled -> AgentAdmissionDiagnostics.Denial.FAST_PATH_DISABLED
                    executionMode != ExecutionMode.INTERACTIVE -> AgentAdmissionDiagnostics.Denial.INTERACTIVE_REQUIRED
                    !scope.serviceConnected -> AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED
                    scope.checkpoint != LocalLauncherConfirmationScope.Checkpoint.EMPTY ->
                        AgentAdmissionDiagnostics.Denial.SAVED_TASK_REVIEW_REQUIRED
                    else -> AgentAdmissionDiagnostics.Denial.FRESH_TASK_REQUIRED
                })
                showLocalLaunchAdmissionNotice(scope)
                return false
            }
            requestLocalLaunchReview(clean, scope)
            return false // the actual composer retains the exact editable draft
        }
        val usesDeterministic = fastIntent != null || deterministicSearch || youtubeSearch || confirmedLaunch != null
        if (modelFreeResume && !usesDeterministic) {
            recordRoute(AgentAdmissionDiagnostics.Route.UNAVAILABLE)
            recordDenial(when {
                inferenceSource != InferenceSource.OFFLINE -> AgentAdmissionDiagnostics.Denial.OFFLINE_REQUIRED
                !fastPathEnabled -> AgentAdmissionDiagnostics.Denial.FAST_PATH_DISABLED
                else -> AgentAdmissionDiagnostics.Denial.SAVED_TASK_REVIEW_REQUIRED
            })
            val notice = if (uiState.isArabic) {
                "هذه المهمة محلية دون نموذج. فعّل المسار السريع ووضع عدم الاتصال لاستئنافها."
            } else "This model-free task requires Offline mode and Fast Path to resume."
            Toast.makeText(this, notice, Toast.LENGTH_LONG).show()
            return false
        }

        recordRoute(when {
            youtubeSearch -> AgentAdmissionDiagnostics.Route.ONE_SHOT_SEARCH
            deterministicSearch -> AgentAdmissionDiagnostics.Route.DETERMINISTIC_SEARCH
            fastIntent != null || confirmedLaunch != null -> AgentAdmissionDiagnostics.Route.EXACT_LAUNCH
            else -> AgentAdmissionDiagnostics.Route.GENERIC
        })
        // Model-free routes still require live screen control for real device actions.
        val requiresScreenControl = executionMode != ExecutionMode.DRY_RUN
        val connectedScreenControl = { SilentExecAccessibilityService.get() != null }
        val screenControlUnavailable = if (uiState.isArabic)
            "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات ثم أعد المحاولة يدوياً. للمحادثة أو المحاكاة لا تحتاج إلى هذه الصلاحية."
            else "Screen control is not connected. Enable SilentExec in Manage permissions, then retry manually. Chat and simulation do not need this permission."
        uiState.accessibilityEnabled = connectedScreenControl()
        if (requiresScreenControl && !uiState.accessibilityEnabled) {
            recordDenial(AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED)
            Toast.makeText(this, screenControlUnavailable, Toast.LENGTH_LONG).show()
            return false
        }

        val originSessionId = chatState.activeSessionId
        uiState.composerText = ""
        uiState.currentPhase = AgentPhase.PREPARING
        uiState.isRunning = true
        uiState.runningSessionId = originSessionId
        uiState.updateRunPlan(originSessionId) { clear() }
        uiState.appendRunTrace(originSessionId, TraceItem.UserGoal(text = clean))

        val currentRuntime = if (usesDeterministic) null else activeRuntimeEngine()
        var phaseRecorder: AgentPhaseJournal.Recorder? = null
        val phaseRuntime = when {
            usesDeterministic -> AgentRuntimeKind.DETERMINISTIC
            settings.inferenceSource != InferenceSource.OFFLINE -> AgentRuntimeKind.REMOTE
            currentRuntime?.runtimeType == ModelRuntimeType.LITERT_LM -> AgentRuntimeKind.LITERT
            else -> AgentRuntimeKind.GGUF
        }
        lateinit var engine: AgentOrchestrator
        engine = AgentOrchestrator(
            settings = settings,
            observer = when {
                deterministicSearch -> ScreenObserver {
                    SilentExecAccessibilityService.get()?.observeDeterministicSearch()
                        ?: ScreenObservation("", emptyList())
                }
                fastIntent != null || youtubeSearch || confirmedLaunch != null -> ScreenObserver {
                    SilentExecAccessibilityService.get()?.observeFastLaunchForeground()
                        ?: ScreenObservation("", emptyList())
                }
                else -> AgentOrchestrator.defaultObserver()
            },
            approvalAwarePerformer = { cmd, mode, explicitlyApproved ->
                if (mode == ExecutionMode.DRY_RUN) {
                    ActionExecutionResult.Success(
                        detail = "DRY_RUN simulated: ${cmd.action.wireName}(${cmd.target ?: ""})",
                        verified = true
                    )
                } else {
                    executor.executeVerified(cmd, confirmed = (mode == ExecutionMode.SILENT && explicitlyApproved))
                }
            },
            llamaEngine = llamaEngine.takeUnless { usesDeterministic },
            runtimeEngine = currentRuntime,
            context = this,
            resumedCheckpoint = resumedTask,
            fastIntent = fastIntent,
            fastLaunchForeground = {
                SilentExecAccessibilityService.get()?.verifyFastLaunchActivePackage().orEmpty()
            },
            deterministicSearchEnabled = deterministicSearch,
            phaseObserver = { phase ->
                phaseRecorder?.mark(phase)
                postOwned {
                    if (activeEngine === engine && uiState.ownsRunTrace(originSessionId)) uiState.currentPhase = phase
                }
            },
            youtubeSearchIntent = if (youtubeSearch) executor::dispatchExactYouTubeSearch else null,
            screenControlAvailable = connectedScreenControl,
            explicitAppLaunch = confirmedLaunch
        )
        activeEngine = engine
        overlayController.show(
            initialText = if (uiState.isArabic) "SilentExec: جارٍ التنفيذ..." else "SilentExec: Running...",
            onCancel = { if (activeEngine === engine) stopAgent() }
        )
        activeAgentJob?.cancel()
        val usesLocalModel = !usesDeterministic && settings.inferenceSource == InferenceSource.OFFLINE
        val agentJob = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var preparation = LocalModelPreparation.READY
            val screenControlRejected = java.util.concurrent.atomic.AtomicBoolean(false)
            // The waiter can time out while its native preparation still owns
            // the runtime. Retire only after both actual worker and outer job end.
            val phaseRetirement = AgentPhaseRetirement { phaseRecorder?.retire() }
            val reportUnavailable = {
                postOwned {
                    if (activeEngine === engine && uiState.ownsRunTrace(originSessionId)) {
                        recordDenial(when {
                            screenControlRejected.get() -> AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED
                            preparation == LocalModelPreparation.TIMED_OUT -> AgentAdmissionDiagnostics.Denial.PREPARATION_TIMED_OUT
                            else -> AgentAdmissionDiagnostics.Denial.PREPARATION_FAILED
                        })
                    }
                    val message = if (screenControlRejected.get()) {
                        uiState.accessibilityEnabled = connectedScreenControl()
                        screenControlUnavailable
                    } else if (preparation == LocalModelPreparation.TIMED_OUT) {
                        localModelWaitTimeoutMessage()
                    } else if (uiState.isArabic) {
                        "تعذّر تحميل النموذج المحلي. اختر نموذجًا متوافقًا من تبويب النماذج."
                    } else {
                        "The local model could not be loaded. Choose a compatible model in Models."
                    }
                    handleAgentEvent(engine, originSessionId, AgentTraceEvent.Failed(message))
                }
            }
            try {
                phaseRecorder = AgentPhaseJournal.begin(applicationContext, phaseRuntime)
                val ran = runAgentWhenModelIsReady(
                    prepare = {
                        screenControlRejected.set(requiresScreenControl && !connectedScreenControl())
                        if (!screenControlRejected.get() && usesLocalModel) {
                            phaseRetirement.beginPreparation()
                            preparation = awaitTrackedLocalModelPreparation(
                                modelLoadExecutor,
                                sessionVm.agentModelWork,
                                onPreparationDrained = phaseRetirement::preparationDrained
                            ) {
                                if (requiresScreenControl && !connectedScreenControl()) {
                                    screenControlRejected.set(true)
                                    false
                                } else ensureLocalModelLoadedBlocking(publishChatUi = false, forAgent = true)
                            }
                        }
                        !screenControlRejected.get() && preparation == LocalModelPreparation.READY
                    },
                    run = {
                        engine.run(clean) { event ->
                            postOwned { handleAgentEvent(engine, originSessionId, event) }
                        }
                    }
                )
                if (!ran) reportUnavailable()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Preparation/execution failures are recoverable task failures,
                // not uncaught exceptions on lifecycleScope's IO dispatcher.
                CrashDiagnosticStore.recordEvent("AGENT_WORKER", failure.javaClass.simpleName)
                postOwned {
                    handleAgentEvent(engine, originSessionId, AgentTraceEvent.Failed(
                        if (uiState.isArabic) "توقّف تنفيذ الوكيل بسبب خطأ. راجع آخر إجراء قبل المحاولة مرة أخرى."
                        else "Agent execution was interrupted by an error. Review the last action before trying again."
                    ))
                }
            } finally {
                try {
                    // Completion or Stop can occur with another app in the
                    // foreground. Keep the bounded native context and defer any
                    // larger Chat allocation to the next explicit Chat preparation.
                    // Cancellation or timed-out native preparation is still drained
                    // by AgentPhaseRetirement before the runtime is reusable.
                    if (usesLocalModel && currentRuntime?.runtimeType == ModelRuntimeType.LLAMA_CPP &&
                        llamaEngine.hasPendingChatContextRestore()) {
                        postOwned {
                            if (activeEngine == null || activeEngine === engine) {
                                chatState.activeEngineContextLimit = llamaEngine.activeRuntimeCtx
                                chatState.contextWarning = if (uiState.isArabic) {
                                    "سيُجهَّز سياق المحادثة عند إرسال الرسالة التالية."
                                } else "Chat context will be prepared when you send the next message."
                            }
                        }
                    }
                } finally {
                    phaseRetirement.outerFinished()
                }
            }
        }
        // Register the actual outer worker before it can reserve preparation
        // or begin inference on Dispatchers.IO.
        if (!sessionVm.agentModelWork.track(agentJob)) {
            agentJob.cancel()
            activeEngine = null
            uiState.isRunning = false
            uiState.currentPhase = null
            uiState.runningSessionId = null
            uiState.composerText = clean
            overlayController.hide()
            return false
        }
        activeAgentJob = agentJob
        if (confirmedLaunch != null) {
            val workerOwner = sessionVm
            // Explicit dispatch/settlement is synchronous within engine.run.
            // Register after tracking, before LAZY start: completion follows
            // the real outer worker and its final settlement. Resolve the
            // current Activity on Main, including a configuration recreation.
            agentJob.invokeOnCompletion {
                mainHandler.post {
                    val current = activeInstance ?: return@post
                    val admitted = current.ownedActivityInitialized &&
                        !current.isDestroyed && !current.isFinishing &&
                        current.sessionVm === workerOwner && current.sessionVm.hasRuntimeAdmission()
                    refreshExplicitLaunchCheckpointAfterDrain(
                        workerOwner = workerOwner,
                        currentOwner = current.sessionVm,
                        currentActivityAdmitted = admitted,
                        hasActiveRun = current.activeEngine != null || current.uiState.isRunning ||
                            current.activeAgentJob != null,
                        reloadCurrentStore = current::reloadInterruptedTask
                    )
                }
            }
        }
        agentJob.start()
        return true
    }

    private fun handleAgentEvent(
        engine: AgentOrchestrator,
        originSessionId: String,
        event: AgentTraceEvent
    ) {
        // Callbacks queued before Stop must not reopen prompts or finish a later run.
        // The admitted engine keeps its originating conversation across UI navigation.
        if (activeEngine !== engine || !uiState.ownsRunTrace(originSessionId)) return
        when (event) {
            is AgentTraceEvent.Started -> {
                overlayController.updateStatus(
                    if (uiState.isArabic) "بدء التنفيذ..." else "Starting..."
                )
            }
            is AgentTraceEvent.Observed -> {
                CrashDiagnosticStore.updateRuntimeSnapshot(lastStep = "Step ${event.step}: Observation complete (${event.elementCount} nodes)")
                uiState.appendRunTrace(originSessionId,
                    TraceItem.Observation(
                        step = event.step,
                        packageName = event.packageName,
                        elementCount = event.elementCount,
                        screenChanged = event.previousScreenChanged
                    )
                )
                overlayController.updateStatus(
                    if (uiState.isArabic) "خطوة ${event.step}: قراءة الشاشة" else "Step ${event.step}: Observing screen"
                )
            }
            is AgentTraceEvent.Thinking -> {
                CrashDiagnosticStore.updateRuntimeSnapshot(lastStep = "Step ${event.step}: Thinking")
                startThinkingTicker(event.step)
                overlayController.updateStatus(
                    if (uiState.isArabic) "خطوة ${event.step}: تفكير..." else "Step ${event.step}: Thinking..."
                )
            }
            is AgentTraceEvent.Reasoned -> {
                stopThinkingTicker()
                CrashDiagnosticStore.updateRuntimeSnapshot(lastStep = "Step ${event.step}: ${event.command.action.wireName}")
                uiState.appendRunTrace(originSessionId,
                    TraceItem.Reasoning(
                        step = event.step,
                        thought = event.thought,
                        actionWire = event.command.action.wireName,
                        target = event.command.target.orEmpty(),
                        technicalDetails = event.rawJson.ifBlank { null }
                    )
                )
                overlayController.updateStatus(
                    if (uiState.isArabic) {
                        "خطوة ${event.step}: تنفيذ ${event.command.action.wireName}"
                    } else {
                        "Step ${event.step}: Executing ${event.command.action.wireName}"
                    }
                )
            }
            is AgentTraceEvent.ConfirmRequired -> {
                val resolvedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
                lateinit var confirmItem: TraceItem.Confirmation
                val resolveDecision: (Boolean) -> Unit = { approved ->
                    if (activeEngine === engine && uiState.ownsRunTrace(originSessionId) &&
                        resolvedOnce.compareAndSet(false, true)) {
                        uiState.activeTakeOverPrompt = null
                        uiState.resolveRunConfirmation(originSessionId, confirmItem.id, approved)
                        overlayController.hideConfirmation()
                        FloatingBubbleService.hideConfirmation()
                        event.respond(approved)
                    }
                }
                confirmItem = TraceItem.Confirmation(
                    step = event.step,
                    command = event.command,
                    reason = event.reason,
                    onRespond = resolveDecision
                )
                uiState.appendRunTrace(originSessionId, confirmItem)
                uiState.activeTakeOverPrompt = TakeOverPromptState(
                    step = event.step,
                    title = if (uiState.isArabic) "تأكيد أو تولي التحكم" else "Approve or Take Over",
                    reason = "${event.command.action.wireName}: ${event.command.target ?: event.reason}",
                    onApprove = { resolveDecision(true) },
                    onTakeOver = {
                        if (activeEngine === engine && uiState.ownsRunTrace(originSessionId)) {
                            resolveDecision(false)
                            stopAgent()
                        }
                    },
                    onCancel = { resolveDecision(false) }
                )
                val summary = "${event.command.action.wireName}: ${event.command.target ?: event.reason}"
                overlayController.showConfirmation(summary, resolveDecision)
                if (FloatingBubbleService.isRunning()) {
                    FloatingBubbleService.showConfirmation(summary, resolveDecision)
                }
            }
            is AgentTraceEvent.Acted -> {
                uiState.appendRunTrace(originSessionId,
                    TraceItem.ActionResult(
                        step = event.step,
                        success = event.result.success,
                        message = event.result.message
                    )
                )
                if (event.step == 0 && event.result.success) {
                    uiState.updateRunPlan(originSessionId) {
                        if (isNotEmpty()) {
                            this[0] = this[0].copy(status = com.silentexec.android.exec.PlanStepStatus.DONE)
                            if (size > 1 && this[1].status == com.silentexec.android.exec.PlanStepStatus.PENDING) {
                                this[1] = this[1].copy(status = com.silentexec.android.exec.PlanStepStatus.IN_PROGRESS)
                            }
                        }
                    }
                }
            }
            is AgentTraceEvent.PlanStepUpdated -> {
                uiState.updateRunPlan(originSessionId) {
                    for (i in indices) {
                        val newStatus = when {
                            i < event.completedCount -> com.silentexec.android.exec.PlanStepStatus.DONE
                            i == event.completedCount -> com.silentexec.android.exec.PlanStepStatus.IN_PROGRESS
                            else -> com.silentexec.android.exec.PlanStepStatus.PENDING
                        }
                        if (this[i].status != newStatus) this[i] = this[i].copy(status = newStatus)
                    }
                }
            }
            is AgentTraceEvent.Finished -> {
                uiState.appendRunTrace(originSessionId,
                    TraceItem.Summary(text = event.summary, stepsTaken = event.stepsTaken, source = event.source)
                )
                finishAgentRun(originSessionId)
                overlayController.updateStatus(event.source.displayLabel(uiState.isArabic))
                overlayController.hide()
            }
            is AgentTraceEvent.Failed -> {
                uiState.accessibilityEnabled = SilentExecAccessibilityService.get() != null
                CrashDiagnosticStore.recordEvent("AGENT_ERR", "Agent task failed")
                val details = CrashDiagnosticStore.getEvents().takeLast(5).joinToString("\n") { it.formatLine() }
                uiState.appendRunTrace(originSessionId,
                    TraceItem.Error(
                        message = event.message,
                        technicalDetails = details,
                        step = event.step
                    )
                )
                finishAgentRun(originSessionId)
                overlayController.updateStatus(if (uiState.isArabic) "تعذّر إكمال المهمة" else "Agent task failed")
                overlayController.hide()
            }
            AgentTraceEvent.Cancelled -> {
                uiState.appendRunTrace(originSessionId,
                    TraceItem.Error(message = if (uiState.isArabic) "تم إيقاف المهمة" else "Task cancelled")
                )
                finishAgentRun(originSessionId)
                overlayController.hide()
            }
        }
    }

    // Clear the exact live engine before late callbacks; route the terminal
    // trace and close any confirmation while its origin is still owned.
    private fun finishAgentRun(originSessionId: String) {
        invalidateExplicitLaunchConsent()
        stopExplicitLaunchDriver()
        activeEngine = null
        stopThinkingTicker()
        activeAgentJob = null
        reloadInterruptedTask()
        uiState.dismissRunConfirmations(originSessionId)
        uiState.activeTakeOverPrompt = null
        uiState.isRunning = false
        uiState.currentPhase = null
        uiState.runningSessionId = null
        overlayController.hideConfirmation()
        FloatingBubbleService.hideConfirmation()
    }

    fun cancelAgentLoop() {
        postOwned { stopAgent() }
    }

    @androidx.annotation.MainThread
    internal fun tryStartFloatingAgentGoal(command: String): Boolean = runAgentGoal(command)

    private fun reloadInterruptedTask() {
        uiState.resumableTask = TaskStateStore.load(this)
        checkpointCleanupRetry = TaskStateStore.cleanupRetry(this)
        uiState.unreadableCheckpoint = TaskStateStore.unreadableRecovery(this)
    }

    private fun stopAgent(reason: String? = null) {
        val productPermit = activeProductOpenPermit
        if (productPermit != null) {
            // Keep the actual owner/engine/job visible until counted work drains.
            // A claim may already have launched the target; never report a fake cancellation.
            productPermit.revoke()
            activeEngine?.markCancelledOrReadCommittedExplicitFinish()
            setProductOpenNotice(ProductOpenNotice.STOPPING, productPermit.selection.origin)
            return
        }
        cancelPendingLocalLaunchReview()
        invalidateExplicitLaunchConsent()
        stopExplicitLaunchDriver()
        if (!sessionVm.hasRuntimeAdmission()) return
        val engine = activeEngine ?: return
        val originSessionId = uiState.runningSessionId
        // A verified explicit-launch settlement may have won the core lock
        // before its Finished event reached the main queue. Consume that exact
        // owned result rather than overwrite it with a misleading cancellation.
        val committed = engine.markCancelledOrReadCommittedExplicitFinish()
        if (committed != null && originSessionId != null && activeEngine === engine &&
            uiState.ownsRunTrace(originSessionId)) {
            handleAgentEvent(engine, originSessionId, committed)
            return
        }
        if (activeEngine !== engine) return
        activeEngine = null
        // Marking already fenced checkpoint writes; preserve the ordinary
        // native cancellation ordering after retiring the active UI owner.
        if (committed == null) engine.cancel()
        val stopNotice = reason ?: if (uiState.isArabic) "تم إيقاف المهمة" else "Task cancelled"
        val handoffWarning = if (engine.mayHaveDispatchedLanExecution()) {
            " " + com.silentexec.android.exec.lanExecutionUncertainNotice(uiState.isArabic)
        } else if (engine.mayHaveDispatchedExplicitAppLaunch()) {
            if (uiState.isArabic) " قد يكون طلب فتح التطبيق قد نُفّذ. راجع الهاتف قبل إعادة المحاولة."
            else " The app launch may have taken effect. Check the phone before retrying."
        } else if (engine.mayHaveDispatchedYouTubeSearch()) {
            if (uiState.isArabic) " قد يكون طلب بحث يوتيوب قد أُرسل. راجع التطبيق قبل إعادة المحاولة."
            else " YouTube search may have been dispatched. Check the app before retrying."
        } else ""
        activeAgentJob?.cancel()
        activeAgentJob = null
        reloadInterruptedTask()
        if (committed == null) llamaEngine.cancel()
        stopThinkingTicker()
        originSessionId?.let {
            uiState.dismissRunConfirmations(it)
            if (committed == null) uiState.appendRunTrace(it, TraceItem.Error(message = stopNotice + handoffWarning))
        }
        uiState.activeTakeOverPrompt = null
        uiState.isRunning = false
        uiState.currentPhase = null
        uiState.runningSessionId = null
        overlayController.hideConfirmation()
        FloatingBubbleService.hideConfirmation()
        overlayController.hide()
    }

    private fun onVoiceButtonClicked() {
        beforeLocalLaunchScopeMutation()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        voiceController?.let { vc ->
            vc.state.isOverlayOpen = true
            vc.startListening(uiState.isArabic)
        }
    }

    private fun selectPreset(preset: ProviderPreset) {
        if (uiState.selectedPresetId == preset.id) return
        beforeLocalLaunchScopeMutation()
        uiState.selectedPresetId = preset.id
        uiState.apiBaseUrl = preset.baseUrl
        uiState.apiModel = preset.defaultModel
    }

    private fun saveCloudConfig() {
        if (warnIfRuntimeBusy()) return
        if (!uiState.canActivateProvider) {
            uiState.setProviderFeedback(ProviderFeedbackKind.NEEDS_TEST,
                if (uiState.isArabic) "اختبر هذه الإعدادات أولًا." else "Test these settings first.")
            return
        }
        val preset = ProviderCatalog.findById(uiState.selectedPresetId)
        if (preset == null || preset.inferenceSource != InferenceSource.OPENAI_COMPAT) return
        beforeLocalLaunchScopeMutation()
        val saved = settings.saveVerifiedCloudConfig(
            preset = preset.id,
            base = uiState.apiBaseUrl.trim(),
            model = uiState.apiModel.trim(),
            key = uiState.apiKey.trim()
        )
        if (saved.isFailure) {
            uiState.setProviderFeedback(ProviderFeedbackKind.ACTIVATION_FAILED, if (uiState.isArabic)
                "تعذر حفظ المفتاح بأمان. لم تتغير إعدادات المزود."
            else "Could not securely store the key. Provider settings were not changed.")
            return
        }
        uiState.storedCloudVerified = settings.hasVerifiedCloudConfig()
        uiState.storedCloudModel = settings.openAiApiModel
        uiState.inferenceSource = InferenceSource.OPENAI_COMPAT
        uiState.activeProviderLabel = ProviderCatalog.activeDisplayLabel(settings)
        uiState.setProviderFeedback(ProviderFeedbackKind.ACTIVATED,
            if (uiState.isArabic) "تم تفعيل المزود المختبر." else "Verified provider activated.")
    }

    private fun testCloudConnection() {
        val revision = uiState.beginProviderTest() ?: return
        // Capture on the UI thread: a later settings edit does not change an
        // already dispatched request or what the connection receipt proves.
        val configuredMaxTokens = settings.maxOutputTokens
        val testBudget = providerVerificationOutputLimit(configuredMaxTokens)
        fun testBudgetNotice(ar: Boolean): String = if (ar) {
            if (configuredMaxTokens == 0) "اختبار محدود بـ $testBudget رمز إخراج (المحادثة غير محدودة)."
            else "حد إخراج الاختبار: $testBudget رمز."
        } else {
            if (configuredMaxTokens == 0) "Test capped at $testBudget output tokens (Chat is unlimited)."
            else "Test output limit: $testBudget tokens."
        }
        val preset = ProviderCatalog.findById(uiState.selectedPresetId)
        val client = CloudApiClient(
            baseUrl = uiState.apiBaseUrl.trim(),
            model = uiState.apiModel.trim(),
            apiKey = uiState.apiKey.trim()
        )
        val valid = preset?.inferenceSource == InferenceSource.OPENAI_COMPAT && client.model.isNotEmpty() &&
            (preset?.requiresApiKey == false || client.apiKey.isNotEmpty()) &&
            runCatching { CloudApiClient.validateProviderEndpoint(
                CloudApiClient.buildChatCompletionsUrl(client.baseUrl), client.apiKey.isNotBlank()
            ) }.isSuccess
        if (!valid) {
            if (uiState.completeProviderTest(revision, false)) {
                uiState.setProviderFeedback(ProviderFeedbackKind.INVALID_CONFIG,
                    providerErrorMessage(ProviderFailure(ProviderFailureKind.INVALID_CONFIG), uiState.isArabic))
            }
            return
        }
        uiState.setProviderFeedback(ProviderFeedbackKind.TESTING, testBudgetNotice(uiState.isArabic))
        lifecycleScope.launch {
            var finished = false
            try {
                val res = withContext(Dispatchers.IO) {
                    client.verifyChatStream(configuredMaxTokens, isCancelled = { !isActive })
                }
                if (uiState.completeProviderTest(revision, res.isSuccess)) {
                    uiState.setProviderFeedback(
                        if (res.isSuccess) ProviderFeedbackKind.TEST_PASSED else ProviderFeedbackKind.TEST_FAILED,
                        res.fold(
                            onSuccess = { if (uiState.isArabic) "نجح اختبار المحادثة بهذا الحد. يمكنك التفعيل الآن." else "Chat test passed at this limit. You can activate now." },
                            onFailure = { providerErrorMessage(it, uiState.isArabic) }
                        ) + "\n" + testBudgetNotice(uiState.isArabic)
                    )
                }
                finished = true
            } finally {
                if (!finished && uiState.completeProviderTest(revision, false)) {
                    uiState.setProviderFeedback(ProviderFeedbackKind.CANCELLED,
                        (if (uiState.isArabic) "لم يكتمل الاختبار. لم يتم التحقق من الإعدادات."
                        else "The test did not complete. Settings are not verified.") + "\n" + testBudgetNotice(uiState.isArabic))
                }
            }
        }
    }

    // Wait only when a real legacy candidate exists. The waiting coroutine is
    // Activity-owned and untracked so it does not itself prevent runtime drain.
    // Admission and reservation are consecutive, on the main thread.
    private fun scheduleLegacyModelMigration() {
        val legacyModels = File(filesDir, "models")
        val targetModels = ModelDownloader.resolveModelsDir(this)
        fun hasCandidate() = legacyModels.absolutePath != targetModels.absolutePath &&
            legacyModels.listFiles()?.any {
                it.isFile && (it.extension.equals("gguf", true) || it.extension.equals("litertlm", true))
            } == true
        val previousMigration = sessionVm.legacyMigrationJob
        if (previousMigration?.isCompleted != false && !hasCandidate()) return
        legacyMigrationCoordinator = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (previousMigration != null && !previousMigration.isCompleted) {
                // The previous Activity may have cancelled its job while the
                // blocking copy was still in progress. Wait for the real return
                // before publishing inventory in this Activity, even if its
                // initial directory scan saw no candidate.
                previousMigration.join()
                if (sessionVm.hasRuntimeAdmission() && activeInstance === this@MainActivity && !isDestroyed) refreshModelsList()
            }
            if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this@MainActivity || !hasCandidate()) return@launch
            while (sessionVm.agentModelWork.blocksRuntimeMutation(
                    uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork
                )) {
                delay(250)
            }
            if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this@MainActivity || isDestroyed) return@launch
            val migrationJob = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                ModelDownloader.migrateLegacyModels(legacyModels, targetModels)
            }
            if (!sessionVm.agentModelWork.track(migrationJob)) {
                migrationJob.cancel()
                return@launch
            }
            sessionVm.legacyMigrationJob = migrationJob
            migrationJob.start()
            migrationJob.join()
            if (sessionVm.hasRuntimeAdmission() && activeInstance === this@MainActivity && !isDestroyed) refreshModelsList()
        }
    }

    private fun refreshModelsList() {
        sessionVm.modelInventoryRevision++
        val localFiles = modelDownloader.listDownloadedModels()
        applyModelsList(localFiles)
    }

    private fun applyModelsList(localFiles: List<File>) {
        val installedNames = localFiles.map { it.name }.toSet()
        val curated = GitHubReleaseClient.CURATED_EDGE_MODELS
        val previous = uiState.models.associateBy { it.release.filename }
        // Preserve any custom/in-flight card and its controls on recreation,
        // refresh, and completion of the independent migration worker.
        val remoteReleases = curated + previous.values.map { it.release }
            .filter { old -> old.downloadUrl.isNotBlank() && curated.none { it.filename == old.filename } }
        val releases = remoteReleases + localImportedModelReleases(localFiles, remoteReleases.map { it.filename }.toSet())
        val refreshed = releases.map { item ->
            val filename = item.filename
            val downloaded = installedNames.contains(filename)
            val active = settings.inferenceSource == InferenceSource.OFFLINE && settings.activeModelFile == filename
            val old = previous[filename]
            if (old != null && (sessionVm.isDownloadActive(filename) ||
                    old.status == DownloadStatus.PAUSED || old.status == DownloadStatus.ERROR)) {
                old.copy(isDownloaded = downloaded, isActive = active)
            } else ModelCardState(release = item, isDownloaded = downloaded, isActive = active)
        }
        uiState.models.clear()
        uiState.models.addAll(refreshed)
    }

    private fun startModelDownload(model: ModelCardState) {
        if (model.release.downloadUrl.isBlank() || warnIfRuntimeBusy()) return
        val original = java.lang.ref.WeakReference(this)
        sessionVm.startModelDownload(applicationContext, model) {
            // Legacy non-pinned behavior: only the original live Activity
            // may auto-activate. The retained VM publishes install progress
            // and terminal state independently of this optional callback.
            original.get()?.let { activity ->
                if (activeInstance === activity && !activity.isDestroyed && !activity.isFinishing) {
                    activity.activateLocalModel(model)
                }
            }
        }
    }

    private fun activateLocalModel(model: ModelCardState) {
        if (warnIfRuntimeBusy()) return
        beforeLocalLaunchScopeMutation()
        val file = modelDownloader.listDownloadedModels().firstOrNull { it.name == model.release.filename }
        if (file == null) {
            refreshModelsList()
            return
        }
        settings.providerPreset = "LOCAL_GGUF"
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.activeModelFile = model.release.filename
        llamaEngine.setModelFile(file)
        uiState.inferenceSource = InferenceSource.OFFLINE
        uiState.activeModelFile = model.release.filename
        CrashDiagnosticStore.updateRuntimeSnapshot(activeModel = model.release.filename)
        uiState.selectedPresetId = "LOCAL_GGUF"
        uiState.activeProviderLabel = ProviderCatalog.activeDisplayLabel(settings)
        refreshModelsList()
        loadActiveModelIfAvailable()
    }

    private fun loadActiveModelIfAvailable() {
        val lease = CompletableDeferred<Unit>()
        if (!sessionVm.agentModelWork.track(lease)) return
        try {
            modelLoadExecutor.execute {
                try {
                    ensureLocalModelLoadedBlocking()
                } finally {
                    lease.complete(Unit)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            lease.complete(Unit)
        }
    }

    private fun localModelWaitTimeoutMessage() = if (uiState.isArabic) {
        "انتهت مهلة انتظار النموذج المحلي. قد يستمر التحميل في الخلفية؛ انتظر قليلًا ثم أعد المحاولة."
    } else {
        "Waiting for the local model timed out. It may still be loading; wait a moment, then retry."
    }

    private fun ensureLocalModelLoadedBlocking(
        publishChatUi: Boolean = true,
        forAgent: Boolean = false
    ): Boolean {
        // Agent preparation has its own owner-checked progress and errors. Its
        // native load may outlive Stop, so it must never enqueue Chat UI updates.
        fun postChatUi(update: () -> Unit) {
            if (publishChatUi) postOwned { update() }
        }

        // A failed unload must not be treated as free memory or a safe
        // handover to another backend. Propagate false to all preparation
        // callers and publish a specific error when preparing Chat.
        fun releasePreviousRuntime(release: () -> Result<Unit>): Boolean {
            if (release().isSuccess) return true
            postChatUi {
                uiState.traceItems.add(
                    TraceItem.Error(message = if (uiState.isArabic)
                        "تعذّر تحرير النموذج المحلي السابق بأمان. أعد تشغيل التطبيق."
                    else "The previous local model could not be released safely. Restart the app.")
                )
            }
            return false
        }

        // Only a Chat request may restore a context that was temporarily
        // bounded for Agent. Both native load and restore run on this worker.
        fun prepareChatContext(): Boolean {
            if (!publishChatUi) return true
            val pending = llamaEngine.hasPendingChatContextRestore()
            val restored = llamaEngine.restoreChatContextAfterAgent()
            if (pending) postChatUi {
                chatState.activeEngineContextLimit = llamaEngine.activeRuntimeCtx
                chatState.contextWarning = when {
                    !restored -> if (uiState.isArabic) {
                        "تعذر تجهيز سياق المحادثة؛ حاول إرسال الرسالة مجددًا."
                    } else "Chat context could not be prepared; send the message again to retry."
                    llamaEngine.activeRuntimeCtx < llamaEngine.configuredContextSize -> if (uiState.isArabic) {
                        "يستخدم النموذج سياقًا أصغر من الحجم المطلوب."
                    } else "The model is using a smaller context than requested."
                    else -> null
                }
            }
            return restored
        }

        val selectedModelFile = settings.activeModelFile
        if (settings.inferenceSource != InferenceSource.OFFLINE || selectedModelFile.isBlank()) {
            return true
        }
        val file = OnDeviceLlamaEngine.resolveCanonicalModelFile(this, selectedModelFile)
        val runtimeType = ModelRuntimeType.fromFilename(selectedModelFile)
        if (runtimeType == ModelRuntimeType.LLAMA_CPP &&
            llamaEngine.isLoaded() && llamaEngine.requiresAraReasonReload(file.name)
        ) {
            val validationError = llamaEngine.validateModelFile(file)
            if (validationError != null) {
                postChatUi { uiState.traceItems.add(TraceItem.Error(message = validationError)) }
                return false
            }
            if (!releasePreviousRuntime(llamaEngine::releaseForBackendSwitch)) return false
        }
        if (runtimeType == ModelRuntimeType.LITERT_LM) {
            if (liteRtLmRuntime.isLoadedFor(file)) return true
            if (!file.isFile || file.length() <= 0L || !file.canRead()) return false
            if (!releasePreviousRuntime(llamaEngine::releaseForBackendSwitch)) return false
            postChatUi { chatState.isModelLoading = true }
            val startMs = System.currentTimeMillis()
            val res = liteRtLmRuntime.loadModel(
                modelFile = file,
                contextSize = settings.contextWindowSize.coerceIn(2048, 8192)
            )
            PerformanceMetrics.recordModelLoadMs(System.currentTimeMillis() - startMs, selectedModelFile)
            postChatUi {
                chatState.isModelLoading = false
                chatState.activeEngineContextLimit = liteRtLmRuntime.activeContextLimit()
                chatState.activeModelMaxContext = liteRtLmRuntime.modelMaxContext()
                res.onFailure { err ->
                    uiState.traceItems.add(
                        TraceItem.Error(message = err.message ?: "Failed to load LiteRT-LM model")
                    )
                }
            }
            return res.isSuccess && liteRtLmRuntime.isLoadedFor(file)
        } else {
            if (llamaEngine.isLoadedFor(file)) {
                return prepareChatContext()
            }
            if (!releasePreviousRuntime(liteRtLmRuntime::releaseForBackendSwitch)) return false
            llamaEngine.setModelFile(file)
            val validationError = llamaEngine.validateModelFile(file)
            if (validationError != null || !OnDeviceLlamaEngine.isNativeLoaded) return false
            postChatUi { chatState.isModelLoading = true }
            val startMs = System.currentTimeMillis()
            // Keep native loading on the preparation worker. Cancelling the
            // caller can stop its wait without letting a newer load overtake it.
            val res = if (forAgent) llamaEngine.loadAgentModelOnCurrentWorker(file)
            else llamaEngine.loadModelOnCurrentWorker(file)
            PerformanceMetrics.recordModelLoadMs(System.currentTimeMillis() - startMs, selectedModelFile)
            postChatUi {
                chatState.isModelLoading = false
                res.onFailure { err ->
                    uiState.traceItems.add(
                        TraceItem.Error(message = err.message ?: "Failed to load local model")
                    )
                }
            }
            return res.isSuccess && llamaEngine.isLoadedFor(file) && prepareChatContext()
        }
    }

    private fun importLocalModelUri(uri: Uri) {
        if (warnIfRuntimeBusy()) return
        beforeLocalLaunchScopeMutation()
        if (!sessionVm.startModelImport(applicationContext, uri, settings.modelSelectionStamp())) {
            val notice = if (sessionVm.isModelImportCleanupBlocked()) {
                if (uiState.isArabic) "تعذّر حذف ملف استيراد مؤقت. أعد تشغيل التطبيق قبل المحاولة."
                else "Temporary import cleanup is uncertain. Restart the app before retrying."
            } else if (sessionVm.isModelImportTransferBusy()) {
                if (uiState.isArabic) "لا يزال موفّر الملف يستجيب. يمكنك استخدام النماذج الأخرى؛ انتظر أو أعد تشغيل التطبيق قبل استيراد جديد."
                else "The file provider is still responding. You can use other models; wait or restart before importing again."
            } else if (uiState.isArabic) "هناك استيراد قيد التنفيذ أو نتيجة تنتظر المراجعة."
            else "A model import is still running or awaiting review."
            Toast.makeText(this, notice, Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeRetainedModelImport() {
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                sessionVm.modelImportWaiting.collect { waiting ->
                    if (!waiting || !ownedActivityInitialized || !sessionVm.hasRuntimeAdmission() ||
                        activeInstance !== this@MainActivity || isDestroyed ||
                        !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) ||
                        !sessionVm.takeModelImportWaitingNotice()) return@collect
                    val notice = if (uiState.isArabic) "تم نسخ ملف النموذج. انتظر انتهاء العمل الحالي لتثبيته."
                    else "Model file copied. Waiting for current work to finish before installing."
                    Toast.makeText(this@MainActivity, notice, Toast.LENGTH_SHORT).show()
                }
            }
        }
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                sessionVm.modelImportOutcome.collect { outcome ->
                    if (outcome == null || !ownedActivityInitialized || !sessionVm.hasRuntimeAdmission() ||
                        activeInstance !== this@MainActivity || isDestroyed ||
                        !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@collect
                    val current = sessionVm.takeModelImport(outcome) ?: return@collect
                    when (current) {
                        is RetainedModelImport.Outcome.Installed -> {
                            val dest = current.file
                            val stillInstalled = GgufFileStamp.read(dest) == current.stamp
                            val maySelect = stillInstalled && settings.modelSelectionStamp() == current.request.selection &&
                                !sessionVm.agentModelWork.blocksRuntimeMutation(
                                    uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork
                                )
                            if (maySelect) {
                                beforeLocalLaunchScopeMutation()
                                settings.providerPreset = "LOCAL_GGUF"
                                settings.inferenceSource = InferenceSource.OFFLINE
                                settings.activeModelFile = dest.name
                                uiState.inferenceSource = InferenceSource.OFFLINE
                                uiState.activeModelFile = dest.name
                                uiState.selectedPresetId = "LOCAL_GGUF"
                                uiState.activeProviderLabel = ProviderCatalog.activeDisplayLabel(settings)
                            }
                            refreshModelsList()
                            if (maySelect) loadActiveModelIfAvailable()
                            val notice = when {
                                !stillInstalled -> if (uiState.isArabic) "ملف النموذج المستورد لم يعد متاحًا. راجع قائمة النماذج."
                                    else "The imported model file is no longer available. Review Models."
                                maySelect -> if (uiState.isArabic) "تم استيراد النموذج: ${dest.name}" else "Imported model: ${dest.name}"
                                else -> if (uiState.isArabic) "تم استيراد ${dest.name}. اختره من قائمة النماذج."
                                    else "Imported ${dest.name}. Select it from Models."
                            }
                            Toast.makeText(this@MainActivity, notice, Toast.LENGTH_SHORT).show()
                        }
                        is RetainedModelImport.Outcome.Failed -> {
                            val notice = if (current.cleanupUncertain) {
                                if (uiState.isArabic) "فشل الاستيراد وتعذّر حذف الملف المؤقت. أعد تشغيل التطبيق قبل المحاولة."
                                else "Import failed and temporary-file cleanup is uncertain. Restart the app before retrying."
                            } else if (uiState.isArabic) "تعذّر استيراد النموذج. تحقق من الملف أو الاسم وحاول مجددًا."
                            else "Model import failed. Check the selected file or filename and try again."
                            Toast.makeText(this@MainActivity, notice, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun observeAppUpdater() {
        fun render(status: AppUpdateStatus, ar: Boolean) {
            uiState.isCheckingUpdate = status == AppUpdateStatus.Checking || status == AppUpdateStatus.Verifying
            uiState.updateDownloadProgress = (status as? AppUpdateStatus.Downloading)?.percent
            uiState.availableRelease = (status as? AppUpdateStatus.Available)?.manifest
            uiState.updateReady = status is AppUpdateStatus.Ready
            uiState.updateCleanupRequired = status is AppUpdateStatus.CleanupRequired
            uiState.updateMessage = when (status) {
                AppUpdateStatus.Idle -> null
                AppUpdateStatus.Checking -> if (ar) "جارٍ فحص التحديث..." else "Checking for an update..."
                AppUpdateStatus.NoEligible -> if (ar) "لا يوجد تحديث Android مستقر مؤهل." else "No eligible stable Android update."
                AppUpdateStatus.Current -> if (ar) "أنت على أحدث إصدار مستقر." else "You are up to date."
                is AppUpdateStatus.Available -> (if (ar) "تحديث متوفر" else "Update available") +
                    ": v${status.manifest.versionName} (${status.manifest.sizeBytes} bytes)"
                is AppUpdateStatus.Downloading -> if (ar) "جارٍ تنزيل التحديث..." else "Downloading update..."
                is AppUpdateStatus.Ready -> if (status.installerFailed) {
                    if (ar) "تعذّر فتح المثبت. أعد المحاولة للتحقق مجددًا من الملف." else "Installer not opened. Retry to reverify the staged file."
                } else if (ar) "تحققنا من التحديث؛ اضغط تثبيت لفتح مثبت Android." else "Update verified. Tap Install to open the Android installer."
                is AppUpdateStatus.CleanupRequired -> if (ar) "تعذر حذف ملف تحديث مؤقت. أعد محاولة تنظيفه قبل تنزيل جديد." else "Temporary update cleanup could not be confirmed. Retry cleanup before another download."
                AppUpdateStatus.Verifying -> if (ar) "جارٍ التحقق من التحديث..." else "Verifying update..."
                AppUpdateStatus.InstallerOpened -> if (ar) "فُتح مثبت Android؛ أكمل أو ألغِ التثبيت هناك." else "Android installer opened; confirm or cancel there."
                AppUpdateStatus.Cancelled -> if (ar) "أُلغي التحديث." else "Update cancelled."
                is AppUpdateStatus.Failed -> when (status.reason) {
                    UpdateFailure.NETWORK -> if (ar) "تغير اتصال الشبكة؛ استخدم اتصالًا غير محدود أو وافق على البيانات." else "Network changed; use unmetered Wi-Fi or approve mobile data."
                    UpdateFailure.CACHE_LIMIT -> if (ar) "ذاكرة التحديث المؤقتة ممتلئة. أكمل التثبيت في Android ثم تحقق مجددًا. إذا استمر الامتلاء، نزّل APK Android مستقرًا أحدث من إصدار GitHub الرسمي، وتحقق من SHA-256 وشهادة التوقيع، وثبّته فوق التطبيق دون حذفه أو مسح بياناته. افتح التطبيق وتحقق مجددًا؛ إذا استمر الامتلاء، تواصل مع الدعم." else "Update cache is full. Finish installation in Android and check again. If still full, get a newer stable Android APK from the official GitHub release, verify its SHA-256 and signing certificate, and install over the existing app without uninstalling or clearing data. Reopen and check again; contact support if still full."
                    UpdateFailure.CHECK -> if (ar) "تعذر التحقق من بيانات التحديث المستقر." else "Could not verify the stable update metadata."
                    UpdateFailure.DOWNLOAD, UpdateFailure.VERIFY -> if (ar) "تعذر تنزيل التحديث أو التحقق منه. لم يُفتح المثبت." else "Update download or verification failed. Installer was not opened."
                    else -> if (ar) "تعذر فتح مثبت Android." else "Could not open Android installer."
                }
            }
        }
        render(appUpdater.status.value, uiState.isArabic)
        lifecycleScope.launch {
            appUpdater.status.combine(snapshotFlow { uiState.isArabic }) { status, ar -> status to ar }
                .collect { (status, ar) ->
                    if (!isDestroyed && activeInstance === this@MainActivity && sessionVm.hasRuntimeAdmission()) render(status, ar)
                }
        }
    }

    private fun maybeAutoUpdateCheck() {
        if (!ownedActivityInitialized || isDestroyed || isFinishing || activeInstance !== this ||
            !sessionVm.hasRuntimeAdmission() || appUpdateJob?.isCompleted == false ||
            (!appUpdater.localMaintenanceDue() && !appUpdater.automaticDue()) ||
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        appUpdateAutomatic = true
        appUpdateJob = lifecycleScope.launch {
            try {
                appUpdater.maintainLocalCache()
                if (!appUpdater.automaticDue()) return@launch
                val before = appUpdater.status.value
                appUpdater.check(automatic = true)
                val latest = appUpdater.status.value
                val available = when (latest) {
                    is AppUpdateStatus.Available -> latest.manifest
                    is AppUpdateStatus.Ready -> latest.manifest
                    else -> null
                }
                if (available != null && latest != before && !isDestroyed && activeInstance === this@MainActivity &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                    Toast.makeText(this@MainActivity,
                        if (uiState.isArabic) "تحديث متوفر في الإعدادات: v${available.versionName}"
                        else "Update available in Settings: v${available.versionName}", Toast.LENGTH_LONG).show()
                }
            } finally { appUpdateAutomatic = false }
        }
    }

    private fun checkForAppUpdate() {
        if (appUpdateJob?.isCompleted == false) return
        appUpdateAutomatic = false
        appUpdateJob = lifecycleScope.launch { appUpdater.check() }
    }

    private fun downloadAndInstallAppUpdate() {
        if (appUpdateJob?.isCompleted == false || appUpdateConsent?.isShowing == true) return
        val ar = uiState.isArabic
        if (appUpdater.status.value is AppUpdateStatus.Ready) {
            if (!appUpdater.canRequestInstall()) {
                Toast.makeText(this, if (ar) "اسمح بالتثبيت من هذا المصدر يدويًا في إعدادات Android، ثم اضغط تثبيت مجددًا."
                    else "Manually allow installation from this source in Android Settings, then tap Install again.", Toast.LENGTH_LONG).show()
                return
            }
            appUpdateJob = lifecycleScope.launch {
                val intent = appUpdater.prepareInstaller() ?: return@launch
                if (!isDestroyed && !isFinishing && activeInstance === this@MainActivity &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    sessionVm.hasRuntimeAdmission() && appUpdater.canRequestInstall()) {
                    try {
                        startActivity(intent)
                        appUpdater.installerOpened()
                    } catch (_: Exception) { appUpdater.installationFailed() }
                } else appUpdater.installationFailed()
            }
            return
        }
        val release = (appUpdater.status.value as? AppUpdateStatus.Available)?.manifest ?: return
        val metered = !appUpdater.isUnmetered()
        val message = (if (ar) "حجم التنزيل: " else "Download size: ") + "${release.sizeBytes} bytes\n\n" +
            (if (metered) (if (ar) "قد يستخدم هذا التنزيل بيانات الهاتف. هل توافق؟" else "This may use metered/mobile data. Continue?")
            else (if (ar) "سيُنزّل التحديث فقط عبر اتصال غير محدود." else "Download on an unmetered connection only.")) +
            if (release.changelog.isNotBlank()) "\n\n${release.changelog}" else ""
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (ar) "تأكيد تنزيل التحديث" else "Confirm update download")
            .setMessage(message)
            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
            .setPositiveButton(if (ar) "تنزيل" else "Download") { _, _ ->
                if (appUpdateJob?.isCompleted != false && !isDestroyed && activeInstance === this &&
                    appUpdater.status.value == AppUpdateStatus.Available(release)) {
                    appUpdateJob = lifecycleScope.launch { appUpdater.download(release, meteredConsent = metered) }
                }
            }.create()
        appUpdateConsent = dialog
        dialog.setOnDismissListener { if (appUpdateConsent === dialog) appUpdateConsent = null }
        dialog.show()
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun readIncomingDraft(intent: Intent?): IncomingDraft? {
        if (intent?.action == ACTION_EXECUTE_COMMAND) {
            val draft = intent.getStringExtra(EXTRA_COMMAND)
            intent.removeExtra(EXTRA_COMMAND)
            return draft?.takeIf { it.isNotBlank() }?.let { IncomingDraft(it, command = true) }
        }
        val text = intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            ?: intent?.getStringExtra(Intent.EXTRA_TEXT)
        return text?.takeIf { it.isNotBlank() }?.let { IncomingDraft(it, command = false) }
    }

    private fun incomingRouteBusy(): Boolean =
        chatState.requiresComposerModeReview || chatState.pendingAttachments.isNotEmpty() ||
            chatState.isStreaming || chatState.isModelLoading || uiState.isRunning ||
            sessionVm.agentModelWork.blocksDiagnostic(uiState.isRunning) ||
            sessionVm.chatModelWork.hasOutstandingWork()

    private fun warnIncomingDraftLimit() {
        chatState.reportComposerLimitExceeded()
        Toast.makeText(this,
            if (settings.language != "en") "النص المشترك كبير جدًا. تم الاحتفاظ بمسودتك؛ شارك جزءًا أصغر."
            else "Shared text is too large. Your draft is unchanged; share a smaller part.",
            Toast.LENGTH_LONG).show()
    }

    private fun applyIncomingDraft(draft: IncomingDraft?) {
        if (draft == null || draft.text.isBlank()) return
        beforeLocalLaunchScopeMutation()
        val before = chatState.composerText
        val pending = sessionVm.pendingIncomingDraft
        if (pending.review != null) {
            Toast.makeText(this,
                if (settings.language != "en") "راجع النص المشترك المعلّق أولاً؛ لم يُضف النص الجديد."
                else "Review the pending shared text first; the new text was not added.",
                Toast.LENGTH_LONG).show()
            return
        }
        if (incomingDraftWouldExceedLimit(before, draft)) {
            warnIncomingDraftLimit()
            return
        }
        if (requiresIncomingReview(before, draft, incomingRouteBusy())) {
            pending.offerReview(draft)
            showIncomingReview()
            return
        }
        val merged = mergeIncomingDraft(before, draft) ?: return
        val preserveMode = incomingRouteBusy() || before.isNotBlank()
        if (!chatState.acceptComposerText(merged)) return
        // An empty composer is still editable, never dispatched on arrival.
        val agentMode = if (preserveMode) chatState.isAgentMode else !isAraReasonChatSelected()
        chatState.isAgentMode = agentMode
        uiState.activeTab = if (agentMode) AgentTab.AGENT else AgentTab.CHAT
        if (!draft.command) Toast.makeText(this,
            if (settings.language != "en") "نص من تطبيق آخر؛ راجعه قبل الإرسال."
            else "Text from another app; review it before sending.", Toast.LENGTH_LONG).show()
    }

    private fun showIncomingReview() {
        if (!incomingReviewForeground || isFinishing || isDestroyed ||
            incomingReviewDialog?.isShowing == true || cloudAttachmentConfirmation?.isShowing == true ||
            pendingLocalLaunchReview != null) return
        val pending = sessionVm.pendingIncomingDraft
        val review = pending.review ?: return
        val ar = settings.language != "en"
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (ar) "نص مشترك من تطبيق آخر" else "Shared text from another app")
            .setMessage((if (ar) "لم يُضف هذا النص إلى مسودتك. هل تريد إضافته للمراجعة قبل الإرسال؟"
                else "This text has not been added to your draft. Add it for review before sending?") +
                "\n\n" + review.text)
            .setNegativeButton(if (ar) "تجاهل" else "Ignore") { _, _ -> pending.ignoreReview(review) }
            .setPositiveButton(if (ar) "إضافة إلى المسودة" else "Add to draft", null)
            .create()
        dialog.setOnCancelListener { pending.ignoreReview(review) }
        dialog.setOnDismissListener {
            if (incomingReviewDialog === dialog) incomingReviewDialog = null
        }
        incomingReviewDialog = dialog
        dialog.show()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            if (!incomingReviewForeground || pending.review !== review) return@setOnClickListener
            val accepted = pending.acceptReview(review, chatState.composerText) { merged ->
                beforeLocalLaunchScopeMutation()
                chatState.acceptComposerText(merged)
            }
            if (accepted) dialog.dismiss() else warnIncomingDraftLimit()
        }
    }

    private fun startThinkingTicker(step: Int) {
        thinkingTickerJob?.cancel()
        uiState.thinkingElapsedSeconds = 0
        thinkingTickerJob = lifecycleScope.launch {
            var sec = 0
            while (true) {
                delay(1000L)
                sec++
                uiState.thinkingElapsedSeconds = sec
                overlayController.updateStatus(
                    if (uiState.isArabic) "خطوة $step: تفكير (${sec}ث)..." else "Step $step: Thinking (${sec}s)..."
                )
            }
        }
    }

    private fun stopThinkingTicker() {
        thinkingTickerJob?.cancel()
        thinkingTickerJob = null
        uiState.thinkingElapsedSeconds = null
    }

    private fun currentAgentDiagnosticConfiguration() = AgentAdmissionDiagnostics.Configuration(
        settings.inferenceSource, settings.executionMode, settings.fastRouterEnabled,
        SilentExecAccessibilityService.get() != null
    )

    private fun refreshDiagnostics() {
        uiState.hasCrashLogBanner = CrashDiagnosticStore.hasCrashLog(this)
        uiState.diagnosticReportPreview = CrashDiagnosticStore.buildDiagnosticReport(
            context = this,
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            activeModel = settings.activeModelFile,
            agentConfiguration = currentAgentDiagnosticConfiguration()
        )
    }

    @androidx.annotation.MainThread
    internal fun runModelSpeedTest() {
        if (!requireChatHistory() || warnIfRuntimeBusy()) return
        // A diagnostic must not send a user's unrelated draft or attachments.
        if (chatState.pendingAttachments.isNotEmpty() || chatState.composerText.isNotBlank()) {
            Toast.makeText(
                this,
                if (uiState.isArabic) "احفظ مسودة المحادثة والمرفقات قبل اختبار سرعة النموذج."
                else "Save your Chat draft and attachments before running the model speed test.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        chatState.isAgentMode = false
        uiState.activeTab = AgentTab.CHAT
        sendChatMessage("Reply with OK and 2+2=?")
    }

    private fun runAgentJsonDiagnosticTest() {
        if (!sessionVm.hasRuntimeAdmission()) return
        if (isAraReasonChatSelected()) {
            uiState.diagnosticReportPreview = araReasonAgentBlockedMessage()
            return
        }
        if (sessionVm.agentModelWork.blocksRuntimeMutation(
                uiState.isRunning, chatState.isStreaming || chatState.isModelLoading, sessionVm.chatModelWork
            )) {
            uiState.diagnosticReportPreview = if (uiState.isArabic) {
                "انتظر انتهاء المهمة أو تحميل النموذج قبل تشغيل اختبار JSON."
            } else "Wait for the current task or model preparation to finish before running JSON Test."
            return
        }
        uiState.diagnosticReportPreview = if (uiState.isArabic) {
            "جارٍ تشغيل اختبار JSON للوكيل..."
        } else {
            "Running Agent JSON Test..."
        }
        val diagnosticJob = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val startMs = System.currentTimeMillis()
            val runtime = activeRuntimeEngine()
            val outcome = runCatching {
                if (settings.inferenceSource == InferenceSource.OFFLINE) {
                    // This is an Agent-format diagnostic, not a Chat request.
                    // It must not consume a pending Chat context restoration.
                    check(awaitTrackedDiagnosticModelLoad(modelLoadExecutor, sessionVm.agentModelWork) {
                        ensureLocalModelLoadedBlocking(publishChatUi = false, forAgent = true)
                    }) {
                        "The local model is not ready."
                    }
                    // Unlike the orchestrator, this standalone JSON diagnostic
                    // has no context-admission step; verify the bounded GGUF
                    // even if the preparation reused a warm Chat model.
                    if (runtime is LlamaCppRuntime) {
                        check(runtime.ensureAgentContext4K()) { "The local Agent context could not be verified." }
                    }
                }
                val testPrompt = PromptFormatter.buildCompactAgentPrompt(
                    userGoal = "Open YouTube",
                    foregroundPkg = "com.android.launcher",
                    compactScreen = "[1] b:YouTube"
                )
                val raw = runtime.generateActionJson(
                    systemPrompt = PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT,
                    userPrompt = testPrompt,
                    grammarText = "",
                    maxTokens = AgentOrchestrator.AGENT_MAX_TOKENS
                ).getOrThrow()
                val parsed = PromptFormatter.parsePlanOrSingleAction(raw)
                val elapsed = System.currentTimeMillis() - startMs
                "[Agent JSON Test PASS | ${elapsed}ms]\nParsed: $parsed\nRaw: $raw"
            }.getOrElse { err ->
                val elapsed = System.currentTimeMillis() - startMs
                "[Agent JSON Test FAIL | ${elapsed}ms]\nError: ${err.message}"
            }
            postOwned {
                uiState.diagnosticReportPreview = outcome
            }
        }
        // Register before starting on IO. A later main-thread Agent admission
        // must wait until this diagnostic, including native cleanup, drains.
        if (sessionVm.agentModelWork.track(diagnosticJob)) diagnosticJob.start()
        else diagnosticJob.cancel()
    }

    private fun copyDiagnosticReport() {
        refreshDiagnostics()
        val report = uiState.diagnosticReportPreview
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("SilentExec Diagnostics", report))
        Toast.makeText(
            this,
            if (uiState.isArabic) "تم نسخ تقرير التشخيص ✓" else "Diagnostic report copied ✓",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun clearCrashLog() {
        CrashDiagnosticStore.clearCrashLog(this)
        refreshDiagnostics()
        Toast.makeText(
            this,
            if (uiState.isArabic) "تم مسح سجل الأعطال" else "Crash log cleared",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun ownsHistoryRecovery(): Boolean =
        ownedActivityInitialized && sessionVm.hasRuntimeAdmission() && activeInstance === this &&
            !isDestroyed && !isFinishing && chatState.historyRecoveryAvailable

    private fun retryChatHistoryLoad() {
        beforeLocalLaunchScopeMutation()
        if (ownsHistoryRecovery()) {
            sessionVm.loadChatHistory(applicationContext, retry = true)
            return
        }
        if (ownedActivityInitialized && sessionVm.hasRuntimeAdmission() && activeInstance === this &&
            !isDestroyed && !isFinishing && chatState.canRetryHistorySave) {
            sessionVm.scheduleChatHistory(applicationContext)
        }
    }

    private fun confirmHistoryRecovery() {
        beforeLocalLaunchScopeMutation()
        if (!ownsHistoryRecovery() || historyRecoveryConfirmation?.isShowing == true) return
        if (uiState.isRunning || chatState.isStreaming || chatState.isModelLoading) {
            Toast.makeText(this, if (uiState.isArabic) "أوقف المهمة قبل استرداد سجل المحادثات."
                else "Stop the current task before recovering chat history.", Toast.LENGTH_SHORT).show()
            return
        }
        val ar = uiState.isArabic
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (ar) "بدء سجل جديد مع حفظ السجل السابق؟" else "Start fresh and preserve unreadable history?")
            .setMessage(if (ar)
                "سنحاول القراءة أولاً. إن تعذرت أو كان السجل كبيراً جداً، يلزم وجود مساحة كافية بالتطبيق لحفظ الملفات الأصلية والتحقق منها قبل بدء سجل جديد. لن يُتلف السجل دون نسخة محفوظة متحققة. لا تُصدَّر تلقائياً، ويؤدي حذف التطبيق إلى فقدها. تبقى مسودتك."
                else "We will retry reading first. If history is still unreadable or too large to load, enough private app storage is required to copy and verify the original files before starting fresh. No original bytes are discarded without a verified copy. The copy is not automatically exported and uninstalling removes it. Your draft stays.")
            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
            .setPositiveButton(if (ar) "حفظ السجل وبدء جديد" else "Preserve and start fresh") { _, _ ->
                if (ownsHistoryRecovery() && !uiState.isRunning && !chatState.isStreaming && !chatState.isModelLoading) {
                    sessionVm.preserveUnreadableHistoryAndStartFresh(applicationContext)
                }
            }
            .create()
        historyRecoveryConfirmation = dialog
        dialog.setOnDismissListener { if (historyRecoveryConfirmation === dialog) historyRecoveryConfirmation = null }
        dialog.show()
    }

    private fun requireChatHistory(): Boolean {
        if (!ownedActivityInitialized || !sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed) return false
        if (chatState.historyLoaded) return true
        Toast.makeText(this, chatState.historyStatusLabel(uiState.isArabic), Toast.LENGTH_SHORT).show()
        return false
    }

    private fun persistCurrentChatSession() {
        if (!ownedActivityInitialized || !sessionVm.hasRuntimeAdmission() ||
            activeInstance !== this || !chatState.historyLoaded) return
        val currentMsgs = chatState.messages.toList()
        if (currentMsgs.isEmpty()) return
        val title = currentMsgs.firstOrNull { it.role == ChatRole.USER }?.content?.take(42)?.trim()
            ?.ifEmpty { "New Chat" } ?: "New Chat"
        val updated = ChatSession(
            id = chatState.activeSessionId,
            title = title,
            updatedAtMs = System.currentTimeMillis(),
            messages = currentMsgs
        )
        val idx = chatState.sessions.indexOfFirst { it.id == chatState.activeSessionId }
        if (idx >= 0) {
            chatState.sessions[idx] = updated
        } else {
            chatState.sessions.add(0, updated)
        }
        if (chatState.historyLoaded) sessionVm.scheduleChatHistory(applicationContext)
    }

    private fun newChatSession() {
        beforeLocalLaunchScopeMutation()
        if (!requireChatHistory()) return
        stopChatStreaming()
        persistCurrentChatSession()
        val newId = UUID.randomUUID().toString()
        notifyUnsentAttachmentsWillBeCleared()
        chatState.activeSessionId = newId
        chatState.messages.clear()
        uiState.switchSession(newId)
    }

    private fun selectChatSession(sessionId: String) {
        beforeLocalLaunchScopeMutation()
        if (!requireChatHistory()) return
        stopChatStreaming()
        persistCurrentChatSession()
        val target = chatState.sessions.firstOrNull { it.id == sessionId } ?: return
        if (chatState.activeSessionId != target.id) notifyUnsentAttachmentsWillBeCleared()
        chatState.activeSessionId = target.id
        chatState.messages.clear()
        chatState.messages.addAll(target.messages)
        uiState.switchSession(target.id)
    }

    private fun notifyUnsentAttachmentsWillBeCleared() {
        if (chatState.pendingAttachments.isEmpty()) return
        Toast.makeText(this,
            if (uiState.isArabic) "المرفقات غير المرسلة لا تنتقل بين المحادثات. أعد إرفاق الملفات عند الحاجة."
            else "Unsent attachments do not carry over between chats. Reattach the files if needed.",
            Toast.LENGTH_LONG).show()
    }

    private fun deleteChatSession(sessionId: String) {
        beforeLocalLaunchScopeMutation()
        if (!requireChatHistory()) return
        // An active run must keep an origin to receive its final trace. Other
        // conversations can still be deleted normally, including the visible one.
        if (!uiState.canDeleteTraceSession(sessionId)) {
            Toast.makeText(this, if (uiState.isArabic) "أوقف مهمة الوكيل قبل حذف محادثتها."
                else "Stop the agent task before deleting its conversation.", Toast.LENGTH_SHORT).show()
            return
        }
        uiState.clearSession(sessionId)
        if (chatState.activeSessionId == sessionId) {
            stopChatStreaming()
            chatState.messages.clear()
            val newId = UUID.randomUUID().toString()
            chatState.activeSessionId = newId
            uiState.switchSession(newId)
        }
        chatState.sessions.removeAll { it.id == sessionId }
        if (chatState.historyLoaded) sessionVm.scheduleChatHistory(applicationContext)
    }

    private fun clearChatSessions() {
        beforeLocalLaunchScopeMutation()
        if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed) return
        // Failure permits explicit retry but not unrelated history mutations.
        if (!chatState.canClearHistory) {
            requireChatHistory()
            return
        }
        if (uiState.isRunning || chatState.isModelLoading) {
            Toast.makeText(this, if (uiState.isArabic) "انتظر تحميل النموذج أو أوقف مهمة الوكيل قبل مسح السجل."
                else "Wait for model loading or stop the agent task before clearing history.", Toast.LENGTH_SHORT).show()
            return
        }
        stopChatStreaming()
        sessionVm.clearChatHistory(applicationContext)
    }

    internal fun stopChatStreaming() {
        if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed) return
        stopOwnedChatStreaming()
    }

    // Only the live UI wrapper and synchronous onDestroy can call this. In
    // teardown, isDestroyed is already true, but the owner is not retired yet.
    private fun stopOwnedChatStreaming() {
        if (!ownedActivityInitialized || !sessionVm.hasRuntimeAdmission() || activeInstance !== this) return
        // Prefer an already-published terminal outcome over the partial
        // snapshot. Explicit Stop and teardown never start auto playback.
        val completedReply = if (activeChatJob?.isCompleted == true) {
            activeChatCompletion?.let { consumeChatCompletion(it, allowSpeech = false) } ?: false
        } else false
        activeChatCompletion?.discard()
        chatCancelled?.set(true)
        chatCancelled = null
        if (!completedReply) {
            val hadChatWork = activeChatJob?.isCompleted == false
            activeChatJob?.cancel()
            if (hadChatWork) {
                llamaEngine.cancel()
                liteRtLmRuntime.cancel()
            }
        }
        activeChatJob = null
        activeChatCompletion = null
        val id = chatState.activeReplyId
        if (id != null && chatState.finishStreamingReply(id)) {
            persistCurrentChatSession()
        }
    }

    private fun ownsChatReply(id: String): Boolean =
        sessionVm.hasRuntimeAdmission() && activeInstance === this@MainActivity && !isDestroyed &&
            chatState.ownedStreamingReplyIndex(id) >= 0

    private fun updateContextWindow(nCtx: Int) {
        if (warnIfRuntimeBusy()) return
        settings.contextWindowSize = nCtx
        chatState.contextWindowSize = nCtx
        chatState.contextWarning = null
        if (settings.inferenceSource == InferenceSource.OFFLINE && llamaEngine.isLoaded()) {
            val reloadJob = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val res = llamaEngine.reloadContextConfig(nCtx, KvCacheQuant.fromString(settings.kvCacheQuant))
                val maxContext = if (res.isSuccess) runCatching { llamaEngine.nativeGetModelTrainCtx() }.getOrDefault(0) else 0
                postOwned {
                    res.fold(
                        onSuccess = { (safeCtx, warning) ->
                            // Never overwrite user's saved settings.contextWindowSize when RAM-clamped;
                            // track activeEngineContextLimit as transient runtime state instead.
                            chatState.activeEngineContextLimit = safeCtx
                            chatState.activeModelMaxContext = maxContext
                            chatState.contextWarning = warning
                        },
                        onFailure = { err ->
                            chatState.contextWarning = err.message
                        }
                    )
                }
            }
            if (sessionVm.agentModelWork.track(reloadJob)) reloadJob.start()
            else reloadJob.cancel()
        }
    }

    private fun updateMaxOutputTokens(maxTok: Int) {
        settings.maxOutputTokens = maxTok
        chatState.maxOutputTokens = maxTok
    }

    private fun updateKvCacheQuant(quant: String) {
        if (warnIfRuntimeBusy()) return
        settings.kvCacheQuant = quant
        chatState.kvCacheQuant = quant
        chatState.contextWarning = null
        if (settings.inferenceSource == InferenceSource.OFFLINE && llamaEngine.isLoaded()) {
            val reloadJob = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val res = llamaEngine.reloadContextConfig(settings.contextWindowSize, KvCacheQuant.fromString(quant))
                val maxContext = if (res.isSuccess) runCatching { llamaEngine.nativeGetModelTrainCtx() }.getOrDefault(0) else 0
                postOwned {
                    res.fold(
                        onSuccess = { (safeCtx, warning) ->
                            // Never overwrite user's saved settings.contextWindowSize when RAM-clamped;
                            // track activeEngineContextLimit as transient runtime state instead.
                            chatState.activeEngineContextLimit = safeCtx
                            chatState.activeModelMaxContext = maxContext
                            chatState.contextWarning = warning
                        },
                        onFailure = { err ->
                            chatState.contextWarning = err.message
                        }
                    )
                }
            }
            if (sessionVm.agentModelWork.track(reloadJob)) reloadJob.start()
            else reloadJob.cancel()
        }
    }

    private fun updateChatTemperature(temp: Float) {
        settings.chatTemperature = temp
        chatState.chatTemperature = temp
    }

    private fun updateChatSystemPrompt(prompt: String) {
        settings.chatSystemPrompt = prompt
        chatState.chatSystemPrompt = prompt
    }

    private fun attachDocumentUri(uri: Uri) {
        if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed) return
        beforeLocalLaunchScopeMutation()
        val sourceSessionId = chatState.activeSessionId
        val sourceAttachmentScope = chatState.attachmentDraftScopeId
        lifecycleScope.launch(Dispatchers.IO) {
            val res = AttachmentExtractor.extractDocument(this@MainActivity, uri)
            postOwned {
                if (chatState.activeSessionId != sourceSessionId ||
                    !chatState.ownsAttachmentDraftScope(sourceAttachmentScope)) {
                    if (activeInstance === this@MainActivity && !isDestroyed) {
                        Toast.makeText(this@MainActivity,
                            if (uiState.isArabic) "تغيّرت المحادثة أثناء قراءة الملف. أعد إرفاقه في المحادثة المطلوبة."
                            else "The chat changed while reading the file. Reattach it in the intended conversation.",
                            Toast.LENGTH_LONG).show()
                    }
                    return@postOwned
                }
                res.fold(
                    onSuccess = {
                        beforeLocalLaunchScopeMutation()
                        chatState.pendingAttachments.add(it)
                    },
                    onFailure = { err ->
                        Toast.makeText(this@MainActivity, err.message ?: "Failed to read document", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    private fun attachImageUri(uri: Uri) {
        if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed) return
        beforeLocalLaunchScopeMutation()
        val sourceSessionId = chatState.activeSessionId
        val sourceAttachmentScope = chatState.attachmentDraftScopeId
        lifecycleScope.launch(Dispatchers.IO) {
            val res = AttachmentExtractor.extractImage(this@MainActivity, uri)
            postOwned {
                if (chatState.activeSessionId != sourceSessionId ||
                    !chatState.ownsAttachmentDraftScope(sourceAttachmentScope)) {
                    if (activeInstance === this@MainActivity && !isDestroyed) {
                        Toast.makeText(this@MainActivity,
                            if (uiState.isArabic) "تغيّرت المحادثة أثناء قراءة الملف. أعد إرفاقه في المحادثة المطلوبة."
                            else "The chat changed while reading the file. Reattach it in the intended conversation.",
                            Toast.LENGTH_LONG).show()
                    }
                    return@postOwned
                }
                res.fold(
                    onSuccess = {
                        beforeLocalLaunchScopeMutation()
                        chatState.pendingAttachments.add(it)
                    },
                    onFailure = { err ->
                        Toast.makeText(this@MainActivity, err.message ?: "Failed to read image", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    private fun downloadCustomHuggingFaceModel(release: ModelReleaseItem) {
        val existing = uiState.models.firstOrNull { it.release.filename.equals(release.filename, ignoreCase = true) }
        val card = existing ?: ModelCardState(
            release = release,
            isDownloaded = false,
            isActive = false
        ).also {
            uiState.models.add(0, it)
        }
        startModelDownload(card)
    }

    @androidx.annotation.MainThread
    internal fun regenerateChatMessage(assistantMsgId: String) {
        beforeLocalLaunchScopeMutation()
        if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed) return
        if (!requireChatHistory()) return
        if (chatState.isStreaming || sessionVm.chatModelWork.hasOutstandingWork() ||
            sessionVm.agentModelWork.blocksDiagnostic(uiState.isRunning)) return
        val idx = chatState.messages.indexOfFirst { it.id == assistantMsgId }
        if (idx <= 0) return
        val prevUser = chatState.messages.subList(0, idx).lastOrNull { it.role == ChatRole.USER } ?: return
        // A direct local skill result must never fall through to the LLM or
        // repeat a side-effecting explicit note save through Regenerate.
        val previousAnswer = chatState.messages[idx]
        if (prevUser.localOnlyEvidence || SkillRegistry.isExplicitNoteCommand(prevUser.content) ||
            (prevUser.attachmentNames.isEmpty() &&
                SkillRegistry.resolveLocalChatTool(prevUser.content, uiState.isArabic) != null) ||
            previousAnswer.usedSkills.any { it in setOf("math_evaluator", "text_stats", "csv_shape", "unit_convert", "memory_notes") }) {
            Toast.makeText(this, if (uiState.isArabic) "أرسل أمر المهارة مجددًا إذا أردت تشغيلها."
                else "Send the local skill command again if you want to run it.", Toast.LENGTH_LONG).show()
            return
        }
        // Legacy or visual attachments require explicit reattachment. This
        // avoids silently dropping old files or pretending stored OCR is vision.
        if (prevUser.attachmentNames.isNotEmpty()) {
            val message = if (uiState.isArabic) {
                "أعد إرفاق الملفات وأرسل الرسالة من جديد."
            } else {
                "Attach the files again and send a new message."
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            return
        }
        while (chatState.messages.size > idx) {
            chatState.messages.removeAt(chatState.messages.lastIndex)
        }
        val runtime = activeRuntimeEngine()
        val history = chatState.messages.dropLast(1)
        val priorAttachment = ChatAttachmentHistory.latestForQuery(history, prevUser.content)
        val reusable = if (runtime.runtimeType != ModelRuntimeType.REMOTE_OPENAI)
            priorAttachment?.attachmentEvidence else null
        streamAssistantReply(
            userText = attachmentFollowupQuery(prevUser.content, priorAttachment != null, reusable != null,
                runtime.runtimeType == ModelRuntimeType.REMOTE_OPENAI),
            activeRuntime = runtime,
            attachmentEvidence = reusable
        )
    }

    private fun attachmentFollowupQuery(
        query: String, hasPriorAttachment: Boolean, hasLocalEvidence: Boolean, useCloud: Boolean
    ): String {
        if (!hasPriorAttachment || hasLocalEvidence) return query
        val note = if (useCloud) {
            "[Previous attachment material is not sent automatically to external providers. " +
                "If the user asks about that file, ask them to reattach it.]"
        } else {
            "[Previous attachment contents were not retained in this chat history. " +
                "If the user asks about that file, ask them to reattach it.]"
        }
        return "$note\n$query"
    }

    private fun sendChatMessage(userText: String, confirmedCloudAttachments: Boolean = false) {
        beforeLocalLaunchScopeMutation()
        if (activeInstance !== this || isDestroyed) return
        if (chatState.requiresComposerModeReview) {
            Toast.makeText(this, composerModeReviewMessage(), Toast.LENGTH_LONG).show()
            return
        }
        if (userText.length > MAX_COMPOSER_CHARS) {
            chatState.reportComposerLimitExceeded()
            return
        }
        if (!sessionVm.hasRuntimeAdmission()) {
            if (chatState.composerText.isBlank()) chatState.composerText = userText
            return
        }
        val clean = userText.trim()
        if (clean.isEmpty() && chatState.pendingAttachments.isEmpty()) return
        // A callback racing the first frame must retain its editable draft;
        // no message, attachment consumption or model work before hydration.
        if (!requireChatHistory()) {
            if (chatState.composerText.isBlank()) chatState.composerText = userText
            return
        }
        if (chatState.isAgentMode) {
            if (isAraReasonChatSelected()) {
                // A chat-only model cannot execute Agent input. Keep the draft
                // and its chosen routing mode until the user explicitly changes it.
                if (chatState.composerText.isBlank()) chatState.composerText = userText
                Toast.makeText(this, araReasonAgentBlockedMessage(), Toast.LENGTH_LONG).show()
                return
            }
            if (clean.isNotEmpty()) {
                if (runAgentGoal(clean)) {
                    chatState.messages.add(ChatMessage(role = ChatRole.USER, content = clean))
                    persistCurrentChatSession()
                } else if (chatState.composerText.isBlank()) {
                    chatState.composerText = userText
                }
            }
            return
        }
        if (chatState.isStreaming) {
            val busyMsg = if (uiState.isArabic) {
                "انتظر اكتمال الرد الحالي أو أوقف التوليد أولاً."
            } else {
                "Please wait for the current reply to finish or stop generation first."
            }
            Toast.makeText(this, busyMsg, Toast.LENGTH_SHORT).show()
            return
        }
        if (sessionVm.agentModelWork.blocksDiagnostic(uiState.isRunning) ||
            sessionVm.chatModelWork.hasOutstandingWork()) {
            if (chatState.composerText.isBlank()) chatState.composerText = userText
            Toast.makeText(
                this,
                if (uiState.isArabic) "انتظر انتهاء الوكيل أو تحميل النموذج."
                else "Wait for Agent or model preparation to finish.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val attachmentsSnapshot = chatState.pendingAttachments.toList()
        val explicitSkill = Regex("""^/skill(?:\s|$)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(userText.trimStart())
        if (attachmentsSnapshot.isNotEmpty() && explicitSkill) {
            if (chatState.composerText.isBlank()) chatState.composerText = userText
            Toast.makeText(this,
                if (uiState.isArabic) "اكتب سؤالًا عاديًا لتحليل المرفق، أو أزل المرفق لتشغيل المهارة المحلية."
                else "Ask a regular question about the attachment, or remove it to run the local skill.",
                Toast.LENGTH_LONG).show()
            return
        }
        if (attachmentsSnapshot.isEmpty()) {
            val localOnly = SkillRegistry.isExplicitNoteCommand(userText)
            val localResult = if (localOnly) {
                if (settings.inferenceSource != InferenceSource.OFFLINE) {
                    SkillRegistry.LocalChatResult("memory_notes",
                        if (uiState.isArabic) "الملاحظات الخاصة متاحة في الوضع المحلي فقط."
                        else "Private notes are available only in offline mode.", false)
                } else {
                    if (!sessionVm.submitExplicitLocalNote(applicationContext, userText, uiState.isArabic)) {
                        if (chatState.composerText.isBlank()) chatState.composerText = userText
                        Toast.makeText(this,
                            if (uiState.isArabic) "لم يُقبل طلب الملاحظة؛ أعد المحاولة بعد اكتمال العمل."
                            else "Note request was not admitted; retry after current work finishes.",
                            Toast.LENGTH_SHORT).show()
                    }
                    // Retained note work owns its local-only receipt. Never
                    // fall through to model dispatch or perform disk IO here.
                    return
                }
            } else SkillRegistry.resolveLocalChatTool(userText, uiState.isArabic)
            if (localResult != null) {
                // This is a completed app-side result, not model output.
                // Note history is fenced from future automatic cloud sends.
                chatState.messages.add(ChatMessage(role = ChatRole.USER, content = clean,
                    localOnlyEvidence = localOnly))
                chatState.messages.add(ChatMessage(
                    role = if (localResult.succeeded) ChatRole.ASSISTANT else ChatRole.SYSTEM_ERROR,
                    content = localResult.text,
                    usedSkills = if (localResult.succeeded) listOf(localResult.toolName) else emptyList(),
                    localOnlyEvidence = localOnly
                ))
                persistCurrentChatSession()
                return
            }
        }
        val activeRuntime = activeRuntimeEngine()
        if (attachmentsSnapshot.isNotEmpty() &&
            activeRuntime.runtimeType == ModelRuntimeType.REMOTE_OPENAI && !confirmedCloudAttachments
        ) {
            // The composer normally clears on Send. Keep the draft while approval is pending.
            if (chatState.composerText.isEmpty()) chatState.composerText = userText
            if (cloudAttachmentConfirmation?.isShowing == true) return
            val baseUrl = settings.openAiApiBase
            val model = settings.openAiApiModel
            val approvedSessionId = chatState.activeSessionId
            val approvedAttachmentScope = chatState.attachmentDraftScopeId
            val host = android.net.Uri.parse(baseUrl).host.orEmpty()
            val ar = uiState.isArabic
            val provider = host.ifBlank { if (ar) "المزود المحدد" else "the selected provider" }
            val dialog = AlertDialog.Builder(this)
                .setTitle(if (ar) "إرسال المرفقات إلى مزود خارجي؟" else "Send attachments to an external provider?")
                .setMessage(
                    if (ar) "سيُرسل هذا الطلب ومحتوى المرفقات المتاح إلى $provider."
                    else "This request and available attachment content will be sent to $provider."
                )
                .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
                .setPositiveButton(if (ar) "إرسال إلى المزود" else "Send to provider") { _, _ ->
                    val destinationUnchanged = settings.inferenceSource == InferenceSource.OPENAI_COMPAT &&
                        settings.openAiApiBase == baseUrl && settings.openAiApiModel == model
                    val draftUnchanged = chatState.activeSessionId == approvedSessionId &&
                        chatState.ownsAttachmentDraftScope(approvedAttachmentScope) &&
                        chatState.composerText.trim() == clean &&
                        chatState.pendingAttachments.toList() == attachmentsSnapshot
                    if (destinationUnchanged && draftUnchanged && uiState.activeTab == AgentTab.CHAT &&
                        !chatState.requiresComposerModeReview && !chatState.isAgentMode && !chatState.isStreaming
                    ) {
                        beforeLocalLaunchScopeMutation()
                        chatState.composerText = ""
                        sendChatMessage(userText, confirmedCloudAttachments = true)
                    }
                }
                .create()
            cloudAttachmentConfirmation = dialog
            dialog.setOnDismissListener {
                cloudAttachmentConfirmation = null
                showIncomingReview()
            }
            dialog.show()
            return
        }
        chatState.pendingAttachments.clear()
        val useCloud = activeRuntime.runtimeType == ModelRuntimeType.REMOTE_OPENAI
        val freshEvidence = attachmentsSnapshot.takeIf { it.isNotEmpty() }?.let(ChatAttachmentContext::capture)
        val priorAttachment = ChatAttachmentHistory.latestForQuery(chatState.messages.toList(), clean)
        // Local-only retention. A prior file is never silently injected into a remote request.
        val promptEvidence = freshEvidence ?: if (!useCloud) priorAttachment?.attachmentEvidence else null
        if (useCloud && priorAttachment != null) {
            Toast.makeText(this,
                if (uiState.isArabic) "محتوى المرفقات السابقة وما يتعلق بها لن يُرسل تلقائيًا إلى المزود الخارجي. أعد إرفاق الملف إذا احتجت إليه."
                else "Earlier attachment content and related history are not sent automatically to external providers. Reattach the file if needed.",
                Toast.LENGTH_LONG).show()
        } else if (!useCloud && freshEvidence == null && priorAttachment != null && promptEvidence == null) {
            Toast.makeText(this,
                if (uiState.isArabic) "لم يُحفظ محتوى المرفق السابق في هذه المحادثة. أعد إرفاق الملف إذا احتجت إليه."
                else "The previous attachment content was not retained in this chat. Reattach the file if needed.",
                Toast.LENGTH_LONG).show()
        }
        val query = clean.ifEmpty { if (uiState.isArabic) "حلل الملف المرفق." else "Analyze the attached file." }
        val effectiveUserText = attachmentFollowupQuery(query, freshEvidence == null && priorAttachment != null,
            promptEvidence != null, useCloud)
        val imageUrls = attachmentsSnapshot
            .filter { it.kind == AttachmentKind.IMAGE && !it.base64DataUrl.isNullOrBlank() }
            .mapNotNull { it.base64DataUrl }
        val imageBytes = attachmentsSnapshot
            .filter { it.kind == AttachmentKind.IMAGE && it.imageBytes != null }
            .mapNotNull { it.imageBytes }

        val hasDoc = attachmentsSnapshot.any { it.kind == AttachmentKind.DOCUMENT }
        val hasImg = attachmentsSnapshot.any { it.kind == AttachmentKind.IMAGE }
        val docChars = attachmentsSnapshot
            .filter { it.kind == AttachmentKind.DOCUMENT }
            .sumOf { it.extractedText?.length ?: 0 }
        val imgChars = attachmentsSnapshot
            .filter { it.kind == AttachmentKind.IMAGE }
            .sumOf { it.extractedText?.length ?: 0 }
        val skillMatch = if (hasDoc || hasImg) SkillRegistry.detectAndRunChatSkill(
            clean, hasDoc, hasImg, docChars, imageExtractedChars = imgChars
        ) else null
        // Only report a real extraction; never claim a model-issued tool ran.
        val usedSkills = if (skillMatch != null) listOf(skillMatch.first) else emptyList()

        chatState.messages.add(
            ChatMessage(
                role = ChatRole.USER,
                content = clean.ifEmpty { "Analyze attachment" },
                attachmentNames = attachmentsSnapshot.map { it.displayName },
                attachmentEvidence = if (useCloud) null else freshEvidence
            )
        )
        if (!useCloud && freshEvidence != null) {
            val bounded = ChatAttachmentHistory.enforceRetention(chatState.messages.toList())
            bounded.forEachIndexed { index, message ->
                if (chatState.messages[index] !== message) chatState.messages[index] = message
            }
        }
        persistCurrentChatSession()
        streamAssistantReply(effectiveUserText, imageUrls, imageBytes, usedSkills, activeRuntime,
            attachmentEvidence = promptEvidence, freshAttachmentImages = freshEvidence != null)
    }

    private fun streamAssistantReply(
        userText: String,
        imageDataUrls: List<String> = emptyList(),
        imageBytesList: List<ByteArray> = emptyList(),
        usedSkills: List<String> = emptyList(),
        activeRuntime: ModelRuntimeEngine = activeRuntimeEngine(),
        attachmentEvidence: ChatAttachmentEvidenceBatch? = null,
        freshAttachmentImages: Boolean = false
    ) {
        if (!sessionVm.hasRuntimeAdmission() || activeInstance !== this || isDestroyed || !chatState.historyLoaded) return
        val requestCancelled = AtomicBoolean(false)
        chatCancelled = requestCancelled
        val assistantMsgId = UUID.randomUUID().toString()
        chatState.beginStreamingReply(
            ChatMessage(
                id = assistantMsgId,
                role = ChatRole.ASSISTANT,
                content = "",
                usedSkills = usedSkills,
                isStreaming = true
            )
        )

        val completion = createChatCompletion(assistantMsgId)

        // Prior turns excluding the newly added USER message (last-1) and the streaming ASSISTANT placeholder (last)
        val priorMessages = if (chatState.messages.size >= 2) {
            chatState.messages.dropLast(2)
        } else {
            emptyList()
        }
        val admittedHistory = if (activeRuntime.runtimeType == ModelRuntimeType.REMOTE_OPENAI)
            ChatAttachmentHistory.remoteHistoryPrefix(priorMessages) else priorMessages
        val priorHistoryPairs = admittedHistory
            .filter { it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT }
            .map { (if (it.role == ChatRole.USER) "user" else "assistant") to it.content }

        val araReasonChat = activeRuntime.runtimeType == ModelRuntimeType.LLAMA_CPP && isAraReasonChatSelected()
        val thinkingPolicy = ChatThinkingPolicy(settings.thinkingModeEnabled, araReasonChat)
        val responseArabic = uiState.isArabic
        val expectedModelPath = if (activeRuntime.runtimeType != ModelRuntimeType.REMOTE_OPENAI) {
            OnDeviceLlamaEngine.resolveCanonicalModelFile(this, settings.activeModelFile).absolutePath
        } else {
            null
        }
        val configuredPrompt = settings.chatSystemPrompt
        val baseSystemPrompt = if (araReasonChat &&
            (configuredPrompt.isBlank() || configuredPrompt == AppSettings.DEFAULT_CHAT_SYSTEM_PROMPT)
        ) {
            ModelCatalog.ARA_REASON_CHAT_PROMPT
        } else {
            configuredPrompt.ifBlank { AppSettings.DEFAULT_CHAT_SYSTEM_PROMPT }
        }
        val skillsSummary = if (araReasonChat) "" else SkillRegistry.formatEnabledSkillsPromptSummary()
        val systemPrompt = if (skillsSummary.isNotBlank()) "$baseSystemPrompt\n$skillsSummary" else baseSystemPrompt
        val contextLimit = settings.contextWindowSize
        val maxOut = settings.maxOutputTokens
        val temperature = settings.chatTemperature

        // Bind this request to the provider selected when it was sent. Do not
        // read mutable provider settings on the IO thread after accepting attachments.
        val useCloud = activeRuntime.runtimeType == ModelRuntimeType.REMOTE_OPENAI
        val selectedModelFile = settings.activeModelFile
        val localReadinessError = if (uiState.isArabic) {
            "تعذّر تجهيز النموذج المحلي. تحقّق من النموذج المحدد والذاكرة المتاحة، ثم حاول مرة أخرى."
        } else {
            "The local model could not be prepared. Check the selected model and available memory, then retry."
        }
        val cloudBaseUrl = settings.openAiApiBase
        val cloudModel = settings.openAiApiModel
        val cloudApiKey = settings.openAiApiKey
        val providerPreset = ProviderCatalog.inferPresetId(settings)

        activeChatJob?.cancel()
        val chatJob = lifecycleScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (!useCloud) {
                val preparation = awaitTrackedLocalModelPreparation(modelLoadExecutor, sessionVm.chatModelWork) {
                    localChatModelReady(
                        expectedModel = selectedModelFile,
                        currentModel = {
                            settings.activeModelFile.takeIf { settings.inferenceSource == InferenceSource.OFFLINE }
                        },
                        prepare = { ensureLocalModelLoadedBlocking() }
                    )
                }
                if (requestCancelled.get()) return@launch
                if (preparation != LocalModelPreparation.READY) {
                    queueChatCompletion(completion) {
                        if (chatState.finishStreamingReply(assistantMsgId) {
                            ChatMessage(
                                id = assistantMsgId,
                                role = ChatRole.SYSTEM_ERROR,
                                content = if (preparation == LocalModelPreparation.TIMED_OUT) {
                                    localModelWaitTimeoutMessage()
                                } else localReadinessError,
                                isStreaming = false
                            )
                        }) persistCurrentChatSession()
                    }
                    return@launch
                }
            }
            val startNs = System.nanoTime()
            var firstTokenNs = 0L
            var thinkStartNs = 0L
            var thinkDurationSec: Double? = null
            var tokenCount = 0
            val rawBuffer = StringBuilder()
            val thinkParser = thinkingPolicy.newParser()

            val engineLabel = when (activeRuntime.runtimeType) {
                ModelRuntimeType.REMOTE_OPENAI -> "Cloud ($providerPreset)"
                ModelRuntimeType.LITERT_LM -> "Local (LiteRT-LM)"
                ModelRuntimeType.LLAMA_CPP -> "Local (llama.cpp)"
            }

            val tokenBatcher = TokenBatcher(flushIntervalMs = 60L) { batch ->
                val parsedState = thinkParser.feed(batch)
                val visibleState = thinkingPolicy.visibleState(parsedState)
                if (parsedState.isThinking && thinkStartNs == 0L) {
                    thinkStartNs = System.nanoTime()
                }
                if (!parsedState.isThinking && thinkStartNs > 0L && thinkDurationSec == null) {
                    thinkDurationSec = (System.nanoTime() - thinkStartNs) / 1_000_000_000.0
                }
                postOwned {
                    if (!ownsChatReply(assistantMsgId)) return@postOwned
                    val idx = chatState.ownedStreamingReplyIndex(assistantMsgId)
                    if (idx >= 0) {
                        chatState.messages[idx] = chatState.messages[idx].copy(
                            content = visibleState.answerContent,
                            reasoningContent = visibleState.reasoningContent,
                            isThinking = visibleState.isThinking,
                            thinkingDurationSec = thinkDurationSec
                        )
                    }
                }
            }

            fun handleStreamToken(tok: String) {
                if (firstTokenNs == 0L) {
                    firstTokenNs = System.nanoTime()
                    val ttftMs = ((firstTokenNs - startNs).coerceAtLeast(0L)) / 1_000_000L
                    PerformanceMetrics.recordFirstTokenMs(ttftMs, engineLabel)
                }
                tokenCount++
                rawBuffer.append(tok)
                tokenBatcher.append(tok)
            }

            fun queryForContext(activeLimit: Int): String {
                val limit = minOf(contextLimit, activeLimit.coerceAtLeast(0))
                val reserve = minOf(if (maxOut > 0) maxOut else 2048, (limit / 2).coerceAtLeast(0))
                return ChatAttachmentContext.render(
                    userText = userText,
                    evidence = attachmentEvidence,
                    contextLimitTokens = limit,
                    reservedOutputTokens = reserve,
                    fixedPromptTokens = PromptFormatter.estimateTokens(systemPrompt),
                    supportsFreshVision = freshAttachmentImages && activeRuntime.capabilities.supportsVision
                )
            }

            val result = if (activeRuntime.runtimeType == ModelRuntimeType.LITERT_LM) {
                postOwned {
                    if (!ownsChatReply(assistantMsgId)) return@postOwned
                    chatState.activeEngineContextLimit = activeRuntime.activeContextLimit()
                    chatState.activeModelMaxContext = activeRuntime.modelMaxContext()
                }
                val runtimeMessages = priorHistoryPairs.map {
                    RuntimeMessage(role = it.first, text = it.second)
                } + RuntimeMessage(
                    role = "user",
                    text = queryForContext(activeRuntime.activeContextLimit()),
                    imageBytesList = imageBytesList,
                    imageDataUrls = imageDataUrls
                )
                if (expectedModelPath == null || !liteRtLmRuntime.isLoadedFor(File(expectedModelPath))) {
                    Result.failure(IllegalStateException(localReadinessError))
                } else activeRuntime.generateStream(
                    messages = runtimeMessages,
                    systemPrompt = systemPrompt,
                    temperature = temperature,
                    maxTokens = maxOut,
                    enableThinking = thinkingPolicy.enableThinking,
                    onToken = { tok -> handleStreamToken(tok) },
                    isCancelled = { requestCancelled.get() }
                )
            } else if (useCloud) {
                val actualQuery = queryForContext(contextLimit)
                val trimmedHistory = PromptFormatter.trimHistoryToBudget(
                    systemPrompt = systemPrompt,
                    history = priorHistoryPairs,
                    currentUserQuery = actualQuery,
                    contextLimitTokens = contextLimit,
                    reserveOutputTokens = maxOut
                )
                val cloudMessages = trimmedHistory + ("user" to actualQuery)
                val client = CloudApiClient(
                    baseUrl = cloudBaseUrl,
                    model = cloudModel,
                    apiKey = cloudApiKey
                )
                client.generateChatStream(
                    messages = cloudMessages,
                    systemPrompt = systemPrompt,
                    temperature = temperature,
                    maxTokens = maxOut,
                    imageDataUrls = imageDataUrls,
                    onToken = { tok -> handleStreamToken(tok) },
                    isCancelled = { requestCancelled.get() }
                )
            } else {
                val expectedModelGeneration = expectedModelPath?.let { llamaEngine.nativeGetLoadedModelGeneration(it) } ?: 0L
                val activeCtx = llamaEngine.getActiveContextSize().coerceAtLeast(2048)
                val modelMaxCtx = runCatching { llamaEngine.nativeGetModelTrainCtx() }.getOrDefault(0)
                postOwned {
                    if (!ownsChatReply(assistantMsgId)) return@postOwned
                    chatState.activeEngineContextLimit = activeCtx
                    chatState.activeModelMaxContext = modelMaxCtx
                }
                val promptFamily = if (araReasonChat) {
                    // Use the selected Qwen3 format, not metadata from a possible replacement.
                    ModelPromptFamily.CHATML
                } else {
                    PromptFormatter.detectFamily(
                        embeddedTemplate = llamaEngine.getEmbeddedChatTemplate(),
                        modelNameOrPath = selectedModelFile
                    )
                }
                val prompt = PromptFormatter.buildMultiTurnPromptForFamily(
                    family = promptFamily,
                    systemPrompt = systemPrompt,
                    history = priorHistoryPairs,
                    currentUserQuery = queryForContext(activeCtx),
                    enableThinking = thinkingPolicy.enableThinking,
                    contextLimitTokens = minOf(contextLimit, activeCtx),
                    reserveOutputTokens = OnDeviceLlamaEngine.resolveChatMaxTokens(maxOut)
                )
                llamaEngine.generateChatStreamCancellable(
                    prompt = prompt,
                    maxTokens = maxOut,
                    temperature = temperature,
                    expectAraReason = araReasonChat,
                    expectedModelPath = expectedModelPath,
                    expectedModelGeneration = expectedModelGeneration,
                    onToken = { tok -> handleStreamToken(tok) },
                    isCancelled = { requestCancelled.get() }
                )
            }

            tokenBatcher.flushNow()
            val endNs = System.nanoTime()
            val totalSec = ((endNs - startNs).coerceAtLeast(1L)) / 1_000_000_000.0
            val ttftSec = if (firstTokenNs > 0L) ((firstTokenNs - startNs).coerceAtLeast(0L)) / 1_000_000_000.0 else totalSec
            val effectiveTokens = if (tokenCount > 0) tokenCount else (rawBuffer.length / 4).coerceAtLeast(1)
            val tokPerSec = effectiveTokens / totalSec
            val ramMb = llamaEngine.getFreeRamMb()
            val ramGbStr = if (ramMb != null) String.format(Locale.US, "%.1fGB", ramMb / 1024.0) else "N/A"

            queueChatCompletion(completion) { allowSpeech ->
                result.fold(
                    onSuccess = { fullText ->
                        val finalRaw = rawBuffer.toString().ifBlank { fullText }
                        val parsedCompletion = thinkingPolicy.finish(finalRaw)
                        val finalParsed = parsedCompletion.state
                        val finalAnswer = finalParsed.answerContent
                        val incompleteMessage = when (parsedCompletion.kind) {
                            ChatReplyCompletionKind.ANSWER -> null
                            ChatReplyCompletionKind.UNFINISHED_REASONING -> if (responseArabic) {
                                "انتهى التوليد قبل اكتمال التفكير. أعد المحاولة بحد إخراج مناسب."
                            } else {
                                "Generation ended before reasoning finished. Retry with a suitable output limit."
                            }
                            ChatReplyCompletionKind.NO_FINAL_ANSWER -> if (responseArabic) {
                                "لم يُنتج النموذج إجابة نهائية. أعد المحاولة."
                            } else {
                                "The model produced no final answer. Please retry."
                            }
                        }
                        if (incompleteMessage != null) {
                            val partial = if (finalAnswer.isBlank()) "" else {
                                val label = if (responseArabic) "إجابة جزئية:" else "Partial answer:"
                                "\n\n$label\n$finalAnswer"
                            }
                            if (chatState.finishStreamingReply(assistantMsgId) { message ->
                                    message.copy(
                                        role = ChatRole.SYSTEM_ERROR,
                                        content = incompleteMessage + partial,
                                        reasoningContent = finalParsed.reasoningContent,
                                        thinkingDurationSec = thinkDurationSec
                                    )
                                }) persistCurrentChatSession()
                        } else if (chatState.finishStreamingReply(assistantMsgId) { message ->
                            message.copy(
                                content = finalAnswer,
                                reasoningContent = finalParsed.reasoningContent,
                                thinkingDurationSec = thinkDurationSec,
                                telemetry = ChatTelemetry(
                                    tokensPerSec = tokPerSec,
                                    ttftSec = ttftSec,
                                    tokenCount = effectiveTokens,
                                    freeRamGb = ramGbStr,
                                    engineLabel = engineLabel
                                )
                            )
                        }) {
                            persistCurrentChatSession()
                            val vc = voiceController
                            if (allowSpeech && vc != null && vc.state.isOverlayOpen && vc.state.autoSpeakEnabled && finalAnswer.isNotBlank()) {
                                vc.speakAutomatically(finalAnswer)
                            }
                        }
                    },
                    onFailure = { err ->
                        val errMsg = if (err is ChatContextOverflowException) {
                            if (responseArabic) {
                                "تجاوز نص المحادثة سعة السياق المحلي. اختصر الرسالة أو المرفق، أو اختر سياقًا أكبر إذا أتاحه جهازك."
                            } else {
                                "The chat prompt exceeds the local context. Shorten the message or attachment, or choose a larger context if your device supports it."
                            }
                        } else if (useCloud) providerErrorMessage(err, responseArabic)
                        else err.message ?: "Chat inference failed"
                        CrashDiagnosticStore.recordEvent("CHAT_ERR", "Chat inference failed")
                        if (chatState.finishStreamingReply(assistantMsgId) {
                            ChatMessage(id = assistantMsgId, role = ChatRole.SYSTEM_ERROR, content = errMsg)
                        }) persistCurrentChatSession()
                    }
                )
            }
        }
        if (!sessionVm.chatModelWork.track(chatJob)) {
            completion.discard()
            if (activeChatCompletion === completion) activeChatCompletion = null
            requestCancelled.set(true)
            chatJob.cancel()
            if (chatState.finishStreamingReply(assistantMsgId)) {
                chatState.messages.removeAll { it.id == assistantMsgId }
            }
            return
        }
        activeChatJob = chatJob
        // Completion also covers cancellation before a lazy job enters its
        // body. Normal result posts precede this fallback on the same handler.
        chatJob.invokeOnCompletion {
            postChatCompletion {
                if (activeInstance !== this || isDestroyed || activeChatJob !== chatJob) return@postChatCompletion
                activeChatJob = null
                if (!consumeChatCompletion(completion, allowSpeech = true) &&
                    ownsChatReply(assistantMsgId) && chatState.finishStreamingReply(assistantMsgId)
                ) {
                    persistCurrentChatSession()
                }
                completion.discard()
                if (activeChatCompletion === completion) activeChatCompletion = null
            }
        }
        chatJob.start()
    }
}

@Composable
private fun SilentExecApp(
    state: AgentUiState,
    chatState: ChatUiState,
    showForegroundAgentApproval: Boolean,
    onForegroundAgentDecision: (TakeOverPromptState, ForegroundAgentDecision) -> Unit,
    drawerFilterState: kotlinx.coroutines.flow.StateFlow<DrawerFilterState>,
    onUpdateDrawerSessions: (List<ChatSession>, String) -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onSendGoal: (String) -> Boolean,
    onStop: () -> Unit,
    onVoiceClick: () -> Unit,
    onSelectPreset: (ProviderPreset) -> Unit,
    onSaveCloudConfig: () -> Unit,
    onTestConnection: () -> Unit,
    onRefreshModels: () -> Unit,
    onDownloadModel: (ModelCardState) -> Unit,
    onPauseModel: (ModelCardState) -> Unit,
    onResumeModel: (ModelCardState) -> Unit,
    onCancelModel: (ModelCardState) -> Unit,
    onActivateModel: (ModelCardState) -> Unit,
    onDeleteModel: (ModelCardState) -> Unit,
    onSetLanguage: (Boolean) -> Unit,
    onSetTheme: (ThemeMode) -> Unit,
    onSetExecutionMode: (com.silentexec.android.core.ExecutionMode) -> Unit,
    onSetFastRouterEnabled: (Boolean) -> Unit,
    onToggleDeveloperDebugOverlay: (Boolean) -> Unit,
    onNewSession: () -> Unit,
    onSetExecutionEngine: (String) -> Unit,
    onSetThinkingMode: (Boolean) -> Unit,
    onSetSafeMode: (Boolean) -> Unit,
    onSetStrictGbnfGrammar: (Boolean) -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onRunAgentJsonTest: () -> Unit = {},
    onRunModelSpeedTest: () -> Unit = {},
    onCopyDiagnosticReport: () -> Unit,
    onClearCrashLog: () -> Unit,
    onSendChatMessage: (String) -> Unit,
    onStopChatStreaming: () -> Unit,
    onRegenerateChatMessage: (String) -> Unit,
    onNewChat: () -> Unit,
    onSelectChatSession: (String) -> Unit,
    onDeleteChatSession: (String) -> Unit,
    onClearChatSessions: () -> Unit,
    onRetryChatHistory: () -> Unit = {},
    onPreserveUnreadableHistory: () -> Unit = {},
    onCopyText: (String) -> Unit,
    onAttachDocument: (Uri) -> Unit,
    onAttachImage: (Uri) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSetContextWindow: (Int) -> Unit,
    onSetMaxOutputTokens: (Int) -> Unit,
    onSetKvCacheQuant: (String) -> Unit,
    onSetTemperature: (Float) -> Unit,
    onSetSystemPrompt: (String) -> Unit,
    onDownloadCustomModel: (ModelReleaseItem) -> Unit,
    onImportLocalModel: (Uri) -> Unit = {},
    onSelectLocalEngine: () -> Unit,
    onSelectCloudEngine: () -> Unit,
    onRequestShizuku: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestMicrophone: () -> Unit,
    checkpointCleanupRetryId: String?,
    onIsolateUnreadableCheckpoint: (String) -> Unit,
    onRetryCheckpointCleanup: (String) -> Unit,
    onResumeInterruptedTask: (PersistedTaskState) -> Unit,
    onDismissResumableTask: (PersistedTaskState) -> Unit,
    onSaveBridgeConfig: () -> Unit,
    onCheckForUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCancelUpdate: () -> Unit,
    onToggleAutoUpdateDiscovery: (Boolean) -> Unit,
    voiceController: VoiceController? = null,
    onReadAloud: (String) -> Unit = {},
    onSendComposerGoal: (String) -> Boolean = onSendGoal,
    onBeforeScopeMutation: () -> Unit = {},
    productReviewQualification: Boolean = false,
    productSelectedApp: String? = null,
    productReviewApproved: Boolean = false,
    productOpenRunning: Boolean = false,
    productNotice: String = "NONE",
    onProductCancelSelection: () -> Unit = {},
    onProductSelectApp: () -> Unit = {},
    onProductReviewApp: () -> Unit = {},
    onProductOpenApp: () -> Unit = {}
) {
    val ar = state.isArabic
    val localizedProductNotice = when (productNotice) {
                    "NEED_ANDROID" -> if (ar) "فتح التطبيقات يتطلب Android 11 أو أحدث." else "Opening apps requires Android 11 or later."
                    "NEED_GOAL" -> if (ar) "اكتب مهمة قصيرة أولاً (١–٢٥٦ حرفاً)." else "Enter a short task first (1–256 characters)."
                    "NEED_MODE" -> if (ar) "يلزم الوضع المحلي التفاعلي والمسار السريع في إعدادات الوكيل." else "Local interactive mode and fast path are required in Agent settings."
                    "NEED_SERVICE" -> if (ar) "فعّل إمكانية الوصول من أذونات الوكيل." else "Enable accessibility in Agent permissions."
                    "BUSY" -> if (ar) "انتظر انتهاء العمل الحالي." else "Wait for current work to finish."
                    "PREREQUISITES" -> if (ar) "تعذر بدء الاختيار. راجع المهمة والأذونات والحالة الحالية." else "Choice could not start. Check the task, permissions and current state."
                    "EXPIRED" -> if (ar) "انتهت صلاحية الاختيار. اختر التطبيق مجدداً." else "Selection expired. Choose again."
                    "UNAVAILABLE" -> if (ar) "تعذر التحقق من الاختيار. اختره مجدداً." else "Selection could not be verified. Choose again."
                    "NO_DISPATCH" -> if (ar) "لم يُرسل طلب فتح التطبيق." else "No app launch was dispatched."
                    "OBSERVED" -> if (ar) "فُتح التطبيق وتم التحقق من شاشته. لم يُنفذ أي إجراء آخر." else "App opened and screen verified. No other action ran."
                    "PARTIAL" -> if (ar) "ربما فُتح التطبيق ولكن لم يكتمل التحقق. راجع الهاتف قبل المحاولة." else "The app may have opened, but verification was incomplete. Check before retrying."
                    "STOPPING" -> if (ar) "جارٍ الإيقاف؛ قد يكون التطبيق فُتح بالفعل." else "Stopping; the app may already be open."
                    "CLEANUP_UNCERTAIN" -> if (ar) "راجع المهمة المحفوظة قبل البدء مجدداً." else "Review the saved task before starting again."
                    "PREVIOUS_PARTIAL" -> if (ar) "ربما نفّذت محاولة سابقة فتح التطبيق. راجع الهاتف قبل المحاولة الجديدة." else "A previous app-open attempt may have taken effect. Check the phone before another attempt."
                    "PREVIOUS_CLEANUP_UNCERTAIN" -> if (ar) "راجع المهمة السابقة المحفوظة قبل البدء بمهمة جديدة." else "Review the previous saved task before starting another."
                    else -> null
                }
    val foregroundPrompt = state.activeTakeOverPrompt.takeIf { showForegroundAgentApproval && state.isRunning }
    var showSkillsSheet by remember { mutableStateOf(false) }
    var skillsList by remember { mutableStateOf(SkillRegistry.listSkills()) }
    // Navigation is restored once in the session VM from the Activity Bundle.
    androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {
    val density = LocalDensity.current
    val typing = WindowInsets.ime.getBottom(density) > 0
    val configuration = LocalConfiguration.current
    val selectedTab = state.activeTab
    // Preserve the conversation-only lifetime: Chat and Agent share the same
    // drawer, and leaving both destinations disposes its state as before.
    val conversationDrawer = if (selectedTab == AgentTab.CHAT || selectedTab == AgentTab.AGENT) {
        rememberDrawerState(DrawerValue.Closed)
    } else null
    // Current/target alone do not exclude a partial drawer drag. Only delegate
    // Stop when the actual offset is exactly at the known closed sheet anchor.
    // An uninitialized or constrained/moving sheet retains the global Stop.
    val blockingModal = foregroundPrompt != null || state.showEngineSwitcherSheet ||
        state.showPermissionsHub || showSkillsSheet || chatState.showParametersSheet ||
        voiceController?.state?.isOverlayOpen == true
    // Share the existing toolbar on short, sufficiently wide Chat windows.
    // When the drawer, keyboard, or modal could obscure it, keep the original
    // global Stop outside the drawer, including throughout drawer transitions.
    val stopInChatToolbar = state.isRunning && selectedTab == AgentTab.CHAT &&
        !typing && !blockingModal &&
        configuration.screenHeightDp in 1..400 && configuration.screenWidthDp >= 360 &&
        conversationDrawer?.let { drawer ->
            val closedOffsetPx = -with(density) { ConversationDrawerWidth.roundToPx() }.toFloat()
            drawer.currentValue == DrawerValue.Closed && drawer.targetValue == DrawerValue.Closed &&
                !drawer.isAnimationRunning && drawer.currentOffset == closedOffsetPx
        } == true
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            if (state.isRunning && !stopInChatToolbar) {
                Column {
                    CompactAgentStopBar(isArabic = ar, onStop = onStop)
                    if (productNotice == "STOPPING") Text(
                        if (ar) "جارٍ الإيقاف؛ قد يكون التطبيق فُتح بالفعل." else "Stopping; the app may already be open.",
                        modifier = Modifier.padding(horizontal = 12.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        bottomBar = {
            // The composer keeps its space when the IME is visible.
            if (!typing) CompactNavigationBar(
                activeTab = state.activeTab,
                isArabic = ar,
                onSelect = {
                    if (state.activeTab != it) {
                        onBeforeScopeMutation()
                        if (it == AgentTab.CHAT || it == AgentTab.AGENT) {
                            chatState.enterConversationDestination(it == AgentTab.AGENT)
                        }
                        state.activeTab = it
                    }
                }
            )
        }
    ) { innerPadding ->
        when (selectedTab) {
            AgentTab.CHAT, AgentTab.AGENT -> {
                ChatScreen(
                    agentState = state,
                    chatState = chatState,
                    drawerFilterState = drawerFilterState,
                    onUpdateDrawerSessions = onUpdateDrawerSessions,
                    onOpenEngineSwitcher = {
                        onBeforeScopeMutation()
                        state.showEngineSwitcherSheet = true
                    },
                    onSendMessage = onSendChatMessage,
                    onStopStreaming = onStopChatStreaming,
                    onRegenerateMessage = onRegenerateChatMessage,
                    onNewChat = onNewChat,
                    onSelectSession = onSelectChatSession,
                    onDeleteSession = onDeleteChatSession,
                    onClearSessions = onClearChatSessions,
                    onRetryHistory = onRetryChatHistory,
                    onPreserveUnreadableHistory = onPreserveUnreadableHistory,
                    onVoiceClick = onVoiceClick,
                    onCopyText = onCopyText,
                    onAttachDocument = onAttachDocument,
                    onAttachImage = onAttachImage,
                    onRemoveAttachment = onRemoveAttachment,
                    onSetThinkingMode = onSetThinkingMode,
                    onSetContextWindow = onSetContextWindow,
                    onSetMaxOutputTokens = onSetMaxOutputTokens,
                    onSetKvCacheQuant = onSetKvCacheQuant,
                    onSetTemperature = onSetTemperature,
                    onSetSystemPrompt = onSetSystemPrompt,
                    onOpenSkillsManager = {
                        onBeforeScopeMutation()
                        skillsList = SkillRegistry.listSkills()
                        showSkillsSheet = true
                    },
                    onOpenAgentPermissions = {
                        onBeforeScopeMutation()
                        state.showPermissionsHub = true
                    },
                    onOpenAgentSettings = {
                        onBeforeScopeMutation()
                        state.activeTab = AgentTab.SETTINGS
                    },
                    onSetAgentExecutionMode = onSetExecutionMode,
                    onSetAgentLanguage = onSetLanguage,
                    appOpenAvailable = productReviewQualification && !blockingModal,
                    appOpenRunning = productOpenRunning,
                    appOpenNotice = if (blockingModal) null
                        else if (Build.VERSION.SDK_INT < 30) {
                            if (ar) "فتح التطبيقات يتطلب Android 11 أو أحدث." else "Opening apps requires Android 11 or later."
                        } else localizedProductNotice,
                    appOpenSelectedLabel = productSelectedApp,
                    appOpenApproved = productReviewApproved,
                    onAppOpenSelect = onProductSelectApp,
                    onAppOpenReview = onProductReviewApp,
                    onAppOpenLaunch = onProductOpenApp,
                    onAppOpenCancelSelection = onProductCancelSelection,
                    onSendAgentGoal = onSendGoal,
                    onSendAgentComposerGoal = onSendComposerGoal,
                    onBeforeScopeMutation = onBeforeScopeMutation,
                    onStopAgent = onStop,
                    showToolbarAgentStop = stopInChatToolbar,
                    drawerState = checkNotNull(conversationDrawer),
                    onReadAloud = onReadAloud,
                    checkpointCleanupRetryId = checkpointCleanupRetryId,
                    onIsolateUnreadableCheckpoint = onIsolateUnreadableCheckpoint,
                    onRetryCheckpointCleanup = onRetryCheckpointCleanup,
                    onResumeInterruptedTask = onResumeInterruptedTask,
                    onDismissResumableTask = onDismissResumableTask,
                    modifier = Modifier.padding(innerPadding)
                )
            }
            AgentTab.MODELS -> ModelsProvidersScreen(
                state = state,
                onSelectPreset = onSelectPreset,
                onSaveCloudConfig = onSaveCloudConfig,
                onTestConnection = onTestConnection,
                onRefreshModels = onRefreshModels,
                onDownloadModel = onDownloadModel,
                onPauseModel = onPauseModel,
                onResumeModel = onResumeModel,
                onCancelModel = onCancelModel,
                onActivateModel = onActivateModel,
                onDeleteModel = onDeleteModel,
                onDownloadCustomModel = onDownloadCustomModel,
                onImportLocalModel = onImportLocalModel,
                modifier = Modifier.padding(innerPadding)
            )
            AgentTab.SETTINGS -> SettingsScreen(
                state = state,
                onSetLanguage = onSetLanguage,
                onSetTheme = onSetTheme,
                onSetExecutionMode = onSetExecutionMode,
                onSetFastRouterEnabled = onSetFastRouterEnabled,
                onSetExecutionEngine = onSetExecutionEngine,
                onSetThinkingMode = onSetThinkingMode,
                onSetSafeMode = onSetSafeMode,
                onSetStrictGbnfGrammar = onSetStrictGbnfGrammar,
                contextWindowSize = chatState.contextWindowSize,
                observedLocalContextSize = chatState.activeEngineContextLimit.takeIf {
                    it > 0 && state.inferenceSource == InferenceSource.OFFLINE
                },
                maxOutputTokens = chatState.maxOutputTokens,
                kvCacheQuant = chatState.kvCacheQuant,
                onSetContextWindow = onSetContextWindow,
                onSetMaxOutputTokens = onSetMaxOutputTokens,
                onSetKvCacheQuant = onSetKvCacheQuant,
                onRefreshDiagnostics = onRefreshDiagnostics,
                onCopyDiagnosticReport = onCopyDiagnosticReport,
                onClearCrashLog = onClearCrashLog,
                onRequestShizuku = onRequestShizuku,
                onSaveBridgeConfig = onSaveBridgeConfig,
                onOpenAccessibilitySettings = onOpenAccessibility,
                onOpenOverlaySettings = onOpenOverlay,
                onOpenPermissionsHub = {
                    onBeforeScopeMutation()
                    state.showPermissionsHub = true
                },
                onOpenSkillsManager = {
                    skillsList = SkillRegistry.listSkills()
                    showSkillsSheet = true
                },
                onRunModelSpeedTest = onRunModelSpeedTest,
                onRunAgentJsonTest = onRunAgentJsonTest,
                onToggleDeveloperDebugOverlay = onToggleDeveloperDebugOverlay,
                onCheckForUpdate = onCheckForUpdate,
                onInstallUpdate = onInstallUpdate,
                 onCancelUpdate = onCancelUpdate,
                onToggleAutoUpdateDiscovery = onToggleAutoUpdateDiscovery,
                modifier = Modifier.padding(innerPadding)
            )
        }

        if (foregroundPrompt == null && state.showEngineSwitcherSheet) {
            EngineSwitcherSheet(
                state = state,
                onSelectLocal = onSelectLocalEngine,
                onSelectCloud = onSelectCloudEngine,
                onOpenModelsTab = {
                    onBeforeScopeMutation()
                    state.activeTab = AgentTab.MODELS
                },
                onDismiss = { state.showEngineSwitcherSheet = false }
            )
        }

        if (foregroundPrompt == null && state.showPermissionsHub) {
            PermissionsHubSheet(
                state = state,
                onDismiss = { state.showPermissionsHub = false },
                onOpenAccessibility = onOpenAccessibility,
                onOpenOverlay = onOpenOverlay,
                onRequestBatteryUnrestricted = onRequestBatteryUnrestricted,
                onRequestNotifications = onRequestNotifications,
                onRequestMicrophone = onRequestMicrophone,
                onShizukuAction = onRequestShizuku
            )
        }

        if (foregroundPrompt == null && showSkillsSheet) {
            SkillsManagerSheet(
                isArabic = state.isArabic,
                skills = skillsList,
                onToggleSkill = { id, enabled ->
                    SkillRegistry.toggleSkill(id, enabled)
                    skillsList = SkillRegistry.listSkills()
                },
                onCreateCustomSkill = { name, desc, instr ->
                    SkillRegistry.addCustomSkill(name, desc, instr)
                    skillsList = SkillRegistry.listSkills()
                },
                onDeleteCustomSkill = { id ->
                    SkillRegistry.removeCustomSkill(id)
                    skillsList = SkillRegistry.listSkills()
                },
                onDismiss = { showSkillsSheet = false }
            )
        }
    }
    if (voiceController != null && voiceController.state.isOverlayOpen) {
        VoiceModeOverlay(
            voiceController = voiceController,
            isArabic = ar,
            allowSettingsSheet = foregroundPrompt == null,
            onClose = { voiceController.state.isOverlayOpen = false }
        )
    }
    // The shared Chat/Agent shell owns exactly one foreground approval presentation.
    // External overlay callbacks remain unchanged; no callback is invoked on disposal.
    foregroundPrompt?.let { prompt ->
        ForegroundAgentApprovalDialog(
            prompt = prompt,
            isArabic = ar,
            onDecision = { decision -> onForegroundAgentDecision(prompt, decision) }
        )
    }
    }
}
