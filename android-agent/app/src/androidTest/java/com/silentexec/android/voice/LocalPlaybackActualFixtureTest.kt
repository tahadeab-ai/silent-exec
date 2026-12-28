package com.silentexec.android.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/**
 * Real production controller and pre-existing Android TTS only. No Activity,
 * ASR, model, audio recording, engine installation, or synthesis file output.
 */
class LocalPlaybackActualFixtureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun assertOffline() {
        val manager = instrumentation.targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        assertNull("Active network present during playback fixture", manager.activeNetwork)
    }

    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private fun mark(language: String, result: String) {
        instrumentation.sendStatus(2, Bundle().apply {
            putString("local_playback_actual", "$language:$result")
        })
    }

    private data class Observation(val phase: VoicePhase, val message: String?)
    private fun observe(controller: VoiceController): Observation =
        Observation(controller.state.phase, controller.state.errorMessage)

    private fun waitForTerminal(controller: VoiceController): Observation {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        var value = main { observe(controller) }
        while (value.phase == VoicePhase.SPEAKING && SystemClock.elapsedRealtime() < deadline) {
            assertOffline()
            SystemClock.sleep(50)
            value = main { observe(controller) }
        }
        assertOffline()
        assertEquals("Current playback never delivered a terminal state", VoicePhase.IDLE, value.phase)
        return value
    }

    @Test fun realOfflineEngineAndLocalizedOutcome() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("localPlaybackActualFixture") == "true")
        assertOffline()
        assertNotEquals("Microphone permission must stay ungranted", PackageManager.PERMISSION_GRANTED,
            instrumentation.targetContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        var arabicUi = true
        var transcriptDelivered = false
        val controller = main {
            VoiceController(instrumentation.targetContext, isArabicUi = { arabicUi },
                onFinalTranscript = { transcriptDelivered = true }).also { it.state.isOverlayOpen = true }
        }
        try {
            // Give the OS engine one fixed startup window, not repeated speak probes.
            val startupDeadline = SystemClock.elapsedRealtime() + 12_000
            while (main { controller.availableVoices().isEmpty() } &&
                SystemClock.elapsedRealtime() < startupDeadline) SystemClock.sleep(200)
            for ((language, raw) in listOf("en" to "Synthetic playback check.",
                    "ar" to "اختبار قراءة نص تجريبي.")) {
                assertOffline()
                val useArabicUi = language == "en" // Deliberate opposite utterance language.
                val (declaredCompatible, initial) = main {
                    arabicUi = useArabicUi
                    val compatible = controller.availableVoices().any { it.locale.language == language }
                    controller.speak(raw)
                    compatible to observe(controller)
                }
                val failureTypes = LocalPlaybackSession.Failure.values()
                fun failureCode(message: String?): LocalPlaybackSession.Failure? =
                    failureTypes.singleOrNull { it.message(useArabicUi) == message }
                if (!declaredCompatible) {
                    assertEquals("No declared compatible voice must not queue speech", VoicePhase.IDLE, initial.phase)
                    val code = failureCode(initial.message)
                    if (code == LocalPlaybackSession.Failure.INITIALIZING) mark(language, "INITIALIZING_TIMEOUT")
                    assertTrue("Expected localized unavailable voice or failed engine",
                        code == LocalPlaybackSession.Failure.NO_LOCAL_VOICE ||
                            code == LocalPlaybackSession.Failure.ENGINE_UNAVAILABLE)
                    mark(language, if (code == LocalPlaybackSession.Failure.NO_LOCAL_VOICE)
                        "NO_LOCAL_VOICE" else "ENGINE_UNAVAILABLE")
                    continue
                }
                if (initial.phase != VoicePhase.SPEAKING) {
                    mark(language, "QUEUE_NOT_ACCEPTED_" + (failureCode(initial.message)?.name ?: "UNKNOWN"))
                    fail("Declared compatible voice did not enter actual playback")
                }
                assertNull("Queued playback should not retain a prior error", initial.message)
                val terminal = waitForTerminal(controller)
                when (failureCode(terminal.message)) {
                    LocalPlaybackSession.Failure.SYNTHESIS_ERROR -> mark(language, "CALLBACK_ERROR")
                    LocalPlaybackSession.Failure.INTERRUPTED -> mark(language, "CALLBACK_INTERRUPTED")
                    null -> {
                        assertNull("Unrecognized localized terminal message", terminal.message)
                        mark(language, "CALLBACK_DONE")
                    }
                    else -> fail("Unexpected terminal category after accepted playback")
                }

                if (terminal.message != null) continue // No repeated failed playback strategy.

                // A second actual queue tests explicit cancellation. Stop occurs in the
                // same main-thread turn so any posted old callback cannot own state.
                val accepted = main {
                    controller.speak(raw)
                    val started = controller.state.phase == VoicePhase.SPEAKING
                    controller.stopSpeaking()
                    started
                }
                assertTrue("Second compatible utterance did not queue for cancellation", accepted)
                SystemClock.sleep(500)
                assertOffline()
                val stopped = main { observe(controller) }
                assertEquals(VoicePhase.IDLE, stopped.phase)
                assertNull("Cancelled callback altered state", stopped.message)
                mark(language, "EXPLICIT_STOP_STABLE")
            }
            assertFalse("Playback invoked transcription callback", main { transcriptDelivered })
        } finally {
            main { controller.destroy() }
        }
        SystemClock.sleep(500)
        assertOffline()
        assertEquals(VoicePhase.IDLE, main { controller.state.phase })
        assertFalse(main { transcriptDelivered })
        mark("lifecycle", "DESTROYED_IDLE_NO_TRANSCRIPT")
    }
}
