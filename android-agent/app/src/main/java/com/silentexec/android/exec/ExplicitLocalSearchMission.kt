package com.silentexec.android.exec

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.Platform
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.nlp.CompactAgentUiRecord
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.LocalSearchEntryConfirmation
import com.silentexec.android.ui.LocalLauncherConfirmationScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Detached production sequence. Only the current Activity's actual consumed
 * search-specific consent result may be supplied. Not wired into any default
 * Agent route. No model invocation, generic action selection, network, Enter,
 * submit, result navigation, retry or fallback.
 *
 * The owning Agent must hold this exact object and use its Stop/publication
 * boundary with the SAME existing engine lock. [currentStartScope] is the
 * exact current pre-admission owner/draft/session/revision snapshot; only it
 * uses launch-dialog eligibility (idle, empty slot, host resumed/focused).
 * Owner calls [admitStart] synchronously before publishing the owned mission
 * and expected composer clear under this same lock, then runs [run] on the
 * worker. Never reuse an earlier idle snapshot after entering running state.
 * [ownerCurrent] is a DIFFERENT pure, monotone ongoing admission fence bound
 * to the consumed owner/session/revision/config/service and exact active
 * engine, allowing only the expected composer clear, its own occupied
 * checkpoint and approved host-to-app transfer. All unrelated owner/Stop
 * mutations must latch under this same engine lock before changing ownership,
 * including final retirement/publication. Never use the initial dialog's
 * eligibility or global strict-review gate on the mission's OWN marker.
 * No predicate may perform Binder/IO or call back into the UI.
 */
internal class ExplicitLocalSearchMission(
    context: Context,
    private val reviewed: LocalSearchEntryConfirmation.ReviewedEntry,
    private val engineLock: Any,
    private val currentStartScope: () -> LocalLauncherConfirmationScope?,
    private val ownerCurrent: () -> Boolean,
    private val hostOwnedAndFocused: () -> Boolean,
    externallyStopped: () -> Boolean,
    private val stageObserver: ((Diagnostic) -> Unit)? = null
) {
    /** Optional local fixture evidence only. Every field is a fixed enum;
     * never expose text, target IDs, package, signer, receipt or UI content.
     * No default observer, logging, work or waits are added.
     */
    enum class DiagnosticStage {
        RESERVE, LAUNCH_RESULT, LAUNCH_CUSTODY, CLICK_STAMP, CLICK_READ, CLICK_MARKER,
        CLICK_BINDING, CLICK_POLICY, CLICK_TARGET_ADMISSION, CLICK_TICKET, CLICK_FACTORY,
        CLICK_FENCE_POLICY, CLICK_FENCE_STAMP, CLICK_FENCE_CURRENT, CLICK_FENCE_CLAIM,
        CLICK_ATTEMPT, CLICK_DRIVER, CLICK_REPLAN, CLICK_CUSTODY, CLICK_CONTINUATION,
        TYPE_STAMP, TYPE_READ, TYPE_FIELD, TYPE_POLICY, TYPE_TARGET_ADMISSION,
        TYPE_TICKET, TYPE_FACTORY, TYPE_FENCE_POLICY, TYPE_FENCE_STAMP, TYPE_FENCE_CURRENT,
        TYPE_FENCE_CLAIM, TYPE_ATTEMPT, TYPE_DRIVER, TYPE_CUSTODY, STAGE_EXCEPTION, FINISH
    }

    enum class DiagnosticState {
        OK, DENIED, STOPPED, UNAVAILABLE, ZERO, ONE, MULTIPLE, NO_DISPATCH, ALREADY_INVOKED, ADMITTED, EVIDENCE, RETRY_ELIGIBLE, RETRY_INELIGIBLE, RETRY_CONTINUITY_DENIED
    }

    data class Diagnostic(
        val stage: DiagnosticStage,
        val state: DiagnosticState,
        val denial: StrictGenericPlanningResult.Denial? = null,
        val observationStage: StrictGenericPlanningResult.FailureStage? = null,
        val launchOutcome: ExplicitAppLaunchDispatch.Outcome? = null,
        val directEffect: StrictGenericActionGate.Effect? = null,
        val custodyOutcome: LocalSearchEntryCustody.Outcome? = null,
        val directDiagnostic: StrictGenericDirectDiagnostic? = null
    )

    private fun report(stage: DiagnosticStage, state: DiagnosticState,
                       denial: StrictGenericPlanningResult.Denial? = null,
                       observationStage: StrictGenericPlanningResult.FailureStage? = null,
                       launchOutcome: ExplicitAppLaunchDispatch.Outcome? = null,
                       directEffect: StrictGenericActionGate.Effect? = null,
                       custodyOutcome: LocalSearchEntryCustody.Outcome? = null) {
        val observer = stageObserver ?: return
        runCatching { observer(Diagnostic(stage, state, denial, observationStage, launchOutcome, directEffect, custodyOutcome)) }
    }

    private fun directObserver(stage: DiagnosticStage): ((StrictGenericDirectDiagnostic) -> Unit)? {
        val observer = stageObserver ?: return null
        return { event -> runCatching { observer(Diagnostic(stage, DiagnosticState.EVIDENCE, directDiagnostic = event)) } }
    }

    private fun attemptObserver(stage: DiagnosticStage): ((StrictGenericDirectAttempt.Diagnostic) -> Unit)? {
        val observer = directObserver(stage) ?: return null
        return { event ->
            observer(when (event) {
                StrictGenericDirectAttempt.Diagnostic.ALREADY_INVOKED -> StrictGenericDirectDiagnostic.RUNNER_ALREADY_INVOKED
                StrictGenericDirectAttempt.Diagnostic.STOPPED_BEFORE_PREPARE -> StrictGenericDirectDiagnostic.RUNNER_STOPPED_BEFORE_PREPARE
                StrictGenericDirectAttempt.Diagnostic.PAYLOAD_DENIED -> StrictGenericDirectDiagnostic.RUNNER_PAYLOAD_DENIED
                StrictGenericDirectAttempt.Diagnostic.UNSUPPORTED_KIND -> StrictGenericDirectDiagnostic.RUNNER_UNSUPPORTED_KIND
                StrictGenericDirectAttempt.Diagnostic.PREPARE_DENIED -> StrictGenericDirectDiagnostic.RUNNER_PREPARE_DENIED
                StrictGenericDirectAttempt.Diagnostic.PREPARE_EXCEPTION -> StrictGenericDirectDiagnostic.RUNNER_PREPARE_EXCEPTION
                StrictGenericDirectAttempt.Diagnostic.STOPPED_AFTER_PREPARE -> StrictGenericDirectDiagnostic.RUNNER_STOPPED_AFTER_PREPARE
                StrictGenericDirectAttempt.Diagnostic.KEY_DENIED -> StrictGenericDirectDiagnostic.RUNNER_KEY_DENIED
                StrictGenericDirectAttempt.Diagnostic.CAPABILITY_DENIED -> StrictGenericDirectDiagnostic.RUNNER_CAPABILITY_DENIED
                StrictGenericDirectAttempt.Diagnostic.FENCE_NO_RECEIPT -> StrictGenericDirectDiagnostic.RUNNER_FENCE_NO_RECEIPT
            })
        }
    }

    private fun reportAttempt(stage: DiagnosticStage, result: StrictGenericDirectAttempt.Result) {
        when (result) {
            StrictGenericDirectAttempt.Result.NoDispatch -> report(stage, DiagnosticState.NO_DISPATCH)
            StrictGenericDirectAttempt.Result.AlreadyInvoked -> report(stage, DiagnosticState.ALREADY_INVOKED)
            is StrictGenericDirectAttempt.Result.Admitted -> report(stage, DiagnosticState.ADMITTED, directEffect = result.effect)
        }
    }

    private val app = context.applicationContext
    private val service = SilentExecAccessibilityService.get()
    private val pending = strictGenericReviewCheckpoint()
    private val startedAt = System.nanoTime()
    private val used = AtomicBoolean(false)
    private val startAttempted = AtomicBoolean(false)
    @Volatile private var admittedStartAtMs: Long? = null
    private fun currentService() = service != null && SilentExecAccessibilityService.get() === service
    private val custody = LocalSearchEntryCustody(engineLock, object : LocalSearchEntryCustody.Store {
        override fun reserve() = TaskStateStore.saveIfEmpty(app, pending)
        override fun claimCurrent(claim: () -> Unit) = TaskStateStore.claimIfCurrent(app, pending, claim)
        override fun retireCurrent() = TaskStateStore.retireIfCurrent(app, pending)
    }, authorised = {
        ownerCurrent() && currentService() &&
            System.nanoTime() - startedAt in 0L until 15_000_000_000L
    }, externallyStopped = externallyStopped)

    /**
     * Pure synchronous UI-owner admission, before runtime state changes.
     * Caller holds the same engine lock across this admission and exact
     * mission publication. No store, package query, model or action here.
     */
    fun admitStart(): Boolean = synchronized(engineLock) {
        if (!startAttempted.compareAndSet(false, true)) return@synchronized false
        val scope = runCatching { currentStartScope() }.getOrNull()
        val nowMs = SystemClock.elapsedRealtime()
        val consumed = reviewed.consumeOnce(scope, nowMs)
        if (!consumed || used.get() || !currentService() ||
            !runCatching { hostOwnedAndFocused() }.getOrDefault(false)) return@synchronized false
        admittedStartAtMs = nowMs
        true
    }

    /** Must be consulted by the exact owning Agent's Stop before detaching UI. */
    fun markCancelledOrReadCommitted(): LocalSearchEntryCustody.Outcome? =
        custody.markCancelledOrReadCommitted()

    private fun policyAllowsLaunch(): Boolean =
        SafetyGate.evaluate(ActionCommand(ActionType.OPEN_ANDROID_APP,
            target = reviewed.stamp.identity.packageName, platform = Platform.ANDROID,
            confidence = 1.0)) == SafetyDecision.AllowSilent

    private fun policyAllowsNode(type: ActionType, binding: StrictGenericRawBinding<AccessibilityNodeInfo>,
                                 payload: String? = null): Boolean {
        val raw = binding.rawSnapshot
        val exactTarget = raw.text.ifBlank { raw.contentDescription.ifBlank { raw.resourceId } }
        val fields = linkedMapOf(
            "target_text" to JsonPrimitive(raw.text),
            "target_description" to JsonPrimitive(raw.contentDescription),
            "target_resource" to JsonPrimitive(raw.resourceId),
            "target_folded_label" to JsonPrimitive(binding.foldedLabel),
            "target_class" to JsonPrimitive(raw.className)
        )
        if (payload != null) fields["text"] = JsonPrimitive(payload)
        // Evaluate the exact offered raw target and literal payload, never
        // only its numeric ID. No reasons or values enter logs or trace.
        // A new policy requiring extra confirmation must fail closed here.
        return SafetyGate.evaluate(ActionCommand(type, target = exactTarget,
            args = JsonObject(fields), platform = Platform.ANDROID,
            confidence = 1.0)) == SafetyDecision.AllowSilent
    }

    private fun lookupRequest() = LocalLauncherLookupRequest(reviewed.request.launchGoal,
        offline = true, interactive = true, fastEnabled = true, freshUserSend = true,
        localLookupApproved = true)

    private fun stillReviewed(): Boolean =
        !custody.stopped() && AndroidExplicitAppLaunchDriver.captureReviewStamp(
            app, lookupRequest(), reviewed.stamp.identity) == reviewed.stamp && !custody.stopped()

    private fun read(service: SilentExecAccessibilityService, diagnosticStage: DiagnosticStage,
                     onFinalReadyWitness: ((StrictGenericGeometryWitness) -> Unit)? = null):
        StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? {
        if (custody.stopped()) {
            report(diagnosticStage, DiagnosticState.STOPPED)
            return null
        }
        val time = StrictGenericObservationBudget(externalCheck = { check(!custody.stopped()) })
        var lastReported: StrictGenericPlanningResult.Unavailable? = null
        fun reportSample(sample: StrictGenericPlanningResult.Unavailable) {
            report(diagnosticStage, DiagnosticState.UNAVAILABLE,
                denial = sample.reason, observationStage = sample.stage)
            if (sample.stage == StrictGenericPlanningResult.FailureStage.FINAL_VISIBLE_DATA)
                report(diagnosticStage, if (sample.geometryRetryEligible) DiagnosticState.RETRY_ELIGIBLE
                    else DiagnosticState.RETRY_INELIGIBLE)
            lastReported = sample
        }
        // Only the first read after verified launch may stabilize. No read
        // after a claimed click/TYPE is retried and no action is repeated.
        val observed = if (diagnosticStage == DiagnosticStage.CLICK_READ) {
            val exactActive = try { service.strictGenericActiveIdentity(time) }
                catch (_: StrictGenericObservationBudget.Exceeded) {
                    report(diagnosticStage, DiagnosticState.UNAVAILABLE, denial = StrictGenericPlanningResult.Denial.TIME_BUDGET)
                    return null
                }
            if (exactActive == null || exactActive.packageName != reviewed.stamp.identity.packageName) {
                report(diagnosticStage, DiagnosticState.DENIED)
                return null
            }
            StrictGenericGeometryRetry.collect(exactActive, time,
                observe = { service.observeStrictGenericDetailedForIdentity(exactActive, LOCAL_GOAL, time) },
                retryCurrent = {
                    currentService() && stillReviewed() &&
                        service.strictGenericActiveIdentity(time) == exactActive && !custody.stopped()
                }, onSample = ::reportSample, onContinuityDenied = {
                    report(diagnosticStage, DiagnosticState.RETRY_CONTINUITY_DENIED)
                }, onFinalReadyWitness = onFinalReadyWitness)
        } else service.observeStrictGenericDetailed(LOCAL_GOAL, time)
        if (observed is StrictGenericDetailedResult.Unavailable) {
            if (observed.result !== lastReported) reportSample(observed.result)
            return null
        }
        val result = observed as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
            ?: run {
                report(diagnosticStage, if (custody.stopped()) DiagnosticState.STOPPED else DiagnosticState.DENIED)
                return null
            }
        val stopped = custody.stopped()
        val accepted = result.takeIf { !stopped && it.planningWindow.packageName == reviewed.stamp.identity.packageName }
        report(diagnosticStage, if (stopped) DiagnosticState.STOPPED else if (accepted != null) DiagnosticState.OK else DiagnosticState.DENIED)
        return accepted
    }

    /**
     * Build only the actual local compact target-admission record; never render
     * a prompt or invoke a model. The literal query is not in the UI packer.
     */
    private fun ticket(
        frame: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
        id: Int, kind: StrictGenericActionGate.Kind,
        marker: StrictGenericSearchEntryMarker? = null, exactPayload: String? = null
    ): StrictGenericActionGate.Ticket? {
        val window = frame.planningWindow
        val elements = window.elements
        val local = PromptFormatter.prepareCompactAgentPrompt(
            userGoal = LOCAL_GOAL, foregroundPkg = window.packageName,
            screenRecords = elements.map { CompactAgentUiRecord.fromObservation(it.formatUltraCompact()) },
            indexedTargets = elements.map { it.index }.toSet(),
            clickableElementIds = elements.filter { it.isClickable }.map { it.index }.toSet(),
            editableElementIds = elements.filter { it.isEditable }.map { it.index }.toSet()
        ).targetAdmission
        val admissionStage = if (kind == StrictGenericActionGate.Kind.CLICK) DiagnosticStage.CLICK_TARGET_ADMISSION
            else DiagnosticStage.TYPE_TARGET_ADMISSION
        if (local == null) {
            report(admissionStage, DiagnosticState.UNAVAILABLE)
            return null
        }
        if (stageObserver != null) {
            val offeredRole = id in local.visibleIds && when (kind) {
                StrictGenericActionGate.Kind.CLICK -> id in local.clickableIds
                StrictGenericActionGate.Kind.TYPE -> id in local.editableIds
                StrictGenericActionGate.Kind.SCROLL -> false
            }
            report(admissionStage, if (offeredRole) DiagnosticState.OK else DiagnosticState.DENIED)
        }
        val bound = StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(window), local,
            StrictGenericActionGate.Request(kind, StrictGenericActionGate.Target.Id(id),
                expectedClickMarker = marker?.expectedClickMarker, typedPayload = exactPayload))
        report(if (kind == StrictGenericActionGate.Kind.CLICK) DiagnosticStage.CLICK_TICKET else DiagnosticStage.TYPE_TICKET,
            if (bound != null) DiagnosticState.OK else DiagnosticState.DENIED)
        return bound
    }

    /** Read service/policy outside the engine/store fence; no Binder inside. */
    private fun fence(
        step: LocalSearchEntryCustody.Step, policy: () -> Boolean
    ) = StrictGenericDirectAttempt.AdmissionFence { commit ->
        // Re-resolve the reviewed exact installation/signing stamp immediately
        // before each logical claim, never while engine/store locks are held.
        val click = step == LocalSearchEntryCustody.Step.SEARCH_CLICK
        val policyCurrent = runCatching { policy() }.getOrDefault(false)
        report(if (click) DiagnosticStage.CLICK_FENCE_POLICY else DiagnosticStage.TYPE_FENCE_POLICY,
            if (policyCurrent) DiagnosticState.OK else DiagnosticState.DENIED)
        val stampCurrent = policyCurrent && stillReviewed()
        if (policyCurrent) report(if (click) DiagnosticStage.CLICK_FENCE_STAMP else DiagnosticStage.TYPE_FENCE_STAMP,
            if (stampCurrent) DiagnosticState.OK else DiagnosticState.DENIED)
        val current = stampCurrent && currentService() && !custody.stopped()
        report(if (click) DiagnosticStage.CLICK_FENCE_CURRENT else DiagnosticStage.TYPE_FENCE_CURRENT,
            if (current) DiagnosticState.OK else DiagnosticState.DENIED)
        val issued = custody.claim(step, current) {
            commit(StrictGenericDirectAttempt.AdmissionState(
                serviceConnected = current, policyAndApprovalCurrent = policyCurrent,
                checkpointCurrent = true, cancelled = custody.stopped()))
        }
        report(if (click) DiagnosticStage.CLICK_FENCE_CLAIM else DiagnosticStage.TYPE_FENCE_CLAIM,
            if (issued != null) DiagnosticState.OK else DiagnosticState.DENIED)
        issued
        // Actual direct driver still performs its independent final full-tree
        // node reproof under the original deadline OUTSIDE this fence.
    }

    fun run(): LocalSearchEntryCustody.Outcome {
        if (!used.compareAndSet(false, true)) return LocalSearchEntryCustody.Outcome.ALREADY_USED
        // The actual owner must have consumed the issued review during its
        // synchronous UI admission. Never recover a missing/late worker by
        // replaying old consent or asking the now-running UI to appear idle.
        val admittedAt = admittedStartAtMs ?: run {
            // A worker started without the owner admission cannot resurrect
            // the original result through a second wrapper.
            synchronized(engineLock) {
                if (startAttempted.compareAndSet(false, true))
                    reviewed.consumeOnce(null, SystemClock.elapsedRealtime())
            }
            return LocalSearchEntryCustody.Outcome.NO_DISPATCH
        }
        if (SystemClock.elapsedRealtime() - admittedAt !in 0L until 2_000L)
            return LocalSearchEntryCustody.Outcome.NO_DISPATCH
        val actualService = service ?: return LocalSearchEntryCustody.Outcome.NO_DISPATCH
        if (custody.stopped() ||
            !ExplicitLocalSearchEntryParser.matchesReviewedApp(reviewed.request, reviewed.stamp, app.packageName) ||
            !runCatching { hostOwnedAndFocused() }.getOrDefault(false))
            return LocalSearchEntryCustody.Outcome.NO_DISPATCH
        if (!policyAllowsLaunch()) return LocalSearchEntryCustody.Outcome.NO_DISPATCH
        val reservation = custody.begin()
        report(DiagnosticStage.RESERVE, if (reservation == null) DiagnosticState.OK else DiagnosticState.DENIED,
            custodyOutcome = reservation)
        if (reservation != null) return reservation
        try {
            runStages(actualService)
        } catch (_: Exception) {
            // After reservation we never assume a thrown stage had no effect.
            custody.markUncertain()
            report(DiagnosticStage.STAGE_EXCEPTION, DiagnosticState.DENIED)
        }
        val outcome = custody.finish()
        report(DiagnosticStage.FINISH, DiagnosticState.OK, custodyOutcome = outcome)
        return outcome
    }

    private fun runStages(service: SilentExecAccessibilityService) {
        val identity = reviewed.stamp.identity
        val launch = AndroidExplicitAppLaunchDriver.forApplication(app, lookupRequest(), reviewed.stamp,
            hostOwnedAndFocused, custody::stopped)
        val launchResult = ExplicitAppLaunchDispatch(identity, app.packageName).run(
            launch, claimAdmission = { selected ->
                // Existing exact launch driver re-proves selected component,
                // install stamp and strict host identity just before this callback.
                val current = selected == identity && policyAllowsLaunch() &&
                    currentService() && runCatching { hostOwnedAndFocused() }.getOrDefault(false) && !custody.stopped()
                custody.claim(LocalSearchEntryCustody.Step.LAUNCH, current) { true } == true
            }, cancelled = custody::stopped)
        report(DiagnosticStage.LAUNCH_RESULT,
            if (launchResult == ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) DiagnosticState.OK else DiagnosticState.DENIED,
            launchOutcome = launchResult)
        if (launchResult == ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN ||
            launchResult == ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED) custody.markUncertain()
        if (launchResult != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) return
        val launchVerified = custody.verified(LocalSearchEntryCustody.Step.LAUNCH)
        report(DiagnosticStage.LAUNCH_CUSTODY, if (launchVerified) DiagnosticState.OK else DiagnosticState.DENIED)
        if (!launchVerified) return

        val clickStamp = stillReviewed()
        report(DiagnosticStage.CLICK_STAMP, if (clickStamp) DiagnosticState.OK else DiagnosticState.DENIED)
        if (!clickStamp) return
        var clickWitness: StrictGenericGeometryWitness? = null
        var beforeClick = read(service, DiagnosticStage.CLICK_READ) { clickWitness = it } ?: return
        val scope = StrictGenericSearchEntryMarker.SearchScope(identity.packageName)
        var clickReplan: StrictGenericClickReplan<AccessibilityNodeInfo>? = null
        var requiredSource: Int? = null
        data class CompletedClick(
            val driver: StrictGenericAndroidDirectDriver,
            val attempt: StrictGenericDirectAttempt<StrictGenericAndroidDirectDriver.Binding>,
            val result: StrictGenericDirectAttempt.Result.Admitted
        )
        var completed: CompletedClick? = null
        try {
            // One ordinary attempt plus, only after a proved prepare-only
            // NoDispatch, one read-only geometry replan with a fresh ticket.
            // Never re-attempt a claimed action or admit the old ticket.
            for (index in 0..1) {
                // A locally inferred guess or coordinate is never sufficient.
                // Rebuild the unique marker and exact source from this frame.
                val markerCandidates = beforeClick.planningWindow.elements.mapNotNull { el ->
                    StrictGenericSearchEntryMarker.prepare(scope, beforeClick, el.index)?.let { el.index to it }
                }
                report(DiagnosticStage.CLICK_MARKER, when (markerCandidates.size) {
                    0 -> DiagnosticState.ZERO
                    1 -> DiagnosticState.ONE
                    else -> DiagnosticState.MULTIPLE
                })
                val (clickId, marker) = markerCandidates.singleOrNull() ?: return
                val clickSource = beforeClick.offeredSourceIds[clickId] ?: return
                if (requiredSource != null && clickSource != requiredSource) {
                    report(DiagnosticStage.CLICK_REPLAN, DiagnosticState.DENIED)
                    return
                }
                val clickBinding = beforeClick.preDedupBindings.singleOrNull { it.sourceId == clickSource }
                report(DiagnosticStage.CLICK_BINDING, if (clickBinding != null) DiagnosticState.OK else DiagnosticState.DENIED)
                if (clickBinding == null) return
                val clickPolicy = { policyAllowsNode(ActionType.UI_CLICK, clickBinding) }
                val initialClickPolicy = clickPolicy()
                report(DiagnosticStage.CLICK_POLICY, if (initialClickPolicy) DiagnosticState.OK else DiagnosticState.DENIED)
                if (!initialClickPolicy) return
                if (custody.stopped()) { report(DiagnosticStage.CLICK_POLICY, DiagnosticState.STOPPED); return }
                val clickTicket = ticket(beforeClick, clickId, StrictGenericActionGate.Kind.CLICK, marker) ?: return
                if (index == 0) {
                    val witness = clickWitness ?: return
                    clickWitness = null
                    clickReplan = StrictGenericClickReplan(beforeClick, witness, clickSource,
                        StrictGenericObservationBudget(externalCheck = { check(!custody.stopped() && currentService()) }))
                }
                val session = clickReplan ?: return
                val clickDriver = StrictGenericAndroidDirectDriver.create(service, clickTicket, beforeClick, LOCAL_GOAL, marker,
                    directObserver(DiagnosticStage.CLICK_DRIVER), clickReplan = session, allowReplan = index == 0)
                report(DiagnosticStage.CLICK_FACTORY, if (clickDriver != null) DiagnosticState.OK else DiagnosticState.DENIED)
                if (clickDriver == null) return
                val click = StrictGenericDirectAttempt(clickTicket, clickDriver,
                    attemptObserver(DiagnosticStage.CLICK_DRIVER), allowPrepareNoReceipt = index == 0)
                val actualClick = click.run(cancelled = custody::stopped, fence = fence(LocalSearchEntryCustody.Step.SEARCH_CLICK, clickPolicy))
                reportAttempt(DiagnosticStage.CLICK_ATTEMPT, actualClick)
                if (actualClick is StrictGenericDirectAttempt.Result.Admitted) {
                    if (actualClick.effect != StrictGenericActionGate.Effect.VERIFIED_PROGRESS) return
                    completed = CompletedClick(clickDriver, click, actualClick)
                    break
                }
                if (index != 0 || actualClick !== StrictGenericDirectAttempt.Result.NoDispatch) return
                val candidate = clickDriver.takeClickReplan(click, actualClick) ?: return
                // Same original deadline, exact installation/stamp/service/
                // owner and current active identity; no new authorization.
                val current = session.budget.call {
                    currentService() && stillReviewed() &&
                        service.strictGenericActiveIdentity(session.budget) == session.expected && !custody.stopped()
                }
                report(DiagnosticStage.CLICK_REPLAN, if (current) DiagnosticState.OK else DiagnosticState.DENIED)
                if (!current) return
                beforeClick = candidate.frame
                requiredSource = candidate.sourceId
            }
        } finally {
            clickWitness = null
            clickReplan?.discard()
        }
        val done = completed ?: return
        val clickDriver = done.driver
        val click = done.attempt
        val clickResult = done.result
        val clickVerified = custody.verified(LocalSearchEntryCustody.Step.SEARCH_CLICK)
        report(DiagnosticStage.CLICK_CUSTODY, if (clickVerified) DiagnosticState.OK else DiagnosticState.DENIED)
        if (!clickVerified) return
        val continuation = clickDriver.takeVerifiedSearchInput(click, clickResult)
        report(DiagnosticStage.CLICK_CONTINUATION, if (continuation != null) DiagnosticState.OK else DiagnosticState.DENIED)
        if (continuation == null) return

        val typeStamp = stillReviewed()
        report(DiagnosticStage.TYPE_STAMP, if (typeStamp) DiagnosticState.OK else DiagnosticState.DENIED)
        if (!typeStamp) return
        val beforeType = read(service, DiagnosticStage.TYPE_READ) ?: return
        // Do not overwrite an existing query. A newly opened, verified field
        // must still be blank in the exact continuation frame.
        val fieldSource = beforeType.offeredSourceIds[continuation.offeredId]
        val field = fieldSource?.let { source -> beforeType.preDedupBindings.singleOrNull { it.sourceId == source } }
        val blankField = field != null && field.rawSnapshot.text.isBlank()
        report(DiagnosticStage.TYPE_FIELD, if (blankField) DiagnosticState.OK else DiagnosticState.DENIED)
        if (field == null || !blankField) return
        val query = reviewed.request.literalQuery
        val typePolicy = { policyAllowsNode(ActionType.UI_TYPE, field, query) }
        val initialTypePolicy = typePolicy()
        report(DiagnosticStage.TYPE_POLICY, if (initialTypePolicy) DiagnosticState.OK else DiagnosticState.DENIED)
        if (!initialTypePolicy) return
        if (custody.stopped()) { report(DiagnosticStage.TYPE_POLICY, DiagnosticState.STOPPED); return }
        val typeTicket = ticket(beforeType, continuation.offeredId, StrictGenericActionGate.Kind.TYPE,
            exactPayload = query) ?: return
        // Never replace this with the generic TYPE factory. The exact previous
        // click proof and one-use, live continuation bind this particular field.
        val typeDriver = StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
            service, typeTicket, beforeType, continuation, LOCAL_GOAL, directObserver(DiagnosticStage.TYPE_DRIVER))
        report(DiagnosticStage.TYPE_FACTORY, if (typeDriver != null) DiagnosticState.OK else DiagnosticState.DENIED)
        if (typeDriver == null) return
        val type = StrictGenericDirectAttempt(typeTicket, typeDriver, attemptObserver(DiagnosticStage.TYPE_DRIVER))
        val actualType = type.run(exactPayload = query, cancelled = custody::stopped,
            fence = fence(LocalSearchEntryCustody.Step.SEARCH_TYPE, typePolicy))
        reportAttempt(DiagnosticStage.TYPE_ATTEMPT, actualType)
        val result = actualType as? StrictGenericDirectAttempt.Result.Admitted ?: return
        if (result.effect == StrictGenericActionGate.Effect.VERIFIED_PROGRESS) {
            val typeVerified = custody.verified(LocalSearchEntryCustody.Step.SEARCH_TYPE)
            report(DiagnosticStage.TYPE_CUSTODY, if (typeVerified) DiagnosticState.OK else DiagnosticState.DENIED)
        }
    }

    companion object {
        private const val LOCAL_GOAL = "open search input"
    }
}
