package com.silentexec.android.ui

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.PlanStep
import com.silentexec.android.exec.PlanStepStatus
import org.junit.Assert.*
import org.junit.Test

class AgentTraceSessionRoutingTest {
    @Test fun inactiveOriginReceivesTraceAndPlanUpdatesWithoutOverwritingVisibleConversation() {
        val state = AgentUiState().apply {
            bindSession("origin")
            runningSessionId = "origin"
            isRunning = true
        }
        val goal = TraceItem.UserGoal(text = "synthetic origin goal")
        val observed = TraceItem.Observation(step = 1, packageName = "fixture", elementCount = 1, screenChanged = false)
        val reasoned = TraceItem.Reasoning(step = 1, thought = "fixture", actionWire = "open_app", target = "synthetic")
        val acted = TraceItem.ActionResult(step = 1, success = true, message = "preview")
        val summary = TraceItem.Summary(text = "synthetic verified preview", stepsTaken = 1,
            source = AgentCompletionSource.LAUNCH_PREVIEW)
        val approved = TraceItem.Confirmation(step = 1, command = ActionCommand(ActionType.UI_BACK),
            reason = "synthetic", onRespond = { fail("Trace update must not call decision callback") })
        val pending = TraceItem.Confirmation(step = 2, command = ActionCommand(ActionType.UI_BACK),
            reason = "other synthetic", onRespond = { fail("Trace cleanup must not call decision callback") })
        state.appendRunTrace("origin", goal)
        state.updateRunPlan("origin") { add(PlanStep("origin-step", "origin")) }
        state.switchSession("unrelated")
        val otherGoal = TraceItem.UserGoal(text = "independent trace")
        val otherPlan = PlanStep("other-step", "other")
        state.traceItems.add(otherGoal)
        state.planSteps.add(otherPlan)

        assertFalse(state.canDeleteTraceSession("origin"))
        assertTrue(state.canDeleteTraceSession("unrelated"))
        state.appendRunTrace("origin", observed)
        state.appendRunTrace("origin", reasoned)
        state.appendRunTrace("origin", approved)
        state.resolveRunConfirmation("origin", approved.id, approved = true)
        state.resolveRunConfirmation("origin", approved.id, approved = false) // cannot rewrite decision
        state.appendRunTrace("origin", acted)
        state.appendRunTrace("origin", pending)
        state.updateRunPlan("origin") { this[0] = this[0].copy(status = PlanStepStatus.DONE) }
        state.appendRunTrace("origin", summary)
        state.dismissRunConfirmations("origin")
        state.isRunning = false
        state.runningSessionId = null

        assertEquals(listOf(otherGoal), state.traceItems.toList())
        assertEquals(listOf(otherPlan), state.planSteps.toList())
        assertTrue(state.canDeleteTraceSession("origin"))
        state.switchSession("origin")
        assertEquals(listOf(goal, observed, reasoned, approved.copy(resolved = true, approved = true),
            acted, pending.copy(resolved = true, approved = false), summary), state.traceItems.toList())
        assertEquals(listOf(PlanStep("origin-step", "origin", PlanStepStatus.DONE)), state.planSteps.toList())
        state.switchSession("unrelated")
        assertEquals(listOf(otherGoal), state.traceItems.toList())
        assertEquals(listOf(otherPlan), state.planSteps.toList())
    }

    @Test fun stopClosesOriginConfirmationAndLateCallbacksCannotContaminateAnotherRun() {
        val state = AgentUiState().apply {
            bindSession("origin")
            runningSessionId = "origin"
            isRunning = true
        }
        val pending = TraceItem.Confirmation(step = 1, command = ActionCommand(ActionType.UI_BACK),
            reason = "synthetic", onRespond = { fail("Cleanup must not invoke a decision") })
        val stopped = TraceItem.Error(message = "Task cancelled")
        state.appendRunTrace("origin", pending)
        state.switchSession("new")
        val independent = TraceItem.Error(message = "independent non-agent UI event")
        state.traceItems.add(independent)
        state.dismissRunConfirmations("origin")
        state.appendRunTrace("origin", stopped)
        state.isRunning = false
        state.runningSessionId = null

        state.appendRunTrace("origin", TraceItem.Error(message = "retired callback"))
        state.resolveRunConfirmation("origin", pending.id, approved = true)
        state.updateRunPlan("origin") { fail("Stopped run must not mutate its plan") }
        state.runningSessionId = "new"
        state.isRunning = true
        state.appendRunTrace("new", TraceItem.UserGoal(text = "fresh synthetic run"))
        state.appendRunTrace("origin", TraceItem.Error(message = "old callback during newer run"))
        state.dismissRunConfirmations("origin")
        assertEquals(2, state.traceItems.size)
        assertEquals(independent, state.traceItems.first())
        state.switchSession("origin")
        assertEquals(listOf(pending.copy(resolved = true, approved = false), stopped), state.traceItems.toList())
        assertTrue(state.planSteps.isEmpty())
        state.switchSession("new")
        assertEquals(2, state.traceItems.size)
        assertEquals(independent, state.traceItems.first())
        assertTrue(state.ownsRunTrace("new"))
    }
}
