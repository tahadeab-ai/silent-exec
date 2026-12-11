package com.silentexec.android

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AttachmentExtractor
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachment
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentPayloadTest {
    @Test
    fun textFromAnAndroidFileReachesTheChatPayload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-attachment-", ".txt", context.cacheDir)
        try {
            val marker = "Fixture order code LAT-721"
            file.writeText(marker)
            val attachment = AttachmentExtractor.extractDocument(context, Uri.fromFile(file)).getOrThrow()
            assertEquals(AttachmentKind.DOCUMENT, attachment.kind)
            assertEquals(marker, attachment.extractedText)
            val question = "What is the fixture order code?"
            val payload = AttachmentExtractor.buildPromptWithDocuments(question, listOf(attachment), 4096)
            assertTrue(payload.contains("<attached_document"))
            assertTrue(payload.contains(marker))
            assertTrue(payload.endsWith(question))
            assertFalse(payload.contains(file.absolutePath))
        } finally {
            file.delete()
        }
    }

    @Test
    fun oversizedTextAttachmentKeepsOnlyTheBoundedPrefix() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-text-limit-", ".txt", context.cacheDir)
        try {
            val marker = "PREFIX-542"
            file.writeText(marker + " ".repeat(8192) + "OMITTED-TAIL")
            val text = AttachmentExtractor.extractDocument(context, Uri.fromFile(file), maxChars = 64)
                .getOrThrow().extractedText.orEmpty()
            assertTrue(text.startsWith(marker))
            assertTrue(text.contains("Truncated to 64 chars"))
            assertFalse(text.contains("OMITTED-TAIL"))
            assertTrue(text.length < 128)
        } finally {
            file.delete()
        }
    }

    @Test
    fun textOnlyImageHandlingDistinguishesOcrFromNativeVision() {
        val marker = "Synthetic OCR marker V-2041"
        val image = ChatAttachment(
            kind = AttachmentKind.IMAGE,
            displayName = "fixture.png",
            mimeType = "image/png",
            sizeBytes = 1024,
            imageWidth = 100,
            imageHeight = 100,
            extractedText = marker
        )
        val question = "Read the attached image"
        val textOnly = AttachmentExtractor.buildPromptWithDocuments(question, listOf(image), 4096)
        assertTrue(textOnly.contains("ocr_text"))
        assertTrue(textOnly.contains(marker))
        val noText = AttachmentExtractor.buildPromptWithDocuments(
            question, listOf(image.copy(extractedText = null)), 4096
        )
        assertTrue(noText.contains("No text detected"))
        val nativeVisionPrompt = AttachmentExtractor.buildPromptWithDocuments(
            question, listOf(image), 4096, supportsNativeVision = true
        )
        assertEquals(question, nativeVisionPrompt)
    }
}
