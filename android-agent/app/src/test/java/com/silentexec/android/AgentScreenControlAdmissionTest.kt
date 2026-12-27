package com.silentexec.android
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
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
            var observations = 0
            var calls = 0
            var dispatches = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(settings = settings(language),
                screenControlAvailable = { false },
                observer = ScreenObserver { observations++; error("Must not observe") },
                customDecider = { calls++; error("Must not infer") },
                verifiedPerformer = { _, _ -> dispatches++; error("Must not dispatch") }
            ).run("Inspect visible fixture") { events.add(it) }
            assertEquals(0, observations)
            assertEquals(0, calls)
            assertEquals(0, dispatches)
            val failure = events.last() as AgentTraceEvent.Failed
            assertTrue(failure.message.contains(if (language == "en") "Manage permissions" else "إدارة الأذونات"))
            assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted })
        }
    }

    @Test fun connectedButBlankForegroundStopsBeforeInference() {
        var observations = 0
        var calls = 0
        var dispatches = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { true },
            observer = ScreenObserver { observations++; ScreenObservation("", emptyList()) },
            customDecider = { calls++; error("Must not infer from unknown foreground") },
            verifiedPerformer = { _, _ -> dispatches++; error("Must not dispatch") }
        ).run("Inspect visible fixture") { events.add(it) }
        assertEquals(1, observations)
        assertEquals(0, calls)
        assertEquals(0, dispatches)
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("No screen observation is available"))
        assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted })
    }

    @Test fun lossWhileDecodingDoesNotRepairOrDispatch() {
        var connected = true
        var calls = 0
        var dispatches = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { connected },
            observer = ScreenObserver { fixture() },
            customDecider = { calls++; connected = false; "malformed-json" },
            verifiedPerformer = { _, _ -> dispatches++; error("Must not dispatch after loss") }
        ).run("Inspect visible fixture") { events.add(it) }
        assertEquals(1, calls)
        assertEquals(0, dispatches)
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("Screen control is not connected"))
        assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
    }

    @Test fun blankAtIndexedDispatchFenceRejectsWithoutActing() {
        var observations = 0
        var calls = 0
        var dispatches = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            screenControlAvailable = { true },
            observer = ScreenObserver {
                if (++observations == 1) fixture() else ScreenObservation("", emptyList())
            },
            customDecider = { calls++; """{"action":"ui_click","target":"#19"}""" },
            verifiedPerformer = { _, _ -> dispatches++; error("Must not dispatch against blank window") }
        ).run("Inspect visible fixture") { events.add(it) }
        assertEquals(2, observations)
        assertEquals(1, calls)
        assertEquals(0, dispatches)
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("No screen observation is available"))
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
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("Screen control is not connected"))
        assertEquals(1, events.count { it is AgentTraceEvent.Acted })
        assertTrue(events.none { it is AgentTraceEvent.Finished })
    }

    @Test fun dryRunDoesNotRequireLiveService() {
        var probes = 0
        var calls = 0
        var dispatches = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(mode = ExecutionMode.DRY_RUN),
            screenControlAvailable = { probes++; error("Simulation must not query service") },
            observer = ScreenObserver { fixture() },
            customDecider = { calls++; """{"action":"done","target":"Fixture result"}""" },
            verifiedPerformer = { _, _ -> dispatches++; error("No external action") }
        ).run("Inspect synthetic fixture") { events.add(it) }
        assertEquals(0, probes)
        assertEquals(1, calls)
        assertEquals(0, dispatches)
        assertTrue(events.last() is AgentTraceEvent.Finished)
    }

    @Test fun exactModelFreeLaunchRetainsOwnForegroundGate() {
        var probes = 0
        var observations = 0
        var calls = 0
        var dispatches = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(settings = settings(),
            fastIntent = FastIntent.ANDROID_SETTINGS,
            screenControlAvailable = { probes++; true },
            observer = ScreenObserver { observations++; ScreenObservation("", emptyList()) },
            customDecider = { calls++; error("No model needed") },
            verifiedPerformer = { _, _ -> dispatches++; error("No launch without foreground proof") }
        ).run("Open Settings") { events.add(it) }
        // A connected service is required for the interactive typed route,
        // but connection alone is not a valid foreground observation.
        assertTrue("Direct launch must probe live screen control", probes > 0)
        assertEquals(1, observations)
        assertEquals(0, calls)
        assertEquals(0, dispatches)
        val failure = events.last() as AgentTraceEvent.Failed
        assertTrue(failure.message.contains("Cannot safely verify the active screen"))
        assertTrue(failure.message.contains("No action was dispatched."))
        assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
    }

    @Test fun everyRealModelFreeRouteRequiresLiveServiceBeforeObservation() {
        for (language in listOf("en", "ar")) {
            for (mode in listOf(ExecutionMode.INTERACTIVE, ExecutionMode.SILENT)) {
                for ((goal, direct, whatsapp) in listOf(
                    Triple("Open Settings", FastIntent.ANDROID_SETTINGS, false),
                    Triple("Open WhatsApp and search for Fixture", null, true)
                )) {
                    var probes = 0
                    var observations = 0
                    var calls = 0
                    var dispatches = 0
                    val events = mutableListOf<AgentTraceEvent>()
                    AgentOrchestrator(settings = settings(language, mode).apply {
                        inferenceSource = InferenceSource.OFFLINE
                        fastRouterEnabled = true
                    },
                        fastIntent = direct,
                        deterministicSearchEnabled = whatsapp,
                        screenControlAvailable = { probes++; false },
                        observer = ScreenObserver { observations++; error("Must not observe") },
                        customDecider = { calls++; error("Must not infer") },
                        verifiedPerformer = { _, _ -> dispatches++; error("Must not dispatch") }
                    ).run(goal) { events.add(it) }
                    assertEquals(1, probes)
                    assertEquals(0, observations)
                    assertEquals(0, calls)
                    assertEquals(0, dispatches)
                    val failure = events.last() as AgentTraceEvent.Failed
                    assertTrue(failure.message.contains(if (language == "en") "Manage permissions" else "إدارة الأذونات"))
                    assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
                }
            }
        }
    }

    @Test fun oneShotYouTubeRequiresLiveServiceBeforeObservationOrHandoff() {
        for (language in listOf("en", "ar")) {
            var probes = 0
            var observations = 0
            var calls = 0
            var dispatches = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(settings = settings(language).apply {
                inferenceSource = InferenceSource.OFFLINE
                fastRouterEnabled = true
            },
                youtubeSearchIntent = { _, _, _ -> dispatches++; error("Must not dispatch") },
                screenControlAvailable = { probes++; false },
                observer = ScreenObserver { observations++; error("Must not observe") },
                customDecider = { calls++; error("Must not infer") }
            ).run("open YouTube and search for llms and open First video") { events.add(it) }
            assertEquals(1, probes)
            assertEquals(0, observations)
            assertEquals(0, calls)
            assertEquals(0, dispatches)
            val failure = events.last() as AgentTraceEvent.Failed
            assertTrue(failure.message.contains(if (language == "en") "Manage permissions" else "إدارة الأذونات"))
            assertTrue(events.none { it is AgentTraceEvent.Thinking || it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
        }
    }
}
