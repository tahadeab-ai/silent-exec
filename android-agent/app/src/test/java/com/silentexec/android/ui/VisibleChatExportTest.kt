package com.silentexec.android.ui

import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class VisibleChatExportTest {
    private val owner = VisibleChatExportSource.Owner()
    private val message = ChatMessage(
        id = "answer-1",
        role = ChatRole.ASSISTANT,
        content = "  # Visible answer\nمرحبا 🌍\n\n```kotlin\nval x = 1\n```  ",
        reasoningContent = "PRIVATE_REASONING",
        attachmentNames = listOf("private-source.pdf"),
        usedSkills = listOf("private-skill")
    )

    private fun source(
        msg: ChatMessage = message,
        session: String = "session-1",
        revision: Long = 1,
        renderingOwner: VisibleChatExportSource.Owner = owner,
        visible: Boolean = true
    ) = VisibleChatExportSource.fromRenderedMessage(renderingOwner, session, revision, msg, visible)

    private fun digest(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun reported(bytes: ByteArray) =
        VisibleChatExport.WriteResult.WrittenAndClosed(bytes.size, digest(bytes))

    private fun choose(export: VisibleChatExport, offer: VisibleChatExport.Offer,
                       current: VisibleChatExportSource = source()): VisibleChatExport.WriteClaim {
        val result = export.resolvePicker(
            offer.ticket, VisibleChatExport.PickerResult.DOCUMENT_SELECTED, current
        )
        assertTrue(result is VisibleChatExport.Resolution.Ready)
        return (result as VisibleChatExport.Resolution.Ready).claim
    }

    @Test fun exactVisibleContentAndFixedFormatOnly() {
        for (format in VisibleChatExportFormat.values()) {
            val export = VisibleChatExport()
            val offer = export.begin(source(), format)!!
            val expected = message.content.toByteArray(Charsets.UTF_8)
            assertEquals(expected.size, offer.byteCount)
            when (format) {
                VisibleChatExportFormat.TEXT -> {
                    assertEquals("SilentExec-response.txt", offer.format.suggestedName)
                    assertEquals("text/plain", offer.format.mimeType)
                }
                VisibleChatExportFormat.MARKDOWN -> {
                    assertEquals("SilentExec-response.md", offer.format.suggestedName)
                    assertEquals("text/markdown", offer.format.mimeType)
                }
            }
            val claim = choose(export, offer)
            val bytes = claim.takeBytes()!!
            assertArrayEquals(expected, bytes)
            val text = bytes.toString(Charsets.UTF_8)
            assertFalse(text.contains("PRIVATE_REASONING"))
            assertFalse(text.contains("private-source.pdf"))
            assertFalse(text.contains("private-skill"))
            assertNull(claim.takeBytes())
            assertEquals(VisibleChatExport.Receipt.WRITE_REPORTED,
                export.finishWrite(offer.ticket, reported(bytes), source()))
            assertEquals(VisibleChatExport.Receipt.IGNORED,
                export.finishWrite(offer.ticket, reported(bytes), source()))
        }
    }

    @Test fun rejectsHiddenUserErrorStreamingThinkingAndEmptyText() {
        val export = VisibleChatExport()
        val rejected = listOf(
            source(visible = false),
            source(message.copy(role = ChatRole.USER)),
            source(message.copy(role = ChatRole.SYSTEM_ERROR)),
            source(message.copy(isStreaming = true)),
            source(message.copy(isThinking = true)),
            source(message.copy(content = "", reasoningContent = "not visible")),
            source(message.copy(content = " \n\t"))
        )
        for (item in rejected) assertNull(export.begin(item, VisibleChatExportFormat.TEXT))
        // Stable assistant text without telemetry is still explicitly visible
        // text, not a claim of a completed model response.
        assertNotNull(export.begin(source(), VisibleChatExportFormat.TEXT))
    }

    @Test fun strictUtf8BoundariesAndUnpairedSurrogateRejected() {
        val export = VisibleChatExport()
        val limit = VisibleChatExportSource.MAX_UTF8_BYTES
        val exact = "é".repeat(limit / 2)
        val selected = source(message.copy(content = exact))
        val offer = export.begin(selected, VisibleChatExportFormat.TEXT)!!
        assertEquals(limit, offer.byteCount)
        assertArrayEquals(exact.toByteArray(Charsets.UTF_8), choose(export, offer, selected).takeBytes())
        assertEquals(VisibleChatExport.Receipt.FAILED,
            export.finishWrite(offer.ticket, VisibleChatExport.WriteResult.Failed, selected))
        assertNull(export.begin(source(message.copy(content = exact + "x")), VisibleChatExportFormat.TEXT))
        assertNull(export.begin(source(message.copy(content = "x".repeat(limit + 1))), VisibleChatExportFormat.TEXT))
        assertNull(export.begin(source(message.copy(content = "bad\uD800")), VisibleChatExportFormat.TEXT))
        assertNull(export.begin(source(message.copy(content = "bad\u0000text")), VisibleChatExportFormat.TEXT))
    }

    @Test fun refusesInvalidIdentityOrRevision() {
        val export = VisibleChatExport()
        for (item in listOf(
            source(session = ""), source(session = "x".repeat(129)), source(revision = 0),
            source(revision = -1), source(message.copy(id = "")), source(message.copy(id = "x".repeat(129)))
        )) assertNull(export.begin(item, VisibleChatExportFormat.TEXT))
    }

    @Test fun staleOwnerSessionMessageRevisionContentOrVisibilityConsumesOnlyItsTicket() {
        val export = VisibleChatExport()
        val stale = listOf(
            source(renderingOwner = VisibleChatExportSource.Owner()),
            source(session = "other"),
            source(message.copy(id = "replacement")),
            source(revision = 2),
            source(message.copy(content = "same id, changed content")),
            source(visible = false),
            source(message.copy(isThinking = true))
        )
        for (current in stale) {
            val offer = export.begin(source(), VisibleChatExportFormat.MARKDOWN)!!
            assertSame(VisibleChatExport.Resolution.Stale,
                export.resolvePicker(offer.ticket, VisibleChatExport.PickerResult.DOCUMENT_SELECTED, current))
            assertSame(VisibleChatExport.Resolution.Ignored,
                export.resolvePicker(offer.ticket, VisibleChatExport.PickerResult.DOCUMENT_SELECTED, source()))
        }
        assertNotNull(export.begin(source(), VisibleChatExportFormat.TEXT))
    }

    @Test fun foreignPickerTicketCannotConsumeCurrentOfferAndCancelIsOneUse() {
        val export = VisibleChatExport()
        val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        assertNull(export.begin(source(), VisibleChatExportFormat.MARKDOWN))
        assertSame(VisibleChatExport.Resolution.Ignored,
            export.resolvePicker(VisibleChatExport.Ticket(), VisibleChatExport.PickerResult.DOCUMENT_SELECTED, source()))
        assertSame(VisibleChatExport.Resolution.Cancelled,
            export.resolvePicker(offer.ticket, VisibleChatExport.PickerResult.CANCELLED, null))
        assertSame(VisibleChatExport.Resolution.Ignored,
            export.resolvePicker(offer.ticket, VisibleChatExport.PickerResult.DOCUMENT_SELECTED, source()))
        assertNotSame(offer.ticket, export.begin(source(), VisibleChatExportFormat.TEXT)!!.ticket)
    }

    @Test fun revocationRejectsLatePickerWithoutAbaOnNewOffer() {
        val export = VisibleChatExport()
        val old = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        export.revoke()
        val fresh = export.begin(source(revision = 2), VisibleChatExportFormat.TEXT)!!
        assertSame(VisibleChatExport.Resolution.Ignored,
            export.resolvePicker(old.ticket, VisibleChatExport.PickerResult.DOCUMENT_SELECTED, source()))
        assertNotNull(choose(export, fresh, source(revision = 2)).takeBytes())
    }

    @Test fun pickerSelectionIsNotWriteAndDuplicateCannotReturnSecondPayload() {
        val export = VisibleChatExport()
        val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        val claim = choose(export, offer)
        assertSame(VisibleChatExport.Resolution.Ignored,
            export.resolvePicker(offer.ticket, VisibleChatExport.PickerResult.DOCUMENT_SELECTED, source()))
        assertNull(export.begin(source(), VisibleChatExportFormat.TEXT))
        val expected = message.content.toByteArray(Charsets.UTF_8)
        // No payload was handed to a writer, so even a matching reported digest
        // and length cannot turn a picker selection into a write receipt.
        assertEquals(VisibleChatExport.Receipt.FAILED,
            export.finishWrite(offer.ticket, reported(expected), source()))
        assertNull(claim.takeBytes())
        assertNotNull(export.begin(source(), VisibleChatExportFormat.TEXT))
    }

    @Test fun writeFailureWrongLengthDigestOrForeignReceiptNeverReportsSave() {
        val export = VisibleChatExport()
        val expected = message.content.toByteArray(Charsets.UTF_8)
        val invalid = listOf(
            VisibleChatExport.WriteResult.Failed,
            VisibleChatExport.WriteResult.WrittenAndClosed(expected.size - 1, digest(expected)),
            VisibleChatExport.WriteResult.WrittenAndClosed(expected.size, ByteArray(32)),
            VisibleChatExport.WriteResult.WrittenAndClosed(expected.size, ByteArray(33))
        )
        for (result in invalid) {
            val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
            val bytes = choose(export, offer).takeBytes()!!
            assertEquals(VisibleChatExport.Receipt.IGNORED,
                export.finishWrite(VisibleChatExport.Ticket(), reported(bytes), source()))
            assertNull(export.begin(source(), VisibleChatExportFormat.TEXT))
            assertEquals(VisibleChatExport.Receipt.FAILED,
                export.finishWrite(offer.ticket, result, source()))
        }
        val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        val mutable = choose(export, offer).takeBytes()!!
        mutable[0] = (mutable[0].toInt() xor 1).toByte()
        assertEquals(VisibleChatExport.Receipt.FAILED,
            export.finishWrite(offer.ticket, reported(mutable), source()))
    }

    @Test fun revokeBeforeHandoffDiscardsBytesButRetainsUntilExactSettlement() {
        val export = VisibleChatExport()
        val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        val claim = choose(export, offer)
        export.revoke()
        assertNull(claim.takeBytes())
        assertNull(export.begin(source(revision = 2), VisibleChatExportFormat.TEXT))
        assertEquals(VisibleChatExport.Receipt.IGNORED,
            export.finishWrite(VisibleChatExport.Ticket(), VisibleChatExport.WriteResult.Failed, source()))
        assertEquals(VisibleChatExport.Receipt.STALE,
            export.finishWrite(offer.ticket, VisibleChatExport.WriteResult.Failed, source()))
        assertNotNull(export.begin(source(revision = 2), VisibleChatExportFormat.TEXT))
    }

    @Test fun lateWriteOutcomeAfterRevocationOrChangedVisibleSourceIsStale() {
        val export = VisibleChatExport()
        val old = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        val bytes = choose(export, old).takeBytes()!!
        export.revoke()
        assertNull(export.begin(source(revision = 2), VisibleChatExportFormat.TEXT))
        assertEquals(VisibleChatExport.Receipt.STALE,
            export.finishWrite(old.ticket, reported(bytes), source()))
        // The pure receipt cannot undo a provider write that already occurred.
        val fresh = export.begin(source(revision = 2), VisibleChatExportFormat.TEXT)!!
        val freshBytes = choose(export, fresh, source(revision = 2)).takeBytes()!!
        assertEquals(VisibleChatExport.Receipt.STALE,
            export.finishWrite(fresh.ticket, reported(freshBytes),
                source(message.copy(content = "changed"), revision = 2)))
        assertNotNull(export.begin(source(revision = 3), VisibleChatExportFormat.TEXT))
    }

    // Both workers are admitted before the first operation. The second
    // operation is released only after the first has returned; this tests
    // both cross-thread linearization orders without sleeps or timing guesses.
    private fun <A, B> ordered(first: () -> A, second: () -> B): Pair<A, B> {
        val pool = Executors.newFixedThreadPool(2)
        val secondReady = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        try {
            val a = pool.submit(Callable {
                check(secondReady.await(5, TimeUnit.SECONDS))
                try {
                    first()
                } finally {
                    firstDone.countDown()
                }
            })
            val b = pool.submit(Callable {
                secondReady.countDown()
                check(firstDone.await(5, TimeUnit.SECONDS))
                second()
            })
            return Pair(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS))
        } finally {
            secondReady.countDown()
            firstDone.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun takeBytesAndRevokeSerializeInBothOwnerOrders() {
        val expected = message.content.toByteArray(Charsets.UTF_8)
        for (takeFirst in listOf(false, true)) {
            val export = VisibleChatExport()
            val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
            val claim = choose(export, offer)
            val bytes = if (takeFirst) {
                ordered({ claim.takeBytes() }, { export.revoke() }).first
            } else {
                ordered({ export.revoke() }, { claim.takeBytes() }).second
            }
            if (takeFirst) assertArrayEquals(expected, bytes) else assertNull(bytes)
            assertNull(claim.takeBytes())
            assertNull(export.begin(source(revision = 2), VisibleChatExportFormat.TEXT))
            assertEquals(VisibleChatExport.Receipt.STALE,
                export.finishWrite(offer.ticket, reported(expected), source()))
            assertNotNull(export.begin(source(revision = 2), VisibleChatExportFormat.TEXT))
        }
    }

    @Test fun takeBytesAndFinishSerializeInBothOwnerOrders() {
        val expected = message.content.toByteArray(Charsets.UTF_8)
        for (takeFirst in listOf(false, true)) {
            val export = VisibleChatExport()
            val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
            val claim = choose(export, offer)
            val finish = {
                export.finishWrite(offer.ticket, reported(expected), source())
            }
            val (bytes, receipt) = if (takeFirst) {
                ordered({ claim.takeBytes() }, finish)
            } else {
                val (outcome, payload) = ordered(finish, { claim.takeBytes() })
                Pair(payload, outcome)
            }
            if (takeFirst) {
                assertArrayEquals(expected, bytes)
                assertEquals(VisibleChatExport.Receipt.WRITE_REPORTED, receipt)
            } else {
                assertNull(bytes)
                assertEquals(VisibleChatExport.Receipt.FAILED, receipt)
            }
            assertNull(claim.takeBytes())
            assertNotNull(export.begin(source(revision = 2), VisibleChatExportFormat.TEXT))
        }
    }

    @Test fun concurrentTakeBytesHasExactlyOneWinner() {
        val export = VisibleChatExport()
        val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        val claim = choose(export, offer)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            fun take() = pool.submit(Callable {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                claim.takeBytes()
            })
            val first = take()
            val second = take()
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val received = listOf(
                first.get(5, TimeUnit.SECONDS),
                second.get(5, TimeUnit.SECONDS)
            ).filterNotNull()
            assertEquals(1, received.size)
            assertArrayEquals(message.content.toByteArray(Charsets.UTF_8), received.single())
            assertNull(claim.takeBytes())
            assertEquals(VisibleChatExport.Receipt.WRITE_REPORTED,
                export.finishWrite(offer.ticket, reported(received.single()), source()))
        } finally {
            start.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun settledOldTicketCannotRetireNewWritingOwner() {
        val export = VisibleChatExport()
        val old = export.begin(source(), VisibleChatExportFormat.TEXT)!!
        val oldBytes = choose(export, old).takeBytes()!!
        assertEquals(VisibleChatExport.Receipt.WRITE_REPORTED,
            export.finishWrite(old.ticket, reported(oldBytes), source()))
        val current = source(revision = 2)
        val fresh = export.begin(current, VisibleChatExportFormat.MARKDOWN)!!
        val claim = choose(export, fresh, current)
        assertEquals(VisibleChatExport.Receipt.IGNORED,
            export.finishWrite(old.ticket, reported(oldBytes), current))
        assertNull(export.begin(source(revision = 3), VisibleChatExportFormat.TEXT))
        val freshBytes = claim.takeBytes()!!
        assertEquals(VisibleChatExport.Receipt.WRITE_REPORTED,
            export.finishWrite(fresh.ticket, reported(freshBytes), current))
    }

    @Test fun finishRequiresCurrentOwnerSessionMessageRevisionVisibilityAndStableFlags() {
        val export = VisibleChatExport()
        val stale = listOf(
            source(renderingOwner = VisibleChatExportSource.Owner()),
            source(session = "other"),
            source(message.copy(id = "replacement")),
            source(revision = 2),
            source(visible = false),
            source(message.copy(isStreaming = true)),
            source(message.copy(isThinking = true)),
            source(message.copy(role = ChatRole.SYSTEM_ERROR)),
            null
        )
        for (current in stale) {
            val offer = export.begin(source(), VisibleChatExportFormat.TEXT)!!
            val bytes = choose(export, offer).takeBytes()!!
            assertEquals(VisibleChatExport.Receipt.STALE,
                export.finishWrite(offer.ticket, reported(bytes), current))
            assertEquals(VisibleChatExport.Receipt.IGNORED,
                export.finishWrite(offer.ticket, reported(bytes), source()))
        }
    }
}
