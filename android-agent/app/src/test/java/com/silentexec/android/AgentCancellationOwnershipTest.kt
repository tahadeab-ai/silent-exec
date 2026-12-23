package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.shutdownAgentInferenceAndDrain
import com.silentexec.android.nlp.ModelRuntimeEngine
import com.silentexec.android.nlp.ModelRuntimeType
import com.silentexec.android.nlp.RuntimeCapabilities
import com.silentexec.android.nlp.RuntimeMessage
import com.silentexec.android.ui.AgentModelWork
import com.silentexec.android.ui.ownsChatRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class AgentCancellationOwnershipTest {
    @Test fun cancelledAgentReportsTerminalButRetainsJobUntilActualInferenceWorkerExits() = runBlocking {
        val work = AgentModelWork()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val terminal = CountDownLatch(1)
        val runtimeCancelCalls = AtomicInteger()
        val actions = AtomicInteger()
        // A synthetic runtime mimics a native model call that ignores interrupts.
        // This does not initialize LiteRT or claim native cancellation performance.
        val runtime = object : ModelRuntimeEngine {
            override val runtimeType = ModelRuntimeType.LITERT_LM
            override val engineName = "synthetic"
            override val capabilities = RuntimeCapabilities(true, false, true, true)
            override fun isLoaded() = true
            override fun activeContextLimit() = 4096
            override fun modelMaxContext() = 4096
            override fun loadModel(modelFile: File, threads: Int, contextSize: Int) = Result.success(Unit)
            override fun generateStream(
                messages: List<RuntimeMessage>, systemPrompt: String, temperature: Float,
                maxTokens: Int, enableThinking: Boolean, onToken: (String) -> Unit,
                isCancelled: () -> Boolean
            ): Result<String> = error("Unexpected Chat invocation")
            override fun generateActionJson(
                systemPrompt: String, userPrompt: String, grammarText: String, maxTokens: Int
            ): Result<String> {
                entered.countDown()
                while (release.count > 0) {
                    try { release.await() } catch (_: InterruptedException) { interrupted.countDown() }
                }
                return Result.success("""{"action":"done","target":"synthetic","platform":"android","confidence":1.0}""")
            }
            override fun cancel() { runtimeCancelCalls.incrementAndGet() }
            override fun unload() = Unit
        }
        val agent = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.INTERACTIVE
            },
            observer = ScreenObserver { ScreenObservation("com.example.ownedfixture", listOf("[1] b:Fixture")) },
            performer = com.silentexec.android.exec.ActionPerformer { _, _ ->
                actions.incrementAndGet()
                error("Cancelled inference must not dispatch any action")
            },
            runtimeEngine = runtime,
            settleDelayMs = 0L,
            maxSteps = 2
        )
        val owner = launch(Dispatchers.IO) {
            agent.run("Inspect synthetic fixture") {
                if (it is AgentTraceEvent.Failed || it is AgentTraceEvent.Cancelled) terminal.countDown()
            }
        }
        work.track(owner)
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            // Same ordering as MainActivity Stop: cancel the engine and its Job.
            agent.cancel()
            owner.cancel()
            assertTrue("LiteRT Stop must reach the selected runtime", runtimeCancelCalls.get() > 0)
            assertTrue("Infer worker received the cancellation interrupt", interrupted.await(3, TimeUnit.SECONDS))
            assertTrue("UI receives terminal event before native release", terminal.await(3, TimeUnit.SECONDS))
            assertTrue("Cancelled owner remains tracked while native call ignores interruption", work.hasOutstandingWork())
            assertFalse(owner.isCompleted)
            assertEquals(0, actions.get())
        } finally {
            release.countDown()
        }
        withTimeout(3000L) { owner.join() }
        assertFalse(work.hasOutstandingWork())
        assertEquals(0, actions.get())
    }

    @Test fun timedOutFutureStillRequiresActualWorkerTerminationAndRestoresInterrupt() {
        val worker = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val draining = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val interruptRestored = AtomicBoolean(false)
        val future = worker.submit {
            entered.countDown()
            while (release.count > 0) {
                try { release.await() } catch (_: InterruptedException) { }
            }
        }
        val owner = Thread {
            try {
                try {
                    future.get(30, TimeUnit.MILLISECONDS)
                    error("Expected timeout")
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    draining.countDown()
                }
                shutdownAgentInferenceAndDrain(worker)
                interruptRestored.set(Thread.currentThread().isInterrupted)
            } finally {
                finished.countDown()
            }
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            owner.start()
            assertTrue(draining.await(3, TimeUnit.SECONDS))
            assertTrue(future.isCancelled)
            owner.interrupt()
            assertFalse("Future cancellation is not actual worker termination",
                finished.await(100, TimeUnit.MILLISECONDS))
            assertFalse(worker.isTerminated)
            release.countDown()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            assertTrue(worker.isTerminated)
            assertTrue(interruptRestored.get())
        } finally {
            release.countDown()
            owner.join(3000)
            worker.shutdownNow()
        }
    }

    @Test fun oldChatJobCannotRegainOwnershipWhenNewRequestStarts() {
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        assertTrue(ownsChatRequest(first, first, "one", "one"))
        first.cancel()
        assertFalse(ownsChatRequest(first, first, "one", "one"))
        assertFalse(ownsChatRequest(first, second, "one", "one"))
        assertFalse(ownsChatRequest(second, second, "two", "one"))
        assertTrue(ownsChatRequest(second, second, "two", "two"))
        // Normal completion must still allow the owning posted result.
        second.complete(Unit)
        assertTrue(ownsChatRequest(second, second, "two", "two"))
        assertFalse(ownsChatRequest(second, null, "two", "two"))
    }
}
