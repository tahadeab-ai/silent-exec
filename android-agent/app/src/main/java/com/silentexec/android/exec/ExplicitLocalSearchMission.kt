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
import com.silentexec.android.exec.LocalSearchMissionFixtureDiagnostics.Stage
import com.silentexec.android.exec.LocalSearchMissionFixtureDiagnostics.ReadDenial
import com.silentexec.android.exec.LocalSearchMissionFixtureDiagnostics.FenceOutcome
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
    externallyStopped: () -> Boolean
) {
    private val app = context.applicationContext
    private val service = SilentExecAccessibilityService.get()
    private val pending = strictGenericReviewCheckpoint()
    private val diagnostic = LocalSearchMissionFixtureDiagnostics.begin()
    private val eventLease = StrictSearchEventLease(app.packageName, reviewed.stamp.identity.packageName,
        fixtureDiagnostics = diagnostic != null,
        fixtureOverlay = diagnostic?.let { it::overlaySnapshot })

    internal fun fixtureOverlayObserver(): ((LocalSearchMissionFixtureDiagnostics.OverlayTransition) -> Unit)? =
        diagnostic?.let { it::recordOverlay }
    private fun stage(value: Stage) { diagnostic?.stage = value }
    private fun terminal(value: LocalSearchEntryCustody.Outcome): LocalSearchEntryCustody.Outcome {
        diagnostic?.let {
            it.lease = eventLease.fixtureSnapshot()
            it.terminal = value
        }
        return value
    }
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
        ownerCurrent() && currentService() && eventLease.isLive() &&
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
            !runCatching { hostOwnedAndFocused() }.getOrDefault(false)) {
            diagnostic?.stage = Stage.START_DENIED
            return@synchronized false
        }
        admittedStartAtMs = nowMs
        diagnostic?.stage = Stage.START_ADMITTED
        true
    }

    /** Host focus loss is expected only after the exact launch claim was granted. */
    fun hasGrantedLaunchClaim(): Boolean = custody.hasGrantedLaunchClaim()

    /** Must be consulted by the exact owning Agent's Stop before detaching UI. */
    fun markCancelledOrReadCommitted(): LocalSearchEntryCustody.Outcome? {
        val committed = custody.markCancelledOrReadCommitted()
        invalidateObservedContinuity()
        return committed
    }

    /** Atomic lease revocation, no Binder or callback into the engine. */
    fun invalidateObservedContinuity() {
        service?.releaseStrictSearchEventLease(eventLease) ?: eventLease.close()
    }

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

    private fun read(service: SilentExecAccessibilityService, allowGeometryRetry: Boolean = false):
        StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? {
        diagnostic?.let { it.readDenial = null; it.strictDenial = null; it.strictStage = null }
        if (custody.stopped() || !service.ownsStrictSearchEventLease(eventLease)) {
            diagnostic?.readDenial = ReadDenial.OWNER_OR_SERVICE
            return null
        }
        if (allowGeometryRetry) {
            val time = StrictGenericObservationBudget(externalCheck = {
                check(!custody.stopped() && service.ownsStrictSearchEventLease(eventLease))
            })
            val expected = try { service.strictGenericActiveIdentity(time) }
            catch (_: StrictGenericObservationBudget.Exceeded) {
                diagnostic?.let {
                    it.readDenial = ReadDenial.STRICT_UNAVAILABLE
                    it.strictDenial = StrictGenericPlanningResult.Denial.TIME_BUDGET
                }
                return null
            }
            if (expected == null || expected.packageName != reviewed.stamp.identity.packageName) {
                diagnostic?.readDenial = ReadDenial.ACTIVE_IDENTITY
                return null
            }
            // Only before the first Search CLICK claim, after verified launch.
            // Each geometry sample takes its own generation proof. No unstable
            // or unavailable sample can clear the lease. The returned Ready
            // must pass the exact cross-sample witness and final generation.
            val result = StrictSearchGeometryRead.collect(eventLease, expected, time,
                leaseCurrent = { service.ownsStrictSearchEventLease(eventLease) && !custody.stopped() },
                observe = { service.observeStrictGenericDetailedForIdentity(expected, LOCAL_GOAL, time) },
                retryCurrent = { currentService() && stillReviewed() &&
                    service.strictGenericActiveIdentity(time) == expected && !custody.stopped() },
                onSample = { sample ->
                    diagnostic?.let { it.strictDenial = sample.reason; it.strictStage = sample.stage }
                },
                onWitnessDenied = { diagnostic?.readDenial = ReadDenial.GEOMETRY_WITNESS },
                onLeaseDenied = { reason ->
                    diagnostic?.readDenial = when (reason) {
                        StrictSearchGeometryRead.LeaseDenial.MISSING_OR_REVOKED -> ReadDenial.OWNER_OR_SERVICE
                        StrictSearchGeometryRead.LeaseDenial.PROOF_UNAVAILABLE -> ReadDenial.LEASE_PROOF
                        StrictSearchGeometryRead.LeaseDenial.FINAL_PROOF_STALE -> ReadDenial.LEASE_GENERATION
                        StrictSearchGeometryRead.LeaseDenial.CONTINUITY_DENIED -> ReadDenial.GEOMETRY_CONTINUITY
                    }
                })
            if (result is StrictGenericDetailedResult.Unavailable) {
                diagnostic?.let {
                    it.readDenial = ReadDenial.STRICT_UNAVAILABLE
                    it.strictDenial = result.result.reason
                    it.strictStage = result.result.stage
                }
                return null
            }
            val ready = result as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> ?: return null
            var returnedReady = false
            try {
                time.check()
                if (custody.stopped() || !service.ownsStrictSearchEventLease(eventLease) || !eventLease.cleanTarget()) {
                    diagnostic?.readDenial = ReadDenial.FINAL_OWNER_OR_DIRTY
                    return null
                }
                // Resolved transient samples are not terminal denials.
                diagnostic?.let { it.readDenial = null; it.strictDenial = null; it.strictStage = null }
                returnedReady = true
                return ready
            } finally {
                if (!returnedReady) eventLease.close()
            }
        }
        // TYPE and all direct driver reads remain a single strict observation.
        val proof = eventLease.beginTargetProof() ?: run {
            diagnostic?.readDenial = ReadDenial.LEASE_PROOF
            return null
        }
        val time = StrictGenericObservationBudget(externalCheck = { check(!custody.stopped()) })
        val observed = service.observeStrictGenericDetailed(LOCAL_GOAL, time)
        val result = observed as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> ?: run {
            diagnostic?.let {
                val unavailable = observed as? StrictGenericDetailedResult.Unavailable
                it.readDenial = ReadDenial.STRICT_UNAVAILABLE
                it.strictDenial = unavailable?.result?.reason
                it.strictStage = unavailable?.result?.stage
            }
            return null
        }
        if (!eventLease.acceptTargetProof(proof, result.planningWindow.packageName,
                result.planningWindow.windowId)) {
            diagnostic?.readDenial = ReadDenial.LEASE_GENERATION
            return null
        }
        var returnedReady = false
        try {
            time.check()
            if (custody.stopped() || !service.ownsStrictSearchEventLease(eventLease) || !eventLease.cleanTarget()) {
                diagnostic?.readDenial = ReadDenial.FINAL_OWNER_OR_DIRTY
                return null
            }
            returnedReady = true
            return result
        } finally {
            if (!returnedReady) eventLease.close()
        }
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
        ).targetAdmission ?: return null
        return StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(window), local,
            StrictGenericActionGate.Request(kind, StrictGenericActionGate.Target.Id(id),
                expectedClickMarker = marker?.expectedClickMarker, typedPayload = exactPayload))
    }

    /** Read service/policy outside the engine/store fence; no Binder inside. */
    private fun fence(
        step: LocalSearchEntryCustody.Step, policy: () -> Boolean
    ) = StrictGenericDirectAttempt.AdmissionFence { commit ->
        // Re-resolve the reviewed exact installation/signing stamp immediately
        // before each logical claim, never while engine/store locks are held.
        val policyCurrent = runCatching { policy() }.getOrDefault(false)
        val denied = when {
            !policyCurrent -> FenceOutcome.POLICY_DENIED
            !stillReviewed() -> FenceOutcome.STAMP_OR_OWNER_DENIED
            !currentService() -> FenceOutcome.SERVICE_DENIED
            !eventLease.cleanTarget() -> FenceOutcome.LEASE_DIRTY
            custody.stopped() -> FenceOutcome.OWNER_DENIED
            else -> null
        }
        val current = denied == null
        val receipt = custody.claim(step, current) {
            commit(StrictGenericDirectAttempt.AdmissionState(
                serviceConnected = current, policyAndApprovalCurrent = policyCurrent,
                checkpointCurrent = true, cancelled = custody.stopped()))
        }
        diagnostic?.let {
            it.fenceStep = step
            it.fenceOutcome = denied ?: if (receipt == null) FenceOutcome.CLAIM_DENIED else FenceOutcome.CLAIM_GRANTED
        }
        // Actual direct driver still performs its independent final full-tree
        // node reproof under the original deadline OUTSIDE this fence.
        receipt
    }

    private fun noDispatchBeforeReservation(): LocalSearchEntryCustody.Outcome {
        val result = terminal(LocalSearchEntryCustody.Outcome.NO_DISPATCH)
        invalidateObservedContinuity()
        return result
    }

    fun run(): LocalSearchEntryCustody.Outcome {
        if (!used.compareAndSet(false, true)) return LocalSearchEntryCustody.Outcome.ALREADY_USED
        stage(Stage.WORKER_ENTERED)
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
            stage(Stage.START_MISSING)
            return noDispatchBeforeReservation()
        }
        if (SystemClock.elapsedRealtime() - admittedAt !in 0L until 2_000L) {
            stage(Stage.START_EXPIRED)
            return noDispatchBeforeReservation()
        }
        val actualService = service ?: run {
            stage(Stage.SERVICE_MISSING)
            return noDispatchBeforeReservation()
        }
        if (custody.stopped() ||
            !ExplicitLocalSearchEntryParser.matchesReviewedApp(reviewed.request, reviewed.stamp, app.packageName) ||
            !runCatching { hostOwnedAndFocused() }.getOrDefault(false)) {
            stage(Stage.START_SCOPE_DENIED)
            return noDispatchBeforeReservation()
        }
        if (!policyAllowsLaunch()) {
            stage(Stage.LAUNCH_POLICY_DENIED)
            return noDispatchBeforeReservation()
        }
        if (!actualService.installStrictSearchEventLease(eventLease)) {
            stage(Stage.LEASE_INSTALL_DENIED)
            return noDispatchBeforeReservation()
        }
        try {
            custody.begin()?.let {
                stage(Stage.RESERVATION_DENIED)
                return terminal(it)
            }
            stage(Stage.RESERVED)
            try {
                runStages(actualService)
            } catch (_: Exception) {
                // After reservation we never assume a thrown stage had no effect.
                diagnostic?.let { it.exceptionAt = it.stage; it.stage = Stage.EXCEPTION }
                custody.markUncertain()
            }
            return terminal(custody.finish { actualService.sealStrictSearchEventLease(eventLease) })
        } finally {
            actualService.releaseStrictSearchEventLease(eventLease)
        }
    }

    private fun runStages(service: SilentExecAccessibilityService) {
        val identity = reviewed.stamp.identity
        val launch = AndroidExplicitAppLaunchDriver.forApplication(app, lookupRequest(), reviewed.stamp,
            hostOwnedAndFocused, custody::stopped)
        if (diagnostic != null) launch.attachFixtureHostWindow(eventLease::fixtureProvenHostWindow)
        val launchResult = ExplicitAppLaunchDispatch(identity, app.packageName).run(
            launch, claimAdmission = { selected ->
                // Existing exact launch driver re-proves selected component,
                // install stamp and strict host identity just before this callback.
                val denied = when {
                    selected != identity -> FenceOutcome.SELECTED_DENIED
                    !policyAllowsLaunch() -> FenceOutcome.POLICY_DENIED
                    !currentService() -> FenceOutcome.SERVICE_DENIED
                    !runCatching { hostOwnedAndFocused() }.getOrDefault(false) -> FenceOutcome.HOST_DENIED
                    custody.stopped() -> FenceOutcome.OWNER_DENIED
                    else -> null
                }
                val granted = custody.claim(LocalSearchEntryCustody.Step.LAUNCH, denied == null) { true } == true
                val allowed = granted && eventLease.launchGranted()
                diagnostic?.let {
                    it.fenceStep = LocalSearchEntryCustody.Step.LAUNCH
                    it.fenceOutcome = denied ?: when {
                        !granted -> FenceOutcome.CLAIM_DENIED
                        !allowed -> FenceOutcome.LEASE_PHASE_DENIED
                        else -> FenceOutcome.CLAIM_GRANTED
                    }
                }
                allowed
            }, cancelled = custody::stopped)
        diagnostic?.launch = launchResult
        stage(Stage.LAUNCH_RESULT)
        if (launchResult == ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN ||
            launchResult == ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED) custody.markUncertain()
        if (launchResult != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) return
        if (!eventLease.targetVerified()) { stage(Stage.TARGET_LEASE_DENIED); return }
        if (!custody.verified(LocalSearchEntryCustody.Step.LAUNCH)) { stage(Stage.LAUNCH_VERIFICATION_DENIED); return }

        if (!stillReviewed()) { stage(Stage.CLICK_STAMP_OR_OWNER_DENIED); return }
        stage(Stage.CLICK_FRAME)
        val beforeClick = read(service, allowGeometryRetry = true) ?: run { stage(Stage.CLICK_FRAME_DENIED); return }
        // A locally inferred guess or coordinate is never sufficient. Only a
        // unique recognized actual offered Search trigger and no preexisting
        // recognized field can create the trusted marker.
        val scope = StrictGenericSearchEntryMarker.SearchScope(identity.packageName)
        val (clickId, marker) = beforeClick.planningWindow.elements.mapNotNull { el ->
            StrictGenericSearchEntryMarker.prepare(scope, beforeClick, el.index)?.let { el.index to it }
        }.singleOrNull() ?: run { stage(Stage.CLICK_MARKER_DENIED); return }
        val clickSource = beforeClick.offeredSourceIds[clickId] ?: run { stage(Stage.CLICK_BINDING_DENIED); return }
        val clickBinding = beforeClick.preDedupBindings.singleOrNull { it.sourceId == clickSource }
            ?: run { stage(Stage.CLICK_BINDING_DENIED); return }
        val clickPolicy = { policyAllowsNode(ActionType.UI_CLICK, clickBinding) }
        if (!clickPolicy() || custody.stopped()) { stage(Stage.CLICK_POLICY_OR_OWNER_DENIED); return }
        val clickTicket = ticket(beforeClick, clickId, StrictGenericActionGate.Kind.CLICK, marker)
            ?: run { stage(Stage.CLICK_TICKET_DENIED); return }
        val clickDriver = StrictGenericAndroidDirectDriver.create(service, clickTicket, beforeClick,
            LOCAL_GOAL, marker, eventLease,
            diagnosticObserver = diagnostic?.let { recorder ->
                { reason: StrictGenericDirectDiagnostic -> recorder.recordPrepare(click = true, value = reason) }
            }) ?: run { stage(Stage.CLICK_DRIVER_DENIED); return }
        clickDriver.attachGatedPostRetryCurrent {
            currentService() && stillReviewed() && !custody.stopped()
        }
        val click = StrictGenericDirectAttempt(clickTicket, clickDriver,
            diagnosticObserver = diagnostic?.let { recorder ->
                { reason: StrictGenericDirectAttempt.Diagnostic -> recorder.clickRunner = reason }
            })
        val clickAttempt = click.run(cancelled = custody::stopped, fence = fence(LocalSearchEntryCustody.Step.SEARCH_CLICK, clickPolicy))
        diagnostic?.let { it.click = LocalSearchMissionFixtureDiagnostics.directOutcome(clickAttempt) }
        stage(Stage.CLICK_RESULT)
        val clickResult = clickAttempt as? StrictGenericDirectAttempt.Result.Admitted ?: return
        if (clickResult.effect != StrictGenericActionGate.Effect.VERIFIED_PROGRESS) return
        if (!custody.verified(LocalSearchEntryCustody.Step.SEARCH_CLICK)) { stage(Stage.CLICK_VERIFICATION_DENIED); return }
        val continuation = clickDriver.takeVerifiedSearchInput(click, clickResult)
            ?: run { stage(Stage.CONTINUATION_DENIED); return }

        if (!stillReviewed()) { stage(Stage.TYPE_STAMP_OR_OWNER_DENIED); return }
        stage(Stage.TYPE_FRAME)
        val beforeType = read(service) ?: run { stage(Stage.TYPE_FRAME_DENIED); return }
        // Do not overwrite an existing query. A newly opened, verified field
        // must still be blank in the exact continuation frame.
        val fieldSource = beforeType.offeredSourceIds[continuation.offeredId]
            ?: run { stage(Stage.TYPE_FIELD_DENIED); return }
        val field = beforeType.preDedupBindings.singleOrNull { it.sourceId == fieldSource }
            ?: run { stage(Stage.TYPE_FIELD_DENIED); return }
        if (field.rawSnapshot.text.isNotBlank()) { stage(Stage.TYPE_FIELD_DENIED); return }
        val query = reviewed.request.literalQuery
        val typePolicy = { policyAllowsNode(ActionType.UI_TYPE, field, query) }
        if (!typePolicy() || custody.stopped()) { stage(Stage.TYPE_POLICY_OR_OWNER_DENIED); return }
        val typeTicket = ticket(beforeType, continuation.offeredId, StrictGenericActionGate.Kind.TYPE,
            exactPayload = query) ?: run { stage(Stage.TYPE_TICKET_DENIED); return }
        // Never replace this with the generic TYPE factory. The exact previous
        // click proof and one-use, live continuation bind this particular field.
        val typeDriver = StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
            service, typeTicket, beforeType, continuation, LOCAL_GOAL, eventLease,
            diagnosticObserver = diagnostic?.let { recorder ->
                { reason: StrictGenericDirectDiagnostic -> recorder.recordPrepare(click = false, value = reason) }
            })
            ?: run { stage(Stage.TYPE_DRIVER_DENIED); return }
        typeDriver.attachGatedTypePostReviewedCurrent {
            currentService() && stillReviewed() && !custody.stopped()
        }
        val type = StrictGenericDirectAttempt(typeTicket, typeDriver,
            diagnosticObserver = diagnostic?.let { recorder ->
                { reason: StrictGenericDirectAttempt.Diagnostic -> recorder.typeRunner = reason }
            })
        val typeAttempt = type.run(exactPayload = query, cancelled = custody::stopped,
            fence = fence(LocalSearchEntryCustody.Step.SEARCH_TYPE, typePolicy))
        diagnostic?.let { it.type = LocalSearchMissionFixtureDiagnostics.directOutcome(typeAttempt) }
        stage(Stage.TYPE_RESULT)
        val result = typeAttempt as? StrictGenericDirectAttempt.Result.Admitted ?: return
        if (result.effect == StrictGenericActionGate.Effect.VERIFIED_PROGRESS) {
            stage(if (custody.verified(LocalSearchEntryCustody.Step.SEARCH_TYPE)) Stage.TYPE_VERIFIED else Stage.TYPE_VERIFICATION_DENIED)
        }
    }

    companion object {
        private const val LOCAL_GOAL = "open search input"
    }
}
