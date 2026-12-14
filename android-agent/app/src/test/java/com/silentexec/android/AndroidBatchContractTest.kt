package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.AndroidExecutionResult
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidBatchContractTest {
    private val reply = ActionCommand(ActionType.REPLY, target = "fixture")
    private val executor = AndroidActionExecutor()
    private fun aliasBatch(vararg children: ActionCommand) =
        ActionCommand(ActionType.BATCH_ACTIONS, batch = children.toList())

    @Test
    fun disabledActionsStayBlockedWithOrWithoutApproval() {
        for (action in listOf(ActionType.WAIT, ActionType.WEB_FETCH)) {
            val command = ActionCommand(action)
            for (candidate in listOf(command, aliasBatch(reply, command))) {
                for (confirmed in listOf(false, true)) {
                    assertTrue(executor.execute(candidate, confirmed) is AndroidExecutionResult.Blocked)
                    assertTrue(executor.executeVerified(candidate, confirmed) is ActionExecutionResult.Blocked)
                }
            }
        }
    }

    @Test
    fun aliasBatchRetainsConfirmationForSensitiveActions() {
        for (action in listOf(ActionType.WRITE_FILE, ActionType.DELETE_FILE, ActionType.MOVE_FILE,
            ActionType.SEND_MESSAGE, ActionType.SYSTEM_POWER, ActionType.TOGGLE_SETTING)) {
            val batch = aliasBatch(reply, ActionCommand(action))
            assertTrue(SafetyGate.evaluate(batch) is SafetyDecision.RequireConfirm)
            assertTrue(executor.execute(batch) is AndroidExecutionResult.ConfirmationRequired)
            assertTrue(executor.executeVerified(batch) is ActionExecutionResult.Blocked)
        }
    }

    @Test
    fun rejectsMalformedChildrenInsteadOfExecutingPartialBatch() {
        val inputs = listOf(
            """{"action":"batch_actions","actions":[{"action":"reply"},{"action":"unknown_fixture"}]}""",
            """{"action":"batch_actions","actions":[{"action":"reply"},null]}""",
            """{"action":"batch_actions","actions":[{"action":"batch_actions","batch":[{"action":"reply"}]}]}""",
            """{"action":"batch_actions","actions":[{"action":"reply"}],"batch":[]}""",
            """{"action":"reply","batch":[{"action":"reply"}]}"""
        )
        for (input in inputs) {
            assertTrue(runCatching { ActionJson.fromLlmJson(input) }.isFailure)
        }
        val parsed = ActionJson.fromLlmJson("""{"action":"batch_actions","batch":[{"action":"reply"}]}""")
        assertTrue(SafetyGate.evaluate(parsed) is SafetyDecision.AllowSilent)
    }
}
