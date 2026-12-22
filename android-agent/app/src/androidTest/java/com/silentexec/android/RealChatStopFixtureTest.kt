package com.silentexec.android

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

/** Real offline app-owned Chat: stop a streamed GGUF reply, then send again. */
class RealChatStopFixtureTest {
    @Test
    fun stopActualGenerationAndPreserveStoppedTurnDuringNextReply() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("realChatStopFixture"))
        assertNull(SilentExecAccessibilityService.get())
        val context = inst.targetContext
        val staged = File(context.filesDir, "ci-chat-retry.gguf")
        assertTrue(staged.isFile)
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)
        val name = "ci-chat-stop-" + java.util.UUID.randomUUID() + ".gguf"
        val target = OnDeviceLlamaEngine.resolveCanonicalModelFile(context, name)
        assertFalse(target.exists())
        val settings = AppSettings(context)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldContext = settings.contextWindowSize
        val oldMax = settings.maxOutputTokens
        val oldTemp = settings.chatTemperature
        val oldThinking = settings.thinkingModeEnabled
        val oldPrompt = settings.chatSystemPrompt
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        var originalCount = 0
        val longPrompt = "Write the numbers from 1 to 200 in order, separated by commas. Continue until 200."
        val nextPrompt = "Say hello in one short sentence."

        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("real_chat_stop", stage) })
        fun awaitState(timeoutMs: Long, label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                var done = false
                inst.runOnMainSync { done = predicate() }
                if (done) return
                SystemClock.sleep(30)
            }
            throw AssertionError(label)
        }
        fun clickControl(label: String, timeoutMs: Long = 15_000) {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                val root = inst.uiAutomation.rootInActiveWindow
                if (root != null && root.packageName?.toString() == context.packageName) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        if (node.packageName?.toString() == context.packageName &&
                            (node.text?.toString() == label || node.contentDescription?.toString() == label)) {
                            val button = generateSequence(node) { it.parent }.firstOrNull {
                                it.packageName?.toString() == context.packageName &&
                                    it.isClickable && it.isVisibleToUser && it.isEnabled
                            }
                            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
                        }
                        for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
                    }
                }
                SystemClock.sleep(30)
            }
            throw AssertionError("Enabled app control missing: " + label)
        }
        fun send(prompt: String) {
            inst.runOnMainSync { vm.chatState.composerText = prompt }
            clickControl("Send")
        }
        try {
            staged.copyTo(target, overwrite = false)
            val digest = MessageDigest.getInstance("SHA-256")
            target.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    digest.update(buffer, 0, count)
                }
            }
            assertEquals("bda484992f9655d22504b14e57985257fa6a86937c61f957cf99c10a3bcae169",
                digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = name
            settings.contextWindowSize = 2048
            settings.maxOutputTokens = 512
            settings.chatTemperature = 0f
            settings.thinkingModeEnabled = false
            settings.chatSystemPrompt = "Follow the user's instructions."
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
                originalCount = vm.chatState.messages.size
            }
            send(longPrompt)
            awaitState(110_000, "Model did not expose a nonempty active stream") {
                val turns = vm.chatState.messages.drop(originalCount)
                turns.size == 2 && turns[1].role == ChatRole.ASSISTANT &&
                    turns[1].isStreaming && vm.chatState.isStreaming &&
                    turns[1].content.isNotBlank()
            }
            evidence("actual_gguf_streaming_before_stop")
            clickControl("Stop", 5_000)
            awaitState(10_000, "Stop did not end active UI streaming") { !vm.chatState.isStreaming }
            var stoppedId = ""
            var stoppedContent = ""
            var stoppedWasValid = false
            inst.runOnMainSync {
                val stopped = vm.chatState.messages[originalCount + 1]
                stoppedId = stopped.id
                stoppedContent = stopped.content
                stoppedWasValid = stopped.role == ChatRole.ASSISTANT && !stopped.isStreaming && stoppedContent.isNotBlank()
                // Immediately stage a fresh request. Do not wait for the old native job.
                settings.maxOutputTokens = 64
            }
            evidence("user_stop_accepted")
            send(nextPrompt)
            awaitState(130_000, "New request did not finish with an actual GGUF reply") {
                val turns = vm.chatState.messages.drop(originalCount)
                turns.size == 4 && !vm.chatState.isStreaming && !vm.chatState.isModelLoading &&
                    turns[3].role == ChatRole.ASSISTANT && !turns[3].isStreaming &&
                    turns[3].content.isNotBlank() && turns[3].telemetry?.let {
                        it.engineLabel == "Local (llama.cpp)" && it.tokenCount > 0
                    } == true
            }
            inst.runOnMainSync {
                val turns = vm.chatState.messages.drop(originalCount)
                assertTrue("Stop replaced partial assistant reply with an error", stoppedWasValid)
                assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT, ChatRole.USER, ChatRole.ASSISTANT), turns.map { it.role })
                assertEquals(longPrompt, turns[0].content)
                assertEquals(stoppedId, turns[1].id)
                assertEquals("Late stopped-job callback changed the frozen reply", stoppedContent, turns[1].content)
                assertEquals(nextPrompt, turns[2].content)
                assertTrue(turns.none { it.isStreaming })
            }
            assertNull(SilentExecAccessibilityService.get())
            evidence("new_gguf_reply_preserved_cancelled_turn")
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.contextWindowSize = oldContext
            settings.maxOutputTokens = oldMax
            settings.chatTemperature = oldTemp
            settings.thinkingModeEnabled = oldThinking
            settings.chatSystemPrompt = oldPrompt
            if (target.exists()) target.delete()
        }
    }
}
