package com.silentexec.android.exec

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.Platform
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deliberately has NO issuer yet. A separately reviewed Activity-owned
 * confirmation must show the exact app AND bounded action; existing
 * ConfirmedExplicitAppLaunch / LocalLauncherConfirmation cannot mint this.
 * Nothing here parses a user string, accepts model consent or changes settings.
 */
internal class ConfirmedStrictSingleAction private constructor(
    val reviewed: LocalLauncherReviewStamp,
    val launchGoal: String,
    val actionGoal: String,
    val launchDriver: AndroidExplicitAppLaunchDriver,
    val readHost: () -> ScreenObservation,
    // Pure, monotonic, Activity/session/runtime-owned; it must remain valid
    // across leaving host focus after the approved launch, not task replacement.
    val consentCurrent: () -> Boolean
) {
    private val used = AtomicBoolean(false)
    internal fun consumeOnce() = used.compareAndSet(false, true)
    override fun toString() = "ConfirmedStrictSingleAction(redacted)"
}

/**
 * The typed model proposal is intentionally unissued until a reviewed actual
 * compact prompt + exact parser exists. No manually selected/canned ID or
 * fabricated prompt-admission object enters the production route today.
 */
internal class StrictSingleClickProposal private constructor(
    val plan: StrictSingleClickTransaction.Plan,
    val offeredByActualPrompt: CompactAgentTargetAdmission,
    val id: Int
) {
    private val used = AtomicBoolean(false)
    internal fun consumeOnce() = used.compareAndSet(false, true)
    override fun toString() = "StrictSingleClickProposal(redacted)"
}

/**
 * Pure order gate used by the actual transaction below. The lock must be the
 * originating AgentOrchestrator's checkpointLock, not a second task lock.
 * Neither this gate nor its terminal value grants authority or proves effect.
 */
internal class StrictSingleClickOrder(private val ownerLock: Any) {
    enum class Finish { CLEAN_NO_DISPATCH, LAUNCH_ONLY, ONE_ACTION_VERIFIED, REVIEW_ONLY, CLEANUP_UNCERTAIN }
    enum class Stage { NEW, SAVED, LAUNCH_CLAIMED, LAUNCH_VISIBLE, PLANNING, ACTION_CLAIMED, TERMINAL }
    class Terminal internal constructor(val finish: Finish)
    private var stage = Stage.NEW
    private var stopWon = false
    private var terminal: Terminal? = null

    private fun held() = check(Thread.holdsLock(ownerLock))

    fun advanceUnderLock(expected: Stage, next: Stage): Boolean {
        held()
        if (stopWon || terminal != null || stage != expected) return false
        val legal = when (expected) {
            Stage.NEW -> next == Stage.SAVED
            Stage.SAVED -> next == Stage.LAUNCH_CLAIMED
            Stage.LAUNCH_CLAIMED -> next == Stage.LAUNCH_VISIBLE
            Stage.LAUNCH_VISIBLE -> next == Stage.PLANNING
            Stage.PLANNING -> next == Stage.ACTION_CLAIMED
            Stage.ACTION_CLAIMED, Stage.TERMINAL -> false
        }
        if (!legal) return false
        stage = next
        return true
    }

    fun stageUnderLock(): Stage { held(); return stage }

    fun stopOrReadUnderLock(): Terminal? {
        held()
        if (terminal == null) stopWon = true
        return terminal
    }

    fun stoppedUnderLock(): Boolean { held(); return stopWon }

    /**
     * The real caller retires only an exact owned marker, after consuming
     * the real driver proof when selected action was claimed. Never call
     * this pure state gate to manufacture a checked transition.
     */
    fun commitUnderLock(finish: Finish): Terminal {
        held()
        terminal?.let { return it }
        val allowed = when (finish) {
            Finish.CLEAN_NO_DISPATCH -> stage == Stage.NEW || stage == Stage.SAVED
            Finish.LAUNCH_ONLY -> stage == Stage.LAUNCH_VISIBLE || stage == Stage.PLANNING
            Finish.ONE_ACTION_VERIFIED -> stage == Stage.ACTION_CLAIMED && !stopWon
            Finish.REVIEW_ONLY, Finish.CLEANUP_UNCERTAIN -> true
        }
        check(allowed)
        stage = Stage.TERMINAL
        return Terminal(finish).also { terminal = it }
    }
}

/**
 * Actual engine-owned storage, launch and single-click settlement boundary.
 * No model or UI route calls it yet. The engine supplies its EXISTING lock.
 * The only permitted effect is exact reviewed launch followed by at most one
 * model-offered checkable click. No fallback, generic loop, coordinates,
 * retries, or goal-complete event. The UI must finish only after this
 * transaction returns a typed partial/review terminal.
 */
internal class StrictSingleClickTransaction(
    private val context: Context,
    private val ownerLock: Any,
    private val scope: ConfirmedStrictSingleAction,
    private val engineStopped: () -> Boolean,
    private val settingsCurrent: () -> Boolean,
    private val serviceConnected: () -> Boolean
) {
    private val order = StrictSingleClickOrder(ownerLock)
    private val marker = strictGenericReviewCheckpoint()
    private val launched = AtomicBoolean(false)
    private val planUsed = AtomicBoolean(false)
    private val actionUsed = AtomicBoolean(false)
    private var saved = false
    private var activePlan: Plan? = null
    private var begun: StrictGenericActionGate.AttemptReceipt? = null
    @Volatile private var invalid = false

    /** Never cache/persist the raw node inventory or pass it to a model. */
    internal class Plan internal constructor(
        internal val service: SilentExecAccessibilityService,
        internal val frame: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
    ) {
        val planningWindow get() = frame.planningWindow
        override fun toString() = "StrictSingleClickPlan(redacted)"
    }

    private fun scopeCurrent(): Boolean = !invalid && runCatching {
        !engineStopped() && settingsCurrent() && scope.consentCurrent()
    }.getOrDefault(false)

    private fun stopped(): Boolean = Thread.currentThread().isInterrupted || !scopeCurrent()
    private fun connected(): Boolean = runCatching { serviceConnected() }.getOrDefault(false)

    private fun retireAndFinishUnderLock(finish: StrictSingleClickOrder.Finish): StrictSingleClickOrder.Terminal {
        check(Thread.holdsLock(ownerLock))
        val outcome = if (saved && !TaskStateStore.retireIfCurrent(context, marker))
            StrictSingleClickOrder.Finish.CLEANUP_UNCERTAIN else finish
        activePlan = null
        invalid = true
        return order.commitUnderLock(outcome)
    }

    private fun reviewUnderLock(): StrictSingleClickOrder.Terminal {
        check(Thread.holdsLock(ownerLock))
        activePlan = null
        invalid = true
        return order.commitUnderLock(StrictSingleClickOrder.Finish.REVIEW_ONLY)
    }

    /**
     * Stop and partial completion share the actual engine lock. Never retire
     * uncertain storage on the UI Stop callback. The worker may subsequently
     * retire a clean exact marker; after possible action the marker survives.
     */
    fun stopOrReadUnderLock(): StrictSingleClickOrder.Terminal? {
        check(Thread.holdsLock(ownerLock))
        val terminal = order.stopOrReadUnderLock()
        if (terminal == null) invalid = true
        return terminal
    }

    private fun ensureSavedUnderLock(): Boolean {
        check(Thread.holdsLock(ownerLock))
        if (!scopeCurrent() || order.stoppedUnderLock()) return false
        if (TaskStateStore.saveIfEmpty(context, marker) != EmptyTaskSaveResult.SAVED) return false
        saved = true
        return order.advanceUnderLock(StrictSingleClickOrder.Stage.NEW, StrictSingleClickOrder.Stage.SAVED)
    }

    /** True only for a nonterminal verified app launch in this transaction. */
    fun launch(): Boolean {
        check(!Thread.holdsLock(ownerLock))
        if (!launched.compareAndSet(false, true) || !scope.consumeOnce()) return false
        val identity = scope.reviewed.identity
        val host = context.packageName
        val command = ActionCommand(ActionType.OPEN_ANDROID_APP, target = identity.packageName,
            platform = Platform.ANDROID, confidence = 1.0)
        fun policy() = SafetyGate.evaluate(command) !is SafetyDecision.Block
        fun safeHost(): ScreenObservation? = runCatching {
            val observed = scope.readHost()
            val windowId = observed.signatureHash.removePrefix("$host|").toIntOrNull()
            observed.takeIf {
                it.packageName == host && it.signatureHash.startsWith("$host|") &&
                    windowId != null && windowId >= 0 && it.elements.isEmpty() &&
                    it.planningWindow == null && it.indexedTargets == null &&
                    SensitiveScreenGuard.evaluate(1, command, null, uiStrings = it.elements) == null
            }
        }.getOrNull()
        if (!scope.reviewed.valid() || scope.actionGoal.isBlank() ||
            !explicitLaunchGoalEligible(scope.launchGoal, identity, host) ||
            stopped() || !connected() || !policy()) {
            synchronized(ownerLock) { order.commitUnderLock(StrictSingleClickOrder.Finish.CLEAN_NO_DISPATCH) }
            return false
        }
        val before = safeHost()
        if (before == null || stopped()) {
            synchronized(ownerLock) { order.commitUnderLock(StrictSingleClickOrder.Finish.CLEAN_NO_DISPATCH) }
            return false
        }
        if (!synchronized(ownerLock) { ensureSavedUnderLock() }) {
            // A failed/uncertain durable save can leave recovery state; do not
            // claim ordinary cancellation or overwrite another checkpoint.
            synchronized(ownerLock) { reviewUnderLock() }
            return false
        }
        val outcome = ExplicitAppLaunchDispatch(identity, host).run(
            scope.launchDriver,
            claimAdmission = { selected ->
                // Android and strict host checks run OUTSIDE the engine lock.
                val fresh = if (!stopped()) safeHost() else null
                val service = connected()
                val eligible = fresh != null && fresh.packageName == before.packageName &&
                    fresh.signatureHash == before.signatureHash && policy()
                synchronized(ownerLock) {
                    if (!eligible || !service || selected != identity || stopped() ||
                        order.stageUnderLock() != StrictSingleClickOrder.Stage.SAVED ||
                        order.stoppedUnderLock()) return@synchronized false
                    var claimed = false
                    val current = TaskStateStore.claimIfCurrent(context, marker) {
                        claimed = order.advanceUnderLock(StrictSingleClickOrder.Stage.SAVED,
                            StrictSingleClickOrder.Stage.LAUNCH_CLAIMED)
                    }
                    current && claimed
                }
            }, cancelled = ::stopped)
        return synchronized(ownerLock) {
            val stage = order.stageUnderLock()
            if (outcome == ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE && !stopped() &&
                order.advanceUnderLock(StrictSingleClickOrder.Stage.LAUNCH_CLAIMED,
                    StrictSingleClickOrder.Stage.LAUNCH_VISIBLE)) {
                // Keep the SAME protected marker and live engine; no Finished.
                true
            } else {
                val clean = stage == StrictSingleClickOrder.Stage.SAVED && outcome in setOf(
                    ExplicitAppLaunchDispatch.Outcome.NOT_ELIGIBLE,
                    ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
                    ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH)
                if (clean) retireAndFinishUnderLock(StrictSingleClickOrder.Finish.CLEAN_NO_DISPATCH)
                else reviewUnderLock()
                false
            }
        }
    }

    /**
     * Obtain two genuine strict active frames after the nonterminal launch.
     * No generic observer/cache/legacy fallback. Model serialization may
     * receive the frozen planning window only, never raw Android handles.
     */
    fun acquirePlan(): Plan? {
        check(!Thread.holdsLock(ownerLock))
        if (!planUsed.compareAndSet(false, true)) return null
        if (!synchronized(ownerLock) {
                !stopped() && order.advanceUnderLock(StrictSingleClickOrder.Stage.LAUNCH_VISIBLE,
                    StrictSingleClickOrder.Stage.PLANNING)
            }) return null
        val service = SilentExecAccessibilityService.get() ?: return null
        fun read(): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? = runCatching {
            service.observeStrictGenericDetailed(scope.actionGoal, StrictGenericObservationBudget(externalCheck = {
                check(!stopped() && SilentExecAccessibilityService.get() === service)
            })) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
        }.getOrNull()
        val first = read() ?: return null
        val fresh = read() ?: return null
        val w = fresh.planningWindow
        if (first === fresh || first.planningWindow != w ||
            w.packageName != scope.reviewed.identity.packageName || w.windowId < 0 ||
            w.orientation !in 1..2 || w.elements.isEmpty() || stopped()) return null
        val plan = Plan(service, fresh)
        return synchronized(ownerLock) {
            // Scope may change while Binder read is in flight. Storage claim
            // is read-only here and does not authorize the model/app action.
            if (stopped() || order.stageUnderLock() != StrictSingleClickOrder.Stage.PLANNING ||
                !TaskStateStore.claimIfCurrent(context, marker) {}) null
            else plan.also { activePlan = it }
        }
    }

    /**
     * One real candidate selected from the actual prompt. No type, scroll,
     * markers, semantic guesses or generic fallback. Caller MUST invoke
     * finishWithoutAction for abstention / no plan / no proposal.
     */
    fun execute(proposal: StrictSingleClickProposal): StrictSingleClickOrder.Terminal {
        check(!Thread.holdsLock(ownerLock))
        val plan = proposal.plan
        val actionAllowed = synchronized(ownerLock) {
            val firstUse = actionUsed.compareAndSet(false, true)
            firstUse && proposal.consumeOnce() && activePlan === plan &&
                order.stageUnderLock() == StrictSingleClickOrder.Stage.PLANNING && !stopped()
        }
        if (!actionAllowed) return finishWithoutAction()
        // Independent package-install and service identity check; the real
        // driver will reprove active window, full raw source and action flag.
        if (SilentExecAccessibilityService.get() !== plan.service ||
            !runCatching { scope.launchDriver.stillEligible(scope.reviewed.identity) }.getOrDefault(false))
            return finishWithoutAction()
        val ticket = StrictGenericActionGate.bind(
            StrictGenericPlanningResult.Ready(plan.planningWindow),
            proposal.offeredByActualPrompt,
            StrictGenericActionGate.Request(StrictGenericActionGate.Kind.CLICK,
                StrictGenericActionGate.Target.Id(proposal.id))
        ) ?: return finishWithoutAction()
        if (!ticket.nodeKey.isCheckable || ticket.planned.packageName != scope.reviewed.identity.packageName)
            return finishWithoutAction()
        val command = ActionCommand(ActionType.UI_CLICK, target = proposal.id.toString(),
            platform = Platform.ANDROID, confidence = 1.0)
        if (SafetyGate.evaluate(command) != SafetyDecision.AllowSilent) return finishWithoutAction()
        val driver = StrictGenericAndroidDirectDriver.create(plan.service, ticket, plan.frame, scope.actionGoal)
            ?: return finishWithoutAction()
        val attempt = StrictGenericDirectAttempt(ticket, driver, ownerLock)
        val result = attempt.run(cancelled = ::stopped, fence = StrictGenericDirectAttempt.AdmissionFence { commit ->
            // currentService is an in-process weak-reference read. No Binder
            // or model operation under this lock or the store's monitor.
            synchronized(ownerLock) {
                if (stopped() || activePlan !== plan || begun != null ||
                    order.stageUnderLock() != StrictSingleClickOrder.Stage.PLANNING ||
                    SilentExecAccessibilityService.get() !== plan.service) return@synchronized null
                var issued: StrictGenericActionGate.AttemptReceipt? = null
                val current = TaskStateStore.claimIfCurrent(context, marker) {
                    val receipt = commit(StrictGenericDirectAttempt.AdmissionState(
                        serviceConnected = true, policyAndApprovalCurrent = !stopped(),
                        checkpointCurrent = true, cancelled = stopped()))
                    if (receipt != null) {
                        // Record the actual receipt and possible effect before
                        // either lock unlocks, even if a later check fails.
                        begun = receipt
                        if (order.advanceUnderLock(StrictSingleClickOrder.Stage.PLANNING,
                                StrictSingleClickOrder.Stage.ACTION_CLAIMED)) issued = receipt
                        else invalid = true
                    }
                }
                issued.takeIf { current }
            }
        })
        return synchronized(ownerLock) {
            val receipt = begun
            val proof = if (receipt != null && result is StrictGenericDirectAttempt.Result.Admitted)
                driver.consumeVerifiedSingleClickUnderLock(attempt, receipt, result, ownerLock)
            else false
            if (receipt != null) {
                // Only the genuine driver's one-use checked-state proof may
                // retire. A forged Effect/Result, Stop, stale scope, foreign
                // marker or cleanup failure cannot produce verified terminal.
                if (proof && !stopped() && activePlan === plan &&
                    order.stageUnderLock() == StrictSingleClickOrder.Stage.ACTION_CLAIMED &&
                    !order.stoppedUnderLock())
                    retireAndFinishUnderLock(StrictSingleClickOrder.Finish.ONE_ACTION_VERIFIED)
                else reviewUnderLock()
            } else if (result === StrictGenericDirectAttempt.Result.NoDispatch)
                finishWithoutActionUnderLock()
            else reviewUnderLock()
        }
    }

    fun finishWithoutAction(): StrictSingleClickOrder.Terminal {
        check(!Thread.holdsLock(ownerLock))
        return synchronized(ownerLock) { finishWithoutActionUnderLock() }
    }

    private fun finishWithoutActionUnderLock(): StrictSingleClickOrder.Terminal {
        check(Thread.holdsLock(ownerLock))
        val stage = order.stageUnderLock()
        return when {
            begun != null -> reviewUnderLock()
            stage == StrictSingleClickOrder.Stage.LAUNCH_VISIBLE || stage == StrictSingleClickOrder.Stage.PLANNING ->
                retireAndFinishUnderLock(StrictSingleClickOrder.Finish.LAUNCH_ONLY)
            else -> reviewUnderLock()
        }
    }
}
