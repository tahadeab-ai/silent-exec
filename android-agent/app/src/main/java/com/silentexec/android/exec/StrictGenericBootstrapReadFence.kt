package com.silentexec.android.exec

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unwired, local-only prerequisite for a future explicit-launch -> generic
 * planning handoff. APP_VISIBLE alone is not a safe planning surface.
 *
 * The caller must bind the unique selection and actual one-shot launch result
 * to the same live user approval, engine and protected checkpoint. It must
 * obtain both Ready values from the real strict active-window collector,
 * never a generic observer fallback or a fabricated/older snapshot. This
 * pure guard cannot prove provenance, durable handoff or authorization and
 * cannot dispatch or start inference. In particular the existing launch-only
 * orchestrator retires its checkpoint and returns; this guard is not a reason
 * to continue that finished task or invoke the legacy generic loop.
 */
internal class StrictGenericBootstrapReadFence(
    private val selection: ExplicitAppIdentityResult,
    private val hostPackage: String,
    private val launchOutcome: ExplicitAppLaunchDispatch.Outcome
) {
    private val used = AtomicBoolean(false)

    /** One planning snapshot proposal; future action admission must revalidate separately. */
    fun claimPlanningSnapshot(
        first: StrictGenericPlanningResult,
        fresh: StrictGenericPlanningResult,
        serviceConnected: Boolean,
        policyAndConsentCurrent: Boolean,
        checkpointCurrent: Boolean,
        cancelled: Boolean
    ): IndexedPlanningWindow? {
        if (!used.compareAndSet(false, true) || cancelled || !serviceConnected ||
            !policyAndConsentCurrent || !checkpointCurrent ||
            launchOutcome != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) return null
        val identity = (selection as? ExplicitAppIdentityResult.Candidate)?.identity ?: return null
        if (!ExplicitAppIdentitySelector.isAddressableIdentity(identity, hostPackage)) return null
        val planned = (first as? StrictGenericPlanningResult.Ready)?.planningWindow ?: return null
        val current = (fresh as? StrictGenericPlanningResult.Ready)?.planningWindow ?: return null
        // Equal data is required, but reusing the same result object is not
        // a fresh read. Object distinction alone still does not prove origin.
        if (first === fresh || planned != current || current.packageName != identity.packageName ||
            current.windowId < 0 || current.orientation !in 1..2 ||
            current.elements.isEmpty() || current.elements.size > TreeCompressor.MAX_AGENT_ELEMENTS ||
            current.elements.any { it.index <= 0 } ||
            current.elements.map { it.index }.distinct().size != current.elements.size) return null
        return current.copy(elements = java.util.Collections.unmodifiableList(current.elements.map { it.copy() }))
    }
}
