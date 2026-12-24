package com.silentexec.android.nlp

import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TerminalRuntimeClosureTest {
    @Test fun allResourcesAreAttemptedAndFailureIsCached() {
        val closure = TerminalRuntimeClosure()
        val calls = mutableListOf<String>()
        val badEngine = IllegalStateException("fixture engine close failure")
        val badDispatcher = IllegalStateException("fixture dispatcher close failure")
        val outcome = closure.close(
            { assertTrue(closure.started); calls += "conversation" },
            { calls += "engine"; throw badEngine },
            { calls += "dispatcher"; throw badDispatcher }
        )
        assertSame(badEngine, outcome.exceptionOrNull())
        assertEquals(listOf(badDispatcher), badEngine.suppressed.toList())
        assertEquals(listOf("conversation", "engine", "dispatcher"), calls)
        val second = closure.close({ fail("Runtime resources closed twice") })
        assertSame(badEngine, second.exceptionOrNull())
    }

    @Test fun successfulFinalClosureIsIdempotentAndTerminatesExecutor() {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val closure = TerminalRuntimeClosure()
        try {
            assertEquals(42, executor.submit<Int> { 42 }.get(5, TimeUnit.SECONDS).toInt())
            val first = closure.close({ closeRuntimeDispatcherAfterDrain(dispatcher, executor) })
            assertTrue(first.isSuccess)
            assertTrue(executor.isTerminated)
            assertTrue(closure.started)
            assertTrue(closure.close({ fail("Duplicate executor close") }).isSuccess)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun uninitializedRuntimeInstancesCannotLoadAfterFinalClose() {
        // These are JVM objects with no loaded native model. Real model
        // retirement requires the process-owner Android integration fixture.
        val gguf = OnDeviceLlamaEngine()
        val liteRt = LiteRtLmRuntime()
        // Releasing an idle backend repeatedly is harmless, unlike final retirement.
        repeat(2) {
            gguf.releaseForBackendSwitch().getOrThrow()
            liteRt.releaseForBackendSwitch().getOrThrow()
        }
        gguf.closeAfterOwnerDrain().getOrThrow()
        liteRt.closeAfterOwnerDrain().getOrThrow()
        assertTrue(gguf.releaseForBackendSwitch().isFailure)
        assertTrue(liteRt.releaseForBackendSwitch().isFailure)
        assertFalse(gguf.isLoaded())
        assertFalse(liteRt.isLoaded())
        assertTrue(gguf.loadModelOnCurrentWorker(File("retired-fixture.gguf")).isFailure)
        assertTrue(gguf.reloadContextConfig(4096, KvCacheQuant.Q8_0).isFailure)
        assertTrue(liteRt.loadModel(File("retired-fixture.litertlm"), 1, 4096).isFailure)
        gguf.closeAfterOwnerDrain().getOrThrow()
        liteRt.closeAfterOwnerDrain().getOrThrow()
    }
}
