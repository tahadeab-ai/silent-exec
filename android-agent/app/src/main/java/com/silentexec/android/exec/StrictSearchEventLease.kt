package com.silentexec.android.exec

/**
 * Denial-only, ephemeral observed-event fence for ONE approved search mission.
 * Existing accessibility events are coalesced and app-controlled state events
 * are not active-window proof. No event can authorize an action. A separate
 * full strict observation must accept exactly the still-current generation.
 */
internal class StrictSearchEventLease(private val host: String, private val target: String) {
    private enum class Phase { HOST_ONLY, LAUNCH_GRANTED, TARGET_ACTIVE, VERIFIED_TERMINAL, CLOSED }
    enum class Event { STATE, CONTENT }
    private val seal = Any()
    internal class Proof internal constructor(private val seal: Any, private val generation: Long) {
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)
        /** A holder cannot extract issuer or generation to clone this proof. */
        internal fun consumeFor(expectedSeal: Any): Long? =
            if (used.compareAndSet(false, true) && seal === expectedSeal) generation else null
        override fun toString() = "StrictSearchEventProof(redacted)"
    }
    private var phase = Phase.HOST_ONLY
    private var generation = 0L
    private var acceptedGeneration = -1L
    private var targetStateSeen = false
    private var revoked = host.isBlank() || target.isBlank() || host == target

    @Synchronized
    fun isLive(): Boolean = !revoked && phase != Phase.CLOSED

    @Synchronized
    fun launchGranted(): Boolean {
        if (!isLive() || phase != Phase.HOST_ONLY) return false
        phase = Phase.LAUNCH_GRANTED
        dirty()
        return isLive()
    }

    /** The caller independently verified exact selected active app visibility. */
    @Synchronized
    fun targetVerified(): Boolean {
        if (!isLive() || phase != Phase.LAUNCH_GRANTED) return false
        phase = Phase.TARGET_ACTIVE
        dirty()
        return isLive()
    }

    @Synchronized
    fun observe(event: Event, eventPackage: String?, windowId: Int) {
        if (!isLive() || phase == Phase.VERIFIED_TERMINAL) return
        // Compare identity only; never retain the event, source or its text.
        val sameHost = eventPackage == host
        val sameTarget = eventPackage == target
        if (event == Event.STATE && (windowId < 0 || when (phase) {
                Phase.HOST_ONLY -> !sameHost
                Phase.LAUNCH_GRANTED -> (!sameHost && !sameTarget) || (sameHost && targetStateSeen)
                Phase.TARGET_ACTIVE -> !sameTarget
                Phase.VERIFIED_TERMINAL, Phase.CLOSED -> true
            })) {
            revoked = true
            return
        }
        if (event == Event.STATE && phase == Phase.LAUNCH_GRANTED && sameTarget)
            targetStateSeen = true
        // Content changes, including unrelated/inactive notifications, are
        // not transition evidence. Require a new independent strict proof.
        dirty()
    }

    private fun dirty() {
        if (generation == Long.MAX_VALUE) revoked = true
        else generation++
    }

    @Synchronized
    fun beginTargetProof(): Proof? =
        if (isLive() && phase == Phase.TARGET_ACTIVE) Proof(seal, generation) else null

    /** Called ONLY after a full strict active observation/revalidation. */
    @Synchronized
    fun acceptTargetProof(proof: Proof, packageName: String, windowId: Int): Boolean {
        val proofGeneration = proof.consumeFor(seal) ?: return false
        if (!isLive() || phase != Phase.TARGET_ACTIVE) return false
        if (packageName != target || windowId < 0) {
            revoked = true
            return false
        }
        if (proofGeneration != generation) return false
        acceptedGeneration = generation
        return true
    }

    @Synchronized
    fun cleanTarget(): Boolean =
        isLive() && phase == Phase.TARGET_ACTIVE && acceptedGeneration == generation

    /**
     * Final proof linearization: the exact TYPE readback already succeeded.
     * Called under the mission's engine lock before retirement, never before
     * an action. Later events cannot undo that observed effect; no more
     * reads/actions are allowed after sealing.
     */
    @Synchronized
    fun sealVerifiedTerminal(stillInstalled: () -> Boolean): Boolean {
        if (!cleanTarget()) return false
        // Service release/revoke closes the same lease BEFORE clearing its
        // slot. Recheck exact installed ownership while holding this lease
        // monitor; the predicate is atomic-only, never a Binder read.
        if (!runCatching { stillInstalled() }.getOrDefault(false)) {
            revoked = true
            return false
        }
        phase = Phase.VERIFIED_TERMINAL
        return true
    }

    @Synchronized
    fun close() {
        revoked = true
        phase = Phase.CLOSED
    }

    override fun toString() = "StrictSearchEventLease(redacted)"
}
