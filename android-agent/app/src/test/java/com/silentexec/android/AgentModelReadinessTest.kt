package com.silentexec.android

import com.silentexec.android.ui.LocalModelPreparation
import com.silentexec.android.ui.awaitLocalModelPreparation
import com.silentexec.android.ui.awaitAgentModelLoad
import com.silentexec.android.ui.runAgentWhenModelIsReady
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
    fun timeoutDoesNotStartAgentOrLetNextLoadOvertakeNativeWork() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val successorStarted = CountDownLatch(1)
        try {
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                runAgentWhenModelIsReady({
                    val result = awaitLocalModelPreparation(executor, timeoutMs = 1_500) {
                        started.countDown()
                        try {
                            while (true) {
                                try {
                                    check(release.await(10, TimeUnit.SECONDS))
                                    break
                                } catch (_: InterruptedException) {
                                    interrupted.countDown()
                                }
                            }
                            true
                        } finally {
                            finished.countDown()
                        }
                    }
                    assertEquals(LocalModelPreparation.TIMED_OUT, result)
                    result == LocalModelPreparation.READY
                }) { error("A timed-out preparation must not run the Agent") }
            }
            assertTrue("In-flight load", started.await(5, TimeUnit.SECONDS))
            assertFalse(first.await())
            assertFalse("Timeout must not interrupt a running native dispatcher waiter",
                interrupted.await(100, TimeUnit.MILLISECONDS))

            val next = async(start = CoroutineStart.UNDISPATCHED) {
                awaitAgentModelLoad(executor, timeoutMs = 10_000) {
                    successorStarted.countDown()
                    finished.count == 0L
                }
            }
            assertFalse("Next load cannot start while the worker is occupied",
                successorStarted.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue("Next load starts after the first load returns", next.await())
            assertEquals("The previous native waiter was never interrupted", 1L, interrupted.count)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun rejectedWorkerReturnsUnavailable() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        executor.shutdown()
        val result = awaitLocalModelPreparation(executor) { error("A closed worker cannot run") }
        assertEquals(LocalModelPreparation.UNAVAILABLE, result)
    }
}
