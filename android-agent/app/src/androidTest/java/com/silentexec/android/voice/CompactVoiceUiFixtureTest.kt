package com.silentexec.android.voice

import android.Manifest
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.awaitUiFixtureOwner
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Test-only disposable offline emulator fixture. Never changes recognizer
 * availability, starts actual audio capture, or speaks a reply.
 */
class CompactVoiceUiFixtureTest {
    @Test
    fun actualVoiceEntrySettingsLanguageAndCloseInUnavailableState() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Run only in the explicitly selected voice UI fixture", args.getString("compactVoiceUiFixture") == "true")
        val context = inst.targetContext
        assertTrue("This fixture is restricted to an Android emulator",
            Build.FINGERPRINT.contains("generic", ignoreCase = true) ||
                Build.FINGERPRINT.contains("sdk_gphone", ignoreCase = true) ||
                Build.MODEL.contains("sdk_gphone", ignoreCase = true))
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertNull("Voice UI fixture requires offline emulator", manager.activeNetwork)
        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply {
            putString("compact_voice_ui", stage)
        })
        val language = args.getString("compactVoiceLanguage") ?: "en"
        val arabic = language == "ar"
        require(language == "en" || arabic)
        val theme = ThemeMode.valueOf(args.getString("compactVoiceTheme") ?: "LIGHT")
        val settings = AppSettings(context)
        // This writes only disposable fixture preferences before the actual Activity starts.
        settings.onboardingReadinessShown = true
        settings.language = language
        settings.themeMode = theme
        inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language)) }

        var available = false
        inst.runOnMainSync { available = LocalSpeechRuntime.isRecognitionAvailable(context) }
        if (available) {
            evidence("actual_embedded_recognizer_available_no_audio_started")
            assumeFalse("Actual on-device recognizer is available; don't start recording in this visual fixture", available)
        }
        evidence("actual_recognizer_unavailable_no_audio_started")
        inst.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.RECORD_AUDIO))

        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val controllerField = MainActivity::class.java.getDeclaredField("voiceController").apply { isAccessible = true }
        fun controller() = checkNotNull(controllerField.get(activity) as? VoiceController)
        try {
            awaitUiFixtureOwner(inst, activity)
            assertEquals(language, activity.resources.configuration.locales[0].language)
            // Check immediately before the real click as well; no fake recognizer state is installed.
            inst.runOnMainSync { available = LocalSpeechRuntime.isRecognitionAvailable(context) }
            assumeFalse("Recognizer availability changed; don't start audio", available)
            tap(inst, context.packageName, if (arabic) "إدخال صوتي" else "Voice input")
            awaitNode(inst, context.packageName, if (arabic) "وضع الصوت التفاعلي" else "Voice Mode")
            awaitNode(inst, context.packageName, if (arabic) "الإملاء المحلي غير متاح" else "Offline dictation unavailable")
            val disabled = awaitNode(inst, context.packageName, if (arabic) "تحدث" else "Speak")
            assertTrue("Unavailable recognizer must not expose an enabled Speak action",
                generateSequence(disabled) { it.parent }.none { it.isClickable && it.isEnabled })
            inst.runOnMainSync {
                val state = controller().state
                assertTrue(state.isOverlayOpen)
                assertFalse(state.recognitionAvailability == LocalRecognitionAvailability.AVAILABLE)
                assertEquals(VoicePhase.IDLE, state.phase)
                assertTrue(state.liveTranscript.isBlank())
            }
            evidence("actual_overlay_unavailable_and_disabled_action")

            // Choose the other language through the actual visible selector; it must not begin recording.
            tap(inst, context.packageName, if (arabic) "English" else "العربية")
            awaitCondition(inst, "language selection did not update") {
                controller().state.requestedArabic == !arabic
            }
            inst.runOnMainSync { assertEquals(VoicePhase.IDLE, controller().state.phase) }
            evidence("actual_other_language_selected_without_recording")

            tap(inst, context.packageName, if (arabic) "إعدادات الصوت" else "Voice Settings")
            awaitNode(inst, context.packageName, if (arabic) "النطق التلقائي للردود" else "Auto-Speak Replies (TTS)")
            var before = false
            inst.runOnMainSync { before = controller().state.autoSpeakEnabled }
            val switch = awaitNode(inst, context.packageName, null) {
                it.className?.toString()?.endsWith("Switch") == true && it.isCheckable && it.isEnabled
            }
            tapNode(inst, switch)
            awaitCondition(inst, "visible TTS switch did not update") { controller().state.autoSpeakEnabled != before }
            // Restore the fixture's initial setting by the real control. No TTS output is requested.
            val secondSwitch = awaitNode(inst, context.packageName, null) {
                it.className?.toString()?.endsWith("Switch") == true && it.isCheckable && it.isEnabled
            }
            tapNode(inst, secondSwitch)
            awaitCondition(inst, "visible TTS switch did not restore") { controller().state.autoSpeakEnabled == before }
            evidence("actual_settings_and_tts_switch_updated_no_speech")

            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            tap(inst, context.packageName, if (arabic) "إغلاق" else "Close")
            awaitCondition(inst, "Close did not dismiss the voice overlay") { !controller().state.isOverlayOpen }
            inst.runOnMainSync { assertEquals(VoicePhase.IDLE, controller().state.phase) }
            assertNull(manager.activeNetwork)
            evidence("actual_close_idle_offline_no_audio_started")
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    private fun awaitCondition(inst: Instrumentation, message: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 12_000L
        while (SystemClock.uptimeMillis() < end) {
            var ok = false
            inst.runOnMainSync { ok = condition() }
            if (ok) return
            SystemClock.sleep(100)
        }
        error(message)
    }

    private fun awaitNode(
        inst: Instrumentation,
        packageName: String,
        label: String?,
        predicate: (AccessibilityNodeInfo) -> Boolean = { true }
    ): AccessibilityNodeInfo {
        val end = SystemClock.uptimeMillis() + 12_000L
        while (SystemClock.uptimeMillis() < end) {
            inst.uiAutomation.rootInActiveWindow?.let { root ->
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    if (
                        node.packageName?.toString() == packageName && node.isVisibleToUser &&
                        (label == null || node.text?.toString() == label || node.contentDescription?.toString() == label) &&
                        predicate(node)
                    ) return node
                    repeat(node.childCount) { index -> node.getChild(index)?.let(queue::add) }
                }
            }
            SystemClock.sleep(100)
        }
        error("Visible voice UI fixture control not found: ${label ?: "switch"}")
    }

    private fun tap(inst: Instrumentation, packageName: String, label: String) {
        val named = awaitNode(inst, packageName, label)
        val target = generateSequence(named) { it.parent }.firstOrNull {
            it.packageName?.toString() == packageName && it.isVisibleToUser && it.isClickable && it.isEnabled
        } ?: error("No enabled visible voice action: $label")
        tapNode(inst, target)
    }

    private fun tapNode(inst: Instrumentation, node: AccessibilityNodeInfo) {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        assertFalse("Visible control has no bounds", bounds.isEmpty)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try {
                assertTrue(inst.uiAutomation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
    }
}
