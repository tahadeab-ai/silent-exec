package com.silentexec.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceCapabilityDiagnosticsTest {
    @Test fun changingRecognitionLanguageClearsOnlyPreviousLanguageError() {
        val state = VoiceUiState()
        state.recordRecognitionLanguageUnavailable("Arabic unavailable")
        state.selectRecognitionLanguage(true, preferArabic = true)
        assertTrue(state.languageUnavailable)
        assertEquals("Arabic unavailable", state.errorMessage)

        state.selectRecognitionLanguage(false, preferArabic = true)
        assertEquals(false, state.requestedArabic)
        assertFalse(state.languageUnavailable)
        assertNull(state.errorMessage)

        state.recordRecognitionLanguageUnavailable("English unavailable")
        state.selectRecognitionLanguage(true, preferArabic = true)
        assertEquals(true, state.requestedArabic)
        assertFalse(state.languageUnavailable)
        assertNull(state.errorMessage)
    }

    @Test fun changingRecognitionLanguagePreservesProviderErrorEvenAfterLanguageError() {
        val state = VoiceUiState()
        state.recordRecognitionLanguageUnavailable("Arabic unavailable")
        state.recognitionAvailability = LocalRecognitionAvailability.PROVIDER_UNAVAILABLE
        state.errorMessage = "Provider unavailable"
        state.selectRecognitionLanguage(false, preferArabic = true)
        assertEquals(false, state.requestedArabic)
        assertEquals(LocalRecognitionAvailability.PROVIDER_UNAVAILABLE, state.recognitionAvailability)
        assertEquals("Provider unavailable", state.errorMessage)
        assertFalse(state.languageUnavailable)
        assertEquals(VoicePhase.IDLE, state.phase)
    }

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
