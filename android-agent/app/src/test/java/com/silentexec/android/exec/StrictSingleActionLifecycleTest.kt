package com.silentexec.android.exec

import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.explicitAppLaunchReviewCheckpoint
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.exec.StrictGenericActionGate.AttemptReceipt
import com.silentexec.android.exec.StrictGenericActionGate.Effect
import com.silentexec.android.exec.StrictGenericActionGate.Kind
import com.silentexec.android.exec.StrictGenericActionGate.Request
import com.silentexec.android.exec.StrictGenericActionGate.Target
import com.silentexec.android.exec.StrictGenericActionGate.Ticket
import com.silentexec.android.exec.StrictGenericDirectAttempt.Result
import com.silentexec.android.exec.StrictSingleActionLifecycle.Outcome
import com.silentexec.android.exec.StrictSingleActionLifecycle.SaveAdmission
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import org.junit.Assert.*
import org.junit.Test

/** Pure lifecycle/receipt ownership tests, not Android or model-execution evidence. */
class StrictSingleActionLifecycleTest {
    private val lock = Any()
    private val checkpoint = strictGenericReviewCheckpoint()
    private val identity = LocalLauncherIdentity("fixture.app", "fixture.app.MainActivity")
    private val option = CompressedUiElement(1, "CheckBox", "Fixture option", 20, 40,
        true, false, false, true, false, false, "fixture:id/option")
    private val window = IndexedPlanningWindow(identity.packageName, 7, 1, listOf(option))
    private val offered = CompactAgentTargetAdmission(setOf(1), setOf(1), emptySet())

    private fun lifecycle() = StrictSingleActionLifecycle(lock, checkpoint, identity)
    private fun ready(w: IndexedPlanningWindow = window) = StrictGenericPlanningResult.Ready(w)
    private fun ticket(w: IndexedPlanningWindow = window): Ticket =
        checkNotNull(StrictGenericActionGate.bind(ready(w), offered, Request(Kind.CLICK, Target.Id(1))))

    // Existing actual ticket/receipt pure boundary, no platform call in JVM tests.
    private fun begun(t: Ticket): AttemptReceipt {
        val receipt = checkNotNull(StrictGenericActionGate.claim(t, ready(t.planned),
            serviceConnected = true, policyAndApprovalCurrent = true, checkpointCurrent = true,
            cancelled = false))
        assertTrue(receipt.beginAttempt(false))
        return receipt
    }

    private fun launched(c: StrictSingleActionLifecycle) {
        assertEquals(SaveAdmission.OWNED_READY, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
        assertTrue(c.canClaimLaunchUnderLock())
        assertTrue(c.launchClaimedUnderLock())
        assertFalse(c.launchClaimedUnderLock())
        assertTrue(c.launchVerifiedUnderLock(ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE))
        assertFalse(c.launchVerifiedUnderLock(ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE))
    }

    private fun pinned(c: StrictSingleActionLifecycle) {
        launched(c)
        assertTrue(c.pinFrameUnderLock(ready()))
        assertFalse(c.pinFrameUnderLock(ready()))
    }

    @Test fun everyTransitionRequiresExistingOwnerLockAndStrictMarker() {
        val c = lifecycle()
        assertThrows(IllegalStateException::class.java) { c.stopUnderLock() }
        assertThrows(IllegalStateException::class.java) { c.savedUnderLock(EmptyTaskSaveResult.SAVED) }
        assertThrows(IllegalStateException::class.java) { c.settleUnderLock(null) { true } }
        assertThrows(IllegalArgumentException::class.java) {
            StrictSingleActionLifecycle(lock, explicitAppLaunchReviewCheckpoint(), identity)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StrictSingleActionLifecycle(lock, checkpoint.copy(stepHistory = listOf("forbidden raw history")), identity)
        }
    }

    @Test fun missingOrUncertainSaveNeverOwnsCheckpointOrAdmission() = synchronized(lock) {
        for (result in EmptyTaskSaveResult.entries.filter { it != EmptyTaskSaveResult.SAVED }) {
            val c = lifecycle()
            assertEquals(SaveAdmission.NOT_OWNED, c.savedUnderLock(result))
            assertEquals(SaveAdmission.REJECTED_STALE, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
            assertFalse(c.canClaimLaunchUnderLock())
            assertFalse(c.launchClaimedUnderLock())
            assertFalse(c.possibleEffectUnderLock())
            val terminal = c.settleUnderLock(null) { error("must not retire unowned checkpoint") }
            assertEquals(Outcome.NO_OWNED_MARKER, terminal.outcome)
            assertEquals(SaveAdmission.REJECTED_STALE, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
            assertFalse(c.canClaimLaunchUnderLock())
            assertSame(terminal, c.settleUnderLock(null) { error("must not retire unowned checkpoint") })
            assertSame(terminal, c.stopUnderLock())
        }
    }

    @Test fun stopBeforeLaunchPreventsClaimAndRetiresExactlyOwnedMarkerOnce() = synchronized(lock) {
        val c = lifecycle()
        assertEquals(SaveAdmission.OWNED_READY, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
        assertNull(c.stopUnderLock())
        assertFalse(c.launchClaimedUnderLock())
        assertFalse(c.possibleEffectUnderLock())
        var retires = 0
        val result = c.settleUnderLock(null) { assertSame(checkpoint, it); retires++; true }
        assertEquals(Outcome.NO_DISPATCH, result?.outcome)
        assertSame(result, c.stopUnderLock())
        assertSame(result, c.settleUnderLock(null) { error("second retirement") })
        assertEquals(1, retires)
    }

    @Test fun stopAfterLaunchClaimButBeforeVerifiedObservationPreservesReview() = synchronized(lock) {
        val c = lifecycle()
        assertEquals(SaveAdmission.OWNED_READY, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
        assertTrue(c.launchClaimedUnderLock())
        assertTrue(c.possibleEffectUnderLock())
        assertNull(c.stopUnderLock())
        assertFalse(c.launchVerifiedUnderLock(ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE))
        assertFalse(c.launchVerifiedUnderLock(ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE))
        assertEquals(Outcome.REVIEW_ONLY,
            c.settleUnderLock(null) { error("possible effect cannot retire") }?.outcome)
    }

    @Test fun launchVerifiedThenModelAbstainsOrStopKeepsHonestLaunchOnly() = synchronized(lock) {
        for (stop in listOf(false, true)) {
            val c = lifecycle()
            pinned(c)
            val t = ticket()
            assertTrue(c.bindTicketUnderLock(t))
            assertTrue(c.canClaimActionUnderLock(t))
            if (stop) {
                assertNull(c.stopUnderLock())
                assertFalse(c.canClaimActionUnderLock(t))
            }
            val result = c.settleUnderLock(Result.NoDispatch) { assertSame(checkpoint, it); true }
            assertEquals(Outcome.LAUNCH_ONLY, result?.outcome)
            assertFalse(c.canClaimActionUnderLock(t))
            assertSame(result, c.stopUnderLock())
        }
    }

    @Test fun frameAndTicketMustRemainExactCurrentSelectedPackageWindowAndOrientation() = synchronized(lock) {
        val bad = lifecycle()
        launched(bad)
        assertFalse(bad.pinFrameUnderLock(ready(window.copy(packageName = "foreign.app"))))
        assertFalse(bad.pinFrameUnderLock(ready()))
        assertEquals(Outcome.LAUNCH_ONLY, bad.settleUnderLock(null) { true }?.outcome)
        for (changed in listOf(window.copy(windowId = 8), window.copy(orientation = 2),
            window.copy(packageName = "foreign.app"))) {
            val c = lifecycle()
            pinned(c)
            assertFalse(c.bindTicketUnderLock(ticket(changed)))
            assertFalse(c.bindTicketUnderLock(ticket()))
            assertEquals(Outcome.LAUNCH_ONLY, c.settleUnderLock(null) { true }?.outcome)
        }
        val c = lifecycle()
        pinned(c)
        val t = ticket()
        assertTrue(c.bindTicketUnderLock(t))
        assertFalse(c.bindTicketUnderLock(ticket()))
        assertFalse(c.canClaimActionUnderLock(ticket()))
        assertTrue(c.canClaimActionUnderLock(t))
    }

    @Test fun forgedAdmittedWithAuthenticConsumedReceiptCannotRetireOrClaimVerifiedEffect() = synchronized(lock) {
        val c = lifecycle()
        pinned(c)
        val t = ticket()
        assertTrue(c.bindTicketUnderLock(t))
        assertTrue(c.canClaimActionUnderLock(t))
        val receipt = begun(t)
        assertTrue(c.actionBegunUnderLock(receipt))
        assertFalse(c.canClaimActionUnderLock(t))
        assertTrue(receipt.consumeDirectAttempt())
        // The public result constructor cannot authenticate the actual runner.
        val result = c.settleUnderLock(Result.Admitted(receipt, Effect.VERIFIED_PROGRESS)) {
            error("forged/unbound result cannot retire")
        }
        assertEquals(Outcome.REVIEW_ONLY, result.outcome)
        assertSame(result, c.stopUnderLock())
        assertSame(result, c.settleUnderLock(null) { error("terminal already committed") })
    }

    @Test fun stopAfterBegunOrDifferentReceiptOrUnconsumedReceiptNeverRetires() = synchronized(lock) {
        for (case in 0..2) {
            val c = lifecycle()
            pinned(c)
            val t = ticket()
            assertTrue(c.bindTicketUnderLock(t))
            val receipt = begun(t)
            assertTrue(c.actionBegunUnderLock(receipt))
            if (case != 2) assertTrue(receipt.consumeDirectAttempt())
            if (case == 0) assertNull(c.stopUnderLock())
            val returned = if (case == 1) begun(ticket()).also { assertTrue(it.consumeDirectAttempt()) } else receipt
            assertEquals(Outcome.REVIEW_ONLY,
                c.settleUnderLock(Result.Admitted(returned, Effect.VERIFIED_PROGRESS)) {
                    error("uncertain effect cannot retire")
                }?.outcome)
        }
    }

    @Test fun mismatchedOrDuplicateBegunReceiptMarksPossibleEffectAndReview() = synchronized(lock) {
        for (duplicate in listOf(false, true)) {
            val c = lifecycle()
            pinned(c)
            val t = ticket()
            assertTrue(c.bindTicketUnderLock(t))
            val receipt = begun(if (duplicate) t else ticket(window.copy(windowId = 8)))
            if (duplicate) assertTrue(c.actionBegunUnderLock(receipt))
            assertFalse(c.actionBegunUnderLock(receipt))
            assertTrue(c.possibleEffectUnderLock())
            assertEquals(Outcome.REVIEW_ONLY, c.settleUnderLock(Result.NoDispatch) {
                error("begun receipt mismatch must retain review")
            }?.outcome)
        }
    }

    @Test fun uncertainOrMissingResultAfterAdmissionNeverRetires() = synchronized(lock) {
        for (mode in 0..2) {
            val c = lifecycle()
            pinned(c)
            val t = ticket()
            assertTrue(c.bindTicketUnderLock(t))
            val receipt = begun(t)
            assertTrue(c.actionBegunUnderLock(receipt))
            assertTrue(receipt.consumeDirectAttempt())
            val result = when (mode) {
                0 -> null
                1 -> Result.Admitted(receipt, Effect.UNCERTAIN)
                else -> Result.Admitted(receipt, Effect.VERIFIED_PROGRESS)
            }
            var retires = 0
            val settled = c.settleUnderLock(result) { retires++; false }
            assertEquals(Outcome.REVIEW_ONLY, settled.outcome)
            assertEquals(0, retires)
            assertSame(settled, c.stopUnderLock())
        }
    }
    @Test fun reentrantSettlementCallbackCannotRetireTwiceOrPublishVerifiedOutcome() = synchronized(lock) {
        val c = lifecycle()
        pinned(c)
        var retireCalls = 0
        val settled = c.settleUnderLock(Result.NoDispatch) {
            retireCalls++
            c.settleUnderLock(null) { error("no reentrant retirement") }
            true
        }
        assertEquals(1, retireCalls)
        assertEquals(Outcome.CLEANUP_UNCERTAIN, settled?.outcome)
        assertSame(settled, c.stopUnderLock())
    }
    @Test fun settleBeforeSavePermanentlyClosesAndCannotAdmitLateSavedResult() = synchronized(lock) {
        val c = lifecycle()
        val terminal = c.settleUnderLock(null) { error("no owned marker") }
        assertEquals(Outcome.NO_OWNED_MARKER, terminal.outcome)
        assertSame(terminal, c.stopUnderLock())
        assertSame(terminal, c.settleUnderLock(Result.NoDispatch) { error("no owned marker") })
        assertEquals(SaveAdmission.REJECTED_STALE, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
        assertFalse(c.canClaimLaunchUnderLock())
        assertFalse(c.launchClaimedUnderLock())
        assertFalse(c.possibleEffectUnderLock())
    }

    @Test fun successfulSaveAfterStopStillOwnsExactMarkerButCannotDispatch() = synchronized(lock) {
        val c = lifecycle()
        assertNull(c.stopUnderLock())
        assertEquals(SaveAdmission.OWNED_NOT_ADMISSIBLE, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
        assertFalse(c.canClaimLaunchUnderLock())
        assertFalse(c.launchClaimedUnderLock())
        var retireCalls = 0
        val result = c.settleUnderLock(null) { assertSame(checkpoint, it); retireCalls++; true }
        assertEquals(Outcome.NO_DISPATCH, result.outcome)
        assertSame(result, c.settleUnderLock(null) { error("retired already") })
        assertEquals(1, retireCalls)
    }

    @Test fun alreadyDirectConsumedReceiptCannotBeAdmittedEvenIfOtherwiseExact() = synchronized(lock) {
        val c = lifecycle()
        pinned(c)
        val t = ticket()
        assertTrue(c.bindTicketUnderLock(t))
        val receipt = begun(t)
        assertTrue(receipt.consumeDirectAttempt())
        assertFalse(c.actionBegunUnderLock(receipt))
        assertTrue(c.possibleEffectUnderLock())
        assertEquals(Outcome.REVIEW_ONLY, c.settleUnderLock(Result.Admitted(receipt, Effect.VERIFIED_PROGRESS)) {
            error("possible effect cannot retire")
        }.outcome)
    }

    @Test fun noMarkerAndUnexpectedAdmittedResultRecordsConservativeReviewWithoutRetirement() = synchronized(lock) {
        val c = lifecycle()
        val receipt = begun(ticket())
        assertTrue(receipt.consumeDirectAttempt())
        val result = c.settleUnderLock(Result.Admitted(receipt, Effect.VERIFIED_PROGRESS)) {
            error("unowned marker cannot retire")
        }
        assertEquals(Outcome.REVIEW_ONLY, result.outcome)
        assertTrue(c.possibleEffectUnderLock())
        assertEquals(SaveAdmission.REJECTED_STALE, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
    }

    @Test fun failedExactRetirementOfLaunchOnlyIsCleanupUncertain() = synchronized(lock) {
        val c = lifecycle()
        launched(c)
        var retires = 0
        val result = c.settleUnderLock(Result.NoDispatch) { assertSame(checkpoint, it); retires++; false }
        assertEquals(Outcome.CLEANUP_UNCERTAIN, result.outcome)
        assertSame(result, c.stopUnderLock())
        assertEquals(1, retires)
    }
    @Test fun unexpectedBegunReceiptBeforeSaveClosesAdmissionAndPreservesReview() = synchronized(lock) {
        val c = lifecycle()
        val receipt = begun(ticket())
        assertFalse(c.actionBegunUnderLock(receipt))
        assertTrue(c.possibleEffectUnderLock())
        assertEquals(SaveAdmission.REJECTED_STALE, c.savedUnderLock(EmptyTaskSaveResult.SAVED))
        assertEquals(Outcome.REVIEW_ONLY, c.settleUnderLock(null) {
            error("no owned marker; possible effect")
        }.outcome)
    }
}
