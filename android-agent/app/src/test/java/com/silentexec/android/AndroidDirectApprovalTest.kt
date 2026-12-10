package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.exec.AgentLoopRunner
import com.silentexec.android.exec.AgentStepUpdate
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.StepDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDirectApprovalTest {
    private val lowConfidenceAction =
        """{"action":"open_android_app","target":"com.example.fixture","platform":"android","confidence":0.1}"""
    private val ordinaryAction =
        """{"action":"open_android_app","target":"com.example.fixture","platform":"android","confidence":1.0}"""

    private fun runner(mode: ExecutionMode) = AgentLoopRunner(
        executor = AndroidActionExecutor(),
        settings = AppSettings().apply { executionMode = mode },
        stepDelayMs = 0
    )

    @Test
    fun lowConfidenceDirectActionWithNoHandlerDoesNotStart() {
        val events = mutableListOf<AgentStepUpdate>()
        runner(ExecutionMode.SILENT).run(lowConfidenceAction, { events.add(it) })
        assertTrue(events.any { it is AgentStepUpdate.PlanResolved })
        assertTrue(events.any { it is AgentStepUpdate.Aborted })
        assertFalse(events.any { it is AgentStepUpdate.StepStarted || it is AgentStepUpdate.AllCompleted })
    }

    @Test
    fun interactiveDirectActionWithNoHandlerDoesNotStart() {
        val events = mutableListOf<AgentStepUpdate>()
        runner(ExecutionMode.INTERACTIVE).run(ordinaryAction, { events.add(it) })
        assertTrue(events.any { it is AgentStepUpdate.Aborted })
        assertFalse(events.any { it is AgentStepUpdate.StepStarted })
    }

    @Test
    fun cancellationWinsOverAConfirmationCallback() {
        val events = mutableListOf<AgentStepUpdate>()
        val runner = runner(ExecutionMode.INTERACTIVE)
        runner.run(ordinaryAction, { events.add(it) }, onConfirmStep = { _, _, _, respond ->
            runner.cancel()
            respond(StepDecision.RUN)
        })
        assertTrue(events.any { it is AgentStepUpdate.AwaitingConfirmation })
        assertTrue(events.any { it is AgentStepUpdate.Aborted })
        assertFalse(events.any { it is AgentStepUpdate.StepStarted })
    }

    @Test
    fun aLateSecondCallbackDoesNotOverrideTheFirstDecision() {
        val events = mutableListOf<AgentStepUpdate>()
        runner(ExecutionMode.INTERACTIVE).run(ordinaryAction, { events.add(it) }, onConfirmStep = { _, _, _, respond ->
            respond(StepDecision.STOP)
            respond(StepDecision.RUN)
        })
        assertTrue(events.any { it is AgentStepUpdate.Aborted })
        assertFalse(events.any { it is AgentStepUpdate.StepStarted })
    }

    @Test
    fun dryRunReportsValidationButNoExecutedSteps() {
        val events = mutableListOf<AgentStepUpdate>()
        runner(ExecutionMode.DRY_RUN).run(ordinaryAction, { events.add(it) })
        assertTrue(events.any { it is AgentStepUpdate.DryRunValidated })
        assertEquals(0, events.filterIsInstance<AgentStepUpdate.AllCompleted>().single().totalSteps)
        assertFalse(events.any { it is AgentStepUpdate.StepStarted })
    }

    @Test
    fun laterBlockedBatchActionTakesPriorityOverAnEarlierConfirmation() {
        val first = ActionCommand(action = ActionType.OPEN_ANDROID_APP, target = "com.example.fixture", confidence = 0.1)
        val later = ActionCommand(action = ActionType.OPEN_ANDROID_APP, target = "/system", confidence = 1.0)
        assertTrue(SafetyGate.evaluate(ActionCommand(
            action = ActionType.BATCH_ACTIONS, actions = listOf(first, later), confidence = 1.0
        )) is SafetyDecision.Block)
    }

    @Test
    fun validFlatBatchPreservesConfirmationAndRejectsNesting() {
        val child = ActionCommand(action = ActionType.OPEN_ANDROID_APP, target = "com.example.fixture", confidence = 0.1)
        val batch = ActionCommand(action = ActionType.BATCH_ACTIONS, actions = listOf(child), confidence = 1.0)
        assertTrue(SafetyGate.evaluate(batch) is SafetyDecision.RequireConfirm)
        assertTrue(SafetyGate.evaluate(batch.copy(actions = listOf(batch))) is SafetyDecision.Block)
        assertTrue(SafetyGate.evaluate(batch.copy(actions = emptyList())) is SafetyDecision.Block)
        assertTrue(SafetyGate.evaluate(batch.copy(actions = List(5) { child })) is SafetyDecision.Block)
    }
}
