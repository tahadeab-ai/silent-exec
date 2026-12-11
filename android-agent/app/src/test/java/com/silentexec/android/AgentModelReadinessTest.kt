package com.silentexec.android

import com.silentexec.android.ui.awaitAgentModelLoad
import com.silentexec.android.ui.runAgentWhenModelIsReady
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelReadinessTest {
    @Test
    fun failedPreparationRunsNoAgent() = runBlocking {
        var enteredAgent = false
        assertFalse(runAgentWhenModelIsReady({ false }) { enteredAgent = true })
        assertFalse(enteredAgent)
    }

    @Test
    fun successfulPreparationRunsAgentOnce() = runBlocking {
        var entered = 0
        assertTrue(runAgentWhenModelIsReady({ true }) { entered++ })
        assertTrue(entered == 1)
    }

    @Test
    fun cancellationDuringModelWaitPreventsAgentRun() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        var enteredAgent = false
        try {
            val job = launch(Dispatchers.Default) {
                runAgentWhenModelIsReady({
                    awaitAgentModelLoad(executor) {
                        loading.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                }) { enteredAgent = true }
            }
            assertTrue("The test must cancel an in-flight preparation", loading.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()
            release.countDown()
            assertFalse(enteredAgent)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun rejectedWorkerReturnsUnavailable() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        executor.shutdown()
        assertFalse(awaitAgentModelLoad(executor) { error("A closed worker cannot run") })
    }
}
