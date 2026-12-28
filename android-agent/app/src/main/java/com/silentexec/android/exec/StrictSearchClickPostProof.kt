package com.silentexec.android.exec

/**
 * One gated marked CLICK postcondition. The candidate is observational only:
 * all strict read/reproof and marker checks precede a single generation accept.
 * No event authorizes an action. A single read-only re-observation is
 * permitted only by the exact typed target-content stale-proof result.
 */
internal object StrictSearchClickPostProof {
    enum class Denial { OWNER_OR_SERVICE, PROOF_UNAVAILABLE, SAMPLE_UNAVAILABLE,
        PROOF_STALE, RETRY_CURRENT_DENIED, RETRY_PROOF_DENIED, RETRY_WITNESS_MISMATCH,
        RETRY_PROOF_STALE, FINAL_OWNER_OR_DIRTY, TIME_BUDGET, EXCEPTION }
    class Candidate<T : Any>(val packageName: String, val windowId: Int, val value: T) {
        override fun toString() = "StrictSearchClickPostCandidate(redacted)"
    }

    fun <T : Any> verify(
        lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget,
        current: () -> Boolean,
        sample: (Candidate<T>?) -> Candidate<T>?,
        retryCurrent: (() -> Boolean)? = null,
        matches: ((T, T) -> Boolean)? = null,
        onRetry: () -> Unit = {},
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
            val first = sample(null) ?: return reject(Denial.SAMPLE_UNAVAILABLE)
            time.check()
            if (!current()) return reject(Denial.OWNER_OR_SERVICE)
            val firstResult = lease.acceptClickPostProof(proof, first.packageName, first.windowId,
                allowPostRetry = retryCurrent != null && matches != null)
            val candidate = when (firstResult) {
                StrictSearchEventLease.PostProofResult.Accepted -> first
                StrictSearchEventLease.PostProofResult.Denied -> return reject(Denial.PROOF_STALE)
                is StrictSearchEventLease.PostProofResult.RetryEligible -> {
                    // Recheck exact owner/service/stamp/deadline outside the
                    // lease monitor. Any contaminating event during this gap
                    // invalidates the one-shot permit in beginClickPostRetry.
                    time.check()
                    if (!current() || retryCurrent == null || !time.call(retryCurrent) || !current())
                        return reject(Denial.RETRY_CURRENT_DENIED)
                    val secondProof = lease.beginClickPostRetry(firstResult.permit)
                        ?: return reject(Denial.RETRY_PROOF_DENIED)
                    onRetry()
                    val second = sample(first) ?: return reject(Denial.SAMPLE_UNAVAILABLE)
                    time.check()
                    if (second.packageName != first.packageName || second.windowId != first.windowId ||
                        matches == null || !time.call { matches(first.value, second.value) })
                        return reject(Denial.RETRY_WITNESS_MISMATCH)
                    // Re-resolve the exact reviewed installation again after
                    // the full second sample, before accepting its generation.
                    // A package query is outside the lease monitor and shares
                    // this same deadline/cancellation fence.
                    if (!current() || !time.call(retryCurrent) || !current())
                        return reject(Denial.RETRY_CURRENT_DENIED)
                    if (lease.acceptClickPostProof(secondProof, second.packageName, second.windowId,
                            allowPostRetry = false) !== StrictSearchEventLease.PostProofResult.Accepted)
                        return reject(Denial.RETRY_PROOF_STALE)
                    second
                }
            }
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
