package com.silentexec.android.ui

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.LocalLauncherIdentity
import com.silentexec.android.exec.LocalLauncherReviewStamp
import com.silentexec.android.ui.LocalLauncherConfirmationScope.Checkpoint
import org.junit.Assert.*
import org.junit.Test

class LocalLauncherConfirmationTest {
    private val owner = Any()
    private val chosen = LocalLauncherIdentity("com.example.fixture", "com.example.fixture.Main")
    private val label = "Fixture app"
    private val stamp = LocalLauncherReviewStamp(chosen, label, 10001, 4L, 10L, 20L, "a".repeat(64))

    private fun scope(
        owner: Any = this.owner,
        session: String = "fixture-session",
        draft: String = "  open Fixture app  ",
        source: InferenceSource = InferenceSource.OFFLINE,
        mode: ExecutionMode = ExecutionMode.INTERACTIVE,
        fastPath: Boolean = true,
        currentOwner: Boolean = true,
        resumed: Boolean = true,
        agentMode: Boolean = true,
        historyReady: Boolean = true,
        composerReviewed: Boolean = true,
        attachmentsEmpty: Boolean = true,
        runtimeIdle: Boolean = true,
        checkpoint: Checkpoint = Checkpoint.EMPTY,
        connected: Boolean = true,
        revision: Long = 0L
    ) = LocalLauncherConfirmationScope(
        owner, session, draft, source, mode, fastPath, currentOwner, resumed,
        agentMode, historyReady, composerReviewed, attachmentsEmpty, runtimeIdle, checkpoint, connected, revision
    )

    private fun begin(now: Long = 100L) = checkNotNull(
        LocalLauncherConfirmation.begin(scope(), stamp, hostFocused = true, nowMs = now)
    )

    private fun dismissed() = begin().also {
        assertTrue(it.approve(scope(), dialogFocused = true, nowMs = 200L))
        assertTrue(it.onDialogDismissed(210L))
    }

    private val rejected = LocalLauncherConfirmation.AfterDismiss.Rejected
    private val waiting = LocalLauncherConfirmation.AfterDismiss.WaitingForHost

    private fun claim(
        token: LocalLauncherConfirmation,
        scope: LocalLauncherConfirmationScope = this.scope(),
        focused: Boolean = true,
        fresh: LocalLauncherReviewStamp? = stamp,
        now: Long = 300L
    ) = token.consumeAfterDismiss(scope, focused, fresh, now)

    @Test fun ambiguousChoiceOnlyEditsAStillCurrentFocusedDraft() {
        val origin = scope(draft = "open Budget")
        val packages = listOf("com.fixture.first", "com.fixture.second")
        fun choose(current: LocalLauncherConfirmationScope, focused: Boolean = true,
                   selected: String = packages[1], opened: Long = 100L, now: Long = 101L) =
            currentLocalPackageDraftChoice(origin, current, selected, packages, focused, opened, now)
        assertEquals("open com.fixture.second", choose(scope(draft = "open Budget")))
        assertNull(choose(scope(draft = "open Budget"), focused = false))
        val boundary = 100L + LocalLauncherConfirmation.CONFIRM_WINDOW_MS
        assertEquals("open com.fixture.second", choose(scope(draft = "open Budget"), now = boundary - 1L))
        assertNull(choose(scope(draft = "open Budget"), now = boundary))
        assertNull(choose(scope(draft = "open Budget"), now = boundary + 1L))
        assertNull(choose(scope(draft = "open Budget"), now = 99L))
        assertNull(choose(scope(draft = "open Budget"), opened = -1L))
        assertNull(choose(scope(draft = "open Budget and search")))
        assertNull(choose(scope(draft = "open Budget", revision = 1L)))
        assertNull(choose(scope(draft = "open Budget", owner = Any())))
        assertNull(choose(scope(draft = "open Budget", checkpoint = Checkpoint.OCCUPIED)))
        assertNull(choose(scope(draft = "open Budget", connected = false)))
        assertNull(choose(scope(draft = "open Budget"), selected = "com.fixture.unoffered"))
        assertEquals("open Budget", origin.exactDraft)
    }

    @Test fun oneExplicitApprovalRequiresDismissalHostFocusAndFreshExactChoice() {
        val token = begin()
        assertTrue(token.approve(scope(), dialogFocused = true, nowMs = 200L))
        assertFalse(token.approve(scope(), dialogFocused = true, nowMs = 201L))
        assertTrue(token.onDialogDismissed(210L))
        assertSame(waiting, claim(token, focused = false, fresh = null, now = 211L))
        assertSame(waiting, claim(token, focused = false, fresh = null, now = 212L))
        val grant = claim(token, now = 213L) as LocalLauncherConfirmation.AfterDismiss.Consumed
        assertEquals(chosen, grant.stamp.identity)
        assertSame(rejected, claim(token, now = 214L))
        assertFalse(token.approve(scope(), dialogFocused = true, nowMs = 215L))
    }

    @Test fun noApprovalNoClaimAndNoImplicitReplayFromDismissal() {
        val noApproval = begin()
        assertFalse(noApproval.onDialogDismissed(101L))
        assertSame(rejected, claim(noApproval))
        val stillDialog = begin()
        assertTrue(stillDialog.approve(scope(), dialogFocused = true, nowMs = 200L))
        assertSame(rejected, claim(stillDialog))
        assertFalse(stillDialog.onDialogDismissed(301L))
        val unfocusedDialog = begin()
        assertFalse(unfocusedDialog.approve(scope(), dialogFocused = false, nowMs = 200L))
        assertFalse(unfocusedDialog.onDialogDismissed(210L))
        assertSame(rejected, claim(unfocusedDialog))
    }

    @Test fun cancellationInvalidatesPendingAndApprovedConsentWithoutChangingDraft() {
        for (stage in 0..2) {
            val origin = scope()
            val token = checkNotNull(LocalLauncherConfirmation.begin(origin, stamp, true, 100L))
            if (stage >= 1) assertTrue(token.approve(origin, true, 200L))
            if (stage >= 2) assertTrue(token.onDialogDismissed(210L))
            token.cancel()
            assertFalse(token.approve(origin, true, 220L))
            assertFalse(token.onDialogDismissed(221L))
            assertSame(rejected, claim(token, origin, now = 222L))
            assertEquals("  open Fixture app  ", origin.exactDraft)
        }
    }

    @Test fun scopeChangesCannotReuseConsentEvenIfLaterRestored() {
        val stale = listOf(
            scope(owner = Any()), scope(session = "other-session"), scope(draft = "open Fixture app"),
            scope(source = InferenceSource.LAN_BRIDGE), scope(source = InferenceSource.OPENAI_COMPAT),
            scope(mode = ExecutionMode.SILENT), scope(mode = ExecutionMode.DRY_RUN), scope(fastPath = false),
            scope(currentOwner = false), scope(resumed = false), scope(agentMode = false),
            scope(historyReady = false), scope(composerReviewed = false), scope(attachmentsEmpty = false),
            scope(runtimeIdle = false), scope(checkpoint = Checkpoint.OCCUPIED),
            scope(checkpoint = Checkpoint.UNKNOWN), scope(connected = false), scope(revision = 2L)
        )
        for (changed in stale) {
            val duringDialog = begin()
            assertFalse(duringDialog.approve(changed, true, 200L))
            assertFalse(duringDialog.approve(scope(), true, 201L))
            val afterDialog = dismissed()
            assertSame(rejected, claim(afterDialog, changed, focused = false, fresh = null))
            assertSame(rejected, claim(afterDialog, now = 301L))
        }
    }

    @Test fun invalidInitialScopeOrOwnerFocusCannotShowConsent() {
        val invalid = listOf(
            scope(session = ""), scope(draft = " "), scope(source = InferenceSource.OPENAI_COMPAT),
            scope(mode = ExecutionMode.SILENT), scope(mode = ExecutionMode.DRY_RUN),
            scope(fastPath = false), scope(currentOwner = false), scope(resumed = false),
            scope(agentMode = false), scope(historyReady = false), scope(composerReviewed = false),
            scope(attachmentsEmpty = false), scope(runtimeIdle = false), scope(checkpoint = Checkpoint.OCCUPIED),
            scope(checkpoint = Checkpoint.UNKNOWN), scope(connected = false),
            scope(revision = -1L), scope(revision = Long.MAX_VALUE)
        )
        for (changed in invalid) assertNull(LocalLauncherConfirmation.begin(changed, stamp, true, 100L))
        assertNull(LocalLauncherConfirmation.begin(scope(), stamp, false, 100L))
        assertNull(LocalLauncherConfirmation.begin(scope(), stamp, true, -1L))
        assertNull(LocalLauncherConfirmation.begin(scope(), stamp.copy(displayedLabel = ""), true, 100L))
    }

    @Test fun changedMissingAmbiguousOrReinstalledCandidateRejects() {
        val altered = listOf(
            stamp.copy(identity = LocalLauncherIdentity("com.example.other", "com.example.other.Main")),
            stamp.copy(identity = LocalLauncherIdentity(chosen.packageName, "com.example.fixture.Other")),
            stamp.copy(displayedLabel = "Changed fixture"),
            stamp.copy(uid = 10002),
            stamp.copy(versionCode = 5L),
            stamp.copy(firstInstallTime = 11L),
            stamp.copy(lastUpdateTime = 21L),
            stamp.copy(currentSignerSha256Set = "b".repeat(64)),
            null
        )
        for (fresh in altered) {
            val token = dismissed()
            assertSame(rejected, claim(token, fresh = fresh))
            assertSame(rejected, claim(token, now = 301L))
        }
    }

    @Test fun consentAndFocusDeadlinesAreFixedAndExclusive() {
        val expired = begin()
        assertFalse(expired.approve(scope(), true, 100L + LocalLauncherConfirmation.CONFIRM_WINDOW_MS))
        val nearLimit = begin()
        val approved = 100L + LocalLauncherConfirmation.CONFIRM_WINDOW_MS - 1
        assertTrue(nearLimit.approve(scope(), true, approved))
        assertFalse(nearLimit.approve(scope(), true, approved + 1))
        assertTrue(nearLimit.onDialogDismissed(approved + 10))
        val limit = approved + LocalLauncherConfirmation.RETURN_FOCUS_WINDOW_MS
        assertSame(waiting, claim(nearLimit, focused = false, fresh = null, now = limit - 1))
        assertSame(rejected, claim(nearLimit, now = limit))
        val lostDismiss = begin()
        assertTrue(lostDismiss.approve(scope(), true, 200L))
        assertFalse(lostDismiss.onDialogDismissed(200L + LocalLauncherConfirmation.RETURN_FOCUS_WINDOW_MS))
        assertSame(rejected, claim(lostDismiss, now = 2300L))
        val lastValid = dismissed()
        assertTrue(claim(lastValid, now = 200L + LocalLauncherConfirmation.RETURN_FOCUS_WINDOW_MS - 1)
            is LocalLauncherConfirmation.AfterDismiss.Consumed)
    }

    @Test fun monotonicRollbackCannotReviveOrExtendConsent() {
        val badApproval = begin()
        assertFalse(badApproval.approve(scope(), true, 99L))
        val badDismiss = begin()
        assertTrue(badDismiss.approve(scope(), true, 200L))
        assertFalse(badDismiss.onDialogDismissed(199L))
        val rolledBack = dismissed()
        assertSame(waiting, claim(rolledBack, focused = false, fresh = null, now = 350L))
        assertSame(rejected, claim(rolledBack, now = 349L))
        assertSame(rejected, claim(rolledBack, now = 351L))
    }

    @Test fun publicRepresentationsAreRedacted() {
        val raw = scope()
        val token = dismissed()
        val grant = claim(token) as LocalLauncherConfirmation.AfterDismiss.Consumed
        for (printed in listOf(raw.toString(), token.toString(), grant.toString())) {
            assertFalse(printed.contains(raw.exactDraft))
            assertFalse(printed.contains(raw.sessionId))
            assertFalse(printed.contains(chosen.packageName))
            assertFalse(printed.contains(label))
            assertFalse(printed.contains(stamp.currentSignerSha256Set))
        }
    }

    @Test fun pendingFocusFenceDoesNotReviveOnAwayAndBackBeforeDialog() {
        val fence = LocalLauncherReviewFocusFence()
        assertTrue(fence.hostFocusChanged(true))
        assertFalse(fence.hostFocusChanged(false))
        assertFalse(fence.hostFocusChanged(true))
        assertFalse(fence.beginOwnDialog())
        assertFalse(fence.approveOwnDialog(true))
    }

    @Test fun actualOwnModalTransitionAndApprovedReturnArePermittedOnce() {
        val fence = LocalLauncherReviewFocusFence()
        assertTrue(fence.beginOwnDialog())
        assertTrue(fence.ownDialogFocusChanged(false)) // not yet shown/focused
        assertTrue(fence.hostFocusChanged(false))
        assertTrue(fence.ownDialogFocusChanged(true))
        assertTrue(fence.approveOwnDialog(true))
        assertTrue(fence.ownDialogFocusChanged(false)) // intentional dismissal
        assertTrue(fence.hostFocusChanged(false)) // still waiting
        assertFalse(fence.isHostRegained())
        assertTrue(fence.hostFocusChanged(true))
        assertTrue(fence.isHostRegained())
        // A transient loss during re-resolution cannot be hidden by returning
        // to the same final host focus or equivalent scope.
        assertFalse(fence.hostFocusChanged(false))
        assertFalse(fence.hostFocusChanged(true))
        assertFalse(fence.isHostRegained())
    }

    @Test fun dialogFocusLossAndUnapprovedHostReturnAreTerminal() {
        val lostDialog = LocalLauncherReviewFocusFence()
        assertTrue(lostDialog.beginOwnDialog())
        assertTrue(lostDialog.hostFocusChanged(false))
        assertTrue(lostDialog.ownDialogFocusChanged(true))
        assertFalse(lostDialog.ownDialogFocusChanged(false))
        assertFalse(lostDialog.ownDialogFocusChanged(true))
        assertFalse(lostDialog.approveOwnDialog(true))
        val hostReturned = LocalLauncherReviewFocusFence()
        assertTrue(hostReturned.beginOwnDialog())
        assertTrue(hostReturned.hostFocusChanged(false))
        assertTrue(hostReturned.ownDialogFocusChanged(true))
        assertFalse(hostReturned.hostFocusChanged(true))
        assertFalse(hostReturned.approveOwnDialog(true))
    }

    @Test fun synchronousScopeMutationIsIrreversibleEvenIfSnapshotReturnsToOrigin() {
        val origin = scope()
        val token = begin()
        val fence = LocalLauncherReviewFocusFence()
        assertTrue(fence.beginOwnDialog())
        assertTrue(fence.hostFocusChanged(false))
        assertTrue(fence.ownDialogFocusChanged(true))
        // Activity mutation callback terminally releases the proposal and token,
        // before the first edit, not when a later snapshot observer runs.
        fence.invalidate()
        token.cancel()
        assertTrue(scope().matchesOrigin(origin))
        // A -> B -> A reproduces every visible value but not the synchronous revision.
        assertFalse(scope(revision = 2L).matchesOrigin(origin))
        assertFalse(fence.approveOwnDialog(true))
        assertFalse(token.approve(origin, true, 200L))
        assertSame(rejected, claim(token, origin))
        assertFalse(fence.hostFocusChanged(true))
    }

}
