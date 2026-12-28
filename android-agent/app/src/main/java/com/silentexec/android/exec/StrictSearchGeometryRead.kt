package com.silentexec.android.exec

/**
 * Only the explicit search mission's first pre-CLICK frame may use geometry
 * stabilization. The existing full-tree geometry witness and single deadline
 * remain authoritative. The observed-event lease only adds denial: each
 * sample owns its own proof, and an unavailable sample can never clean it.
 */
internal object StrictSearchGeometryRead {
    enum class LeaseDenial { MISSING_OR_REVOKED, PROOF_UNAVAILABLE, FINAL_PROOF_STALE, CONTINUITY_DENIED }
    private class Denied(val reason: LeaseDenial) : RuntimeException()

    fun <N : Any> collect(
        lease: StrictSearchEventLease,
        expected: StrictGenericWindowIdentity,
        time: StrictGenericObservationBudget,
        leaseCurrent: () -> Boolean,
        observe: () -> StrictGenericDetailedResult<N>,
        retryCurrent: () -> Boolean,
        onSample: (StrictGenericPlanningResult.Unavailable) -> Unit = {},
        onWitnessDenied: () -> Unit = {},
        onLeaseDenied: (LeaseDenial) -> Unit = {},
        pause: (Long) -> Unit = { Thread.sleep(it) }
    ): StrictGenericDetailedResult<N>? {
        var finalReadyProof: StrictSearchEventLease.Proof? = null
        var accepted = false
        var returnedReady = false
        return try {
            val result = StrictGenericGeometryRetry.collect(expected, time,
                observe = {
                    // Discard every previous sample proof, including any
                    // unavailable geometry witness. Never accept a proof here.
                    finalReadyProof = null
                    if (!leaseCurrent()) throw Denied(LeaseDenial.MISSING_OR_REVOKED)
                    val proof = lease.beginTargetProof() ?: throw Denied(LeaseDenial.PROOF_UNAVAILABLE)
                    val observed = observe()
                    if (observed is StrictGenericDetailedResult.Ready<*>) finalReadyProof = proof
                    observed
                },
                retryCurrent = {
                    if (!leaseCurrent()) throw Denied(LeaseDenial.MISSING_OR_REVOKED)
                    if (!retryCurrent()) throw Denied(LeaseDenial.CONTINUITY_DENIED)
                    if (!leaseCurrent()) throw Denied(LeaseDenial.MISSING_OR_REVOKED)
                    true
                },
                onSample = onSample, onContinuityDenied = onWitnessDenied, pause = pause)

            // The helper already compared the immutable cross-sample witness
            // (if needed), exact window and non-geometry fields, stripped any
            // transient witness and rejected all non-geometry instability.
            // Only that returned Ready may consume the FINAL sample's proof.
            @Suppress("UNCHECKED_CAST")
            val ready = result as? StrictGenericDetailedResult.Ready<N> ?: return result
            time.check()
            val proof = finalReadyProof ?: throw Denied(LeaseDenial.PROOF_UNAVAILABLE)
            if (!leaseCurrent()) throw Denied(LeaseDenial.MISSING_OR_REVOKED)
            accepted = lease.acceptTargetProof(proof, ready.planningWindow.packageName,
                ready.planningWindow.windowId)
            if (!accepted || !leaseCurrent() || !lease.cleanTarget())
                throw Denied(LeaseDenial.FINAL_PROOF_STALE)
            time.check()
            returnedReady = true
            ready
        } catch (denied: Denied) {
            onLeaseDenied(denied.reason)
            null
        } catch (_: StrictGenericObservationBudget.Exceeded) {
            StrictGenericDetailedResult.Unavailable(StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.TIME_BUDGET))
        } finally {
            // Once accepted, any failure before returning Ready must not leave
            // a clean proof available. Close only this mission's exact lease.
            if (accepted && !returnedReady) lease.close()
        }
    }
}
