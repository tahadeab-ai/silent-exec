package com.silentexec.android.exec

/**
 * One gated marked CLICK postcondition. The candidate is observational only:
 * all strict read/reproof and marker checks precede a single generation accept.
 * No event authorizes an action, no sample retry and no private data in denial.
 */
internal object StrictSearchClickPostProof {
    enum class Denial { OWNER_OR_SERVICE, PROOF_UNAVAILABLE, SAMPLE_UNAVAILABLE,
        PROOF_STALE, FINAL_OWNER_OR_DIRTY, TIME_BUDGET, EXCEPTION }
    class Candidate<T : Any>(val packageName: String, val windowId: Int, val value: T) {
        override fun toString() = "StrictSearchClickPostCandidate(redacted)"
    }

    fun <T : Any> verify(
        lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget,
        current: () -> Boolean,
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
            val proof = lease.beginTargetProof() ?: return reject(Denial.PROOF_UNAVAILABLE)
            // No intermediate generation accept. All eligible real candidate
            // reads and final exact node reproof are part of this one proof.
            val candidate = sample() ?: return reject(Denial.SAMPLE_UNAVAILABLE)
            time.check()
            if (!current()) return reject(Denial.OWNER_OR_SERVICE)
            if (!lease.acceptTargetProof(proof, candidate.packageName, candidate.windowId))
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
            // Terminal failure of this admitted postcondition; never leave
            // an accepted clean proof (or a prior proof) for continuation.
            if (!returned) lease.close()
        }
    }
}
