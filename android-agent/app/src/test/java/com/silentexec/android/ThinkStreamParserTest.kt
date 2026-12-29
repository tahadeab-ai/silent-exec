package com.silentexec.android

import com.silentexec.android.nlp.ThinkStreamParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkStreamParserTest {

    @Test
    fun araReasonStreamsArabicThinkingAndUnwrapsOnlyItsAnswer() {
        val parser = ThinkStreamParser(unwrapAnswerTag = true)
        assertTrue(parser.feed("<think>نجمع العددين").isThinking)
        assertEquals("", parser.feed("</think>\n<ans").answerContent)
        assertEquals("٤", parser.feed("wer>٤</ans").answerContent)
        val final = parser.feed("wer>")
        assertEquals("نجمع العددين", final.reasoningContent)
        assertEquals("٤", final.answerContent)
        assertFalse(final.isThinking)
        assertEquals(final, ThinkStreamParser.parse(
            "<think>نجمع العددين</think><answer>٤</answer>", unwrapAnswerTag = true
        ))
        assertEquals("<answer>٤</answer>", ThinkStreamParser.parse("<answer>٤</answer>").answerContent)
        assertEquals("٤", ThinkStreamParser.parse("٤", unwrapAnswerTag = true).answerContent)
    }

    @Test
    fun testLeadingWhitespaceAndStreamingThinkSplit() {
        val parser = ThinkStreamParser()

        val s1 = parser.feed("\n<thi")
        assertEquals("", s1.reasoningContent)
        assertEquals("", s1.answerContent)
        assertFalse(s1.isThinking)

        val s2 = parser.feed("nk>\nAnalyzing step 1")
        assertEquals("Analyzing step 1", s2.reasoningContent)
        assertEquals("", s2.answerContent)
        assertTrue(s2.isThinking)

        val s3 = parser.feed(" and step 2.</thi")
        assertEquals("Analyzing step 1 and step 2.", s3.reasoningContent)
        assertEquals("", s3.answerContent)
        assertTrue(s3.isThinking)

        val s4 = parser.feed("nk>\nHello world!")
        assertEquals("Analyzing step 1 and step 2.", s4.reasoningContent)
        assertEquals("Hello world!", s4.answerContent)
        assertFalse(s4.isThinking)
    }

    @Test
    fun unicodeCaseVariantsNeverFlashPartialOpenOrCloseTags() {
        for (opening in listOf("<think>", "<THINK>", "<thınk>", "<thİnk>")) {
            for (closing in listOf("</think>", "</THINK>", "</thınk>", "</thİnk>")) {
                val parser = ThinkStreamParser()
                for (ch in opening) {
                    val state = parser.feed(ch.toString())
                    assertEquals("", state.answerContent)
                    assertEquals("", state.reasoningContent)
                }
                assertTrue(parser.currentState().isThinking)
                assertEquals("İ trace", parser.feed("İ trace").reasoningContent)
                for (ch in closing) {
                    val state = parser.feed(ch.toString())
                    assertEquals("", state.answerContent)
                    assertEquals("İ trace", state.reasoningContent)
                }
                assertFalse(parser.currentState().isThinking)
                assertEquals("جواب", parser.feed("جواب").answerContent)
            }
        }
        val parser = ThinkStreamParser()
        assertEquals("Hi ", parser.feed("Hi <thı").answerContent)
        assertTrue(parser.feed("nk>private").isThinking)
        assertEquals("Hi ", parser.currentState().answerContent)
        assertEquals("Hi answer", parser.feed("</thınk>answer").answerContent)
    }

    @Test
    fun testEmptyThinkBlockIsSuppressed() {
        val state = ThinkStreamParser.parse("\n<think>   \n  </think>\nFinal answer here.")
        assertEquals("", state.reasoningContent)
        assertEquals("Final answer here.", state.answerContent)
        assertFalse(state.isThinking)
    }

    @Test
    fun testPlainAnswerWithoutThinkTags() {
        val state = ThinkStreamParser.parse("2 + 2 = 4")
        assertEquals("", state.reasoningContent)
        assertEquals("2 + 2 = 4", state.answerContent)
        assertFalse(state.isThinking)
    }
}
