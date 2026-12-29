package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AttachmentExtractor
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachment
import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.ui.components.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V670Queue3FixesTest {

    @Test
    fun scannedPdfOcrFallback_triggersOnlyBelow200CharsAndCapsAt8Pages() {
        assertTrue(AttachmentExtractor.shouldFallbackToPdfOcr(""))
        assertTrue(AttachmentExtractor.shouldFallbackToPdfOcr("   \n  short  "))
        assertFalse(AttachmentExtractor.shouldFallbackToPdfOcr("A".repeat(200)))

        var pagesRendered = 0
        val ocrResult = AttachmentExtractor.extractPdfWithOcrFallback(
            pdfBoxText = "short",
            pageCount = 12,
            renderPageOcr = { pageIdx ->
                pagesRendered++
                "Page ${pageIdx + 1} transformer attention"
            }
        )
        assertEquals("Must cap scanned PDF OCR at 8 pages", 8, pagesRendered)
        assertTrue(ocrResult.contains("Page 1 transformer attention"))
        assertTrue(ocrResult.contains("Page 8 transformer attention"))

        var skippedPages = 0
        val richText = "Rich PDF text ".repeat(20)
        val noFallback = AttachmentExtractor.extractPdfWithOcrFallback(
            pdfBoxText = richText,
            pageCount = 5,
            renderPageOcr = {
                skippedPages++
                "should not run"
            }
        )
        assertEquals(0, skippedPages)
        assertEquals(richText.trim(), noFallback)
    }

    @Test
    fun nonTextImageWithTextOnlyLocalModel_reportsHonestVisionSwitchMessage() {
        val arabicImg = ChatAttachment(
            kind = AttachmentKind.IMAGE,
            displayName = "arabic_page.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 1024L,
            extractedText = "أ", // < 20 chars
            imageWidth = 800,
            imageHeight = 600
        )
        assertTrue(arabicImg.needsVisionModelFallback(supportsNativeVision = false))
        assertFalse(arabicImg.needsVisionModelFallback(supportsNativeVision = true))
        val summary = arabicImg.formattedSummary(supportsNativeVision = false)
        assertTrue(
            "Expected honest vision switch prompt, got: $summary",
            summary.contains("switch to Cloud Vision or LiteRT-LM Vision")
        )
    }

    @Test
    fun systemPrompt_includesAttachmentClauseAndRequiresTruthfulEvidence() {
        val sys = AppSettings.DEFAULT_CHAT_SYSTEM_PROMPT
        assertTrue(sys.contains("<attached_document>"))
        assertTrue(sys.contains("<attached_image>"))
        assertTrue(sys.contains("Use available attachment evidence directly"))
        assertTrue(sys.contains("unavailable content from successful extraction"))
    }

    @Test
    fun docAnalystBadge_showsReadNCharsOnlyWhenNonEmpty() {
        assertNull(SkillRegistry.formatDocAnalystBadge(0))
        assertNull(SkillRegistry.formatDocAnalystBadge(-5))
        assertEquals("doc_analyst · Extracted 1234 chars ✓", SkillRegistry.formatDocAnalystBadge(1234))

        val emptyDocSkill = SkillRegistry.detectAndRunChatSkill(
            userText = "summarize this",
            hasDocAttachment = true,
            docExtractedChars = 0
        )
        assertNull("Empty doc must not emit doc_analyst badge", emptyDocSkill)

        val validDocSkill = SkillRegistry.detectAndRunChatSkill(
            userText = "summarize this",
            hasDocAttachment = true,
            docExtractedChars = 4200
        )
        assertNotNull(validDocSkill)
        assertEquals("doc_analyst · Extracted 4200 chars ✓", validDocSkill!!.first)
    }

    @Test
    fun markdownTable_escapesCodePipes_computesSharedWidths_isolatesBidi_andSupportsCheckboxes() {
        val parsedRow = MarkdownParser.parseTableRow("| `a | b` | العربية (v1.0) |")
        assertEquals(listOf("`a | b`", "العربية (v1.0)"), parsedRow)

        val widths = MarkdownParser.computeTableColumnWidthsDp(
            headers = listOf("Col", "Description"),
            rows = listOf(listOf("1", "Long Arabic and English description text"))
        )
        assertEquals(2, widths.size)
        assertTrue("Column 2 must be wider than Column 1", widths[1] > widths[0])

        val isolated = MarkdownParser.isolateBidiRuns("النموذج Transformer (GPT-4) يعمل بسرعة")
        assertTrue(
            "Inline Latin/code run inside Arabic must be wrapped with LRI/PDI isolates",
            isolated.contains("\u2066") && isolated.contains("\u2069")
        )

        val checked = MarkdownParser.parseListLine("  - [x] Nested done item")
        assertNotNull(checked)
        assertEquals(1, checked!!.indentLevel)
        assertEquals(true, checked.isChecked)
        assertEquals("Nested done item", checked.content)

        val unchecked = MarkdownParser.parseListLine("- [ ] Top todo")
        assertNotNull(unchecked)
        assertEquals(0, unchecked!!.indentLevel)
        assertEquals(false, unchecked.isChecked)

        val chatComponentsFile = listOf(
            File("src/main/java/com/silentexec/android/ui/components/ChatComponents.kt"),
            File("app/src/main/java/com/silentexec/android/ui/components/ChatComponents.kt"),
            File("android-agent/app/src/main/java/com/silentexec/android/ui/components/ChatComponents.kt")
        ).firstOrNull { it.exists() } ?: error("Could not locate ChatComponents.kt")
        val src = chatComponentsFile.readText()
        assertTrue("Table cells must use TextDirection.ContentOrRtl", src.contains("TextDirection.ContentOrRtl"))
    }
}
