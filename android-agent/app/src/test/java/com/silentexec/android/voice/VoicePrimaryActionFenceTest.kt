package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Test

/** Deterministic local receipt tests: no Android recognizer, permission, TTS or platform dispatch. */
class VoicePrimaryActionFenceTest {
    private class Fixture {
        val fence = VoicePrimaryActionFence()
        val owner = Any()
        var phase = VoicePhase.IDLE
        var capture: Any? = null
        var playback: Any? = null
        var available = true
        var current = true
        var allowed = true
        var arabic = false
        val effects = mutableListOf<VoicePrimaryPresentation>()
        init { check(fence.open(owner)) }
        fun render() = fence.publish(phase, capture, playback, available, current, allowed, arabic)
        fun click(receipt: Any?) = fence.claim(receipt, phase, capture, playback, available, current, allowed, arabic)
            ?.also { effects.add(it) }
        fun transition(next: VoicePhase, captureIdentity: Any? = null, playbackIdentity: Any? = null) {
            fence.invalidate()
            phase = next
            capture = captureIdentity
            playback = playbackIdentity
        }
    }

    @Test fun stableRenderAndDuplicateSharedPrimaryDispatchExactlyOnce() {
        val f = Fixture()
        val central = f.render()
        val footer = f.render()
        assertEquals(VoicePrimaryPresentation.START, central.presentation)
        assertSame(central.receipt, footer.receipt)
        assertEquals(VoicePrimaryPresentation.START, f.click(central.receipt))
        assertNull(f.click(footer.receipt))
        assertEquals(listOf(VoicePrimaryPresentation.START), f.effects)
    }

    @Test fun oldStartAndFinishCannotReplayAfterIdleAba() {
        val f = Fixture()
        val oldStart = f.render()
        assertEquals(VoicePrimaryPresentation.START, f.click(oldStart.receipt))
        f.transition(VoicePhase.LISTENING, Any())
        val oldFinish = f.render()
        f.transition(VoicePhase.IDLE)
        val newStart = f.render()
        assertNotSame(oldStart.receipt, newStart.receipt)
        assertNull(f.click(oldStart.receipt))
        assertNull(f.click(oldFinish.receipt))
        assertEquals(VoicePrimaryPresentation.START, f.click(newStart.receipt))
        assertEquals(listOf(VoicePrimaryPresentation.START, VoicePrimaryPresentation.START), f.effects)
    }

    @Test fun sameSpeakingPhaseWithReplacementUtteranceRejectsOldStop() {
        val f = Fixture()
        f.transition(VoicePhase.SPEAKING, playbackIdentity = Any())
        val oldStop = f.render()
        // Even a same-phase exact resource replacement invalidates the old receipt.
        f.playback = Any()
        assertNull(f.click(oldStop.receipt))
        val fresh = f.render()
        assertNotSame(oldStop.receipt, fresh.receipt)
        assertEquals(VoicePrimaryPresentation.STOP_PLAYBACK, f.click(fresh.receipt))
        assertEquals(listOf(VoicePrimaryPresentation.STOP_PLAYBACK), f.effects)
    }

    @Test fun oldOverlayCannotBorrowSamePhaseReplacement() {
        val f = Fixture()
        val old = f.render()
        f.fence.close()
        val replacement = Any()
        assertTrue(f.fence.open(replacement))
        val fresh = f.render()
        assertNotSame(old.receipt, fresh.receipt)
        assertFalse(f.fence.claimInitial(f.owner, f.phase, null, null, true))
        assertNull(f.click(old.receipt))
        assertNull(f.click(Any()))
        assertEquals(VoicePrimaryPresentation.START, f.click(fresh.receipt))
        assertEquals(listOf(VoicePrimaryPresentation.START), f.effects)
    }

    @Test fun exactStartDeniedOnLostOwnerPermissionOrDraftCannotBeReplayed() {
        val f = Fixture()
        val old = f.render()
        f.allowed = false
        assertNull(f.click(old.receipt))
        f.allowed = true
        val fresh = f.render()
        assertNotSame(old.receipt, fresh.receipt)
        assertNull(f.click(old.receipt))
        f.current = false
        assertNull(f.click(fresh.receipt))
        assertEquals(VoicePrimaryPresentation.DISABLED, f.render().presentation)
        f.current = true
        assertNull(f.click(fresh.receipt))
        assertTrue(f.effects.isEmpty())
    }

    @Test fun idleWithExactCapturePendingIsFinishingAndCannotRestart() {
        val f = Fixture()
        val inFlight = Any()
        f.transition(VoicePhase.LISTENING, inFlight)
        val finish = f.render()
        assertEquals(VoicePrimaryPresentation.FINISH_CAPTURE, f.click(finish.receipt))
        f.transition(VoicePhase.IDLE, inFlight)
        val finishing = f.render()
        assertEquals(VoicePrimaryPresentation.FINISHING, finishing.presentation)
        assertNull(finishing.receipt)
        assertNull(f.click(finish.receipt))
        assertFalse(f.fence.claimInitial(f.owner, f.phase, f.capture, null, true))
        f.transition(VoicePhase.IDLE)
        assertEquals(VoicePrimaryPresentation.START, f.click(f.render().receipt))
        assertEquals(listOf(VoicePrimaryPresentation.FINISH_CAPTURE, VoicePrimaryPresentation.START), f.effects)
    }

    @Test fun exactStoppingActionDoesNotDependOnDraftOrRecordPermission() {
        val f = Fixture()
        f.transition(VoicePhase.LISTENING, Any())
        val finish = f.render()
        f.allowed = false
        assertEquals(VoicePrimaryPresentation.FINISH_CAPTURE, f.click(finish.receipt))
        f.transition(VoicePhase.SPEAKING, playbackIdentity = Any())
        assertEquals(VoicePrimaryPresentation.STOP_PLAYBACK, f.click(f.render().receipt))
        assertEquals(listOf(VoicePrimaryPresentation.FINISH_CAPTURE, VoicePrimaryPresentation.STOP_PLAYBACK), f.effects)
    }

    @Test fun initialFreshComposerAdmissionIsSeparateAndOneUse() {
        val f = Fixture()
        f.available = false // Initial explicit tap may probe existing local availability.
        assertNull(f.render().receipt)
        assertFalse(f.fence.claimInitial(Any(), f.phase, null, null, true))
        assertTrue(f.fence.claimInitial(f.owner, f.phase, null, null, true))
        assertFalse(f.fence.claimInitial(f.owner, f.phase, null, null, true))
        f.available = true
        assertEquals(VoicePrimaryPresentation.START, f.click(f.render().receipt))
        assertFalse(f.fence.claimInitial(f.owner, f.phase, null, null, true))
    }

    @Test fun invalidatedOrDeniedInitialCannotResumeOnLaterGrantOrFocus() {
        val f = Fixture()
        assertFalse(f.fence.claimInitial(f.owner, f.phase, null, null, false))
        assertFalse(f.fence.claimInitial(f.owner, f.phase, null, null, true))
        f.fence.close()
        val next = Any()
        assertTrue(f.fence.open(next))
        f.fence.invalidate()
        assertFalse(f.fence.claimInitial(next, f.phase, null, null, true))
        assertTrue(f.effects.isEmpty())
    }

    @Test fun staleTerminalFromActualLocalFenceCannotPublishOrRetireNewReceipt() {
        val f = Fixture()
        val local = VoiceCaptureFence()
        val old = local.start()
        f.transition(VoicePhase.LISTENING, local.currentIdentity())
        val stale = f.render()
        val next = local.start()
        f.transition(VoicePhase.LISTENING, local.currentIdentity())
        val current = f.render()
        assertFalse(local.finish(old) { error("Stale terminal must not be delivered") })
        assertSame(next, local.currentIdentity())
        assertSame(current.receipt, f.render().receipt)
        assertNull(f.click(stale.receipt))
        assertEquals(VoicePrimaryPresentation.FINISH_CAPTURE, f.click(current.receipt))
    }

    @Test fun localeAndOwnerPresentationChangesInvalidateBeforeDispatch() {
        val f = Fixture()
        val old = f.render()
        f.arabic = true
        assertNull(f.click(old.receipt))
        val arabic = f.render()
        f.fence.invalidate()
        val replacement = f.render()
        assertNotSame(arabic.receipt, replacement.receipt)
        assertNull(f.click(arabic.receipt))
        assertEquals(VoicePrimaryPresentation.START, f.click(replacement.receipt))
    }
    @Test fun failedPrimaryStopRetainsHoldDespiteIdleAndWrongTerminal() {
        val hold = VoicePrimaryPlaybackHold()
        val f = Fixture()
        f.transition(VoicePhase.SPEAKING, playbackIdentity = "utterance-A")
        assertEquals(VoicePrimaryPresentation.STOP_PLAYBACK, f.click(f.render().receipt))
        hold.failedStop("utterance-A") // Local API failure/exception receipt.
        f.transition(VoicePhase.IDLE)
        f.allowed = !hold.isHeld
        assertTrue(hold.isHeld)
        assertNull(f.render().receipt)
        hold.terminal("utterance-B")
        hold.engineStopResult(false)
        assertTrue(hold.isHeld)
        assertNull(f.render().receipt)
        hold.terminal("utterance-A")
        assertFalse(hold.isHeld)
        f.allowed = !hold.isHeld
        assertEquals(VoicePrimaryPresentation.START, f.click(f.render().receipt))
    }

    @Test fun ambiguousPrimaryStopHoldRequiresSuccessfulSameEngineStop() {
        val hold = VoicePrimaryPlaybackHold()
        hold.failedStop("utterance-A")
        hold.failedStop("utterance-A")
        assertTrue(hold.ownsTerminal("utterance-A"))
        hold.failedStop("utterance-B")
        assertFalse(hold.ownsTerminal("utterance-A"))
        assertFalse(hold.ownsTerminal("utterance-B"))
        hold.terminal("utterance-A")
        hold.terminal("utterance-B")
        hold.engineStopResult(false)
        assertTrue(hold.isHeld)
        hold.engineStopResult(true)
        assertFalse(hold.isHeld)
        hold.failedStop(null)
        assertTrue(hold.isHeld)
        hold.terminal("unknown")
        assertTrue(hold.isHeld)
        hold.engineStopResult(true)
        assertFalse(hold.isHeld)
    }

    @Test fun failedPrimaryStopAllowsOnlyFreshExactStopRetryUntilSettled() {
        val hold = VoicePrimaryPlaybackHold()
        val f = Fixture()
        val target = "utterance-A"
        f.transition(VoicePhase.SPEAKING, playbackIdentity = target)
        val first = f.render()
        assertEquals(VoicePrimaryPresentation.STOP_PLAYBACK, f.click(first.receipt))
        hold.failedStop(target)
        f.allowed = !hold.isHeld
        val retry = f.render()
        assertEquals(VoicePrimaryPresentation.STOP_PLAYBACK, retry.presentation)
        assertNotSame(first.receipt, retry.receipt)
        assertNull(f.click(first.receipt))
        assertEquals(VoicePrimaryPresentation.STOP_PLAYBACK, f.click(retry.receipt))
        assertTrue(hold.isHeld)
        hold.engineStopResult(true)
        f.transition(VoicePhase.IDLE)
        f.allowed = !hold.isHeld
        assertEquals(VoicePrimaryPresentation.START, f.click(f.render().receipt))
    }

}
