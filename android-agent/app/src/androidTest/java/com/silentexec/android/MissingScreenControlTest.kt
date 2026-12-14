package com.silentexec.android

import android.content.ClipboardManager
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissingScreenControlTest {
    @Test
    fun backReportsUnavailableScreenControl() {
        verifyDenied(ActionType.UI_BACK, null)
    }

    @Test
    fun scrollReportsUnavailableScreenControl() {
        verifyDenied(ActionType.UI_SCROLL, "down")
    }

    @Test
    fun parsedLocalReplySucceedsWithoutScreenControl() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull(SilentExecAccessibilityService.get())
        val command = ActionJson.fromLlmJson(
            """{"action":"reply","target":"fixture response","confidence":1.0}"""
        )
        val result = AndroidActionExecutor(context).executeVerified(command)
        assertTrue("Expected a verified local reply, got $result",
            result is ActionExecutionResult.Success && result.verified && result.detail == "fixture response")
        assertNull(SilentExecAccessibilityService.get())
    }

    @Test
    fun settingsLaunchIsObservedButNotSelfVerifiedWithoutScreenControl() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val returnIntent = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName))
        val command = ActionJson.fromLlmJson(
            """{"action":"open_android_app","target":"com.android.settings","confidence":1.0}"""
        )
        assertNull(SilentExecAccessibilityService.get())
        try {
            val result = AndroidActionExecutor(context).executeVerified(command)
            assertTrue("Launch must not be reported as verified without the service",
                result is ActionExecutionResult.VerificationFailed &&
                    result.reason.contains("accessibility service not connected"))

            // Independent observation by the isolated test harness, not by app code.
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            var settingsInForeground = false
            while (!settingsInForeground && SystemClock.elapsedRealtime() < deadline) {
                settingsInForeground = ParcelFileDescriptor.AutoCloseInputStream(
                    instrumentation.uiAutomation.executeShellCommand("dumpsys activity activities")
                ).bufferedReader().useLines { lines ->
                    lines.any {
                        (it.contains("topResumedActivity") || it.contains("mResumedActivity")) &&
                            it.contains("com.android.settings/")
                    }
                }
                if (!settingsInForeground) SystemClock.sleep(100)
            }
            assertTrue("Android Settings never became the foreground activity", settingsInForeground)
            assertNull(SilentExecAccessibilityService.get())
        } finally {
            context.startActivity(returnIntent)
        }
    }

    @Test
    fun parsedAgentCopyWritesExactSyntheticTextToForegroundClipboard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val expected = "SilentExec fixture 742: نص تجريبي"
        val command = ActionJson.fromLlmJson(
            """{"action":"copy_to_clipboard","target":"SilentExec fixture 742: نص تجريبي","confidence":1.0}"""
        )
        assertNull(SilentExecAccessibilityService.get())
        try {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            var hasFocus = false
            while (!hasFocus && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync { hasFocus = activity.hasWindowFocus() }
                if (!hasFocus) SystemClock.sleep(100)
            }
            assertTrue("Clipboard verification needs this fixture app in the foreground", hasFocus)
            var execution: ActionExecutionResult? = null
            var copied: String? = null
            instrumentation.runOnMainSync {
                execution = AndroidActionExecutor(context).executeVerified(command)
                copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                if (copied == expected) clipboard.clearPrimaryClip()
            }
            assertTrue("Expected a successful local copy, got $execution",
                (execution as? ActionExecutionResult.Success)?.verified == true)
            assertEquals(expected, copied)
            assertNull(SilentExecAccessibilityService.get())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun verifyDenied(action: ActionType, target: String?) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull("This isolated fixture must not enable the service", SilentExecAccessibilityService.get())
        val result = AndroidActionExecutor(context).executeVerified(
            ActionCommand(action = action, target = target, confidence = 1.0)
        )
        assertTrue("Expected a permission-related failure, got $result",
            result is ActionExecutionResult.ExecutionFailed &&
                result.reason == "Accessibility service not connected for ${action.wireName}")
        assertNull(SilentExecAccessibilityService.get())
    }
}
