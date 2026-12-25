package com.silentexec.android.core

import android.net.ConnectivityManager
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Actual isolated Android preferences; synthetic ledger transitions, no action dispatch. */
class VerifiedCheckpointPreferencesFixtureTest {
    @Test fun actualPrivatePreferencesAdmissionAndReconstruction() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("verifiedCheckpointPrefsFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        val name = "ci_verified_checkpoint_" + UUID.randomUUID().toString()
        val prefs = context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
        check(prefs.all.isEmpty())
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("verified_checkpoint_prefs", value) })
        try {
            val identity = VerifiedCheckpointLedger.Identity("fixture-step", "fixture-attempt")
            val first = VerifiedCheckpointStore(SharedPreferencesCheckpointBackend(prefs))
            val created = (first.create("fixture-task", identity) as VerifiedCheckpointStore.WriteResult.Committed).snapshot
            val permit = (first.admit(created, identity) as VerifiedCheckpointStore.AdmissionResult.Granted).permit
            assertEquals(2L, permit.snapshot.revision)
            assertEquals(1, prefs.all.size)
            val raw = org.json.JSONObject(prefs.all.values.single() as String)
            assertEquals(1, raw.getInt("version"))
            assertEquals(2L, raw.getLong("revision"))
            assertEquals("fixture-task", raw.getString("taskId"))
            assertEquals("UNCERTAIN", raw.getJSONArray("steps").getJSONObject(0).getString("phase"))
            mark("actual_private_commit_readback_before_permit")
            assertTrue(first.consume(permit))
            assertFalse(first.consume(permit))
            // No Android action is invoked by this fixture.
            mark("one_use_process_local_permit")

            // Fresh store instance over the actual preferences. Not process death.
            val reconstructed = VerifiedCheckpointStore(SharedPreferencesCheckpointBackend(prefs))
            val restored = (reconstructed.load() as VerifiedCheckpointStore.ReadResult.Found).snapshot
            assertEquals(VerifiedCheckpointLedger.Uncertainty.RECOVERED_AFTER_RESTART,
                restored.ledger.steps().single().uncertainty)
            assertFalse(reconstructed.consume(permit))
            assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, reconstructed.admit(restored, identity))
            mark("fresh_store_reconstruction_no_replay_permit")

            val proof = VerifiedCheckpointLedger.Proof(identity, "fixture-observation",
                VerifiedCheckpointLedger.EvidenceSource.INDEPENDENT_POSTCONDITION,
                freshAfterAdmission = true, postconditionMatches = true)
            assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, reconstructed.verifyLive(restored, proof))
            assertEquals(VerifiedCheckpointStore.WriteResult.Rejected, reconstructed.reconcileVerified(restored, proof, false))
            val verified = (reconstructed.reconcileVerified(restored, proof, true) as VerifiedCheckpointStore.WriteResult.Committed).snapshot
            assertEquals(3L, verified.revision)
            assertEquals(listOf(identity), verified.ledger.resumeDecision().verifiedPredecessors)
            assertEquals(VerifiedCheckpointStore.AdmissionResult.Rejected, reconstructed.admit(restored, identity))
            assertFalse(first.consume(permit))
            mark("synthetic_review_proof_cas_retains_predecessor")
        } finally {
            // Only this generated test file is deleted; never the production or legacy slot.
            check(context.deleteSharedPreferences(name))
        }
    }
}
