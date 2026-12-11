package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCompletionSourceTest {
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
