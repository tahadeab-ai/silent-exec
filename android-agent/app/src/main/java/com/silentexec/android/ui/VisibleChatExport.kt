package com.silentexec.android.ui

import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure ownership contract for an explicit "Save visible response text" action.
 *
 * Non-streaming visible text is not proof of a complete model answer: old
 * history and interrupted replies may have the same stable ChatMessage flags.
 * This contract deliberately does not claim model completion. The UI must
 * visibly offer text/Markdown export and let the user select a SAF document.
 *
 * The caller must stamp the actual rendered session/message with a fresh
 * monotonic destination/content revision, invalidate on owner/visibility
 * changes (including leave-and-return), and supply only the selected message
 * again when accepting the picker result. No history lookup, file or URI
 * access, model execution, or implicit export exists here.
 */
internal enum class VisibleChatExportFormat(val suggestedName: String, val mimeType: String) {
    TEXT("SilentExec-response.txt", "text/plain"),
    MARKDOWN("SilentExec-response.md", "text/markdown")
}

// Private content fields are not included in a generated data-class toString().
internal class VisibleChatExportSource private constructor(
    internal val stamp: Stamp,
    private val content: String,
    private val eligible: Boolean
) {
    // The live rendering owner is an opaque object identity, never persisted.
    internal class Owner

    internal data class Stamp(
        val owner: Owner,
        val sessionId: String,
        val messageId: String,
        val revision: Long
    )

    internal fun encodedOrNull(): ByteArray? {
        if (!eligible || stamp.revision <= 0 ||
            stamp.sessionId.isBlank() || stamp.sessionId.length > 128 ||
            stamp.messageId.isBlank() || stamp.messageId.length > 128 ||
            content.length > MAX_UTF8_BYTES || content.isBlank() || '\u0000' in content
        ) return null
        return try {
            val encoded = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(content))
            if (encoded.remaining() !in 1..MAX_UTF8_BYTES) null
            else ByteArray(encoded.remaining()).also { encoded.get(it) }
        } catch (_: CharacterCodingException) {
            null
        }
    }

    companion object {
        const val MAX_UTF8_BYTES = 256 * 1024

        // Capture only primitive identity, visible answer text and admission flags.
        // Never retain the ChatMessage, reasoning, attachments, skills or telemetry.
        fun fromRenderedMessage(
            owner: Owner,
            sessionId: String,
            revision: Long,
            message: ChatMessage,
            visible: Boolean
        ): VisibleChatExportSource = VisibleChatExportSource(
            Stamp(owner, sessionId, message.id, revision),
            message.content,
            visible && message.role == ChatRole.ASSISTANT &&
                !message.isStreaming && !message.isThinking
        )
    }
}

internal class VisibleChatExport {
    // Identity, not a caller-provided integer/string, is the one-use ticket.
    internal class Ticket

    internal class Offer(
        val ticket: Ticket,
        val format: VisibleChatExportFormat,
        val byteCount: Int
    )

    internal enum class PickerResult { DOCUMENT_SELECTED, CANCELLED }

    internal sealed class Resolution {
        object Ignored : Resolution()
        object Cancelled : Resolution()
        object Stale : Resolution()
        class Ready(val claim: WriteClaim) : Resolution()
    }

    internal sealed class WriteResult {
        object Failed : WriteResult()
        class WrittenAndClosed(val byteCount: Int, sha256: ByteArray) : WriteResult() {
            private val digest = if (sha256.size == 32) sha256.copyOf() else ByteArray(0)
            internal fun matches(expectedBytes: Int, expectedDigest: ByteArray): Boolean =
                byteCount == expectedBytes && digest.contentEquals(expectedDigest)
        }
    }
    internal enum class Receipt { IGNORED, STALE, FAILED, WRITE_REPORTED }

    /**
     * The later SAF writer may take ownership of these exact bytes once.
     * A picker result never itself proves that a file was created or written.
     * No path or URI is supplied to this object.
     */
    internal class WriteClaim internal constructor(
        val ticket: Ticket,
        val format: VisibleChatExportFormat,
        bytes: ByteArray
    ) {
        private var remaining: ByteArray? = bytes
        private var handedOff = false

        @Synchronized
        fun takeBytes(): ByteArray? {
            val owned = remaining ?: return null
            remaining = null
            handedOff = true
            return owned
        }

        @Synchronized
        internal fun discardUnclaimed(): Boolean {
            remaining = null
            return handedOff
        }
    }

    private class Pending(
        val ticket: Ticket,
        val format: VisibleChatExportFormat,
        val stamp: VisibleChatExportSource.Stamp,
        val bytes: ByteArray
    )

    private class Writing(
        val ticket: Ticket,
        val stamp: VisibleChatExportSource.Stamp,
        val digest: ByteArray,
        val byteCount: Int,
        val claim: WriteClaim,
        var revoked: Boolean = false
    )

    private var pending: Pending? = null
    private var writing: Writing? = null

    private fun digest(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    @Synchronized
    fun begin(source: VisibleChatExportSource, format: VisibleChatExportFormat): Offer? {
        if (pending != null || writing != null) return null
        val bytes = source.encodedOrNull() ?: return null
        val ticket = Ticket()
        pending = Pending(ticket, format, source.stamp, bytes)
        return Offer(ticket, format, bytes.size)
    }

    @Synchronized
    fun resolvePicker(
        ticket: Ticket,
        result: PickerResult,
        current: VisibleChatExportSource?
    ): Resolution {
        val item = pending ?: return Resolution.Ignored
        if (item.ticket !== ticket) return Resolution.Ignored
        pending = null
        if (result == PickerResult.CANCELLED) return Resolution.Cancelled
        if (current == null || current.stamp != item.stamp) return Resolution.Stale
        val currentBytes = current.encodedOrNull() ?: return Resolution.Stale
        if (!item.bytes.contentEquals(currentBytes)) return Resolution.Stale
        val claim = WriteClaim(ticket, item.format, item.bytes)
        writing = Writing(ticket, item.stamp, digest(item.bytes), item.bytes.size, claim)
        return Resolution.Ready(claim)
    }

    /**
     * Revoking an unanswered picker discards it. Revoking a writer retires
     * its receipt and discards bytes not yet handed off, but retains the slot
     * until the exact write settles. A handed-off provider write may have
     * happened; revocation must not be presented as undoing it.
     */
    @Synchronized
    fun revoke() {
        pending = null
        writing?.let {
            it.revoked = true
            it.claim.discardUnclaimed()
        }
    }

    // The real writer must call this only after its exact write/close or failure
    // has retired; never infer retirement from cancellation or an Activity event.
    // The reported length/digest must be computed from the bytes actually
    // written, and a success report requires the output stream to close.
    @Synchronized
    fun finishWrite(
        ticket: Ticket,
        result: WriteResult,
        current: VisibleChatExportSource?
    ): Receipt {
        val item = writing ?: return Receipt.IGNORED
        if (item.ticket !== ticket) return Receipt.IGNORED
        writing = null
        val handedOff = item.claim.discardUnclaimed()
        if (item.revoked || current == null || current.stamp != item.stamp) return Receipt.STALE
        val currentBytes = current.encodedOrNull() ?: return Receipt.STALE
        if (!item.digest.contentEquals(digest(currentBytes))) return Receipt.STALE
        // This is a receipt of the later writer's reported result only, not
        // independent proof of external provider durability or model completion.
        return if (handedOff && result is WriteResult.WrittenAndClosed &&
            result.matches(item.byteCount, item.digest)
        ) Receipt.WRITE_REPORTED else Receipt.FAILED
    }
}
