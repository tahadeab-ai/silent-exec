package com.silentexec.android

import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.ui.AgentModelWork
import com.silentexec.android.ui.ChatUiState
import com.silentexec.android.ui.screens.submitAgentComposerDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelWorkTest {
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

}
