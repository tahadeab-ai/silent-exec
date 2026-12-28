package com.silentexec.android.exec

import com.silentexec.android.exec.StrictSearchEventLease.Event
import org.junit.Assert.*
import org.junit.Test

class StrictSearchEventLeaseTest {
    private fun lease() = StrictSearchEventLease("fixture.host", "fixture.target")
    private fun targetLease() = lease().also {
        assertTrue(it.launchGranted())
        assertTrue(it.targetVerified())
    }

    @Test fun eventNeverGrantsTargetProofAndExactCurrentGenerationRequired() {
        val l = lease()
        l.observe(Event.STATE, "fixture.host", 1)
        assertNull(l.beginTargetProof())
        assertFalse(l.cleanTarget())
        assertTrue(l.launchGranted())
        l.observe(Event.STATE, "fixture.target", 8)
        assertNull(l.beginTargetProof())
        assertTrue(l.targetVerified())
        assertFalse(l.cleanTarget())
        val old = requireNotNull(l.beginTargetProof())
        l.observe(Event.CONTENT, "fixture.target", 8)
        assertFalse(l.acceptTargetProof(old, "fixture.target", 8))
        val fresh = requireNotNull(l.beginTargetProof())
        assertTrue(l.acceptTargetProof(fresh, "fixture.target", 8))
        assertFalse(l.acceptTargetProof(fresh, "fixture.target", 8))
        assertTrue(l.cleanTarget())
        l.observe(Event.STATE, "fixture.target", 9)
        assertFalse(l.cleanTarget())
        assertTrue(l.acceptTargetProof(requireNotNull(l.beginTargetProof()), "fixture.target", 9))
        assertTrue(l.cleanTarget())
    }

    @Test fun unknownOrForeignStateTransitionIrrevocablyRevokesAndCannotBeRevived() {
        for (packageName in listOf(null, "other.app", "fixture.host")) {
            val l = targetLease()
            val proof = requireNotNull(l.beginTargetProof())
            l.observe(Event.STATE, packageName, 7)
            assertFalse(l.isLive())
            assertFalse(l.acceptTargetProof(proof, "fixture.target", 8))
            l.observe(Event.STATE, "fixture.target", 8)
            assertNull(l.beginTargetProof())
            assertFalse(l.targetVerified())
            assertFalse(l.cleanTarget())
        }
        val before = lease()
        before.observe(Event.STATE, "fixture.target", 8)
        assertFalse(before.launchGranted())
        val missingWindow = targetLease()
        missingWindow.observe(Event.STATE, "fixture.target", -1)
        assertFalse(missingWindow.isLive())
    }

    @Test fun foreignContentOnlyDirtiesAndIndependentForeignActiveProofRevokes() {
        val l = targetLease()
        val old = requireNotNull(l.beginTargetProof())
        l.observe(Event.CONTENT, "unrelated.inactive", 99)
        assertTrue(l.isLive())
        assertFalse(l.acceptTargetProof(old, "fixture.target", 8))
        assertFalse(l.cleanTarget())
        assertFalse(l.acceptTargetProof(requireNotNull(l.beginTargetProof()), "other.active", 9))
        assertFalse(l.isLive())
        assertNull(l.beginTargetProof())
    }

    @Test fun staleDifferentMissionProofAndCloseCannotAffectNewLease() {
        val old = targetLease()
        val proof = requireNotNull(old.beginTargetProof())
        val fresh = targetLease()
        assertFalse(fresh.acceptTargetProof(proof, "fixture.target", 8))
        old.close()
        old.observe(Event.STATE, "other.app", 8)
        assertFalse(old.isLive())
        assertTrue(fresh.isLive())
        assertTrue(fresh.acceptTargetProof(requireNotNull(fresh.beginTargetProof()), "fixture.target", 8))
        assertTrue(fresh.cleanTarget())
    }

    @Test fun privateProofIssuerCannotBeClonedAndForeignConsumptionIsTerminal() {
        val l = targetLease()
        val genuine = requireNotNull(l.beginTargetProof())
        // Guessing a generation and supplying any caller-owned seal is never
        // equivalent to the private issuer, even with the same target/window.
        val fabricated = StrictSearchEventLease.Proof(Any(), 2L)
        assertFalse(l.acceptTargetProof(fabricated, "fixture.target", 8))
        assertFalse(l.cleanTarget())
        assertTrue(l.acceptTargetProof(genuine, "fixture.target", 8))
        val other = targetLease()
        val foreign = requireNotNull(other.beginTargetProof())
        assertFalse(l.acceptTargetProof(foreign, "fixture.target", 8))
        assertFalse(other.acceptTargetProof(foreign, "fixture.target", 8))
    }

    @Test fun firstDeliveredTargetStateLatchesTransferBeforeIndependentTargetVerification() {
        val aba = lease()
        assertTrue(aba.launchGranted())
        aba.observe(Event.STATE, "fixture.host", 1)
        aba.observe(Event.STATE, "fixture.target", 8)
        aba.observe(Event.STATE, "fixture.host", 1)
        aba.observe(Event.STATE, "fixture.target", 8)
        assertFalse(aba.isLive())
        assertFalse(aba.targetVerified())

        val expected = lease()
        assertTrue(expected.launchGranted())
        expected.observe(Event.STATE, "fixture.host", 1)
        expected.observe(Event.STATE, "fixture.host", 1)
        expected.observe(Event.STATE, "fixture.target", 8)
        expected.observe(Event.STATE, "fixture.target", 9)
        assertTrue(expected.targetVerified())
        assertTrue(expected.acceptTargetProof(requireNotNull(expected.beginTargetProof()), "fixture.target", 9))
    }

    @Test fun missingExactInstalledSlotCannotSealEvenWithVerifiedCleanProof() {
        val l = targetLease()
        assertTrue(l.acceptTargetProof(requireNotNull(l.beginTargetProof()), "fixture.target", 8))
        assertFalse(l.sealVerifiedTerminal { false })
        assertFalse(l.isLive())
        assertFalse(l.sealVerifiedTerminal { true })
        val closed = targetLease()
        assertTrue(closed.acceptTargetProof(requireNotNull(closed.beginTargetProof()), "fixture.target", 8))
        closed.close()
        assertFalse(closed.sealVerifiedTerminal { true })
    }

    @Test fun terminalSealRequiresCurrentProofAndNeverPermitsNewProofOrTransfer() {
        val l = targetLease()
        assertFalse(l.sealVerifiedTerminal { true })
        assertTrue(l.acceptTargetProof(requireNotNull(l.beginTargetProof()), "fixture.target", 8))
        l.observe(Event.CONTENT, "fixture.target", 8)
        assertFalse(l.sealVerifiedTerminal { true })
        assertTrue(l.acceptTargetProof(requireNotNull(l.beginTargetProof()), "fixture.target", 8))
        assertTrue(l.sealVerifiedTerminal { true })
        assertFalse(l.cleanTarget())
        assertNull(l.beginTargetProof())
        assertFalse(l.launchGranted())
        assertFalse(l.targetVerified())
        assertFalse(l.sealVerifiedTerminal { true })
        l.close()
        assertFalse(l.isLive())
    }
    @Test fun fixtureWindowRelationUsesProvenWindowOnlyWithoutChangingAbaRevocation() {
        val recorder = LocalSearchMissionFixtureDiagnostics.Recorder()
        val l = StrictSearchEventLease("fixture.host", "fixture.target", fixtureDiagnostics = true,
            fixtureOverlay = recorder::overlaySnapshot)
        l.fixtureProvenHostWindow(1)
        assertTrue(l.launchGranted())
        recorder.recordOverlay(LocalSearchMissionFixtureDiagnostics.OverlayTransition.SHOW_QUEUED)
        l.observe(Event.STATE, "fixture.target", 8, l.fixtureOverlayAtEvent())
        assertEquals(StrictSearchEventLease.EventWindowRelation.TARGET_UNPROVEN,
            requireNotNull(l.fixtureSnapshot()).eventWindowRelation)
        recorder.recordOverlay(LocalSearchMissionFixtureDiagnostics.OverlayTransition.BACKGROUND_QUEUED)
        recorder.recordOverlay(LocalSearchMissionFixtureDiagnostics.OverlayTransition.BACKGROUND_EXECUTED)
        l.observe(Event.STATE, "fixture.host", 9, l.fixtureOverlayAtEvent())
        val evidence = requireNotNull(l.fixtureSnapshot())
        assertEquals(StrictSearchEventLease.EventWindowRelation.HOST_DIFFERENT, evidence.eventWindowRelation)
        assertEquals(StrictSearchEventLease.Denial.UNEXPECTED_HOST, evidence.lastDenial)
        assertTrue(evidence.revoked)
        assertTrue(requireNotNull(evidence.overlayAtEvent).backgroundExecuted)
        assertFalse(requireNotNull(evidence.overlayAtEvent).visibilityVisible)
        recorder.recordOverlay(LocalSearchMissionFixtureDiagnostics.OverlayTransition.VISIBILITY_VISIBLE)
        assertFalse(requireNotNull(l.fixtureSnapshot()?.overlayAtEvent).visibilityVisible)
        l.observe(Event.STATE, "fixture.target", 8, l.fixtureOverlayAtEvent())
        assertFalse(l.isLive())
        assertFalse(l.targetVerified())

        val same = StrictSearchEventLease("fixture.host", "fixture.target", fixtureDiagnostics = true)
        same.fixtureProvenHostWindow(1)
        assertTrue(same.launchGranted())
        same.observe(Event.STATE, "fixture.target", 8)
        same.observe(Event.STATE, "fixture.host", 1)
        assertEquals(StrictSearchEventLease.EventWindowRelation.HOST_SAME,
            requireNotNull(same.fixtureSnapshot()).eventWindowRelation)
        assertFalse(same.isLive())
    }

    @Test fun fixtureTargetRelationNeverUsesDeliveredEventAsIndependentProof() {
        val l = StrictSearchEventLease("fixture.host", "fixture.target", fixtureDiagnostics = true)
        assertTrue(l.launchGranted())
        l.observe(Event.STATE, "fixture.target", 8)
        assertTrue(l.targetVerified())
        l.observe(Event.CONTENT, "fixture.target", 8)
        assertEquals(StrictSearchEventLease.EventWindowRelation.TARGET_UNPROVEN,
            requireNotNull(l.fixtureSnapshot()).eventWindowRelation)
        assertTrue(l.acceptTargetProof(requireNotNull(l.beginTargetProof()), "fixture.target", 8))
        l.observe(Event.CONTENT, "fixture.target", 8)
        assertEquals(StrictSearchEventLease.EventWindowRelation.TARGET_SAME,
            requireNotNull(l.fixtureSnapshot()).eventWindowRelation)
        l.observe(Event.CONTENT, "fixture.target", 9)
        assertEquals(StrictSearchEventLease.EventWindowRelation.TARGET_DIFFERENT,
            requireNotNull(l.fixtureSnapshot()).eventWindowRelation)
        assertFalse(l.cleanTarget())
        assertNull(lease().fixtureSnapshot())
    }

}
