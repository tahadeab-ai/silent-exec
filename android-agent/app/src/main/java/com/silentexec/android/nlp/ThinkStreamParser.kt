package com.silentexec.android.nlp

/**
 * Result of parsing streamed or complete LLM output into separate reasoning and answer channels.
 */
data class ThinkStreamState(
    val reasoningContent: String = "",
    val answerContent: String = "",
    val isThinking: Boolean = false
)

/**
 * Streaming `<think>...</think>` state machine.
 *
 * Separates model reasoning traces from user-facing answer content in real time:
 * - Handles optional leading whitespace before `<think>` (e.g. `\n<think>`).
 * - Handles partial tag prefixes at chunk boundaries (`<thi`, `</thi`) without flashing raw tags.
 * - Handles unclosed `<think>` while streaming (`isThinking = true`).
 * - Suppresses empty/whitespace-only `<think></think>` blocks so no blank box ever renders.
 */
class ThinkStreamParser(
    private val stripUntaggedMonologue: Boolean = false,
    private val unwrapAnswerTag: Boolean = false
) {

    private val rawBuffer = StringBuilder()

    fun reset() {
        rawBuffer.clear()
    }

    fun feed(token: String): ThinkStreamState {
        rawBuffer.append(token)
        return currentState()
    }

    fun currentState(): ThinkStreamState = parse(rawBuffer.toString(), stripUntaggedMonologue, unwrapAnswerTag)

    companion object {
        private const val OPEN_TAG = "<think>"
        private const val CLOSE_TAG = "</think>"
        private const val ANSWER_OPEN = "<answer>"
        private const val ANSWER_CLOSE = "</answer>"
        private val MONOLOGUE_PREFIXES = listOf(
            "the user asks",
            "the user is asking",
            "the user wants",
            "let me craft",
            "let me think",
            "let me answer",
            "let me respond",
            "thus i should",
            "therefore i should",
            "i should ",
            "i need to "
        )

        fun parse(
            raw: String,
            stripUntaggedMonologue: Boolean = false,
            unwrapAnswerTag: Boolean = false,
            finalizeIncompleteOpeningTag: Boolean = false
        ): ThinkStreamState {
            if (raw.isEmpty()) return ThinkStreamState()

            val reasoning = StringBuilder()
            val answer = StringBuilder()
            var index = 0
            var inThink = false
            val len = raw.length

            // Skip optional leading whitespace before an opening <think> tag
            var firstNonWs = 0
            while (firstNonWs < len && raw[firstNonWs].isWhitespace()) {
                firstNonWs++
            }
            if (firstNonWs < len && raw.startsWith(OPEN_TAG, startIndex = firstNonWs, ignoreCase = true)) {
                index = firstNonWs
            } else if (!finalizeIncompleteOpeningTag && firstNonWs < len &&
                isPartialPrefix(raw.substring(firstNonWs), OPEN_TAG)) {
                // Leading whitespace followed by a partial "<think" prefix at stream start — hold it
                return ThinkStreamState(reasoningContent = "", answerContent = "", isThinking = false)
            }

            while (index < len) {
                if (!inThink) {
                    val nextOpen = raw.indexOf(OPEN_TAG, startIndex = index, ignoreCase = true)
                    if (nextOpen == -1) {
                        val remaining = raw.substring(index)
                        // An incomplete opening candidate is withheld while
                        // streaming, but is literal answer text at finite EOF.
                        val partialLen = if (finalizeIncompleteOpeningTag) 0
                            else trailingPartialTagLength(remaining, OPEN_TAG)
                        if (partialLen > 0) {
                            answer.append(remaining, 0, remaining.length - partialLen)
                        } else {
                            answer.append(remaining)
                        }
                        break
                    } else {
                        if (nextOpen > index) {
                            answer.append(raw, index, nextOpen)
                        }
                        inThink = true
                        index = nextOpen + OPEN_TAG.length
                    }
                } else {
                    val nextClose = raw.indexOf(CLOSE_TAG, startIndex = index, ignoreCase = true)
                    if (nextClose == -1) {
                        val remaining = raw.substring(index)
                        val partialLen = trailingPartialTagLength(remaining, CLOSE_TAG)
                        if (partialLen > 0) {
                            reasoning.append(remaining, 0, remaining.length - partialLen)
                        } else {
                            reasoning.append(remaining)
                        }
                        break
                    } else {
                        if (nextClose > index) {
                            reasoning.append(raw, index, nextClose)
                        }
                        inThink = false
                        index = nextClose + CLOSE_TAG.length
                        // Skip single newline/whitespace immediately following </think> before answer
                        while (index < len && (raw[index] == '\n' || raw[index] == '\r')) {
                            index++
                        }
                    }
                }
            }

            val cleanReasoning = reasoning.toString().trim()
            val rawAnswer = answer.toString().trimStart('\r', '\n')
            val cleanAnswer = if (stripUntaggedMonologue) {
                filterUntaggedMonologue(rawAnswer)
            } else {
                rawAnswer
            }
            return ThinkStreamState(
                reasoningContent = cleanReasoning,
                answerContent = if (unwrapAnswerTag) unwrapAnswer(cleanAnswer) else cleanAnswer,
                isThinking = inThink
            )
        }

        private fun unwrapAnswer(text: String): String {
            val start = text.trimStart()
            if (isPartialPrefix(start, ANSWER_OPEN)) return ""
            if (!start.startsWith(ANSWER_OPEN, ignoreCase = true)) return text

            val end = start.indexOf(ANSWER_CLOSE, ANSWER_OPEN.length, ignoreCase = true)
            if (end >= 0) return start.substring(ANSWER_OPEN.length, end).trim()
            val partial = trailingPartialTagLength(start, ANSWER_CLOSE)
            return start.substring(ANSWER_OPEN.length, start.length - partial).trim()
        }

        private fun filterUntaggedMonologue(text: String): String {
            if (text.isBlank()) return text
            var remaining = text.trimStart()
            var changed = true
            while (changed && remaining.isNotEmpty()) {
                changed = false
                val lower = remaining.lowercase()
                if (MONOLOGUE_PREFIXES.any { lower.startsWith(it) }) {
                    // Strip up to newline or sentence-ending period followed by space/newline/Arabic
                    val nlIdx = remaining.indexOf('\n')
                    val dotIdx = remaining.indexOf(". ")
                    val cutIdx = when {
                        dotIdx in 0..220 && (nlIdx == -1 || dotIdx < nlIdx) -> dotIdx + 2
                        nlIdx >= 0 -> nlIdx + 1
                        else -> remaining.length
                    }
                    remaining = remaining.substring(cutIdx).trimStart()
                    changed = true
                }
            }
            return remaining
        }

        private fun isPartialPrefix(candidate: String, tag: String): Boolean {
            return candidate.isNotEmpty() && candidate.length < tag.length &&
                tag.regionMatches(0, candidate, 0, candidate.length, ignoreCase = true)
        }

        private fun trailingPartialTagLength(text: String, tag: String): Int {
            val maxCheck = minOf(text.length, tag.length - 1)
            for (len in maxCheck downTo 1) {
                if (text.regionMatches(text.length - len, tag, 0, len, ignoreCase = true)) {
                    return len
                }
            }
            return 0
        }
    }
}
