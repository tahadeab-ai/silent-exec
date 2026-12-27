package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.exec.NoProgressGuard
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.IndexedPlanningWindow
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.*
import org.junit.Test

class NoProgressRecoveryTest {
    private fun settings() = AppSettings().apply {
        executionMode = ExecutionMode.INTERACTIVE
        language = "en"
    }

    private fun screen(window: Int = 1, clickable: Set<Int> = setOf(19, 20)) =
        ScreenObservation("com.example.fixture",
            listOf("19:First(btn)", "20:Second(btn)"),
            indexedTargets = setOf(19, 20), clickableTargets = clickable,
            planningWindow = IndexedPlanningWindow("com.example.fixture", window, 1, emptyList()))

    @Test fun repeatReadOnlyTargetStopsBeforeDispatchAfterOneRecoveryProposal() {
        var proposals = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { screen(clickable = setOf(20)) },
            customDecider = {
                proposals++
                if (proposals == 1) """{"action":"ui_click","target":"#19"}"""
                else """{"action":"ui_click","target":"[19]","confidence":0.99}"""
            },
            verifiedPerformer = { _, _ -> error("Rejected target must not dispatch") },
            settleDelayMs = 0L
        ).run("Inspect synthetic fixture details") { events.add(it) }
        assertEquals(2, proposals)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("same action"))
    }

    @Test fun repeatedExecutionFailureIsNotDispatchedAgain() {
        var proposals = 0
        var dispatched = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { screen() },
            customDecider = {
                proposals++
                """{"action":"ui_click","target":"#19","confidence":0.9}"""
            },
            verifiedPerformer = { _, _ ->
                dispatched++
                ActionExecutionResult.ExecutionFailed("Synthetic uncertain dispatch")
            },
            settleDelayMs = 0L
        ).run("Inspect synthetic fixture details") { events.add(it) }
        assertEquals(2, proposals)
        assertEquals(1, dispatched)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("may have taken effect"))
    }

    @Test fun differentTargetOnSameWindowRemainsAvailableForRecovery() {
        val actions = mutableListOf<String?>()
        var proposals = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { screen() },
            customDecider = {
                when (++proposals) {
                    1 -> """{"action":"ui_click","target":"#19"}"""
                    2 -> """{"action":"ui_click","target":"#20"}"""
                    else -> """{"action":"done","target":"fixture"}"""
                }
            },
            verifiedPerformer = { cmd, _ ->
                actions.add(cmd.target)
                if (actions.size == 1) ActionExecutionResult.TargetNotFound("#19")
                else ActionExecutionResult.Success("fixture verified", verified = true)
            },
            settleDelayMs = 0L
        ).run("Inspect synthetic fixture details") { events.add(it) }
        assertEquals(listOf("#19", "#20"), actions)
        assertTrue(events.last() is AgentTraceEvent.Finished)
    }

    @Test fun sameIdOnNewWindowIsNotMistakenForTheOldRejectedAction() {
        var window = 1
        var proposals = 0
        var dispatched = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { screen(window) },
            customDecider = {
                if (++proposals <= 2) """{"action":"ui_click","target":"#19"}"""
                else """{"action":"done","target":"fixture"}"""
            },
            verifiedPerformer = { _, _ ->
                if (++dispatched == 1) {
                    window = 2
                    ActionExecutionResult.TargetNotFound("#19")
                } else ActionExecutionResult.Success("fixture verified", verified = true)
            },
            settleDelayMs = 0L
        ).run("Inspect synthetic fixture details") { events.add(it) }
        assertEquals(2, dispatched)
        assertTrue(events.last() is AgentTraceEvent.Finished)
    }

    @Test fun alreadyInsideRepeatedLaunchStopsWithoutDispatch() {
        var proposals = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { ScreenObservation("com.example.fixture", listOf("fixture")) },
            customDecider = {
                proposals++
                """{"action":"open_android_app","target":"com.example.fixture"}"""
            },
            verifiedPerformer = { _, _ -> error("Already inside fixture; no launch allowed") },
            settleDelayMs = 0L
        ).run("Inspect the currently visible sample") { events.add(it) }
        assertEquals(2, proposals)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        assertTrue(events.last() is AgentTraceEvent.Failed)
    }

    @Test fun repeatedScrollMayMakeProgressAndIsNotDuplicateStopped() {
        var proposals = 0
        val actions = mutableListOf<ActionType>()
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { screen() },
            customDecider = {
                if (++proposals <= 2) """{"action":"ui_scroll","target":"down"}"""
                else """{"action":"done","target":"fixture"}"""
            },
            verifiedPerformer = { cmd, _ ->
                actions.add(cmd.action)
                ActionExecutionResult.Success("fixture scroll", verified = actions.size > 1)
            },
            settleDelayMs = 0L
        ).run("Scroll to inspect the sample") { events.add(it) }
        assertEquals(listOf(ActionType.UI_SCROLL, ActionType.UI_SCROLL), actions)
        assertTrue(events.last() is AgentTraceEvent.Finished)
    }

    @Test fun changedTargetRoleAndVerifiedProgressInvalidateRejectedFingerprint() {
        val guard = NoProgressGuard()
        val click = ActionCommand(ActionType.UI_CLICK, target = "#19")
        guard.observe(screen(clickable = setOf(20)))
        guard.recordRejected(click)
        assertTrue(guard.hasRejected(click.copy(target = "[19]", confidence = 0.99)))
        guard.observe(screen(clickable = setOf(19, 20)))
        assertFalse(guard.hasRejected(click))
        guard.recordRejected(click)
        guard.clearAfterProgress()
        assertFalse(guard.hasRejected(click))
    }

    @Test fun scrollAndWaitRetainOrdinaryRecoveryBudgetRatherThanDuplicateStop() {
        val guard = NoProgressGuard()
        guard.observe(screen())
        for (command in listOf(
            ActionCommand(ActionType.UI_SCROLL, target = "down"),
            ActionCommand(ActionType.WAIT, target = "wait")
        )) {
            guard.recordRejected(command)
            assertFalse(guard.hasRejected(command))
        }
        assertEquals(4, AgentOrchestrator.MAX_RECOVERY_RETRIES)
    }

}
