package com.silentexec.android.exec

/**
 * Single spanning proof for one already acknowledged gated TYPE action.
 * The observational sample must complete its strict same-node reproof and
 * exact literal readback before returning a candidate. At most one separate
 * TYPE read-only re-observation under a receipt-bound permit; never an action
 * retry, continuation issuance, or policy decision.
 */
internal object StrictSearchTypePostProof {
    enum class Denial { OWNER_OR_SERVICE, REVIEW_STAMP_DENIED, PROOF_UNAVAILABLE,
        SAMPLE_UNAVAILABLE, IDENTITY_MISMATCH, PROOF_STALE, RETRY_QUIET_DENIED, RETRY_PROOF_DENIED,
        RETRY_WITNESS_MISMATCH, RETRY_PROOF_STALE, FINAL_OWNER_OR_DIRTY, TIME_BUDGET, EXCEPTION }
    class Candidate<T : Any>(val identity: StrictGenericWindowIdentity, val value: T) {
        override fun toString() = "StrictSearchTypePostCandidate(redacted)"
    }

    fun <T : Any> verify(
        lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget,
        expected: StrictGenericWindowIdentity,
        owner: Any,
        receipt: StrictGenericActionGate.AttemptReceipt,
        current: () -> Boolean,
        reviewedCurrent: () -> Boolean,
        sample: () -> Candidate<T>?,
        matches: (T, T) -> Boolean,
        quietWorker: () -> Boolean = { false },
        quietNowNanos: () -> Long = { System.nanoTime() },
        quietPause: (Long) -> Unit = { Thread.sleep(it) },
        onQuiet: (StrictSearchClickPostProof.QuietDiagnostic) -> Unit = {},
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
            if (!time.call(reviewedCurrent) || !current()) return reject(Denial.REVIEW_STAMP_DENIED)
            val start = lease.beginTypePostProof(owner, receipt, expected)
                ?: return reject(Denial.PROOF_UNAVAILABLE)
            val first = sample() ?: return reject(Denial.SAMPLE_UNAVAILABLE)
            if (first.identity != expected) return reject(Denial.IDENTITY_MISMATCH)
            time.check()
            if (!current()) return reject(Denial.OWNER_OR_SERVICE)
            // Complete first sample and exact reviewed installation before
            // either accepting or issuing a separate TYPE-only retry permit.
            if (!time.call(reviewedCurrent) || !current()) return reject(Denial.REVIEW_STAMP_DENIED)
            val firstResult = lease.acceptTypePostProof(start.context, start.proof, owner, receipt,
                first.identity, allowRetry = true)
            val candidate = when (firstResult) {
                StrictSearchEventLease.TypePostResult.Accepted -> first
                StrictSearchEventLease.TypePostResult.Denied -> return reject(Denial.PROOF_STALE)
                is StrictSearchEventLease.TypePostResult.RetryEligible -> {
                    val quiet = StrictSearchClickPostProof.awaitQuiet<StrictSearchEventLease.TypeQuietGeneration>(
                        { lease.typeRetryQuietGeneration(start.context, owner, receipt, firstResult.permit) },
                        time, current, quietWorker, quietNowNanos, quietPause, onQuiet)
                        ?: return reject(Denial.RETRY_QUIET_DENIED)
                    time.check()
                    if (!current() || !time.call(reviewedCurrent) || !current())
                        return reject(Denial.REVIEW_STAMP_DENIED)
                    val secondProof = lease.beginTypePostRetry(start.context, owner, receipt,
                        firstResult.permit, quiet.token) ?: run {
                        onQuiet(quiet.evidence.copy(state = StrictSearchClickPostProof.QuietState.LATE_CHANGE))
                        return reject(Denial.RETRY_PROOF_DENIED)
                    }
                    onRetry()
                    val second = sample() ?: return reject(Denial.SAMPLE_UNAVAILABLE)
                    if (second.identity != expected) return reject(Denial.IDENTITY_MISMATCH)
                    time.check()
                    if (!time.call { matches(first.value, second.value) })
                        return reject(Denial.RETRY_WITNESS_MISMATCH)
                    if (!current()) return reject(Denial.OWNER_OR_SERVICE)
                    if (!time.call(reviewedCurrent) || !current()) return reject(Denial.REVIEW_STAMP_DENIED)
                    if (lease.acceptTypePostProof(start.context, secondProof, owner, receipt,
                            second.identity, allowRetry = false) !== StrictSearchEventLease.TypePostResult.Accepted)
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
            // The acknowledged TYPE may already have taken effect. A failed
            // observation cannot leave a clean proof for terminal retirement.
            if (!returned) lease.close()
        }
    }
}
