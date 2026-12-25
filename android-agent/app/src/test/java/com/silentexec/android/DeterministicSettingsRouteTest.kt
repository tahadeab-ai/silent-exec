package com.silentexec.android

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.FastIntent
import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.*
import org.junit.Test

class DeterministicSettingsRouteTest {
    @Test fun routeOnlyExactBilingualFreshGoals() {
        for (goal in listOf("Open Settings", "open Android settings.", "افتح الإعدادات", "أفتح إعدادات الهاتف؟")) {
            assertEquals(FastIntent.ANDROID_SETTINGS, FastIntentRouter.select(goal, true, false))
            assertNull(FastIntentRouter.select(goal, false, false))
            assertNull(FastIntentRouter.select(goal, true, true))
        }
        for (goal in listOf("Don't open Settings", "Open Settings and turn on Wi-Fi",
            "لا تفتح الإعدادات", "افتح الإعدادات ثم ابحث", "Open WhatsApp and search for Ahmad", "افتح واتساب وابحث عن أحمد", "لا تفتح واتساب", "Open WhatsApp Business", "Open app settings")) {
            assertNull(FastIntentRouter.select(goal, true, false))
        }
    }

    @Test fun whatsappLaunchOnlyUsesExactPackageWithoutInference() {
        for (goal in listOf("Open WhatsApp", "Launch WhatsApp.", "افتح واتساب", "شغل الواتس اب؟")) {
            assertEquals(FastIntent.WHATSAPP, FastIntentRouter.select(goal, true, false))
            assertNull(FastIntentRouter.select(goal, false, false))
            assertNull(FastIntentRouter.select(goal, true, true))
            var foreground = "fixture"
            var actions = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
                observer = ScreenObserver { ScreenObservation(foreground, emptyList()) },
                verifiedPerformer = { cmd, _ ->
                    assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                    assertEquals("com.whatsapp", cmd.target)
                    assertNull(cmd.args)
                    actions++
                    foreground = "com.whatsapp"
                    ActionExecutionResult.Success("verified", verified = true)
                },
                customDecider = { error("Direct launch must not invoke inference") },
                fastIntent = FastIntent.WHATSAPP,
                settleDelayMs = 0L
            ).run(goal) { events.add(it) }
            assertEquals(1, actions)
            assertEquals(AgentCompletionSource.APP_VISIBLE, (events.last() as AgentTraceEvent.Finished).source)
            assertTrue(events.none { it is AgentTraceEvent.Thinking })
        }
    }

    @Test fun youtubeLaunchOnlyDoesNotLoadModelOrFuzzyMatchPackage() {
        for (goal in listOf("Open YouTube", "Launch Youtube.", "افتح يوتيوب", "أفتح اليوتيوب؟", "شغل اليوتيوب")) {
            assertEquals(FastIntent.YOUTUBE, FastIntentRouter.select(goal, true, false))
            assertNull(FastIntentRouter.select(goal, false, false))
            assertNull(FastIntentRouter.select(goal, true, true))
            var foreground = "fixture"
            var actions = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
                observer = ScreenObserver { ScreenObservation(foreground, emptyList()) },
                verifiedPerformer = { cmd, _ ->
                    assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                    assertEquals("com.google.android.youtube", cmd.target)
                    assertNull(cmd.args)
                    actions++
                    foreground = "com.google.android.youtube"
                    ActionExecutionResult.Success("verified", verified = true)
                },
                customDecider = { error("YouTube exact launch must not invoke inference") },
                fastIntent = FastIntent.YOUTUBE,
                settleDelayMs = 0L
            ).run(goal) { events.add(it) }
            assertEquals(1, actions)
            assertEquals(AgentCompletionSource.APP_VISIBLE, (events.last() as AgentTraceEvent.Finished).source)
            assertTrue(events.none { it is AgentTraceEvent.Thinking })
        }
        for (goal in listOf("Don't open YouTube", "Open YouTube and search for cats",
            "افتح اليوتيوب وابحث عن أحمد", "لا تفتح يوتيوب", "Open YouTube Music", "Open YouTube settings")) {
            assertNull(FastIntentRouter.select(goal, true, false))
        }
        assertTrue(FastIntentRouter.requiresExactPackage("com.google.android.youtube"))
        assertTrue(FastIntentRouter.requiresExactPackage("com.android.settings"))
        assertTrue(FastIntentRouter.requiresExactPackage("com.whatsapp"))
        assertFalse(FastIntentRouter.requiresExactPackage("youtube"))
    }

    @Test fun whatsappAlreadyVisibleStillHonorsSensitiveScreenGuard() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver { ScreenObservation("com.whatsapp", listOf("Confirm payment")) },
            verifiedPerformer = { _, _ -> error("Sensitive screen must not dispatch") },
            customDecider = { error("Unexpected planner") },
            fastIntent = FastIntent.WHATSAPP
        ).run("Open WhatsApp") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Failed)
    }

    @Test fun mismatchedRouteFailsBeforeObservation() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings(),
            observer = ScreenObserver { error("Mismatched intent must not observe") },
            verifiedPerformer = { _, _ -> error("Unexpected dispatch") },
            customDecider = { error("Unexpected planner") },
            fastIntent = FastIntent.ANDROID_SETTINGS
        ).run("Open Settings and enable Wi-Fi") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Failed)
    }

    @Test fun zeroPlannerCallsAndVerifiedForeground() {
        var foreground = "fixture"
        var actions = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver { ScreenObservation(foreground, emptyList()) },
            verifiedPerformer = { cmd, _ ->
                assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                assertEquals("com.android.settings", cmd.target)
                actions++
                foreground = "com.android.settings"
                ActionExecutionResult.Success("verified", verified = true)
            },
            customDecider = { error("Fast path must not call the planner") },
            fastIntent = FastIntent.ANDROID_SETTINGS,
            settleDelayMs = 0L
        ).run("افتح الإعدادات") { events.add(it) }
        assertEquals(1, actions)
        assertEquals(AgentCompletionSource.APP_VISIBLE, (events.last() as AgentTraceEvent.Finished).source)
        assertTrue(events.none { it is AgentTraceEvent.Thinking })
    }

    @Test fun postconditionUsesIdentityOnlyAfterVerifiedDispatch() {
        var launched = false
        var proofCalls = 0
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver {
                // The guarded action observer cannot inspect the destination.
                ScreenObservation(if (launched) "" else "fixture", emptyList())
            },
            verifiedPerformer = { _, _ ->
                launched = true
                ActionExecutionResult.Success("verified", verified = true)
            },
            customDecider = { error("Unexpected planner") },
            fastIntent = FastIntent.ANDROID_SETTINGS,
            fastLaunchForeground = {
                assertTrue(launched)
                proofCalls++
                if (proofCalls == 1) "" else "com.android.settings"
            }
        ).run("Open Settings") { events.add(it) }
        assertEquals(2, proofCalls)
        assertEquals(AgentCompletionSource.APP_VISIBLE, (events.last() as AgentTraceEvent.Finished).source)
    }

    @Test fun terminalProofCannotAuthorizeDispatchOrReplaceFailedExecutor() {
        for (initialForeground in listOf("", "fixture")) {
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
                observer = ScreenObserver { ScreenObservation(initialForeground, emptyList()) },
                verifiedPerformer = { _, _ ->
                    assertEquals("fixture", initialForeground)
                    ActionExecutionResult.Success("not verified", verified = false)
                },
                customDecider = { error("Unexpected planner") },
                fastIntent = FastIntent.ANDROID_SETTINGS,
                fastLaunchForeground = { error("Proof must not run before a verified action") }
            ).run("Open Settings") { events.add(it) }
            assertTrue(events.last() is AgentTraceEvent.Failed)
        }
    }

    @Test fun previewNeverClaimsForegroundEvenIfAlreadyVisible() {
        val events = mutableListOf<AgentTraceEvent>()
        var actions = 0
        AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.DRY_RUN },
            observer = ScreenObserver { ScreenObservation("com.android.settings", emptyList()) },
            verifiedPerformer = { _, mode ->
                assertEquals(ExecutionMode.DRY_RUN, mode)
                actions++
                ActionExecutionResult.Success("DRY_RUN simulated", verified = true)
            },
            customDecider = { error("Unexpected planner") },
            fastIntent = FastIntent.ANDROID_SETTINGS,
            fastLaunchForeground = { error("Preview must not claim real foreground") }
        ).run("Open Settings") { events.add(it) }
        assertEquals(1, actions)
        assertEquals(AgentCompletionSource.LAUNCH_PREVIEW, (events.last() as AgentTraceEvent.Finished).source)
    }

    @Test fun noDispatchWhenAlreadyVisibleOrNoObservationOrSensitiveScreen() {
        for ((pkg, elements) in listOf("com.android.settings" to emptyList<String>(),
            "" to emptyList(), "fixture" to listOf("Confirm payment"))) {
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
                observer = ScreenObserver { ScreenObservation(pkg, elements) },
                verifiedPerformer = { _, _ -> error("Unexpected dispatch") },
                customDecider = { error("Unexpected planner") },
                fastIntent = FastIntent.ANDROID_SETTINGS
            ).run("Open Settings") { events.add(it) }
            if (pkg == "com.android.settings") {
                assertEquals(0, (events.last() as AgentTraceEvent.Finished).stepsTaken)
            } else assertTrue(events.last() is AgentTraceEvent.Failed)
        }
    }

    @Test fun failedVerificationDoesNotReplanOrRetry() {
        for (verified in listOf(true, false)) {
            var actions = 0
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
                observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
                verifiedPerformer = { _, _ ->
                    actions++
                    ActionExecutionResult.Success("fixture stayed unchanged", verified = verified)
                },
                customDecider = { error("Unexpected planner fallback") },
                fastIntent = FastIntent.ANDROID_SETTINGS
            ).run("Open Settings") { events.add(it) }
            assertEquals(1, actions)
            assertTrue(events.last() is AgentTraceEvent.Failed)
        }
    }

    @Test fun cancelAfterDispatchPreventsCompletion() {
        val events = mutableListOf<AgentTraceEvent>()
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE },
            observer = ScreenObserver { ScreenObservation("fixture", emptyList()) },
            verifiedPerformer = { _, _ ->
                agent.cancel()
                ActionExecutionResult.Success("dispatched", verified = true)
            },
            customDecider = { error("Unexpected planner") },
            fastIntent = FastIntent.ANDROID_SETTINGS
        )
        agent.run("Open Settings") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Cancelled)
    }

    @Test fun modelFreeCheckpointCannotFallThroughToRemoteOrOrdinaryPlanner() {
        val goal = "افتح الإعدادات"
        val checkpoint = PersistedTaskState(goal, AgentWorkingMemory(goal = goal, maxSteps = 3), modelFree = true)
        try {
            for (source in listOf(InferenceSource.OFFLINE, InferenceSource.OPENAI_COMPAT)) {
                for (route in listOf(null, FastIntent.ANDROID_SETTINGS)) {
                    // A legitimate Resume must own the currently stored
                    // checkpoint. An unregistered object is not authority.
                    assertTrue(TaskStateStore.save(null, checkpoint))
                    val events = mutableListOf<AgentTraceEvent>()
                    var observations = 0
                    var proofs = 0
                    AgentOrchestrator(
                        settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE; inferenceSource = source },
                        observer = ScreenObserver { observations++; ScreenObservation("com.android.settings", emptyList()) },
                        verifiedPerformer = { _, _ -> error("Already-visible Settings must not dispatch") },
                        customDecider = { error("Model-free resume must never call a model") },
                        resumedCheckpoint = checkpoint,
                        fastIntent = route,
                        fastLaunchForeground = { proofs++; "com.android.settings" }
                    ).run(goal) { events.add(it) }
                    assertTrue(events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Thinking })
                    if (source == InferenceSource.OFFLINE && route != null) {
                        assertEquals(0, (events.last() as AgentTraceEvent.Finished).stepsTaken)
                        assertTrue(observations > 0)
                        assertTrue(proofs > 0)
                        assertNull(TaskStateStore.load(null))
                    } else {
                        assertTrue(events.last() is AgentTraceEvent.Failed)
                        assertEquals(0, observations)
                        assertEquals(0, proofs)
                        assertEquals(checkpoint, TaskStateStore.load(null))
                    }
                }
            }
            TaskStateStore.clear(null)
            val unregistered = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE; inferenceSource = InferenceSource.OFFLINE },
                observer = ScreenObserver { error("Unregistered checkpoint must not observe") },
                verifiedPerformer = { _, _ -> error("Unregistered checkpoint must not dispatch") },
                customDecider = { error("Unregistered checkpoint must not call a model") },
                resumedCheckpoint = checkpoint,
                fastIntent = FastIntent.ANDROID_SETTINGS,
                fastLaunchForeground = { error("Unregistered checkpoint must not claim proof") }
            ).run(goal) { unregistered.add(it) }
            assertTrue(unregistered.last() is AgentTraceEvent.Failed)
            assertTrue(unregistered.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Thinking })
            assertNull(TaskStateStore.load(null))
        } finally { TaskStateStore.clear(null) }
    }
}
