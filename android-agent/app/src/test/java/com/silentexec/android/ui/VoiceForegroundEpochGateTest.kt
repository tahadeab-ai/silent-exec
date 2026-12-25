package com.silentexec.android.ui

import com.silentexec.android.nlp.ExclusiveVoicePreparation
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import com.silentexec.android.nlp.ProcessRuntimeOwnership
import com.silentexec.android.voice.VoiceForegroundEpochGate
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class VoiceForegroundEpochGateTest {
    @Test fun replacementRevokesExactOwnerAndOldPauseIsHarmless() {
        val gate = VoiceForegroundEpochGate()
        val first = checkNotNull(gate.resume())
        val firstWork = Any()
        val cancelled = AtomicInteger()
        assertTrue(first.bindCancellation(firstWork) { cancelled.incrementAndGet() })
        assertFalse(first.bindCancellation(firstWork) { error("duplicate") })
        val second = checkNotNull(gate.resume())
        assertFalse(first.isActive())
        assertFalse(gate.owns(first))
        assertEquals(1, cancelled.get())
        assertFalse(first.bindCancellation(Any()) { error("stale") })
        gate.pause(first)
        assertTrue(gate.owns(second))
        val newWork = Any()
        assertTrue(second.bindCancellation(newWork) { cancelled.incrementAndGet() })
        second.detachCancellation(firstWork)
        gate.pause(second)
        gate.pause(second)
        assertEquals(2, cancelled.get())
        assertFalse(second.isActive())
    }

    @Test fun exactCompletionDetachesOnceAndCancellationFailureQuarantinesOnlyVoiceGate() {
        val gate = VoiceForegroundEpochGate()
        val epoch = checkNotNull(gate.resume())
        val work = Any()
        assertTrue(epoch.bindCancellation(work) { fail("completed work must not be cancelled again") })
        epoch.detachCancellation(work)
        epoch.detachCancellation(work)
        val other = AtomicInteger()
        assertTrue(epoch.bindCancellation(Any()) { throw IllegalStateException("fixture") })
        assertTrue(epoch.bindCancellation(Any()) { other.incrementAndGet() })
        assertFalse(epoch.bindCancellation(Any()) {})
        gate.pause(epoch)
        assertEquals(1, other.get())
        assertFalse(epoch.isActive())
        assertNull(gate.resume())
    }

    private fun realOwner() = SessionRuntimeOwner(ProcessRuntimeOwnership(), Executor { it.run() }).also {
        assertTrue(it.tryAcquire())
    }

    @Test fun pauseBeforeWorkerStartReleasesWithoutNativeWork() {
        val foreground = VoiceForegroundEpochGate()
        val epoch = checkNotNull(foreground.resume())
        val owner = realOwner()
        val completed = AtomicInteger()
        lateinit var transition: ExclusiveVoiceRuntimeTransition
        transition = ExclusiveVoiceRuntimeTransition(
            work = checkNotNull(owner.reserveExclusive()),
            releaseResidentRuntimes = { error("not started") },
            onFinished = { epoch.detachCancellation(transition); completed.incrementAndGet() },
            ownerIsActive = { foreground.owns(epoch) }
        )
        assertTrue(epoch.bindCancellation(transition, transition::cancel))
        foreground.pause(epoch)
        assertEquals(ExclusiveVoicePreparation.CANCELLED, transition.prepareOnWorker())
        assertFalse(transition.canLoadOnCurrentWorker())
        assertEquals(1, completed.get())
        checkNotNull(owner.reserve()).close()
        foreground.retire()
        assertEquals(1, completed.get())
    }

    @Test fun pauseAfterReadyBlocksNewRuntimeThroughActualWorkerCompletion() {
        val foreground = VoiceForegroundEpochGate()
        val epoch = checkNotNull(foreground.resume())
        val owner = realOwner()
        val prepared = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = AtomicInteger()
        lateinit var transition: ExclusiveVoiceRuntimeTransition
        transition = ExclusiveVoiceRuntimeTransition(
            work = checkNotNull(owner.reserveExclusive()),
            releaseResidentRuntimes = { Result.success(Unit) },
            onFinished = { epoch.detachCancellation(transition); completed.incrementAndGet() },
            ownerIsActive = { foreground.owns(epoch) }
        )
        assertTrue(epoch.bindCancellation(transition, transition::cancel))
        val worker = Executors.newSingleThreadExecutor()
        try {
            val operation = worker.submit(Callable {
                assertEquals(ExclusiveVoicePreparation.READY, transition.prepareOnWorker())
                assertTrue(transition.canLoadOnCurrentWorker())
                prepared.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                assertFalse(transition.canLoadOnCurrentWorker())
                assertTrue(transition.finishAfterVoiceCleanup(true))
                assertFalse(transition.finishAfterVoiceCleanup(true))
            })
            assertTrue(prepared.await(5, TimeUnit.SECONDS))
            foreground.pause(epoch)
            val replacement = checkNotNull(foreground.resume())
            foreground.pause(epoch)
            assertTrue(foreground.owns(replacement))
            assertNull(owner.reserve())
            assertNull(owner.reserveExclusive())
            assertEquals(0, completed.get())
            release.countDown()
            operation.get(5, TimeUnit.SECONDS)
            assertEquals(1, completed.get())
            checkNotNull(owner.reserve()).close()
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
