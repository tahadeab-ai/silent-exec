package com.silentexec.android

import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.SilentExecAccessibilityService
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
