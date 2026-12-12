package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.Platform
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.nlp.InferenceEngine
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCompletionSourceTest {
    @Test
    fun inferenceWorkerExitsAfterEachRunIncludingFailures() {
        val currentWorker = AtomicReference<Thread>()
        var failInference = false
        val engine = object : InferenceEngine {
            override val engineName = "Fixture"
            override fun isLoaded() = true
            override fun setModelFile(modelFile: File?, threads: Int) = Unit
            override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (Result<Unit>) -> Unit) =
                onComplete(Result.success(Unit))
            override fun unload() = Unit
            override fun inferActionCommand(userQuery: String, grammarText: String, maxTokens: Int): Result<ActionCommand> {
                currentWorker.set(Thread.currentThread())
                return if (failInference) Result.failure(IllegalStateException("Fixture inference failure"))
                else Result.success(ActionCommand(action = ActionType.DONE, target = "Fixture done",
                    platform = Platform.ANDROID, confidence = 1.0))
            }
        }
        val agent = AgentOrchestrator(
            settings = AppSettings().apply {
                inferenceSource = InferenceSource.OFFLINE
                executionMode = ExecutionMode.DRY_RUN
            },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            inferenceEngine = engine,
            maxSteps = 1,
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        agent.run("Complete isolated fixture") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Finished)
        val successfulWorker = requireNotNull(currentWorker.get())
        successfulWorker.join(2000)
        assertFalse("Worker must exit after completion", successfulWorker.isAlive)

        failInference = true
        events.clear()
        agent.run("Fail isolated fixture") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Failed)
        val failedWorker = requireNotNull(currentWorker.get())
        assertNotSame(successfulWorker, failedWorker)
        failedWorker.join(2000)
        assertFalse("Worker must exit after failure", failedWorker.isAlive)
    }

    @Test
    fun modelDoneIsNotAnIndependentlyVerifiedResult() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { _, _ -> error("No action expected for a model Done signal") },
            customDecider = { """{"action":"done","target":"fixture done claim","platform":"android","confidence":1.0}""" },
            maxSteps = 1,
            settleDelayMs = 0L
        ).run("Run the isolated fixture") { events.add(it) }
        val terminal = events.filterIsInstance<AgentTraceEvent.Finished>().single()
        assertEquals(AgentCompletionSource.MODEL_REPORTED, terminal.source)
        assertTrue(events.none { it is AgentTraceEvent.Acted })
    }
}
