package com.silentexec.android.voice

import android.net.ConnectivityManager
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Capability-only fixture: never records audio, speaks, or tests speech accuracy. */
@RunWith(AndroidJUnit4::class)
class LocalSpeechCapabilityFixtureTest {
    @Test
    fun actualDeviceCapabilitiesNeverSelectNetworkVoiceOrRecognizer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("localSpeechCapabilityFixture"))
        val context = inst.targetContext
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertNull(connectivity.activeNetwork)
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("local_speech_capability", stage) })

        inst.runOnMainSync {
            val platformAvailable = runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
            assertEquals(platformAvailable, LocalSpeechRuntime.isRecognitionAvailable(context))
            if (platformAvailable) {
                LocalSpeechRuntime.createRecognizer(context).destroy()
            } else {
                assertTrue(runCatching { LocalSpeechRuntime.createRecognizer(context) }.isFailure)
            }
        }
        evidence("actual_api_guard_matches_on_device_availability")

        val init = CountDownLatch(1)
        val result = AtomicInteger(TextToSpeech.ERROR)
        var tts: TextToSpeech? = null
        try {
            inst.runOnMainSync {
                tts = TextToSpeech(context) { status ->
                    result.set(status)
                    init.countDown()
                }
            }
            val initialized = init.await(15, TimeUnit.SECONDS) && result.get() == TextToSpeech.SUCCESS
            inst.runOnMainSync {
                val voices = if (initialized) tts?.voices.orEmpty().map(LocalSpeechRuntime::describe) else emptyList()
                for (locale in listOf(Locale.forLanguageTag("ar"), Locale.US)) {
                    val selected = LocalSpeechRuntime.selectVoice(voices, locale, preferredName = "")
                    val eligible = voices.filter { !it.requiresNetwork && !it.notInstalled && it.locale.language == locale.language }
                    if (eligible.isEmpty()) {
                        assertNull(selected)
                    } else {
                        val accepted = checkNotNull(selected)
                        assertTrue(accepted in eligible)
                        assertFalse(accepted.requiresNetwork)
                        assertFalse(accepted.notInstalled)
                    }
                }
            }
            evidence("arabic_english_voice_selection_is_embedded_or_unavailable")
        } finally {
            inst.runOnMainSync { tts?.shutdown() }
        }
        assertNull(connectivity.activeNetwork)
        evidence("offline_no_audio_or_speech_request")
    }
}
