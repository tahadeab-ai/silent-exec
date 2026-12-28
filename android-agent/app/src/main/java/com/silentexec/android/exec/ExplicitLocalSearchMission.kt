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
    externallyStopped: () -> Boolean
) {
    private val app = context.applicationContext
    private val service = SilentExecAccessibilityService.get()
    private val pending = strictGenericReviewCheckpoint()
    private val eventLease = StrictSearchEventLease(app.packageName, reviewed.stamp.identity.packageName)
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
            !runCatching { hostOwnedAndFocused() }.getOrDefault(false)) return@synchronized false
        admittedStartAtMs = nowMs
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

    private fun read(service: SilentExecAccessibilityService): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? {
        if (custody.stopped() || !service.ownsStrictSearchEventLease(eventLease)) return null
        val proof = eventLease.beginTargetProof() ?: return null
        val time = StrictGenericObservationBudget(externalCheck = { check(!custody.stopped()) })
        val result = service.observeStrictGenericDetailed(LOCAL_GOAL, time) as?
            StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> ?: return null
        if (!eventLease.acceptTargetProof(proof, result.planningWindow.packageName,
                result.planningWindow.windowId)) return null
        time.check()
        return result.takeIf { !custody.stopped() && eventLease.cleanTarget() }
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
        val current = policyCurrent && stillReviewed() && currentService() &&
            eventLease.cleanTarget() && !custody.stopped()
        custody.claim(step, current) {
            commit(StrictGenericDirectAttempt.AdmissionState(
                serviceConnected = current, policyAndApprovalCurrent = policyCurrent,
                checkpointCurrent = true, cancelled = custody.stopped()))
        }
        // Actual direct driver still performs its independent final full-tree
        // node reproof under the original deadline OUTSIDE this fence.
    }

    private fun noDispatchBeforeReservation(): LocalSearchEntryCustody.Outcome {
        invalidateObservedContinuity()
        return LocalSearchEntryCustody.Outcome.NO_DISPATCH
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
            return noDispatchBeforeReservation()
        }
        if (SystemClock.elapsedRealtime() - admittedAt !in 0L until 2_000L)
            return noDispatchBeforeReservation()
        val actualService = service ?: return noDispatchBeforeReservation()
        if (custody.stopped() ||
            !ExplicitLocalSearchEntryParser.matchesReviewedApp(reviewed.request, reviewed.stamp, app.packageName) ||
            !runCatching { hostOwnedAndFocused() }.getOrDefault(false))
            return noDispatchBeforeReservation()
        if (!policyAllowsLaunch() || !actualService.installStrictSearchEventLease(eventLease)) {
            return noDispatchBeforeReservation()
        }
        try {
            custody.begin()?.let { return it }
            try {
                runStages(actualService)
            } catch (_: Exception) {
                // After reservation we never assume a thrown stage had no effect.
                custody.markUncertain()
            }
            return custody.finish { actualService.sealStrictSearchEventLease(eventLease) }
        } finally {
            actualService.releaseStrictSearchEventLease(eventLease)
        }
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
                val granted = custody.claim(LocalSearchEntryCustody.Step.LAUNCH, current) { true } == true
                granted && eventLease.launchGranted()
            }, cancelled = custody::stopped)
        if (launchResult == ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN ||
            launchResult == ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED) custody.markUncertain()
        if (launchResult != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE || !eventLease.targetVerified() ||
            !custody.verified(LocalSearchEntryCustody.Step.LAUNCH)) return

        if (!stillReviewed()) return
        val beforeClick = read(service) ?: return
        // A locally inferred guess or coordinate is never sufficient. Only a
        // unique recognized actual offered Search trigger and no preexisting
        // recognized field can create the trusted marker.
        val scope = StrictGenericSearchEntryMarker.SearchScope(identity.packageName)
        val (clickId, marker) = beforeClick.planningWindow.elements.mapNotNull { el ->
            StrictGenericSearchEntryMarker.prepare(scope, beforeClick, el.index)?.let { el.index to it }
        }.singleOrNull() ?: return
        val clickSource = beforeClick.offeredSourceIds[clickId] ?: return
        val clickBinding = beforeClick.preDedupBindings.singleOrNull { it.sourceId == clickSource } ?: return
        val clickPolicy = { policyAllowsNode(ActionType.UI_CLICK, clickBinding) }
        if (!clickPolicy() || custody.stopped()) return
        val clickTicket = ticket(beforeClick, clickId, StrictGenericActionGate.Kind.CLICK, marker) ?: return
        val clickDriver = StrictGenericAndroidDirectDriver.create(service, clickTicket, beforeClick,
            LOCAL_GOAL, marker, eventLease) ?: return
        val click = StrictGenericDirectAttempt(clickTicket, clickDriver)
        val clickResult = click.run(cancelled = custody::stopped, fence = fence(LocalSearchEntryCustody.Step.SEARCH_CLICK, clickPolicy))
            as? StrictGenericDirectAttempt.Result.Admitted ?: return
        if (clickResult.effect != StrictGenericActionGate.Effect.VERIFIED_PROGRESS ||
            !custody.verified(LocalSearchEntryCustody.Step.SEARCH_CLICK)) return
        val continuation = clickDriver.takeVerifiedSearchInput(click, clickResult) ?: return

        if (!stillReviewed()) return
        val beforeType = read(service) ?: return
        // Do not overwrite an existing query. A newly opened, verified field
        // must still be blank in the exact continuation frame.
        val fieldSource = beforeType.offeredSourceIds[continuation.offeredId] ?: return
        val field = beforeType.preDedupBindings.singleOrNull { it.sourceId == fieldSource } ?: return
        if (field.rawSnapshot.text.isNotBlank()) return
        val query = reviewed.request.literalQuery
        val typePolicy = { policyAllowsNode(ActionType.UI_TYPE, field, query) }
        if (!typePolicy() || custody.stopped()) return
        val typeTicket = ticket(beforeType, continuation.offeredId, StrictGenericActionGate.Kind.TYPE,
            exactPayload = query) ?: return
        // Never replace this with the generic TYPE factory. The exact previous
        // click proof and one-use, live continuation bind this particular field.
        val typeDriver = StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
            service, typeTicket, beforeType, continuation, LOCAL_GOAL, eventLease) ?: return
        val type = StrictGenericDirectAttempt(typeTicket, typeDriver)
        val result = type.run(exactPayload = query, cancelled = custody::stopped,
            fence = fence(LocalSearchEntryCustody.Step.SEARCH_TYPE, typePolicy)) as? StrictGenericDirectAttempt.Result.Admitted ?: return
        if (result.effect == StrictGenericActionGate.Effect.VERIFIED_PROGRESS)
            custody.verified(LocalSearchEntryCustody.Step.SEARCH_TYPE)
    }

    companion object {
        private const val LOCAL_GOAL = "open search input"
    }
}
