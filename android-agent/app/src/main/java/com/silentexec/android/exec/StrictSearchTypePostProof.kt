package com.silentexec.android.exec

/**
 * Single spanning proof for one already acknowledged gated TYPE action.
 * The observational sample must complete its strict same-node reproof and
 * exact literal readback before returning a candidate. No retry, action,
 * continuation issuance or policy decision is part of this helper.
 */
internal object StrictSearchTypePostProof {
    enum class Denial { OWNER_OR_SERVICE, REVIEW_STAMP_DENIED, PROOF_UNAVAILABLE,
        SAMPLE_UNAVAILABLE, IDENTITY_MISMATCH, PROOF_STALE, FINAL_OWNER_OR_DIRTY, TIME_BUDGET, EXCEPTION }
    class Candidate<T : Any>(val identity: StrictGenericWindowIdentity, val value: T) {
        override fun toString() = "StrictSearchTypePostCandidate(redacted)"
    }

    fun <T : Any> verify(
        lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget,
        expected: StrictGenericWindowIdentity,
        current: () -> Boolean,
        reviewedCurrent: () -> Boolean,
        sample: () -> Candidate<T>?,
        denied: (Denial) -> Unit = {}
    ): T? {
        var returned = false
        fun reject(reason: Denial): T? {
            denied(reason)
            return null
        }
        return try {
            time.check()
            if (!current()) return reject(Denial.OWNER_OR_SERVICE)
            if (!time.call(reviewedCurrent) || !current()) return reject(Denial.REVIEW_STAMP_DENIED)
            val proof = lease.beginTargetProof() ?: return reject(Denial.PROOF_UNAVAILABLE)
            val candidate = sample() ?: return reject(Denial.SAMPLE_UNAVAILABLE)
            if (candidate.identity != expected) return reject(Denial.IDENTITY_MISMATCH)
            time.check()
            if (!current()) return reject(Denial.OWNER_OR_SERVICE)
            // Outside the lease monitor; a changed reviewed install or
            // late query cannot authorize a stale generation.
            if (!time.call(reviewedCurrent) || !current()) return reject(Denial.REVIEW_STAMP_DENIED)
            if (!lease.acceptTargetProof(proof, candidate.identity.packageName, candidate.identity.windowId))
                return reject(Denial.PROOF_STALE)
            time.check()
            if (!current() || !lease.cleanTarget()) return reject(Denial.FINAL_OWNER_OR_DIRTY)
            returned = true
            candidate.value
        } catch (_: StrictGenericObservationBudget.Exceeded) {
            reject(Denial.TIME_BUDGET)
        } catch (_: Exception) {
            reject(Denial.EXCEPTION)
        } finally {
            // The acknowledged TYPE may already have taken effect. A failed
            // observation cannot leave a clean proof for terminal retirement.
            if (!returned) lease.close()
        }
    }
}
