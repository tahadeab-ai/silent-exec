package com.silentexec.android

import com.silentexec.android.voice.VoiceActionKind
import com.silentexec.android.voice.VoicePhase
import com.silentexec.android.voice.VoiceUiState
import com.silentexec.android.voice.VoiceCaptureFence
import com.silentexec.android.voice.VoicePlaybackFence
import com.silentexec.android.voice.appendVoiceDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCaptureFenceTest {
    @Test fun playbackOnlyAcceptsTheCurrentUtteranceOnce() {
        val playback = VoicePlaybackFence()
        val previous = playback.start()
        val current = playback.start()
        assertFalse(playback.finish(null))
        assertFalse(playback.finish(previous))
        assertTrue(playback.finish(current))
        assertFalse(playback.finish(current))
    }

    @Test fun stoppedPlaybackRejectsDelayedCallbacks() {
        val playback = VoicePlaybackFence()
        val stopped = playback.start()
        playback.cancel()
        assertFalse(playback.finish(stopped))
        assertTrue(playback.finish(playback.start()))
    }

    @Test fun delayedFinalCannotSubmitAfterClosing() {
        val capture = VoiceCaptureFence()
        val old = capture.start()
        capture.cancel()
        assertFalse(capture.isCurrent(old))
        assertFalse(capture.finish(old))
    }

    @Test fun onlyTheCurrentCaptureCanReleaseTheRecognizerOnce() {
        val capture = VoiceCaptureFence()
        val stale = capture.start()
        val current = capture.start()
        var releases = 0
        assertFalse(capture.finish(stale) { releases++ })
        assertTrue(capture.isCurrent(current))
        assertTrue(capture.finish(current) {
            assertFalse(capture.isCurrent(current))
            releases++
        })
        assertFalse(capture.finish(current) { releases++ })
        assertEquals(1, releases)
    }

    @Test fun failedPlatformCaptureClearsTokenAndAllowsRetry() {
        val capture = VoiceCaptureFence()
        lateinit var failed: Any
        var failures = 0
        capture.launch(startPlatformCapture = { token ->
            failed = token
            throw SecurityException("Synthetic permission change")
        }, onStartFailure = { failures++ })
        assertEquals(1, failures)
        assertFalse(capture.isCurrent(failed))
        val retry = capture.start()
        assertFalse(capture.finish(failed))
        assertTrue(capture.finish(retry))
    }

    @Test fun automaticSpeechDoesNotInterruptCaptureOrWaitingForFinal() {
        val capture = VoiceCaptureFence()
        var playbacks = 0
        assertTrue(capture.runWhenInactive { playbacks++ })

        val token = capture.start()
        assertFalse(capture.runWhenInactive { playbacks++ })
        // Finish recording requests the recognizer's result, but keeps its callback token alive.
        assertTrue(capture.isCurrent(token))
        assertFalse(capture.runWhenInactive { playbacks++ })
        assertEquals(1, playbacks)
        assertTrue(capture.finish(token))
        assertTrue(capture.runWhenInactive { playbacks++ })

        val cancelled = capture.start()
        assertFalse(capture.runWhenInactive { playbacks++ })
        capture.cancel()
        assertFalse(capture.finish(cancelled))
        assertTrue(capture.runWhenInactive { playbacks++ })
        assertEquals(3, playbacks)
    }

    @Test fun finalizationIsSingleAndKeepsExactCaptureActive() {
        val capture = VoiceCaptureFence()
        val token = capture.start()
        assertTrue(capture.hasActiveCapture())
        assertTrue(capture.activeToken() === token)
        assertTrue(capture.beginFinalization(token))
        assertTrue(capture.isFinalizing(token))
        assertFalse(capture.beginFinalization(token))
        assertFalse(capture.runWhenInactive { error("Cannot play during finalization") })
        assertTrue(capture.finish(token))
        assertFalse(capture.hasActiveCapture())
        assertFalse(capture.isFinalizing(token))
        assertFalse(capture.finish(token))
    }

    @Test fun staleFinalizationOrTimeoutCannotOwnReplacementCapture() {
        val capture = VoiceCaptureFence()
        val old = capture.start()
        assertTrue(capture.beginFinalization(old))
        val current = capture.start()
        assertFalse(capture.isCurrent(old))
        assertFalse(capture.isFinalizing(old))
        assertFalse(capture.beginFinalization(old))
        assertFalse(capture.finish(old))
        assertTrue(capture.isCurrent(current))
        assertFalse(capture.isFinalizing(current))
        assertTrue(capture.beginFinalization(current))
        capture.cancel()
        assertFalse(capture.isFinalizing(current))
        assertFalse(capture.hasActiveCapture())
    }

    @Test fun actualPendingExpiryRejectsReadyStaleAndCompletedTokens() {
        val capture = VoiceCaptureFence()
        val startup = capture.start()
        var expired = 0
        assertTrue(capture.expirePending(startup, false) { expired++ })
        assertFalse(capture.expirePending(startup, false) { expired++ })

        val ready = capture.start()
        assertTrue(capture.markReady(ready))
        assertFalse(capture.expirePending(ready, false) { expired++ })
        assertTrue(capture.beginFinalization(ready))
        assertFalse(capture.markReady(ready))
        assertFalse(capture.expirePending(ready, false) { expired++ })
        assertTrue(capture.expirePending(ready, true) { expired++ })
        assertFalse(capture.finish(ready))

        val replacement = capture.start()
        assertFalse(capture.expirePending(ready, true) { expired++ })
        assertFalse(capture.expirePending(replacement, true) { expired++ })
        assertTrue(capture.isCurrent(replacement))
        assertEquals(2, expired)
    }

    @Test fun rapidRenderedFinishCannotBecomeCancelAndFinalStillArrives() {
        val state = VoiceUiState()
        state.isOverlayOpen = true
        val capture = VoiceCaptureFence()
        val token = capture.start()
        state.phase = VoicePhase.LISTENING
        val renderedFinish = state.renderedAction(capture.activeToken())
        assertEquals(VoiceActionKind.FINISH, renderedFinish.kind)
        assertTrue(state.acceptsRenderedAction(renderedFinish, capture.activeToken()))
        assertTrue(capture.beginFinalization(token))
        state.phase = VoicePhase.FINALIZING
        // A second event from the still-rendered Finish cannot cancel.
        assertFalse(state.acceptsRenderedAction(renderedFinish, capture.activeToken()))
        assertTrue(capture.isFinalizing(token))
        var finalCallbacks = 0
        assertTrue(capture.finish(token) { finalCallbacks++ })
        state.phase = VoicePhase.IDLE
        assertFalse(state.acceptsRenderedAction(renderedFinish, capture.activeToken()))
        assertFalse(capture.finish(token) { finalCallbacks++ })
        assertEquals(1, finalCallbacks)
    }

    @Test fun oldStartCannotControlNewOverlayAndFreshCancelRevokesExactCapture() {
        val state = VoiceUiState()
        state.isOverlayOpen = true
        val capture = VoiceCaptureFence()
        val oldStart = state.renderedAction(capture.activeToken())
        assertEquals(VoiceActionKind.START, oldStart.kind)
        assertTrue(state.acceptsRenderedAction(oldStart, capture.activeToken()))
        state.isOverlayOpen = false
        assertFalse(state.acceptsRenderedAction(oldStart, capture.activeToken()))
        state.isOverlayOpen = true
        assertFalse(state.acceptsRenderedAction(oldStart, capture.activeToken()))
        val freshStart = state.renderedAction(capture.activeToken())
        assertTrue(state.acceptsRenderedAction(freshStart, capture.activeToken()))
        val token = capture.start()
        state.phase = VoicePhase.STARTING
        assertFalse(state.acceptsRenderedAction(freshStart, capture.activeToken()))
        state.phase = VoicePhase.LISTENING
        assertTrue(capture.beginFinalization(token))
        state.phase = VoicePhase.FINALIZING
        val freshCancel = state.renderedAction(capture.activeToken())
        assertEquals(VoiceActionKind.CANCEL, freshCancel.kind)
        assertTrue(state.acceptsRenderedAction(freshCancel, capture.activeToken()))
        capture.cancel()
        state.phase = VoicePhase.IDLE
        assertFalse(capture.finish(token))
        assertFalse(state.acceptsRenderedAction(freshCancel, capture.activeToken()))
    }

    @Test fun renderedActionAlsoRequiresExactCaptureAndPlaybackGeneration() {
        val state = VoiceUiState()
        state.isOverlayOpen = true
        val capture = VoiceCaptureFence()
        val first = capture.start()
        state.phase = VoicePhase.LISTENING
        val finish = state.renderedAction(first)
        val replacement = capture.start()
        assertFalse(state.acceptsRenderedAction(finish, replacement))
        capture.cancel()
        state.phase = VoicePhase.SPEAKING
        val stop = state.renderedAction(null)
        assertTrue(state.acceptsRenderedAction(stop, null))
        state.invalidateRenderedActions()
        assertFalse(state.acceptsRenderedAction(stop, null))
        assertTrue(state.acceptsRenderedAction(state.renderedAction(null), null))
        state.phase = VoicePhase.IDLE
        val start = state.renderedAction(null)
        state.selectRecognitionLanguage(false, preferArabic = true)
        assertFalse(state.acceptsRenderedAction(start, null))
    }

    @Test fun latestCaptureAcceptsOnlyOneFinal() {
        val capture = VoiceCaptureFence()
        val previous = capture.start()
        val current = capture.start()
        assertFalse(capture.finish(previous))
        assertTrue(capture.finish(current))
        assertFalse(capture.finish(current))
    }

    @Test fun transcriptsAppendToTheDraftWithoutReplacingTypedText() {
        assertEquals("اعرض التفاصيل", appendVoiceDraft("اعرض ", " التفاصيل "))
        assertEquals("Show details", appendVoiceDraft("Show", "details"))
        assertEquals("Keep this draft", appendVoiceDraft("Keep this draft", " "))
    }
}
