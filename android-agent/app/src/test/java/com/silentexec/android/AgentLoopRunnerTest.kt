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
    fun singleStepArabicWhatsApp_isModelDrivenFromStep1() {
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
                listOf("1:Home(btn)")
            },
            decider = { prompt ->
                deciderCalls++
                assertTrue("Compact prompt must be <= 2400 chars", prompt.length <= 2400)
                if (deciderCalls == 1) {
                    """{"action":"open_android_app","target":"com.whatsapp","platform":"android","confidence":1.0}"""
                } else {
                    """{"action":"done","platform":"android","confidence":1.0}"""
                }
            }
        )

        val updates = mutableListOf<AgentStepUpdate>()
        runner.run("افتح الواتس", onUpdate = { updates.add(it) })

        assertTrue("Model-driven agent must observe screen", observerCalls >= 1)
        assertEquals(2, deciderCalls)
        val completed = updates.filterIsInstance<AgentStepUpdate.StepCompleted>()
        assertEquals(1, completed.size)
        val allCompleted = updates.filterIsInstance<AgentStepUpdate.AllCompleted>()
        assertEquals(1, allCompleted.size)
        assertFalse(updates.any { it is AgentStepUpdate.StepFailed })
    }

    @Test
    fun multiStepYouTubeSearch_isModelDrivenWithCompactPrompt() {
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
                listOf("1:Search YouTube(input)")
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

        assertTrue("Decider must be called from Step 1", capturedPrompts.isNotEmpty())
        assertTrue("Compact prompt must be <= 2400 chars", capturedPrompts[0].length <= 2400)
        assertTrue(updates.any { it is AgentStepUpdate.AllCompleted })
    }
}
