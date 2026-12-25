package com.silentexec.android.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Controlled synthetic PCM + injected worker fixtures test orchestration
 * only. Sentinel text below is NOT output from Whisper or an ASR benchmark.
 */
class LocalPcmDraftBridgeTest {
    private val known = shortArrayOf(-3000, 1000, 2200, -1100)
    private fun capture(onOpen: () -> Unit = {}, onRead: (() -> Unit)? = null): BoundedPcm16Capture =
        BoundedPcm16Capture({
            onOpen()
            object : Pcm16Source {
                override fun start() = Unit
                override fun read(destination: ShortArray, count: Int): Int {
                    known.copyInto(destination, endIndex = minOf(known.size, count))
                    onRead?.invoke()
                    return minOf(known.size, count)
                }
                override fun close() = Unit
            }
        }, { 0L }, maxSamples = known.size)

    private fun LocalPcmDraftBridge.ticket(
        owner: LocalPcmDraftBridge.Owner,
        source: BoundedPcm16Capture = capture(),
        language: LocalDictationLanguage = LocalDictationLanguage.ARABIC
    ) = (begin(owner, source, language) as LocalPcmDraftBridge.Admission.Accepted).ticket

    @Test fun boundedPcmVADThenPermitThenDecoderAndDraftConsumedOnce() {
        var observed: ShortArray? = null
        val events = mutableListOf<String>()
        val bridge = LocalPcmDraftBridge(
            presence = { pcm, cancellation ->
                assertArrayEquals(known, pcm)
                assertFalse(cancellation.isCancelled())
                observed = pcm
                events += "vad"
                SpeechPresence.SPEECH
            },
            reserveDecoder = {
                events += "permit"
                AutoCloseable { events += "released" }
            },
            decoder = LocalPcmDecoder { pcm, language, cancellation ->
                assertSame(observed, pcm)
                assertArrayEquals(known, pcm)
                assertEquals(LocalDictationLanguage.ARABIC, language)
                assertFalse(cancellation.isCancelled())
                events += "decode"
                LocalDecodeOutcome.Text(" fixture draft ")
            }
        )
        val owner = bridge.activateOwner()
        val ticket = bridge.ticket(owner)
        assertNull(bridge.takeOutcome(owner, ticket))
        assertTrue(bridge.runWorker(ticket))
        assertEquals(listOf("vad", "permit", "decode", "released"), events)
        assertTrue(checkNotNull(observed).all { it == 0.toShort() })
        assertEquals(LocalDictationOutcome.Draft("fixture draft"), bridge.takeOutcome(owner, ticket))
        assertNull(bridge.takeOutcome(owner, ticket))
        assertFalse(bridge.runWorker(ticket))
    }

    @Test fun noSpeechAndUnavailableVADNeverAcquireDecoderAndWipePcm() {
        for (presence in listOf(SpeechPresence.NO_SPEECH, SpeechPresence.UNAVAILABLE)) {
            var observed: ShortArray? = null
            val bridge = LocalPcmDraftBridge(
                presence = { pcm, _ -> observed = pcm; presence },
                reserveDecoder = { throw AssertionError("VAD did not admit speech") },
                decoder = LocalPcmDecoder { _, _, _ -> throw AssertionError("unexpected decode") }
            )
            val owner = bridge.activateOwner()
            val ticket = bridge.ticket(owner)
            assertTrue(bridge.runWorker(ticket))
            assertTrue(checkNotNull(observed).all { it == 0.toShort() })
            val expected = if (presence == SpeechPresence.NO_SPEECH) LocalDictationOutcome.NoSpeech
                else LocalDictationOutcome.Failed(DictationFailure.VAD)
            assertEquals(expected, bridge.takeOutcome(owner, ticket))
        }
    }

    @Test fun knownBusyRuntimeDoesNotDecodeAndClearsBuffer() {
        var observed: ShortArray? = null
        val bridge = LocalPcmDraftBridge(
            presence = { pcm, _ -> observed = pcm; SpeechPresence.SPEECH },
            reserveDecoder = { null },
            decoder = LocalPcmDecoder { _, _, _ -> throw AssertionError("no permit") }
        )
        val owner = bridge.activateOwner()
        val ticket = bridge.ticket(owner)
        assertTrue(bridge.runWorker(ticket))
        assertEquals(LocalDictationOutcome.Failed(DictationFailure.RUNTIME_BUSY), bridge.takeOutcome(owner, ticket))
        assertTrue(checkNotNull(observed).all { it == 0.toShort() })
    }

    @Test fun cancelDuringDecoderSuppressesLateTextAndKeepsReservationThroughRelease() {
        val entered = CountDownLatch(1)
        val allowDecoder = CountDownLatch(1)
        val releasing = CountDownLatch(1)
        val allowRelease = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var observed: ShortArray? = null
        val bridge = LocalPcmDraftBridge(
            presence = { _, _ -> SpeechPresence.SPEECH },
            reserveDecoder = {
                AutoCloseable {
                    releasing.countDown()
                    check(allowRelease.await(5, TimeUnit.SECONDS))
                }
            },
            decoder = LocalPcmDecoder { pcm, language, cancellation ->
                assertEquals(LocalDictationLanguage.ENGLISH, language)
                observed = pcm
                entered.countDown()
                check(allowDecoder.await(5, TimeUnit.SECONDS))
                assertTrue(cancellation.isCancelled())
                // A noncooperative engine could return text late. The bridge
                // must independently reject it even if native reports success.
                LocalDecodeOutcome.Text("late fixture")
            }
        )
        val owner = bridge.activateOwner()
        val ticket = bridge.ticket(owner, language = LocalDictationLanguage.ENGLISH)
        try {
            val result = executor.submit(Callable { bridge.runWorker(ticket) })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            bridge.cancel(ticket)
            assertNull(bridge.takeOutcome(owner, ticket))
            assertSame(LocalPcmDraftBridge.Admission.Busy,
                bridge.begin(owner, capture(), LocalDictationLanguage.ARABIC))
            allowDecoder.countDown()
            assertTrue(releasing.await(5, TimeUnit.SECONDS))
            assertFalse(result.isDone)
            assertSame(LocalPcmDraftBridge.Admission.Busy,
                bridge.begin(owner, capture(), LocalDictationLanguage.ARABIC))
            allowRelease.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS))
            assertTrue(checkNotNull(observed).all { it == 0.toShort() })
            assertNull(bridge.takeOutcome(owner, ticket))
            val replacement = bridge.ticket(owner)
            bridge.cancel(ticket) // stale cancellation cannot affect replacement
            assertTrue(bridge.abandonBeforeStart(replacement))
        } finally {
            allowDecoder.countDown()
            allowRelease.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun replacingOwnerDuringVADRevokesWorkerAndDoesNotAdmitDecode() {
        val entered = CountDownLatch(1)
        val allowVAD = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var observed: ShortArray? = null
        val bridge = LocalPcmDraftBridge(
            presence = { pcm, cancellation ->
                observed = pcm
                entered.countDown()
                check(allowVAD.await(5, TimeUnit.SECONDS))
                assertTrue(cancellation.isCancelled())
                SpeechPresence.SPEECH
            },
            reserveDecoder = { throw AssertionError("stale VAD cannot reserve") },
            decoder = LocalPcmDecoder { _, _, _ -> throw AssertionError("stale decode") }
        )
        val old = bridge.activateOwner()
        val ticket = bridge.ticket(old)
        try {
            val result = executor.submit(Callable { bridge.runWorker(ticket) })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val replacement = bridge.activateOwner()
            assertSame(LocalPcmDraftBridge.Admission.StaleOwner,
                bridge.begin(old, capture(), LocalDictationLanguage.ARABIC))
            assertSame(LocalPcmDraftBridge.Admission.Busy,
                bridge.begin(replacement, capture(), LocalDictationLanguage.ARABIC))
            bridge.retireOwner(old) // stale retirement cannot retire replacement
            allowVAD.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS))
            assertTrue(checkNotNull(observed).all { it == 0.toShort() })
            assertNull(bridge.takeOutcome(old, ticket))
            assertNull(bridge.takeOutcome(replacement, ticket))
            assertTrue(bridge.abandonBeforeStart(bridge.ticket(replacement)))
        } finally {
            allowVAD.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun failedReleaseSuppressesDraftAndQuarantinesFutureRequests() {
        var observed: ShortArray? = null
        val bridge = LocalPcmDraftBridge(
            presence = { pcm, _ -> observed = pcm; SpeechPresence.SPEECH },
            reserveDecoder = { AutoCloseable { error("fixture release failure") } },
            decoder = LocalPcmDecoder { _, _, _ -> LocalDecodeOutcome.Text("must not publish") }
        )
        val owner = bridge.activateOwner()
        val ticket = bridge.ticket(owner)
        assertTrue(bridge.runWorker(ticket))
        assertEquals(LocalDictationOutcome.Failed(DictationFailure.RUNTIME_RELEASE), bridge.takeOutcome(owner, ticket))
        assertTrue(checkNotNull(observed).all { it == 0.toShort() })
        val replacement = bridge.activateOwner()
        assertSame(LocalPcmDraftBridge.Admission.Quarantined,
            bridge.begin(replacement, capture(), LocalDictationLanguage.ARABIC))
    }

    @Test fun unexpectedDecoderThrowFailsClosedDespitePermitRelease() {
        var released = false
        var observed: ShortArray? = null
        val bridge = LocalPcmDraftBridge(
            presence = { pcm, _ -> observed = pcm; SpeechPresence.SPEECH },
            reserveDecoder = { AutoCloseable { released = true } },
            decoder = LocalPcmDecoder { _, _, _ -> error("unverified native cleanup") }
        )
        val owner = bridge.activateOwner()
        val ticket = bridge.ticket(owner)
        assertTrue(bridge.runWorker(ticket))
        assertTrue(released)
        assertTrue(checkNotNull(observed).all { it == 0.toShort() })
        assertEquals(LocalDictationOutcome.Failed(DictationFailure.RUNTIME_RELEASE), bridge.takeOutcome(owner, ticket))
        assertSame(LocalPcmDraftBridge.Admission.Quarantined,
            bridge.begin(owner, capture(), LocalDictationLanguage.ARABIC))
    }

    @Test fun cancelledBeforeDispatchDoesNotOpenCaptureAndAbandonedTicketCannotRun() {
        var opens = 0
        val bridge = LocalPcmDraftBridge(
            presence = { _, _ -> throw AssertionError("unexpected VAD") },
            reserveDecoder = { throw AssertionError("unexpected permit") },
            decoder = LocalPcmDecoder { _, _, _ -> throw AssertionError("unexpected decode") }
        )
        val owner = bridge.activateOwner()
        val cancelled = bridge.ticket(owner, capture(onOpen = { opens++ }))
        bridge.cancel(cancelled)
        assertTrue(bridge.runWorker(cancelled))
        assertNull(bridge.takeOutcome(owner, cancelled))
        val abandoned = bridge.ticket(owner, capture(onOpen = { opens++ }))
        assertTrue(bridge.abandonBeforeStart(abandoned))
        assertFalse(bridge.runWorker(abandoned))
        assertEquals(0, opens)
        val replacement = bridge.ticket(owner, capture(onOpen = { opens++ }))
        assertFalse(bridge.abandonBeforeStart(abandoned))
        assertTrue(bridge.abandonBeforeStart(replacement))
    }

    @Test fun completedOldDraftCannotBeTakenByReplacementOwner() {
        val bridge = LocalPcmDraftBridge(
            presence = { _, _ -> SpeechPresence.SPEECH },
            reserveDecoder = { AutoCloseable { } },
            decoder = LocalPcmDecoder { _, _, _ -> LocalDecodeOutcome.Text("old fixture") }
        )
        val old = bridge.activateOwner()
        val oldTicket = bridge.ticket(old)
        assertTrue(bridge.runWorker(oldTicket))
        val replacement = bridge.activateOwner()
        assertNull(bridge.takeOutcome(old, oldTicket))
        assertNull(bridge.takeOutcome(replacement, oldTicket))
        val newTicket = bridge.ticket(replacement)
        bridge.retireOwner(old)
        bridge.cancel(oldTicket)
        bridge.finishRecording(oldTicket)
        assertTrue(bridge.runWorker(newTicket))
        assertEquals(LocalDictationOutcome.Draft("old fixture"), bridge.takeOutcome(replacement, newTicket))
    }

    @Test fun finishingRecordingIsNotCancellationAndOversizedTextIsRejected() {
        lateinit var bridge: LocalPcmDraftBridge
        lateinit var ticket: LocalPcmDraftBridge.Ticket
        var observed: ShortArray? = null
        bridge = LocalPcmDraftBridge(
            presence = { pcm, cancellation ->
                assertFalse(cancellation.isCancelled())
                observed = pcm
                SpeechPresence.SPEECH
            },
            reserveDecoder = { AutoCloseable { } },
            decoder = LocalPcmDecoder { _, _, cancellation ->
                assertFalse(cancellation.isCancelled())
                LocalDecodeOutcome.Text("a".repeat(4097))
            }
        )
        val owner = bridge.activateOwner()
        ticket = bridge.ticket(owner, capture(onRead = { bridge.finishRecording(ticket) }))
        assertTrue(bridge.runWorker(ticket))
        assertEquals(LocalDictationOutcome.Failed(DictationFailure.DECODE), bridge.takeOutcome(owner, ticket))
        assertTrue(checkNotNull(observed).all { it == 0.toShort() })
    }
    @Test fun foregroundPauseSuppressesCompletedDraftAndStaleOwnerCannotReplaceNew() {
        val gate = VoiceForegroundEpochGate()
        val bridge = LocalPcmDraftBridge(
            presence = { _, _ -> SpeechPresence.SPEECH },
            reserveDecoder = { AutoCloseable {} },
            decoder = LocalPcmDecoder { _, _, _ -> LocalDecodeOutcome.Text("fixture draft") }
        )
        val first = checkNotNull(gate.resume())
        val owner = checkNotNull(bridge.activateForegroundOwner(first))
        val ticket = bridge.ticket(owner)
        assertTrue(bridge.runWorker(ticket))
        gate.pause(first)
        assertNull(bridge.takeOutcome(owner, ticket))
        val second = checkNotNull(gate.resume())
        val replacement = checkNotNull(bridge.activateForegroundOwner(second))
        assertNull(bridge.activateForegroundOwner(first))
        val newTicket = bridge.ticket(replacement)
        assertTrue(bridge.runWorker(newTicket))
        assertEquals(LocalDictationOutcome.Draft("fixture draft"), bridge.takeOutcome(replacement, newTicket))
        assertNull(bridge.takeOutcome(replacement, newTicket))
        gate.pause(second)
    }

    @Test fun foregroundPauseDuringDecodeRetainsReservationAndWipesLatePcm() {
        val gate = VoiceForegroundEpochGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        var observed: ShortArray? = null
        val bridge = LocalPcmDraftBridge(
            presence = { _, _ -> SpeechPresence.SPEECH },
            reserveDecoder = { AutoCloseable {} },
            decoder = LocalPcmDecoder { pcm, _, cancellation ->
                observed = pcm
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                assertTrue(cancellation.isCancelled())
                LocalDecodeOutcome.Text("must not be delivered")
            }
        )
        val first = checkNotNull(gate.resume())
        val owner = checkNotNull(bridge.activateForegroundOwner(first))
        val ticket = bridge.ticket(owner)
        try {
            val operation = worker.submit(Callable { bridge.runWorker(ticket) })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            gate.pause(first)
            val second = checkNotNull(gate.resume())
            val replacement = checkNotNull(bridge.activateForegroundOwner(second))
            assertEquals(LocalPcmDraftBridge.Admission.Busy, bridge.begin(replacement, capture(), LocalDictationLanguage.ENGLISH))
            assertNull(bridge.takeOutcome(owner, ticket))
            release.countDown()
            assertTrue(operation.get(5, TimeUnit.SECONDS))
            assertNull(bridge.takeOutcome(owner, ticket))
            assertTrue(checkNotNull(observed).all { it == 0.toShort() })
            gate.pause(second)
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

}
