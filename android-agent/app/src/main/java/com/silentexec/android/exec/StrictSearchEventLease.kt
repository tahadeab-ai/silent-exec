package com.silentexec.android.exec

/**
 * Denial-only, ephemeral observed-event fence for ONE approved search mission.
 * Existing accessibility events are coalesced and app-controlled state events
 * are not active-window proof. No event can authorize an action. A separate
 * full strict observation must accept exactly the still-current generation.
 */
internal class StrictSearchEventLease(private val host: String, private val target: String,
                                     private val fixtureDiagnostics: Boolean = false,
                                     private val fixtureOverlay: (() -> LocalSearchMissionFixtureDiagnostics.OverlaySnapshot)? = null) {
    internal enum class Phase { HOST_ONLY, LAUNCH_GRANTED, TARGET_ACTIVE, VERIFIED_TERMINAL, CLOSED }
    enum class Event { STATE, CONTENT }
    enum class EventCategory { NONE, HOST_STATE, TARGET_STATE, FOREIGN_STATE, UNKNOWN_STATE, CONTENT }
    enum class EventWindowRelation { NONE, HOST_SAME, HOST_DIFFERENT, HOST_UNPROVEN,
        TARGET_SAME, TARGET_DIFFERENT, TARGET_UNPROVEN, FOREIGN_OR_INVALID }
    enum class Denial { NONE, WRONG_PHASE, UNKNOWN_STATE, FOREIGN_STATE, UNEXPECTED_HOST, UNEXPECTED_TARGET,
        PROOF_NOT_ISSUED, DIRTY_GENERATION, WRONG_ACTIVE, SLOT_NOT_CURRENT, CLOSED }
    data class FixtureSnapshot(val phase: Phase, val lastEvent: EventCategory, val lastDenial: Denial,
                               val dirty: Boolean, val revoked: Boolean,
                               val eventWindowRelation: EventWindowRelation,
                               val overlayAtEvent: LocalSearchMissionFixtureDiagnostics.OverlaySnapshot?)
    private var diagnosticEvent = EventCategory.NONE
    private var diagnosticDenial = Denial.NONE
    // Ephemeral comparison operands only; never included in diagnostics.
    // Host is from the actual final safeHostWindow, target only from a
    // successful independent strict active proof (not a delivered event).
    private var fixtureHostWindow: Int? = null
    private var fixtureTargetWindow: Int? = null
    private var diagnosticWindowRelation = EventWindowRelation.NONE
    private var diagnosticOverlayAtEvent: LocalSearchMissionFixtureDiagnostics.OverlaySnapshot? = null

    @Synchronized
    fun fixtureProvenHostWindow(windowId: Int) {
        if (fixtureDiagnostics && isLive() && phase == Phase.HOST_ONLY && windowId >= 0)
            fixtureHostWindow = windowId
    }

    // Called by the service OUTSIDE the lease monitor. It reads only this
    // mission's fixed recorder flags, not UI/Binder/window metadata.
    fun fixtureOverlayAtEvent(): LocalSearchMissionFixtureDiagnostics.OverlaySnapshot? =
        if (fixtureDiagnostics) runCatching { fixtureOverlay?.invoke() }.getOrNull() else null
    private fun diagnostic(reason: Denial) {
        if (fixtureDiagnostics && !revoked) diagnosticDenial = reason
    }
    @Synchronized
    fun fixtureSnapshot(): FixtureSnapshot? =
        if (fixtureDiagnostics) FixtureSnapshot(phase, diagnosticEvent, diagnosticDenial,
            acceptedGeneration != generation, revoked, diagnosticWindowRelation,
            diagnosticOverlayAtEvent) else null
    private val seal = Any()
    internal class Proof internal constructor(private val seal: Any, private val generation: Long,
                                              private val retryWindow: Int? = null) {
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)
        /** A holder cannot extract issuer or generation to clone this proof. */
        internal fun consumeFor(expectedSeal: Any, windowId: Int? = null): Long? =
            if (used.compareAndSet(false, true) && seal === expectedSeal &&
                (retryWindow == null || retryWindow == windowId)) generation else null
        override fun toString() = "StrictSearchEventProof(redacted)"
    }
    private var phase = Phase.HOST_ONLY
    private var generation = 0L
    private var acceptedGeneration = -1L
    private var targetStateSeen = false
    // Policy state (not fixture diagnostics). Compare only delivered event
    // categories and exact target window within this ephemeral lease.
    private var lastContaminantGeneration = -1L
    private var lastTargetContentGeneration = -1L
    private var lastDifferentTargetContentGeneration = -1L
    private var lastTargetContentWindow: Int? = null
    private val postRetrySeal = Any()
    private var clickPostRetryIssued = false
    private var pendingPostRetry: PendingPostRetry? = null

    /** Opaque diagnostic-free observation of one delivered generation. */
    internal class QuietGeneration internal constructor(private val issuer: Any, private val generation: Long) {
        internal fun matches(expectedIssuer: Any, currentGeneration: Long): Boolean =
            issuer === expectedIssuer && generation == currentGeneration
        override fun toString() = "StrictSearchQuietGeneration(redacted)"
    }
    private class PendingPostRetry(val permit: PostRetryPermit, val originalGeneration: Long, val windowId: Int) {
        var quiet: QuietGeneration? = null
    }

    internal class PostRetryPermit internal constructor(
        private val issuer: Any, private val originalGeneration: Long, private val windowId: Int
    ) {
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun isUnusedFor(expected: Any): Boolean = issuer === expected && !used.get()
        internal fun consumeFor(expected: Any): Pair<Long, Int>? =
            if (used.compareAndSet(false, true) && issuer === expected) originalGeneration to windowId else null
        override fun toString() = "StrictSearchPostRetryPermit(redacted)"
    }
    sealed interface PostProofResult {
        data object Accepted : PostProofResult
        data object Denied : PostProofResult
        class RetryEligible internal constructor(val permit: PostRetryPermit) : PostProofResult
    }
    // Separate TYPE postcondition custody. It cannot reuse a generic proof
    // or the CLICK permit/token, and retains only this mission's exact
    // already-begun/direct-consumed receipt and owner until lease close.
    private val typePostSeal = Any()
    private var typePostStarted = false
    private var typePostAccepted = false
    private var typeRetryIssued = false
    private var typePostState: TypePostState? = null
    private var pendingTypeRetry: PendingTypeRetry? = null

    internal class TypePostContext internal constructor(private val issuer: Any) {
        internal fun issuedBy(expected: Any): Boolean = issuer === expected
        override fun toString() = "StrictSearchTypeContext(redacted)"
    }
    private class TypePostState(val context: TypePostContext, val owner: Any,
                                val receipt: StrictGenericActionGate.AttemptReceipt,
                                val expected: StrictGenericWindowIdentity)
    internal class TypePostProof internal constructor(private val issuer: Any, private val context: TypePostContext,
                                                       private val generation: Long, private val retry: Boolean) {
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun consumeFor(expectedIssuer: Any, expectedContext: TypePostContext): Pair<Long, Boolean>? =
            if (used.compareAndSet(false, true) && issuer === expectedIssuer && context === expectedContext)
                generation to retry else null
        override fun toString() = "StrictSearchTypeProof(redacted)"
    }
    internal class TypePostStart internal constructor(val context: TypePostContext, val proof: TypePostProof)
    internal class TypeRetryPermit internal constructor(private val issuer: Any, private val context: TypePostContext,
                                                        private val originalGeneration: Long) {
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)
        internal fun isUnusedFor(expectedIssuer: Any, expectedContext: TypePostContext): Boolean =
            issuer === expectedIssuer && context === expectedContext && !used.get()
        internal fun consumeFor(expectedIssuer: Any, expectedContext: TypePostContext): Long? =
            if (used.compareAndSet(false, true) && issuer === expectedIssuer && context === expectedContext)
                originalGeneration else null
        override fun toString() = "StrictSearchTypeRetryPermit(redacted)"
    }
    internal class TypeQuietGeneration internal constructor(private val issuer: Any, private val generation: Long) {
        internal fun matches(expectedIssuer: Any, currentGeneration: Long): Boolean =
            issuer === expectedIssuer && generation == currentGeneration
        override fun toString() = "StrictSearchTypeQuietGeneration(redacted)"
    }
    private class PendingTypeRetry(val permit: TypeRetryPermit, val originalGeneration: Long) {
        var quiet: TypeQuietGeneration? = null
    }
    sealed interface TypePostResult {
        data object Accepted : TypePostResult
        data object Denied : TypePostResult
        class RetryEligible internal constructor(val permit: TypeRetryPermit) : TypePostResult
    }
    private var revoked = host.isBlank() || target.isBlank() || host == target

    @Synchronized
    fun isLive(): Boolean = !revoked && phase != Phase.CLOSED

    @Synchronized
    fun launchGranted(): Boolean {
        if (!isLive() || phase != Phase.HOST_ONLY) {
            diagnostic(Denial.WRONG_PHASE)
            return false
        }
        phase = Phase.LAUNCH_GRANTED
        dirty()
        return isLive()
    }

    /** The caller independently verified exact selected active app visibility. */
    @Synchronized
    fun targetVerified(): Boolean {
        if (!isLive() || phase != Phase.LAUNCH_GRANTED) {
            diagnostic(Denial.WRONG_PHASE)
            return false
        }
        phase = Phase.TARGET_ACTIVE
        dirty()
        return isLive()
    }

    @Synchronized
    fun observe(event: Event, eventPackage: String?, windowId: Int,
                overlayAtEvent: LocalSearchMissionFixtureDiagnostics.OverlaySnapshot? = null) {
        if (!isLive() || phase == Phase.VERIFIED_TERMINAL) return
        // Compare identity only; never retain the event, source or its text.
        val sameHost = eventPackage == host
        val sameTarget = eventPackage == target
        if (fixtureDiagnostics) {
            diagnosticOverlayAtEvent = overlayAtEvent
            diagnosticWindowRelation = when {
                windowId < 0 || eventPackage.isNullOrBlank() -> EventWindowRelation.FOREIGN_OR_INVALID
                sameHost -> when (fixtureHostWindow) {
                    null -> EventWindowRelation.HOST_UNPROVEN
                    windowId -> EventWindowRelation.HOST_SAME
                    else -> EventWindowRelation.HOST_DIFFERENT
                }
                sameTarget -> when (fixtureTargetWindow) {
                    null -> EventWindowRelation.TARGET_UNPROVEN
                    windowId -> EventWindowRelation.TARGET_SAME
                    else -> EventWindowRelation.TARGET_DIFFERENT
                }
                else -> EventWindowRelation.FOREIGN_OR_INVALID
            }
        }
        if (fixtureDiagnostics) diagnosticEvent = when {
            event == Event.CONTENT -> EventCategory.CONTENT
            windowId < 0 || eventPackage.isNullOrBlank() -> EventCategory.UNKNOWN_STATE
            sameHost -> EventCategory.HOST_STATE
            sameTarget -> EventCategory.TARGET_STATE
            else -> EventCategory.FOREIGN_STATE
        }
        if (event == Event.STATE && (windowId < 0 || when (phase) {
                Phase.HOST_ONLY -> !sameHost
                Phase.LAUNCH_GRANTED -> (!sameHost && !sameTarget) || (sameHost && targetStateSeen)
                Phase.TARGET_ACTIVE -> !sameTarget
                Phase.VERIFIED_TERMINAL, Phase.CLOSED -> true
            })) {
            if (fixtureDiagnostics) diagnosticDenial = when {
                windowId < 0 || eventPackage.isNullOrBlank() -> Denial.UNKNOWN_STATE
                sameHost -> Denial.UNEXPECTED_HOST
                sameTarget -> Denial.UNEXPECTED_TARGET
                else -> Denial.FOREIGN_STATE
            }
            revoked = true
            return
        }
        if (event == Event.STATE && phase == Phase.LAUNCH_GRANTED && sameTarget)
            targetStateSeen = true
        // Content changes, including unrelated/inactive notifications, are
        // not transition evidence. Require a new independent strict proof.
        dirty()
        if (!isLive()) return
        if (event == Event.CONTENT && sameTarget && windowId >= 0) {
            if (lastTargetContentWindow != windowId)
                lastDifferentTargetContentGeneration = lastTargetContentGeneration
            lastTargetContentWindow = windowId
            lastTargetContentGeneration = generation
        } else lastContaminantGeneration = generation
    }

    private fun dirty() {
        if (generation == Long.MAX_VALUE) revoked = true
        else generation++
    }

    @Synchronized
    fun beginTargetProof(): Proof? {
        if (isLive() && phase == Phase.TARGET_ACTIVE && !typePostStarted) return Proof(seal, generation)
        diagnostic(Denial.WRONG_PHASE)
        return null
    }

    /** Called ONLY after a full strict active observation/revalidation. */
    @Synchronized
    fun acceptTargetProof(proof: Proof, packageName: String, windowId: Int): Boolean =
        consumeTargetProof(proof, packageName, windowId, allowPostRetry = false) === PostProofResult.Accepted

    /**
     * Only the complete marked CLICK postcondition may ask for a typed
     * read-only retry permit. Dirty is eligible iff every delivered event
     * since this exact proof was target CONTENT on the candidate's actual
     * independently proved window. No event itself establishes that window.
     */
    @Synchronized
    fun acceptClickPostProof(proof: Proof, packageName: String, windowId: Int,
                             allowPostRetry: Boolean): PostProofResult =
        consumeTargetProof(proof, packageName, windowId, allowPostRetry)

    private fun onlyTargetContentSince(prior: Long, windowId: Int): Boolean =
        isLive() && phase == Phase.TARGET_ACTIVE && windowId >= 0 &&
            generation > prior && lastContaminantGeneration <= prior &&
            lastDifferentTargetContentGeneration <= prior &&
            lastTargetContentGeneration == generation && lastTargetContentWindow == windowId

    private fun consumeTargetProof(proof: Proof, packageName: String, windowId: Int,
                                   allowPostRetry: Boolean): PostProofResult {
        val proofGeneration = proof.consumeFor(seal, windowId) ?: run {
            diagnostic(Denial.PROOF_NOT_ISSUED)
            return PostProofResult.Denied
        }
        if (!isLive() || phase != Phase.TARGET_ACTIVE || typePostStarted) {
            // Even a genuine old generic proof is consumed above, never
            // accepted after the distinct TYPE postcondition has begun.
            diagnostic(Denial.WRONG_PHASE)
            return PostProofResult.Denied
        }
        if (packageName != target || windowId < 0) {
            diagnostic(Denial.WRONG_ACTIVE)
            revoked = true
            return PostProofResult.Denied
        }
        if (proofGeneration != generation) {
            diagnostic(Denial.DIRTY_GENERATION)
            if (allowPostRetry && !clickPostRetryIssued && onlyTargetContentSince(proofGeneration, windowId)) {
                clickPostRetryIssued = true
                val permit = PostRetryPermit(postRetrySeal, proofGeneration, windowId)
                pendingPostRetry = PendingPostRetry(permit, proofGeneration, windowId)
                return PostProofResult.RetryEligible(permit)
            }
            return PostProofResult.Denied
        }
        acceptedGeneration = generation
        if (fixtureDiagnostics) fixtureTargetWindow = windowId
        return PostProofResult.Accepted
    }

    /**
     * Read-only quiet poll of the exact issued permit. No generation value
     * or window ID is exposed: referent equality identifies an unchanged
     * generation. The entire interval from the original proof must remain
     * eligible; a contaminating event cannot be made quiet by later events.
     */
    @Synchronized
    fun retryQuietGeneration(permit: PostRetryPermit): QuietGeneration? {
        if (typePostStarted) return null
        val pending = pendingPostRetry ?: return null
        if (pending.permit !== permit || !permit.isUnusedFor(postRetrySeal) ||
            acceptedGeneration > pending.originalGeneration ||
            !onlyTargetContentSince(pending.originalGeneration, pending.windowId)) return null
        val previous = pending.quiet
        if (previous?.matches(postRetrySeal, generation) == true) return previous
        return QuietGeneration(postRetrySeal, generation).also { pending.quiet = it }
    }

    /**
     * Consume the exact issuer's retry permit and atomically require the
     * generation observed quiet to still be current after stamp recheck.
     * No new wait/permit if delivery changed in that gap.
     */
    @Synchronized
    fun beginClickPostRetry(permit: PostRetryPermit, quiet: QuietGeneration): Proof? {
        val pending = pendingPostRetry?.takeIf { it.permit === permit }
        if (pending != null) pendingPostRetry = null
        val (prior, windowId) = permit.consumeFor(postRetrySeal) ?: return null
        if (pending == null || pending.originalGeneration != prior || pending.windowId != windowId ||
            pending.quiet !== quiet || !quiet.matches(postRetrySeal, generation)) return null
        return if (!typePostStarted && clickPostRetryIssued && acceptedGeneration <= prior &&
            onlyTargetContentSince(prior, windowId)) Proof(seal, generation, windowId) else null
    }

    private fun typeReceiptCurrent(receipt: StrictGenericActionGate.AttemptReceipt,
                                   expected: StrictGenericWindowIdentity): Boolean {
        val before = receipt.before
        return receipt.ticket.kind == StrictGenericActionGate.Kind.TYPE &&
            receipt.ticket.ownsReceipt(receipt) && receipt.wasBegun() && receipt.wasDirectConsumed() &&
            expected.packageName == target && expected.windowId >= 0 &&
            before.packageName == expected.packageName && before.windowId == expected.windowId &&
            before.orientation == expected.orientation
    }

    private fun currentTypeContext(context: TypePostContext, owner: Any,
                                   receipt: StrictGenericActionGate.AttemptReceipt): TypePostState? =
        typePostState?.takeIf {
            isLive() && phase == Phase.TARGET_ACTIVE && !typePostAccepted && context.issuedBy(typePostSeal) &&
                it.context === context && it.owner === owner && it.receipt === receipt &&
                typeReceiptCurrent(receipt, it.expected)
        }

    /** One initial TYPE observational proof; caller already checked actual ACK. */
    @Synchronized
    fun beginTypePostProof(owner: Any, receipt: StrictGenericActionGate.AttemptReceipt,
                           expected: StrictGenericWindowIdentity): TypePostStart? {
        if (typePostStarted) return null
        typePostStarted = true
        if (!isLive() || phase != Phase.TARGET_ACTIVE || pendingPostRetry != null ||
            !typeReceiptCurrent(receipt, expected)) return null
        val context = TypePostContext(typePostSeal)
        typePostState = TypePostState(context, owner, receipt, expected)
        return TypePostStart(context, TypePostProof(typePostSeal, context, generation, false))
    }

    /** Only a full exact TYPE sample with literal match may call this boundary. */
    @Synchronized
    fun acceptTypePostProof(context: TypePostContext, proof: TypePostProof, owner: Any,
                            receipt: StrictGenericActionGate.AttemptReceipt,
                            observed: StrictGenericWindowIdentity, allowRetry: Boolean): TypePostResult {
        val (prior, retry) = proof.consumeFor(typePostSeal, context) ?: run {
            diagnostic(Denial.PROOF_NOT_ISSUED)
            return TypePostResult.Denied
        }
        val state = currentTypeContext(context, owner, receipt) ?: return TypePostResult.Denied
        if (observed != state.expected) {
            diagnostic(Denial.WRONG_ACTIVE)
            revoked = true
            return TypePostResult.Denied
        }
        if (prior != generation) {
            diagnostic(Denial.DIRTY_GENERATION)
            if (!retry && allowRetry && !typeRetryIssued && onlyTargetContentSince(prior, observed.windowId)) {
                typeRetryIssued = true
                val permit = TypeRetryPermit(typePostSeal, context, prior)
                pendingTypeRetry = PendingTypeRetry(permit, prior)
                return TypePostResult.RetryEligible(permit)
            }
            return TypePostResult.Denied
        }
        acceptedGeneration = generation
        typePostAccepted = true
        if (fixtureDiagnostics) fixtureTargetWindow = observed.windowId
        return TypePostResult.Accepted
    }

    @Synchronized
    fun typeRetryQuietGeneration(context: TypePostContext, owner: Any,
                                 receipt: StrictGenericActionGate.AttemptReceipt,
                                 permit: TypeRetryPermit): TypeQuietGeneration? {
        val state = currentTypeContext(context, owner, receipt) ?: return null
        val pending = pendingTypeRetry ?: return null
        if (pending.permit !== permit || !permit.isUnusedFor(typePostSeal, context) ||
            acceptedGeneration > pending.originalGeneration ||
            !onlyTargetContentSince(pending.originalGeneration, state.expected.windowId)) return null
        val previous = pending.quiet
        if (previous?.matches(typePostSeal, generation) == true) return previous
        return TypeQuietGeneration(typePostSeal, generation).also { pending.quiet = it }
    }

    @Synchronized
    fun beginTypePostRetry(context: TypePostContext, owner: Any,
                           receipt: StrictGenericActionGate.AttemptReceipt,
                           permit: TypeRetryPermit, quiet: TypeQuietGeneration): TypePostProof? {
        val pending = pendingTypeRetry?.takeIf { it.permit === permit }
        if (pending != null) pendingTypeRetry = null
        val prior = permit.consumeFor(typePostSeal, context) ?: return null
        val state = currentTypeContext(context, owner, receipt) ?: return null
        if (pending == null || pending.originalGeneration != prior || pending.quiet !== quiet ||
            !quiet.matches(typePostSeal, generation)) return null
        return if (typeRetryIssued && acceptedGeneration <= prior &&
            onlyTargetContentSince(prior, state.expected.windowId))
            TypePostProof(typePostSeal, context, generation, true) else null
    }

    @Synchronized
    fun cleanTarget(): Boolean {
        val clean = isLive() && phase == Phase.TARGET_ACTIVE &&
            (!typePostStarted || typePostAccepted) && acceptedGeneration == generation
        if (!clean && isLive() && phase == Phase.TARGET_ACTIVE) diagnostic(Denial.DIRTY_GENERATION)
        return clean
    }

    /**
     * Final proof linearization: the exact TYPE readback already succeeded.
     * Called under the mission's engine lock before retirement, never before
     * an action. Later events cannot undo that observed effect; no more
     * reads/actions are allowed after sealing.
     */
    @Synchronized
    fun sealVerifiedTerminal(stillInstalled: () -> Boolean): Boolean {
        if (typePostStarted && !typePostAccepted) return false
        if (!cleanTarget()) return false
        // Service release/revoke closes the same lease BEFORE clearing its
        // slot. Recheck exact installed ownership while holding this lease
        // monitor; the predicate is atomic-only, never a Binder read.
        if (!runCatching { stillInstalled() }.getOrDefault(false)) {
            diagnostic(Denial.SLOT_NOT_CURRENT)
            revoked = true
            return false
        }
        phase = Phase.VERIFIED_TERMINAL
        return true
    }

    @Synchronized
    fun close() {
        if (fixtureDiagnostics && diagnosticDenial == Denial.NONE) diagnosticDenial = Denial.CLOSED
        revoked = true
        phase = Phase.CLOSED
        fixtureHostWindow = null
        fixtureTargetWindow = null
        lastTargetContentWindow = null
        pendingPostRetry = null
        typePostState = null
        pendingTypeRetry = null
    }

    override fun toString() = "StrictSearchEventLease(redacted)"
}
