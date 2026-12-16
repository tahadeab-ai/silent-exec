package com.silentexec.android

import com.silentexec.android.core.ModelCatalog
import com.silentexec.android.ui.AgentModelWork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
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
}
