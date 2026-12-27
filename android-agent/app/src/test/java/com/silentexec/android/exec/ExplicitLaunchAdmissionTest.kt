package com.silentexec.android.exec

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import org.junit.Assert.*
import org.junit.Test

/** Synthetic route-boundary tests, not evidence of a real Android window. */
class ExplicitLaunchAdmissionTest {
    private fun settings() = AppSettings().apply {
        language = "en"
        executionMode = ExecutionMode.INTERACTIVE
        inferenceSource = InferenceSource.OFFLINE
    }

    @Test fun directLaunchFromObservedOwnForegroundDispatchesExactlyOnceWithoutInference() {
        val host = ScreenObservation("com.silentexec.android", emptyList(), signatureHash = "host|1")
        var dispatches = 0
        var inferences = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { host },
            fastIntent = FastIntent.YOUTUBE,
            fastLaunchForeground = { if (dispatches == 1) FastIntent.YOUTUBE.packageName else "" },
            screenControlAvailable = { true },
            customDecider = { inferences++; error("Unexpected model planning") },
            verifiedPerformer = { command, _ ->
                assertEquals(ActionType.OPEN_ANDROID_APP, command.action)
                assertEquals(FastIntent.YOUTUBE.packageName, command.target)
                dispatches++
                ActionExecutionResult.Success("fixture launch", verified = true)
            },
            settleDelayMs = 0L
        ).run("open YouTube") { events.add(it) }
        assertEquals(1, dispatches)
        assertEquals(0, inferences)
        assertTrue(events.any { it is AgentTraceEvent.Finished && it.source == AgentCompletionSource.APP_VISIBLE })
    }

    @Test fun directLaunchRequiresConnectedServiceAndSafeForegroundThroughFinalAdmission() {
        for (failure in listOf("missing service", "no observation", "sensitive screen", "window replaced", "late disconnect")) {
            var reads = 0
            var inferences = 0
            var dispatches = 0
            var connected = failure != "missing service"
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = settings(),
                observer = ScreenObserver {
                    reads++
                    if (failure == "late disconnect" && reads == 2) connected = false
                    when {
                        failure == "no observation" -> ScreenObservation("", emptyList())
                        failure == "sensitive screen" -> ScreenObservation("fixture.app", listOf("Confirm payment"))
                        failure == "window replaced" && reads >= 2 -> ScreenObservation("fixture.other", emptyList())
                        else -> ScreenObservation("com.silentexec.android", emptyList(), signatureHash = "host|1")
                    }
                },
                fastIntent = FastIntent.WHATSAPP,
                screenControlAvailable = { connected },
                customDecider = { inferences++; error("Unexpected model planning") },
                verifiedPerformer = { _, _ ->
                    dispatches++
                    ActionExecutionResult.Success("unexpected", verified = true)
                },
                settleDelayMs = 0L
            ).run("open whatsapp") { events.add(it) }
            assertEquals(failure, 0, dispatches)
            assertEquals(failure, 0, inferences)
            assertFalse(failure, events.any { it is AgentTraceEvent.Finished })
            assertTrue(failure, events.any { it is AgentTraceEvent.Failed })
        }
    }

    @Test fun genericNoObservationStillFailsBeforePlanningOrDispatch() {
        val events = mutableListOf<AgentTraceEvent>()
        var inferences = 0
        var dispatches = 0
        AgentOrchestrator(
            settings = settings(),
            observer = ScreenObserver { ScreenObservation("", emptyList()) },
            screenControlAvailable = { true },
            customDecider = { inferences++; error("Unexpected model planning") },
            verifiedPerformer = { _, _ ->
                dispatches++
                ActionExecutionResult.Success("unexpected", verified = true)
            },
            settleDelayMs = 0L
        ).run("Inspect a synthetic fixture") { events.add(it) }
        assertEquals(0, inferences)
        assertEquals(0, dispatches)
        assertTrue(events.any { it is AgentTraceEvent.Failed && it.message.startsWith("No screen observation is available.") })
    }
}
