package com.silentexec.android.exec

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import org.junit.Assert.*
import org.junit.Test

class YouTubeCheckpointSettlementTest {
    @Test fun allOutcomesRetireOnlyProvenCleanPreAdmissionRecords() {
        val clean = setOf(
            YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE,
            YouTubeSearchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
            YouTubeSearchDispatch.Outcome.UNAVAILABLE
        )
        assertEquals(6, YouTubeSearchDispatch.Outcome.entries.size)
        for (claimed in listOf(false, true)) {
            for (outcome in YouTubeSearchDispatch.Outcome.entries) {
                for (cleanupSucceeds in listOf(false, true)) {
                    var retireCalls = 0
                    val settlement = settleYouTubeCheckpoint(claimed, outcome) {
                        retireCalls++
                        cleanupSucceeds
                    }
                    val shouldRetire = !claimed && outcome in clean
                    assertEquals("$claimed / $outcome / $cleanupSucceeds retire count", if (shouldRetire) 1 else 0, retireCalls)
                    assertEquals(
                        "$claimed / $outcome / $cleanupSucceeds settlement",
                        if (!shouldRetire) YouTubeCheckpointSettlement.REVIEW_ONLY
                        else if (cleanupSucceeds) YouTubeCheckpointSettlement.RETIRED
                        else YouTubeCheckpointSettlement.CLEANUP_UNCERTAIN,
                        settlement
                    )
                }
            }
        }
    }

    @Test fun stopDuringInitialObservationReportsCancellationBeforeBlankOrSensitiveScreen() {
        for (observation in listOf(
            ScreenObservation("", emptyList()),
            ScreenObservation("fixture.host", listOf("Password"))
        )) {
            var observations = 0
            var calls = 0
            var modelCalls = 0
            val phases = mutableListOf<AgentPhase>()
            val events = mutableListOf<AgentTraceEvent>()
            lateinit var runner: AgentOrchestrator
            runner = AgentOrchestrator(
                settings = AppSettings().apply {
                    language = "en"
                    fastRouterEnabled = true
                    inferenceSource = InferenceSource.OFFLINE
                    executionMode = ExecutionMode.INTERACTIVE
                },
                observer = ScreenObserver { observations++; runner.cancel(); observation },
                phaseObserver = { phases.add(it) },
                customDecider = { modelCalls++; error("Unexpected inference") },
                youtubeSearchIntent = { _, _, _ -> calls++; error("Unexpected dispatch") }
            )
            runner.run("open YouTube and search for llms and open First video") { events.add(it) }
            assertEquals(1, observations)
            assertEquals(0, calls)
            assertEquals(0, modelCalls)
            assertFalse(runner.mayHaveDispatchedYouTubeSearch())
            assertEquals(listOf(AgentPhase.OBSERVING), phases)
            assertEquals(AgentTraceEvent.Cancelled, events.last())
            assertEquals(1, events.count { it == AgentTraceEvent.Cancelled })
            assertTrue(events.none { it is AgentTraceEvent.Failed || it is AgentTraceEvent.Finished })
        }
    }
}
