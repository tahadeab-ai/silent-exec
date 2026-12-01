package com.silentexec.android.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.util.UUID

enum class AttachmentKind {
    DOCUMENT,
    IMAGE
}

data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val kind: AttachmentKind,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val extractedText: String? = null,
    val base64DataUrl: String? = null,
    val uriString: String? = null
) {
    fun formattedSummary(): String {
        val sizeKb = (sizeBytes / 1024L).coerceAtLeast(1L)
        return when (kind) {
            AttachmentKind.DOCUMENT -> {
                val chars = extractedText?.length ?: 0
                "$displayName (${sizeKb}KB · $chars chars)"
            }
            AttachmentKind.IMAGE -> "$displayName (${sizeKb}KB)"
        }
    }
}

object AttachmentExtractor {

    @Volatile
    private var pdfBoxInitialized = false

    private fun ensurePdfBox(context: Context) {
        if (!pdfBoxInitialized) {
            synchronized(this) {
                if (!pdfBoxInitialized) {
                    runCatching {
                        PDFBoxResourceLoader.init(context.applicationContext)
                        pdfBoxInitialized = true
                    }
                }
            }
        }
    }

    fun extractDocument(context: Context, uri: Uri, maxChars: Int = 120_000): Result<ChatAttachment> = runCatching {
        val resolver = context.contentResolver
        val (name, size) = queryDisplayNameAndSize(context, uri)
        val mime = resolver.getType(uri) ?: guessMimeFromName(name)
        val isPdf = mime.equals("application/pdf", ignoreCase = true) ||
            name.endsWith(".pdf", ignoreCase = true)

        val rawText = if (isPdf) {
            ensurePdfBox(context)
            resolver.openInputStream(uri)?.use { stream ->
                PDDocument.load(stream).use { doc ->
                    PDFTextStripper().getText(doc)
                }
            } ?: throw IllegalStateException("Unable to open PDF stream")
        } else {
            resolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                reader.readText()
            } ?: throw IllegalStateException("Unable to open document stream")
        }

        val cleaned = rawText.trim()
        val finalText = if (cleaned.length > maxChars) {
            cleaned.take(maxChars) + "\n\n[Truncated to ${maxChars} chars to fit context window]"
        } else {
            cleaned
        }

        ChatAttachment(
            kind = AttachmentKind.DOCUMENT,
            displayName = name,
            mimeType = mime,
            sizeBytes = size,
            extractedText = finalText,
            uriString = uri.toString()
        )
    }

    fun extractImage(context: Context, uri: Uri, maxDimensionPx: Int = 1280): Result<ChatAttachment> = runCatching {
        val resolver = context.contentResolver
        val (name, size) = queryDisplayNameAndSize(context, uri)
        val mime = resolver.getType(uri) ?: "image/jpeg"

        val original = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream)
        } ?: throw IllegalStateException("Unable to decode image")

        val scaled = scaleBitmapIfNeeded(original, maxDimensionPx)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (scaled !== original) scaled.recycle()
        original.recycle()

        val bytes = out.toByteArray()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val dataUrl = "data:image/jpeg;base64,$b64"

        ChatAttachment(
            kind = AttachmentKind.IMAGE,
            displayName = name,
            mimeType = mime,
            sizeBytes = size.coerceAtLeast(bytes.size.toLong()),
            base64DataUrl = dataUrl,
            uriString = uri.toString()
        )
    }

    /**
     * Builds the user prompt payload with attached document contents injected cleanly,
     * truncated proportionally to fit `contextLimitTokens`.
     */
    fun buildPromptWithDocuments(
        userText: String,
        attachments: List<ChatAttachment>,
        contextLimitTokens: Int
    ): String {
        val docs = attachments.filter { it.kind == AttachmentKind.DOCUMENT && !it.extractedText.isNullOrBlank() }
        if (docs.isEmpty()) return userText

        val maxDocChars = ((contextLimitTokens * 0.55) * 3.5).toInt().coerceIn(2000, 300_000)
        val perDocBudget = (maxDocChars / docs.size).coerceAtLeast(1000)

        val sb = StringBuilder()
        for (doc in docs) {
            val text = doc.extractedText.orEmpty()
            val snippet = if (text.length > perDocBudget) {
                text.take(perDocBudget) + "\n...[truncated]..."
            } else {
                text
            }
            sb.append("[Attached File: ").append(doc.displayName).append("]\n")
            sb.append("```\n").append(snippet).append("\n```\n\n")
        }
        sb.append(userText.trim())
        return sb.toString()
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= maxDim && h <= maxDim) return bitmap
        val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
        val newW = (w * ratio).toInt().coerceAtLeast(1)
        val newH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        return name to size
    }

    private fun guessMimeFromName(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".md") -> "text/markdown"
            lower.endsWith(".csv") -> "text/csv"
            else -> "text/plain"
        }
    }
}
