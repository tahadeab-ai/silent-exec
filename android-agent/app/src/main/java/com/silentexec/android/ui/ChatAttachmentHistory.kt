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
        var best: ChatMessage? = null
        var bestLength = 0
        // A more specific complete name wins over a suffix, including names
        // containing spaces. Equal specificity retains the newest matching turn.
        for (message in attachmentTurns) {
            val longest = message.attachmentNames.asSequence()
                .filter { it.isNotBlank() && containsCompleteFilename(query, it) }
                .maxOfOrNull { it.length } ?: 0
            if (longest > bestLength) {
                best = message
                bestLength = longest
            }
        }
        return best ?: attachmentTurns.firstOrNull()
    }

    private fun filenameChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' ||
            ch.category in setOf(CharCategory.NON_SPACING_MARK,
                CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK)

    private fun containsCompleteFilename(query: String, name: String): Boolean {
        var from = 0
        while (from <= query.length - name.length) {
            val at = query.indexOf(name, startIndex = from, ignoreCase = true)
            if (at < 0) return false
            val end = at + name.length
            val leftBoundary = at == 0 || !filenameChar(query[at - 1])
            // Terminal dots are punctuation; a dot run followed by a
            // filename character is still a continuation, e.g. .bak or ..txt.
            var afterDots = end
            while (afterDots < query.length && query[afterDots] == '.') afterDots++
            val rightBoundary = afterDots == query.length || !filenameChar(query[afterDots])
            if (leftBoundary && rightBoundary) return true
            from = at + 1
        }
        return false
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
