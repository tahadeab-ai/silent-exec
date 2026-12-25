package com.silentexec.android.core

/**
 * Pure checkpoint decision primitive. Not wired to persistence or dispatch.
 * A future caller MUST durably save UNCERTAIN before starting any action
 * and fail closed if that save fails. A crash in that interval is ambiguous,
 * even if the action may never have reached the executor.
 *
 * Identifiers are opaque local tokens, not commands, goals, or screen text.
 * Independent proof must come from a fresh postcondition verifier, never a
 * model reply, generic successful return, or ScreenJournal loop hash.
 */
internal class VerifiedCheckpointLedger private constructor(private val rows: List<Step>) {
    data class Identity(val stepId: String, val attemptId: String)

    enum class Phase { BEFORE_DISPATCH, UNCERTAIN, VERIFIED, BLOCKED, CANCELLED }

    enum class Uncertainty {
        DISPATCH_ADMITTED, EXECUTION_FAILED, VERIFICATION_FAILED, BLOCKED_AFTER_ADMISSION, CANCELLED_AFTER_ADMISSION,
        RECOVERED_AFTER_RESTART
    }

    enum class EvidenceSource { INDEPENDENT_POSTCONDITION, MODEL_REPORTED, SCREEN_CHANGE_ONLY, SIMULATION }

    data class Proof(
        val identity: Identity,
        val observationId: String,
        val source: EvidenceSource,
        val freshAfterAdmission: Boolean,
        val postconditionMatches: Boolean
    )

    data class Step internal constructor(
        val identity: Identity,
        val phase: Phase,
        val uncertainty: Uncertainty? = null,
        val verifiedObservationId: String? = null
    )

    enum class ResumeDirective {
        NO_CHECKPOINT,
        REPLAN_FROM_FRESH_OBSERVATION,
        RECONCILE_UNCERTAIN,
        REPLAN_AFTER_VERIFIED,
        STOP_REQUIRES_REVIEW
    }

    data class ResumeDecision(
        val directive: ResumeDirective,
        val verifiedPredecessors: List<Identity>,
        val tail: Identity?
    )

    fun steps(): List<Step> = rows.toList()

    /** No duplicate identity or new work across an unresolved/stopped predecessor. */
    fun prepare(identity: Identity): VerifiedCheckpointLedger? {
        if (!valid(identity.stepId) || !valid(identity.attemptId) || rows.size >= MAX_STEPS ||
            rows.any { it.identity.stepId == identity.stepId || it.identity.attemptId == identity.attemptId } ||
            rows.lastOrNull()?.phase?.let { it != Phase.VERIFIED } == true) return null
        return VerifiedCheckpointLedger(rows + Step(identity, Phase.BEFORE_DISPATCH))
    }

    /** Persist this returned state successfully BEFORE dispatch; never infer dispatch from it. */
    fun admitDispatch(identity: Identity): VerifiedCheckpointLedger? =
        transition(identity, setOf(Phase.BEFORE_DISPATCH)) {
            it.copy(phase = Phase.UNCERTAIN, uncertainty = Uncertainty.DISPATCH_ADMITTED)
        }

    /** An executor failure after admission cannot prove absence of an effect. */
    fun recordUncertain(identity: Identity, reason: Uncertainty): VerifiedCheckpointLedger? {
        if (reason == Uncertainty.DISPATCH_ADMITTED) return null
        return transition(identity, setOf(Phase.UNCERTAIN)) { it.copy(uncertainty = reason) }
    }

    fun recordBlocked(identity: Identity): VerifiedCheckpointLedger? =
        transition(identity, setOf(Phase.BEFORE_DISPATCH, Phase.UNCERTAIN)) {
            if (it.phase == Phase.BEFORE_DISPATCH) it.copy(phase = Phase.BLOCKED)
            else it.copy(uncertainty = Uncertainty.BLOCKED_AFTER_ADMISSION)
        }

    fun recordCancelled(identity: Identity): VerifiedCheckpointLedger? =
        transition(identity, setOf(Phase.BEFORE_DISPATCH, Phase.UNCERTAIN)) {
            if (it.phase == Phase.BEFORE_DISPATCH) it.copy(phase = Phase.CANCELLED)
            else it.copy(uncertainty = Uncertainty.CANCELLED_AFTER_ADMISSION)
        }

    /** Live verification during the same admitted dispatch, not a recovery authorization. */
    fun observeVerified(proof: Proof): VerifiedCheckpointLedger? {
        if (rows.lastOrNull()?.uncertainty != Uncertainty.DISPATCH_ADMITTED) return null
        return verify(proof)
    }

    /**
     * Recovery requires explicit user review AND independent fresh evidence,
     * not permission to replay. This pure primitive cannot authenticate either
     * the user confirmation or Android observation; the future caller must.
     */
    fun reconcileVerified(proof: Proof, explicitlyConfirmed: Boolean): VerifiedCheckpointLedger? =
        if (explicitlyConfirmed) verify(proof) else null

    private fun verify(proof: Proof): VerifiedCheckpointLedger? {
        if (proof.source != EvidenceSource.INDEPENDENT_POSTCONDITION ||
            !proof.freshAfterAdmission || !proof.postconditionMatches || !valid(proof.observationId) ||
            rows.any { it.verifiedObservationId == proof.observationId }) return null
        return transition(proof.identity, setOf(Phase.UNCERTAIN)) {
            it.copy(phase = Phase.VERIFIED, uncertainty = null, verifiedObservationId = proof.observationId)
        }
    }

    /** No directive authorizes automatic dispatch or replay. */
    fun resumeDecision(): ResumeDecision {
        val tail = rows.lastOrNull()
        val directive = when (tail?.phase) {
            null -> ResumeDirective.NO_CHECKPOINT
            Phase.BEFORE_DISPATCH -> ResumeDirective.REPLAN_FROM_FRESH_OBSERVATION
            Phase.UNCERTAIN -> ResumeDirective.RECONCILE_UNCERTAIN
            Phase.VERIFIED -> ResumeDirective.REPLAN_AFTER_VERIFIED
            Phase.BLOCKED, Phase.CANCELLED -> ResumeDirective.STOP_REQUIRES_REVIEW
        }
        return ResumeDecision(directive, rows.takeWhile { it.phase == Phase.VERIFIED }.map { it.identity }, tail?.identity)
    }

    private fun transition(identity: Identity, allowed: Set<Phase>, update: (Step) -> Step): VerifiedCheckpointLedger? {
        val tail = rows.lastOrNull() ?: return null
        if (tail.identity != identity || tail.phase !in allowed) return null
        return VerifiedCheckpointLedger(rows.dropLast(1) + update(tail))
    }

    companion object {
        const val MAX_STEPS = 64
        private val TOKEN = Regex("[A-Za-z0-9_-]{1,64}")
        private fun valid(token: String): Boolean = TOKEN.matches(token)
        fun empty(): VerifiedCheckpointLedger = VerifiedCheckpointLedger(emptyList())

        /**
         * Validate reconstructed typed records only; not a storage format or
         * migration. Restored uncertain tail always requires reconciliation.
         */
        fun restore(records: List<Step>): VerifiedCheckpointLedger? {
            if (records.size > MAX_STEPS ||
                records.map { it.identity.stepId }.toSet().size != records.size ||
                records.map { it.identity.attemptId }.toSet().size != records.size ||
                records.dropLast(1).any { it.phase != Phase.VERIFIED }) return null
            if (records.any {
                    !valid(it.identity.stepId) || !valid(it.identity.attemptId) ||
                        (it.phase == Phase.UNCERTAIN) != (it.uncertainty != null) ||
                        (it.phase == Phase.VERIFIED) != (it.verifiedObservationId != null) ||
                        it.verifiedObservationId?.let { id -> !valid(id) } == true
                }) return null
            val observations = records.mapNotNull { it.verifiedObservationId }
            if (observations.toSet().size != observations.size) return null
            val tail = records.lastOrNull()
            val restored = if (tail?.phase == Phase.UNCERTAIN) {
                records.dropLast(1) + tail.copy(uncertainty = Uncertainty.RECOVERED_AFTER_RESTART)
            } else records.toList()
            return VerifiedCheckpointLedger(restored)
        }
    }
}
