package com.silentexec.android

import android.content.ClipboardManager
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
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
        // A launcher request can resume the existing single-task Activity.
        // startActivitySync waits for construction of a new instance and must
        // not be used for this relaunch. Resolve the actual focused owner.
        context.startActivity(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var activity: MainActivity? = null
        val expected = "SilentExec fixture 742: نص تجريبي"
        val command = ActionJson.fromLlmJson(
            """{"action":"copy_to_clipboard","target":"SilentExec fixture 742: نص تجريبي","confidence":1.0}"""
        )
        assertNull(SilentExecAccessibilityService.get())
        try {
            val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
            val deadline = SystemClock.elapsedRealtime() + 20_000L
            var resumedOwnerSeen = false
            var readinessDismissed = false
            var relaunchIssued = false
            val relaunchAt = SystemClock.elapsedRealtime() + 3_000L
            while (activity == null && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync {
                    val candidate = MainActivity.activeInstance
                    if (candidate != null && !candidate.isDestroyed && !candidate.isFinishing &&
                        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(candidate)
                    ) {
                        val vm = ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java]
                        if (vm.hasRuntimeAdmission()) {
                            resumedOwnerSeen = true
                            // The first-launch readiness sheet is a separate modal window and can
                            // take focus from the Activity. Suppress only this fixture's onboarding,
                            // just as the other isolated MainActivity fixtures do. No permission
                            // is enabled and the real clipboard assertion below still requires focus.
                            assertTrue("The test must not enable screen control", !vm.uiState.accessibilityEnabled)
                            if (vm.uiState.showPermissionsHub) {
                                vm.uiState.showPermissionsHub = false
                                readinessDismissed = true
                            } else if (candidate.hasWindowFocus()) {
                                activity = candidate
                            }
                        }
                    }
                }
                if (activity == null && !resumedOwnerSeen && !relaunchIssued &&
                    SystemClock.elapsedRealtime() >= relaunchAt
                ) {
                    // The preceding Android Settings fixture returns asynchronously.
                    // Reassert this test's own launch at most once before any execution.
                    context.startActivity(Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    relaunchIssued = true
                }
                if (activity == null) SystemClock.sleep(100)
            }
            val focused = checkNotNull(activity) {
                "Clipboard verification needs this fixture app in the foreground " +
                    "(resumedOwnerSeen=$resumedOwnerSeen, readinessDismissed=$readinessDismissed, relaunchIssued=$relaunchIssued)"
            }
            val foregroundVerified = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("dumpsys activity activities")
            ).bufferedReader().useLines { lines ->
                lines.any {
                    (it.contains("topResumedActivity") || it.contains("mResumedActivity")) &&
                        it.contains("${context.packageName}/")
                }
            }
            assertTrue("Android did not report the test app as the top resumed Activity", foregroundVerified)
            var execution: ActionExecutionResult? = null
            var copied: String? = null
            instrumentation.runOnMainSync {
                assertTrue(MainActivity.activeInstance === focused && focused.hasWindowFocus() && !focused.isDestroyed &&
                    !focused.isFinishing && ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(focused) &&
                    ViewModelProvider(focused)[SilentExecSessionViewModel::class.java].hasRuntimeAdmission())
                assertNull(SilentExecAccessibilityService.get())
                execution = AndroidActionExecutor(context).executeVerified(command)
                copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                if (copied == expected) clipboard.clearPrimaryClip()
            }
            assertTrue("Expected a successful local copy, got $execution",
                (execution as? ActionExecutionResult.Success)?.verified == true)
            assertEquals(expected, copied)
            assertNull(SilentExecAccessibilityService.get())
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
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
