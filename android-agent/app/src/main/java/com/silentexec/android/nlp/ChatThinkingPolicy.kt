package com.silentexec.android.nlp

internal enum class ChatReplyCompletionKind {
    ANSWER,
    UNFINISHED_REASONING,
    NO_FINAL_ANSWER
}

internal data class ChatReplyCompletion(
    val kind: ChatReplyCompletionKind,
    val state: ThinkStreamState
)

/**
 * Captured once per admitted Chat request. Model preparation may outlive
 * a later setting change, so use the same policy for prompt, stream and finish.
 * Ara-Reason's existing answer/reasoning protocol remains mandatory.
 */
internal class ChatThinkingPolicy(
    requestedThinking: Boolean,
    private val araReasonProtocol: Boolean
) {
    val enableThinking: Boolean = requestedThinking || araReasonProtocol
    // Plain prose is always answer text: only explicit reasoning tags identify
    // a separate reasoning channel. Sentence-prefix heuristics corrupt answers.

    fun newParser(): ThinkStreamParser = ThinkStreamParser(
        stripUntaggedMonologue = false,
        unwrapAnswerTag = araReasonProtocol
    )

    fun visibleState(state: ThinkStreamState): ThinkStreamState =
        if (enableThinking) state
        else state.copy(reasoningContent = "", isThinking = false)

    fun finish(raw: String): ChatReplyCompletion {
        // Do not reparse with different defaults or fall back to raw thought
        // text. Incomplete reasoning or a blank answer is not a success.
        val parsed = ThinkStreamParser.parse(
            raw,
            stripUntaggedMonologue = false,
            unwrapAnswerTag = araReasonProtocol,
            finalizeIncompleteOpeningTag = !araReasonProtocol
        )
        val kind = when {
            parsed.isThinking -> ChatReplyCompletionKind.UNFINISHED_REASONING
            parsed.answerContent.isBlank() -> ChatReplyCompletionKind.NO_FINAL_ANSWER
            else -> ChatReplyCompletionKind.ANSWER
        }
        return ChatReplyCompletion(kind, visibleState(parsed).copy(isThinking = false))
    }
}
