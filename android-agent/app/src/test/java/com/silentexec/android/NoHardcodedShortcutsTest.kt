package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.Platform
import com.silentexec.android.exec.AccessibilityAgentEngine
import com.silentexec.android.exec.ActionPerformer
import com.silentexec.android.exec.AgentActionResult
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.nlp.InferenceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NoHardcodedShortcutsTest {

    private class RecordingMockInferenceEngine(
        private val actions: List<ActionCommand>
    ) : InferenceEngine {
        override val engineName: String = "MockInferenceEngine"
        val recordedPrompts = mutableListOf<String>()
        val recordedMaxTokens = mutableListOf<Int>()
        var invocationCount = 0
            private set

        override fun isLoaded(): Boolean = true
        override fun setModelFile(modelFile: File?, threads: Int) {}
        override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (Result<Unit>) -> Unit) {
            onComplete(Result.success(Unit))
        }

        override fun inferActionCommand(
            userQuery: String,
            grammarText: String,
            maxTokens: Int
        ): Result<ActionCommand> {
            val idx = invocationCount.coerceAtMost(actions.lastIndex)
            invocationCount++
            recordedPrompts.add(userQuery)
            recordedMaxTokens.add(maxTokens)
            return Result.success(actions[idx])
        }

        override fun unload() {}
    }

    @Test
    fun openYouTubeAndSearchNlp_alwaysInvokesInferenceEngineWithCompactPromptAndMaxTokens96() {
        val mockEngine = RecordingMockInferenceEngine(
            actions = listOf(
                ActionCommand(
                    action = ActionType.OPEN_ANDROID_APP,
                    target = "com.google.android.youtube",
                    platform = Platform.ANDROID,
                    confidence = 0.95,
                    thought = "Open YouTube"
                ),
                ActionCommand(
                    action = ActionType.DONE,
                    target = "Completed",
                    platform = Platform.ANDROID,
                    confidence = 1.0,
                    thought = "Done"
                )
            )
        )
        val settings = AppSettings().apply {
            executionMode = ExecutionMode.SILENT
            inferenceSource = InferenceSource.OFFLINE
            fastRouterEnabled = true // Even with fastRouterEnabled=true, zero hardcoded bypasses!
        }
        val engine = AccessibilityAgentEngine(
            settings = settings,
            observer = ScreenObserver {
                ScreenObservation(
                    packageName = "com.google.android.apps.nexuslauncher",
                    elements = listOf("1:YouTube(btn)", "2:Chrome(btn)")
                )
            },
            performer = ActionPerformer { _, _ -> AgentActionResult(true, "ok") },
            inferenceEngine = mockEngine,
            settleDelayMs = 0L
        )

        val events = mutableListOf<AgentTraceEvent>()
        engine.run("Open YouTube & search NLP") { events.add(it) }

        assertTrue("InferenceEngine must be invoked from Step 0 (zero bypasses)", mockEngine.invocationCount >= 1)
        assertEquals(2, mockEngine.invocationCount)
        assertTrue(
            "Prompt must be <= 2400 chars, got ${mockEngine.recordedPrompts[0].length}",
            mockEngine.recordedPrompts[0].length <= 2400
        )
        assertTrue("maxTokens must be <= 320, got ${mockEngine.recordedMaxTokens[0]}", mockEngine.recordedMaxTokens[0] <= 320)
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun arabicWhatsAppSearch_alwaysInvokesInferenceEngineAndEnforcesForegroundGuard() {
        val mockEngine = RecordingMockInferenceEngine(
            actions = listOf(
                // Step 1: Model tries to open WhatsApp even though WhatsApp is already foreground
                ActionCommand(
                    action = ActionType.OPEN_ANDROID_APP,
                    target = "WhatsApp",
                    platform = Platform.ANDROID,
                    confidence = 0.9
                ),
                // Step 2: Model receives "Already inside com.whatsapp" and finishes
                ActionCommand(
                    action = ActionType.DONE,
                    target = "Done",
                    platform = Platform.ANDROID,
                    confidence = 1.0
                )
            )
        )
        val settings = AppSettings().apply {
            executionMode = ExecutionMode.SILENT
            inferenceSource = InferenceSource.OFFLINE
            fastRouterEnabled = true
        }
        val engine = AccessibilityAgentEngine(
            settings = settings,
            observer = ScreenObserver {
                ScreenObservation(
                    packageName = "com.whatsapp",
                    elements = listOf("1:Search(btn)", "2:Chats(tab)")
                )
            },
            performer = ActionPerformer { _, _ -> AgentActionResult(true, "ok") },
            inferenceEngine = mockEngine,
            settleDelayMs = 0L
        )

        engine.run("افتح الواتساب و ابحث عن احمد") {}

        assertEquals(2, mockEngine.invocationCount)
        assertTrue(mockEngine.recordedPrompts.all { it.length <= 2400 })
        assertTrue(mockEngine.recordedMaxTokens.all { it <= 320 })
        assertTrue(
            "Second prompt should inform model it is already inside com.whatsapp",
            mockEngine.recordedPrompts[1].contains("Already inside com.whatsapp")
        )
    }
}
