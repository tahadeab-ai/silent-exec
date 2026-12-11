package com.silentexec.android

import com.silentexec.android.voice.VoiceCaptureFence
import com.silentexec.android.voice.appendVoiceDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCaptureFenceTest {
    @Test fun delayedFinalCannotSubmitAfterClosing() {
        val capture = VoiceCaptureFence()
        val old = capture.start()
        capture.cancel()
        assertFalse(capture.isCurrent(old))
        assertFalse(capture.finish(old))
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
