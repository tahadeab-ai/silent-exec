package com.silentexec.android

import com.silentexec.android.ui.awaitAgentModelLoad
import com.silentexec.android.ui.localChatModelReady
import com.silentexec.android.ui.runAgentWhenModelIsReady
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CancelledLocalPreparationTest {
    @Test
    fun lateSuccessfulPreparationCannotStartStoppedAgentOrAdmitChatWithOldModel() = runBlocking {
        val worker = Executors.newSingleThreadExecutor()
        val admitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val selected = AtomicReference("agent.gguf")
        val loaded = AtomicReference<String?>(null)
        val beforeChatPreparation = AtomicReference<String?>(null)
        try {
            val agent = launch(Dispatchers.Default) {
                runAgentWhenModelIsReady(
                    prepare = {
                        awaitAgentModelLoad(worker) {
                            admitted.countDown()
                            // Simulate native loading: cancellation of its wait cannot stop the work.
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                            while (release.count != 0L) {
                                val remaining = deadline - System.nanoTime()
                                if (remaining <= 0L) return@awaitAgentModelLoad false
                                try {
                                    release.await(remaining, TimeUnit.NANOSECONDS)
                                } catch (_: InterruptedException) {
                                    // Only this test fixture deliberately completes after interrupt.
                                }
                            }
                            loaded.set("agent.gguf")
                            true
                        }
                    },
                    run = { error("A late load started the stopped Agent") }
                )
            }
            assertTrue("The Agent load must have entered the worker", admitted.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { agent.cancelAndJoin() }
            selected.set("chat.gguf")

            val chat = async(start = CoroutineStart.UNDISPATCHED) {
                awaitAgentModelLoad(worker) {
                    localChatModelReady("chat.gguf", selected::get) {
                        beforeChatPreparation.set(loaded.get())
                        loaded.set("chat.gguf")
                        true
                    }
                }
            }
            assertFalse("Chat must wait behind the in-flight preparation", chat.isCompleted)
            release.countDown()

            assertTrue(withTimeout(5_000) { chat.await() })
            assertEquals("The previously admitted load must have finished first", "agent.gguf", beforeChatPreparation.get())
            assertEquals("chat.gguf", loaded.get())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
