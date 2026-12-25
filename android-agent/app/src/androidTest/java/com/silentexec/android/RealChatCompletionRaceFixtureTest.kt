package com.silentexec.android

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Actual production Chat jobs with an app-owned, unauthenticated loopback SSE server.
 * Only deterministic terminal/fallback Handler posting is deferred by the DEBUG
 * seam; no fake reply, inference job, state mutation, or external provider.
 */
class RealChatCompletionRaceFixtureTest {
    private class Exchange(val prompt: String, val answer: String) {
        val received = CountDownLatch(1)
        val respond = CountDownLatch(1)
    }

    private class HeldPosts {
        private val posts = CopyOnWriteArrayList<() -> Unit>()
        private val arrived = CountDownLatch(2)

        fun hold(enqueue: () -> Unit) {
            posts.add(enqueue)
            arrived.countDown()
        }

        fun awaitBoth() {
            assertTrue("Actual terminal and worker-completion posts were not both captured",
                arrived.await(20, TimeUnit.SECONDS))
            assertEquals("Each actual reply must produce exactly two captured posts", 2, posts.size)
        }

        fun release() {
            val queued = posts.toList()
            posts.clear()
            queued.forEach { it() }
        }
    }

    private data class Running(val id: String, val job: Job)

    @Test fun actualReadyReplySurvivesStopAndRecreationBeforePosts() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("realChatCompletionRaceFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        assertNull(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork)
        assertNull(SilentExecAccessibilityService.get())
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalBase = settings.openAiApiBase
        val originalModel = settings.openAiApiModel
        val originalKey = settings.openAiApiKey
        val originalThinking = settings.thinkingModeEnabled
        val originalPrompt = settings.chatSystemPrompt
        val exchanges = listOf(
            Exchange("Synthetic first request", "Fixture answer alpha."),
            Exchange("Synthetic second request", "Fixture answer beta."),
            Exchange("Synthetic third request", "Fixture answer gamma."),
            Exchange("Synthetic fourth request", "Fixture answer delta.")
        )
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val server = FutureTask(Callable {
            listener.soTimeout = 30_000
            for (exchange in exchanges) {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = DataInputStream(socket.getInputStream().buffered())
                    @Suppress("DEPRECATION")
                    fun headerLine(): String = input.readLine() ?: error("Unexpected end of loopback request")
                    check(headerLine().startsWith("POST /v1/chat/completions "))
                    var length = -1
                    var ended = false
                    repeat(64) {
                        if (!ended) {
                            val line = headerLine()
                            if (line.isEmpty()) ended = true
                            else {
                                check(!line.startsWith("Authorization:", ignoreCase = true))
                                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                    length = line.substringAfter(':').trim().toInt()
                                }
                            }
                        }
                    }
                    check(ended && length in 1..65_536)
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    val body = JSONObject(bytes.toString(Charsets.UTF_8))
                    check(body.getString("model") == "synthetic-race-fixture" && body.getBoolean("stream"))
                    val messages = body.getJSONArray("messages")
                    val last = messages.getJSONObject(messages.length() - 1)
                    check(last.getString("role") == "user" && last.getString("content") == exchange.prompt)
                    exchange.received.countDown()
                    check(exchange.respond.await(25, TimeUnit.SECONDS)) { "Fixture response was not released" }
                    val response = ("data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(exchange.answer)}}}]}\n\n" +
                        "data: [DONE]\n\n").toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().apply {
                        write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                            "Content-Length: ${response.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        write(response)
                        flush()
                    }
                }
            }
            true
        })
        Thread(server, "synthetic-chat-race-loopback").apply { isDaemon = true; start() }
        // Reflection is confined to the fixture and invokes the exact same
        // private Activity Send entry point as the real UI, with no mock.
        val send = MainActivity::class.java.getDeclaredMethod(
            "sendChatMessage", String::class.java, java.lang.Boolean.TYPE).apply { isAccessible = true }
        val firstPosts = HeldPosts()
        val thirdPosts = HeldPosts()
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel

        fun mark(stage: String) = inst.sendStatus(2, Bundle().apply { putString("real_chat_completion_race", stage) })

        fun await(label: String, predicate: () -> Boolean) {
            val until = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < until) {
                var done = false
                inst.runOnMainSync { done = predicate() }
                if (done) return
                SystemClock.sleep(50)
            }
            throw AssertionError(label)
        }

        fun start(owner: MainActivity, exchange: Exchange): Running {
            await("Runtime admission did not become idle before Send") {
                vm.hasRuntimeAdmission() && !vm.chatModelWork.hasOutstandingWork() &&
                    !vm.agentModelWork.hasOutstandingWork() && !vm.chatState.isStreaming
            }
            lateinit var running: Running
            inst.runOnMainSync {
                assertSame(owner, MainActivity.activeInstance)
                assertTrue(vm.hasRuntimeAdmission())
                assertFalse(vm.chatModelWork.hasOutstandingWork())
                assertFalse(vm.chatState.isStreaming)
                assertFalse("Fixture must explicitly select Chat before sending", vm.chatState.isAgentMode)
                assertTrue(vm.chatState.pendingAttachments.isEmpty())
                // The real send entry point constructs a new coroutine and
                // tracks its runtime lease exactly as it does for UI Send.
                send.invoke(owner, exchange.prompt, false)
                val id = checkNotNull(vm.chatState.activeReplyId)
                val job = checkNotNull(vm.activeChatJob)
                assertTrue(vm.chatModelWork.hasOutstandingWork())
                running = Running(id, job)
            }
            assertTrue("No actual synthetic HTTP request", exchange.received.await(15, TimeUnit.SECONDS))
            return running
        }

        fun assertStreaming(running: Running) {
            assertSame(running.job, vm.activeChatJob)
            assertEquals(running.id, vm.chatState.activeReplyId)
            assertTrue(vm.chatState.isStreaming)
            assertTrue(vm.chatState.messages.single { it.id == running.id }.isStreaming)
        }

        fun assertFinal(running: Running, expected: String): ChatMessage {
            val reply = vm.chatState.messages.single { it.id == running.id }
            assertEquals(ChatRole.ASSISTANT, reply.role)
            assertEquals(expected, reply.content)
            assertFalse(reply.isStreaming)
            val telemetry = checkNotNull(reply.telemetry)
            assertTrue(telemetry.tokenCount > 0)
            assertTrue(telemetry.engineLabel.startsWith("Cloud ("))
            return reply
        }

        fun readyBeforePosts(running: Running, exchange: Exchange, held: HeldPosts) {
            exchange.respond.countDown()
            held.awaitBoth()
            await("Actual worker did not drain before deferred Handler posts") {
                running.job.isCompleted && !vm.chatModelWork.hasOutstandingWork()
            }
            inst.runOnMainSync {
                assertStreaming(running)
                assertNull("Terminal result is not committed until its callback or synchronous owner cleanup",
                    vm.chatState.messages.single { it.id == running.id }.telemetry)
            }
        }

        fun finishNormally(running: Running, exchange: Exchange) {
            exchange.respond.countDown()
            await("Actual new reply did not finish normally") {
                running.job.isCompleted && !vm.chatModelWork.hasOutstandingWork() &&
                    vm.activeChatJob == null && !vm.chatState.isStreaming
            }
            inst.runOnMainSync { assertFinal(running, exchange.answer) }
        }

        try {
            settings.openAiApiBase = "http://127.0.0.1:${listener.localPort}/v1"
            settings.openAiApiModel = "synthetic-race-fixture"
            settings.openAiApiKey = ""
            settings.inferenceSource = InferenceSource.OPENAI_COMPAT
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
                assertTrue("Isolated fixture must start with no previous turns", vm.chatState.messages.isEmpty())
                launched.chatCompletionDispatchForTest = firstPosts::hold
            }

            val first = start(launched, exchanges[0])
            readyBeforePosts(first, exchanges[0], firstPosts)
            lateinit var firstFinal: ChatMessage
            inst.runOnMainSync {
                launched.stopChatStreaming()
                assertNull(vm.activeChatJob)
                assertNull(vm.chatState.activeReplyId)
                assertFalse(vm.chatState.isStreaming)
                firstFinal = assertFinal(first, exchanges[0].answer)
                launched.chatCompletionDispatchForTest = null
            }
            mark("actual_ready_final_preserved_by_stop_before_post")

            val second = start(launched, exchanges[1])
            firstPosts.release()
            inst.runOnMainSync {
                assertStreaming(second)
                assertEquals(firstFinal, assertFinal(first, exchanges[0].answer))
            }
            mark("actual_old_terminal_and_fallback_cannot_clear_new_reply")

            // Production now uses singleTask/document-never. Requesting a
            // separate task during this actual streaming job must deliver
            // a new editable draft to the same owner, not create a waiting
            // Activity or start another Chat/Agent request.
            val originalTask = launched.taskId
            val shared = "Synthetic share while streaming"
            val prior = "Synthetic unsent text"
            val combined = "$prior\n\n$shared"
            inst.runOnMainSync {
                vm.chatState.composerText = prior
                context.startActivity(Intent(context, MainActivity::class.java)
                    .setAction(Intent.ACTION_SEND)
                    .putExtra(Intent.EXTRA_TEXT, shared)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
            }
            await("Relaunch did not deliver the draft to the admitted owner") {
                MainActivity.activeInstance === launched && !launched.isDestroyed &&
                    launched.taskId == originalTask && vm.hasRuntimeAdmission() &&
                    ViewModelProvider(launched)[SilentExecSessionViewModel::class.java] === vm &&
                    vm.chatState.composerText == combined &&
                    !vm.chatState.isAgentMode && vm.uiState.activeTab == AgentTab.CHAT &&
                    ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED).contains(launched)
            }
            inst.runOnMainSync {
                assertStreaming(second)
                assertFalse(vm.uiState.isRunning)
                assertEquals(4, vm.chatState.messages.size)
                assertEquals(1L, exchanges[2].received.count)
            }
            mark("actual_same_owner_relaunch_preserves_streaming_chat")
            finishNormally(second, exchanges[1])
            inst.runOnMainSync {
                assertEquals(combined, vm.chatState.composerText)
                assertFalse(vm.chatState.isAgentMode)
                vm.chatState.composerText = ""
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.isAgentMode = false
            }
            await("Fixture did not return to Chat mode") {
                vm.uiState.activeTab == AgentTab.CHAT && !vm.chatState.isAgentMode
            }

            inst.runOnMainSync { launched.chatCompletionDispatchForTest = thirdPosts::hold }
            val third = start(launched, exchanges[2])
            readyBeforePosts(third, exchanges[2], thirdPosts)
            inst.runOnMainSync { launched.recreate() }
            await("Activity recreation did not replace owner") {
                val current = MainActivity.activeInstance
                current != null && current !== launched && launched.isDestroyed
            }
            lateinit var successor: MainActivity
            lateinit var thirdFinal: ChatMessage
            inst.runOnMainSync {
                successor = checkNotNull(MainActivity.activeInstance)
                activity = successor
                assertSame(vm, ViewModelProvider(successor)[SilentExecSessionViewModel::class.java])
                assertNull(vm.activeChatJob)
                assertNull(vm.chatState.activeReplyId)
                assertFalse(vm.chatState.isStreaming)
                thirdFinal = assertFinal(third, exchanges[2].answer)
            }
            mark("actual_ready_final_preserved_by_on_destroy_before_post")

            val fourth = start(successor, exchanges[3])
            thirdPosts.release()
            inst.runOnMainSync {
                assertStreaming(fourth)
                assertEquals(thirdFinal, assertFinal(third, exchanges[2].answer))
                assertEquals(firstFinal, assertFinal(first, exchanges[0].answer))
            }
            mark("actual_retired_activity_posts_cannot_clear_successor_reply")
            finishNormally(fourth, exchanges[3])
            inst.runOnMainSync {
                assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT, ChatRole.USER, ChatRole.ASSISTANT,
                    ChatRole.USER, ChatRole.ASSISTANT, ChatRole.USER, ChatRole.ASSISTANT),
                    vm.chatState.messages.map { it.role })
                assertTrue(vm.chatState.messages.none { it.isStreaming })
            }
            assertTrue(server.get(5, TimeUnit.SECONDS))
            assertNull(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork)
            mark("four_actual_loopback_replies_no_external_network")
        } finally {
            exchanges.forEach { it.respond.countDown() }
            firstPosts.release()
            thirdPosts.release()
            runCatching { listener.close() }
            server.cancel(true)
            inst.runOnMainSync {
                activity?.chatCompletionDispatchForTest = null
                activity?.finish()
            }
            settings.inferenceSource = originalSource
            settings.openAiApiBase = originalBase
            settings.openAiApiModel = originalModel
            settings.openAiApiKey = originalKey
            settings.thinkingModeEnabled = originalThinking
            settings.chatSystemPrompt = originalPrompt
        }
    }
}
