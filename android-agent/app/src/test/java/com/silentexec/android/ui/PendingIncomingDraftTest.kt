package com.silentexec.android.ui

import org.junit.Assert.*
import org.junit.Test

class PendingIncomingDraftTest {
    @Test fun sharePreservesEditableTextInBothLanguages() {
        assertEquals("existing draft\n\nshared text",
            mergeIncomingDraft("existing draft", IncomingDraft("shared text", command = false)))
        assertEquals("مسودة عربية\n\nنص مشارك",
            mergeIncomingDraft("مسودة عربية", IncomingDraft("نص مشارك", command = false)))
        assertEquals("shared text",
            mergeIncomingDraft("", IncomingDraft("shared text", command = false)))
    }

    @Test fun commandStillFillsOnlyBlankComposerAndEmptyIncomingIsIgnored() {
        assertNull(mergeIncomingDraft("existing", IncomingDraft("command", command = true)))
        assertEquals("command", mergeIncomingDraft(" ", IncomingDraft("command", command = true)))
        assertNull(mergeIncomingDraft("existing", IncomingDraft("  ", command = false)))
        assertNull(mergeIncomingDraft("existing", null))
    }

    @Test fun externalDraftLimitRejectsRatherThanTruncatingOrReplacing() {
        val current = "a".repeat(MAX_INCOMING_DRAFT_CHARS - 3)
        val exact = IncomingDraft("ب", command = false)
        val excessive = IncomingDraft("اب", command = false)
        assertFalse(incomingDraftWouldExceedLimit(current, exact))
        assertEquals(current + "\n\nب", mergeIncomingDraft(current, exact))
        assertTrue(incomingDraftWouldExceedLimit(current, excessive))
        assertNull(mergeIncomingDraft(current, excessive))
        val oversized = IncomingDraft("x".repeat(MAX_INCOMING_DRAFT_CHARS + 1), command = false)
        assertTrue(incomingDraftWouldExceedLimit("", oversized))
        assertNull(mergeIncomingDraft("", oversized))
        // A command which is already ineligible to replace text remains ignored.
        assertFalse(incomingDraftWouldExceedLimit(current, oversized.copy(command = true)))
        assertNull(mergeIncomingDraft(current, oversized.copy(command = true)))
    }

    @Test fun firstCommandSurvivesEmptyAndLaterCommands() {
        val slot = PendingIncomingDraft()
        val first = IncomingDraft("first", command = true)
        slot.offerInitial { first }
        slot.offer(null)
        slot.offer(IncomingDraft("  ", command = true))
        slot.offer(IncomingDraft("second", command = true))
        slot.offerInitial { IncomingDraft("recreated", command = true) }
        assertEquals(first, slot.take())
        assertNull(slot.take())
        slot.offerInitial { first }
        assertNull(slot.take())
    }

    @Test fun latestSharedTextOverridesAndCommandCannotDisplaceIt() {
        val slot = PendingIncomingDraft()
        slot.offerInitial { null }
        slot.offer(IncomingDraft("command", command = true))
        slot.offer(IncomingDraft("first share", command = false))
        slot.offer(IncomingDraft("second share", command = false))
        slot.offer(IncomingDraft("  ", command = false))
        slot.offer(IncomingDraft("later command", command = true))
        assertEquals(IncomingDraft("second share", command = false), slot.take())
        assertNull(slot.take())
    }

    @Test fun savedHandledMarkerSkipsInitialReplayButFreshShareStillWorks() {
        val original = PendingIncomingDraft()
        original.offerInitial { IncomingDraft("original share", command = false) }
        assertFalse(original.initialHandled)
        assertEquals("original share", original.take()?.text)
        original.markInitialHandled()
        assertTrue(original.initialHandled)

        val restored = PendingIncomingDraft()
        restored.offerInitial(restoredHandled = original.initialHandled) {
            error("A handled launch payload must not be read again")
        }
        assertTrue(restored.initialHandled)
        assertNull(restored.take())
        restored.offer(IncomingDraft("fresh share", command = false))
        assertEquals("fresh share", restored.take()?.text)
    }

    @Test fun unhandledWaitDoesNotSuppressLaunchOnNewProcess() {
        val waiting = PendingIncomingDraft()
        val draft = IncomingDraft("waiting share", command = false)
        waiting.offerInitial { draft }
        assertFalse(waiting.initialHandled)
        val restored = PendingIncomingDraft()
        restored.offerInitial(restoredHandled = waiting.initialHandled) { draft }
        assertEquals(draft, restored.take())
        restored.markInitialHandled()
        assertTrue(restored.initialHandled)
    }

    @Test fun finalClearDiscardsPendingWithoutReplayingInitialIntent() {
        val slot = PendingIncomingDraft()
        slot.offerInitial { IncomingDraft("old", command = true) }
        slot.clear()
        slot.offerInitial { IncomingDraft("old", command = true) }
        assertNull(slot.take())
    }

    @Test fun genericShareRequiresReviewForExistingOrBusyComposer() {
        val share = IncomingDraft("external", false)
        assertTrue(requiresIncomingReview("original", share, false))
        assertTrue(requiresIncomingReview("", share, true))
        assertFalse(requiresIncomingReview("", share, false))
        assertFalse(requiresIncomingReview("original", IncomingDraft("command", true), false))
    }

    @Test fun pendingReviewRetainsFirstTextUntilExplicitAcceptOrIgnore() {
        val slot = PendingIncomingDraft()
        val original = IncomingDraft("shared", false)
        assertTrue(slot.offerReview(original))
        assertFalse(slot.offerReview(IncomingDraft("second", false)))
        assertSame(original, slot.review)
        var composer = "original draft"
        assertFalse(slot.acceptReview(original.copy(), composer) { error("stale authority") })
        assertEquals("original draft", composer)
        assertTrue(slot.acceptReview(original, composer) { composer = it; true })
        assertEquals("original draft\n\nshared", composer)
        assertNull(slot.review)
        val ignored = IncomingDraft("ignored", false)
        assertTrue(slot.offerReview(ignored))
        assertTrue(slot.ignoreReview(ignored))
        assertEquals("original draft\n\nshared", composer)
        assertNull(slot.review)
    }

    @Test fun reviewRestoresOnceWithoutReplayAndRechecksCurrentBudget() {
        val slot = PendingIncomingDraft()
        slot.restoreReviewOnce("external")
        val review = requireNotNull(slot.review)
        slot.restoreReviewOnce("must not replace")
        assertSame(review, slot.review)
        assertFalse(slot.acceptReview(review, "x".repeat(MAX_COMPOSER_CHARS)) { error("oversized") })
        assertFalse(slot.acceptReview(review, "draft") { false })
        assertSame(review, slot.review)
        val restored = PendingIncomingDraft()
        restored.restoreReviewOnce(review.text)
        restored.offerInitial(restoredHandled = true) { error("must not replay") }
        assertEquals("external", restored.review?.text)
        assertNull(restored.take())
        assertTrue(restored.ignoreReview(requireNotNull(restored.review)))
        restored.restoreReviewOnce("external")
        assertNull(restored.review)
    }
}
