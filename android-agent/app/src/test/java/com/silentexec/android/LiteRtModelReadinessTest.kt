package com.silentexec.android

import com.silentexec.android.nlp.GgufFileStamp
import com.silentexec.android.nlp.awaitLiteRtWorker
import com.silentexec.android.nlp.awaitLiteRtStream
import kotlinx.coroutines.CompletableDeferred
import com.silentexec.android.nlp.ensureSelectedLiteRtModel
import com.silentexec.android.nlp.liteRtModelStamp
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Synthetic identity/readiness tests only; no native LiteRT engine is initialized. */
class LiteRtModelReadinessTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun selectedFileMustBeTheLoadedIdentityBeforeAndAfterLoad() {
        val a = files.newFile("a.litertlm").apply { writeText("synthetic A") }
        val b = files.newFile("b.litertlm").apply { writeText("synthetic B") }
        val aStamp = requireNotNull(liteRtModelStamp(a))
        val bStamp = requireNotNull(liteRtModelStamp(b))
        assertNotEquals(aStamp, bStamp)
        var loaded: GgufFileStamp? = aStamp
        var loads = 0
        fun prepare(file: File, replacement: (GgufFileStamp) -> Boolean): Boolean =
            ensureSelectedLiteRtModel(file, { loaded }) {
                loads++
                replacement(it)
            }

        val canonicalAlias = File(a.parentFile, "./a.litertlm")
        assertTrue(prepare(canonicalAlias) { error("Warm exact model must not reload") })
        assertEquals(0, loads)

        // A loader's success flag alone does not establish that B was loaded.
        assertFalse(prepare(b) { true })
        assertEquals(1, loads)
        assertEquals(aStamp, loaded)

        // Native rejection (simulated) must not be reported as selected B ready.
        assertFalse(prepare(b) { false })
        assertEquals(aStamp, loaded)
        assertEquals(2, loads)

        assertTrue(prepare(b) { stamp -> loaded = stamp; true })
        assertEquals(bStamp, loaded)
        assertEquals(3, loads)
        assertTrue(prepare(b) { error("Matching B must now reuse") })
        assertEquals(3, loads)

        // Replace the same path with different bytes while a load is pending.
        b.appendText(" changed")
        assertFalse(prepare(b) { requested ->
            loaded = requested
            b.appendText(" during load")
            true
        })
        assertEquals(4, loads)
    }

    @Test fun missingEmptyDirectoryAndWrongExtensionDoNotInvokeLoader() {
        val a = files.newFile("working.task").apply { writeText("synthetic working") }
        val loaded = requireNotNull(liteRtModelStamp(a))
        val invalid = listOf(
            File(files.root, "missing.litertlm"),
            files.newFile("empty.litertlm"),
            files.newFolder("directory.litertlm"),
            files.newFile("wrong.gguf").apply { writeText("synthetic non-LiteRT") }
        )
        for (file in invalid) {
            assertNull(liteRtModelStamp(file))
            assertFalse(ensureSelectedLiteRtModel(file, { loaded }) { error("Do not disturb old model") })
        }
        assertTrue(ensureSelectedLiteRtModel(a, { loaded }) { error("Old model must remain reusable") })
    }

    @Test fun interruptionDoesNotReleaseOwnershipWhileDedicatedWorkerStillRuns() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val operationFinished = AtomicBoolean(false)
        val returnedAfterOperation = AtomicBoolean(false)
        val interruptRestored = AtomicBoolean(false)
        val waiter = Thread {
            try {
                awaitLiteRtWorker(executor) {
                    entered.countDown()
                    release.await()
                    operationFinished.set(true)
                }
                returnedAfterOperation.set(operationFinished.get())
                interruptRestored.set(Thread.currentThread().isInterrupted)
            } finally {
                finished.countDown()
            }
        }
        try {
            waiter.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            waiter.interrupt()
            assertFalse("Interrupted outer waiter cannot report completion ahead of native work",
                finished.await(100, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            assertTrue(returnedAfterOperation.get())
            assertTrue(interruptRestored.get())
        } finally {
            release.countDown()
            waiter.join(3000)
            executor.shutdownNow()
        }
    }


    @Test fun suspendingStreamRetainsWorkerUntilCompletionAndRejectsRecursiveLifecycle() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val finished = CountDownLatch(1)
        val streamDone = AtomicBoolean(false)
        val recursionRejected = AtomicBoolean(false)
        val interruptedAtReturn = AtomicBoolean(false)
        val lifecycleRan = AtomicBoolean(false)
        val lifecycleBeforeStream = AtomicBoolean(false)
        val waiter = Thread {
            try {
                awaitLiteRtStream(executor) {
                    entered.countDown()
                    release.await() // A suspending library flow may yield here.
                    // A callback cannot call close/load synchronously on its own worker.
                    recursionRejected.set(runCatching {
                        awaitLiteRtWorker(executor) { error("Must not enqueue recursively") }
                    }.exceptionOrNull() is IllegalStateException)
                    streamDone.set(true)
                }
                interruptedAtReturn.set(Thread.currentThread().isInterrupted)
            } finally {
                finished.countDown()
            }
        }
        try {
            waiter.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val queuedLifecycle = executor.submit {
                lifecycleBeforeStream.set(!streamDone.get())
                lifecycleRan.set(true)
            }
            waiter.interrupt()
            assertFalse(finished.await(100, TimeUnit.MILLISECONDS))
            assertFalse("No lifecycle operation can run during stream suspension", lifecycleRan.get())
            release.complete(Unit)
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            queuedLifecycle.get(3, TimeUnit.SECONDS)
            assertTrue(streamDone.get())
            assertTrue(recursionRejected.get())
            assertTrue(interruptedAtReturn.get())
            assertTrue(lifecycleRan.get())
            assertFalse(lifecycleBeforeStream.get())
        } finally {
            release.complete(Unit)
            waiter.join(3000)
            executor.shutdownNow()
        }
    }

}
