package com.silentexec.android

import com.silentexec.android.nlp.ChatReplyCompletionKind
import com.silentexec.android.nlp.ChatThinkingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatThinkingPolicyTest {
    @Test fun offUsesSameFilteringForStreamingAndFinalAndDoesNotExposeTaggedThought() {
        val policy = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = false)
        val parser = policy.newParser()
        val part = parser.feed("<think>reasoning")
        assertTrue(part.isThinking)
        assertFalse(policy.visibleState(part).isThinking)
        assertEquals("", policy.visibleState(part).reasoningContent)
        val raw = "<think>reasoning</think>The user asks what to do. مرحباً!"
        val stream = policy.visibleState(parser.feed("</think>The user asks what to do. مرحباً!"))
        val final = policy.finish(raw)
        assertEquals(ChatReplyCompletionKind.ANSWER, final.kind)
        assertEquals(stream, final.state)
        assertEquals("مرحباً!", final.state.answerContent.trim())
        assertEquals("", final.state.reasoningContent)
    }

    @Test fun thinkingOnRetainsExplicitReasoningAndFinalAnswer() {
        val policy = ChatThinkingPolicy(requestedThinking = true, araReasonProtocol = false)
        val final = policy.finish("<think>analysis</think>Final answer")
        assertTrue(policy.enableThinking)
        assertEquals(ChatReplyCompletionKind.ANSWER, final.kind)
        assertEquals("analysis", final.state.reasoningContent)
        assertEquals("Final answer", final.state.answerContent)
        assertFalse(final.state.isThinking)
    }

    @Test fun araReasonProtocolRemainsEnabledEvenWhenSettingIsOff() {
        val policy = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = true)
        assertTrue(policy.enableThinking)
        val final = policy.finish("<think>نجمع العددين</think><answer>٤</answer>")
        assertEquals(ChatReplyCompletionKind.ANSWER, final.kind)
        assertEquals("نجمع العددين", final.state.reasoningContent)
        assertEquals("٤", final.state.answerContent)
    }

    @Test fun unclosedThinkIsNotSuccessfulEvenWithPartialAnswer() {
        val on = ChatThinkingPolicy(requestedThinking = true, araReasonProtocol = false)
        val partial = on.finish("Partial answer<think>unfinished analysis")
        assertEquals(ChatReplyCompletionKind.UNFINISHED_REASONING, partial.kind)
        assertEquals("Partial answer", partial.state.answerContent)
        assertEquals("unfinished analysis", partial.state.reasoningContent)
        assertFalse(partial.state.isThinking)
        val off = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = false)
        assertEquals("", off.finish("<think>unfinished").state.reasoningContent)
        assertEquals(ChatReplyCompletionKind.UNFINISHED_REASONING, off.finish("<think>unfinished").kind)
    }

    @Test fun blankAndReasoningOnlyAreExplicitNoFinalAnswerWithoutRawFallback() {
        val off = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = false)
        for (raw in listOf("", " ", "<think>reasoning only</think>", "Let me craft an answer.")) {
            val result = off.finish(raw)
            assertEquals(ChatReplyCompletionKind.NO_FINAL_ANSWER, result.kind)
            assertTrue(result.state.answerContent.isBlank())
            assertTrue(result.state.reasoningContent.isBlank())
        }
        val on = ChatThinkingPolicy(requestedThinking = true, araReasonProtocol = false)
        val result = on.finish("<think>reasoning only</think>")
        assertEquals(ChatReplyCompletionKind.NO_FINAL_ANSWER, result.kind)
        assertEquals("reasoning only", result.state.reasoningContent)
    }

    @Test fun existingPolicyIsImmutableAcrossNewRequests() {
        var setting = false
        val first = ChatThinkingPolicy(setting, araReasonProtocol = false)
        setting = true
        val next = ChatThinkingPolicy(setting, araReasonProtocol = false)
        assertFalse(first.enableThinking)
        assertTrue(next.enableThinking)
        assertEquals("", first.finish("<think>trace</think>Answer").state.reasoningContent)
        assertEquals("trace", next.finish("<think>trace</think>Answer").state.reasoningContent)
    }
}
