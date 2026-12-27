package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.nlp.CompactAgentUiRecord
import com.silentexec.android.nlp.PromptFormatter
import org.junit.Assert.*
import org.junit.Test

class CompactAgentGroundingTest {
    private val ids = (1..40).toSet()
    private val rows = (1..40).map { "$it:${"x".repeat(31)}z(btn)" }
    private val records = rows.map { CompactAgentUiRecord.fromObservation(it) }
    private fun settings() = AppSettings().apply {
        language = "en"
        executionMode = ExecutionMode.INTERACTIVE
    }

    @Test fun completeRowsAndRoleListsFitTightBudgetIncludingRepair() {
        val prepared = PromptFormatter.prepareCompactAgentPrompt(
            userGoal = "g".repeat(240), foregroundPkg = "p".repeat(80),
            screenRecords = records, indexedTargets = ids,
            clickableElementIds = ids, editableElementIds = setOf(2, 40),
            recentHistory = listOf("a".repeat(160), "b".repeat(160), "c".repeat(160)),
            guardNote = "n".repeat(200)
        )
        val offered = checkNotNull(prepared.targetAdmission)
        assertTrue(offered.visibleIds.isNotEmpty())
        assertTrue(offered.visibleIds.size < 40)
        val actualUi = prepared.userQuery.substringAfter("\nUI: ")
        assertEquals(rows.take(offered.visibleIds.size).joinToString(" "), actualUi)
        assertEquals((1..offered.visibleIds.size).toSet(), offered.visibleIds)
        assertEquals(offered.visibleIds, offered.clickableIds)
        assertEquals(offered.visibleIds.intersect(setOf(2, 40)), offered.editableIds)
        assertFalse(offered.clickableIds.contains(40))
        assertTrue(prepared.render().length <= 2400)
        assertTrue(prepared.repair().render().length <= 2400)
        assertEquals(offered, prepared.repair().targetAdmission)
        assertEquals(prepared.systemPrompt, prepared.repair().systemPrompt)
        assertEquals(prepared.repair(), prepared.repair().repair())
        assertEquals(offered, prepared.repair().repair().targetAdmission)
        assertTrue(prepared.repair().repair().render().length <= 2400)
    }

    @Test fun nonIndexedFallbackAndAmbiguousDuplicateIdsAreNotOffered() {
        val records = listOf("1:Button(btn)", "2:Field(input)", "3:Button(btn)", "3:Other(btn)")
            .map { CompactAgentUiRecord.fromObservation(it) }
        fun prepare(indexed: Set<Int>) = PromptFormatter.prepareCompactAgentPrompt(
            userGoal = "Read fixture", foregroundPkg = "fixture.app",
            screenRecords = records, indexedTargets = indexed,
            clickableElementIds = setOf(1, 3, 99), editableElementIds = setOf(2, 99)
        )
        val fallback = checkNotNull(prepare(emptySet()).targetAdmission)
        assertTrue(fallback.visibleIds.isEmpty() && fallback.clickableIds.isEmpty() && fallback.editableIds.isEmpty())
        val known = checkNotNull(prepare(setOf(1, 2, 3, 99)).targetAdmission)
        assertEquals(setOf(1, 2), known.visibleIds)
        assertEquals(setOf(1), known.clickableIds)
        assertEquals(setOf(2), known.editableIds)
    }

    @Test fun omittedClickableIdCannotDispatchEvenThoughLiveObservationContainsIt() {
        var calls = 0
        var dispatches = 0
        var omittedInEveryPrompt = true
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { ScreenObservation("fixture.app", rows, indexedTargets = ids, clickableTargets = ids) },
            customDecider = { prompt ->
                calls++
                omittedInEveryPrompt = omittedInEveryPrompt && !prompt.substringAfter("\nUI: ").contains(rows.last())
                """{"action":"ui_click","target":"#40"}"""
            },
            verifiedPerformer = { _, _ -> dispatches++; ActionExecutionResult.Success("unexpected", verified = true) },
            settleDelayMs = 0L
        ).run("Inspect synthetic fixture details " + "g".repeat(200)) { events.add(it) }
        assertTrue(calls >= 1)
        assertTrue(omittedInEveryPrompt)
        assertEquals(0, dispatches)
        assertTrue(events.any { it is AgentTraceEvent.Reasoned })
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.ConfirmRequired || it is AgentTraceEvent.Finished })
    }

    @Test fun roleMismatchCannotDispatch() {
        val rows = listOf("1:Button(btn)", "2:Field(input)")
        for (proposal in listOf(
            """{"action":"type","id":1,"text":"synthetic"}""",
            """{"action":"tap","id":2}"""
        )) {
            var dispatches = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = settings(),
                observer = ScreenObserver {
                    ScreenObservation("fixture.app", rows, indexedTargets = setOf(1, 2),
                        clickableTargets = setOf(1), editableTargets = setOf(2))
                },
                customDecider = { proposal },
                verifiedPerformer = { _, _ -> dispatches++; ActionExecutionResult.Success("unexpected", verified = true) },
                settleDelayMs = 0L
            ).run("Inspect synthetic fixture") { events.add(it) }
            assertEquals(0, dispatches)
            assertTrue(events.any { it is AgentTraceEvent.Reasoned })
            assertTrue(events.last() is AgentTraceEvent.Failed)
            assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.ConfirmRequired })
        }
    }

    @Test fun modelBatchWithNumericChildStopsBeforeAnyDispatch() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver {
                ScreenObservation("fixture.app", listOf("1:Button(btn)"),
                    indexedTargets = setOf(1), clickableTargets = setOf(1))
            },
            customDecider = { """{"action":"batch_actions","batch":[{"action":"ui_click","target":"#1"}]}""" },
            verifiedPerformer = { _, _ -> error("Numeric batch must not dispatch") },
            settleDelayMs = 0L
        ).run("Inspect synthetic fixture") { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("numeric UI IDs"))
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.ConfirmRequired })
    }

    @Test fun queuedPlanIsReplannedWhenBudgetChangesOnAnUnchangedScreen() {
        val history = listOf("Step 1: ui_click(#1) -> ok (screenChanged=true)")
        fun admission(goal: String, history: List<String>) = checkNotNull(
            PromptFormatter.prepareCompactAgentPrompt(goal, "fixture.app", records, ids, ids,
                emptySet(), history).targetAdmission
        )
        val goal = (0..200).map { "Inspect synthetic fixture " + "g".repeat(it) }.first {
            (admission(it, emptyList()).clickableIds - admission(it, history).clickableIds).isNotEmpty()
        }
        val before = admission(goal, emptyList())
        val lost = (before.clickableIds - admission(goal, history).clickableIds).first()
        assertTrue(1 in before.clickableIds)
        var calls = 0
        val dispatched = mutableListOf<String?>()
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver {
                ScreenObservation("fixture.app", rows, indexedTargets = ids, clickableTargets = ids)
            },
            customDecider = {
                if (++calls == 1) """{"steps":[{"action":"ui_click","target":"#1"},{"action":"ui_click","target":"#$lost"}]}"""
                else """{"action":"done","target":"Fixture result"}"""
            },
            verifiedPerformer = { command, _ ->
                dispatched += command.target
                ActionExecutionResult.Success("fixture success", verified = true)
            },
            settleDelayMs = 0L
        ).run(goal) { events.add(it) }
        assertEquals(2, calls)
        assertEquals(listOf("#1"), dispatched)
        assertTrue(events.last() is AgentTraceEvent.Finished)
    }
}
