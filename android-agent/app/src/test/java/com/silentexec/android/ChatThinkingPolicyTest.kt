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
        assertEquals("The user asks what to do. مرحباً!", final.state.answerContent)
        assertEquals("", final.state.reasoningContent)
    }

    @Test fun legitimateUntaggedPrefixesRemainIntactInNormalMode() {
        val policy = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = false)
        val answers = listOf(
            "I need to restart my phone.",
            "I should restart my phone. Then try again.",
            "Let me answer that question.",
            "The user asks for a refund.",
            "I need to restart my phone.\nThen check Wi-Fi.",
            "أحتاج إلى إعادة تشغيل هاتفي."
        )
        for (answer in answers) {
            val parser = policy.newParser()
            var prefix = ""
            for (character in answer) {
                prefix += character
                val visible = policy.visibleState(parser.feed(character.toString()))
                assertEquals(prefix, visible.answerContent)
                assertTrue(visible.reasoningContent.isEmpty())
            }
            val final = policy.finish(answer)
            assertEquals(ChatReplyCompletionKind.ANSWER, final.kind)
            assertEquals(answer, final.state.answerContent)
            assertEquals(policy.visibleState(parser.currentState()), final.state)
        }
    }

    @Test fun taggedThoughtRemainsHiddenAcrossSplitTags() {
        val policy = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = false)
        val parser = policy.newParser()
        for (chunk in listOf("<thi", "nk>secret", " reasoning</thi", "nk>")) {
            val visible = policy.visibleState(parser.feed(chunk))
            assertEquals("", visible.answerContent)
            assertEquals("", visible.reasoningContent)
        }
        val answer = "I need to restart my phone."
        val visible = policy.visibleState(parser.feed(answer))
        assertEquals(answer, visible.answerContent)
        val final = policy.finish("<think>secret reasoning</think>" + answer)
        assertEquals(ChatReplyCompletionKind.ANSWER, final.kind)
        assertEquals(visible, final.state)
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
        for (raw in listOf("", " ", "<think>reasoning only</think>")) {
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

    @Test fun incompleteOpeningCandidatesAreLiteralOnlyAtNormalEndOfInput() {
        for (enabled in listOf(false, true)) {
            val policy = ChatThinkingPolicy(requestedThinking = enabled, araReasonProtocol = false)
            for (literal in listOf("<", "<t", "<th", "<thi", "<thin", "<think", "<THINK", "<thı", "<thİ", "<thınk")) {
                assertEquals("", policy.newParser().feed(literal).answerContent)
                assertEquals(ChatReplyCompletionKind.ANSWER, policy.finish(literal).kind)
                assertEquals(literal, policy.finish(literal).state.answerContent)
                assertEquals("value $literal", policy.finish("value $literal").state.answerContent)
                val completed = policy.finish("<think>secret</think>$literal")
                assertEquals(literal, completed.state.answerContent)
                assertEquals(if (enabled) "secret" else "", completed.state.reasoningContent)
            }
            val unclosed = policy.finish("<think>private</thi")
            assertEquals(ChatReplyCompletionKind.UNFINISHED_REASONING, unclosed.kind)
            assertTrue(unclosed.state.answerContent.isEmpty())
            assertEquals(if (enabled) "private" else "", unclosed.state.reasoningContent)
        }
        val ara = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = true)
        assertEquals(ChatReplyCompletionKind.NO_FINAL_ANSWER, ara.finish("<t").kind)
    }

    @Test fun unicodeCaseExpansionDoesNotShiftActualReasoningTagBoundaries() {
        val policy = ChatThinkingPolicy(requestedThinking = false, araReasonProtocol = false)
        val raw = "İstanbul <THINK>private İ trace</THINK>جواب"
        val final = policy.finish(raw)
        assertEquals(ChatReplyCompletionKind.ANSWER, final.kind)
        assertEquals("İstanbul جواب", final.state.answerContent)
        assertTrue(final.state.reasoningContent.isEmpty())
        val parser = policy.newParser()
        for (character in raw) parser.feed(character.toString())
        assertEquals(final.state, policy.visibleState(parser.currentState()))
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
