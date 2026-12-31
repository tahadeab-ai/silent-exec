package com.silentexec.android.exec

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.StrictClickCheckpointLease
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
    // A distinct reviewed action artifact, bound to exact current owner,
    // runtime, session, draft, revision, stamp and bounded click scope.
    private val consent: StrictActionConsentFence
) {
    internal fun bindUnderLock(lock: Any, runtime: Any): Boolean =
        reviewed == consent.origin.stamp && launchGoal == consent.origin.launchGoal &&
            actionGoal == consent.origin.actionGoal &&
            consent.bindUnderLock(lock, runtime)
    internal fun consumeOnceUnderLock(lock: Any) = consent.consumeUnderLock(lock)
    internal fun consentCurrent() = consent.current()
    internal fun revokeUnderLock(lock: Any) = consent.revokeUnderLock(lock)
    override fun toString() = "ConfirmedStrictSingleAction(redacted)"

    companion object {
        /** MainActivity's separately approved action, not a launch-only receipt. */
        internal fun fromMainActivityActionApproval(
            approval: StrictMainActionDialogApproval,
            host: android.app.Activity,
            current: () -> StrictActionReviewScope?,
            driver: AndroidExplicitAppLaunchDriver,
            readHost: () -> ScreenObservation
        ): ConfirmedStrictSingleAction? {
            val origin = approval.consume(host, current) ?: return null
            return ConfirmedStrictSingleAction(origin.stamp, origin.launchGoal, origin.actionGoal,
                driver, readHost, StrictActionConsentFence(origin, current))
        }

        /** Only the opt-in debug fixture's actual focused approval button. */
        internal fun fromFocusedFixtureApproval(
            host: android.app.Activity,
            clicked: android.view.View,
            origin: StrictActionReviewScope,
            current: () -> StrictActionReviewScope?,
            driver: AndroidExplicitAppLaunchDriver,
            readHost: () -> ScreenObservation
        ): ConfirmedStrictSingleAction? {
            if (host.javaClass.name != StrictClickFixtureProfile.HOST_ACTIVITY ||
                !StrictClickFixtureProfile.allowedStamp(host, origin.stamp) ||
                origin.owner !== host || origin.actionGoal != StrictClickFixtureProfile.ACTION_GOAL ||
                host.isDestroyed || host.isFinishing || !host.hasWindowFocus() ||
                clicked !== host.findViewById<android.view.View>(android.R.id.button1) ||
                !clicked.isShown || !clicked.isEnabled || !clicked.hasWindowFocus() ||
                !origin.valid() || current()?.matches(origin) != true) return null
            return ConfirmedStrictSingleAction(origin.stamp, origin.launchGoal, origin.actionGoal,
                driver, readHost, StrictActionConsentFence(origin, current))
        }
    }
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

    companion object {
        /** Parse only the actual frozen prompt's one model output. */
        internal fun fromFixtureModelOutput(prompt: StrictClickFixturePrompt, raw: String): StrictSingleClickProposal? =
            prompt.parseOnce(raw)?.let { StrictSingleClickProposal(prompt.plan, prompt.offered, it) }
    }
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
    private val workerThread = Thread.currentThread()
    private var lease: StrictClickCheckpointLease? = null
    private var released = false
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
    internal fun modelCancelled(): Boolean = stopped()
    private fun connected(): Boolean = runCatching { serviceConnected() }.getOrDefault(false)

    private fun retireAndFinishUnderLock(finish: StrictSingleClickOrder.Finish): StrictSingleClickOrder.Terminal {
        check(Thread.holdsLock(ownerLock))
        val owned = lease
        val outcome = if (owned != null && !TaskStateStore.retireStrictClickCheckpoint(owned))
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
        if (terminal == null) {
            invalid = true
            scope.revokeUnderLock(ownerLock)
        }
        return terminal
    }

    /**
     * Ordinary host focus/pause can be the expected handoff only AFTER
     * actual launch admission. A new intent, scope mutation or destruction
     * always uses stopOrReadUnderLock instead.
     */
    internal fun hostFocusLostUnderLock(): Boolean {
        check(Thread.holdsLock(ownerLock))
        return when (order.stageUnderLock()) {
            StrictSingleClickOrder.Stage.NEW, StrictSingleClickOrder.Stage.SAVED -> {
                stopOrReadUnderLock()
                false
            }
            else -> true
        }
    }

    private fun ensureSavedUnderLock(): Boolean {
        check(Thread.holdsLock(ownerLock))
        if (!scopeCurrent() || order.stoppedUnderLock() || released || lease != null) return false
        lease = TaskStateStore.beginStrictClickCheckpoint(context, marker) ?: return false
        return order.advanceUnderLock(StrictSingleClickOrder.Stage.NEW, StrictSingleClickOrder.Stage.SAVED)
    }

    /** A stage remains synchronous on the single originating worker thread. */
    private fun workerStage() {
        check(Thread.currentThread() === workerThread && !Thread.holdsLock(ownerLock))
        check(!released)
    }

    private fun claimStoreUnderLock(claim: () -> Unit): Boolean {
        check(Thread.holdsLock(ownerLock))
        val owned = lease ?: return false
        return TaskStateStore.claimStrictClickCheckpoint(owned, claim)
    }

    /**
     * Future actual worker finally, after native inference has really drained.
     * A terminal result is not drain: do not let a UI Stop or callback call
     * this early. The exact worker thread and originating engine referent
     * must match. Release is ephemeral only; review-only marker survives.
     */
    internal fun releaseAfterWorkerDrain(): Boolean {
        check(Thread.currentThread() === workerThread && !Thread.holdsLock(ownerLock))
        return synchronized(ownerLock) {
            if (released) return@synchronized false
            if (order.stageUnderLock() != StrictSingleClickOrder.Stage.TERMINAL) reviewUnderLock()
            val owned = lease
            if (owned != null && !TaskStateStore.releaseStrictClickCheckpointAfterDrain(owned))
                return@synchronized false
            scope.revokeUnderLock(ownerLock)
            released = true
            lease = null
            true
        }
    }

    /** True only for a nonterminal verified app launch in this transaction. */
    fun launch(): Boolean {
        workerStage()
        if (!launched.compareAndSet(false, true) ||
            !synchronized(ownerLock) { scope.consumeOnceUnderLock(ownerLock) }) return false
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
                    val current = claimStoreUnderLock {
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
        workerStage()
        if (!planUsed.compareAndSet(false, true)) return null
        if (!synchronized(ownerLock) {
                !stopped() && order.advanceUnderLock(StrictSingleClickOrder.Stage.LAUNCH_VISIBLE,
                    StrictSingleClickOrder.Stage.PLANNING)
            }) return null
        val service = SilentExecAccessibilityService.get() ?: return null
        fun read(): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? = runCatching {
            service.observeStrictGenericDetailed("", StrictGenericObservationBudget(externalCheck = {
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
                !claimStoreUnderLock {}) null
            else plan.also { activePlan = it }
        }
    }

    /**
     * One real candidate selected from the actual prompt. No type, scroll,
     * markers, semantic guesses or generic fallback. Caller MUST invoke
     * finishWithoutAction for abstention / no plan / no proposal.
     */
    fun execute(proposal: StrictSingleClickProposal): StrictSingleClickOrder.Terminal {
        workerStage()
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
        val driver = StrictGenericAndroidDirectDriver.create(plan.service, ticket, plan.frame, "")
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
                val current = claimStoreUnderLock {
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
        workerStage()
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
