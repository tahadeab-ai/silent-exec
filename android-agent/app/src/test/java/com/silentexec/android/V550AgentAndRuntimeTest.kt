package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.exec.ActionPerformer
import com.silentexec.android.exec.AgentActionResult
import com.silentexec.android.exec.AgentLoopRunner
import com.silentexec.android.exec.AgentStepUpdate
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.TreeCompressor
import com.silentexec.android.exec.UiNodeSnapshot
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.PromptFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V550AgentAndRuntimeTest {

    @Test
    fun compressForAgent_capsAt14ElementsOmitsCoordinatesAndFits900CharBudget() {
        val nodes = (1..25).map { idx ->
            UiNodeSnapshot(
                id = idx,
                parentId = -1,
                className = "android.widget.Button",
                text = "Element $idx",
                left = 10,
                top = idx * 80,
                right = 500,
                bottom = idx * 80 + 60,
                isVisible = true,
                isClickable = true
            )
        }
        val snapshot = TreeCompressor.compressForAgent(nodes, goal = "Tap Element 1")
        assertEquals(14, snapshot.nodeMap.size)
        assertFalse("Prompt text must not contain (x,y) coords", snapshot.promptText.contains("(255,"))

        val prompt = PromptFormatter.buildCompactAgentPrompt(
            userGoal = "Open ChatGPT and ask about Kotlin coroutines",
            foregroundPkg = "com.openai.chatgpt",
            compactScreen = snapshot.promptText,
            lastHistoryLine = "Step 1: open_app(ChatGPT) -> OK"
        )
        assertTrue("Agent prompt must be <= 900 chars, was ${prompt.length}", prompt.length <= 900)
        assertTrue(prompt.contains("Foreground: com.openai.chatgpt"))
    }

    @Test
    fun foregroundPackageGuard_preventsRelaunchingAlreadyForegroundApp() {
        assertTrue(AgentLoopRunner.isSameAppAsForeground("ChatGPT", "com.openai.chatgpt"))
        assertTrue(AgentLoopRunner.isSameAppAsForeground("com.openai.chatgpt", "com.openai.chatgpt"))
        assertFalse(AgentLoopRunner.isSameAppAsForeground("YouTube", "com.openai.chatgpt"))

        val launchedApps = mutableListOf<String>()
        val fakePerformer = object : ActionPerformer {
            override fun launchApp(packageName: String) = AgentActionResult(true, "launched").also {
                launchedApps.add(packageName)
            }
            override fun openAppByName(appName: String) = AgentActionResult(true, "opened").also {
                launchedApps.add(appName)
            }
            override fun clickByTarget(target: String) = AgentActionResult(true, "clicked")
            override fun inputText(target: String?, text: String, pressEnter: Boolean) = AgentActionResult(true, "typed")
            override fun scroll(direction: String) = AgentActionResult(true, "scrolled")
            override fun pressBack() = AgentActionResult(true, "back")
            override fun pressHome() = AgentActionResult(true, "home")
            override fun openUrl(url: String) = AgentActionResult(true, "url")
            override fun copyToClipboard(text: String) = AgentActionResult(true, "copied")
            override fun setVolume(percent: Int) = AgentActionResult(true, "vol")
            override fun toggleSetting(setting: String, enable: Boolean?) = AgentActionResult(true, "setting")
            override fun sendSms(to: String, body: String) = AgentActionResult(true, "sms")
            override fun createNote(title: String, body: String) = AgentActionResult(true, "note")
        }

        val settings = AppSettings().apply {
            executionMode = ExecutionMode.SILENT
            inferenceSource = InferenceSource.OFFLINE
            fastRouterEnabled = false
        }
        var turn = 0
        val runner = AgentLoopRunner(
            executor = AndroidActionExecutor(fakePerformer),
            settings = settings,
            stepDelayMs = 0L,
            uiObserver = { listOf("1:Ask anything(input)") },
            decider = { prompt ->
                turn++
                if (turn == 1) {
                    // Model tries to open ChatGPT even though ChatGPT is already foreground
                    """{"action":"open_app","target":"com.openai.chatgpt"}"""
                } else {
                    """{"action":"done","msg":"ok"}"""
                }
            }
        )
        val updates = mutableListOf<AgentStepUpdate>()
        runner.run("Ask ChatGPT", onUpdate = { updates.add(it) })
        assertTrue(updates.any { it is AgentStepUpdate.AllCompleted })
    }

    @Test
    fun modelCatalog_includesLiteRtLmModelsAndDetectsRuntimeByExtension() {
        assertEquals(ModelRuntimeType.LITERT_LM, ModelRuntimeType.fromFilename("Gemma3-1B-IT.litertlm"))
        assertEquals(ModelRuntimeType.LLAMA_CPP, ModelRuntimeType.fromFilename("Qwen3.5-2B-Q4_K_M.gguf"))
        assertTrue(ModelCatalog.ENTRIES.any { it.runtimeType == ModelRuntimeType.LITERT_LM })
    }
}
