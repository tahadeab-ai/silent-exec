package com.silentexec.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VoiceCapabilityDiagnosticsTest {
    @Test fun olderAndroidDoesNotProbeUnsupportedApi() {
        var called = false
        assertEquals(LocalRecognitionAvailability.UNSUPPORTED_ANDROID,
            LocalSpeechRuntime.recognitionAvailability(30) { called = true; true })
        assertFalse(called)
    }

    @Test fun missingOrThrowingProviderIsNotAnOfflineRecognizer() {
        assertEquals(LocalRecognitionAvailability.PROVIDER_UNAVAILABLE,
            LocalSpeechRuntime.recognitionAvailability(31) { false })
        assertEquals(LocalRecognitionAvailability.PROVIDER_UNAVAILABLE,
            LocalSpeechRuntime.recognitionAvailability(31) { error("service unavailable") })
    }

    @Test fun compatibleProviderCanBeRecheckedAfterSetup() {
        var installed = false
        assertEquals(LocalRecognitionAvailability.PROVIDER_UNAVAILABLE,
            LocalSpeechRuntime.recognitionAvailability(31) { installed })
        installed = true
        assertEquals(LocalRecognitionAvailability.AVAILABLE,
            LocalSpeechRuntime.recognitionAvailability(31) { installed })
    }
}
