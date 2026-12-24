package com.silentexec.android.ui

import org.junit.Assert.*
import org.junit.Test

class PendingIncomingDraftTest {
    @Test fun firstCommandSurvivesEmptyAndLaterCommands() {
        val slot = PendingIncomingDraft()
        val first = IncomingDraft("first", command = true)
        slot.offerInitial(first)
        slot.offer(null)
        slot.offer(IncomingDraft("  ", command = true))
        slot.offer(IncomingDraft("second", command = true))
        slot.offerInitial(IncomingDraft("recreated", command = true))
        assertEquals(first, slot.take())
        assertNull(slot.take())
        slot.offerInitial(first)
        assertNull(slot.take())
    }

    @Test fun latestSharedTextOverridesAndCommandCannotDisplaceIt() {
        val slot = PendingIncomingDraft()
        slot.offerInitial(null)
        slot.offer(IncomingDraft("command", command = true))
        slot.offer(IncomingDraft("first share", command = false))
        slot.offer(IncomingDraft("second share", command = false))
        slot.offer(IncomingDraft("  ", command = false))
        slot.offer(IncomingDraft("later command", command = true))
        assertEquals(IncomingDraft("second share", command = false), slot.take())
        assertNull(slot.take())
    }

    @Test fun finalClearDiscardsPendingWithoutReplayingInitialIntent() {
        val slot = PendingIncomingDraft()
        slot.offerInitial(IncomingDraft("old", command = true))
        slot.clear()
        slot.offerInitial(IncomingDraft("old", command = true))
        assertNull(slot.take())
    }
}
