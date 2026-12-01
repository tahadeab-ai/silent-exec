package com.silentexec.android

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.Platform
import com.silentexec.android.exec.CompoundIntentGuard
import com.silentexec.android.nlp.PlanOrAction
import com.silentexec.android.nlp.PromptFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptFormatterTest {

    @Test
    fun testJsonWrappedInProseAndMarkdownFences() {
        val raw = """
            <think>User wants to open YouTube and search NLP.</think>
            Sure! Here is the next action to perform:
            ```json
            {
              "thought": "Open YouTube first",
              "action": "open_android_app",
              "target": "com.google.android.youtube",
              "platform": "android",
              "confidence": 0.96
            }
            ```
            Let me know once it loads.
            <|im_end|>
        """.trimIndent()

        val extracted = PromptFormatter.extractActionJson(raw)
        val parsed = PromptFormatter.parsePlanOrSingleAction(extracted)
        assertTrue(parsed is PlanOrAction.Action)
        val cmd = (parsed as PlanOrAction.Action).actionCommand
        assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
        assertEquals("com.google.android.youtube", cmd.target)
        assertEquals(Platform.ANDROID, cmd.platform)
        assertEquals(0.96, cmd.confidence, 0.001)
    }

    @Test
    fun testUnclosedThinkAndSelfHealingNonThinkingFallback() {
        val unclosed = "<think>Analyzing the current screen elements and planning..."
        val stripped = PromptFormatter.stripThinkBlocks(unclosed)
        assertEquals("", stripped.cleanContent)
        assertTrue(PromptFormatter.needsNonThinkingRetry(unclosed))

        val healingPrompt = PromptFormatter.buildSelfHealingPrompt(
            userGoal = "Open YouTube and search NLP",
            prunedUiTree = listOf("[0] button: Search [900,120]"),
            stepHistory = emptyList(),
            malformedOutput = unclosed
        )
        assertTrue(healingPrompt.contains("/no_think"))
        assertTrue(healingPrompt.contains("<|im_start|>assistant\n"))

        val nonThinkingPrompt = PromptFormatter.buildNonThinkingPrompt("Open YouTube")
        assertTrue(nonThinkingPrompt.contains("/no_think"))
        assertFalse(PromptFormatter.ACTION_COMMAND_GBNF.isBlank())
        assertTrue(PromptFormatter.ACTION_COMMAND_GBNF.contains("multi-step-plan"))
        assertTrue(PromptFormatter.ACTION_COMMAND_GBNF.contains("action-cmd"))
    }

    @Test
    fun testEnglishAndArabicYouTubeSearchPrompts() {
        val englishGoal = "Open YouTube and search NLP"
        val arabicGoal = "افتح اليوتيوب و ابحث عن nlp و افتح اول فيديو و اضغط لايك"

        val enPrompt = PromptFormatter.buildScreenAwarePrompt(
            userGoal = englishGoal,
            prunedUiTree = emptyList(),
            stepHistory = emptyList(),
            enableThinking = false
        )
        assertTrue(enPrompt.contains(englishGoal))
        assertTrue(enPrompt.contains("/no_think"))

        val arPrompt = PromptFormatter.buildScreenAwarePrompt(
            userGoal = arabicGoal,
            prunedUiTree = listOf("[0] button: بحث #search [950,150]"),
            stepHistory = emptyList(),
            enableThinking = false
        )
        assertTrue(arPrompt.contains(arabicGoal))
        assertTrue(arPrompt.contains("/no_think"))

        val arDecomposed = CompoundIntentGuard.decompose(arabicGoal)
        assertTrue(arDecomposed.isCompound)
        assertEquals(4, arDecomposed.steps.size)
        assertEquals(ActionType.OPEN_ANDROID_APP, arDecomposed.steps[0].actionHint?.action)
        assertEquals("com.google.android.youtube", arDecomposed.steps[0].actionHint?.target)

        val enDecomposed = CompoundIntentGuard.decompose(englishGoal)
        assertTrue(enDecomposed.isCompound)
        assertEquals(ActionType.OPEN_ANDROID_APP, enDecomposed.steps[0].actionHint?.action)
        assertEquals("com.google.android.youtube", enDecomposed.steps[0].actionHint?.target)

        val normalizedUrl = PromptFormatter.normalizeOpenUrlTarget("ابحث عن nlp", "Search YouTube for nlp")
        assertEquals("https://www.youtube.com/results?search_query=nlp", normalizedUrl)
    }
}
