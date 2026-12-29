package com.silentexec.android.ui

import com.silentexec.android.core.ChatAttachmentEvidenceBatch

/** Input must be the currently owned chat only, never a global session list. */
internal object ChatAttachmentHistory {
    internal const val MAX_SESSION_EVIDENCE_CHARS = 256_000
    internal const val MAX_SESSION_BATCHES = 8

    /** Evict only old extracted evidence; messages and attachment names remain. */
    fun enforceRetention(messages: List<ChatMessage>): List<ChatMessage> {
        var left = MAX_SESSION_EVIDENCE_CHARS.toLong()
        var batches = MAX_SESSION_BATCHES
        val bounded = messages.toMutableList()
        for (index in messages.indices.reversed()) {
            val message = messages[index]
            val evidence = message.attachmentEvidence ?: continue
            val chars = evidence.items.sumOf { it.text.length.toLong() }
            if (batches > 0 && chars <= left) {
                left -= chars
                batches--
            } else {
                bounded[index] = message.copy(attachmentEvidence = null)
            }
        }
        return bounded
    }
    fun latestForQuery(messages: List<ChatMessage>, query: String): ChatMessage? {
        val attachmentTurns = messages.asReversed().filter {
            it.role == ChatRole.USER && (it.attachmentNames.isNotEmpty() || it.attachmentEvidence != null)
        }
        // Exact names can select an earlier turn; duplicate names select newest.
        // If the latest relevant turn has no stored evidence (legacy history),
        // never silently substitute older document content.
        return attachmentTurns.firstOrNull { message ->
            message.attachmentNames.any { it.isNotBlank() && query.contains(it, ignoreCase = true) }
        } ?: attachmentTurns.firstOrNull()
    }

    fun evidenceForQuery(messages: List<ChatMessage>, query: String): ChatAttachmentEvidenceBatch? =
        latestForQuery(messages, query)?.attachmentEvidence

    /**
     * A local model's answer can quote private attachment or local-only data. Exclude that turn
     * and subsequent derived conversation from automatic remote history.
     * Fresh attachments are still handled by the existing explicit upload gate.
     */
    fun remoteHistoryPrefix(messages: List<ChatMessage>): List<ChatMessage> {
        val legacyNoteCommand = Regex("""^/skill\s+(?:save_note|search_notes|memory_notes)(?:\s|$)""",
            RegexOption.IGNORE_CASE)
        val first = messages.indexOfFirst {
            it.localOnlyEvidence || (it.role == ChatRole.USER &&
                (it.attachmentNames.isNotEmpty() || it.attachmentEvidence != null ||
                    legacyNoteCommand.containsMatchIn(it.content.trimStart())))
        }
        return if (first < 0) messages else messages.take(first)
    }
}
