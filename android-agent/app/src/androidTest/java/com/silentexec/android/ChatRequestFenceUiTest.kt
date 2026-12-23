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
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Controlled local SSE server deliberately completes an old request during a new turn.
 * Exercises real New Chat and history selection with late loopback completion, not model accuracy.
 */
class ChatRequestFenceUiTest {
    @Test
    fun sessionSwitchRejectsLateCompletionAndKeepsSeparateHistory() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("chatSessionFixture"))
        assertNull(SilentExecAccessibilityService.get())
        val context = inst.targetContext
        val settings = AppSettings(context)
        assertTrue("Fresh synthetic fixture must not have an API key", settings.openAiApiKey.isBlank())
        val oldSource = settings.inferenceSource
        val oldBase = settings.openAiApiBase
        val oldModel = settings.openAiApiModel
        val oldThinking = settings.thinkingModeEnabled
        val oldLanguage = settings.language
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 35_000
        val pool = Executors.newFixedThreadPool(3)
        val releaseOld = CountDownLatch(1)
        val releaseNew = CountDownLatch(1)
        val requests = AtomicInteger()
        val firstPrompt = "First synthetic request."
        val nextPrompt = "Second synthetic request."
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel

        fun evidence(stage: String) = inst.sendStatus(2, Bundle().apply { putString("chat_fence", stage) })
        fun awaitState(label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < end) {
                var observed = false
                inst.runOnMainSync { observed = predicate() }
                if (observed) return
                SystemClock.sleep(30)
            }
            throw AssertionError(label)
        }
        fun clickControl(label: String) {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                val root = inst.uiAutomation.rootInActiveWindow
                if (root != null && root.packageName?.toString() == context.packageName) {
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        if (node.packageName?.toString() == context.packageName &&
                            (node.text?.toString()?.lineSequence()?.any { it == label } == true || node.contentDescription?.toString() == label)) {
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
            throw AssertionError("Enabled app control missing: $label")
        }
        fun send(prompt: String) {
            inst.runOnMainSync { vm.chatState.composerText = prompt }
            clickControl("Send")
        }
        fun serve(socket: Socket, index: Int) = socket.use { peer ->
            peer.soTimeout = 15_000
            val reader = peer.getInputStream().buffered()
            fun readHeaderLine(): String {
                val result = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = reader.read()
                    assertTrue("Incomplete HTTP header", b >= 0)
                    if (b == 10) break
                    if (b != 13) result.write(b)
                    assertTrue(result.size() < 8192)
                }
                return result.toString("US-ASCII")
            }
            assertTrue(readHeaderLine().startsWith("POST /v1/chat/completions "))
            var length = -1
            while (true) {
                val line = readHeaderLine()
                if (line.isEmpty()) break
                assertFalse("Fixture must be unauthenticated", line.startsWith("Authorization:", true))
                if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toInt()
            }
            assertTrue(length in 1..50_000)
            // HTTP Content-Length counts bytes, including any bilingual system prompt.
            val body = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val read = reader.read(body, offset, length - offset)
                assertTrue(read > 0)
                offset += read
            }
            val requestBody = String(body, Charsets.UTF_8)
            assertTrue(requestBody.contains(if (index == 1) firstPrompt else nextPrompt))
            if (index == 2) {
                assertFalse("New conversation received old conversation prompt", requestBody.contains(firstPrompt))
                assertFalse("New conversation received old conversation reply", requestBody.contains("Old partial"))
            }
            val output = peer.getOutputStream()
            fun write(value: String) {
                output.write(value.toByteArray(Charsets.UTF_8))
                output.flush()
            }
            fun token(value: String) =
                write("data: {\"choices\":[{\"delta\":{\"content\":\"$value\"}}]}\n\n")
            write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
            token(if (index == 1) "Old " else "New ")
            // TokenBatcher emits on a second token after its cadence, not a timer.
            Thread.sleep(200)
            token("partial")
            assertTrue((if (index == 1) releaseOld else releaseNew).await(30, TimeUnit.SECONDS))
            if (index == 1) {
                // The client is now cancelled; a late reply/EOF must not retire the new UI.
                runCatching { token(" LATE"); write("data: [DONE]\n\n") }
            } else {
                token(" finished")
                write("data: [DONE]\n\n")
            }
        }
        val accept = pool.submit<List<java.util.concurrent.Future<*>>> {
            (1..2).map { index ->
                val peer = server.accept()
                requests.incrementAndGet()
                pool.submit { serve(peer, index) }
            }
        }
        try {
            settings.inferenceSource = InferenceSource.OPENAI_COMPAT
            settings.openAiApiBase = "http://127.0.0.1:${server.localPort}/v1"
            settings.openAiApiModel = "synthetic-fence"
            settings.thinkingModeEnabled = true
            settings.setLanguageAndApply("en")
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.isArabic = false
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
                assertTrue(vm.chatState.messages.isEmpty())
                assertTrue(vm.chatState.pendingAttachments.isEmpty())
            }
            send(firstPrompt)
            awaitState("First controlled stream not visible") {
                vm.chatState.isStreaming && vm.chatState.messages.size == 2 &&
                    vm.chatState.messages.last().content == "Old partial" && vm.activeChatJob != null
            }
            lateinit var oldJob: Job
            inst.runOnMainSync { oldJob = checkNotNull(vm.activeChatJob) }
            evidence("old_partial_visible")
            var firstSession = ""
            inst.runOnMainSync { firstSession = vm.chatState.activeSessionId }
            clickControl("New Chat")
            awaitState("New Chat did not create an isolated session") {
                vm.chatState.activeSessionId != firstSession && vm.chatState.messages.isEmpty() &&
                    !vm.chatState.isStreaming && vm.activeChatJob == null &&
                    vm.chatState.sessions.any { it.id == firstSession &&
                        it.messages.map { m -> m.content } == listOf(firstPrompt, "Old partial") &&
                        it.messages.none { m -> m.isStreaming } }
            }
            var secondSession = ""
            inst.runOnMainSync { secondSession = vm.chatState.activeSessionId }
            evidence("new_session_retained_old_partial")
            assertFalse("Old request drained before replacement", oldJob.isCompleted)
            send(nextPrompt)
            awaitState("Replacement not visibly streaming in a separate conversation") {
                vm.chatState.activeSessionId == secondSession &&
                    vm.chatState.isStreaming && vm.chatState.messages.size == 2 &&
                    vm.chatState.messages.last().content == "New partial"
            }
            releaseOld.countDown()
            runBlocking { withTimeout(12_000) { oldJob.join() } }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                assertEquals(secondSession, vm.chatState.activeSessionId)
                val turns = vm.chatState.messages
                assertTrue(vm.chatState.isStreaming && turns.last().isStreaming)
                assertEquals(listOf(nextPrompt, "New partial"), turns.map { it.content })
                assertEquals(listOf(firstPrompt, "Old partial"),
                    vm.chatState.sessions.single { it.id == firstSession }.messages.map { it.content })
                assertNotNull(vm.activeChatJob)
            }
            evidence("late_old_completion_did_not_retire_replacement")
            releaseNew.countDown()
            awaitState("Replacement failed to finish") {
                !vm.chatState.isStreaming && vm.chatState.activeSessionId == secondSession &&
                    vm.chatState.messages.map { it.content } == listOf(nextPrompt, "New partial finished")
            }
            inst.runOnMainSync {
                assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT), vm.chatState.messages.map { it.role })
                assertTrue(vm.chatState.messages.none { it.isStreaming })
                assertNull(vm.activeChatJob)
            }
            evidence("new_session_completed_without_old_turn")
            clickControl("Chat History")
            clickControl(firstPrompt)
            awaitState("History did not restore first conversation") {
                vm.chatState.activeSessionId == firstSession &&
                    vm.chatState.messages.map { it.content } == listOf(firstPrompt, "Old partial") &&
                    vm.chatState.messages.none { it.isStreaming }
            }
            clickControl("Chat History")
            clickControl(nextPrompt)
            awaitState("History did not restore second conversation") {
                vm.chatState.activeSessionId == secondSession &&
                    vm.chatState.messages.map { it.content } == listOf(nextPrompt, "New partial finished") &&
                    vm.chatState.messages.none { it.isStreaming }
            }
            // Observe actual debounced persistence, without forcing a write or touching user data.
            val deadline = SystemClock.uptimeMillis() + 10_000
            var persisted = false
            while (SystemClock.uptimeMillis() < deadline) {
                val sessions = ChatHistoryStore.loadSessions(context)
                val first = sessions.singleOrNull { it.id == firstSession }
                val second = sessions.singleOrNull { it.id == secondSession }
                if (first?.messages?.map { it.content } == listOf(firstPrompt, "Old partial") &&
                    second?.messages?.map { it.content } == listOf(nextPrompt, "New partial finished") &&
                    sessions.size == 2 && sessions.all { it.messages.none { m -> m.isStreaming } }) {
                    persisted = true
                    break
                }
                SystemClock.sleep(50)
            }
            assertTrue("Two independent conversations were not persisted", persisted)
            evidence("history_restored_and_persisted_both_sessions")
            accept.get(5, TimeUnit.SECONDS).forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(2, requests.get())
            assertNull(SilentExecAccessibilityService.get())
        } finally {
            releaseOld.countDown()
            releaseNew.countDown()
            server.close()
            pool.shutdownNow()
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = oldSource
            settings.openAiApiBase = oldBase
            settings.openAiApiModel = oldModel
            settings.thinkingModeEnabled = oldThinking
            settings.setLanguageAndApply(oldLanguage)
        }
    }
}
