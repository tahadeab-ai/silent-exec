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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Isolated offline emulator test. Uses the production Chat UI and JNI, not mocked tokens. */
class RealChatRetryFixtureTest {
    @Test
    fun chatGeneratesWithRealGgufAfterMissingFileFailure() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("realChatRetryFixture"))
        assertNull(SilentExecAccessibilityService.get())
        val context = inst.targetContext
        val staged = File(context.filesDir, "ci-chat-retry.gguf")
        assertTrue(staged.isFile)
        assertTrue(OnDeviceLlamaEngine.isNativeLoaded)
        val modelName = "ci-chat-retry-" + java.util.UUID.randomUUID() + ".gguf"
        val target = OnDeviceLlamaEngine.resolveCanonicalModelFile(context, modelName)
        assertTrue(!target.exists())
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
        val prompt = "Say hello in one short sentence."
        var originalCount = 0

        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("real_chat_retry", stage) })

        fun awaitState(timeoutMs: Long, label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < end) {
                var complete = false
                inst.runOnMainSync { complete = predicate() }
                if (complete) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }

        fun send() {
            inst.runOnMainSync { vm.chatState.composerText = prompt }
            val end = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < end) {
                val root = inst.uiAutomation.rootInActiveWindow
                if (root != null && root.packageName?.toString() == context.packageName) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        if (node.packageName?.toString() == context.packageName &&
                            (node.text?.toString() == "Send" || node.contentDescription?.toString() == "Send")) {
                            val button = generateSequence(node) { it.parent }.firstOrNull {
                                it.packageName?.toString() == context.packageName &&
                                    it.isClickable && it.isVisibleToUser && it.isEnabled
                            }
                            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
                        }
                        for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
                    }
                }
                SystemClock.sleep(100)
            }
            throw AssertionError("Enabled Chat Send control was not available")
        }

        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = modelName
            settings.contextWindowSize = 2048
            settings.maxOutputTokens = 64
            settings.chatTemperature = 0f
            settings.thinkingModeEnabled = false
            settings.chatSystemPrompt = "Answer briefly."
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
            send()
            awaitState(25_000, "Missing GGUF did not yield a completed error turn") {
                val turns = vm.chatState.messages.drop(originalCount)
                turns.size == 2 && !vm.chatState.isStreaming && !vm.chatState.isModelLoading &&
                    turns.last().role == ChatRole.SYSTEM_ERROR
            }
            inst.runOnMainSync {
                val turns = vm.chatState.messages.drop(originalCount)
                assertEquals(listOf(ChatRole.USER, ChatRole.SYSTEM_ERROR), turns.map { it.role })
                assertEquals(prompt, turns[0].content)
                assertTrue(turns[1].content.startsWith("The local model could not be prepared."))
                assertTrue(turns.none { it.isStreaming })
            }
            evidence("missing_gguf_rejected")

            // Repair only the selected file. Do not recreate the Activity or replace the runtime.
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
            send()
            awaitState(140_000, "Retry did not complete a second turn") {
                val turns = vm.chatState.messages.drop(originalCount)
                turns.size == 4 && !vm.chatState.isStreaming && !vm.chatState.isModelLoading &&
                    turns.none { it.isStreaming }
            }
            inst.runOnMainSync {
                val turns = vm.chatState.messages.drop(originalCount)
                assertEquals(listOf(ChatRole.USER, ChatRole.SYSTEM_ERROR, ChatRole.USER, ChatRole.ASSISTANT),
                    turns.map { it.role })
                assertEquals(prompt, turns[2].content)
                assertTrue("No visible generated answer", turns[3].content.isNotBlank())
                val telemetry = checkNotNull(turns[3].telemetry)
                assertEquals("Local (llama.cpp)", telemetry.engineLabel)
                assertTrue(telemetry.tokenCount > 0)
            }
            assertNull(SilentExecAccessibilityService.get())
            evidence("actual_gguf_reply_after_retry")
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
