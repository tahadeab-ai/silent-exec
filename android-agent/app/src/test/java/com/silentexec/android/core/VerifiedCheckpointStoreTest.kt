package com.silentexec.android.core

import org.junit.Assert.*
import org.junit.Test

class VerifiedCheckpointStoreTest {
    private val first = VerifiedCheckpointLedger.Identity("step-1", "attempt-1")
    private val second = VerifiedCheckpointLedger.Identity("step-2", "attempt-2")

    private class FakeBackend(var raw: String? = null) : VerifiedCheckpointStore.Backend {
        var failCommit = false
        var throwCommit = false
        var corruptReadback = false
        var failRead = false
        var commits = 0
        override fun read(): String? {
            if (failRead) error("read failed")
            return raw
        }
        override fun commit(value: String): Boolean {
            commits++
            // Model SharedPreferences' in-process value changing even on failure.
            raw = if (corruptReadback) value + "?" else value
            if (throwCommit) error("commit failed")
            return !failCommit
        }
    }

    private fun committed(result: VerifiedCheckpointStore.WriteResult) =
        (result as VerifiedCheckpointStore.WriteResult.Committed).snapshot
    private fun granted(result: VerifiedCheckpointStore.AdmissionResult) =
        (result as VerifiedCheckpointStore.AdmissionResult.Granted).permit
    private fun found(store: VerifiedCheckpointStore) =
        (store.load() as VerifiedCheckpointStore.ReadResult.Found).snapshot

    private fun proof(id: VerifiedCheckpointLedger.Identity, observation: String = "observation-1") =
        VerifiedCheckpointLedger.Proof(id, observation, VerifiedCheckpointLedger.EvidenceSource.INDEPENDENT_POSTCONDITION,
            freshAfterAdmission = true, postconditionMatches = true)

    @Test fun commitReadbackAndSingleUsePermitFenceOldRevisions() {
        val backend = FakeBackend()
        val store = VerifiedCheckpointStore(backend)
        val before = committed(store.create("task-1", first))
        assertEquals(1L, before.revision)
        val permit = granted(store.admit(before, first))
        assertEquals(2L, permit.snapshot.revision)
        assertEquals(2, backend.commits)
        assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, store.admit(before, first))
        assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, store.verifyLive(permit.snapshot, proof(first)))
        assertTrue(store.consume(permit))
        assertFalse(store.consume(permit))
        val verified = committed(store.verifyLive(permit.snapshot, proof(first)))
        assertEquals(3L, verified.revision)
        assertEquals(listOf(first), verified.ledger.resumeDecision().verifiedPredecessors)
        val next = committed(store.prepare(verified, second))
        assertEquals(4L, next.revision)
        assertFalse(store.consume(permit))
        assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, store.admit(verified, second))
        assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, store.create("another", first))
    }

    @Test fun processReconstructionNeverRestoresPermitOrLiveVerification() {
        val backend = FakeBackend()
        val original = VerifiedCheckpointStore(backend)
        val before = committed(original.create("task-1", first))
        val permit = granted(original.admit(before, first))
        // Simulate process loss in the admission-to-executor gap.
        val reconstructed = VerifiedCheckpointStore(backend)
        val recovered = found(reconstructed)
        assertEquals(VerifiedCheckpointLedger.Uncertainty.RECOVERED_AFTER_RESTART,
            recovered.ledger.steps().last().uncertainty)
        assertFalse(reconstructed.consume(permit))
        assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, reconstructed.admit(recovered, first))
        assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, reconstructed.verifyLive(recovered, proof(first)))
        assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, reconstructed.reconcileVerified(recovered, proof(first), false))
        val verified = committed(reconstructed.reconcileVerified(recovered, proof(first), true))
        assertEquals(listOf(first), verified.ledger.resumeDecision().verifiedPredecessors)
        assertEquals(3L, verified.revision)
        // Even a surviving old store notices the new raw revision and fences its old permit.
        assertFalse(original.consume(permit))
        assertEquals(VerifiedCheckpointStore.ReadResult.Unavailable, original.load())
    }

    @Test fun failedCommitOrReadbackNeverGrantsPermitEvenWhenProcessMapChanged() {
        for (failure in listOf("false", "throw", "readback")) {
            val backend = FakeBackend()
            val store = VerifiedCheckpointStore(backend)
            val before = committed(store.create("task-1", first))
            when (failure) {
                "false" -> backend.failCommit = true
                "throw" -> backend.throwCommit = true
                "readback" -> backend.corruptReadback = true
            }
            assertEquals(VerifiedCheckpointStore.AdmissionResult.Unavailable, store.admit(before, first))
            assertEquals(VerifiedCheckpointStore.ReadResult.Unavailable, store.load())
            assertEquals(VerifiedCheckpointStore.AdmissionResult.Unavailable, store.admit(before, first))
            assertEquals(2, backend.commits)
            if (failure != "readback") {
                val restarted = VerifiedCheckpointStore(backend)
                val recovered = found(restarted)
                assertEquals(VerifiedCheckpointLedger.ResumeDirective.RECONCILE_UNCERTAIN,
                    recovered.ledger.resumeDecision().directive)
                assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, restarted.admit(recovered, first))
            }
        }
    }

    @Test fun interruptionBeforeConsumeInvalidatesPermit() {
        val store = VerifiedCheckpointStore(FakeBackend())
        val permit = granted(store.admit(committed(store.create("task-1", first)), first))
        val cancelled = committed(store.recordCancelled(permit.snapshot, first))
        assertFalse(store.consume(permit))
        assertEquals(VerifiedCheckpointLedger.Uncertainty.CANCELLED_AFTER_ADMISSION,
            cancelled.ledger.steps().last().uncertainty)
        assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, store.verifyLive(cancelled, proof(first)))
        assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, store.prepare(cancelled, second))
    }

    @Test fun corruptReadUnknownVersionAndSameRevisionDifferentFingerprintFailClosed() {
        for (raw in listOf("not-json", "{\"version\":2}", " ".repeat(65_537))) {
            val backend = FakeBackend(raw)
            val store = VerifiedCheckpointStore(backend)
            assertEquals(VerifiedCheckpointStore.ReadResult.Unavailable, store.load())
            assertEquals(VerifiedCheckpointStore.WriteResult.Unavailable, store.create("task-1", first))
            assertEquals(0, backend.commits)
        }
        val backend = FakeBackend()
        val before = committed(VerifiedCheckpointStore(backend).create("task-1", first))
        backend.raw = checkNotNull(backend.raw).replace("attempt-1", "attempt-other")
        val reconstructed = VerifiedCheckpointStore(backend)
        assertEquals(before.revision, found(reconstructed).revision)
        assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, reconstructed.admit(before, first))
        val unreadable = FakeBackend().apply { failRead = true }
        val failing = VerifiedCheckpointStore(unreadable)
        assertEquals(VerifiedCheckpointStore.ReadResult.Unavailable, failing.load())
        assertEquals(VerifiedCheckpointStore.WriteResult.Unavailable, failing.create("task-1", first))
    }
}
