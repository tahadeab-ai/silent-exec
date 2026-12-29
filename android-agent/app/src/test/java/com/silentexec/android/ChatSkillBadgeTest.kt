package com.silentexec.android

import com.silentexec.android.ui.components.chatSkillBadgeText
import org.junit.Assert.*
import org.junit.Test

class ChatSkillBadgeTest {
    @Test fun extractionDoesNotClaimModelReadOrDuplicateCheckmarks() {
        assertEquals("Document text extracted: 33104 chars",
            chatSkillBadgeText("doc_analyst · Extracted 33104 chars ✓", false))
        assertEquals("نص المستند المستخرج: 33104 حرف",
            chatSkillBadgeText("doc_analyst · Read 33104 chars ✓", true))
        assertEquals("OCR text extracted: 72 chars",
            chatSkillBadgeText("vision_ocr · Extracted 72 chars ✓", false))
    }
    @Test fun onlyRealLocalResultsHaveLocalResultLabel() {
        assertEquals("Local result: Calculator", chatSkillBadgeText("math_evaluator", false))
        assertEquals("نتيجة محلية: محول الوحدات", chatSkillBadgeText("unit_convert", true))
        assertEquals("Recorded skill: vision_ocr", chatSkillBadgeText("vision_ocr", false))
        assertFalse(chatSkillBadgeText("web_search ✓", false).contains("✓"))
    }
}
