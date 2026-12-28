package com.silentexec.android.exec

import com.silentexec.android.BuildConfig
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated x86 debug acceptance only. Holds fixed categories of the latest
 * actual mission in process memory, never logs or persists anything. Each
 * mission writes its own recorder; a stale worker cannot overwrite the
 * current recorder. Read only after the worker's terminal result.
 */
internal object LocalSearchMissionFixtureDiagnostics {
    enum class Stage {
        CREATED, START_DENIED, START_ADMITTED, WORKER_ENTERED, START_MISSING, START_EXPIRED,
        SERVICE_MISSING, START_SCOPE_DENIED, LAUNCH_POLICY_DENIED, LEASE_INSTALL_DENIED,
        RESERVATION_DENIED, RESERVED, LAUNCH_RESULT, TARGET_LEASE_DENIED, LAUNCH_VERIFICATION_DENIED,
        CLICK_STAMP_OR_OWNER_DENIED, CLICK_FRAME, CLICK_FRAME_DENIED, CLICK_MARKER_DENIED, CLICK_BINDING_DENIED,
        CLICK_POLICY_OR_OWNER_DENIED, CLICK_TICKET_DENIED, CLICK_DRIVER_DENIED, CLICK_RESULT,
        CLICK_VERIFICATION_DENIED, CONTINUATION_DENIED, TYPE_STAMP_OR_OWNER_DENIED, TYPE_FRAME,
        TYPE_FRAME_DENIED, TYPE_FIELD_DENIED, TYPE_POLICY_OR_OWNER_DENIED, TYPE_TICKET_DENIED,
        TYPE_DRIVER_DENIED, TYPE_RESULT, TYPE_VERIFICATION_DENIED, TYPE_VERIFIED, EXCEPTION
    }
    enum class ReadDenial { OWNER_OR_SERVICE, LEASE_PROOF, STRICT_UNAVAILABLE, LEASE_GENERATION,
        FINAL_OWNER_OR_DIRTY, ACTIVE_IDENTITY, GEOMETRY_WITNESS, GEOMETRY_CONTINUITY }
    enum class FenceOutcome { SELECTED_DENIED, POLICY_DENIED, STAMP_OR_OWNER_DENIED, SERVICE_DENIED,
        HOST_DENIED, LEASE_DIRTY, OWNER_DENIED, CLAIM_DENIED, LEASE_PHASE_DENIED, CLAIM_GRANTED }
    enum class DirectOutcome { NO_DISPATCH, ALREADY_USED, VERIFIED, UNCERTAIN_RECEIPT_NOT_CONSUMED, UNCERTAIN_RECEIPT_CONSUMED }

    enum class OverlayTransition { SHOW_QUEUED, SHOW_EXECUTED, WINDOW_ADDED,
        BACKGROUND_QUEUED, BACKGROUND_EXECUTED, VISIBILITY_VISIBLE, VISIBILITY_GONE }
    data class OverlaySnapshot(val showQueued: Boolean, val showExecuted: Boolean, val windowAdded: Boolean,
        val backgroundQueued: Boolean, val backgroundExecuted: Boolean, val visibilityVisible: Boolean,
        val visibilityGone: Boolean)

    data class Snapshot(
        val stage: Stage,
        val launch: ExplicitAppLaunchDispatch.Outcome?,
        val readDenial: ReadDenial?,
        val strictDenial: StrictGenericPlanningResult.Denial?,
        val strictStage: StrictGenericPlanningResult.FailureStage?,
        val fenceStep: LocalSearchEntryCustody.Step?,
        val fenceOutcome: FenceOutcome?,
        val click: DirectOutcome?,
        val type: DirectOutcome?,
        val clickPrepareReason: StrictGenericDirectDiagnostic?,
        val clickPrepareStage: StrictGenericDirectDiagnostic?,
        val clickPrepareProgress: StrictGenericDirectDiagnostic?,
        val clickRunner: StrictGenericDirectAttempt.Diagnostic?,
        val clickPost: StrictGenericDirectDiagnostic?,
        val clickPostRetryEntered: Boolean,
        val clickQuietEntered: Boolean,
        val clickQuietState: StrictGenericDirectDiagnostic?,
        val clickQuietElapsed: StrictGenericDirectDiagnostic?,
        val clickQuietGap: StrictGenericDirectDiagnostic?,
        val clickQuietChurn: StrictGenericDirectDiagnostic?,
        val typePrepareReason: StrictGenericDirectDiagnostic?,
        val typePrepareStage: StrictGenericDirectDiagnostic?,
        val typePrepareProgress: StrictGenericDirectDiagnostic?,
        val typeRunner: StrictGenericDirectAttempt.Diagnostic?,
        val typeAction: StrictGenericDirectDiagnostic?,
        val typePostRead: StrictGenericDirectDiagnostic?,
        val typePostReadReason: StrictGenericDirectDiagnostic?,
        val typePostReadStage: StrictGenericDirectDiagnostic?,
        val typePostReproof: StrictGenericDirectDiagnostic?,
        val typePostReadback: StrictGenericDirectDiagnostic?,
        val typePostTerminal: StrictGenericDirectDiagnostic?,
        val typePostRetryEntered: Boolean,
        val typeQuietEntered: Boolean,
        val typeQuietState: StrictGenericDirectDiagnostic?,
        val typeQuietElapsed: StrictGenericDirectDiagnostic?,
        val typeQuietGap: StrictGenericDirectDiagnostic?,
        val typeQuietChurn: StrictGenericDirectDiagnostic?,
        val lease: StrictSearchEventLease.FixtureSnapshot?,
        val overlay: OverlaySnapshot,
        val terminal: LocalSearchEntryCustody.Outcome?,
        val exceptionAt: Stage?
    )
    class Recorder internal constructor() {
        @Volatile var stage: Stage = Stage.CREATED
        @Volatile var launch: ExplicitAppLaunchDispatch.Outcome? = null
        @Volatile var readDenial: ReadDenial? = null
        @Volatile var strictDenial: StrictGenericPlanningResult.Denial? = null
        @Volatile var strictStage: StrictGenericPlanningResult.FailureStage? = null
        @Volatile var fenceStep: LocalSearchEntryCustody.Step? = null
        @Volatile var fenceOutcome: FenceOutcome? = null
        @Volatile var click: DirectOutcome? = null
        @Volatile var type: DirectOutcome? = null
        // Distinct slots: strict read reason and failure stage, driver
        // progress and runner outcome cannot overwrite each other's evidence.
        @Volatile private var clickPrepareReason: StrictGenericDirectDiagnostic? = null
        @Volatile private var clickPrepareStage: StrictGenericDirectDiagnostic? = null
        @Volatile private var clickPrepareProgress: StrictGenericDirectDiagnostic? = null
        @Volatile var clickRunner: StrictGenericDirectAttempt.Diagnostic? = null
        @Volatile private var clickPost: StrictGenericDirectDiagnostic? = null
        @Volatile private var clickPostRetryEntered = false
        @Volatile private var clickQuietEntered = false
        @Volatile private var clickQuietState: StrictGenericDirectDiagnostic? = null
        @Volatile private var clickQuietElapsed: StrictGenericDirectDiagnostic? = null
        @Volatile private var clickQuietGap: StrictGenericDirectDiagnostic? = null
        @Volatile private var clickQuietChurn: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePrepareReason: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePrepareStage: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePrepareProgress: StrictGenericDirectDiagnostic? = null
        @Volatile var typeRunner: StrictGenericDirectAttempt.Diagnostic? = null
        @Volatile private var typeAction: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostRead: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostReadReason: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostReadStage: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostReproof: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostReadback: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostTerminal: StrictGenericDirectDiagnostic? = null
        @Volatile private var typePostRetryEntered = false
        @Volatile private var typeQuietEntered = false
        @Volatile private var typeQuietState: StrictGenericDirectDiagnostic? = null
        @Volatile private var typeQuietElapsed: StrictGenericDirectDiagnostic? = null
        @Volatile private var typeQuietGap: StrictGenericDirectDiagnostic? = null
        @Volatile private var typeQuietChurn: StrictGenericDirectDiagnostic? = null

        fun recordPrepare(click: Boolean, value: StrictGenericDirectDiagnostic) {
            // Classify only the fixed enum categories from the actual driver.
            when {
                value.name.startsWith("TYPE_ACTION_") -> if (!click) typeAction = value
                value.name.startsWith("TYPE_POST_READ_REASON_") -> if (!click) typePostReadReason = value
                value.name.startsWith("TYPE_POST_READ_STAGE_") -> if (!click) typePostReadStage = value
                value.name.startsWith("TYPE_POST_READ_") -> if (!click) typePostRead = value
                value.name.startsWith("TYPE_POST_REPROOF_") -> if (!click) typePostReproof = value
                value.name.startsWith("TYPE_POST_READBACK_") -> if (!click) typePostReadback = value
                value.name.startsWith("TYPE_POST_RETRY_QUIET_ELAPSED_") -> if (!click) typeQuietElapsed = value
                value.name.startsWith("TYPE_POST_RETRY_QUIET_GAP_") -> if (!click) typeQuietGap = value
                value.name.startsWith("TYPE_POST_RETRY_QUIET_CHURN_") -> if (!click) typeQuietChurn = value
                value == StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_ENTERED -> if (!click) typeQuietEntered = true
                value.name.startsWith("TYPE_POST_RETRY_QUIET_") &&
                    value != StrictGenericDirectDiagnostic.TYPE_POST_RETRY_QUIET_DENIED -> if (!click) typeQuietState = value
                value == StrictGenericDirectDiagnostic.TYPE_POST_RETRY_ENTERED -> if (!click) typePostRetryEntered = true
                value.name.startsWith("TYPE_POST_") -> if (!click) typePostTerminal = value
                value.name.startsWith("POST_RETRY_QUIET_ELAPSED_") -> if (click) clickQuietElapsed = value
                value.name.startsWith("POST_RETRY_QUIET_GAP_") -> if (click) clickQuietGap = value
                value.name.startsWith("POST_RETRY_QUIET_CHURN_") -> if (click) clickQuietChurn = value
                value == StrictGenericDirectDiagnostic.POST_RETRY_QUIET_ENTERED -> if (click) clickQuietEntered = true
                value.name.startsWith("POST_RETRY_QUIET_") &&
                    value != StrictGenericDirectDiagnostic.POST_RETRY_QUIET_DENIED -> if (click) clickQuietState = value
                value.name.startsWith("POST_") -> {
                    // Only the gated marked CLICK emits postcondition status.
                    if (click) {
                        if (value == StrictGenericDirectDiagnostic.POST_RETRY_ENTERED) clickPostRetryEntered = true
                        else clickPost = value
                    }
                }
                value.name.startsWith("PREPARE_STAGE_") -> {
                    if (click) clickPrepareStage = value else typePrepareStage = value
                }
                value == StrictGenericDirectDiagnostic.PREPARE_ENTERED ||
                    value == StrictGenericDirectDiagnostic.PREPARE_READY -> {
                    if (click) clickPrepareProgress = value else typePrepareProgress = value
                }
                else -> {
                    if (click) clickPrepareReason = value else typePrepareReason = value
                }
            }
        }
        private val overlayBits = java.util.concurrent.atomic.AtomicInteger(0)
        fun recordOverlay(change: OverlayTransition) {
            overlayBits.getAndUpdate { it or (1 shl change.ordinal) }
        }
        fun overlaySnapshot(): OverlaySnapshot {
            val bits = overlayBits.get()
            fun seen(change: OverlayTransition) = bits and (1 shl change.ordinal) != 0
            return OverlaySnapshot(seen(OverlayTransition.SHOW_QUEUED), seen(OverlayTransition.SHOW_EXECUTED),
                seen(OverlayTransition.WINDOW_ADDED), seen(OverlayTransition.BACKGROUND_QUEUED),
                seen(OverlayTransition.BACKGROUND_EXECUTED), seen(OverlayTransition.VISIBILITY_VISIBLE),
                seen(OverlayTransition.VISIBILITY_GONE))
        }
        @Volatile var lease: StrictSearchEventLease.FixtureSnapshot? = null
        @Volatile var terminal: LocalSearchEntryCustody.Outcome? = null
        @Volatile var exceptionAt: Stage? = null
        fun snapshot() = Snapshot(stage, launch, readDenial, strictDenial, strictStage,
            fenceStep, fenceOutcome, click, type,
            clickPrepareReason, clickPrepareStage, clickPrepareProgress, clickRunner, clickPost, clickPostRetryEntered,
            clickQuietEntered, clickQuietState, clickQuietElapsed, clickQuietGap, clickQuietChurn,
            typePrepareReason, typePrepareStage, typePrepareProgress, typeRunner,
            typeAction, typePostRead, typePostReadReason, typePostReadStage,
            typePostReproof, typePostReadback, typePostTerminal,
            typePostRetryEntered, typeQuietEntered, typeQuietState, typeQuietElapsed, typeQuietGap, typeQuietChurn,
            lease, overlaySnapshot(), terminal, exceptionAt)
    }

    private val latest = AtomicReference<Recorder?>(null)
    fun begin(): Recorder? =
        if (BuildConfig.DEBUG && BuildConfig.LOCAL_SEARCH_ENTRY_FIXTURE)
            Recorder().also { latest.set(it) } else null
    fun snapshot(): Snapshot? =
        if (BuildConfig.DEBUG && BuildConfig.LOCAL_SEARCH_ENTRY_FIXTURE) latest.get()?.snapshot() else null

    /** A consumed receipt is NOT proof that an Android action was issued. */
    fun directOutcome(result: StrictGenericDirectAttempt.Result): DirectOutcome = when (result) {
        StrictGenericDirectAttempt.Result.NoDispatch -> DirectOutcome.NO_DISPATCH
        StrictGenericDirectAttempt.Result.AlreadyInvoked -> DirectOutcome.ALREADY_USED
        is StrictGenericDirectAttempt.Result.Admitted -> when {
            result.effect == StrictGenericActionGate.Effect.VERIFIED_PROGRESS -> DirectOutcome.VERIFIED
            result.receipt.wasDirectConsumed() -> DirectOutcome.UNCERTAIN_RECEIPT_CONSUMED
            else -> DirectOutcome.UNCERTAIN_RECEIPT_NOT_CONSUMED
        }
    }
}
