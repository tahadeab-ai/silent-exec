package com.silentexec.android.exec

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.explicitAppLaunchReviewCheckpoint
import com.silentexec.android.core.EXPLICIT_APP_LAUNCH_REVIEW_GOAL
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.nlp.InferenceEngine
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ExplicitLaunchCoreAdmissionTest {
    private val host = "com.silentexec.android.debug"
    private val identity = LocalLauncherIdentity("com.example.notes", "com.example.notes.MainActivity")

    @Test fun explicitGoalPolicyRejectsKnownRoutesMalformedOrDifferentPackage() {
        assertTrue(explicitLaunchGoalEligible("open Notes", identity, host))
        assertTrue(explicitLaunchGoalEligible("افتح com.example.notes", identity, host))
        for (goal in listOf(
            "open WhatsApp", "open YouTube", "open settings",
            "open WhatsApp and search for Alex", "open YouTube and search for music",
            "open Notes and search", "open com.example.other", "open com.example-notes"
        )) assertFalse(explicitLaunchGoalEligible(goal, identity, host))
        assertFalse(explicitLaunchGoalEligible("open Notes", LocalLauncherIdentity(host, "$host.MainActivity"), host))
    }

    @Test fun allOutcomesRetireOnlyVerifiedAcceptedOrProvenCleanPreClaim() {
        for (admitted in listOf(false, true)) for (cancelled in listOf(false, true))
            for (outcome in ExplicitAppLaunchDispatch.Outcome.entries) for (retireSucceeds in listOf(false, true)) {
                var retires = 0
                val result = settleExplicitLaunchCheckpoint(admitted, cancelled, outcome) {
                    retires++
                    retireSucceeds
                }
                val clean = !admitted && outcome in setOf(ExplicitAppLaunchDispatch.Outcome.NOT_ELIGIBLE,
                    ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
                    ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH)
                val verified = admitted && !cancelled && outcome == ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE
                assertEquals(if (clean || verified) 1 else 0, retires)
                assertEquals(if (!clean && !verified) ExplicitLaunchCheckpointSettlement.REVIEW_ONLY
                    else if (retireSucceeds) ExplicitLaunchCheckpointSettlement.RETIRED
                    else ExplicitLaunchCheckpointSettlement.CLEANUP_UNCERTAIN, result)
            }
    }

    @Test fun verifiedRetirementWinsStopBeforeQueuedFinishIsConsumed() {
        val lock = Any()
        val fence = ExplicitLaunchTerminalFence(lock)
        val exact = AgentTraceEvent.Finished("Selected app is visible.", 1, AgentCompletionSource.APP_VISIBLE)
        val committedBeforePublication = CountDownLatch(1)
        val allowPublication = CountDownLatch(1)
        var cancelled = false
        var pending = true
        val worker = FutureTask<AgentTraceEvent.Finished?> {
            val event = synchronized(lock) {
                val settlement = settleExplicitLaunchCheckpoint(true, cancelled, ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) {
                    assertTrue(pending)
                    pending = false
                    true
                }
                assertEquals(ExplicitLaunchCheckpointSettlement.RETIRED, settlement)
                fence.recordVerifiedUnderLock(true, cancelled, ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE, settlement, exact)
            }
            // Model the real worker's gap between durable settlement and
            // the queued UI callback, without sleeps or invented Android UI.
            committedBeforePublication.countDown()
            check(allowPublication.await(5, TimeUnit.SECONDS))
            event
        }
        Thread(worker, "explicit-terminal-fixture").apply { isDaemon = true; start() }
        try {
            assertTrue(committedBeforePublication.await(5, TimeUnit.SECONDS))
            val stopResult = synchronized(lock) {
                assertFalse(pending)
                fence.readUnderLock().also { if (it == null) cancelled = true }
            }
            assertSame(exact, stopResult)
            assertFalse(cancelled)
        } finally {
            allowPublication.countDown()
        }
        assertSame(exact, worker.get(5, TimeUnit.SECONDS))
    }

    @Test fun stopWinningBeforeSettlementKeepsReviewOnlyCheckpointAndNeverCommitsSuccess() {
        val lock = Any()
        val fence = ExplicitLaunchTerminalFence(lock)
        val finish = AgentTraceEvent.Finished("Selected app is visible.", 1, AgentCompletionSource.APP_VISIBLE)
        var cancelled = false
        var pending = true
        synchronized(lock) {
            assertNull(fence.readUnderLock())
            cancelled = true
        }
        synchronized(lock) {
            val settlement = settleExplicitLaunchCheckpoint(true, cancelled, ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE) {
                pending = false
                true
            }
            assertEquals(ExplicitLaunchCheckpointSettlement.REVIEW_ONLY, settlement)
            assertNull(fence.recordVerifiedUnderLock(true, cancelled, ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE, settlement, finish))
            assertNull(fence.readUnderLock())
            assertTrue(pending)
        }
    }

    @Test fun terminalFenceCommitsOnlyAcknowledgedVerifiedAcceptedUncancelledOutcome() {
        val event = AgentTraceEvent.Finished("Selected app is visible.", 1, AgentCompletionSource.APP_VISIBLE)
        for (admitted in listOf(false, true)) for (cancelled in listOf(false, true))
            for (outcome in ExplicitAppLaunchDispatch.Outcome.entries) for (retired in listOf(false, true)) {
                val lock = Any()
                val fence = ExplicitLaunchTerminalFence(lock)
                synchronized(lock) {
                    val settlement = settleExplicitLaunchCheckpoint(admitted, cancelled, outcome) { retired }
                    val expected = admitted && !cancelled && retired &&
                        outcome == ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE
                    val result = fence.recordVerifiedUnderLock(admitted, cancelled, outcome, settlement, event)
                    if (expected) {
                        assertSame(event, result)
                        assertSame(event, fence.readUnderLock())
                    } else {
                        assertNull(result)
                        assertNull(fence.readUnderLock())
                    }
                }
            }
    }

    @Test fun genericMarkThenCancelRetainsExistingCancellationAndInferenceFence() {
        class FakeInference : InferenceEngine {
            var cancels = 0
            override val engineName = "fixture"
            override fun isLoaded() = false
            override fun setModelFile(modelFile: File?, threads: Int) = error("No model change")
            override fun loadModelAsync(modelFile: File, threads: Int, onComplete: (Result<Unit>) -> Unit) =
                error("No model load")
            override fun inferActionCommand(userQuery: String, grammarText: String, maxTokens: Int): Result<ActionCommand> =
                error("No inference")
            override fun cancel() { cancels++ }
            override fun unload() = error("No unload")
        }
        for (readCommitted in listOf(false, true)) {
            val inference = FakeInference()
            val events = mutableListOf<AgentTraceEvent>()
            val engine = AgentOrchestrator(settings = AppSettings(), inferenceEngine = inference,
                observer = ScreenObserver { error("No observation after Stop") },
                customDecider = { error("No model planning after Stop") })
            if (readCommitted) {
                assertNull(engine.markCancelledOrReadCommittedExplicitFinish())
                assertEquals(0, inference.cancels)
                engine.run("Inspect synthetic fixture") { events.add(it) }
                assertTrue(events.isEmpty())
            }
            engine.cancel()
            assertEquals(1, inference.cancels)
            engine.run("Inspect synthetic fixture") { events.add(it) }
            assertTrue(events.isEmpty())
        }
    }

    @Test fun noContextOrReviewOnlyResumeCannotEnterModelOrAnyDriver() {
        var touches = 0
        val driver = object : ExplicitAppLaunchDispatch.Driver {
            override fun stillEligible(identity: LocalLauncherIdentity): Boolean { touches++; return true }
            override fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean): Boolean { touches++; return true }
            override fun observeForeground(): String? { touches++; return null }
        }
        val events = mutableListOf<AgentTraceEvent>()
        val binding = ConfirmedExplicitAppLaunch("open Notes", identity, driver,
            strictHostObservation = { touches++; ScreenObservation(host, emptyList(), "$host|1") },
            consentCurrent = { true })
        val settings = AppSettings().apply {
            language = "en"; inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.INTERACTIVE; fastRouterEnabled = true
        }
        AgentOrchestrator(settings = settings, explicitAppLaunch = binding,
            customDecider = { error("No inference") }).run("open Notes") { events.add(it) }
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertEquals(0, touches)
        events.clear()
        AgentOrchestrator(settings = settings, resumedCheckpoint = explicitAppLaunchReviewCheckpoint(),
            fastIntent = FastIntent.ANDROID_SETTINGS, customDecider = { error("No inference") },
            observer = ScreenObserver { touches++; ScreenObservation(host, emptyList()) },
            verifiedPerformer = { _, _ -> error("No dispatch") }
        ).run("open settings") { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("review-only"))
        assertTrue(events.none { it is AgentTraceEvent.Started })
        assertEquals(0, touches)
        events.clear()
        AgentOrchestrator(settings = settings, customDecider = { error("No sentinel inference") },
            observer = ScreenObserver { touches++; ScreenObservation(host, emptyList()) })
            .run(EXPLICIT_APP_LAUNCH_REVIEW_GOAL) { events.add(it) }
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("review-only"))
        assertTrue(events.none { it is AgentTraceEvent.Started })
        assertEquals(0, touches)
    }
}
