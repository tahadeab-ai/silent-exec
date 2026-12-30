package com.silentexec.android.exec

import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Target picker for a fresh user-authored local task. No grammar for app names,
 * canned commands, prompt generation, network, logging or persisted catalog.
 * The caller owns the actual user gesture, Activity/session and draft revision.
 */
internal class GenericBootstrapRequest(
    val goal: String,
    val freshUserSend: Boolean,
    val offline: Boolean,
    val interactive: Boolean,
    val serviceConnected: Boolean,
    val checkpointEmpty: Boolean,
    val localPickerApproved: Boolean
) {
    fun eligible(): Boolean = freshUserSend && offline && interactive && serviceConnected &&
        checkpointEmpty && localPickerApproved && goal.trim().isNotEmpty() &&
        goal.trim().length <= 240 && goal.none { Character.isISOControl(it) && it !in "\n\r\t" }

    override fun toString() = "GenericBootstrapRequest(redacted)"
}

/** Row ID is a local picker capability only, not a model authorization. */
internal data class GenericBootstrapTarget(
    val id: Int,
    val identity: LocalLauncherIdentity,
    val displayedLabel: String
) {
    override fun toString() = "GenericBootstrapTarget(redacted)"
}

/**
 * Ephemeral full eligible launcher snapshot. Duplicate labels are supported but
 * exact component duplicates are not silently coalesced. Present the label AND
 * exact package/component in the user's picker. Never send these rows to a
 * remote model, logs or telemetry.
 */
internal class GenericBootstrapCatalog private constructor(
    private val request: GenericBootstrapRequest,
    rows: List<GenericBootstrapTarget>
) {
    private val used = AtomicBoolean(false)
    val targets: List<GenericBootstrapTarget> = Collections.unmodifiableList(rows.toList())

    /**
     * Only the exact human-selected row may consume this catalog. This is a
     * proposal, not dispatch authority. An invalid/expired attempt consumes it
     * too, so a stale dialog cannot be reused.
     */
    fun select(
        id: Int,
        currentRequest: GenericBootstrapRequest,
        ownerScopeCurrent: Boolean,
        explicitUserChoice: Boolean
    ): GenericBootstrapSelection? {
        if (!used.compareAndSet(false, true) || !ownerScopeCurrent || !explicitUserChoice ||
            currentRequest !== request || !request.eligible()) return null
        val row = targets.singleOrNull { it.id == id } ?: return null
        return GenericBootstrapSelection(request, row)
    }

    fun cancel() { used.set(true) }

    override fun toString() = "GenericBootstrapCatalog(redacted)"

    companion object {
        fun create(
            request: GenericBootstrapRequest,
            hostPackage: String,
            snapshotComplete: Boolean,
            candidates: List<LocalLauncherCandidate>
        ): GenericBootstrapCatalog? {
            if (!request.eligible() || !snapshotComplete ||
                candidates.size > LocalLauncherMetadataMapper.MAX_ROWS) return null
            // A repeated component with contradictory metadata rejects the
            // complete catalog; never turn ambiguous metadata into uniqueness.
            if (candidates.map { it.packageName to it.activityName }.toSet().size != candidates.size) return null
            val admitted = candidates.filter { eligibleRow(it, hostPackage) }.sortedWith(
                compareBy<LocalLauncherCandidate>({ it.packageName }, { it.activityName })
            )
            return GenericBootstrapCatalog(request, admitted.mapIndexed { index, row ->
                GenericBootstrapTarget(index + 1, LocalLauncherIdentity(row.packageName, row.activityName), row.label)
            })
        }

        internal fun eligibleRow(row: LocalLauncherCandidate, hostPackage: String): Boolean =
            ExplicitAppIdentitySelector.isAddressableIdentity(
                LocalLauncherIdentity(row.packageName, row.activityName), hostPackage
            ) && row.label.isNotBlank() && row.label.length <= 256 && row.label.none { c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT.toInt() ||
                    Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
                    Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt()
            } && row.launcher && row.currentProfile && row.applicationEnabled &&
                row.activityEnabled && row.exported && !row.suspended && !row.requiresPermission
    }
}

/**
 * Exact original task and reviewed target retained separately. A compound task
 * is not converted into a synthetic whole-app launch string.
 */
internal class GenericBootstrapSelection internal constructor(
    private val request: GenericBootstrapRequest,
    val target: GenericBootstrapTarget
) {
    private val used = AtomicBoolean(false)
    val goal: String get() = request.goal
    internal fun eligibility() = request.eligible()

    /** Once consumed, this proposal can never be replayed or wrapped again. */
    internal fun consumeForLaunch() = used.compareAndSet(false, true) && eligibility()

    override fun toString() = "GenericBootstrapSelection(redacted)"
}

/**
 * Initial launch is only a phase transition, NEVER task completion. The
 * caller must capture a LocalLauncherReviewStamp, obtain exact approval, own
 * the durable checkpoint/Stop fence and use the strict external collector.
 * No legacy observer or arbitrary fallback can be used on this path.
 *
 * The host scope is captured by the driver's verified host-window fence. The
 * caller's consent may legitimately stop being host-focused after launch;
 * continuation is independently gated by the active external target.
 */
internal class GenericAgentBootstrap(
    private val selected: GenericBootstrapSelection,
    private val reviewed: LocalLauncherReviewStamp,
    private val hostPackage: String
) {
    sealed interface Result {
        data object RejectedBeforeDispatch : Result
        /** Any attempt/admitted launch may have left an effect; no replay. */
        data object ReviewRequired : Result
        class ReadyForPlanning internal constructor(
            val goal: String,
            val target: LocalLauncherIdentity,
            val frame: StrictGenericPlanningResult.Ready
        ) : Result {
            override fun toString() = "ReadyForPlanning(redacted)"
        }
    }

    fun run(
        driver: ExplicitAppLaunchDispatch.Driver,
        claimAdmission: (LocalLauncherReviewStamp, String) -> Boolean,
        cancelled: () -> Boolean,
        observeStrict: () -> StrictGenericPlanningResult
    ): Result {
        if (!selected.consumeForLaunch()) return Result.ReviewRequired
        if (reviewed.identity != selected.target.identity ||
            reviewed.displayedLabel != selected.target.displayedLabel || !reviewed.valid()) {
            return Result.RejectedBeforeDispatch
        }
        fun stopped(): Boolean = try { cancelled() || Thread.currentThread().isInterrupted }
        catch (_: Exception) { true }
        if (stopped()) return Result.RejectedBeforeDispatch
        val outcome = ExplicitAppLaunchDispatch(reviewed.identity, hostPackage).run(
            driver = driver,
            claimAdmission = { identity ->
                identity == reviewed.identity && !stopped() &&
                    claimAdmission(reviewed, selected.goal)
            },
            cancelled = ::stopped
        )
        when (outcome) {
            ExplicitAppLaunchDispatch.Outcome.NOT_ELIGIBLE,
            ExplicitAppLaunchDispatch.Outcome.ALREADY_USED,
            ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
            ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH -> return Result.RejectedBeforeDispatch
            ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
            ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED -> return Result.ReviewRequired
            ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE -> Unit
        }
        if (stopped()) return Result.ReviewRequired
        val strict = try { observeStrict() as? StrictGenericPlanningResult.Ready }
        catch (_: Exception) { null }
        if (strict == null) return Result.ReviewRequired
        val frame = strict.planningWindow
        if (stopped() || frame.packageName != reviewed.identity.packageName ||
            frame.windowId < 0 || frame.orientation !in 1..2 || !frame.foldChildLabels ||
            frame.elements.isEmpty()) return Result.ReviewRequired
        return Result.ReadyForPlanning(selected.goal, reviewed.identity, strict)
    }
}
