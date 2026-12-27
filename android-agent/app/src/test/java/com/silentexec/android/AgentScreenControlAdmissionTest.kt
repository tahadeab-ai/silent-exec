package com.silentexec.android
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.FastIntent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.*
import org.junit.Test

class AgentScreenControlAdmissionTest {
    private fun settings(lang: String = "en", mode: ExecutionMode = ExecutionMode.INTERACTIVE) =
        AppSettings().apply { language = lang; executionMode = mode }
    private fun fixture() = ScreenObservation("com.example.fixture",
        listOf("19:First(btn)"), indexedTargets = setOf(19), clickableTargets = setOf(19))

    @Test fun missingServiceBeforeObservationOrModel() {
        for (language in listOf("en", "ar")) {
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(settings = settings(language),
                screenControlAvailable = { false },
                observer = ScreenObserver { error("Must not observe") },
                customDecider = { error("Must not infer") },
                verifiedPerformer = { _, _ -> error("Must not dispatch") }
            ).run("Inspect visible fixture") { events.add(it) }
            val failure = events.last() as AgentTraceEvent.Failed
            assertTrue(failure.message.contains(if (language == "en") "Manage permissions" else "إدارة الأذونات"))
            assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted })
        }
    }

    @Test fun connectedButBlankForegroundStopsBeforeInference() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { true },
            observer = ScreenObserver { ScreenObservation("", emptyList()) },
            customDecider = { error("Must not infer from unknown foreground") },
            verifiedPerformer = { _, _ -> error("Must not dispatch") }
        ).run("Inspect visible fixture") { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("No screen observation is available"))
        assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted })
    }

    @Test fun lossWhileDecodingDoesNotRepairOrDispatch() {
        var connected = true
        var calls = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { connected },
            observer = ScreenObserver { fixture() },
            customDecider = { calls++; connected = false; "malformed-json" },
            verifiedPerformer = { _, _ -> error("Must not dispatch after loss") }
        ).run("Inspect visible fixture") { events.add(it) }
        assertEquals(1, calls)
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
    }

    @Test fun blankAtIndexedDispatchFenceRejectsWithoutActing() {
        var observations = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { true },
            observer = ScreenObserver {
                if (++observations == 1) fixture() else ScreenObservation("", emptyList())
            },
            customDecider = { """{"action":"ui_click","target":"#19"}""" },
            verifiedPerformer = { _, _ -> error("Must not dispatch against blank window") }
        ).run("Inspect visible fixture") { events.add(it) }
        assertTrue(observations >= 2)
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
    }

    @Test fun lossAfterFirstActionPreventsSecondInferenceAndReplay() {
        var connected = true
        var calls = 0
        var dispatch = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { connected },
            observer = ScreenObserver { fixture() },
            customDecider = { calls++; """{"action":"ui_click","target":"#19"}""" },
            verifiedPerformer = { _, _ ->
                dispatch++
                connected = false
                ActionExecutionResult.Success("fixture verified", verified = true)
            },
            settleDelayMs = 0L
        ).run("Inspect visible fixture") { events.add(it) }
        assertEquals(1, calls)
        assertEquals(1, dispatch)
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
    }

    @Test fun dryRunDoesNotRequireLiveService() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(mode = ExecutionMode.DRY_RUN),
            screenControlAvailable = { error("Simulation must not query service") },
            observer = ScreenObserver { fixture() },
            customDecider = { """{"action":"done","target":"Fixture result"}""" },
            verifiedPerformer = { _, _ -> error("No external action") }
        ).run("Inspect synthetic fixture") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Finished)
    }

    @Test fun exactModelFreeLaunchRetainsOwnForegroundGate() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            fastIntent = FastIntent.ANDROID_SETTINGS,
            screenControlAvailable = { error("Explicit route retains own foreground proof") },
            observer = ScreenObserver { ScreenObservation("", emptyList()) },
            customDecider = { error("No model needed") },
            verifiedPerformer = { _, _ -> error("No launch without foreground proof") }
        ).run("Open Settings") { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("foreground"))
    }
}
