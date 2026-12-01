package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.AgentLoopRunner
import com.silentexec.android.exec.AgentStepUpdate
import com.silentexec.android.exec.AndroidActionExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopRunnerTest {

    @Test
    fun singleStepArabicWhatsApp_completesAtOneOfOneWithoutObserving() {
        val settings = AppSettings().apply {
            executionMode = ExecutionMode.SILENT
            fastRouterEnabled = false
        }
        var observerCalls = 0
        var deciderCalls = 0
        val runner = AgentLoopRunner(
            executor = AndroidActionExecutor(),
            settings = settings,
            stepDelayMs = 0L,
            uiObserver = {
                observerCalls++
                emptyList()
            },
            decider = {
                deciderCalls++
                """{"action":"done","platform":"android","confidence":1.0}"""
            }
        )

        val updates = mutableListOf<AgentStepUpdate>()
        runner.run("افتح الواتس", onUpdate = { updates.add(it) })

        assertEquals("Single-step deterministic goal must NOT observe screen", 0, observerCalls)
        assertEquals("Single-step deterministic goal must NOT call LLM decider", 0, deciderCalls)
        val completed = updates.filterIsInstance<AgentStepUpdate.StepCompleted>()
        assertEquals(1, completed.size)
        assertEquals(1, completed[0].stepIndex)
        assertEquals(1, completed[0].totalSteps)
        val allCompleted = updates.filterIsInstance<AgentStepUpdate.AllCompleted>()
        assertEquals(1, allCompleted.size)
        assertEquals(1, allCompleted[0].totalSteps)
        assertFalse(updates.any { it is AgentStepUpdate.StepFailed })
    }

    @Test
    fun multiStepYouTubeSearch_marksStep1CompleteAndAdvancesToStep2WithWorkingMemory() {
        val settings = AppSettings().apply {
            executionMode = ExecutionMode.SILENT
            fastRouterEnabled = false
        }
        val capturedPrompts = mutableListOf<String>()
        val runner = AgentLoopRunner(
            executor = AndroidActionExecutor(),
            settings = settings,
            stepDelayMs = 0L,
            uiObserver = {
                listOf("[1] EditText \"Search YouTube\" editable clickable (540,180)")
            },
            decider = { prompt ->
                capturedPrompts.add(prompt)
                when (capturedPrompts.size) {
                    1 -> """{"thought":"Tap search and type NLP","action":"ui_type","target":"NLP","platform":"android","confidence":0.95}"""
                    else -> """{"thought":"Search complete","action":"done","platform":"android","confidence":1.0}"""
                }
            }
        )

        val updates = mutableListOf<AgentStepUpdate>()
        runner.run("Open YouTube then search NLP", onUpdate = { updates.add(it) })

        val planResolved = updates.filterIsInstance<AgentStepUpdate.PlanResolved>()
        assertEquals(1, planResolved.size)
        assertEquals(2, planResolved[0].totalSteps)

        assertTrue("Decider must be called for Step 2+", capturedPrompts.isNotEmpty())
        val firstLlmPrompt = capturedPrompts[0]
        assertTrue(
            "WorkingMemory in prompt should show Step 1 completed [x] and Step 2 active [>]:\n$firstLlmPrompt",
            firstLlmPrompt.contains("[x] 1.") && firstLlmPrompt.contains("[>] 2.")
        )
        assertTrue(
            "Prompt should show 1/2 done in Working Plan",
            firstLlmPrompt.contains("Working Plan (1/2 done)")
        )
        assertTrue(updates.any { it is AgentStepUpdate.AllCompleted })
    }
}
