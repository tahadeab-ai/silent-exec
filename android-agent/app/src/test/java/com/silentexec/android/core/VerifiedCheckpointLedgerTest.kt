package com.silentexec.android.core

import com.silentexec.android.core.VerifiedCheckpointLedger as Ledger
import org.junit.Assert.*
import org.junit.Test

class VerifiedCheckpointLedgerTest {
    private val first = Ledger.Identity("step-1", "attempt-1")
    private val second = Ledger.Identity("step-2", "attempt-2")

    private fun proof(id: Ledger.Identity, observation: String = "observation-1",
                      source: Ledger.EvidenceSource = Ledger.EvidenceSource.INDEPENDENT_POSTCONDITION,
                      fresh: Boolean = true, matches: Boolean = true) =
        Ledger.Proof(id, observation, source, fresh, matches)

    private fun admitted(id: Ledger.Identity = first) =
        checkNotNull(checkNotNull(Ledger.empty().prepare(id)).admitDispatch(id))

    private fun verifiedFirst() = checkNotNull(admitted().observeVerified(proof(first)))

    @Test fun admissionIsUncertainEvenIfNoDispatchHappened() {
        val prepared = checkNotNull(Ledger.empty().prepare(first))
        assertEquals(Ledger.ResumeDirective.REPLAN_FROM_FRESH_OBSERVATION, prepared.resumeDecision().directive)
        assertNull(prepared.observeVerified(proof(first)))
        val pending = checkNotNull(prepared.admitDispatch(first))
        assertEquals(Ledger.Phase.BEFORE_DISPATCH, prepared.steps().single().phase)
        assertEquals(Ledger.Phase.UNCERTAIN, pending.steps().single().phase)
        assertEquals(Ledger.ResumeDirective.RECONCILE_UNCERTAIN, pending.resumeDecision().directive)
        assertNull(pending.admitDispatch(first))
        assertNull(pending.prepare(second))
    }

    @Test fun staleAndModelReportedProofCannotPromote() {
        val pending = admitted()
        assertNull(pending.observeVerified(proof(second)))
        assertNull(pending.observeVerified(proof(first.copy(attemptId = "stale"))))
        for (source in Ledger.EvidenceSource.entries.filter { it != Ledger.EvidenceSource.INDEPENDENT_POSTCONDITION }) {
            assertNull(pending.observeVerified(proof(first, source = source)))
        }
        assertNull(pending.observeVerified(proof(first, fresh = false)))
        assertNull(pending.observeVerified(proof(first, matches = false)))
        val verified = checkNotNull(pending.observeVerified(proof(first)))
        assertNull(verified.observeVerified(proof(first)))
        val next = checkNotNull(checkNotNull(verified.prepare(second)).admitDispatch(second))
        assertNull(next.observeVerified(proof(second))) // repeated observation ID
        assertNotNull(next.observeVerified(proof(second, "observation-2")))
    }

    @Test fun cancellationOrBlockBeforeAdmissionStopsAfterAdmissionNeedsReview() {
        val before = checkNotNull(Ledger.empty().prepare(first))
        for (stopped in listOf(checkNotNull(before.recordCancelled(first)), checkNotNull(before.recordBlocked(first)))) {
            assertEquals(Ledger.ResumeDirective.STOP_REQUIRES_REVIEW, stopped.resumeDecision().directive)
            assertNull(stopped.admitDispatch(first))
            assertNull(stopped.prepare(second))
        }
        val pending = admitted()
        for (uncertain in listOf(checkNotNull(pending.recordCancelled(first)), checkNotNull(pending.recordBlocked(first)),
            checkNotNull(pending.recordUncertain(first, Ledger.Uncertainty.EXECUTION_FAILED)),
            checkNotNull(pending.recordUncertain(first, Ledger.Uncertainty.VERIFICATION_FAILED)))) {
            assertEquals(Ledger.ResumeDirective.RECONCILE_UNCERTAIN, uncertain.resumeDecision().directive)
            assertNull(uncertain.observeVerified(proof(first)))
            assertNull(uncertain.reconcileVerified(proof(first), explicitlyConfirmed = false))
            assertNull(uncertain.reconcileVerified(proof(first, matches = false), explicitlyConfirmed = true))
            assertNotNull(uncertain.reconcileVerified(proof(first), explicitlyConfirmed = true))
        }
    }

    @Test fun reconstructedUncertainTailPreservesVerifiedPredecessorAndFencesReplay() {
        val prior = verifiedFirst()
        val pending = checkNotNull(checkNotNull(prior.prepare(second)).admitDispatch(second))
        // Reconstruct from typed records, simulating process loss before/after dispatch.
        val restored = checkNotNull(Ledger.restore(pending.steps()))
        assertEquals(listOf(first), restored.resumeDecision().verifiedPredecessors)
        assertEquals(Ledger.Uncertainty.RECOVERED_AFTER_RESTART, restored.steps().last().uncertainty)
        assertEquals(Ledger.ResumeDirective.RECONCILE_UNCERTAIN, restored.resumeDecision().directive)
        assertNull(restored.prepare(Ledger.Identity("step-3", "attempt-3")))
        assertNull(restored.observeVerified(proof(second, "observation-2")))
        assertNull(restored.reconcileVerified(proof(second, "observation-2"), false))
        val reconciled = checkNotNull(restored.reconcileVerified(proof(second, "observation-2"), true))
        assertEquals(listOf(first, second), reconciled.resumeDecision().verifiedPredecessors)
        assertEquals(Ledger.ResumeDirective.REPLAN_AFTER_VERIFIED, reconciled.resumeDecision().directive)
        assertNull(reconciled.prepare(first))
        assertNull(reconciled.prepare(first.copy(stepId = "another")))
    }

    @Test fun restoreRejectsMalformedOrImpossibleSequence() {
        val pending = admitted()
        val verified = verifiedFirst()
        assertNull(Ledger.restore(pending.steps() + verified.steps()))
        assertNull(Ledger.restore(verified.steps() + verified.steps()))
        assertNull(Ledger.restore(listOf(Ledger.Step(first, Ledger.Phase.VERIFIED))))
        assertNull(Ledger.restore(listOf(Ledger.Step(first, Ledger.Phase.UNCERTAIN))))
        val prepared = checkNotNull(Ledger.empty().prepare(first))
        assertEquals(Ledger.ResumeDirective.REPLAN_FROM_FRESH_OBSERVATION,
            checkNotNull(Ledger.restore(prepared.steps())).resumeDecision().directive)
        assertNull(Ledger.empty().prepare(Ledger.Identity("raw goal text", "attempt")))
    }

    @Test fun boundedHistoryNeverSilentlyDropsVerifiedEntries() {
        var ledger = Ledger.empty()
        repeat(Ledger.MAX_STEPS) { i ->
            val id = Ledger.Identity("step-$i", "attempt-$i")
            ledger = checkNotNull(checkNotNull(checkNotNull(ledger.prepare(id))
                .admitDispatch(id)).observeVerified(proof(id, "observation-$i")))
        }
        assertEquals(Ledger.MAX_STEPS, ledger.resumeDecision().verifiedPredecessors.size)
        assertNull(ledger.prepare(Ledger.Identity("overflow", "overflow-attempt")))
    }
}
