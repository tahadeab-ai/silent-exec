package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.silentexec.android.ui.AgentModelWork
import kotlinx.coroutines.Job
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class StrictForegroundCaptureTest {
    private val origin = StrictCaptureOrigin("session", 7L, 11L, "OFFLINE", "INTERACTIVE")
    private val checkpointMonitor = Any()

    @Test fun checkpointMutationWinsMonitorBeforePublicationAndCannotExposeCount() {
        val capture = StrictCaptureSession(origin)
        var revision = origin.checkpointRevision
        var empty = true
        val publishing = CountDownLatch(1)
        val result = AtomicReference<Boolean?>(null)
        val published = AtomicBoolean(false)
        val workerFailure = AtomicReference<Throwable?>(null)
        val publisher = Thread {
            try {
                publishing.countDown()
                result.set(capture.publishIfCurrent(origin, checkpointMonitor, {
                    assertTrue(Thread.holdsLock(checkpointMonitor))
                    revision == origin.checkpointRevision && empty
                }) { published.set(true); true })
            } catch (error: Throwable) { workerFailure.set(error) }
        }
        synchronized(checkpointMonitor) {
            publisher.start()
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            // Change both admission facts before releasing the singleton analogue.
            revision++
            empty = false
        }
        publisher.join(5_000L)
        assertFalse(publisher.isAlive)
        assertNull(workerFailure.get())
        assertEquals(false, result.get())
        assertFalse(published.get())
    }

    @Test fun acceptedPublicationHoldsCheckpointMonitorUntilBoundedResultSet() {
        val capture = StrictCaptureSession(origin)
        val publishEntered = CountDownLatch(1)
        val writerAttempt = CountDownLatch(1)
        val result = AtomicReference<Boolean?>(null)
        val workerFailure = AtomicReference<Throwable?>(null)
        val observed = AtomicBoolean(false)
        var empty = true
        val publisher = Thread {
            try {
                result.set(capture.publishIfCurrent(origin, checkpointMonitor, {
                    assertTrue(Thread.holdsLock(checkpointMonitor))
                    empty
                }) {
                    assertTrue(Thread.holdsLock(checkpointMonitor))
                    publishEntered.countDown()
                    assertTrue(writerAttempt.await(5, TimeUnit.SECONDS))
                    assertTrue(empty)
                    observed.set(true)
                    true
                })
            } catch (error: Throwable) { workerFailure.set(error) }
        }
        val writer = Thread {
            try {
                assertTrue(publishEntered.await(5, TimeUnit.SECONDS))
                writerAttempt.countDown()
                synchronized(checkpointMonitor) {
                    assertTrue(observed.get())
                    empty = false
                }
            } catch (error: Throwable) { workerFailure.set(error) }
        }
        publisher.start()
        writer.start()
        publisher.join(5_000L)
        writer.join(5_000L)
        assertFalse(publisher.isAlive)
        assertFalse(writer.isAlive)
        assertNull(workerFailure.get())
        assertEquals(true, result.get())
        assertFalse(empty)
    }

    @Test fun pageReservationBlocksAgentAndChatAfterLookupAndCaptureDrainUntilClose() {
        val agent = AgentModelWork()
        val chat = AgentModelWork()
        val page = Job()
        val lookup = Job()
        val worker = Job()
        assertTrue(agent.track(page))
        assertTrue(agent.track(lookup))
        lookup.complete()
        assertTrue(agent.blocksDiagnostic(false))
        assertFalse(agent.hasOutstandingWorkExcept(page, lookup))
        assertTrue(agent.track(worker))
        worker.complete()
        assertTrue(agent.blocksRuntimeMutation(false, false, chat))
        assertFalse(agent.hasOutstandingWorkExcept(page, lookup, worker))
        page.cancel()
        assertFalse(agent.blocksRuntimeMutation(false, false, chat))
    }

    @Test fun exclusionIsExactAndCancelledPageDoesNotReleaseLiveWorker() {
        val agent = AgentModelWork()
        val page = Job()
        val worker = Job()
        val unrelated = Job()
        assertTrue(agent.track(page))
        assertTrue(agent.track(worker))
        assertTrue(agent.track(unrelated))
        assertTrue(agent.hasOutstandingWorkExcept(page, worker))
        unrelated.complete()
        assertFalse(agent.hasOutstandingWorkExcept(page, worker))
        page.cancel()
        assertTrue(agent.blocksDiagnostic(false))
        worker.complete()
        assertFalse(agent.blocksDiagnostic(false))
    }

    @Test fun changedOriginNeverPublishesAndOldSessionCannotBeReopened() {
        val captured = StrictCaptureSession(origin)
        var publications = 0
        for (other in listOf(origin.copy(sessionId = "other"), origin.copy(mutationRevision = 8L),
            origin.copy(checkpointRevision = 12L), origin.copy(source = "OPENAI_COMPAT"),
            origin.copy(mode = "SILENT"))) {
            assertFalse(captured.matches(other))
            assertFalse(captured.publishIfCurrent(other, checkpointMonitor, { true }) { publications++; true })
        }
        assertTrue(captured.matches(origin))
        captured.revoke()
        assertFalse(captured.matches(origin))
        assertFalse(captured.publishIfCurrent(origin, checkpointMonitor, { true }) { publications++; true })
        assertEquals(0, publications)
    }

    @Test fun externalStopAfterRecordedOrReturnedResultRevokesReadAndPublication() {
        for (returned in listOf(false, true)) {
            val capture = StrictCaptureSession(origin)
            val permit = StrictForegroundCapturePermit(capture) { 0L }
            assertTrue(permit.leave())
            assertTrue(permit.record(1))
            if (returned) assertEquals(1, permit.returned())
            capture.revoke()
            assertFalse(permit.canRead())
            assertNull(permit.returnedCount())
            assertNull(permit.returned())
            assertFalse(capture.publishIfCurrent(origin, checkpointMonitor, { true }) { error("revoked publication") })
        }
    }

    @Test fun activeOriginPermitsExactlyTheMainThreadCountPublicationBeforeStop() {
        val capture = StrictCaptureSession(origin)
        val permit = StrictForegroundCapturePermit(capture) { 0L }
        assertTrue(permit.leave())
        assertTrue(permit.record(2))
        assertEquals(2, permit.returned())
        var displayed: Int? = null
        assertTrue(capture.publishIfCurrent(origin, checkpointMonitor, { true }) { displayed = permit.returnedCount(); true })
        assertEquals(2, displayed)
        capture.revoke()
        assertNull(permit.returnedCount())
        assertFalse(capture.publishIfCurrent(origin, checkpointMonitor, { true }) { error("second publication after Stop") })
    }

    private val identity = StrictGenericWindowIdentity("com.fixture.alpha", 12, 1)
    private fun ready(label: String = "Control", pkg: String = identity.packageName) =
        StrictGenericPlanningResult.Ready(IndexedPlanningWindow(pkg, identity.windowId, identity.orientation,
            listOf(CompressedUiElement(1, "Switch", label, 10, 20, true, false, false, true, false, false))))

    @Test fun onePermitTwoActualFramesAndReturnOnlyCount() {
        val permit = StrictForegroundCapturePermit { 0L }
        var frames = 0
        assertFalse(permit.canRead())
        assertTrue(permit.leave())
        assertFalse(permit.leave())
        val reader = StrictForegroundCapture(permit, { true }, { identity }, { 0L },
            { target, guard -> assertEquals(identity, target); guard(); frames++; ready() }, {})
        assertTrue(reader.capture())
        assertEquals(2, frames)
        assertFalse(permit.canRead())
        assertNull(permit.returnedCount())
        assertEquals(1, permit.returned())
        assertEquals(1, permit.returnedCount())
        assertNull(permit.returned())
        assertNull(permit.returnedCount())
    }

    @Test fun returnBeforeSecondRevokesAndNeverPublishes() {
        val permit = StrictForegroundCapturePermit { 0L }
        assertTrue(permit.leave())
        var frames = 0
        val reader = StrictForegroundCapture(permit, { true }, { identity }, { 0L },
            { _, _ -> frames++; assertNull(permit.returned()); ready() }, {})
        assertFalse(reader.capture())
        assertEquals(1, frames)
        assertNull(permit.returnedCount())
    }

    @Test fun stopBeforeCaptureHasNoProbeOrFrame() {
        val permit = StrictForegroundCapturePermit { 0L }
        assertTrue(permit.leave())
        permit.stop()
        val reader = StrictForegroundCapture(permit, { true }, { error("probe") }, { 0L },
            { _, _ -> error("frame") }, {})
        assertFalse(reader.capture())
        assertNull(permit.returned())
    }

    @Test fun timeoutAndReturnDeadlineCloseAuthority() {
        var now = 1L
        val first = StrictForegroundCapturePermit { now }
        now += StrictForegroundCapturePermit.CAPTURE_MS
        assertFalse(first.leave())
        val second = StrictForegroundCapturePermit { now }
        assertTrue(second.leave())
        now += StrictForegroundCapturePermit.CAPTURE_MS
        assertFalse(second.record(1))
        val third = StrictForegroundCapturePermit { now }
        assertTrue(third.leave())
        assertTrue(third.record(1))
        now += StrictForegroundCapturePermit.RETURN_MS
        assertNull(third.returned())
    }

    @Test fun noTargetOnlyBoundedMetadataProbes() {
        val permit = StrictForegroundCapturePermit { 0L }
        assertTrue(permit.leave())
        var probes = 0
        val reader = StrictForegroundCapture(permit, { true }, { probes++; null }, { 0L },
            { _, _ -> error("frame") }, {})
        assertFalse(reader.capture())
        assertEquals(60, probes)
        assertNull(permit.returned())
    }

    @Test fun unstableOrReplayedFramesNeverCount() {
        val reused = ready()
        for (second in listOf(reused, ready("Changed"), ready(pkg = "com.fixture.beta"))) {
            val permit = StrictForegroundCapturePermit { 0L }
            assertTrue(permit.leave())
            var frames = 0
            val reader = StrictForegroundCapture(permit, { true }, { identity }, { 0L },
                { _, _ -> if (++frames == 1) reused else second }, {})
            assertFalse(reader.capture())
            assertEquals(2, frames)
            assertNull(permit.returned())
        }
    }

    @Test fun deniedFirstFrameIsTerminalNoSecondOrRetry() {
        val permit = StrictForegroundCapturePermit { 0L }
        assertTrue(permit.leave())
        var probes = 0
        var frames = 0
        val reader = StrictForegroundCapture(permit, { true }, { probes++; identity }, { 0L },
            { _, _ -> frames++; StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.UNSAFE_CONTENT) }, {})
        assertFalse(reader.capture())
        assertEquals(1, probes)
        assertEquals(1, frames)
        assertNull(permit.returned())
    }

    @Test fun initialEpochRaceDiscardedThenStableAdmitsExactlyTwoFrames() {
        val session = StrictCaptureSession(origin)
        val permit = StrictForegroundCapturePermit(session) { 0L }
        assertTrue(permit.leave())
        var epoch = 0L
        var probes = 0
        var pauses = 0
        var frames = 0
        val reader = StrictForegroundCapture(permit, { true }, {
            assertEquals(0, frames)
            if (++probes == 1) {
                epoch++
                identity.copy(windowId = identity.windowId + 1)
            } else identity
        }, { epoch }, { target, guard ->
            assertEquals(2, probes)
            assertEquals(1, pauses)
            assertEquals(identity, target)
            guard()
            frames++
            ready()
        }, {
            assertEquals(1, probes)
            assertEquals(0, frames)
            pauses++
        })
        assertTrue(reader.capture())
        assertEquals(2, probes)
        assertEquals(1, pauses)
        assertEquals(2, frames)
        assertEquals(StrictCaptureWorkerDiagnostic(StrictCapturePhase.RECORD,
            StrictCaptureReason.RECORDED), session.diagnosticSnapshot().worker)
        assertEquals(1, permit.returned())
    }

    @Test fun transitionDuringSuccessfulProbeNeverReadsContent() {
        val session = StrictCaptureSession(origin)
        val permit = StrictForegroundCapturePermit(session) { 0L }
        assertTrue(permit.leave())
        var epoch = 0L
        var probes = 0
        var pauses = 0
        val reader = StrictForegroundCapture(permit, { true }, {
            probes++
            epoch++
            identity
        }, { epoch }, { _, _ -> error("frame") }, { pauses++ })
        assertFalse(reader.capture())
        assertEquals(60, probes)
        assertEquals(60, pauses)
        assertEquals(StrictCaptureWorkerDiagnostic(StrictCapturePhase.PROBE,
            StrictCaptureReason.WINDOW_EPOCH), session.diagnosticSnapshot().worker)
        assertNull(permit.returned())
    }

    @Test fun admittedEpochChangeBeforeFirstFrameIsTerminalWithoutReprobe() {
        val session = StrictCaptureSession(origin)
        val permit = StrictForegroundCapturePermit(session) { 0L }
        assertTrue(permit.leave())
        var epochReads = 0
        var probes = 0
        val reader = StrictForegroundCapture(permit, { true }, { probes++; identity },
            { if (++epochReads <= 2) 0L else 1L },
            { _, _ -> error("frame") }, { error("pause after admission") })
        assertFalse(reader.capture())
        assertEquals(1, probes)
        assertEquals(3, epochReads)
        assertEquals(StrictCaptureWorkerDiagnostic(StrictCapturePhase.FIRST_FRAME,
            StrictCaptureReason.WINDOW_EPOCH), session.diagnosticSnapshot().worker)
        assertNull(permit.returned())
    }

    @Test fun discardedInitialProbeHonorsStopOwnerAndExpiryBeforeRetry() {
        for (denial in listOf("stop", "owner", "expiry")) {
            val session = StrictCaptureSession(origin)
            var now = 0L
            var current = true
            val permit = StrictForegroundCapturePermit(session) { now }
            assertTrue(permit.leave())
            var epoch = 0L
            var probes = 0
            val reader = StrictForegroundCapture(permit, { current }, {
                probes++
                epoch++
                when (denial) {
                    "stop" -> permit.stop()
                    "owner" -> current = false
                    else -> now += StrictForegroundCapturePermit.CAPTURE_MS
                }
                identity
            }, { epoch }, { _, _ -> error("frame") }, { error("pause after denial") })
            assertFalse(reader.capture())
            assertEquals(1, probes)
            assertEquals(StrictCaptureWorkerDiagnostic(StrictCapturePhase.PROBE,
                StrictCaptureReason.OWNER_OR_PERMIT), session.diagnosticSnapshot().worker)
            assertNull(permit.returned())
        }
    }

    @Test fun expiryDuringDiscardedProbeWaitCannotAdmitNextTarget() {
        val session = StrictCaptureSession(origin)
        var now = 0L
        val permit = StrictForegroundCapturePermit(session) { now }
        assertTrue(permit.leave())
        var epoch = 0L
        var probes = 0
        var pauses = 0
        val reader = StrictForegroundCapture(permit, { true }, { probes++; epoch++; identity },
            { epoch }, { _, _ -> error("frame") }, {
                pauses++
                now += StrictForegroundCapturePermit.CAPTURE_MS
            })
        assertFalse(reader.capture())
        assertEquals(1, probes)
        assertEquals(1, pauses)
        assertEquals(StrictCaptureWorkerDiagnostic(StrictCapturePhase.PROBE,
            StrictCaptureReason.OWNER_OR_PERMIT), session.diagnosticSnapshot().worker)
        assertNull(permit.returned())
    }

    @Test fun epochChangeOrLostOwnerRejectsBeforeSecondFrame() {
        for (loseOwner in listOf(false, true)) {
            val permit = StrictForegroundCapturePermit { 0L }
            assertTrue(permit.leave())
            var epoch = 0L
            var current = true
            var frames = 0
            val reader = StrictForegroundCapture(permit, { current }, { identity }, { epoch },
                { _, _ -> frames++; if (loseOwner) current = false else epoch++; ready() }, {})
            assertFalse(reader.capture())
            assertEquals(1, frames)
            assertNull(permit.returned())
        }
    }

    @Test fun plainLauncherReturnOnlyPreservesExactPayloadFreeAwayScope() {
        val main = "android.intent.action.MAIN"
        val launcher = setOf("android.intent.category.LAUNCHER")
        fun preserves(away: Boolean = true, action: String? = main,
                      categories: Set<String>? = launcher, exact: Boolean = true, empty: Boolean = true) =
            StrictCaptureLauncherReturn.preservesAway(away, action, categories, exact, empty)
        assertTrue(preserves())
        assertFalse(preserves(away = false))
        assertFalse(preserves(action = null))
        assertFalse(preserves(action = "android.intent.action.SEND"))
        assertFalse(preserves(action = "android.intent.action.VIEW"))
        assertFalse(preserves(categories = null))
        assertFalse(preserves(categories = emptySet()))
        assertFalse(preserves(categories = launcher + "android.intent.category.DEFAULT"))
        assertFalse(preserves(exact = false))
        assertFalse(preserves(empty = false))
    }

    @Test fun launcherIntentDiagnosticCannotRenewOrOpenCapturePermit() {
        var now = 0L
        val session = StrictCaptureSession(origin)
        val permit = StrictForegroundCapturePermit(session) { now }
        assertTrue(permit.leave())
        session.noteIntent(StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN)
        assertEquals(StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN, session.diagnosticSnapshot().intent)
        now = StrictForegroundCapturePermit.CAPTURE_MS
        assertFalse(permit.canRead())
        assertFalse(permit.record(2))
        assertNull(permit.returned())
        session.noteIntent(StrictCaptureIntentDiagnostic.OTHER_INTENT_REVOKED)
        session.revoke()
        assertEquals(StrictCaptureIntentDiagnostic.OTHER_INTENT_REVOKED, session.diagnosticSnapshot().intent)
        assertFalse(permit.leave())
        assertNull(permit.returnedCount())
    }

    @Test fun earlyPlainLauncherReturnFreezesPermitBeforeLateRecord() {
        val session = StrictCaptureSession(origin)
        val permit = StrictForegroundCapturePermit(session) { 0L }
        assertTrue(permit.leave())
        val ready = CountDownLatch(1)
        val allowRecord = CountDownLatch(1)
        val recorded = AtomicReference<Boolean?>(null)
        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                ready.countDown()
                check(allowRecord.await(5, TimeUnit.SECONDS))
                recorded.set(permit.record(2))
            } catch (error: Throwable) { failure.set(error) }
        }
        worker.start()
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertTrue(StrictCaptureLauncherReturn.preservesAway(true, "android.intent.action.MAIN",
                setOf("android.intent.category.LAUNCHER"), true, true))
            // Same synchronous return operation used by MainActivity before
            // onResume. A later worker result cannot become a captured count.
            assertNull(permit.returned())
            session.noteIntent(StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN)
        } finally {
            allowRecord.countDown()
            worker.join(5_000L)
        }
        assertFalse(worker.isAlive)
        assertNull(failure.get())
        assertEquals(false, recorded.get())
        assertFalse(permit.canRead())
        assertNull(permit.returnedCount())
    }
}
