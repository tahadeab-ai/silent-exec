package com.silentexec.android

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

    @Test fun explicitReadAloudRefusesActiveAndFinishingCaptureThenRequiresFreshTap() {
        val capture = VoiceCaptureFence()
        val token = capture.start()
        var queued = 0
        var refused = 0
        var finalized = 0
        val read = { capture.requestExplicitPlayback({ refused++ }) { queued++ } }

        assertFalse(read())
        assertTrue(capture.isCurrent(token))
        assertEquals(0, queued)
        assertEquals(1, refused)

        // Platform stopListening requests a final result without releasing ownership.
        // A second explicit tap and a passive completion must still not start TTS.
        assertFalse(read())
        assertFalse(capture.runWhenInactive { queued++ })
        assertTrue(capture.isCurrent(token))
        assertEquals(0, queued)
        assertEquals(2, refused)

        assertTrue(capture.finish(token) { finalized++ })
        assertFalse(capture.finish(token) { finalized++ })
        assertEquals(1, finalized)
        assertEquals(0, queued) // No deferred playback after final.
        assertTrue(read())
        assertEquals(1, queued)
        assertEquals(2, refused)
    }

    @Test fun explicitReadAloudRefusalDoesNotCancelReplacementOrReplayAfterClose() {
        val capture = VoiceCaptureFence()
        val stale = capture.start()
        val current = capture.start()
        var queued = 0
        var refused = 0

        assertFalse(capture.requestExplicitPlayback({ refused++ }) { queued++ })
        assertFalse(capture.finish(stale))
        assertTrue(capture.isCurrent(current))
        capture.cancel() // Explicit close, not playback arbitration.
        assertFalse(capture.finish(current))
        assertEquals(0, queued)
        assertEquals(1, refused)
        assertTrue(capture.requestExplicitPlayback({ refused++ }) { queued++ })
        assertEquals(1, queued)
        assertEquals(1, refused)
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
