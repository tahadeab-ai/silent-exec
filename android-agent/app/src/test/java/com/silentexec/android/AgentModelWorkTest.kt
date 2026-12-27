package com.silentexec.android

import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.ui.AgentModelWork
import com.silentexec.android.ui.AgentPhaseRetirement
import com.silentexec.android.ui.LocalModelPreparation
import com.silentexec.android.ui.awaitTrackedLocalModelPreparation
import com.silentexec.android.ui.awaitTrackedDiagnosticModelLoad
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.screens.submitAgentComposerDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelWorkTest {

    @Test
    fun phaseMarkerSurvivesTimedOutPreparationUntilActualWorkerDrains() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = AtomicInteger()
        val marker = AgentPhaseRetirement { retired.incrementAndGet() }
        try {
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                marker.beginPreparation()
                try {
                    awaitTrackedLocalModelPreparation(executor, work, timeoutMs = 1000,
                        onPreparationDrained = marker::preparationDrained) {
                        entered.countDown()
                        release.await()
                        true
                    }
                } finally {
                    marker.outerFinished()
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(LocalModelPreparation.TIMED_OUT, request.await())
            assertEquals("UI deadline is not actual native retirement", 0, retired.get())
            assertTrue(work.hasOutstandingWork())
            release.countDown()
            executor.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(1, retired.get())
            assertFalse(work.hasOutstandingWork())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun phaseMarkerSurvivesStoppedPreparationUntilActualWorkerDrains() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = AtomicInteger()
        val marker = AgentPhaseRetirement { retired.incrementAndGet() }
        try {
            val request = launch(start = CoroutineStart.UNDISPATCHED) {
                marker.beginPreparation()
                try {
                    awaitTrackedLocalModelPreparation(executor, work, timeoutMs = 10_000,
                        onPreparationDrained = marker::preparationDrained) {
                        entered.countDown()
                        release.await()
                        true
                    }
                } finally {
                    marker.outerFinished()
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            withTimeout(3000) { request.cancelAndJoin() }
            assertEquals("Stop remains prompt without clearing an in-flight native marker", 0, retired.get())
            assertTrue(work.hasOutstandingWork())
            release.countDown()
            executor.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(1, retired.get())
            assertFalse(work.hasOutstandingWork())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun drainedPreparationDoesNotRetireMarkerBeforeOuterAgentEnds() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val retired = AtomicInteger()
        val marker = AgentPhaseRetirement { retired.incrementAndGet() }
        try {
            marker.beginPreparation()
            assertEquals(LocalModelPreparation.READY, awaitTrackedLocalModelPreparation(executor, work,
                timeoutMs = 2000, onPreparationDrained = marker::preparationDrained) { true })
            assertEquals(0, retired.get())
            marker.outerFinished()
            marker.outerFinished()
            assertEquals(1, retired.get())
            assertFalse(work.hasOutstandingWork())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun queuedCancelledPreparationReleasesMarkerWhenOuterEnds() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val retired = AtomicInteger()
        val marker = AgentPhaseRetirement { retired.incrementAndGet() }
        try {
            executor.submit { entered.countDown(); release.await() }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            marker.beginPreparation()
            try {
                assertEquals(LocalModelPreparation.TIMED_OUT, awaitTrackedLocalModelPreparation(executor, work,
                    timeoutMs = 100, onPreparationDrained = marker::preparationDrained) {
                    calls.incrementAndGet(); true
                })
            } finally {
                marker.outerFinished()
            }
            assertEquals(1, retired.get())
            assertFalse(work.hasOutstandingWork())
            release.countDown()
            executor.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals(0, calls.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
    @Test
    fun araReasonWaitsForCancelledAgentContextCleanup() = runBlocking {
        val work = AgentModelWork()
        val ara = ModelCatalog.ARA_REASON_FILENAME
        assertTrue(work.blocksAraReasonSelection(ara, agentRunning = true))
        assertFalse(work.blocksAraReasonSelection("other.gguf", agentRunning = true))

        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val agent = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanupStarted.complete(Unit)
                    releaseCleanup.await()
                }
            }
        }
        work.track(agent)
        try {
            assertTrue(work.blocksAraReasonSelection(ara, agentRunning = false))
            agent.cancel()
            withTimeout(2_000L) { cleanupStarted.await() }
            assertTrue(work.blocksAraReasonSelection(ara, agentRunning = false))
            assertFalse(work.blocksAraReasonSelection("other.gguf", agentRunning = false))
        } finally {
            releaseCleanup.complete(Unit)
        }
        agent.join()
        assertFalse(work.blocksAraReasonSelection(ara, agentRunning = false))
    }

    @Test
    fun agentAdmissionWaitsUntilCancelledWorkerActuallyExits() = runBlocking {
        val work = AgentModelWork()
        val enteredAction = CompletableDeferred<Unit>()
        val releaseAction = CompletableDeferred<Unit>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                enteredAction.complete(Unit)
                releaseAction.await()
            }
        }
        work.track(worker)
        try {
            withTimeout(2_000L) { enteredAction.await() }
            assertTrue(work.hasOutstandingWork())
            worker.cancel()
            assertFalse(worker.isActive)
            assertFalse(worker.isCompleted)
            assertTrue("Resume must wait while the stopped worker still owns the action",
                work.hasOutstandingWork())
        } finally {
            releaseAction.complete(Unit)
        }
        worker.join()
        assertFalse(work.hasOutstandingWork())
    }
    @Test
    fun diagnosticWaitsForAgentAndRetainsNativeLeaseAfterTimeout() = runBlocking {
        val work = AgentModelWork()
        assertTrue(work.blocksDiagnostic(agentRunning = true))
        assertFalse(work.blocksDiagnostic(agentRunning = false))
        val agent = CompletableDeferred<Unit>()
        work.track(agent)
        assertTrue(work.blocksDiagnostic(agentRunning = false))
        agent.complete(Unit)
        assertFalse(work.blocksDiagnostic(agentRunning = false))

        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val diagnostic = async(start = CoroutineStart.UNDISPATCHED) {
                awaitTrackedDiagnosticModelLoad(executor, work, timeoutMs = 1000) {
                    entered.countDown()
                    // Simulate synchronous native load that ignores interruption.
                    while (release.count > 0) {
                        try { release.await() } catch (_: InterruptedException) { }
                    }
                    true
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(work.blocksDiagnostic(agentRunning = false))
            assertFalse(diagnostic.await())
            assertTrue("Do not admit Agent or another diagnostic while native load drains",
                work.hasOutstandingWork())
            release.countDown()
            withTimeout(3000) {
                while (work.hasOutstandingWork()) delay(10)
            }
            assertFalse(work.blocksDiagnostic(agentRunning = false))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun nativeLinkageErrorCompletesPreparationAndReleasesLease() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = awaitTrackedLocalModelPreparation(executor, work, timeoutMs = 2000) {
                throw UnsatisfiedLinkError("synthetic failed native load")
            }
            assertEquals(LocalModelPreparation.UNAVAILABLE, result)
            assertFalse(work.hasOutstandingWork())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun timedOutQueuedDiagnosticReleasesLeaseAndCannotLoadLater() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loads = AtomicInteger()
        try {
            executor.submit {
                entered.countDown()
                release.await()
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertFalse(awaitTrackedDiagnosticModelLoad(executor, work, timeoutMs = 100) {
                loads.incrementAndGet()
                true
            })
            assertFalse(work.hasOutstandingWork())
            release.countDown()
            executor.submit { }.get(3, TimeUnit.SECONDS)
            assertEquals(0, loads.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun rejectedAgentSubmissionKeepsDraftAndAcceptedSubmissionClearsIt() {
        val state = ChatUiState().apply { composerText = "  Inspect synthetic fixture  " }
        val goals = mutableListOf<String>()
        submitAgentComposerDraft(state) { goal ->
            goals.add(goal)
            false
        }
        assertEquals("  Inspect synthetic fixture  ", state.composerText)
        submitAgentComposerDraft(state) { goal ->
            goals.add(goal)
            true
        }
        assertEquals(listOf("Inspect synthetic fixture", "Inspect synthetic fixture"), goals)
        assertEquals("", state.composerText)
    }

    @Test
    fun runtimeMutationAndAgentAdmissionWaitForSettingAndChatOwners() {
        val agent = AgentModelWork()
        val chat = AgentModelWork()
        fun blocked(running: Boolean = false, streaming: Boolean = false) =
            agent.blocksRuntimeMutation(running, streaming, chat)
        assertFalse(blocked())
        assertTrue(blocked(running = true))
        assertTrue(blocked(streaming = true))
        val settingLease = CompletableDeferred<Unit>()
        agent.track(settingLease)
        assertTrue(blocked())
        settingLease.complete(Unit)
        assertFalse(blocked())
        val oldChatLease = CompletableDeferred<Unit>()
        val newerChatLease = CompletableDeferred<Unit>()
        chat.track(oldChatLease)
        chat.track(newerChatLease)
        newerChatLease.complete(Unit)
        assertTrue("Do not admit Agent until the previous Chat worker drains", blocked())
        oldChatLease.complete(Unit)
        assertFalse(blocked())
    }

    @Test
    fun timedOutLocalChatPreparationStillBlocksRuntimeMutationUntilNativeReturns() = runBlocking {
        val agent = AgentModelWork()
        val chat = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                awaitTrackedLocalModelPreparation(executor, chat, timeoutMs = 1000) {
                    entered.countDown()
                    while (release.count > 0) {
                        try { release.await() } catch (_: InterruptedException) { }
                    }
                    true
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(LocalModelPreparation.TIMED_OUT, request.await())
            assertTrue(agent.blocksRuntimeMutation(false, false, chat))
            release.countDown()
            withTimeout(3000) { while (chat.hasOutstandingWork()) delay(10) }
            assertFalse(agent.blocksRuntimeMutation(false, false, chat))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }


    @Test
    fun timedOutPreparationNeverInterruptsRunningNativeDispatcherWaiter() = runBlocking {
        val work = AgentModelWork()
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                awaitTrackedLocalModelPreparation(executor, work, timeoutMs = 1000) {
                    entered.countDown()
                    try {
                        // A native dispatcher waiter can return prematurely
                        // when interrupted, even if its native call is alive.
                        release.await()
                    } catch (_: InterruptedException) {
                        interrupted.set(true)
                    }
                    true
                }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(LocalModelPreparation.TIMED_OUT, request.await())
            assertFalse(interrupted.get())
            assertTrue(work.hasOutstandingWork())
            release.countDown()
            executor.submit {}.get(3, TimeUnit.SECONDS)
            assertFalse(interrupted.get())
            assertFalse(work.hasOutstandingWork())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

}
