package com.silentexec.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Model-free source contract for the two microphone permission entry points.
 * The ActivityResult callback may arrive after the initiating UI changes.
 * It must not be able to resume recording merely because access was granted.
 * This is not a real permission dialog, device microphone or ASR test.
 */
class MicrophonePermissionSourceContractTest {
    private fun activitySource(): String {
        val relative = "java/com/silentexec/android/ui/MainActivity.kt"
        return sequenceOf(
            File("src/main/$relative"),
            File("app/src/main/$relative"),
            File("android-agent/app/src/main/$relative")
        ).firstOrNull { it.isFile }?.readText()
            ?: error("Cannot locate MainActivity source")
    }

    private fun section(source: String, start: String, end: String): String {
        assertEquals("Exactly one start anchor", 1, source.split(start).size - 1)
        val remaining = source.substringAfter(start)
        assertTrue("End anchor follows start", remaining.contains(end))
        return remaining.substringBefore(end).trim()
    }

    @Test
    fun grantAndDenialCallbackOnlyUpdatePermissionAndReportFeedback() {
        val source = activitySource()
        // Exact allowed callback body: grant/denial cannot call the voice
        // handler, arm an overlay, start capture, launch another permission
        // request or leave an auto-resume flag for a later activity context.
        val actual = section(source,
            "private val recordAudioLauncher = registerForActivityResult(",
            "private val notificationsPermissionLauncher = registerForActivityResult(")
        val expected = """
            ActivityResultContracts.RequestPermission()
                ) { granted ->
                    uiState.microphoneEnabled = granted
                    if (granted) {
                        // Granting access (including from Settings) is not consent to
                        // capture audio. A fresh explicit microphone tap starts dictation.
                        Toast.makeText(
                            this,
                            if (uiState.isArabic) "تم منح إذن الميكروفون. اضغط زر الميكروفون لبدء الإدخال الصوتي."
                            else "Microphone permission granted. Tap the microphone to start voice input.",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        uiState.traceItems.add(
                            TraceItem.Error(
                                message = if (uiState.isArabic) "يرجى منح إذن الميكروفون للإدخال الصوتي" else "Microphone permission required for voice input"
                            )
                        )
                    }
                }
        """.trimIndent()
        // Line-wise trim tolerates formatting only; all executable lines
        // and the bilingual notice must remain the reviewed allowed body.
        fun normalized(text: String) = text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }.toList()
        assertEquals(normalized(expected), normalized(actual))
    }

    @Test
    fun settingsRequestDoesNotStartVoiceAndFreshMicTapStillRequiresActualPermission() {
        val source = activitySource()
        val settings = section(source, "onRequestMicrophone = {", "checkpointCleanupRetryId =")
        val expectedSettings = """
            beforeLocalLaunchScopeMutation()
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                uiState.microphoneEnabled = true
            }
        },
        """.trimIndent()
        fun normalized(text: String) = text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }.toList()
        assertEquals(normalized(expectedSettings), normalized(settings))
        val explicitMic = section(source, "private fun onVoiceButtonClicked() {", "private fun selectPreset(")
        val expectedMic = """
            if (!ownsPrimaryVoiceActivity() || voiceController?.state?.isOverlayOpen == true) return
            beforeLocalLaunchScopeMutation()
            if (!ownsPrimaryVoiceActivity()) return
            if (currentVoiceDraftScope() == null) {
                voiceDraftNotice()
                return
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                if (!ownsPrimaryVoiceActivity()) return
                recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            if (!ownsPrimaryVoiceActivity()) return
            if (openOwnedVoiceDraftOverlay()) {
                val origin = voiceDraftFence.currentOrigin(currentVoiceDraftScope()) ?: return
                voiceController?.startInitialOwnedVoice(origin)
            }
        }
        """.trimIndent()
        assertEquals(normalized(expectedMic), normalized(explicitMic))
        // The new draft owner admits only the existing eligible foreground Chat,
        // and overlay admission itself does not dispatch audio.
        val open = section(source,
            "private fun openOwnedVoiceDraftOverlay(): Boolean {",
            "private fun closeOwnedVoiceDraftOverlay()")
        val expectedOpen = """
            val controller = voiceController ?: return false
            if (controller.state.isOverlayOpen || !voiceDraftFence.arm(currentVoiceDraftScope())) return false
            val origin = voiceDraftFence.currentOrigin(currentVoiceDraftScope())
            if (origin == null || !controller.openPrimaryOverlay(origin)) {
                voiceDraftFence.revoke()
                return false
            }
            return true
        }
        """.trimIndent()
        assertEquals(normalized(expectedOpen), normalized(open))
        assertEquals(2, source.split("openOwnedVoiceDraftOverlay()").size - 1)
        assertEquals(1, source.split("startInitialOwnedVoice(origin)").size - 1)
        assertEquals(0, source.split("startListening(uiState.isArabic)").size - 1)
        assertEquals(2, source.split("recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)").size - 1)
        // Exactly one declaration and one explicit composer click binding.
        assertEquals(2, source.split("onVoiceButtonClicked()").size - 1)
    }
}
