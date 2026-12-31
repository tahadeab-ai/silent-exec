package com.silentexec.android.exec

import android.content.Context
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.Platform
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.core.ScreenJournal
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.StrictClickCheckpointLease
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.ui.ProductAppOpenReview
import com.silentexec.android.ui.ProductControlReviewOverlay
import com.silentexec.android.ui.ProductOverlayAdmissionFence
import com.silentexec.android.core.explicitAppLaunchReviewCheckpoint
import com.silentexec.android.core.EXPLICIT_APP_LAUNCH_REVIEW_GOAL
import com.silentexec.android.core.STRICT_GENERIC_REVIEW_GOAL
import com.silentexec.android.net.LanBridgeClient
import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.InferenceEngine
import com.silentexec.android.nlp.LlamaCppRuntime
import com.silentexec.android.nlp.CactusInferenceEngine
import com.silentexec.android.nlp.ModelRuntimeEngine
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PlanOrAction
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.nlp.PreparedCompactAgentPrompt
import com.silentexec.android.nlp.CompactAgentUiRecord
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

data class ScreenObservation(
    val packageName: String,
    val elements: List<String>,
    val signatureHash: String = "$packageName|${elements.joinToString("\n")}".hashCode().toString(),
    val indexedTargets: Set<Int>? = null,
    val clickableTargets: Set<Int>? = null,
    // Not included in model prompts; compare exact local identities before numeric dispatch.
    val planningWindow: IndexedPlanningWindow? = null,
    val editableTargets: Set<Int>? = null,
    // Present only for the strict local search observer's verified input.
    // Never include this in prompt construction or screen diagnostics.
    val exactSearchFieldText: String? = null
)

fun interface ScreenObserver {
    fun observe(): ScreenObservation
}

/** Created only after the caller consumes the exact user's explicit choice. */
class ConfirmedExplicitAppLaunch internal constructor(
    internal val exactGoal: String,
    internal val identity: LocalLauncherIdentity,
    internal val driver: ExplicitAppLaunchDispatch.Driver,
    internal val strictHostObservation: () -> ScreenObservation,
    // Pure, thread-safe caller-owned confirmation/lifecycle predicate. No
    // Android calls or waits; it may be rechecked under the checkpoint fence.
    internal val consentCurrent: () -> Boolean
) {
    private val used = AtomicBoolean(false)
    internal fun consumeOnce(): Boolean = used.compareAndSet(false, true)
    override fun toString(): String = "ConfirmedExplicitAppLaunch(redacted)"
}

/** Exact fresh launch shape is disjoint from all earlier deterministic routes. */
internal fun explicitLaunchGoalEligible(goal: String, identity: LocalLauncherIdentity, hostPackage: String): Boolean =
    ExplicitAppIdentitySelector.preflight(goal, true, true, true, true) == null &&
        !WhatsAppSearchPlanner.hasRequestShape(goal) &&
        YouTubeSearchHarness.parseTask(goal, true, false) == null &&
        ExplicitAppIdentitySelector.exactPackageScope(goal)?.let { it != identity.packageName } != true &&
        ExplicitAppIdentitySelector.isAddressableIdentity(identity, hostPackage)

internal enum class ExplicitLaunchCheckpointSettlement { RETIRED, REVIEW_ONLY, CLEANUP_UNCERTAIN }

/** Only a verified accepted launch or a proven clean pre-admission stop may retire. */
internal fun settleExplicitLaunchCheckpoint(
    admitted: Boolean,
    cancelled: Boolean,
    outcome: ExplicitAppLaunchDispatch.Outcome,
    retire: () -> Boolean
): ExplicitLaunchCheckpointSettlement {
    val clean = !admitted && outcome in setOf(
        ExplicitAppLaunchDispatch.Outcome.NOT_ELIGIBLE,
        ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
        ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH
    )
    val verified = admitted && !cancelled && outcome == ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE
    if (!clean && !verified) return ExplicitLaunchCheckpointSettlement.REVIEW_ONLY
    return if (runCatching { retire() }.getOrDefault(false)) ExplicitLaunchCheckpointSettlement.RETIRED
        else ExplicitLaunchCheckpointSettlement.CLEANUP_UNCERTAIN
}

/**
 * Per-engine verified explicit launch result. Both readers and writers must
 * hold the same checkpoint ownership lock used to settle/cancel the task.
 * This stores only an immutable terminal event; no callback or UI work.
 */
internal class ExplicitLaunchTerminalFence(private val checkpointLock: Any) {
    private var committed: AgentTraceEvent.Finished? = null

    fun recordVerifiedUnderLock(
        admitted: Boolean,
        cancelledAtSettlement: Boolean,
        outcome: ExplicitAppLaunchDispatch.Outcome,
        settlement: ExplicitLaunchCheckpointSettlement,
        finish: AgentTraceEvent.Finished
    ): AgentTraceEvent.Finished? {
        check(Thread.holdsLock(checkpointLock))
        if (!admitted || cancelledAtSettlement ||
            outcome != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE ||
            settlement != ExplicitLaunchCheckpointSettlement.RETIRED) return null
        check(finish.source == AgentCompletionSource.APP_VISIBLE && committed == null)
        committed = finish
        return finish
    }

    fun readUnderLock(): AgentTraceEvent.Finished? {
        check(Thread.holdsLock(checkpointLock))
        return committed
    }
}

data class AgentActionResult(
    val success: Boolean,
    val message: String
)

fun interface ActionPerformer {
    fun perform(command: ActionCommand, mode: ExecutionMode): AgentActionResult
}

enum class AgentCompletionSource { MODEL_REPORTED, VERIFIED_REPLY, SIMULATED_REPLY, APP_VISIBLE, SEARCH_ENTERED, LAUNCH_PREVIEW }

sealed interface AgentTraceEvent {
    data class Started(val goal: String) : AgentTraceEvent
    data class Observed(
        val step: Int,
        val packageName: String,
        val elementCount: Int,
        val previousScreenChanged: Boolean?
    ) : AgentTraceEvent

    data class Reasoned(
        val step: Int,
        val thought: String,
        val command: ActionCommand,
        val rawJson: String = ""
    ) : AgentTraceEvent

    data class Thinking(val step: Int) : AgentTraceEvent

    data class ConfirmRequired(
        val step: Int,
        val command: ActionCommand,
        val reason: String,
        val respond: (Boolean) -> Unit
    ) : AgentTraceEvent

    data class Acted(
        val step: Int,
        val command: ActionCommand,
        val result: AgentActionResult
    ) : AgentTraceEvent

    data class Finished(
        val summary: String,
        val stepsTaken: Int,
        val source: AgentCompletionSource = AgentCompletionSource.MODEL_REPORTED
    ) : AgentTraceEvent
    data class Failed(val message: String, val rawOutput: String? = null, val step: Int = 0) : AgentTraceEvent
    data class PlanStepUpdated(val completedCount: Int, val totalSteps: Int) : AgentTraceEvent
    data object Cancelled : AgentTraceEvent
}

internal enum class YouTubeCheckpointSettlement { RETIRED, REVIEW_ONLY, CLEANUP_UNCERTAIN }

/** No current one-shot outcome verifies the requested search results (or playback).
 * Keep the recovery record if any external effect is possible; do not call its
 * retirement callback until a clean pre-admission outcome is established. */
internal fun settleYouTubeCheckpoint(
    handoffClaimed: Boolean,
    outcome: YouTubeSearchDispatch.Outcome,
    retire: () -> Boolean
): YouTubeCheckpointSettlement {
    val clean = !handoffClaimed && when (outcome) {
        YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE,
        YouTubeSearchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
        YouTubeSearchDispatch.Outcome.UNAVAILABLE -> true
        YouTubeSearchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
        YouTubeSearchDispatch.Outcome.DISPATCHED_UNVERIFIED,
        YouTubeSearchDispatch.Outcome.DISPATCHED_APP_VISIBLE -> false
    }
    if (!clean) return YouTubeCheckpointSettlement.REVIEW_ONLY
    return if (retire()) YouTubeCheckpointSettlement.RETIRED else YouTubeCheckpointSettlement.CLEANUP_UNCERTAIN
}

/** One monotonic wait budget for a logical inference step, including JSON repair.
 * Native cancellation/draining may outlive this deadline; no new model request
 * is admitted with an expired budget. */
internal class AgentInferenceStepDeadline(
    budgetMs: Long,
    private val nowNanos: () -> Long
) {
    private val startedAt = nowNanos()
    private val budgetNanos = TimeUnit.MILLISECONDS.toNanos(budgetMs.also { require(it > 0L) })

    private fun remainingNanos(): Long {
        val elapsed = (nowNanos() - startedAt).coerceAtLeast(0L)
        return (budgetNanos - elapsed).coerceAtLeast(0L)
    }

    // Floor sub-millisecond remainder rather than extending the original deadline.
    fun remainingMillis(): Long = TimeUnit.NANOSECONDS.toMillis(remainingNanos())
    fun isExpired(): Boolean = remainingNanos() == 0L
}

/** The LAN endpoint executes, rather than merely plans. Distinguish local
 * admission from remote delivery/side effects, which cannot be proven here. */
internal fun lanExecutionUncertainNotice(isArabic: Boolean): String =
    if (isArabic) "ربما وصل طلب LAN إلى الكمبيوتر ونُفّذت إجراءات. راجع الكمبيوتر وأي مهمة محفوظة قبل المحاولة؛ لن يُعاد إرسال الطلب تلقائياً."
    else "The LAN request may have reached the PC and actions may have taken effect. Check the PC and any saved task before retrying; the request will not be automatically replayed."

/** Testable wait boundary: submission/queue delay never grants a fresh timeout. */
internal fun <T> awaitInferenceRemaining(
    deadline: AgentInferenceStepDeadline,
    await: (Long) -> T
): T {
    val remaining = deadline.remainingMillis()
    if (remaining <= 0L) throw TimeoutException()
    return await(remaining)
}

typealias AccessibilityAgentEngine = AgentOrchestrator

/**
 * Single unified AgentOrchestrator implementing:
 * Observe -> Plan -> Act -> Verify -> Recover -> Continue.
 *
 * Enforces:
 * - ensureAgentContext4K() (n_ctx = 4096 for local llama.cpp)
 * - TreeCompressor.compressForAgent() (<= 40 nodes)
 * - PromptFormatter.buildCompactAgentPrompt() (<= 2400 chars total)
 * - maxTokens = 320
 * - Anti-repeat foreground package guard
 * - Event-driven IdleWaiter screen settling
 * - Structured failure recovery (max 2 retries per sub-step without advancing plan step)
 */
class AgentOrchestrator(
    private val settings: AppSettings,
    private val observer: ScreenObserver = defaultObserver(),
    private val performer: ActionPerformer? = null,
    private val verifiedPerformer: ((ActionCommand, ExecutionMode) -> ActionExecutionResult)? = null,
    private val llamaEngine: OnDeviceLlamaEngine? = null,
    private val bridgeClient: LanBridgeClient? = null,
    private val cloudApiClient: CloudApiClient? = null,
    private val customDecider: ((prompt: String) -> String)? = null,
    private val maxSteps: Int = 12,
    private val settleDelayMs: Long = IdleWaiter.DEFAULT_MAX_WAIT_MS,
    private val inferenceEngine: InferenceEngine? = null,
    private val runtimeEngine: ModelRuntimeEngine? = null,
    private val context: Context? = null,
    private val approvalAwarePerformer: ((ActionCommand, ExecutionMode, Boolean) -> ActionExecutionResult)? = null,
    private val resumedCheckpoint: PersistedTaskState? = null,
    private val fastIntent: FastIntent? = null,
    private val fastLaunchForeground: () -> String = { observer.observe().packageName },
    // Prototype remains opt-in on an isolated test branch until device acceptance.
    private val deterministicSearchEnabled: Boolean = false,
    private val phaseObserver: (AgentPhase) -> Unit = {},
    // Fresh-only one-shot route. It never claims search results or allows replay.
    private val youtubeSearchIntent: ((ActionCommand, Boolean, () -> Boolean) -> Boolean)? = null,
    // Production supplies the live service probe. Injected synthetic adapters
    // may supply their own capability rather than use Android services.
    private val screenControlAvailable: (() -> Boolean)? = null,
    private val inferenceClockNanos: () -> Long = System::nanoTime,
    // Test seam only: production retains the existing LAN client.
    private val lanExecuteOverride: ((String, Boolean) -> Result<String>)? = null,
    private val explicitAppLaunch: ConfirmedExplicitAppLaunch? = null,
    private val productOpenOnly: Boolean = false
) {
    private val productOpenInvoked = AtomicBoolean(false)
    private enum class StepApproval { NOT_REQUIRED, APPROVED, DENIED }

    @Volatile
    private var isCancelled: Boolean = false

    @Volatile private var youtubeHandoffAdmitted = false
    @Volatile private var lanHandoffAdmitted = false
    @Volatile private var explicitLaunchAdmittedOrUncertain = false
    private var lanHandoffClosed = false

    internal fun mayHaveDispatchedYouTubeSearch(): Boolean = youtubeHandoffAdmitted
    internal fun mayHaveDispatchedLanExecution(): Boolean = lanHandoffAdmitted
    internal fun mayHaveDispatchedExplicitAppLaunch(): Boolean = explicitLaunchAdmittedOrUncertain

    private fun explicitLaunchReviewNotice(): String = if (settings.language == "en")
        "The app may have opened. Check the phone and review the saved task before retrying; no automatic replay."
        else "ربما فُتح التطبيق. تحقّق من الهاتف وراجع المهمة المحفوظة قبل إعادة المحاولة؛ لن يُعاد التنفيذ تلقائياً."

    private fun closeLanAdmission(): Boolean = synchronized(checkpointLock) {
        lanHandoffClosed = true
        lanHandoffAdmitted
    }

    private fun claimLanAdmission(requestCancelled: () -> Boolean): Boolean = synchronized(checkpointLock) {
        if (lanHandoffClosed || lanHandoffAdmitted || isCancelled || requestCancelled()) return@synchronized false
        lanHandoffAdmitted = true
        true
    }

    private val checkpointLock = Any()
    private val explicitLaunchTerminal = ExplicitLaunchTerminalFence(checkpointLock)

    /**
     * UI Stop competes with durable explicit-launch completion. Once exact
     * foreground verification and checkpoint retirement have committed, the
     * originating UI may consume that same Finished instead of overwriting it
     * with cancellation. Otherwise mark cancellation immediately, without
     * invoking the runtime: the UI must detach ownership before calling the
     * ordinary cancel() method to preserve its native cancellation ordering.
     */
    internal fun markCancelledOrReadCommittedExplicitFinish(): AgentTraceEvent.Finished? =
        synchronized(checkpointLock) {
            explicitLaunchTerminal.readUnderLock().also {
                if (it == null) isCancelled = true
            }
        }

    fun cancel() {
        synchronized(checkpointLock) { isCancelled = true }
        cancelInference()
    }

    private fun cancelInference() {
        // Runtime cancellation is cooperative. Never interrupt a synchronous
        // caller waiting on a native dispatcher: its native work may outlive it.
        val runtime = runtimeEngine
        if (runtime != null) runCatching { runtime.cancel() }
        else runCatching { (inferenceEngine ?: llamaEngine)?.cancel() }
    }

    fun run(
        goal: String,
        onEvent: (AgentTraceEvent) -> Unit
    ) {
        if (isCancelled || productOpenOnly) return
        if (ProductOverlayAdmissionFence.blocked()) {
            onEvent(AgentTraceEvent.Failed(if (settings.language == "en")
                "The control review window is still owned. Restart the app if removal could not be verified."
                else "نافذة مراجعة التحكم ما زالت قيد الحجز. أعد تشغيل التطبيق إذا تعذّر التحقق من إغلاقها."))
            return
        }
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return

        val inferenceWorker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "agent-infer").apply { isDaemon = true }
        }
        var terminalReported = false
        val report: (AgentTraceEvent) -> Unit = { event ->
            if (event is AgentTraceEvent.Finished || event is AgentTraceEvent.Failed ||
                event == AgentTraceEvent.Cancelled) terminalReported = true
            onEvent(event)
        }
        try {
            runWithWorker(cleanGoal, inferenceWorker, report)
        } catch (failure: Exception) {
            // Observation, policy, dispatch and verification can throw independently
            // of inference (for example, a stale Accessibility window). Never
            // allow an ordinary exception to escape the Agent worker as a crash.
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            val cancelled = isCancelled || failure is CancellationException ||
                Thread.currentThread().isInterrupted
            // No exception text, screen content or model output in diagnostics.
            CrashDiagnosticStore.recordEvent("AGENT_BOUNDARY", failure.javaClass.simpleName)
            if (!terminalReported) {
                report(if (lanHandoffAdmitted) AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"))
                else if (explicitLaunchAdmittedOrUncertain) AgentTraceEvent.Failed(explicitLaunchReviewNotice())
                else if (cancelled) AgentTraceEvent.Cancelled else AgentTraceEvent.Failed(
                    if (settings.language == "en")
                        "Agent execution was interrupted by an error. Review the last action before trying again."
                    else "توقّف تنفيذ الوكيل بسبب خطأ. راجع آخر إجراء قبل المحاولة مرة أخرى."
                ))
            }
        } finally {
            // A timed-out Future can be cancelled while its native work is
            // still executing. Keep the outer Agent job (and runtime lease)
            // alive until this worker has really returned. This runs on IO.
            drainAgentInferenceWorker(inferenceWorker)
        }
    }

    /**
     * An app launch is complete only after a fresh active-window identity check.
     * The pre-dispatch sensitive-screen observer is deliberately separate: after
     * launch we need no screen text, no planning and no further action.
     */
    private fun awaitFastLaunchForeground(expectedPackage: String): Boolean {
        repeat(6) { attempt ->
            if (isCancelled || Thread.currentThread().isInterrupted) return false
            if (fastLaunchForeground() == expectedPackage) return !isCancelled
            if (attempt < 5) {
                try {
                    Thread.sleep(125L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    /** One explicit app search dispatch, distinct from completion of the requested search. */
    private fun runYouTubeSearch(
        goal: String,
        dispatch: (ActionCommand, Boolean, () -> Boolean) -> Boolean,
        onEvent: (AgentTraceEvent) -> Unit
    ) {
        fun enabled() = settings.fastRouterEnabled && settings.inferenceSource == InferenceSource.OFFLINE &&
            settings.executionMode == ExecutionMode.INTERACTIVE
        fun fail(en: String, ar: String) =
            onEvent(AgentTraceEvent.Failed(if (settings.language == "en") en else ar, step = 1))
        // Real one-shot search has its own admission path and live-service
        // probe. The optional seam remains null in synthetic callers.
        fun connected() = screenControlAvailable?.let { probe ->
            runCatching { probe() }.getOrDefault(false)
        } ?: true
        val request = YouTubeSearchHarness.parseTask(goal, enabled(), resumedCheckpoint != null)
        if (request == null) {
            fail("The one-shot YouTube search is not available for this task.",
                "مسار بحث يوتيوب المباشر غير متاح لهذه المهمة.")
            return
        }
        if (isCancelled) { onEvent(AgentTraceEvent.Cancelled); return }
        if (!connected()) {
            CrashDiagnosticStore.recordEvent("AGENT_ADMISSION",
                AgentAdmissionDiagnostics.denied(AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED))
            fail("Screen control is not connected. Enable SilentExec in Manage permissions. No action was dispatched.",
                "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات. لم يُنفّذ أي إجراء.")
            return
        }
        phaseObserver(AgentPhase.OBSERVING)
        val before = observer.observe()
        if (isCancelled || Thread.currentThread().isInterrupted) {
            onEvent(AgentTraceEvent.Cancelled)
            return
        }
        val query = request.query
        val cmd = ActionCommand(ActionType.OPEN_ANDROID_APP, target = YouTubeSearchHarness.PACKAGE,
            args = JsonObject(mapOf("query" to JsonPrimitive(query))),
            platform = Platform.ANDROID, confidence = 1.0)
        if (before.packageName.isBlank() ||
            SensitiveScreenGuard.evaluate(1, cmd, null, uiStrings = before.elements) != null) {
            if (before.packageName.isBlank()) CrashDiagnosticStore.recordEvent("AGENT_ADMISSION",
                AgentAdmissionDiagnostics.denied(AgentAdmissionDiagnostics.Denial.OBSERVATION_UNAVAILABLE))
            fail("Cannot verify a safe active window; no search was dispatched.",
                "تعذّر التحقق من النافذة النشطة الآمنة؛ لم يُرسل البحث.")
            return
        }
        phaseObserver(AgentPhase.APPROVAL)
        val approval = confirmIfSensitive(1, cmd, onEvent)
        if (approval == StepApproval.DENIED || isCancelled) {
            onEvent(AgentTraceEvent.Cancelled)
            return
        }
        // Mark the pending dispatch durably, but this one-shot route may not be replayed.
        val pending = PersistedTaskState(goal = goal, workingMemory = AgentWorkingMemory(goal = goal, maxSteps = 1),
            stepHistory = emptyList(), checkpointId = java.util.UUID.randomUUID().toString(), modelFree = true)
        val saved = synchronized(checkpointLock) {
            if (isCancelled || Thread.currentThread().isInterrupted) null
            else context?.let { TaskStateStore.saveIfEmpty(it, pending) } ?: EmptyTaskSaveResult.SAVED
        }
        when (saved) {
            null -> { onEvent(AgentTraceEvent.Cancelled); return }
            EmptyTaskSaveResult.OCCUPIED -> {
                fail("An interrupted task is already saved. Review its recovery options or explicitly dismiss its checkpoint before starting a new search. No search was dispatched.",
                    "توجد مهمة متوقفة محفوظة. راجع خيارات استردادها أو احذف نقطتها صراحةً قبل بدء بحث جديد. لم يُرسل البحث.")
                return
            }
            EmptyTaskSaveResult.UNREADABLE -> {
                fail("The saved task is unreadable. It has not been replaced. Review checkpoint recovery or search manually in YouTube.",
                    "تعذّرت قراءة المهمة المحفوظة ولم تُستبدل. راجع استرداد نقطة المهمة أو ابحث يدويًا في يوتيوب.")
                return
            }
            EmptyTaskSaveResult.UNCERTAIN -> {
                fail("Task checkpoint state is uncertain. Review the interrupted-task or cleanup controls before starting a new search. No search was dispatched.",
                    "حالة نقطة المهمة غير مؤكدة. راجع خيارات المهمة المتوقفة أو تنظيف النقطة قبل بدء بحث جديد. لم يُرسل البحث.")
                return
            }
            EmptyTaskSaveResult.SAVED -> Unit
        }
        phaseObserver(AgentPhase.OBSERVING)
        val fresh = observer.observe()
        val decision = SafetyGate.evaluate(cmd)
        val permitted = enabled() && connected() && fresh.packageName == before.packageName &&
            fresh.signatureHash == before.signatureHash && fresh.hasSamePlanningTargets(before) &&
            SensitiveScreenGuard.evaluate(1, cmd, null, uiStrings = fresh.elements) == null &&
            decision !is SafetyDecision.Block &&
            (decision !is SafetyDecision.RequireConfirm || approval == StepApproval.APPROVED)
        var handoffClaimed = false
        var handoffRejected = false
        val attempt = if (!permitted) YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE else
            YouTubeSearchDispatch.run(goal, enabled(), false, object : YouTubeSearchDispatch.Driver {
                override fun dispatchExactYouTube(query: String): Boolean =
                    dispatch(cmd, approval == StepApproval.APPROVED) {
                        // Last admission point, called by the adapter after resolution
                        // immediately before startActivity. Stop and handoff compete
                        // under the same lock; never hold it during the Android call.
                        val dispatchWindow = if (!isCancelled && !Thread.currentThread().isInterrupted)
                            observer.observe() else null
                        val safeWindow = dispatchWindow != null &&
                            dispatchWindow.packageName == fresh.packageName &&
                            dispatchWindow.signatureHash == fresh.signatureHash &&
                            dispatchWindow.hasSamePlanningTargets(fresh) &&
                            SensitiveScreenGuard.evaluate(1, cmd, null, uiStrings = dispatchWindow.elements) == null
                        val serviceConnected = connected()
                        synchronized(checkpointLock) {
                            val eligible = safeWindow && serviceConnected && !isCancelled && !Thread.currentThread().isInterrupted &&
                                enabled() && !handoffClaimed
                            val claim = {
                                handoffClaimed = true
                                youtubeHandoffAdmitted = true
                            }
                            val current = eligible && (context?.let {
                                TaskStateStore.claimIfCurrent(it, pending, claim)
                            } ?: run { claim(); true })
                            if (!current) handoffRejected = true
                            current
                        }
                    }
                override fun observeForeground(): String? {
                    phaseObserver(AgentPhase.VERIFYING)
                    return YouTubeSearchHarness.PACKAGE.takeIf { awaitFastLaunchForeground(it) }
                }
            }, beforeDispatch = { phaseObserver(AgentPhase.DISPATCH) }) {
                isCancelled || Thread.currentThread().isInterrupted
            }
        val outcome = when {
            // Once logical admission wins, even a false adapter acknowledgement
            // cannot prove that the external activity did not start.
            handoffClaimed && (attempt == YouTubeSearchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH ||
                attempt == YouTubeSearchDispatch.Outcome.UNAVAILABLE ||
                attempt == YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE) ->
                YouTubeSearchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN
            handoffRejected && !handoffClaimed && attempt == YouTubeSearchDispatch.Outcome.UNAVAILABLE ->
                YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE
            else -> attempt
        }
        // The exact model-free record stays review-only on process death AND
        // normal return with any possible external effect. The route cannot
        // verify results or playback, even when YouTube is visible.
        val settlement = settleYouTubeCheckpoint(handoffClaimed, outcome) {
            context?.let { TaskStateStore.retireIfCurrent(it, pending) } ?: true
        }
        if (settlement == YouTubeCheckpointSettlement.CLEANUP_UNCERTAIN) {
            fail("Task checkpoint changed or cleanup is uncertain. Review the saved task; no search was dispatched.",
                "تغيّرت نقطة المهمة أو تعذّر التأكد من تنظيفها. راجع المهمة المحفوظة؛ لم يُرسل البحث.")
            return
        }
        val reviewEn = " Review the phone and any saved task before retrying; no automatic replay."
        val reviewAr = " راجع الهاتف وأي مهمة محفوظة قبل إعادة المحاولة؛ لن يُعاد التنفيذ تلقائياً."
        when (outcome) {
            YouTubeSearchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH -> onEvent(AgentTraceEvent.Cancelled)
            YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE -> fail("Screen, settings or task checkpoint changed; no search was dispatched.",
                "تغيّرت الشاشة أو الإعدادات أو نقطة المهمة؛ لم يُرسل البحث.")
            YouTubeSearchDispatch.Outcome.UNAVAILABLE -> fail("YouTube search intent unavailable. Search manually; no browser was opened.",
                "أمر بحث يوتيوب غير متاح. ابحث يدوياً؛ لم يُفتح المتصفح.")
            YouTubeSearchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN -> fail("Search dispatch is uncertain. Check YouTube before trying again." + reviewEn,
                "إرسال البحث غير مؤكد. راجع يوتيوب قبل إعادة المحاولة." + reviewAr)
            YouTubeSearchDispatch.Outcome.DISPATCHED_UNVERIFIED -> fail("Search dispatched; foreground and results were not verified. Check the phone." + reviewEn,
                "أُرسل طلب البحث؛ لم يتم التحقق من التطبيق النشط أو النتائج. راجع الهاتف." + reviewAr)
            YouTubeSearchDispatch.Outcome.DISPATCHED_APP_VISIBLE -> if (request.openFirstVideo) {
                // No reviewed YouTube results/player profile on this device.
                // Do not fall back to model guesses or cross the consent boundary.
                fail("Search request dispatched and YouTube is visible. Search results and the first video could not be verified; open the first video manually." + reviewEn,
                    "أُرسل طلب البحث وظهر يوتيوب. تعذّر التحقق من النتائج والفيديو الأول؛ افتح الفيديو الأول يدوياً." + reviewAr)
            } else fail("Search dispatched and YouTube is visible. Search results were not verified." + reviewEn,
                "أُرسل طلب البحث وظهر يوتيوب. لم يتم التحقق من نتائج البحث." + reviewAr)
        }
    }

    internal data class ProductProposalEvidence internal constructor(
        val targetPackage: String,
        val actualInferenceRequested: Boolean,
        val rawReturned: Boolean,
        val offeredCount: Int,
        val selectedId: Int?,
        val checkedBefore: Boolean?,
        val terminal: ProductOpenOutcome
    ) { override fun toString() = "ProductProposalEvidence(redacted)" }

    private val productProposalEvidence = AtomicReference<ProductProposalEvidence?>(null)
    internal fun productProposalEvidenceAfterWorker(): ProductProposalEvidence? = productProposalEvidence.get()

    internal enum class ProductOpenOutcome {
        NO_DISPATCH, APP_OBSERVED, PROPOSAL_REVIEW_APPROVED, PROPOSAL_REVIEW_REJECTED,
        REVIEW_ONLY, CLEANUP_UNCERTAIN
    }

    /**
     * Exact typed product open/observe and optional local proposal review.
     * Never enters run(), an action executor, or whole-goal completion. Existing engine
     * Stop lock owns the durable review marker and possible start claim.
     */
    internal fun runProductOpenObserve(permit: ProductAppOpenReview.Permit,
                                       runtimeOwner: Any,
                                       reviewOverlay: ProductControlReviewOverlay? = null,
                                       modelCurrent: () -> Boolean = { false }): ProductOpenOutcome {
        if (ProductOverlayAdmissionFence.blocked()) return ProductOpenOutcome.NO_DISPATCH
        val ctx = context ?: return ProductOpenOutcome.NO_DISPATCH
        val service = SilentExecAccessibilityService.get() ?: return ProductOpenOutcome.NO_DISPATCH
        if (!productOpenOnly || !productOpenInvoked.compareAndSet(false, true) ||
            !permit.bindEngine(this, runtimeOwner, checkpointLock, service)) return ProductOpenOutcome.NO_DISPATCH
        val selection = permit.selection
        val identity = selection.stamp.identity
        var lease: StrictClickCheckpointLease? = null
        fun enabled() = settings.fastRouterEnabled && settings.inferenceSource == InferenceSource.OFFLINE &&
            settings.executionMode == ExecutionMode.INTERACTIVE
        fun connected(): Boolean {
            val current = SilentExecAccessibilityService.get()
            return permit.serviceCurrent(current) && current === service
        }
        fun stopped() = isCancelled || Thread.currentThread().isInterrupted || !permit.current() || !enabled() || !connected()
        val cmd = ActionCommand(ActionType.OPEN_ANDROID_APP, target = identity.packageName,
            platform = Platform.ANDROID, confidence = 1.0)
        fun policyAllows() = SafetyGate.evaluate(cmd) !is SafetyDecision.Block
        fun safeHost(): ScreenObservation? = runCatching {
            if (!connected()) return null
            val observed = service.observeFastLaunchForeground()
            if (!connected()) return null
            val host = ctx.packageName
            val window = observed.signatureHash.removePrefix("$host|").toIntOrNull()
            observed.takeIf {
                permit.hostFocused() && it.packageName == host && it.signatureHash.startsWith("$host|") &&
                    window != null && window >= 0 && it.elements.isEmpty() &&
                    it.planningWindow == null && it.indexedTargets == null &&
                    SensitiveScreenGuard.evaluate(1, cmd, null, uiStrings = it.elements) == null
            }
        }.getOrNull()

        fun observeTarget(): StrictGenericDetailedResult.Ready<android.view.accessibility.AccessibilityNodeInfo>? {
            if (!connected()) return null
            fun frame() = runCatching {
                service.observeStrictGenericDetailed("", StrictGenericObservationBudget(externalCheck = {
                    check(!stopped() && connected())
                })) as? StrictGenericDetailedResult.Ready<android.view.accessibility.AccessibilityNodeInfo>
            }.getOrNull()
            val first = frame() ?: return null
            val fresh = frame() ?: return null
            val w = fresh.planningWindow
            return fresh.takeIf { first !== fresh && first.planningWindow == w && w.packageName == identity.packageName &&
                w.windowId >= 0 && w.orientation in 1..2 && w.elements.isNotEmpty() && !stopped() &&
                connected() }
        }

        var result = ProductOpenOutcome.NO_DISPATCH
        var proposedEvidence: ProductProposalEvidence? = null
        try {
            if (stopped() || !connected() || !policyAllows() || !permit.hostFocused()) return result
            val before = safeHost() ?: return result
            val driver = AndroidExplicitAppLaunchDriver.forProductStagedSelection(ctx, selection.lookup,
                selection.staged, service, permit::hostFocused, ::stopped)
            if (!driver.stillEligible(identity) || stopped()) return result
            lease = synchronized(checkpointLock) {
                if (stopped() || !permit.hostFocused()) null
                else TaskStateStore.beginStrictClickCheckpoint(ctx, strictGenericReviewCheckpoint())
            }
            val owned = lease ?: return ProductOpenOutcome.REVIEW_ONLY
            val outcome = ExplicitAppLaunchDispatch(identity, ctx.packageName).run(driver,
                claimAdmission = { selected ->
                    val fresh = if (!stopped()) safeHost() else null
                    val serviceReady = connected()
                    val eligible = fresh != null && fresh.signatureHash == before.signatureHash && policyAllows()
                    synchronized(checkpointLock) {
                        if (!eligible || !serviceReady || !connected() || stopped() || selected != identity) return@synchronized false
                        var claimed = false
                        val current = TaskStateStore.claimStrictClickCheckpoint(owned) {
                            claimed = permit.claimUnderLock(this, checkpointLock, SilentExecAccessibilityService.get())
                            if (claimed) explicitLaunchAdmittedOrUncertain = true
                        }
                        current && claimed
                    }
                }, cancelled = ::stopped)
            val initialFrame = if (outcome == ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE && !stopped())
                observeTarget() else null
            var observed = initialFrame != null && driver.stillEligible(identity) && !stopped() && connected()
            var partial = ProductOpenOutcome.APP_OBSERVED
            if (observed && reviewOverlay != null && initialFrame != null) {
                val llama = llamaEngine
                fun proposalCancelled() = stopped() || !runCatching { modelCurrent() }.getOrDefault(false)
                if (llama == null || !llama.isLoaded() || runtimeEngine?.runtimeType != ModelRuntimeType.LLAMA_CPP ||
                    proposalCancelled()) {
                    observed = false
                } else {
                    val prompt = ProductCheckablePrompt.prepare(service, initialFrame,
                        selection.staged.exactGoal, ::proposalCancelled)
                    if (prompt != null && !proposalCancelled()) {
                        // Actual selected local GGUF; no external provider,
                        // repair, canned target, alternate model or action.
                        val raw = llama.inferPlanOrActionJsonCancellable(prompt.rendered, prompt.grammar, 64) {
                            proposalCancelled()
                        }.getOrNull()
                        val proposal = raw?.let { prompt.parseOnce(it, ::proposalCancelled) }
                        proposedEvidence = ProductProposalEvidence(identity.packageName, true, raw != null,
                            prompt.offeredCount, proposal?.id, proposal?.checkedBefore, ProductOpenOutcome.REVIEW_ONLY)
                        if (proposal != null && !proposalCancelled()) {
                            val reviewedApp = selection.stamp.displayedLabel + "\n\u2066" + identity.packageName +
                                "\u2069\n\u2066" + identity.activityName + "\u2069"
                            val review = reviewOverlay.awaitReview(proposal, reviewedApp,
                                selection.staged.exactGoal, { !proposalCancelled() })
                            // Actual overlay removed before reproof. Even
                            // approved review NEVER invokes a click.
                            observed = review !== ProductControlReviewOverlay.Result.CleanupUncertain &&
                                !proposalCancelled() && proposal.freshCurrent(::proposalCancelled) &&
                                driver.stillEligible(identity) && !proposalCancelled()
                            if (observed) partial = when (review) {
                                is ProductControlReviewOverlay.Result.Approved -> ProductOpenOutcome.PROPOSAL_REVIEW_APPROVED
                                ProductControlReviewOverlay.Result.RejectedByUser -> ProductOpenOutcome.PROPOSAL_REVIEW_REJECTED
                                else -> ProductOpenOutcome.APP_OBSERVED
                            }
                        } else {
                            // No valid proposal, no approval or action. Do
                            // not claim app observation if target changed.
                            observed = !proposalCancelled() && observeTarget()?.planningWindow == initialFrame.planningWindow
                        }
                    } else observed = !proposalCancelled() && observeTarget()?.planningWindow == initialFrame.planningWindow
                }
            }
            result = synchronized(checkpointLock) {
                val clean = !permit.claimedLaunch() && outcome in setOf(
                    ExplicitAppLaunchDispatch.Outcome.NOT_ELIGIBLE,
                    ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
                    ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH)
                val verified = permit.claimedLaunch() && observed && !stopped() && connected()
                if (clean || verified) {
                    if (!TaskStateStore.retireStrictClickCheckpoint(owned)) ProductOpenOutcome.CLEANUP_UNCERTAIN
                    else if (verified) partial else ProductOpenOutcome.NO_DISPATCH
                } else ProductOpenOutcome.REVIEW_ONLY
            }
        } catch (_: Exception) {
            result = if (lease == null && !permit.claimedLaunch()) ProductOpenOutcome.NO_DISPATCH
                else ProductOpenOutcome.REVIEW_ONLY
        } finally {
            // Optional model inference is synchronous on this exact counted
            // worker and has returned. Release only here, never a UI callback.
            val owned = lease
            if (owned != null && !synchronized(checkpointLock) {
                    TaskStateStore.releaseStrictClickCheckpointAfterDrain(owned)
                }) result = ProductOpenOutcome.CLEANUP_UNCERTAIN
            permit.finish()
            // Local fixed diagnostic only after actual synchronous worker
            // and exact lease release. Never a model input or authority.
            productProposalEvidence.set(proposedEvidence?.copy(terminal = result))
        }
        return result
    }

    /** Optional, confirmed exact app launch only. Never enter the model loop. */
    private fun runExplicitAppLaunch(
        goal: String,
        binding: ConfirmedExplicitAppLaunch,
        onEvent: (AgentTraceEvent) -> Unit
    ) {
        fun stopped() = isCancelled || Thread.currentThread().isInterrupted
        fun enabled() = settings.fastRouterEnabled && settings.inferenceSource == InferenceSource.OFFLINE &&
            settings.executionMode == ExecutionMode.INTERACTIVE
        fun consent() = runCatching { binding.consentCurrent() }.getOrDefault(false)
        fun connected() = runCatching { screenControlAvailable?.invoke() == true }.getOrDefault(false)
        fun fail(en: String, ar: String) =
            onEvent(AgentTraceEvent.Failed(if (settings.language == "en") en else ar, step = 1))
        val ctx = context
        if (!binding.consumeOnce() || ctx == null || resumedCheckpoint != null ||
            fastIntent != null || deterministicSearchEnabled || youtubeSearchIntent != null ||
            binding.exactGoal != goal || !enabled() || !consent() ||
            !explicitLaunchGoalEligible(goal, binding.identity, ctx.packageName)) {
            fail("The confirmed local app launch is no longer eligible. No action was dispatched.",
                "فتح التطبيق المحلي المؤكد لم يعد متاحًا. لم يُنفّذ أي إجراء.")
            return
        }
        if (stopped()) { onEvent(AgentTraceEvent.Cancelled); return }
        if (!connected()) {
            CrashDiagnosticStore.recordEvent("AGENT_ADMISSION",
                AgentAdmissionDiagnostics.denied(AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED))
            fail("Screen control is not connected. No action was dispatched.",
                "التحكم بالشاشة غير متصل. لم يُنفّذ أي إجراء.")
            return
        }
        val host = ctx.packageName
        val cmd = ActionCommand(ActionType.OPEN_ANDROID_APP, target = binding.identity.packageName,
            platform = Platform.ANDROID, confidence = 1.0)
        // A current consumed explicit user choice satisfies RequireConfirm;
        // SafetyGate.Block is never overridden.
        fun policyAllows() = SafetyGate.evaluate(cmd) !is SafetyDecision.Block
        // The caller supplies the existing strict safe foreground observer.
        // Reject generic planning records or a non-host window. The strict
        // observer verifies sensitive/password/overlay state before returning
        // this local identity-only signature; never record it in diagnostics.
        fun safeHost(): ScreenObservation? = runCatching {
            val observed = binding.strictHostObservation()
            val window = observed.signatureHash.removePrefix("$host|").toIntOrNull()
            observed.takeIf {
                it.packageName == host && it.signatureHash.startsWith("$host|") && window != null && window >= 0 &&
                    it.elements.isEmpty() && it.planningWindow == null && it.indexedTargets == null &&
                    SensitiveScreenGuard.evaluate(1, cmd, null, uiStrings = it.elements) == null
            }
        }.getOrNull()
        phaseObserver(AgentPhase.OBSERVING)
        val before = safeHost()
        if (stopped()) { onEvent(AgentTraceEvent.Cancelled); return }
        if (before == null || !policyAllows() || !consent() || !enabled()) {
            fail("The active host or app launch confirmation could not be verified. No action was dispatched.",
                "تعذّر التحقق من النافذة النشطة أو تأكيد فتح التطبيق. لم يُنفّذ أي إجراء.")
            return
        }

        phaseObserver(AgentPhase.APPROVAL)
        val pending = explicitAppLaunchReviewCheckpoint()
        val saved = synchronized(checkpointLock) {
            if (stopped() || !enabled() || !consent()) null
            else TaskStateStore.saveIfEmpty(ctx, pending)
        }
        if (saved == null) {
            if (stopped()) onEvent(AgentTraceEvent.Cancelled)
            else fail("The launch settings or confirmation changed. No action was dispatched.",
                "تغيّرت إعدادات فتح التطبيق أو تأكيده. لم يُنفّذ أي إجراء.")
            return
        }
        if (saved != EmptyTaskSaveResult.SAVED) {
            fail("The saved task must be reviewed or its storage verified before a new app launch. No action was dispatched.",
                "يجب مراجعة المهمة المحفوظة أو التحقق من تخزينها قبل فتح تطبيق جديد. لم يُنفّذ أي إجراء.")
            return
        }

        var claimed = false
        phaseObserver(AgentPhase.DISPATCH)
        val dispatch = ExplicitAppLaunchDispatch(binding.identity, host)
        val outcome = dispatch.run(object : ExplicitAppLaunchDispatch.Driver {
            override fun stillEligible(identity: LocalLauncherIdentity): Boolean =
                enabled() && consent() && connected() && binding.driver.stillEligible(identity)

            override fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean): Boolean =
                binding.driver.dispatchExact(identity, admit)

            override fun observeForeground(): String? {
                phaseObserver(AgentPhase.VERIFYING)
                return binding.driver.observeForeground()
            }
        }, claimAdmission = { selected ->
            // Strict foreground and service reads happen outside the lock.
            // The driver has just re-resolved its exact component and invokes
            // this callback immediately before the only possible start call.
            val fresh = if (!stopped()) safeHost() else null
            val serviceConnected = connected()
            val safe = fresh != null && fresh.packageName == before.packageName &&
                fresh.signatureHash == before.signatureHash && policyAllows()
            synchronized(checkpointLock) {
                safe && serviceConnected && selected == binding.identity && !stopped() &&
                    enabled() && consent() && !claimed &&
                    TaskStateStore.claimIfCurrent(ctx, pending) {
                        claimed = true
                        explicitLaunchAdmittedOrUncertain = true
                    }
            }
        }, cancelled = ::stopped)

        val verifiedFinish = AgentTraceEvent.Finished(
            if (settings.language == "en") "Selected app is visible." else "ظهر التطبيق المحدد.",
            1, AgentCompletionSource.APP_VISIBLE)
        val (settlement, committedFinish) = synchronized(checkpointLock) {
            if (outcome == ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN ||
                outcome == ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED)
                explicitLaunchAdmittedOrUncertain = true
            val cancelledAtSettlement = stopped()
            val result = settleExplicitLaunchCheckpoint(claimed, cancelledAtSettlement, outcome) {
                TaskStateStore.retireIfCurrent(ctx, pending)
            }
            // Retirement and publication ownership are one linearization
            // point. Main may process Stop before the queued Finished arrives.
            val committed = explicitLaunchTerminal.recordVerifiedUnderLock(
                claimed, cancelledAtSettlement, outcome, result, verifiedFinish)
            result to committed
        }
        when (settlement) {
            ExplicitLaunchCheckpointSettlement.REVIEW_ONLY -> onEvent(AgentTraceEvent.Failed(explicitLaunchReviewNotice(), step = 1))
            ExplicitLaunchCheckpointSettlement.CLEANUP_UNCERTAIN -> fail(
                if (explicitLaunchAdmittedOrUncertain) explicitLaunchReviewNotice()
                else "Task checkpoint cleanup is uncertain. No action was dispatched; review the saved task.",
                if (explicitLaunchAdmittedOrUncertain) explicitLaunchReviewNotice()
                else "تعذّر التأكد من تنظيف نقطة المهمة. لم يُنفّذ أي إجراء؛ راجع المهمة المحفوظة.")
            ExplicitLaunchCheckpointSettlement.RETIRED -> when (outcome) {
                ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE -> onEvent(checkNotNull(committedFinish))
                ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH -> onEvent(AgentTraceEvent.Cancelled)
                else -> fail("The exact app launch was unavailable or no longer confirmed. No action was dispatched.",
                    "فتح التطبيق المحدد غير متاح أو لم يعد مؤكدًا. لم يُنفّذ أي إجراء.")
            }
        }
    }

    private fun runWithWorker(
        cleanGoal: String,
        inferenceWorker: ExecutorService,
        onEvent: (AgentTraceEvent) -> Unit
    ) {
        if (resumedCheckpoint?.isStrictGenericReviewOnly() == true ||
            resumedCheckpoint?.goal == STRICT_GENERIC_REVIEW_GOAL || cleanGoal == STRICT_GENERIC_REVIEW_GOAL) {
            val knownReview = resumedCheckpoint?.isStrictGenericReviewOnly() == true
            onEvent(AgentTraceEvent.Failed(if (knownReview) {
                if (settings.language == "en")
                    "This saved screen task is review-only. Check the phone manually; it will not be replayed."
                else "مهمة الشاشة المحفوظة للمراجعة فقط. تحقّق من الهاتف يدويًا؛ لن يُعاد تنفيذها."
            } else {
                if (settings.language == "en")
                    "This internal recovery marker is not a runnable command. Review the recovery card if present."
                else "علامة الاسترداد الداخلية ليست أمرًا قابلًا للتنفيذ. راجع بطاقة الاسترداد إن ظهرت."
            }))
            return
        }
        // MainActivity is not the only caller. A protected persisted screen
        // checkpoint must also fence a fresh direct core run before Started,
        // observation, model inference or dispatch. The null-context test
        // harness intentionally has no persistent Android slot.
        if (context != null && TaskStateStore.strictGenericReviewRequired(context)) {
            val knownReview = TaskStateStore.load(context)?.isStrictGenericReviewOnly() == true
            onEvent(AgentTraceEvent.Failed(if (knownReview) {
                if (settings.language == "en")
                    "This saved screen task is review-only. Check the phone manually; it will not be replayed."
                else "مهمة الشاشة المحفوظة للمراجعة فقط. تحقّق من الهاتف يدويًا؛ لن يُعاد تنفيذها."
            } else {
                if (settings.language == "en")
                    "The saved checkpoint cannot be verified. Review recovery before starting a new task."
                else "تعذّر التحقق من نقطة المهمة المحفوظة. راجع خيارات الاسترداد قبل بدء مهمة جديدة."
            }))
            return
        }
        if (resumedCheckpoint?.isExplicitAppLaunchReviewOnly() == true ||
            cleanGoal == EXPLICIT_APP_LAUNCH_REVIEW_GOAL) {
            onEvent(AgentTraceEvent.Failed(if (settings.language == "en")
                "This saved app launch is review-only. Check the phone manually; it will not be replayed."
                else "فتح التطبيق المحفوظ للمراجعة فقط. تحقّق من الهاتف يدويًا؛ لن يُعاد التنفيذ."))
            return
        }
        onEvent(AgentTraceEvent.Started(cleanGoal))
        if (explicitAppLaunch != null) {
            runExplicitAppLaunch(cleanGoal, explicitAppLaunch, onEvent)
            return
        }
        if (youtubeSearchIntent != null) {
            runYouTubeSearch(cleanGoal, youtubeSearchIntent, onEvent)
            return
        }
        // Supported explicit compound request is fresh-only, local and bounded.
        // Missing adapter/settings must never send it into the generic model loop.
        if (YouTubeSearchHarness.parseCompound(cleanGoal, true, false) != null) {
            onEvent(AgentTraceEvent.Failed(if (settings.language == "en")
                "This YouTube task requires a fresh Offline Interactive Fast Path session. No action was dispatched."
                else "تتطلب مهمة يوتيوب هذه جلسة جديدة دون اتصال بالوضع التفاعلي والمسار السريع. لم يُرسل أي إجراء."))
            return
        }

        val direct = fastIntent?.takeIf {
            FastIntentRouter.select(cleanGoal, enabled = true, resumed = resumedCheckpoint != null && !resumedCheckpoint.modelFree) == it
        }
        if (fastIntent != null && direct == null) {
            onEvent(AgentTraceEvent.Failed("Invalid deterministic route; no action dispatched."))
            return
        }

        val deterministicName = WhatsAppSearchPlanner.parse(cleanGoal, deterministicSearchEnabled, resumedCheckpoint != null && !resumedCheckpoint.modelFree)
        var deterministicPhase = WhatsAppSearchPlanner.Phase.ENTER_APP
        if (resumedCheckpoint?.modelFree == true &&
            (settings.inferenceSource != InferenceSource.OFFLINE || (direct == null && deterministicName == null))) {
            onEvent(AgentTraceEvent.Failed("Model-free checkpoint requires its local deterministic route."))
            return
        }
        if (direct != null && deterministicName != null) {
            onEvent(AgentTraceEvent.Failed("Ambiguous deterministic routes; no action dispatched."))
            return
        }
        // The legacy model-assisted WhatsApp search also forces a literal
        // name into the search-only field. It must use exactly the same slot
        // validation as the deterministic route, rather than silently typing
        // alternatives or other ambiguous phrases rejected by that route.
        val literalSearchShape = WhatsAppSearchPlanner.hasRequestShape(cleanGoal)
        val legacySearchResume = resumedCheckpoint?.let { !it.modelFree && it.goal == cleanGoal } == true
        val searchName = WhatsAppSearchPlanner.parse(cleanGoal, enabled = true, resumed = false)
            ?: if (legacySearchResume && TaskStateStore.load(context) == resumedCheckpoint) {
                // Exact current old ordinary checkpoint only. The model-assisted
                // route below still permits only opening/search-field click/type
                // with the literal name, never a call or message.
                WhatsAppSearchPlanner.parseLegacySingleLiteral(cleanGoal)
            } else null
        if (literalSearchShape && searchName == null) {
            val recovery = if (legacySearchResume) {
                if (settings.language == "en") "This saved search cannot be safely resumed. Dismiss the checkpoint, start a new task with one unambiguous name, or search manually in WhatsApp."
                else "لا يمكن استئناف هذا البحث المحفوظ بأمان. احذف المهمة المتوقفة وابدأ باسم واضح واحد، أو ابحث يدويًا في واتساب."
            } else {
                if (settings.language == "en") "Specify one exact contact name to search in WhatsApp."
                else "حدّد اسمًا واحدًا واضحًا للبحث عنه في واتساب."
            }
            onEvent(AgentTraceEvent.Failed(recovery))
            return
        }

        val requireLiveScreen = direct == null && deterministicName == null &&
            settings.executionMode != ExecutionMode.DRY_RUN && screenControlAvailable != null
        // Deterministic routes retain their own exact foreground/target checks,
        // and every real execution also requires a live service.
        val requireDeterministicConnection = (direct != null || deterministicName != null) &&
            settings.executionMode != ExecutionMode.DRY_RUN && screenControlAvailable != null
        fun screenAdmission(step: Int = 0, observation: ScreenObservation? = null): Boolean {
            if (!requireLiveScreen && !requireDeterministicConnection) return true
            if (isCancelled) {
                onEvent(if (lanHandoffAdmitted) AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = step)
                    else AgentTraceEvent.Cancelled)
                return false
            }
            val connected = runCatching { screenControlAvailable?.invoke() == true }.getOrDefault(false)
            if (connected && (!requireLiveScreen || observation == null || observation.packageName.isNotBlank())) return true
            if (!isCancelled) CrashDiagnosticStore.recordEvent("AGENT_ADMISSION",
                AgentAdmissionDiagnostics.denied(if (!connected) AgentAdmissionDiagnostics.Denial.SERVICE_DISCONNECTED
                    else AgentAdmissionDiagnostics.Denial.OBSERVATION_UNAVAILABLE))
            val en = settings.language == "en"
            val reason = if (!connected) {
                if (en) "Screen control is not connected. Enable SilentExec in Manage permissions."
                else "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات."
            } else {
                if (en) "No screen observation is available. Open the intended app and retry manually."
                else "لا تتوفر معلومات عن الشاشة. افتح التطبيق المطلوب وأعد المحاولة يدوياً."
            }
            val suffix = if (en) " No further action was dispatched. Review the phone and any saved task before retrying."
                else " لم يُنفّذ إجراء إضافي. راجع الهاتف وأي مهمة محفوظة قبل المحاولة."
            onEvent(if (lanHandoffAdmitted) AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = step)
                else if (isCancelled) AgentTraceEvent.Cancelled else AgentTraceEvent.Failed(reason + suffix, step = step))
            return false
        }
        if (!screenAdmission()) return

        // Neither deterministic route needs model preparation.
        if (direct == null && deterministicName == null && settings.inferenceSource == InferenceSource.OFFLINE &&
            runtimeEngine?.runtimeType != ModelRuntimeType.LITERT_LM) {
            phaseObserver(AgentPhase.CONTEXT_ADMISSION)
            val admitted = runCatching {
                if (runtimeEngine is LlamaCppRuntime) runtimeEngine.ensureAgentContext4K()
                else llamaEngine?.ensureAgentContext4K() ?: true
            }.getOrDefault(false)
            if (!admitted) {
                onEvent(if (isCancelled || Thread.currentThread().isInterrupted) AgentTraceEvent.Cancelled else AgentTraceEvent.Failed(
                    if (settings.language == "en") "Local Agent context could not be verified. Reduce context or close other apps."
                    else "تعذّر التحقق من سياق الوكيل المحلي. خفّض حجم السياق أو أغلق التطبيقات الأخرى."
                ))
                return
            }
        }

        var ownedCheckpoint = resumedCheckpoint
        fun finish(event: AgentTraceEvent.Finished) {
            // Stop and verified completion compete under the same lock so the
            // outcome and the persisted checkpoint cannot disagree.
            val terminalEvent = synchronized(checkpointLock) {
                if (isCancelled) {
                    if (lanHandoffAdmitted) AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = event.stepsTaken)
                    else AgentTraceEvent.Cancelled
                } else {
                    val retired = ownedCheckpoint?.let { TaskStateStore.retireIfCurrent(context, it) } ?: true
                    if (!retired && context != null) {
                        // The observed effect and durable retirement are distinct.
                        // Do not claim unqualified completion or clear a newer task.
                        val verified = event.source == AgentCompletionSource.APP_VISIBLE ||
                            event.source == AgentCompletionSource.SEARCH_ENTERED
                        val message = if (lanHandoffAdmitted) lanExecutionUncertainNotice(settings.language != "en")
                        else if (settings.language == "en") {
                            if (verified) "The requested screen state was verified, but checkpoint cleanup is uncertain. Review the task before resuming."
                            else "The task ended, but checkpoint cleanup is uncertain. Review the task before resuming."
                        } else {
                            if (verified) "تم التحقق من حالة الشاشة المطلوبة، لكن حذف نقطة الاستئناف غير مؤكد. راجع المهمة قبل استئنافها."
                            else "انتهت المهمة، لكن حذف نقطة الاستئناف غير مؤكد. راجع المهمة قبل استئنافها."
                        }
                        AgentTraceEvent.Failed(message, step = event.stepsTaken)
                    } else event
                }
            }
            onEvent(terminalEvent)
        }

        val stepHistory = mutableListOf<String>()
        val noProgress = NoProgressGuard()
        // A resumed task or unverified dispatch may have earlier effects.
        // Preserve its recovery record rather than claiming clean retirement.
        var uncertainEffects = resumedCheckpoint != null
        val pendingPlanQueue = ArrayDeque<ActionCommand>()
        var queuedPlanObservation: ScreenObservation? = null
        var queuedPlanAdmission: CompactAgentTargetAdmission? = null
        val journal = ScreenJournal()
        val workingMemory = AgentWorkingMemory(goal = cleanGoal, maxSteps = maxSteps)
        val subGoals = parseSubGoals(cleanGoal)
        var completedSubGoals = 0
        var lastScreenChanged: Boolean? = null
        var recoveryDirective: String? = null
        var consecutiveRecoveryTurns = 0
        var totalInferMs = 0L
        var inferCount = 0

        fun stopWithoutProgress(step: Int, en: String, ar: String) {
            val terminal = synchronized(checkpointLock) {
                if (isCancelled) AgentTraceEvent.Cancelled
                else {
                    val languageEn = settings.language == "en"
                    val reason = if (languageEn) en else ar
                    if (uncertainEffects) {
                        AgentTraceEvent.Failed(
                            reason + if (languageEn)
                                " An earlier action may have taken effect. Review the phone and saved task before choosing recovery; nothing was automatically replayed."
                            else " ربما نُفّذ إجراء سابق. راجع الهاتف والمهمة المحفوظة قبل اختيار الاسترداد؛ لم تُعد أي خطوة تلقائياً.",
                            step = step
                        )
                    } else {
                        val retired = ownedCheckpoint?.let { TaskStateStore.retireIfCurrent(context, it) } ?: true
                        if (retired) ownedCheckpoint = null
                        AgentTraceEvent.Failed(
                            reason + if (!retired && context != null) {
                                if (languageEn) " Checkpoint cleanup is uncertain. Review the saved task before resuming."
                                else " حذف نقطة الاستئناف غير مؤكد. راجع المهمة المحفوظة قبل الاستئناف."
                            } else {
                                if (languageEn) " Review the phone before starting a new task."
                                else " راجع الهاتف قبل بدء مهمة جديدة."
                            },
                            step = step
                        )
                    }
                }
            }
            onEvent(terminal)
        }

        fun buildHonestStopSummary(reason: String): String {
            val succeeded = stepHistory.filter { it.contains("-> ok") }
            return if (succeeded.isEmpty()) {
                "$reason No steps completed before stopping."
            } else {
                "$reason Completed before stop: ${succeeded.takeLast(3).joinToString("; ")}"
            }
        }

        // Keep launch-only and compound requests distinct.
        val whatsappOnly = Regex("""(?:[اأ]فتح|شغل|open|launch)\s+(?:ال)?(?:واتس\s*[اأ]ب|whatsapp)[.!؟]?""",
            RegexOption.IGNORE_CASE).matches(cleanGoal)
        var searchTapped = false
        for (step in 1..maxSteps) {
            if (isCancelled) {
                onEvent(AgentTraceEvent.Cancelled)
                return
            }

            if (!screenAdmission(step)) return
            // 1. Observe
            phaseObserver(AgentPhase.OBSERVING)
            val obsStartMs = System.currentTimeMillis()
            val beforeObs = observer.observe()
            if (isCancelled) {
                onEvent(AgentTraceEvent.Cancelled)
                return
            }
            if (!screenAdmission(step, beforeObs)) return
            if (direct != null && beforeObs.packageName.isBlank()) {
                CrashDiagnosticStore.recordEvent("AGENT_ADMISSION",
                    AgentAdmissionDiagnostics.denied(AgentAdmissionDiagnostics.Denial.OBSERVATION_UNAVAILABLE))
                onEvent(AgentTraceEvent.Failed(if (settings.language == "en")
                    "Cannot safely verify the active screen. Unlock the phone, leave any protected screen, and retry the app launch manually. No action was dispatched."
                    else "تعذّر التحقق من الشاشة النشطة بأمان. افتح قفل الهاتف وغادر أي شاشة محمية ثم أعد محاولة فتح التطبيق يدوياً. لم يُنفّذ أي إجراء.", step = step))
                return
            }
            val observeMs = System.currentTimeMillis() - obsStartMs
            noProgress.observe(beforeObs)
            journal.recordCurrentScreen(beforeObs.packageName, beforeObs.elements)
            if (recoveryDirective == null && journal.stuckWarning() != null) {
                recoveryDirective = journal.stuckWarning()
            }
            onEvent(
                AgentTraceEvent.Observed(
                    step = step,
                    packageName = beforeObs.packageName,
                    elementCount = beforeObs.elements.size,
                    previousScreenChanged = lastScreenChanged
                )
            )

            // 2. Plan / Reason (dequeue multi-step plan or infer with <= 2400 chars prompt)
            if (direct == null) onEvent(AgentTraceEvent.Thinking(step))
            if (isCancelled) {
                onEvent(AgentTraceEvent.Cancelled)
                return
            }
            val screenRecords = beforeObs.elements.take(TreeCompressor.MAX_AGENT_ELEMENTS)
            val preparedPrompt = when {
                deterministicName != null -> null
                beforeObs.indexedTargets != null -> PromptFormatter.prepareCompactAgentPrompt(
                    userGoal = cleanGoal,
                    foregroundPkg = beforeObs.packageName,
                    screenRecords = screenRecords.map { CompactAgentUiRecord.fromObservation(it) },
                    indexedTargets = beforeObs.indexedTargets,
                    clickableElementIds = beforeObs.clickableTargets.orEmpty(),
                    editableElementIds = beforeObs.editableTargets.orEmpty(),
                    recentHistory = stepHistory.takeLast(3),
                    guardNote = recoveryDirective,
                    jsonPrefill = true,
                    maxTotalChars = PROMPT_CHAR_CAP
                )
                // Legacy injected observations without a local indexed map.
                else -> PromptFormatter.prepareCompactAgentPrompt(
                    userGoal = cleanGoal,
                    foregroundPkg = beforeObs.packageName,
                    compactScreen = screenRecords.joinToString(" "),
                    recentHistory = stepHistory.takeLast(3),
                    guardNote = recoveryDirective,
                    jsonPrefill = true,
                    maxTotalChars = PROMPT_CHAR_CAP,
                    clickableElementIds = beforeObs.clickableTargets
                )
            }
            // Existing plain-text interfaces (including cloud/bridge) retain
            // their legacy serialized text. Local GGUF receives the typed request.
            val prompt = preparedPrompt?.render().orEmpty()

            val stepTimeoutMs = computeAdaptiveStepTimeoutMs(if (inferCount > 0) totalInferMs / inferCount else 0L)
            val inferStartMs: Long
            val rawOutput: String
            val proposed: ActionCommand
            var admittedLanDryRun: Boolean? = null
            if (direct == null && whatsappOnly && beforeObs.packageName == "com.whatsapp" && settings.executionMode != ExecutionMode.DRY_RUN) {
                finish(AgentTraceEvent.Finished("WhatsApp", step - 1, AgentCompletionSource.APP_VISIBLE))
                return
            }
            // A queued suffix was generated for one snapshot. A reused numeric ID may
            // name a different element after a transition, even if it is still clickable.
            if (pendingPlanQueue.isNotEmpty() &&
                (queuedPlanObservation?.hasSamePlanningTargets(beforeObs) != true ||
                    queuedPlanAdmission != preparedPrompt?.targetAdmission)) {
                pendingPlanQueue.clear()
                queuedPlanObservation = null
                queuedPlanAdmission = null
            }
            val deterministicAdvance = deterministicName?.let { name ->
                when (val decision = WhatsAppSearchPlanner.plan(name, deterministicPhase, beforeObs)) {
                    is WhatsAppSearchPlanner.Decision.Advance -> decision
                    is WhatsAppSearchPlanner.Decision.Stop -> {
                        onEvent(AgentTraceEvent.Failed("WhatsApp search stopped: ${decision.reason}", step = step))
                        return
                    }
                }
            }
            if (direct != null) {
                inferStartMs = System.currentTimeMillis()
                proposed = ActionCommand(ActionType.OPEN_ANDROID_APP, target = direct.packageName,
                    platform = Platform.ANDROID, confidence = 1.0)
                rawOutput = ActionJson.toJson(proposed)
            } else if (deterministicAdvance != null) {
                inferStartMs = System.currentTimeMillis()
                proposed = deterministicAdvance.action
                rawOutput = ActionJson.toJson(proposed)
            } else if (pendingPlanQueue.isNotEmpty()) {
                inferStartMs = System.currentTimeMillis()
                proposed = pendingPlanQueue.removeFirst()
                rawOutput = ActionJson.toJson(proposed)
            } else {
                val activeCtx = llamaEngine?.getActiveContextSize() ?: 4096
                CrashDiagnosticStore.recordEvent(
                    "AGENT_STEP",
                    "Step $step promptChars=${prompt.length} n_ctx=$activeCtx maxTok=$AGENT_MAX_TOKENS nodes=${beforeObs.elements.size} timeoutMs=$stepTimeoutMs"
                )
                inferStartMs = System.currentTimeMillis()
                phaseObserver(AgentPhase.INFERENCE)
                if (!screenAdmission(step)) return
                val deadline = AgentInferenceStepDeadline(stepTimeoutMs, inferenceClockNanos)
                val stepInferenceSource = settings.inferenceSource
                val lanRoute = stepInferenceSource == InferenceSource.LAN_BRIDGE && customDecider == null
                val lanDryRun = settings.executionMode == ExecutionMode.DRY_RUN
                fun reportLanStop(): Boolean {
                    if (!lanRoute) return false
                    // Once closed, a queued worker cannot claim after the caller
                    // reports whether a request may have been sent.
                    val admitted = closeLanAdmission()
                    val event = if (admitted) {
                        AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = step)
                    } else if (isCancelled || Thread.currentThread().isInterrupted) {
                        AgentTraceEvent.Cancelled
                    } else AgentTraceEvent.Failed(if (settings.language == "en")
                        "The LAN request was not admitted. No PC execution request was sent."
                        else "لم يُسمح بطلب LAN. لم يُرسل طلب تنفيذ إلى الكمبيوتر.", step = step)
                    onEvent(event)
                    return true
                }
                fun reportInferenceDeadline() {
                    if (reportLanStop()) return
                    onEvent(if (isCancelled || Thread.currentThread().isInterrupted) AgentTraceEvent.Cancelled
                    else AgentTraceEvent.Failed(
                        if (settings.language == "en")
                            "The inference time budget expired. No further action was dispatched. Review the phone before retrying."
                        else "انتهت مهلة الاستدلال. لم يُنفّذ إجراء إضافي. راجع الهاتف قبل المحاولة.",
                        step = step
                    ))
                }
                val initialTimeoutMs = deadline.remainingMillis()
                if (initialTimeoutMs <= 0L) {
                    reportInferenceDeadline()
                    return
                }
                val initialRaw = try {
                    decideNextJsonWithTimeout(inferenceWorker, prompt, deadline, preparedPrompt, stepInferenceSource, lanDryRun)
                } catch (t: Throwable) {
                    if (isCancelled || Thread.currentThread().isInterrupted || deadline.remainingMillis() <= 0L) {
                        reportInferenceDeadline()
                    } else if (!reportLanStop()) onEvent(AgentTraceEvent.Failed(t.message ?: "Inference failed", step = step))
                    return
                }
                if (isCancelled || Thread.currentThread().isInterrupted) {
                    if (!reportLanStop()) onEvent(AgentTraceEvent.Cancelled)
                    return
                }
                if (!screenAdmission(step)) return
                if (deadline.isExpired()) {
                    reportInferenceDeadline()
                    return
                }
                CrashDiagnosticStore.recordEvent("AGENT_OUTPUT", "Step $step output received")

                val firstParsed = runCatching { PromptFormatter.parsePlanOrSingleAction(initialRaw) }
                val parsed = if (firstParsed.isSuccess) {
                    rawOutput = initialRaw
                    firstParsed.getOrThrow()
                } else {
                    // A response from the execute endpoint is not a malformed
                    // planner action to repair by replaying the remote request.
                    if (reportLanStop()) return
                    // Stop may arrive while parsing a completed first result;
                    // do not start repair after cancellation.
                    if (isCancelled || Thread.currentThread().isInterrupted) {
                        onEvent(AgentTraceEvent.Cancelled)
                        return
                    }
                    // 1 in-loop JSON repair retry before failing
                    val preparedRepair = preparedPrompt?.repair()
                    val repairPrompt = preparedRepair?.render()
                        ?: "Fix malformed JSON and reply ONLY 1 valid ActionCommand JSON. $prompt"
                    if (!screenAdmission(step)) return
                    // JSON repair consumes only the original step's unspent time.
                    val repairTimeoutMs = deadline.remainingMillis()
                    if (repairTimeoutMs <= 0L) {
                        reportInferenceDeadline()
                        return
                    }
                    val repairedRaw = try {
                        decideNextJsonWithTimeout(inferenceWorker, repairPrompt, deadline, preparedRepair, stepInferenceSource, lanDryRun)
                    } catch (t: Throwable) {
                        if (isCancelled || Thread.currentThread().isInterrupted || deadline.remainingMillis() <= 0L) {
                            reportInferenceDeadline()
                        } else onEvent(
                            AgentTraceEvent.Failed(
                                message = "Invalid action JSON at Step $step: ${firstParsed.exceptionOrNull()?.message}",
                                rawOutput = initialRaw,
                                step = step
                            )
                        )
                        return
                    }
                    if (isCancelled) {
                        onEvent(AgentTraceEvent.Cancelled)
                        return
                    }
                    if (deadline.isExpired()) {
                        reportInferenceDeadline()
                        return
                    }
                    rawOutput = repairedRaw
                    try {
                        PromptFormatter.parsePlanOrSingleAction(repairedRaw)
                    } catch (t: Throwable) {
                        if (isCancelled) onEvent(AgentTraceEvent.Cancelled)
                        else onEvent(
                            AgentTraceEvent.Failed(
                                message = "Invalid action JSON at Step $step after repair retry: ${t.message}",
                                rawOutput = repairedRaw,
                                step = step
                            )
                        )
                        return
                    }
                }

                // Parsing is part of this logical inference step too. A valid
                // result must not become an admitted proposal after its deadline.
                if (isCancelled || Thread.currentThread().isInterrupted || deadline.isExpired()) {
                    reportInferenceDeadline()
                    return
                }
                if (lanRoute) {
                    val reply = (parsed as? PlanOrAction.Action)?.actionCommand
                    val text = reply?.target?.trim()
                    if (reply?.action != ActionType.REPLY || text.isNullOrEmpty() || isReplyPlaceholder(text) ||
                        settings.inferenceSource != stepInferenceSource ||
                        (settings.executionMode == ExecutionMode.DRY_RUN) != lanDryRun) {
                        reportLanStop()
                        return
                    }
                    // A valid, on-time server response keeps the existing local
                    // REPLY behavior. No new remote request may follow this one.
                    closeLanAdmission()
                    admittedLanDryRun = lanDryRun
                }
                proposed = when (parsed) {
                    is PlanOrAction.Action -> parsed.actionCommand
                    is PlanOrAction.Plan -> {
                        val steps = parsed.multiStepPlan.steps
                        if (steps.isEmpty()) {
                            onEvent(AgentTraceEvent.Failed("Empty plan at Step $step", rawOutput = rawOutput, step = step))
                            return
                        }
                        steps.drop(1).forEach { pendingPlanQueue.addLast(it) }
                        queuedPlanObservation = beforeObs.takeIf { pendingPlanQueue.isNotEmpty() }
                        queuedPlanAdmission = preparedPrompt?.targetAdmission.takeIf { pendingPlanQueue.isNotEmpty() }
                        steps.first()
                    }
                }
            }
            if (!screenAdmission(step)) return
            // Validate the proposed operation against the current screen and user intent.
            val cmd = if (direct != null || deterministicAdvance != null || (searchName == null && !whatsappOnly)) proposed else {
                pendingPlanQueue.clear()
                val inApp = beforeObs.packageName == "com.whatsapp"
                val launch = proposed.action in setOf(ActionType.OPEN_ANDROID_APP, ActionType.LAUNCH_APP) &&
                    normalizeTarget(proposed.target) in setOf("whatsapp", "com.whatsapp", "واتساب", "الواتساب", "واتس اب")
                val searchButton = beforeObs.elements.mapNotNull {
                    Regex("""(\d+):(?:Search|بحث|البحث|menuitem_search|search_button)\(btn\)""", RegexOption.IGNORE_CASE)
                        .matchEntire(it)?.groupValues?.get(1)?.toIntOrNull()
                }.singleOrNull()
                when {
                    launch && (step == 1 || inApp) ->
                        ActionCommand(ActionType.OPEN_ANDROID_APP, target = "com.whatsapp", platform = Platform.ANDROID, confidence = proposed.confidence)
                    searchName != null && inApp && !searchTapped && proposed.action == ActionType.UI_CLICK &&
                        searchButton != null && beforeObs.clickableTargets?.contains(searchButton) == true &&
                        OBSERVATION_ELEMENT_ID.matchEntire(proposed.target.orEmpty())?.groupValues?.get(1)?.toIntOrNull() == searchButton -> {
                        searchTapped = true
                        ActionCommand(ActionType.UI_CLICK, target = "#$searchButton", platform = Platform.ANDROID, confidence = proposed.confidence)
                    }
                    searchName != null && inApp && proposed.action == ActionType.UI_TYPE ->
                        ActionCommand(ActionType.UI_TYPE, target = searchName, platform = Platform.ANDROID, confidence = proposed.confidence,
                            args = kotlinx.serialization.json.JsonObject(mapOf("field" to kotlinx.serialization.json.JsonPrimitive("whatsapp:search-only"))))
                    else -> {
                        onEvent(AgentTraceEvent.Failed(if (lanHandoffAdmitted) lanExecutionUncertainNotice(settings.language != "en")
                            else "WhatsApp task stopped: suggested step does not match the requested operation.", step = step))
                        return
                    }
                }
            }
            val inferMs = System.currentTimeMillis() - inferStartMs
            if (direct == null && deterministicAdvance == null && pendingPlanQueue.isEmpty()) {
                totalInferMs += inferMs
                inferCount++
            }

            val thought = cmd.thought?.takeIf { it.isNotBlank() } ?: "Step $step: ${cmd.action.wireName}"
            onEvent(AgentTraceEvent.Reasoned(step, thought, cmd, rawJson = rawOutput))
            if (isCancelled) {
                onEvent(if (lanHandoffAdmitted) AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = step)
                    else AgentTraceEvent.Cancelled)
                return
            }

            if (!screenAdmission(step)) return
            if (admittedLanDryRun != null &&
                (settings.inferenceSource != InferenceSource.LAN_BRIDGE ||
                    (settings.executionMode == ExecutionMode.DRY_RUN) != admittedLanDryRun)) {
                onEvent(AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = step))
                return
            }
            // Done and Reply carry model claims, not proof that an action achieved its goal.
            if (cmd.action == ActionType.DONE) {
                if (isReplyPlaceholder(cmd.target)) {
                    onEvent(AgentTraceEvent.Failed("Model copied a prompt example. No result verified.", step = step))
                    return
                }
                val summary = cmd.target?.takeIf { it.isNotBlank() } ?: thought
                finish(AgentTraceEvent.Finished(summary, step, AgentCompletionSource.MODEL_REPORTED))
                return
            }
            if (cmd.action == ActionType.REPLY) {
                // Match the executor's precedence: args.text overrides target when present.
                val textArg = (cmd.args as? JsonObject)?.get("text")
                val replyText = (if (textArg == null) cmd.target
                    else (textArg as? JsonPrimitive)?.takeIf { it.isString }?.content)?.trim()
                if (replyText.isNullOrEmpty() || isReplyPlaceholder(replyText)) {
                    val reason = if (isReplyPlaceholder(replyText)) {
                        "Model copied a prompt example. No result verified."
                    } else {
                        "Model reply has no valid text. No result verified."
                    }
                    onEvent(AgentTraceEvent.Failed(reason, step = step))
                    return
                }
                val res = executeCommand(cmd)
                val legacyRes = res.toAgentActionResult()
                onEvent(AgentTraceEvent.Acted(step, cmd, legacyRes))
                when {
                    lanHandoffAdmitted && (isCancelled || res !is ActionExecutionResult.Success || !res.verified) ->
                        onEvent(AgentTraceEvent.Failed(lanExecutionUncertainNotice(settings.language != "en"), step = step))
                    isCancelled -> onEvent(AgentTraceEvent.Cancelled)
                    res is ActionExecutionResult.Success && res.verified -> {
                        // Executor success confirms delivery, not the truth of the reply.
                        // Compressed observations can contain truncated labels and resource IDs;
                        // string equality alone is not proof that the user's goal was met.
                        val source = if (admittedLanDryRun ?: (settings.executionMode == ExecutionMode.DRY_RUN)) {
                            AgentCompletionSource.SIMULATED_REPLY
                        } else {
                            AgentCompletionSource.MODEL_REPORTED
                        }
                        finish(AgentTraceEvent.Finished(replyText, step, source))
                    }
                    res is ActionExecutionResult.Success ->
                        onEvent(AgentTraceEvent.Failed("Reply could not be verified.", step = step))
                    else -> onEvent(AgentTraceEvent.Failed(legacyRes.message, step = step))
                }
                return
            }

            // Sensitive screen / password / payment take-over guard
            val takeOverReq = SensitiveScreenGuard.evaluate(
                stepIndex = step,
                cmd = cmd,
                phoneState = null,
                uiStrings = beforeObs.elements
            )
            if (takeOverReq != null) {
                pendingPlanQueue.clear()
                journal.appendDigest(step, beforeObs.packageName, cmd.action.wireName, "TAKEOVER: ${takeOverReq.reason}")
                onEvent(AgentTraceEvent.Failed("Take-over required: ${takeOverReq.reason}", step = step))
                return
            }

            if (direct != null && settings.executionMode != ExecutionMode.DRY_RUN &&
                beforeObs.packageName == direct.packageName) {
                finish(AgentTraceEvent.Finished(direct.displayName, 0, AgentCompletionSource.APP_VISIBLE))
                return
            }

            // A repeated action that was already rejected or failed to make
            // verified progress on this exact observation is not another
            // dispatch/recovery opportunity. Stop before saving or acting.
            if (direct == null && deterministicAdvance == null && noProgress.hasRejected(cmd)) {
                pendingPlanQueue.clear()
                stopWithoutProgress(step,
                    "Stopped: the same action was proposed again on an unchanged screen without verified progress. No repeat action was dispatched.",
                    "توقفت المهمة: تكرر اقتراح الإجراء نفسه على شاشة لم تتغير دون تقدم مؤكد. لم يُنفّذ الإجراء مرة أخرى.")
                return
            }

            val isNavAction = cmd.action in NAV_REPEAT_GUARD_ACTIONS
            val alreadyInsideTarget = isNavAction && packageMatchesTarget(beforeObs.packageName, cmd)

            if (direct == null && alreadyInsideTarget) {
                pendingPlanQueue.clear()
                noProgress.recordRejected(cmd)
                consecutiveRecoveryTurns++
                if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                    stopWithoutProgress(step,
                        "Stopped: already inside the requested app and no safe next action was verified.",
                        "توقفت المهمة: التطبيق المطلوب مفتوح بالفعل ولم يتم التحقق من إجراء تالٍ آمن.")
                    return
                }
                val pkgDisplay = beforeObs.packageName.ifBlank { "current app" }
                val strategy = RECOVERY_STRATEGIES[(consecutiveRecoveryTurns - 1).coerceIn(0, RECOVERY_STRATEGIES.lastIndex)]
                recoveryDirective = "Already inside $pkgDisplay. $strategy"
                stepHistory.add("Step $step: BLOCKED repeat ${cmd.action.wireName}(${cmd.target ?: ""}) inside $pkgDisplay")
                lastScreenChanged = false
                continue
            }

            // A model suggestion (including one inside a batch) is not permission
            // to send the user to the launcher or close our own task.
            val proposedActions = listOf(cmd.action) +
                cmd.effectiveBatchActions().orEmpty().map { it.action }
            val homeWithoutRequest = ActionType.UI_HOME in proposedActions &&
                (cmd.action != ActionType.UI_HOME || !EXPLICIT_HOME_GOAL.matches(cleanGoal))
            val backWouldLeaveHost = ActionType.UI_BACK in proposedActions &&
                beforeObs.packageName == (context?.packageName ?: "com.silentexec.android") &&
                (cmd.action != ActionType.UI_BACK || !EXPLICIT_BACK_GOAL.matches(cleanGoal))
            val navigationDuringRecovery = recoveryDirective != null &&
                proposedActions.any { it == ActionType.UI_BACK || it == ActionType.UI_HOME }
            if (navigationDuringRecovery || homeWithoutRequest || backWouldLeaveHost) {
                pendingPlanQueue.clear()
                consecutiveRecoveryTurns++
                val reason = when {
                    homeWithoutRequest -> "The user did not explicitly request the home screen."
                    backWouldLeaveHost -> "Back from SilentExec could exit the task."
                    navigationDuringRecovery -> "Back or Home was proposed during recovery."
                    else -> "Unsafe recovery proposal."
                }
                noProgress.recordRejected(cmd)
                stepHistory.add("Step $step: blocked unsafe recovery proposal")
                if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                    stopWithoutProgress(step,
                        "Stopped after bounded recovery without a safe next action.",
                        "توقفت المهمة بعد محاولات استرداد محدودة دون إجراء تالٍ آمن.")
                    return
                }
                recoveryDirective = "$reason Use a fresh semantic target or stop; do not use Back or Home."
                continue
            }

            // Numeric IDs are local to the exact observation used for planning.
            // UI_TYPE.target is the text, not the field ID. Validate the same
            // explicit field/id argument that the Android executor will use.
            fun indexedValue(command: ActionCommand): String? = when (command.action) {
                ActionType.UI_CLICK -> command.target
                ActionType.UI_TYPE -> (command.args as? JsonObject)?.let { args ->
                    (args["field"] as? JsonPrimitive)?.contentOrNull
                        ?: (args["id"] as? JsonPrimitive)?.contentOrNull
                }
                else -> null
            }
            fun numericTarget(command: ActionCommand) =
                indexedValue(command)?.trim()?.let { OBSERVATION_ELEMENT_ID.matchEntire(it) }
            val indexedTarget = numericTarget(cmd)
            val modelOrigin = direct == null && deterministicAdvance == null
            // A model batch cannot ground numeric children across screen changes:
            // this executor lacks per-child observation/replanning. Explicit executor
            // batch callers retain their own contract; only model proposals stop here.
            if (modelOrigin && cmd.action == ActionType.BATCH_ACTIONS &&
                cmd.effectiveBatchActions().orEmpty().any { numericTarget(it) != null }) {
                pendingPlanQueue.clear()
                stopWithoutProgress(step,
                    "A model batch cannot use numeric UI IDs without fresh per-action observation. No batch was dispatched.",
                    "لا يمكن تنفيذ دفعة من النموذج بمعرّفات الشاشة دون قراءة جديدة لكل إجراء. لم تُنفّذ الدفعة.")
                return
            }
            // Invalid IDs/roles are already known from the planning observation.
            // Reject before writing a new checkpoint: an explicit Resume of an
            // ambiguous earlier action must keep its original recovery record
            // if no new dispatch is even admissible.
            if (indexedTarget != null) {
                val id = indexedTarget.groupValues[1].toIntOrNull()
                val offered = preparedPrompt?.targetAdmission.takeIf { modelOrigin }
                val isNotOffered = id != null && offered?.visibleIds?.contains(id) == false
                val isUnknownId = id == null || beforeObs.indexedTargets?.contains(id) == false || isNotOffered
                val isReadOnlyTarget = id != null && cmd.action == ActionType.UI_CLICK &&
                    (beforeObs.clickableTargets?.contains(id) == false || offered?.clickableIds?.contains(id) == false)
                val isNonEditableTarget = id != null && cmd.action == ActionType.UI_TYPE &&
                    (beforeObs.editableTargets?.contains(id) == false || offered?.editableIds?.contains(id) == false)
                if (isUnknownId || isReadOnlyTarget || isNonEditableTarget) {
                    val fresh = observer.observe()
                    if (!screenAdmission(step, fresh)) return
                    if (isCancelled) {
                        onEvent(AgentTraceEvent.Cancelled)
                        return
                    }
                    if (deterministicAdvance != null) {
                        onEvent(AgentTraceEvent.Failed("Search target changed before dispatch; no stale action executed.", step = step))
                        return
                    }
                    val screenChanged = !fresh.hasSamePlanningTargets(beforeObs)
                    pendingPlanQueue.clear()
                    consecutiveRecoveryTurns++
                    lastScreenChanged = screenChanged
                    if (!screenChanged) noProgress.recordRejected(cmd)
                    val reason = when {
                        screenChanged -> "The screen changed before dispatch."
                        isNotOffered -> "That element ID was not offered in the model prompt."
                        isUnknownId -> "That element ID is not in the current observation."
                        isNonEditableTarget -> "That ID is not an editable field."
                        else -> "That ID is not a clickable element. Read visible text without tapping it."
                    }
                    recoveryDirective = "$reason Choose a fresh target from the latest UI."
                    stepHistory.add("Step $step: discarded invalid UI target before dispatch")
                    if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                        stopWithoutProgress(step,
                            "No current UI target could be safely used; no invalid action was dispatched.",
                            "تعذر استخدام هدف حالي آمن؛ لم يُنفّذ إجراء غير صالح.")
                        return
                    }
                    continue
                }
            }

            if (!screenAdmission(step)) return
            // 3. Safety Confirmation
            phaseObserver(AgentPhase.APPROVAL)
            val approval = if (isCancelled) StepApproval.DENIED else confirmIfSensitive(step, cmd, onEvent)
            if (approval == StepApproval.DENIED || isCancelled) {
                onEvent(AgentTraceEvent.Cancelled)
                return
            }

            if (!screenAdmission(step)) return
            val checkpointSaved = context?.let { ctx ->
                workingMemory.scratchpad["last_step"] = "Step $step: ${cmd.action.wireName}(${cmd.target ?: ""})"
                synchronized(checkpointLock) {
                    if (isCancelled) return@synchronized false
                    val checkpoint = PersistedTaskState(
                        goal = cleanGoal,
                        workingMemory = workingMemory,
                        stepHistory = stepHistory.toList(),
                        checkpointId = java.util.UUID.randomUUID().toString(),
                        modelFree = direct != null || deterministicName != null
                    )
                    TaskStateStore.save(ctx, checkpoint).also { saved ->
                        if (saved) ownedCheckpoint = checkpoint
                    }
                }
            } ?: true
            if (!checkpointSaved) {
                val message = if (settings.language == "en")
                    "Could not durably save the task checkpoint. No further action was dispatched. Review previous effects before retrying."
                else "تعذّر حفظ نقطة الاستئناف بأمان. لم يُنفّذ إجراء إضافي. راجع الخطوات السابقة قبل المحاولة."
                onEvent(if (isCancelled) AgentTraceEvent.Cancelled else AgentTraceEvent.Failed(message, step = step))
                return
            }

            // After the durable checkpoint, re-read numeric planning targets
            // immediately before dispatch; do not admit a stale ID.
            if (indexedTarget != null) {
                val dispatchObs = observer.observe()
                if (!screenAdmission(step, dispatchObs)) return
                if (isCancelled) {
                    onEvent(AgentTraceEvent.Cancelled)
                    return
                }
                if (!dispatchObs.hasSamePlanningTargets(beforeObs)) {
                    if (deterministicAdvance != null) {
                        onEvent(AgentTraceEvent.Failed("Search target changed before dispatch; no stale action executed.", step = step))
                        return
                    }
                    pendingPlanQueue.clear()
                    consecutiveRecoveryTurns++
                    lastScreenChanged = true
                    recoveryDirective = "The screen changed before dispatch. Choose a fresh target from the latest UI."
                    stepHistory.add("Step $step: discarded stale UI target before dispatch")
                    if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                        stopWithoutProgress(step,
                            "No current UI target could be safely used; no invalid action was dispatched.",
                            "تعذر استخدام هدف حالي آمن؛ لم يُنفّذ إجراء غير صالح.")
                        return
                    }
                    continue
                }
            }

            // Revalidate the foreground identity before deterministic launch.
            if (direct != null || (deterministicAdvance != null && cmd.action == ActionType.OPEN_ANDROID_APP)) {
                val fresh = observer.observe()
                if (isCancelled) {
                    onEvent(AgentTraceEvent.Cancelled)
                    return
                }
                if (fresh.packageName.isBlank() || fresh.packageName != beforeObs.packageName ||
                    fresh.signatureHash != beforeObs.signatureHash ||
                    !fresh.hasSamePlanningTargets(beforeObs) ||
                    SensitiveScreenGuard.evaluate(step, cmd, null, uiStrings = fresh.elements) != null) {
                    onEvent(AgentTraceEvent.Failed("Foreground changed before deterministic launch dispatch.", step = step))
                    return
                }
            }

            if (!screenAdmission(step)) return
            // 4. Act
            phaseObserver(AgentPhase.DISPATCH)
            val actStartMs = System.currentTimeMillis()
            val execResult = executeCommand(cmd, approval)
            if (settings.executionMode != ExecutionMode.DRY_RUN && (
                    execResult is ActionExecutionResult.ExecutionFailed ||
                        execResult is ActionExecutionResult.VerificationFailed ||
                        (execResult is ActionExecutionResult.Success && !execResult.verified) ||
                        (cmd.action == ActionType.BATCH_ACTIONS && execResult !is ActionExecutionResult.Success))) {
                uncertainEffects = true
            }
            val actMs = System.currentTimeMillis() - actStartMs
            phaseObserver(AgentPhase.VERIFYING)
            onEvent(AgentTraceEvent.Acted(step, cmd, execResult.toAgentActionResult()))
            if (isCancelled) {
                onEvent(AgentTraceEvent.Cancelled)
                return
            }

            if (direct != null) {
                if (settings.executionMode == ExecutionMode.DRY_RUN &&
                    execResult is ActionExecutionResult.Success) {
                    finish(AgentTraceEvent.Finished(direct.displayName, step, AgentCompletionSource.LAUNCH_PREVIEW))
                } else if (execResult is ActionExecutionResult.Success && execResult.verified &&
                    settings.executionMode != ExecutionMode.DRY_RUN &&
                    !execResult.detail.startsWith("DRY_RUN") &&
                    awaitFastLaunchForeground(direct.packageName)) {
                    finish(AgentTraceEvent.Finished(direct.displayName, step, AgentCompletionSource.APP_VISIBLE))
                } else if (isCancelled) {
                    onEvent(AgentTraceEvent.Cancelled)
                } else {
                    onEvent(AgentTraceEvent.Failed("${direct.displayName} foreground not independently verified. " +
                        execResult.toAgentActionResult().message, step = step))
                }
                return
            }
            if (deterministicAdvance != null && deterministicName != null) {
                if (execResult !is ActionExecutionResult.Success || !execResult.verified) {
                    val reason = if (cmd.action == ActionType.OPEN_ANDROID_APP) {
                        "WhatsApp search could not open the exact application: " + execResult.toAgentActionResult().message
                    } else "WhatsApp search action could not be verified."
                    onEvent(AgentTraceEvent.Failed(reason, step = step))
                    return
                }
                if (settings.executionMode == ExecutionMode.DRY_RUN || execResult.detail.startsWith("DRY_RUN")) {
                    finish(AgentTraceEvent.Finished("WhatsApp search preview", step, AgentCompletionSource.LAUNCH_PREVIEW))
                    return
                }
                val nextPhase = deterministicAdvance.nextPhase
                if (nextPhase == null) {
                    // The indexed executor verifies the exact node text; a fresh
                    // observation must still identify the same search-only field.
                    val after = observer.observe()
                    if (isCancelled) {
                        onEvent(AgentTraceEvent.Cancelled)
                        return
                    }
                    if (!WhatsAppSearchPlanner.queryObserved(deterministicName, cmd, beforeObs, after)) {
                        onEvent(AgentTraceEvent.Failed("Search input or window could not be verified.", step = step))
                        return
                    }
                    finish(AgentTraceEvent.Finished(deterministicName, step, AgentCompletionSource.SEARCH_ENTERED))
                    return
                }
                deterministicPhase = nextPhase
                stepHistory.add("Step $step: verified search route ${cmd.action.wireName} -> ok")
                if (settleDelayMs > 0L) IdleWaiter.awaitSettled(
                    maxWaitMs = settleDelayMs.coerceAtMost(IdleWaiter.DEFAULT_MAX_WAIT_MS), isCancelled = { isCancelled })
                continue
            }

            if (searchName != null) {
                if (settings.executionMode == ExecutionMode.DRY_RUN ||
                    (execResult is ActionExecutionResult.Success && execResult.detail.startsWith("DRY_RUN"))) {
                    finish(AgentTraceEvent.Finished("WhatsApp · $searchName", step, AgentCompletionSource.LAUNCH_PREVIEW))
                    return
                }
                if (execResult !is ActionExecutionResult.Success || !execResult.verified) {
                    onEvent(AgentTraceEvent.Failed("WhatsApp search stopped: " + execResult.toAgentActionResult().message, step = step))
                    return
                }
                if (cmd.action == ActionType.UI_TYPE) {
                    if (observer.observe().packageName != "com.whatsapp") {
                        onEvent(AgentTraceEvent.Failed("Search screen changed", step = step))
                        return
                    }
                    finish(AgentTraceEvent.Finished(searchName, step, AgentCompletionSource.SEARCH_ENTERED))
                    return
                }
                if (settleDelayMs > 0L) IdleWaiter.awaitSettled(
                    maxWaitMs = settleDelayMs.coerceAtMost(IdleWaiter.DEFAULT_MAX_WAIT_MS), isCancelled = { isCancelled })
                continue
            }
            if (whatsappOnly) {
                if (execResult is ActionExecutionResult.Success && execResult.detail.startsWith("DRY_RUN")) {
                    finish(AgentTraceEvent.Finished("WhatsApp", step, AgentCompletionSource.LAUNCH_PREVIEW))
                } else if (execResult is ActionExecutionResult.Success && execResult.verified &&
                    settings.executionMode != ExecutionMode.DRY_RUN && observer.observe().packageName == "com.whatsapp") {
                    finish(AgentTraceEvent.Finished("WhatsApp", step, AgentCompletionSource.APP_VISIBLE))
                } else {
                    onEvent(AgentTraceEvent.Failed("WhatsApp foreground not verified. " + execResult.toAgentActionResult().message, step = step))
                    return
                }
                return
            }

            // 5. Verify & Recover (do NOT advance plan step on failure)
            val verifyStartMs = System.currentTimeMillis()
            when (execResult) {
                is ActionExecutionResult.Blocked -> {
                    PerformanceMetrics.recordAgentStep(step, observeMs, inferMs, actMs, System.currentTimeMillis() - verifyStartMs)
                    onEvent(AgentTraceEvent.Failed(execResult.reason, step = step))
                    return
                }
                is ActionExecutionResult.NotImplemented -> {
                    pendingPlanQueue.clear()
                    PerformanceMetrics.recordAgentStep(step, observeMs, inferMs, actMs, System.currentTimeMillis() - verifyStartMs)
                    val structuredFailure =
                        "Previous action ${cmd.action.wireName}(${cmd.target ?: ""}) is NOT IMPLEMENTED: ${execResult.reason}. " +
                            "Choose a supported Android action."
                    stepHistory.add("Step $step: ${cmd.action.wireName} -> NOT_IMPLEMENTED: ${execResult.reason}")
                    noProgress.recordRejected(cmd)
                    lastScreenChanged = false
                    recoveryDirective = structuredFailure
                    consecutiveRecoveryTurns++
                    if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                        stopWithoutProgress(step,
                            "Stopped after unsupported actions without verified progress.",
                            "توقفت المهمة بعد إجراءات غير مدعومة دون تقدم مؤكد.")
                        return
                    }
                    continue
                }
                is ActionExecutionResult.TargetNotFound,
                is ActionExecutionResult.ExecutionFailed,
                is ActionExecutionResult.VerificationFailed -> {
                    pendingPlanQueue.clear()
                    PerformanceMetrics.recordAgentStep(step, observeMs, inferMs, actMs, System.currentTimeMillis() - verifyStartMs)
                    val failureTag = when (execResult) {
                        is ActionExecutionResult.TargetNotFound -> "TargetNotFound"
                        is ActionExecutionResult.ExecutionFailed -> "ExecutionFailed (${execResult.reason})"
                        is ActionExecutionResult.VerificationFailed -> "VerificationFailed (${execResult.reason})"
                        else -> "Failed"
                    }
                    val targetDesc = cmd.target?.takeIf { it.isNotBlank() } ?: "target"
                    consecutiveRecoveryTurns++
                    val strategy = RECOVERY_STRATEGIES[(consecutiveRecoveryTurns - 1).coerceIn(0, RECOVERY_STRATEGIES.lastIndex)]
                    val structuredFailure =
                        "Previous action ${cmd.action.wireName}($targetDesc) FAILED: $failureTag. $strategy"
                    stepHistory.add("Step $step: ${cmd.action.wireName}($targetDesc) -> FAILED: $failureTag")
                    noProgress.recordRejected(cmd)
                    lastScreenChanged = false
                    recoveryDirective = structuredFailure
                    if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                        stopWithoutProgress(step,
                            "Stopped after bounded recovery without verified progress.",
                            "توقفت المهمة بعد محاولات استرداد محدودة دون تقدم مؤكد.")
                        return
                    }
                    continue
                }
                is ActionExecutionResult.Success -> {
                    // Event-driven screen settling
                    if (settleDelayMs > 0L && cmd.action in UI_TRANSITION_ACTIONS) {
                        IdleWaiter.awaitSettled(
                            maxWaitMs = settleDelayMs.coerceAtMost(IdleWaiter.DEFAULT_MAX_WAIT_MS),
                            isCancelled = { isCancelled }
                        )
                        if (isCancelled) {
                            onEvent(AgentTraceEvent.Cancelled)
                            return
                        }
                    }

                    val afterObs = observer.observe()
                    if (!screenAdmission(step, afterObs)) return
                    val verifyMs = System.currentTimeMillis() - verifyStartMs
                    PerformanceMetrics.recordAgentStep(step, observeMs, inferMs, actMs, verifyMs)
                    val changed = if (cmd.action in NON_UI_CONTENT_ACTIONS) {
                        true
                    } else {
                        execResult.verified || afterObs.signatureHash != beforeObs.signatureHash
                    }
                    lastScreenChanged = changed
                    if (changed) {
                        noProgress.clearAfterProgress()
                        recoveryDirective = null
                        consecutiveRecoveryTurns = 0
                        if (completedSubGoals < subGoals.size) {
                            completedSubGoals++
                            onEvent(AgentTraceEvent.PlanStepUpdated(completedSubGoals, subGoals.size))
                        }
                    } else {
                        noProgress.recordRejected(cmd)
                        pendingPlanQueue.clear()
                        consecutiveRecoveryTurns++
                        val strategy = RECOVERY_STRATEGIES[(consecutiveRecoveryTurns - 1).coerceIn(0, RECOVERY_STRATEGIES.lastIndex)]
                        recoveryDirective =
                            "Previous action ${cmd.action.wireName}(${cmd.target ?: ""}) produced no screen change. $strategy"
                        if (consecutiveRecoveryTurns >= MAX_RECOVERY_RETRIES) {
                            stopWithoutProgress(step,
                                "Stopped: the screen remained unchanged during bounded recovery.",
                                "توقفت المهمة: ظلت الشاشة دون تغيير أثناء محاولات الاسترداد المحدودة.")
                            return
                        }
                    }

                    val detailSuffix = if (cmd.action in NON_UI_CONTENT_ACTIONS && execResult.detail.isNotBlank()) {
                        " | output: ${execResult.detail.take(1500)}"
                    } else {
                        ""
                    }
                    val observedOutcome = if (changed) "ok" else "UNVERIFIED"
                    stepHistory.add(
                        "Step $step: ${cmd.action.wireName}(${cmd.target ?: ""}) -> $observedOutcome (screenChanged=$changed)$detailSuffix"
                    )
                }
            }
        }

        if (isCancelled) {
            onEvent(AgentTraceEvent.Cancelled)
        } else {
            onEvent(AgentTraceEvent.Failed(
                buildHonestStopSummary("Step limit ($maxSteps) reached without verified completion."),
                step = maxSteps
            ))
        }
    }

    private fun isReplyPlaceholder(text: String?): Boolean =
        text?.trim().equals("value read from the UI", ignoreCase = true)

    // Reuse the same visible-target comparison for queued and immediately dispatched actions.
    private fun ScreenObservation.hasSamePlanningTargets(other: ScreenObservation): Boolean =
        packageName == other.packageName && elements == other.elements &&
            indexedTargets == other.indexedTargets && clickableTargets == other.clickableTargets &&
            planningWindow == other.planningWindow && editableTargets == other.editableTargets &&
            exactSearchFieldText == other.exactSearchFieldText

    private fun executeCommand(
        cmd: ActionCommand,
        approval: StepApproval = StepApproval.NOT_REQUIRED
    ): ActionExecutionResult {
        if (isCancelled) return ActionExecutionResult.Blocked("Task cancelled")
        val mode = settings.executionMode
        val decision = SafetyGate.evaluate(cmd)
        if (decision is SafetyDecision.Block) return ActionExecutionResult.Blocked(decision.reason)
        val explicitlyApproved = approval == StepApproval.APPROVED && mode != ExecutionMode.DRY_RUN
        if (mode != ExecutionMode.DRY_RUN && !explicitlyApproved &&
            (decision is SafetyDecision.RequireConfirm || hasSensitiveUiTarget(cmd))) {
            return ActionExecutionResult.Blocked("Explicit confirmation required")
        }
        approvalAwarePerformer?.let { return it(cmd, mode, explicitlyApproved) }
        verifiedPerformer?.let { return it(cmd, mode) }
        val legacy = performer?.perform(cmd, mode)
            ?: return ActionExecutionResult.ExecutionFailed("No action performer configured")
        return if (legacy.success) {
            ActionExecutionResult.Success(legacy.message, verified = true)
        } else {
            val msg = legacy.message
            when {
                msg.startsWith("TargetNotFound:", ignoreCase = true) ->
                    ActionExecutionResult.TargetNotFound(msg.substringAfter(":").trim())
                msg.startsWith("VerificationFailed:", ignoreCase = true) ->
                    ActionExecutionResult.VerificationFailed(msg.substringAfter(":").trim())
                msg.startsWith("Blocked:", ignoreCase = true) ->
                    ActionExecutionResult.Blocked(msg.substringAfter(":").trim())
                else -> ActionExecutionResult.ExecutionFailed(msg)
            }
        }
    }

    private fun ActionExecutionResult.toAgentActionResult(): AgentActionResult = when (this) {
        is ActionExecutionResult.Success -> AgentActionResult(true, detail)
        is ActionExecutionResult.TargetNotFound -> AgentActionResult(false, "TargetNotFound: $target")
        is ActionExecutionResult.ExecutionFailed -> AgentActionResult(false, reason)
        is ActionExecutionResult.VerificationFailed -> AgentActionResult(false, "VerificationFailed: $reason")
        is ActionExecutionResult.Blocked -> AgentActionResult(false, "Blocked: $reason")
        is ActionExecutionResult.NotImplemented -> AgentActionResult(false, "NotImplemented: $reason")
    }

    private fun hasSensitiveUiTarget(cmd: ActionCommand): Boolean =
        isSensitiveUiTarget(cmd) || (cmd.action == ActionType.BATCH_ACTIONS &&
            cmd.effectiveBatchActions().orEmpty().any(::isSensitiveUiTarget))

    private fun confirmIfSensitive(
        step: Int,
        cmd: ActionCommand,
        onEvent: (AgentTraceEvent) -> Unit
    ): StepApproval {
        val gateDecision = SafetyGate.evaluate(cmd)
        val sensitiveReason = when {
            gateDecision is SafetyDecision.Block -> {
                onEvent(AgentTraceEvent.Failed(gateDecision.reason))
                return StepApproval.DENIED
            }
            gateDecision is SafetyDecision.RequireConfirm -> gateDecision.reason
            hasSensitiveUiTarget(cmd) -> "Confirm sensitive action: ${cmd.action.wireName}"
            else -> null
        } ?: return StepApproval.NOT_REQUIRED

        if (settings.executionMode == ExecutionMode.DRY_RUN) {
            return StepApproval.NOT_REQUIRED
        }

        val latch = CountDownLatch(1)
        val decision = AtomicReference<Boolean?>(null)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        onEvent(
            AgentTraceEvent.ConfirmRequired(
                step = step,
                command = cmd,
                reason = sensitiveReason,
                respond = { approved ->
                    if (decision.compareAndSet(null, approved)) latch.countDown()
                }
            )
        )
        return try {
            while (!isCancelled && decision.get() == null && System.nanoTime() < deadline) {
                latch.await(100, TimeUnit.MILLISECONDS)
            }
            if (!isCancelled && System.nanoTime() < deadline && decision.get() == true) {
                StepApproval.APPROVED
            } else {
                StepApproval.DENIED
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            StepApproval.DENIED
        }

    }
    private fun decideNextJsonWithTimeout(
        inferenceWorker: ExecutorService,
        prompt: String,
        deadline: AgentInferenceStepDeadline,
        preparedPrompt: PreparedCompactAgentPrompt?,
        stepInferenceSource: InferenceSource,
        lanDryRun: Boolean
    ): String {
        // Recheck immediately before submission: prompt construction, parsing
        // and caller scheduling all consume the one shared logical deadline.
        if (isCancelled || Thread.currentThread().isInterrupted) throw CancellationException("Agent cancelled")
        if (deadline.remainingMillis() <= 0L) throw IllegalStateException("Inference step deadline reached")
        if (isCancelled || Thread.currentThread().isInterrupted) throw CancellationException("Agent cancelled")
        customDecider?.let { return it(prompt) }
        val stepAborted = AtomicBoolean(false)
        val requestCancelled = {
            isCancelled || stepAborted.get() || Thread.currentThread().isInterrupted || deadline.isExpired()
        }
        val future = inferenceWorker.submit<String> {
            // Queue delay and internal native retry admission use the same absolute
            // deadline, independently of when the outer waiter notices timeout.
            if (requestCancelled()) throw CancellationException("Inference request no longer admitted")
            decideNextJson(prompt, requestCancelled, preparedPrompt, stepInferenceSource, lanDryRun)
        }
        var waitMs = 0L
        return try {
            // Submission itself can consume time. Never grant a new full wait.
            awaitInferenceRemaining(deadline) { remaining ->
                waitMs = remaining
                future.get(remaining, TimeUnit.MILLISECONDS)
            }
        } catch (_: TimeoutException) {
            stepAborted.set(true)
            cancelInference()
            future.cancel(false)
            throw IllegalStateException("Step timed out after ${waitMs / 1000}s")
        } catch (interrupted: InterruptedException) {
            stepAborted.set(true)
            cancelInference()
            future.cancel(false)
            Thread.currentThread().interrupt()
            throw interrupted
        }
    }

    private fun decideNextJson(
        prompt: String,
        requestCancelled: () -> Boolean,
        preparedPrompt: PreparedCompactAgentPrompt?,
        stepInferenceSource: InferenceSource,
        lanDryRun: Boolean
    ): String {
        fun routeChanged() = settings.inferenceSource != stepInferenceSource ||
            (stepInferenceSource == InferenceSource.LAN_BRIDGE &&
                (settings.executionMode == ExecutionMode.DRY_RUN) != lanDryRun)
        fun requireRequestActive() {
            if (requestCancelled()) throw CancellationException("Inference request no longer admitted")
            if (routeChanged()) throw CancellationException("Inference route changed")
        }
        requireRequestActive()
        customDecider?.let { return it(prompt) }

        // Use the immutable route captured by the caller for this entire step,
        // including repair. A changed setting must never redirect a request.
        if (stepInferenceSource == InferenceSource.OPENAI_COMPAT) {
            val client = cloudApiClient ?: CloudApiClient(
                baseUrl = settings.openAiApiBase,
                model = settings.openAiApiModel,
                apiKey = settings.openAiApiKey
            )
            requireRequestActive()
            return client.generateCompletion(
                systemPrompt = PromptFormatter.DEFAULT_SYSTEM_PROMPT,
                userPrompt = prompt,
                useToolCalling = true,
                isCancelled = requestCancelled
            ).getOrThrow()
        }

        if (stepInferenceSource == InferenceSource.LAN_BRIDGE) {
            val client = bridgeClient ?: LanBridgeClient()
            requireRequestActive()
            if (!claimLanAdmission { requestCancelled() || routeChanged() })
                throw CancellationException("LAN request not admitted")
            requireRequestActive()
            val res = lanExecuteOverride?.invoke(prompt, lanDryRun) ?: client.executeRemote(
                host = settings.bridgeHost,
                port = settings.bridgePort,
                token = settings.bridgeToken,
                prompt = prompt,
                dryRun = lanDryRun
            )
            return ActionJson.toJson(
                ActionCommand(
                    action = ActionType.REPLY,
                    target = res.getOrThrow(),
                    platform = Platform.ANDROID,
                    confidence = 1.0
                )
            )
        }

        if (runtimeEngine != null && runtimeEngine.isLoaded()) {
            requireRequestActive()
            if (runtimeEngine is LlamaCppRuntime) {
                return runtimeEngine.generatePreparedActionJsonCancellable(
                    prepared = checkNotNull(preparedPrompt) { "Missing local Agent prompt" },
                    grammarText = "",
                    maxTokens = AGENT_MAX_TOKENS,
                    isCancelled = requestCancelled
                ).getOrThrow()
            }
            return runtimeEngine.generateActionJson(
                systemPrompt = PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT,
                userPrompt = prompt,
                grammarText = "",
                maxTokens = AGENT_MAX_TOKENS
            ).getOrThrow()
        }

        val engine = inferenceEngine ?: llamaEngine
            ?: throw IllegalStateException("Local GGUF engine not initialized")
        requireRequestActive()
        if (engine is OnDeviceLlamaEngine) {
            return engine.inferPlanOrActionJsonCancellable(
                userQuery = checkNotNull(preparedPrompt) { "Missing local Agent prompt" }.render(),
                grammarText = "",
                maxTokens = AGENT_MAX_TOKENS,
                isCancelled = requestCancelled
            ).getOrThrow()
        }
        if (engine is CactusInferenceEngine) {
            val cmd = engine.inferActionCommandCancellable(prompt, "", AGENT_MAX_TOKENS, requestCancelled).getOrThrow()
            return ActionJson.toJson(cmd)
        }
        val cmd = engine.inferActionCommand(
            userQuery = prompt,
            grammarText = "",
            maxTokens = AGENT_MAX_TOKENS
        ).getOrThrow()
        return ActionJson.toJson(cmd)
    }

    companion object {
        const val AGENT_MAX_TOKENS = 320
        const val PROMPT_CHAR_CAP = 2400
        const val MAX_RECOVERY_RETRIES = 4
        const val DEFAULT_STEP_TIMEOUT_MS = 90_000L
        const val MAX_STEP_TIMEOUT_MS = 120_000L

        fun computeAdaptiveStepTimeoutMs(measuredAvgInferMs: Long): Long {
            val doubled = (measuredAvgInferMs.coerceAtLeast(0L)) * 2L
            return maxOf(DEFAULT_STEP_TIMEOUT_MS, doubled).coerceAtMost(MAX_STEP_TIMEOUT_MS)
        }

        private val EXPLICIT_HOME_GOAL = Regex(
            """(?:(?:go|return)(?: back)? (?:to )?(?:the )?home(?: screen)?|(?:press|tap) (?:the )?home button|(?:ارجع|عد|اذهب|انتقل) (?:إلى |الى )?(?:الشاشة الرئيسية|الصفحة الرئيسية)|اضغط (?:على )?زر (?:الرئيسية|الصفحة الرئيسية))[.!؟]?""",
            RegexOption.IGNORE_CASE
        )
        private val EXPLICIT_BACK_GOAL = Regex(
            """(?:go back|(?:press|tap) (?:the )?back button|ارجع|ارجع للخلف|عد للخلف|اضغط (?:على )?زر الرجوع)[.!؟]?""",
            RegexOption.IGNORE_CASE
        )

        private val RECOVERY_STRATEGIES = listOf(
            "Recovery 1 (ACTION_CLICK): Pick an exact clickable node [id] from UI.",
            "Recovery 2: Recheck the latest UI for a visible, semantically equivalent target.",
            "Recovery 3: If no safe target is visible, stop or ask the user to continue.",
            "Recovery 4: Do not use Back, Home, shell, or privileged fallbacks to recover."
        )

        private val OBSERVATION_ELEMENT_ID = Regex("""^\[?#?([0-9]+)]?$""")

        private val UI_TRANSITION_ACTIONS = setOf(
            ActionType.UI_CLICK,
            ActionType.UI_TYPE,
            ActionType.UI_SCROLL,
            ActionType.OPEN_ANDROID_APP,
            ActionType.OPEN_URL,
            ActionType.UI_BACK,
            ActionType.UI_HOME
        )

        private val NAV_REPEAT_GUARD_ACTIONS = setOf(
            ActionType.OPEN_URL,
            ActionType.OPEN_ANDROID_APP,
            ActionType.LAUNCH_APP
        )

        private val NON_UI_CONTENT_ACTIONS = setOf(
            ActionType.READ_FILE,
            ActionType.WEB_FETCH,
            ActionType.MEMORY_SAVE,
            ActionType.COPY_TO_CLIPBOARD
        )

        private val APP_PACKAGE_HINTS = mapOf(
            "youtube" to "youtube",
            "يوتيوب" to "youtube",
            "whatsapp" to "whatsapp",
            "واتساب" to "whatsapp",
            "chrome" to "chrome",
            "كروم" to "chrome",
            "telegram" to "telegram",
            "تليجرام" to "telegram",
            "instagram" to "instagram",
            "انستقرام" to "instagram",
            "settings" to "settings",
            "الاعدادات" to "settings",
            "الإعدادات" to "settings"
        )

        fun normalizeTarget(target: String?): String =
            target?.trim()?.lowercase()?.replace(Regex("\\s+"), " ") ?: ""

        fun packageMatchesTarget(currentPackage: String, cmd: ActionCommand): Boolean {
            if (currentPackage.isBlank()) return false
            val pkgLower = currentPackage.lowercase()
            val target = normalizeTarget(cmd.target)
            if (target.isEmpty()) return false
            if (pkgLower == target) return true
            for ((keyword, pkgHint) in APP_PACKAGE_HINTS) {
                if (target.contains(keyword) && pkgLower.contains(pkgHint)) {
                    return true
                }
            }
            if (cmd.action == ActionType.OPEN_URL && (pkgLower.contains("chrome") || pkgLower.contains("browser"))) {
                return true
            }
            return target.length >= 4 && pkgLower.contains(target)
        }

        fun parseSubGoals(goal: String): List<String> {
            val parts = goal
                .split(Regex("(?:\\s+(?:ثم|بعدين|بعدها|and|then)\\s+|\\s+و\\s+|[,،])", RegexOption.IGNORE_CASE))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            return if (parts.isEmpty()) listOf(goal.trim()) else parts.take(6)
        }

        private val SENSITIVE_KEYWORDS = listOf(
            "delete", "remove", "erase", "send", "pay", "purchase", "checkout", "transfer",
            "حذف", "مسح", "إرسال", "ارسال", "دفع", "شراء", "تحويل"
        )

        fun isSensitiveUiTarget(cmd: ActionCommand): Boolean {
            if (cmd.action == ActionType.DELETE_FILE) return true
            if (cmd.action != ActionType.UI_CLICK) return false
            val target = cmd.target?.lowercase().orEmpty()
            return SENSITIVE_KEYWORDS.any { target.contains(it) }
        }

        fun defaultObserver(): ScreenObserver = ScreenObserver {
            fun report(observation: ScreenObservation, noService: Boolean = false, fallback: Boolean = false): ScreenObservation {
                // Classify only the returned data. The generic resolver may
                // exclude its own UI or use an inactive fallback; no missing
                // result can establish which cause occurred.
                val result = AgentAdmissionDiagnostics.genericObservation(
                    noService = noService,
                    hasIdentity = observation.packageName.isNotBlank(),
                    hasElements = observation.elements.isNotEmpty(),
                    indexed = !fallback && observation.planningWindow != null &&
                        !observation.indexedTargets.isNullOrEmpty()
                )
                AgentAdmissionDiagnostics.recordObserved(AgentAdmissionDiagnostics.Observer.GENERIC, result) {
                    CrashDiagnosticStore.recordEvent("AGENT_OBSERVATION", it)
                }
                return observation
            }
            val svc = SilentExecAccessibilityService.get()
            if (svc == null) {
                report(ScreenObservation(packageName = "", elements = emptyList(), indexedTargets = emptySet()), noService = true)
            } else {
                var planningWindow = svc.extractCompressedPlanningWindowForAdmission(
                    AgentAdmissionDiagnostics.GenericPlanningPhase.INITIAL
                )
                var pkg = planningWindow?.packageName.orEmpty()
                var compressed = planningWindow?.elements.orEmpty()
                if (pkg.isBlank() || compressed.isEmpty()) {
                    val polled = svc.awaitNonSelfWindowWithNodesForAdmission(
                        selfPkg = svc.applicationContext.packageName,
                        timeoutMs = 2000L,
                        intervalMs = 200L
                    )
                    planningWindow = svc.extractCompressedPlanningWindowForAdmission(
                        AgentAdmissionDiagnostics.GenericPlanningPhase.AFTER_POLL
                    )
                    pkg = planningWindow?.packageName ?: polled.first
                    compressed = planningWindow?.elements.orEmpty()
                    if (compressed.isEmpty() && polled.first == pkg && polled.second.isNotEmpty()) {
                        val compact = TreeCompressor.compressForAgent(
                            nodes = polled.second.mapIndexed { idx, el ->
                                UiNodeSnapshot(
                                    id = idx + 1,
                                    className = el.className,
                                    text = el.text,
                                    contentDescription = el.contentDescription,
                                    resourceId = el.resourceId,
                                    left = el.bounds.left,
                                    top = el.bounds.top,
                                    right = el.bounds.right,
                                    bottom = el.bounds.bottom,
                                    isVisible = true,
                                    isClickable = el.isClickable,
                                    isEditable = el.isEditable,
                                    isScrollable = el.isScrollable
                                )
                            },
                            goal = ""
                        )
                        return@ScreenObserver report(ScreenObservation(
                            packageName = pkg,
                            elements = compact.nodeMap.values.map { it.formatUltraCompact() },
                            // These fallback IDs are not backed by the live compressed executor map.
                            indexedTargets = emptySet()
                        ), fallback = true)
                    }
                }
                val compact = TreeCompressor.compressElementsForAgent(compressed)
                report(ScreenObservation(
                    packageName = pkg,
                    elements = compact.nodeMap.values.map { it.formatUltraCompact() },
                    indexedTargets = compact.nodeMap.keys,
                    clickableTargets = compact.nodeMap.filterValues { it.isClickable }.keys,
                    planningWindow = planningWindow,
                    editableTargets = compact.nodeMap.filterValues { it.isEditable }.keys
                ))
            }
        }
    }
}
