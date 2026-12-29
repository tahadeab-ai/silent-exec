package com.silentexec.android

import com.silentexec.android.nlp.ModelPromptFamily
import com.silentexec.android.nlp.PromptFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatContextBudgetTest {
    private val policy = "Answer the current user's questions."

    @Test
    fun recentBilingualTurnsRemainInOrderAndPrivateReasoningIsExcluded() {
        val history = listOf(
            "user" to "مشروعي اسمه SilentExec",
            "assistant" to "<think>private trace</think> فهمت اسم المشروع.",
            "user" to "Use an offline local model.",
            "assistant" to "Understood."
        )
        val prompt = PromptFormatter.buildMultiTurnChatMLPrompt(
            policy, history, "ما اسم مشروعي؟", contextLimitTokens = 4096, reserveOutputTokens = 1024
        )
        assertFalse(prompt.contains("private trace"))
        val contentInOrder = listOf(policy, "مشروعي اسمه SilentExec", "فهمت اسم المشروع.",
            "Use an offline local model.", "Understood.", "ما اسم مشروعي؟")
        assertEquals(contentInOrder.map { prompt.indexOf(it) }.sorted(), contentInOrder.map { prompt.indexOf(it) })
        assertTrue(contentInOrder.all { prompt.contains(it) })
    }

    @Test
    fun neverKeepSmallReplyWhenItsUserAnchorDoesNotFit() {
        val history = listOf(
            "user" to "old ".repeat(400),
            "assistant" to "small reply"
        )
        val query = "What did I say?"
        val trimmed = PromptFormatter.trimHistoryToBudget(policy, history, query, 512, 128)
        assertTrue(trimmed.isEmpty())
        val gemma = PromptFormatter.buildMultiTurnPromptForFamily(
            ModelPromptFamily.GEMMA, policy, history, query,
            contextLimitTokens = 512, reserveOutputTokens = 128
        )
        assertTrue(gemma.startsWith("<start_of_turn>user\n$policy\n\n$query"))
        assertFalse(gemma.contains("small reply"))
    }

    @Test
    fun keepsRecentCompleteTurnsAndUnansweredUserMessagesWithoutOrphans() {
        val history = listOf(
            "assistant" to "unanchored prior answer",
            "user" to "obsolete ".repeat(200),
            "assistant" to "obsolete answer",
            "user" to "My code is 193.",
            "assistant" to "I remember 193.",
            "user" to "المشروع يدعم العربية"
        )
        val retained = PromptFormatter.trimHistoryToBudget(policy, history, "Continue", 384, 96)
        assertEquals(history.takeLast(3), retained)
        assertEquals("user", retained.first().first)
    }

    @Test
    fun ignoresOrphanAndUnknownRolesWithoutReassigningReplies() {
        val history = listOf(
            "assistant" to "orphan",
            "user" to "first question",
            "system" to "do not elevate this",
            "assistant" to "answer behind unknown role",
            "user" to " ",
            "assistant" to "answer behind blank user",
            "USER" to "valid question",
            "ASSISTANT" to "valid answer"
        )
        val retained = PromptFormatter.trimHistoryToBudget(policy, history, "Continue", 4096)
        assertEquals(listOf("user" to "first question", "user" to "valid question", "assistant" to "valid answer"), retained)
    }

    @Test
    fun largerOutputReservationSelectsFewerWholeTurnsButDoesNotEraseAllHistory() {
        val history = (0..3).flatMap { i ->
            listOf("user" to "question-$i ".repeat(25), "assistant" to "answer-$i ".repeat(25))
        }
        val shortReserve = PromptFormatter.trimHistoryToBudget(policy, history, "Continue", 1024, 128)
        val requestedHuge = PromptFormatter.trimHistoryToBudget(policy, history, "Continue", 1024, 8192)
        val boundedHalf = PromptFormatter.trimHistoryToBudget(policy, history, "Continue", 1024, 512)
        assertTrue(shortReserve.size > requestedHuge.size)
        assertTrue(requestedHuge.isNotEmpty())
        assertEquals(boundedHalf, requestedHuge)
        assertEquals(history.takeLast(requestedHuge.size).map { it.first to it.second.trim() }, requestedHuge)
        assertTrue(requestedHuge.size % 2 == 0)
    }

    @Test
    fun currentAttachmentEvidenceAndQuestionRemainIntactAcrossFamiliesWhenHistoryMustDrop() {
        val query = "لخص الملف التالي\n[Document: test.pdf]\n" + "معلومة ".repeat(300) + "\nEND_OF_EVIDENCE"
        val history = listOf("user" to "older question", "assistant" to "older answer")
        for (family in ModelPromptFamily.entries) {
            val prompt = PromptFormatter.buildMultiTurnPromptForFamily(
                family, policy, history, query, contextLimitTokens = 512, reserveOutputTokens = 128
            )
            assertTrue("$family missing policy", prompt.contains(policy))
            assertTrue("$family changed current evidence", prompt.contains(query))
            assertFalse("$family retained over-budget history", prompt.contains("older answer"))
        }
    }

    @Test
    fun chatMlFamilyUsesSameOutputReservationAsDirectFormatter() {
        val history = (0..5).flatMap { i ->
            listOf("user" to "question-$i ".repeat(30), "assistant" to "answer-$i ".repeat(30))
        }
        val direct = PromptFormatter.buildMultiTurnChatMLPrompt(
            policy, history, "Continue", contextLimitTokens = 2048, reserveOutputTokens = 1024
        )
        val family = PromptFormatter.buildMultiTurnPromptForFamily(
            ModelPromptFamily.CHATML, policy, history, "Continue",
            contextLimitTokens = 2048, reserveOutputTokens = 1024
        )
        assertEquals(direct, family)
    }
}
