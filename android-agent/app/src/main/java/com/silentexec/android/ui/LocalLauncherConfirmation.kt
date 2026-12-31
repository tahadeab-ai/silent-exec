package com.silentexec.android.ui

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.LocalLauncherReviewStamp
import com.silentexec.android.exec.ExplicitAppIdentitySelector

/**
 * A current, Activity-owned snapshot; not saved state. The owner object must
 * be the actual Activity lifetime, never a retained ViewModel or session alone.
 * Nothing in this snapshot is suitable for a diagnostic or trace message.
 */
internal class LocalLauncherConfirmationScope(
    val owner: Any,
    val sessionId: String,
    val exactDraft: String,
    val source: InferenceSource,
    val mode: ExecutionMode,
    val fastPathEnabled: Boolean,
    val currentOwner: Boolean,
    val resumed: Boolean,
    val agentMode: Boolean,
    val historyReady: Boolean,
    val composerModeReviewed: Boolean,
    val attachmentsEmpty: Boolean,
    val runtimeIdle: Boolean,
    val checkpoint: Checkpoint,
    val serviceConnected: Boolean,
    val mutationRevision: Long = 0L
) {
    enum class Checkpoint { EMPTY, OCCUPIED, UNKNOWN }

    internal fun isEligible(): Boolean =
        currentOwner && resumed && mutationRevision >= 0L && mutationRevision < Long.MAX_VALUE &&
            sessionId.isNotBlank() && exactDraft.isNotBlank() &&
            source == InferenceSource.OFFLINE && mode == ExecutionMode.INTERACTIVE &&
            fastPathEnabled && agentMode && historyReady && composerModeReviewed &&
            attachmentsEmpty && runtimeIdle && checkpoint == Checkpoint.EMPTY && serviceConnected

    internal fun matchesOrigin(origin: LocalLauncherConfirmationScope): Boolean =
        isEligible() && owner === origin.owner && sessionId == origin.sessionId &&
            exactDraft == origin.exactDraft && source == origin.source && mode == origin.mode &&
            fastPathEnabled == origin.fastPathEnabled && mutationRevision == origin.mutationRevision

    override fun toString() = "LocalLauncherConfirmationScope(redacted)"
}

/**
 * A package-list choice only edits the current draft. The caller owns the
 * exact dialog/focus fence and must invalidate its review synchronously.
 * No LocalLauncherConfirmation is issued here; a new Send is mandatory.
 */
internal fun currentLocalPackageDraftChoice(
    origin: LocalLauncherConfirmationScope,
    current: LocalLauncherConfirmationScope,
    selectedPackage: String,
    offeredPackages: List<String>,
    exactDialogFocused: Boolean,
    openedAtMs: Long,
    nowMs: Long
): String? =
    if (exactDialogFocused && openedAtMs >= 0L && nowMs >= openedAtMs &&
        nowMs - openedAtMs < LocalLauncherConfirmation.CONFIRM_WINDOW_MS &&
        current.matchesOrigin(origin))
        ExplicitAppIdentitySelector.draftForPackageChoice(selectedPackage, offeredPackages)
    else null

/**
 * One ephemeral selected-launch consent, independent of Android, IO or dispatch.
 *
 * The Activity owns a single instance and exact dialog identity. It must call
 * cancel on pause, destruction, scope mutation or replacement; it must not save
 * this instance or restore it through a ViewModel/Bundle. Snapshot/focus
 * booleans come from the live owner, not from the original dialog. Approval
 * does not launch anything and is not transferable to another app candidate.
 */
internal class LocalLauncherConfirmation private constructor(
    origin: LocalLauncherConfirmationScope,
    stamp: LocalLauncherReviewStamp,
    private val createdAtMs: Long
) {
    companion object {
        internal const val CONFIRM_WINDOW_MS = 120_000L
        internal const val RETURN_FOCUS_WINDOW_MS = 2_000L

        /**
         * Only a currently focused Activity hosting the exact editable draft
         * may open a dialog. Stamp contains the exact reviewed component,
         * install/signing identity and the bounded label shown to the user.
         */
        fun begin(
            scope: LocalLauncherConfirmationScope,
            stamp: LocalLauncherReviewStamp,
            hostFocused: Boolean,
            nowMs: Long
        ): LocalLauncherConfirmation? =
            if (!scope.isEligible() || !hostFocused || nowMs < 0L ||
                stamp.identity.packageName.isBlank() || stamp.identity.activityName.isBlank() ||
                stamp.displayedLabel.isBlank()) null
            else LocalLauncherConfirmation(scope, stamp, nowMs)
    }

    sealed interface AfterDismiss {
        object WaitingForHost : AfterDismiss
        object Rejected : AfterDismiss

        class Consumed internal constructor(val stamp: LocalLauncherReviewStamp) : AfterDismiss {
            override fun toString() = "LocalLauncherConfirmation.Consumed(redacted)"
        }
    }

    private enum class Phase { DIALOG, APPROVED, DISMISSED, TERMINAL }

    private var origin: LocalLauncherConfirmationScope? = origin
    private var stamp: LocalLauncherReviewStamp? = stamp
    private var phase = Phase.DIALOG
    private var approvedAtMs = -1L
    private var lastObservedAtMs = createdAtMs

    private fun within(nowMs: Long, startMs: Long, windowMs: Long): Boolean =
        startMs >= 0L && nowMs >= lastObservedAtMs && nowMs >= startMs && nowMs - startMs < windowMs

    private fun currentScopeMatches(scope: LocalLauncherConfirmationScope): Boolean =
        origin?.let { scope.matchesOrigin(it) } == true

    /**
     * Explicit positive dialog action only. dialogFocused includes the caller's
     * exact dialog-instance check; the Activity itself may not have focus yet.
     * No duplicate positive click can refresh the admission time.
     */
    @Synchronized
    fun approve(scope: LocalLauncherConfirmationScope, dialogFocused: Boolean, nowMs: Long): Boolean {
        if (phase != Phase.DIALOG) return false
        if (!dialogFocused || !currentScopeMatches(scope) ||
            !within(nowMs, createdAtMs, CONFIRM_WINDOW_MS)) {
            terminate()
            return false
        }
        approvedAtMs = nowMs
        lastObservedAtMs = nowMs
        phase = Phase.APPROVED
        return true
    }

    /**
     * Exact dialog onDismiss callback. A Back/Cancel/outside dismissal without
     * approval is terminal. Only an approved dismissal schedules host-focus
     * validation, within the original bounded window; it does not dispatch.
     */
    @Synchronized
    fun onDialogDismissed(nowMs: Long): Boolean {
        if (phase != Phase.APPROVED || !within(nowMs, approvedAtMs, RETURN_FOCUS_WINDOW_MS)) {
            terminate()
            return false
        }
        lastObservedAtMs = nowMs
        phase = Phase.DISMISSED
        return true
    }

    /**
     * Poll only after the same dialog dismissed. Caller re-resolves the exact
     * candidate when the original host is focused, then passes a fresh scope
     * and monotonic time sampled after lookup. A null identity on a focused
     * host means unavailable/ambiguous, never permission to fall back.
     */
    @Synchronized
    fun consumeAfterDismiss(
        scope: LocalLauncherConfirmationScope,
        hostFocused: Boolean,
        freshlySelectedStamp: LocalLauncherReviewStamp?,
        nowMs: Long
    ): AfterDismiss {
        if (phase != Phase.DISMISSED || !currentScopeMatches(scope) ||
            !within(nowMs, approvedAtMs, RETURN_FOCUS_WINDOW_MS)) {
            terminate()
            return AfterDismiss.Rejected
        }
        lastObservedAtMs = nowMs
        if (!hostFocused) return AfterDismiss.WaitingForHost
        val selected = stamp
        if (selected == null || freshlySelectedStamp != selected) {
            terminate()
            return AfterDismiss.Rejected
        }
        terminate()
        return AfterDismiss.Consumed(selected)
    }

    @Synchronized
    fun cancel() {
        terminate()
    }

    // Terminal paths promptly release the owner, draft, label and identity.
    // No Android callback, model inference, persistence or launch in this class.
    private fun terminate() {
        phase = Phase.TERMINAL
        origin = null
        stamp = null
        approvedAtMs = -1L
        lastObservedAtMs = -1L
    }

    override fun toString() = "LocalLauncherConfirmation(redacted)"
}


/**
 * Activity-local, irreversible focus/mutation fence for a single proposal.
 * Input events call invalidate synchronously; equality of a later snapshot
 * must never revive consent after an away-and-back mutation. The one expected
 * host-to-own-dialog transfer and bounded return after explicit approval are
 * the only focus exceptions.
 */
internal class LocalLauncherReviewFocusFence {
    private enum class Phase { LOOKUP_HOST, OWN_DIALOG, WAITING_FOR_HOST, HOST_REGAINED, TERMINAL }

    private var phase = Phase.LOOKUP_HOST
    private var hostLostToDialog = false
    private var ownDialogFocused = false

    @Synchronized
    fun beginOwnDialog(): Boolean {
        if (phase != Phase.LOOKUP_HOST) return false
        phase = Phase.OWN_DIALOG
        return true
    }

    /** Called synchronously by the actual host Activity window callback. */
    @Synchronized
    fun hostFocusChanged(focused: Boolean): Boolean = when (phase) {
        Phase.LOOKUP_HOST -> if (focused) true else reject()
        Phase.OWN_DIALOG -> {
            if (!focused) {
                hostLostToDialog = true
                true
            } else if (hostLostToDialog) reject() else true
        }
        Phase.WAITING_FOR_HOST -> {
            if (focused) phase = Phase.HOST_REGAINED
            true
        }
        Phase.HOST_REGAINED -> if (focused) true else reject()
        Phase.TERMINAL -> false
    }

    /** Called by the exact shown dialog decor's window-focus listener. */
    @Synchronized
    fun ownDialogFocusChanged(focused: Boolean): Boolean = when (phase) {
        Phase.OWN_DIALOG -> {
            if (focused) {
                ownDialogFocused = true
                true
            } else if (ownDialogFocused) reject() else true
        }
        // Intentional dismissal after explicit positive approval may emit the
        // old dialog's loss before or after the host regains its own focus.
        Phase.WAITING_FOR_HOST, Phase.HOST_REGAINED -> true
        Phase.LOOKUP_HOST, Phase.TERMINAL -> reject()
    }

    @Synchronized
    fun approveOwnDialog(focused: Boolean): Boolean {
        if (phase != Phase.OWN_DIALOG || !focused || !ownDialogFocused) return reject()
        phase = Phase.WAITING_FOR_HOST
        return true
    }

    @Synchronized
    fun isHostRegained(): Boolean = phase == Phase.HOST_REGAINED

    /** Any unrelated user/scope mutation or lifecycle cancellation is terminal. */
    @Synchronized
    fun invalidate() {
        phase = Phase.TERMINAL
    }

    private fun reject(): Boolean {
        phase = Phase.TERMINAL
        return false
    }
}
