package com.silentexec.android

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AttachmentExtractor
import com.silentexec.android.core.AttachmentKind
import com.silentexec.android.core.ChatAttachmentContext
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.ChatAttachmentHistory
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatMessage
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.ChatSession
import java.io.File
import java.util.Locale
import org.junit.Test

/** Real bundled ML Kit Latin OCR, isolated synthetic images and on-disk Chat evidence. */
class ChatImageOcrEvidenceFixtureTest {
    @Test
    fun actualLatinImageEvidenceSurvivesSourceDeletionAndRemainsLocal() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        check(InstrumentationRegistry.getArguments().getString("imageOcrFixture") == "true")
        fun offline() {
            check(checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
            check(SilentExecAccessibilityService.get() == null)
        }
        fun mark(value: String) {
            offline()
            inst.sendStatus(2, Bundle().apply { putString("image_ocr_evidence", value) })
        }
        offline()
        check(ChatHistoryStore.loadSessions(ctx).isEmpty()) { "Requires fresh disposable emulator history" }
        val image = File.createTempFile("synthetic-ocr-evidence-", ".png", ctx.cacheDir)
        val blank = File.createTempFile("synthetic-ocr-blank-", ".png", ctx.cacheDir)
        fun render(file: File, text: List<String>) {
            val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 64f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }
                text.forEachIndexed { index, line -> canvas.drawText(line, 64f, 124f + index * 126f, paint) }
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
        try {
            val primary = "ORANGE 7249"
            val reserve = "VIOLET 5813"
            render(image, listOf("SYNTHETIC INVENTORY", "PRIMARY CODE $primary", "RESERVE CODE $reserve", "QUANTITY 37 UNITS"))
            render(blank, emptyList())
            val attachment = AttachmentExtractor.extractImage(ctx, Uri.fromFile(image)).getOrThrow()
            check(attachment.kind == AttachmentKind.IMAGE && attachment.imageWidth == 1280 && attachment.imageHeight == 720)
            val normalized = attachment.extractedText.orEmpty().uppercase(Locale.ROOT).replace(Regex("\\s+"), " ")
            check(normalized.contains("PRIMARY CODE $primary") && normalized.contains("RESERVE CODE $reserve") &&
                normalized.contains("QUANTITY 37 UNITS")) { "Actual clean Latin OCR did not recover all locked identifiers" }
            check(!attachment.needsVisionModelFallback() && (attachment.imageBytes?.size ?: 0) > 0)
            mark("actual_clean_latin_image_three_fields")
            val evidence = ChatAttachmentContext.capture(listOf(attachment))
            check(evidence.items.size == 1 && evidence.items.single().image && !evidence.items.single().extractionFailed)
            val owner = ChatSession(id = "fixture-image-owner", messages = listOf(
                ChatMessage(role = ChatRole.USER, content = "Read image", attachmentNames = listOf(attachment.displayName),
                    attachmentEvidence = evidence),
                ChatMessage(role = ChatRole.ASSISTANT, content = "Synthetic initial response only")
            ))
            val other = ChatSession(id = "fixture-image-other", messages = listOf(
                ChatMessage(role = ChatRole.USER, content = "Unrelated conversation")
            ))
            ChatHistoryStore.saveSessions(ctx, listOf(owner, other))
            val bytes = File(ctx.filesDir, "chat_sessions.json").readText()
            check(!bytes.contains(image.absolutePath) && !bytes.contains("data:image/") &&
                !bytes.contains("imageBytes") && !bytes.contains("base64DataUrl") && !bytes.contains("uriString"))
            check(image.delete())
            val restored = ChatHistoryStore.loadSessions(ctx)
            val restoredOwner = restored.single { it.id == owner.id }
            val restoredOther = restored.single { it.id == other.id }
            val query = "What is the reserve code in the image?"
            val storedEvidence = checkNotNull(ChatAttachmentHistory.evidenceForQuery(restoredOwner.messages, query))
            val prompt = ChatAttachmentContext.render(query, storedEvidence, 4096, 512, 128)
            check(prompt.contains(reserve) && prompt.contains(primary) && prompt.endsWith(query) &&
                prompt.contains("ocr_text=\"only\"") && prompt.contains("Latin-script OCR text only") &&
                prompt.contains("no original image pixels"))
            mark("actual_image_evidence_after_disk_reload_and_removal")
            check(ChatAttachmentHistory.evidenceForQuery(restoredOther.messages, query) == null)
            check(ChatAttachmentHistory.remoteHistoryPrefix(restoredOwner.messages).isEmpty())
            mark("image_evidence_isolated_from_other_chat_and_remote_history")
            val empty = AttachmentExtractor.extractImage(ctx, Uri.fromFile(blank)).getOrThrow()
            check(empty.extractedText.isNullOrBlank() && empty.needsVisionModelFallback())
            val emptyPrompt = ChatAttachmentContext.render("Read blank", ChatAttachmentContext.capture(listOf(empty)), 4096)
            check(emptyPrompt.contains("No text detected by on-device OCR") && !emptyPrompt.contains(primary) &&
                !emptyPrompt.contains(reserve) && !empty.formattedSummary().contains("OCR extracted"))
            mark("blank_image_truthful_no_text_and_no_vision_claim")
        } finally {
            image.delete()
            blank.delete()
            ChatHistoryStore.saveSessions(ctx, emptyList())
            check(ChatHistoryStore.loadSessions(ctx).isEmpty())
        }
        mark("fresh_emulator_history_restored_offline")
    }
}
