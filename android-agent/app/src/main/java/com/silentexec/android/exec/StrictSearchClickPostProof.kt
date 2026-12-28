package com.silentexec.android.exec

/**
 * One gated marked CLICK postcondition. The candidate is observational only:
 * all strict read/reproof and marker checks precede a single generation accept.
 * No event authorizes an action. A single read-only re-observation is
 * permitted only by the exact typed target-content stale-proof result.
 */
internal object StrictSearchClickPostProof {
    enum class Denial { OWNER_OR_SERVICE, PROOF_UNAVAILABLE, SAMPLE_UNAVAILABLE,
        PROOF_STALE, RETRY_CURRENT_DENIED, RETRY_QUIET_DENIED, RETRY_PROOF_DENIED, RETRY_WITNESS_MISMATCH,
        RETRY_PROOF_STALE, FINAL_OWNER_OR_DIRTY, TIME_BUDGET, EXCEPTION }
    class Candidate<T : Any>(val packageName: String, val windowId: Int, val value: T) {
        override fun toString() = "StrictSearchClickPostCandidate(redacted)"
    }

    enum class QuietState { ENTERED, SATISFIED, TIMEOUT, CONTAMINATED, OWNER_DENIED,
        WORKER_DENIED, DEADLINE, INTERRUPTED, LATE_CHANGE }
    enum class QuietElapsed { UNDER_150, FROM_150_TO_224, FROM_225_TO_300, OVER_300 }
    enum class QuietGap { UNDER_150, AT_LEAST_150 }
    enum class QuietChurn { NONE, ONE, MULTIPLE }
    data class QuietDiagnostic(val state: QuietState, val elapsed: QuietElapsed, val gap: QuietGap,
                               val churn: QuietChurn)
    private class QuietResult(val token: StrictSearchEventLease.QuietGeneration,
                              val evidence: QuietDiagnostic)

    private const val QUIET_NANOS = 150_000_000L
    private const val MAX_WAIT_NANOS = 300_000_000L
    private const val SLICE_MS = 25L
    private const val MAX_SLICES = 12

    /**
     * Worker-only bounded wait for an unchanged eligible delivered generation.
     * Uses our monotonic polling clock, not event timestamps and never an
     * Android read. The existing postcondition time remains authoritative.
     */
    private fun awaitQuiet(
        lease: StrictSearchEventLease, permit: StrictSearchEventLease.PostRetryPermit,
        time: StrictGenericObservationBudget, current: () -> Boolean, worker: () -> Boolean,
        nowNanos: () -> Long, pause: (Long) -> Unit, report: (QuietDiagnostic) -> Unit
    ): QuietResult? {
        val started = nowNanos()
        var quietSince = started
        var elapsed = 0L
        var observedGap = 0L
        var changes = 0
        fun evidence(state: QuietState): QuietDiagnostic = QuietDiagnostic(state,
            when {
                elapsed < QUIET_NANOS -> QuietElapsed.UNDER_150
                elapsed < 225_000_000L -> QuietElapsed.FROM_150_TO_224
                elapsed <= MAX_WAIT_NANOS -> QuietElapsed.FROM_225_TO_300
                else -> QuietElapsed.OVER_300
            }, if (observedGap >= QUIET_NANOS) QuietGap.AT_LEAST_150 else QuietGap.UNDER_150,
            when (changes) { 0 -> QuietChurn.NONE; 1 -> QuietChurn.ONE; else -> QuietChurn.MULTIPLE })
        fun deny(state: QuietState): QuietResult? {
            report(evidence(state))
            return null
        }
        report(evidence(QuietState.ENTERED))
        try {
            time.check()
            if (!worker()) return deny(QuietState.WORKER_DENIED)
            if (!current()) return deny(QuietState.OWNER_DENIED)
            var token = lease.retryQuietGeneration(permit) ?: return deny(QuietState.CONTAMINATED)
            quietSince = nowNanos()
            for (slice in 0..MAX_SLICES) {
                time.check()
                if (!worker()) return deny(QuietState.WORKER_DENIED)
                if (!current()) return deny(QuietState.OWNER_DENIED)
                val fresh = lease.retryQuietGeneration(permit)
                val now = nowNanos()
                val sinceStart = now - started
                if (sinceStart < elapsed || sinceStart < 0L || now < quietSince) return deny(QuietState.TIMEOUT)
                elapsed = sinceStart
                if (fresh == null) return deny(QuietState.CONTAMINATED)
                if (fresh !== token) {
                    token = fresh
                    quietSince = now
                    changes++
                }
                observedGap = now - quietSince
                if (elapsed > MAX_WAIT_NANOS) return deny(QuietState.TIMEOUT)
                if (observedGap >= QUIET_NANOS) {
                    val observed = evidence(QuietState.SATISFIED)
                    report(observed)
                    return QuietResult(token, observed)
                }
                if (slice == MAX_SLICES || elapsed >= MAX_WAIT_NANOS) return deny(QuietState.TIMEOUT)
                val remainingMs = (MAX_WAIT_NANOS - elapsed) / 1_000_000L
                if (remainingMs <= 0L) return deny(QuietState.TIMEOUT)
                time.call {
                    try { pause(minOf(SLICE_MS, remainingMs)) }
                    catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw interrupted
                    }
                }
            }
            return deny(QuietState.TIMEOUT)
        } catch (deadline: StrictGenericObservationBudget.Exceeded) {
            report(evidence(QuietState.DEADLINE))
            throw deadline
        } catch (interrupted: InterruptedException) {
            report(evidence(QuietState.INTERRUPTED))
            throw interrupted
        }
    }

    fun <T : Any> verify(
        lease: StrictSearchEventLease,
        time: StrictGenericObservationBudget,
        current: () -> Boolean,
        sample: (Candidate<T>?) -> Candidate<T>?,
        retryCurrent: (() -> Boolean)? = null,
        matches: ((T, T) -> Boolean)? = null,
        onRetry: () -> Unit = {},
        quietWorker: () -> Boolean = { false },
        quietNowNanos: () -> Long = { System.nanoTime() },
        quietPause: (Long) -> Unit = { Thread.sleep(it) },
        onQuiet: (QuietDiagnostic) -> Unit = {},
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
                    // Only an already-authorized complete first candidate
                    // gets this quiet gate. No new observation or proof here.
                    val quiet = awaitQuiet(lease, firstResult.permit, time, current, quietWorker,
                        quietNowNanos, quietPause, onQuiet) ?: return reject(Denial.RETRY_QUIET_DENIED)
                    // Existing exact reviewed-install check, moved after the
                    // quiet interval. A change during this query denies the
                    // one permit; no reset or second quiet interval.
                    time.check()
                    if (!current() || retryCurrent == null || !time.call(retryCurrent) || !current())
                        return reject(Denial.RETRY_CURRENT_DENIED)
                    val secondProof = lease.beginClickPostRetry(firstResult.permit, quiet.token) ?: run {
                        onQuiet(quiet.evidence.copy(state = QuietState.LATE_CHANGE))
                        return reject(Denial.RETRY_PROOF_DENIED)
                    }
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
