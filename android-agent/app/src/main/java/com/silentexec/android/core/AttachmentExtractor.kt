package com.silentexec.android.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.Writer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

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
    val imageBytes: ByteArray? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val extractionError: String? = null,
    val uriString: String? = null
) {
    fun needsVisionModelFallback(supportsNativeVision: Boolean = false): Boolean {
        if (supportsNativeVision) return false
        val ocrLen = extractedText?.trim()?.length ?: 0
        if (ocrLen >= 20) return false
        return kind == AttachmentKind.IMAGE || mimeType.equals("application/pdf", ignoreCase = true)
    }

    fun formattedSummary(supportsNativeVision: Boolean = false): String {
        if (!extractionError.isNullOrBlank()) {
            return "❌ $displayName · $extractionError"
        }
        if (needsVisionModelFallback(supportsNativeVision)) {
            return "🖼️ $displayName · Image/scanned content — switch to Cloud Vision or LiteRT-LM Vision"
        }
        return when (kind) {
            AttachmentKind.DOCUMENT -> {
                val chars = extractedText?.length ?: 0
                val charLabel = if (chars >= 1000) {
                    String.format(Locale.US, "%.1fK", chars / 1000.0)
                } else {
                    "$chars"
                }
                "📄 $displayName · $charLabel chars ready ✓"
            }
            AttachmentKind.IMAGE -> {
                if (!extractedText.isNullOrBlank()) {
                    "🖼️ $displayName · OCR extracted ✓"
                } else {
                    "🖼️ $displayName · ${imageWidth}x${imageHeight}"
                }
            }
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

    fun shouldFallbackToPdfOcr(pdfBoxText: String): Boolean = pdfBoxText.trim().length < 200

    fun extractPdfWithOcrFallback(
        pdfBoxText: String,
        pageCount: Int,
        maxPages: Int = 8,
        renderPageOcr: (Int) -> String?
    ): String {
        val cleaned = pdfBoxText.trim()
        if (!shouldFallbackToPdfOcr(cleaned)) return cleaned
        val limit = minOf(pageCount.coerceAtLeast(0), maxPages.coerceAtLeast(0))
        if (limit == 0) return cleaned
        val ocrPages = mutableListOf<String>()
        for (i in 0 until limit) {
            val pageText = renderPageOcr(i)?.trim()
            if (!pageText.isNullOrBlank()) {
                ocrPages.add("[Page ${i + 1}]\n$pageText")
            }
        }
        return if (ocrPages.isNotEmpty()) ocrPages.joinToString("\n\n") else cleaned
    }

    private fun runMlKitOcr(bitmap: Bitmap): String? {
        return runCatching {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            try {
                Tasks.await(recognizer.process(inputImage), 8, TimeUnit.SECONDS)?.text?.trim()
            } finally {
                runCatching { recognizer.close() }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun extractScannedPdfOcr(context: Context, uri: Uri, pdfBoxText: String): String {
        if (!shouldFallbackToPdfOcr(pdfBoxText)) return pdfBoxText
        return runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                android.graphics.pdf.PdfRenderer(pfd).use { renderer ->
                    extractPdfWithOcrFallback(pdfBoxText, renderer.pageCount, maxPages = 8) { pageIdx ->
                        renderer.openPage(pageIdx).use { page ->
                            val w = (page.width * 2).coerceIn(400, 2048)
                            val h = (page.height * 2).coerceIn(400, 2800)
                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                bmp.eraseColor(android.graphics.Color.WHITE)
                                page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                runMlKitOcr(bmp)
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                }
            } ?: pdfBoxText
        }.getOrElse { pdfBoxText }
    }

    private const val MAX_PDF_INPUT_BYTES = 16L * 1024 * 1024
    private const val MAX_PDF_TEXT_PAGES = 24
    private const val MAX_PDF_SCRATCH_BYTES = 64L * 1024 * 1024

    private class TextOutputLimit : IOException()

    private fun collectPdfText(doc: PDDocument, limit: Int): Pair<String, Boolean> {
        val prefix = StringBuilder(minOf(limit + 1, 8192))
        val collector = object : Writer() {
            override fun write(chars: CharArray, offset: Int, length: Int) {
                val available = limit + 1 - prefix.length
                val count = minOf(length, available)
                if (count > 0) prefix.append(chars, offset, count)
                if (prefix.length > limit) throw TextOutputLimit()
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        var truncated = false
        try {
            PDFTextStripper().apply { endPage = MAX_PDF_TEXT_PAGES }.writeText(doc, collector)
        } catch (_: TextOutputLimit) {
            truncated = true
        }
        return prefix.toString() to truncated
    }

    private fun <T> useAttachmentSnapshot(
        context: Context, uri: Uri, maxBytes: Long, limitMessage: String, read: (File) -> T
    ): T {
        val snapshot = File.createTempFile("attachment-snapshot-", ".tmp", context.cacheDir)
        try {
            val source = context.contentResolver.openInputStream(uri) ?: error("Unable to open attachment")
            source.use { input ->
                snapshot.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var received = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(count > 0) { "Attachment stream made no progress" }
                        received += count
                        require(received <= maxBytes) { limitMessage }
                        output.write(buffer, 0, count)
                    }
                }
            }
            return read(snapshot)
        } finally {
            snapshot.delete()
        }
    }

    fun extractDocument(context: Context, uri: Uri, maxChars: Int = 120_000): Result<ChatAttachment> = runCatching {
        val limit = maxChars.coerceIn(1, 120_000)
        val resolver = context.contentResolver
        val (name, size) = queryDisplayNameAndSize(context, uri)
        val mime = resolver.getType(uri) ?: guessMimeFromName(name)
        val isPdf = mime.equals("application/pdf", ignoreCase = true) ||
            name.endsWith(".pdf", ignoreCase = true)

        var pdfPrefixClipped = false
        var pdfPageClipped = false
        val rawText = if (isPdf) {
            val limitMessage = "PDF exceeds the 16 MiB input limit"
            require(size <= MAX_PDF_INPUT_BYTES) { limitMessage }
            ensurePdfBox(context)
            useAttachmentSnapshot(context, uri, MAX_PDF_INPUT_BYTES, limitMessage) { snapshot ->
                val memory = MemoryUsageSetting.setupTempFileOnly(MAX_PDF_SCRATCH_BYTES).setTempDir(context.cacheDir)
                val pdfText = PDDocument.load(snapshot, memory).use { doc ->
                    pdfPageClipped = doc.numberOfPages > MAX_PDF_TEXT_PAGES
                    val (prefix, clipped) = collectPdfText(doc, limit)
                    pdfPrefixClipped = clipped
                    prefix
                }
                if (pdfPrefixClipped) pdfText else extractScannedPdfOcr(context, Uri.fromFile(snapshot), pdfText)
            }
        } else {
            resolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                val buffer = CharArray(minOf(8192, limit + 1))
                val prefix = StringBuilder(buffer.size)
                while (prefix.length <= limit) {
                    val count = reader.read(buffer, 0, minOf(buffer.size, limit + 1 - prefix.length))
                    if (count <= 0) break
                    prefix.append(buffer, 0, count)
                }
                prefix.toString()
            } ?: throw IllegalStateException("Unable to open document stream")
        }

        // For streams the sentinel character records overflow even if it is whitespace.
        val truncated = if (isPdf) pdfPrefixClipped || rawText.trim().length > limit else rawText.length > limit
        val cleaned = if (isPdf) rawText.trim().take(limit) else rawText.take(limit).trim()
        val finalText = buildString {
            append(cleaned)
            if (truncated) append("\n\n[Truncated to ${limit} chars to fit context window]")
            if (pdfPageClipped) append("\n\n[Text extraction limited to the first ${MAX_PDF_TEXT_PAGES} PDF pages]")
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

    private const val MAX_IMAGE_INPUT_BYTES = 16L * 1024 * 1024
    private const val MAX_IMAGE_SOURCE_PIXELS = 100_000_000L
    private const val MAX_IMAGE_SOURCE_EDGE = 32_768

    fun extractImage(context: Context, uri: Uri, maxDimensionPx: Int = 1280): Result<ChatAttachment> = runCatching {
        val resolver = context.contentResolver
        val (name, size) = queryDisplayNameAndSize(context, uri)
        val mime = resolver.getType(uri) ?: "image/jpeg"
        val target = maxDimensionPx.coerceIn(1, 1280)
        require(size <= MAX_IMAGE_INPUT_BYTES) { "Image exceeds the 16 MiB input limit" }

        // Inspect and decode the same bounded local snapshot, not two independent provider reads.
        val original = useAttachmentSnapshot(context, uri, MAX_IMAGE_INPUT_BYTES, "Image exceeds the 16 MiB input limit") { snapshot ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(snapshot.path, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            val longest = maxOf(width, height)
            require(width > 0 && height > 0) { "Unable to read image dimensions" }
            require(longest <= MAX_IMAGE_SOURCE_EDGE && width.toLong() * height <= MAX_IMAGE_SOURCE_PIXELS) {
                "Image dimensions exceed the supported limit"
            }

            var sample = 1
            while ((longest + sample - 1) / sample > target * 2) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(snapshot.path, options) ?: error("Unable to decode image")
        }

        try {
            val scaled = scaleBitmapIfNeeded(original, target)
            try {
                val ocrText = runMlKitOcr(scaled)
                val bytes = ByteArrayOutputStream().use { output ->
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, 85, output)) { "Unable to encode image" }
                    output.toByteArray()
                }
                ChatAttachment(
                    kind = AttachmentKind.IMAGE,
                    displayName = name,
                    mimeType = mime,
                    sizeBytes = size.coerceAtLeast(bytes.size.toLong()),
                    extractedText = ocrText,
                    base64DataUrl = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP),
                    imageBytes = bytes,
                    imageWidth = scaled.width,
                    imageHeight = scaled.height,
                    uriString = uri.toString()
                )
            } finally {
                if (scaled !== original) scaled.recycle()
            }
        } finally {
            original.recycle()
        }
    }

    /**
     * Builds the user prompt payload with attached document contents and (for non-vision models)
     * OCR-extracted image text injected cleanly in `<attached_document>` / `<attached_image>` tags.
     */
    fun buildPromptWithDocuments(
        userText: String,
        attachments: List<ChatAttachment>,
        contextLimitTokens: Int,
        supportsNativeVision: Boolean = false
    ): String {
        val docs = attachments.filter { it.kind == AttachmentKind.DOCUMENT && !it.extractedText.isNullOrBlank() }
        val imgs = attachments.filter { it.kind == AttachmentKind.IMAGE }
        if (docs.isEmpty() && (imgs.isEmpty() || supportsNativeVision)) return userText

        val maxDocChars = ((contextLimitTokens * 0.55) * 3.5).toInt().coerceIn(1800, 300_000)
        val perDocBudget = if (docs.isNotEmpty()) (maxDocChars / docs.size).coerceAtLeast(900) else maxDocChars

        val sb = StringBuilder()
        for (doc in docs) {
            val text = doc.extractedText.orEmpty()
            val snippet = if (text.length > perDocBudget) {
                val headLen = (perDocBudget * 0.65).toInt()
                val tailLen = (perDocBudget * 0.30).toInt()
                text.take(headLen) + "\n...[truncated middle]...\n" + text.takeLast(tailLen)
            } else {
                text
            }
            sb.append("<attached_document name=\"").append(doc.displayName).append("\">\n")
            sb.append(snippet).append("\n</attached_document>\n\n")
        }
        if (!supportsNativeVision) {
            for (img in imgs) {
                val ocr = img.extractedText.orEmpty()
                val escapedOcr = ocr.replace("\"", "'")
                sb.append("<attached_image name=\"").append(img.displayName)
                    .append("\" size=\"").append(img.imageWidth).append("x").append(img.imageHeight)
                    .append("\" ocr_text=\"").append(escapedOcr.take(1500)).append("\">\n")
                if (ocr.isBlank()) {
                    sb.append("[No text detected by on-device OCR. Switch to Cloud Vision or LiteRT-LM Vision for visual analysis.]\n")
                } else {
                    sb.append(ocr.take(2500)).append('\n')
                }
                sb.append("</attached_image>\n\n")
            }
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
