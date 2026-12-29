package com.silentexec.android

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AttachmentExtractor
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachment
import com.silentexec.android.nlp.CloudApiClient
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.io.RandomAccessFile
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentPayloadTest {
    @Test
    fun cloudWireBodyIncludesExtractedPdfTextAndSyntheticImageBytes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pdf = File.createTempFile("silentexec-wire-pdf-", ".pdf", context.cacheDir)
        val image = File.createTempFile("silentexec-wire-image-", ".png", context.cacheDir)
        val marker = "Fixture PDF verification code QZ-371"
        PDFBoxResourceLoader.init(context)
        try {
            PDDocument().use { document ->
                val page = PDPage()
                document.addPage(page)
                PDPageContentStream(document, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.newLineAtOffset(48f, 680f)
                    stream.showText(marker)
                    stream.endText()
                }
                document.save(pdf)
            }
            val fixture = Bitmap.createBitmap(40, 24, Bitmap.Config.ARGB_8888)
            try {
                fixture.eraseColor(Color.BLUE)
                image.outputStream().use { assertTrue(fixture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                fixture.recycle()
            }
            val document = AttachmentExtractor.extractDocument(context, Uri.fromFile(pdf)).getOrThrow()
            val photo = AttachmentExtractor.extractImage(context, Uri.fromFile(image)).getOrThrow()
            val question = "Read the code and describe the image."
            val prompt = AttachmentExtractor.buildPromptWithDocuments(question, listOf(document, photo),
                contextLimitTokens = 4096, supportsNativeVision = true)
            val dataUrl = checkNotNull(photo.base64DataUrl)
            val body = CloudApiClient(model = "fixture-no-provider").buildStreamingChatBody(
                listOf("user" to "Earlier turn", "assistant" to "Earlier answer", "user" to prompt),
                "Synthetic request", 0f, 64, listOf(dataUrl)
            )
            val messages = checkNotNull(body["messages"]).jsonArray
            assertEquals("Earlier turn", messages[1].jsonObject["content"]?.jsonPrimitive?.content)
            val parts = checkNotNull(messages.last().jsonObject["content"]).jsonArray
            assertEquals(listOf("text", "image_url"), parts.map { it.jsonObject["type"]?.jsonPrimitive?.content })
            val sentText = checkNotNull(parts[0].jsonObject["text"]).jsonPrimitive.content
            assertTrue(sentText.contains(marker) && sentText.endsWith(question))
            assertFalse(sentText.contains(pdf.absolutePath) || sentText.contains(image.absolutePath))
            val sentImage = parts[1].jsonObject["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            assertEquals(dataUrl, sentImage)
            assertTrue(dataUrl.startsWith("data:image/jpeg;base64,"))
            assertArrayEquals(checkNotNull(photo.imageBytes), Base64.decode(dataUrl.substringAfter(","), Base64.DEFAULT))
        } finally {
            pdf.delete()
            image.delete()
        }
    }

    @Test
    fun pdfExtractionBoundsTextAndReportsPageLimit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-pdf-fixture-", ".pdf", context.cacheDir)
        PDFBoxResourceLoader.init(context)
        try {
            PDDocument().use { document ->
                repeat(25) { index ->
                    val page = PDPage()
                    document.addPage(page)
                    if (index == 0 || index == 24) {
                        PDPageContentStream(document, page).use { pdf ->
                            pdf.beginText()
                            pdf.setFont(PDType1Font.HELVETICA, 12f)
                            pdf.newLineAtOffset(48f, 680f)
                            pdf.showText(if (index == 0) "Synthetic PDF fixture TOKEN-25 is intentionally longer" else "OUTSIDE-PAGE-MARKER")
                            pdf.endText()
                        }
                    }
                }
                document.save(file)
            }
            val extracted = AttachmentExtractor.extractDocument(context, Uri.fromFile(file), maxChars = 24).getOrThrow()
            val text = extracted.extractedText.orEmpty()
            assertTrue(text.startsWith("Synthetic PDF fixture"))
            assertTrue(text.contains("[Truncated to 24 chars"))
            assertTrue(text.contains("[Text extraction limited to the first 24 PDF pages]"))
            assertFalse(text.contains("OUTSIDE-PAGE-MARKER"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun mixedPdfOcrPreservesNativeTextAndReportsPagesWithoutText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-mixed-pdf-", ".pdf", context.cacheDir)
        PDFBoxResourceLoader.init(context)
        try {
            PDDocument().use { document ->
                repeat(12) { index ->
                    val page = PDPage()
                    document.addPage(page)
                    if (index == 0 || index == 10) {
                        PDPageContentStream(document, page).use { stream ->
                            stream.beginText()
                            stream.setFont(PDType1Font.HELVETICA, 12f)
                            stream.newLineAtOffset(48f, 680f)
                            if (index == 0) {
                                repeat(7) {
                                    stream.showText("Native introduction and selectable content")
                                    stream.newLineAtOffset(0f, -14f)
                                }
                            } else {
                                stream.showText("Native appendix after the OCR page budget")
                            }
                            stream.endText()
                        }
                    }
                }
                document.save(file)
            }
            var requestedPages = emptyList<Int>()
            val extracted = AttachmentExtractor.extractDocument(context, Uri.fromFile(file), 2000) { _, pages ->
                requestedPages = pages
                mapOf(1 to "Synthetic scanned marker", 8 to "Last eligible scan")
            }.getOrThrow()
            val text = extracted.extractedText.orEmpty()
            assertEquals((1..8).toList(), requestedPages)
            assertTrue(text.indexOf("Native introduction") in 0 until text.indexOf("[Page 2 · OCR]"))
            assertTrue(text.contains("Synthetic scanned marker"))
            assertTrue(text.contains("Some pages used Latin-script OCR; Arabic text may be missing or inaccurate"))
            assertTrue(text.indexOf("Last eligible scan") in 0 until text.indexOf("Native appendix"))
            assertTrue(text.contains("[Text unavailable or incomplete on PDF pages: 3, 4, 5, 6, 7, 8, 10, 12]"))
            assertEquals(null, extracted.extractionError)
        } finally {
            file.delete()
        }
    }

    @Test
    fun oversizedPdfIsRejectedBeforeParsing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-large-pdf-fixture-", ".pdf", context.cacheDir)
        try {
            RandomAccessFile(file, "rw").use { it.setLength(16L * 1024 * 1024 + 1) }
            val result = AttachmentExtractor.extractDocument(context, Uri.fromFile(file))
            assertTrue(result.isFailure)
            assertEquals("PDF exceeds the 16 MiB input limit", result.exceptionOrNull()?.message)
        } finally {
            file.delete()
        }
    }

    @Test
    fun sampledImageAttachmentRespectsOutputDimensions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-image-fixture-", ".png", context.cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.BLUE)
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
            val attachment = AttachmentExtractor.extractImage(context, Uri.fromFile(file), maxDimensionPx = 320).getOrThrow()
            assertEquals(AttachmentKind.IMAGE, attachment.kind)
            assertEquals(320, attachment.imageWidth)
            assertEquals(160, attachment.imageHeight)
            assertTrue(attachment.imageBytes?.isNotEmpty() == true)
            assertTrue(attachment.base64DataUrl?.startsWith("data:image/jpeg;base64,") == true)
        } finally {
            file.delete()
        }
    }

    @Test
    fun oversizedImageStreamIsRejectedBeforeDecode() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-large-image-fixture-", ".png", context.cacheDir)
        try {
            RandomAccessFile(file, "rw").use { it.setLength(16L * 1024 * 1024 + 1) }
            val result = AttachmentExtractor.extractImage(context, Uri.fromFile(file))
            assertTrue(result.isFailure)
            assertEquals("Image exceeds the 16 MiB input limit", result.exceptionOrNull()?.message)
        } finally {
            file.delete()
        }
    }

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
    fun extractedPdfSurvivesOwnedChatHistoryAndFeedsFollowupWithoutUriOrPixels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("silentexec-followup-", ".pdf", context.cacheDir)
        val marker = "Private synthetic follow-up marker DOC-9217"
        PDFBoxResourceLoader.init(context)
        try {
            PDDocument().use { pdf ->
                val page = PDPage()
                pdf.addPage(page)
                PDPageContentStream(pdf, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.newLineAtOffset(48f, 680f)
                    stream.showText(marker)
                    stream.endText()
                }
                pdf.save(file)
            }
            val attachment = AttachmentExtractor.extractDocument(context, Uri.fromFile(file)).getOrThrow()
            assertTrue(attachment.extractedText.orEmpty().contains(marker))
            val session = com.silentexec.android.ui.ChatSession(id = "synthetic-owned", messages = listOf(
                com.silentexec.android.ui.ChatMessage(
                    role = com.silentexec.android.ui.ChatRole.USER,
                    content = "اشرح الملف",
                    attachmentNames = listOf(attachment.displayName),
                    attachmentEvidence = com.silentexec.android.core.ChatAttachmentContext.capture(listOf(attachment))
                ),
                com.silentexec.android.ui.ChatMessage(
                    role = com.silentexec.android.ui.ChatRole.ASSISTANT, content = "شرح أولي"
                )
            ))
            val serializer = com.silentexec.android.ui.ChatSession.serializer()
            val encoded = kotlinx.serialization.json.Json.encodeToString(serializer, session)
            assertFalse(encoded.contains(file.absolutePath))
            // Simulate a reload from the app's serialized session DTO; the
            // original file can be removed without losing the extracted evidence.
            assertTrue(file.delete())
            val restored = kotlinx.serialization.json.Json.decodeFromString(serializer, encoded)
            val query = "هل تلخص لي الملف؟"
            val evidence = com.silentexec.android.ui.ChatAttachmentHistory.evidenceForQuery(restored.messages, query)
            val prompt = com.silentexec.android.core.ChatAttachmentContext.render(query, evidence, 4096, 512, 128)
            assertTrue(prompt.contains(marker))
            assertTrue(prompt.endsWith(query))
            assertTrue(com.silentexec.android.ui.ChatAttachmentHistory.remoteHistoryPrefix(restored.messages).isEmpty())
            // A newer shorter filename must not displace the older real PDF
            // when the complete longer name is explicitly requested after reload.
            val annual = restored.messages.first().copy(
                attachmentNames = listOf("annual-report.pdf"),
                attachmentEvidence = com.silentexec.android.core.ChatAttachmentContext.capture(
                    listOf(attachment.copy(displayName = "annual-report.pdf"))))
            val newer = com.silentexec.android.ui.ChatMessage(
                role = com.silentexec.android.ui.ChatRole.USER, content = "Read newer",
                attachmentNames = listOf("report.pdf"),
                attachmentEvidence = com.silentexec.android.core.ChatAttachmentContext.capture(
                    listOf(attachment.copy(displayName = "report.pdf", extractedText = "WRONG-NEWER-FIXTURE"))))
            val multiSession = restored.copy(messages = listOf(annual, restored.messages.last(), newer))
            val reloaded = kotlinx.serialization.json.Json.decodeFromString(serializer,
                kotlinx.serialization.json.Json.encodeToString(serializer, multiSession))
            val namedQuery = "Explain annual-report.pdf..."
            val namedEvidence = com.silentexec.android.ui.ChatAttachmentHistory.evidenceForQuery(reloaded.messages, namedQuery)
            val namedPrompt = com.silentexec.android.core.ChatAttachmentContext.render(namedQuery, namedEvidence, 4096)
            assertTrue(namedPrompt.contains(marker))
            assertFalse(namedPrompt.contains("WRONG-NEWER-FIXTURE"))
            assertEquals("WRONG-NEWER-FIXTURE",
                com.silentexec.android.ui.ChatAttachmentHistory.evidenceForQuery(
                    reloaded.messages, "Explain report.pdf")?.items?.single()?.text)
        } finally {
            file.delete()
        }
    }

    @Test
    fun arabicUtf8TextIsReadButBinaryIsNotMisreportedAsExtractedText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val textFile = File.createTempFile("silentexec-arabic-text-", ".txt", context.cacheDir)
        val binaryFile = File.createTempFile("silentexec-binary-", ".bin", context.cacheDir)
        try {
            val marker = "محتوى عربي تجريبي UTF8-42"
            textFile.writeText(marker, Charsets.UTF_8)
            assertEquals(marker, AttachmentExtractor.extractDocument(context, Uri.fromFile(textFile)).getOrThrow().extractedText)
            binaryFile.writeBytes(byteArrayOf(0, 1, 2, 3))
            assertTrue(AttachmentExtractor.extractDocument(context, Uri.fromFile(binaryFile)).isFailure)
            binaryFile.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
            assertTrue(AttachmentExtractor.extractDocument(context, Uri.fromFile(binaryFile)).isFailure)
        } finally {
            textFile.delete()
            binaryFile.delete()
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
