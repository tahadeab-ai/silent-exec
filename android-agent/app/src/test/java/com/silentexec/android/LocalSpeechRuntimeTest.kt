package com.silentexec.android

import com.silentexec.android.voice.LocalSpeechRuntime
import com.silentexec.android.voice.LocalSpeechRuntime.VoiceOption
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class LocalSpeechRuntimeTest {
    @Test fun olderAndroidNeverChecksOrStartsPlatformRecognition() {
        var probes = 0
        for (sdk in 26..30) {
            assertFalse(LocalSpeechRuntime.canUseOnDeviceRecognizer(sdk) { probes++; true })
        }
        assertEquals(0, probes)
    }

    @Test fun onDeviceAvailabilityFailsClosed() {
        assertTrue(LocalSpeechRuntime.canUseOnDeviceRecognizer(31) { true })
        assertFalse(LocalSpeechRuntime.canUseOnDeviceRecognizer(35) { false })
        assertFalse(LocalSpeechRuntime.canUseOnDeviceRecognizer(35) { throw IllegalStateException("provider") })
    }

    @Test fun excludesNetworkAndUninstalledVoicesEvenIfPreferred() {
        val embedded = VoiceOption("local", Locale("ar", "SA"), false)
        val voices = listOf(
            VoiceOption("cloud", Locale("ar", "SA"), true),
            VoiceOption("not-installed", Locale("ar", "SA"), false, true),
            VoiceOption("english", Locale.US, false), embedded
        )
        for (preferred in listOf("cloud", "not-installed", "english", "local", "")) {
            assertEquals(embedded, LocalSpeechRuntime.selectVoice(voices, Locale("ar"), preferred))
        }
    }

    @Test fun noMatchingLocalVoiceMeansNoSynthesis() {
        assertNull(LocalSpeechRuntime.selectVoice(
            listOf(VoiceOption("cloud-ar", Locale("ar"), true), VoiceOption("local-en", Locale.US, false)),
            Locale("ar"), "cloud-ar"
        ))
    }

    @Test fun exactLocaleAndValidPreferenceAreRespected() {
        val us = VoiceOption("z-US", Locale.US, false)
        val uk = VoiceOption("a-UK", Locale.UK, false)
        assertEquals(us, LocalSpeechRuntime.selectVoice(listOf(uk, us), Locale.US, ""))
        assertEquals(uk, LocalSpeechRuntime.selectVoice(listOf(uk, us), Locale.US, "a-UK"))
    }
}
