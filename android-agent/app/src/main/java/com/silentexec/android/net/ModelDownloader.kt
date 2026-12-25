package com.silentexec.android.net

import android.content.Context
import android.os.StatFs
import com.silentexec.android.core.ModelCatalog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class DownloadStatus {
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    COMPLETED,
    ERROR
}

data class DownloadState(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedMBps: Double,
    val etaSeconds: Long,
    val status: DownloadStatus
)

data class RemoteModelMetadata(
    val contentLength: Long,
    val eTag: String? = null,
    val acceptsRanges: Boolean = true
)

/**
 * In-App Model Downloader for SilentExec Android.
 * Streams GGUF weights and SHA256 checksums from GitHub Releases/HuggingFace into external filesDir/models/.
 * Supports HTTP HEAD preflight, StatFs free-space checks, and HTTP 206 byte-range continuation.
 */
class ModelDownloader(
    val modelsDir: File,
    private val freeSpaceProvider: (File) -> Long = { dir -> defaultAvailableBytes(dir) },
    private val headMetadataProvider: ((String) -> RemoteModelMetadata?)? = null
) {

    constructor(context: Context) : this(resolveModelsDir(context))

    companion object {
        const val DEFAULT_REPO = "tahadeab-ai/silent-exec"
        const val DEFAULT_TAG = "v0.1.0-model"
        const val DEFAULT_MODEL_FILENAME = "Qwen3.5-2B-Q4_K_M.gguf"
        const val BASE_RELEASE_URL = "https://github.com/tahadeab-ai/silent-exec/releases/download"
        const val STALE_PART_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        private val pinnedDownloads = ConcurrentHashMap.newKeySet<String>()

        fun resolveModelsDir(context: Context): File =
            resolveModelsDir(context.getExternalFilesDir(null), context.filesDir)

        fun resolveModelsDir(externalFilesDir: File?, filesDir: File): File =
            File(externalFilesDir ?: filesDir, "models").apply {
                if (!exists()) mkdirs()
            }

        fun migrateLegacyModels(legacyDir: File, targetDir: File): List<File> {
            if (!legacyDir.exists() || legacyDir.absolutePath == targetDir.absolutePath) {
                return emptyList()
            }
            if (!targetDir.exists()) {
                targetDir.mkdirs()
            }
            val migrated = mutableListOf<File>()
            val candidates = legacyDir.listFiles { file ->
                file.isFile && (
                    file.extension.equals("gguf", ignoreCase = true) ||
                        file.extension.equals("litertlm", ignoreCase = true)
                    )
            } ?: return emptyList()

            for (src in candidates) {
                val dest = File(targetDir, src.name)
                if (dest.exists() && dest.length() > 0L) continue
                val moved = src.renameTo(dest) || runCatching {
                    src.inputStream().use { input ->
                        dest.outputStream().use { output -> input.copyTo(output) }
                    }
                    src.delete()
                    true
                }.getOrDefault(false)
                if (moved && dest.exists()) {
                    migrated.add(dest)
                    runCatching {
                        com.silentexec.android.core.CrashDiagnosticStore.recordEvent(
                            "MODEL_MIGRATION",
                            "Migrated ${src.name} from ${legacyDir.absolutePath} to ${targetDir.absolutePath}"
                        )
                    }
                }
            }
            return migrated
        }

        private fun defaultAvailableBytes(dir: File): Long {
            val target = if (dir.exists()) dir else (dir.parentFile ?: dir)
            return runCatching {
                StatFs(target.absolutePath).availableBytes
            }.getOrElse {
                target.usableSpace
            }
        }
    }

    private val pauseFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    init {
        if (!modelsDir.exists()) {
            modelsDir.mkdirs()
        }
    }

    fun pause(id: String) {
        pauseFlags.computeIfAbsent(id) { AtomicBoolean(false) }.set(true)
    }

    fun resume(id: String) {
        pauseFlags.computeIfAbsent(id) { AtomicBoolean(false) }.set(false)
        cancelFlags.computeIfAbsent(id) { AtomicBoolean(false) }.set(false)
    }

    fun cancel(id: String) {
        cancelFlags.computeIfAbsent(id) { AtomicBoolean(false) }.set(true)
    }

    fun isPaused(id: String): Boolean = pauseFlags[id]?.get() == true
    fun isCancelled(id: String): Boolean = cancelFlags[id]?.get() == true

    /**
     * Resolves the target model file handle.
     */
    fun getModelFile(filename: String = DEFAULT_MODEL_FILENAME): File {
        return File(modelsDir, filename)
    }

    /**
     * Checks if the model file already exists on device.
     */
    fun isModelDownloaded(filename: String = DEFAULT_MODEL_FILENAME): Boolean {
        val file = getModelFile(filename)
        return file.exists() && file.length() > 0
    }

    fun listDownloadedModels(): List<File> {
        val root = runCatching { modelsDir.canonicalFile }.getOrNull() ?: return emptyList()
        return root.listFiles()?.filter { file ->
            supportedLocalModelFilename(file.name) && !Files.isSymbolicLink(file.toPath()) &&
                file.isFile && file.length() > 0L &&
                runCatching { file.canonicalFile.parentFile == root }.getOrDefault(false)
        }?.sortedBy { it.name } ?: emptyList()
    }

    fun deleteModel(filename: String): Boolean {
        val file = getModelFile(filename)
        return if (file.exists()) file.delete() else false
    }

    /**
     * Computes the SHA-256 hex digest of a given file.
     */
    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buffer = ByteArray(65536)
            var bytesRead: Int
            while (fis.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Parses the SHA256SUMS.txt format to extract the expected hash for a given filename.
     */
    fun parseExpectedSha256(checksumsContent: String, targetFilename: String): String? {
        for (line in checksumsContent.lines()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val hash = parts[0]
                val name = parts[1].trimStart('*')
                if (name.equals(targetFilename, ignoreCase = true) || name.endsWith("/$targetFilename")) {
                    return hash.lowercase()
                }
            }
        }
        return null
    }

    /**
     * Verifies that the file matches the expected SHA-256 digest.
     */
    fun verifySha256(file: File, expectedSha256: String): Boolean {
        if (!file.exists()) return false
        val actual = computeSha256(file)
        return actual.equals(expectedSha256.trim(), ignoreCase = true)
    }

    /**
     * Downloads and verifies the model synchronously, supporting HTTP byte-range continuation (Range: bytes=X-).
     * Reports detailed DownloadState and supports Pause/Resume/Cancel via thread-safe flags.
     */
    fun downloadModelBlocking(
        tag: String = DEFAULT_TAG,
        filename: String = DEFAULT_MODEL_FILENAME,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = downloadModelWithState(tag, filename) { state ->
        if (state.totalBytes > 0) {
            val percent = ((state.downloadedBytes * 100) / state.totalBytes).toInt().coerceIn(0, 100)
            onProgress(percent)
        }
    }

    fun downloadModelWithState(
        tag: String = DEFAULT_TAG,
        filename: String = DEFAULT_MODEL_FILENAME,
        onStateUpdate: (DownloadState) -> Unit = {}
    ): Result<File> {
        val targetFile = getModelFile(filename)
        val partFile = File(modelsDir, "$filename.part")
        val downloadId = filename

        val pauseFlag = pauseFlags.computeIfAbsent(downloadId) { AtomicBoolean(false) }
        val cancelFlag = cancelFlags.computeIfAbsent(downloadId) { AtomicBoolean(false) }
        pauseFlag.set(false)
        cancelFlag.set(false)

        return runCatching {
            val releaseUrl = "$BASE_RELEASE_URL/$tag"

            // 1. Fetch and parse SHA256SUMS.txt
            val checksumsUrl = "$releaseUrl/SHA256SUMS.txt"
            val checksumsText = fetchString(checksumsUrl)
            val expectedHash = parseExpectedSha256(checksumsText, filename)
                ?: throw IllegalStateException("Filename '$filename' not found in release checksums at $checksumsUrl")

            // 2. Check if already exists and matches hash
            if (targetFile.exists() && verifySha256(targetFile, expectedHash)) {
                val size = targetFile.length()
                onStateUpdate(DownloadState(size, size, 0.0, 0, DownloadStatus.COMPLETED))
                return@runCatching targetFile
            }

            // 3. Resumable range continuation
            val fileUrl = "$releaseUrl/$filename"
            val headLen = fetchHeadMetadata(fileUrl)?.contentLength ?: 0L
            downloadResumableFile(fileUrl, partFile, headLen, downloadId, pauseFlag, cancelFlag, onStateUpdate)

            // 4. Verify SHA-256 of downloaded .part file
            onStateUpdate(DownloadState(partFile.length(), partFile.length(), 0.0, 0, DownloadStatus.VERIFYING))
            if (!verifySha256(partFile, expectedHash)) {
                val computed = computeSha256(partFile)
                partFile.delete()
                throw IllegalStateException("SHA256 verification failed for $filename: expected $expectedHash, got $computed")
            }

            // 5. Atomically rename .part to target filename
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!partFile.renameTo(targetFile)) {
                throw IllegalStateException("Failed to rename ${partFile.name} to ${targetFile.name}")
            }

            val finalSize = targetFile.length()
            onStateUpdate(DownloadState(finalSize, finalSize, 0.0, 0, DownloadStatus.COMPLETED))
            targetFile
        }
    }

    fun downloadModelItem(
        item: ModelReleaseItem,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = downloadModelItemWithState(item) { state ->
        if (state.totalBytes > 0) {
            val percent = ((state.downloadedBytes * 100) / state.totalBytes).toInt().coerceIn(0, 100)
            onProgress(percent)
        }
    }

    fun cleanupStalePartFiles(
        maxAgeMs: Long = STALE_PART_MAX_AGE_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        var removed = 0
        modelsDir.listFiles { file ->
            file.isFile && file.name.endsWith(".part", ignoreCase = true)
        }?.forEach { part ->
            if (nowMs - part.lastModified() > maxAgeMs) {
                if (part.delete()) {
                    File(modelsDir, "${part.name.removeSuffix(".part")}.etag").delete()
                    removed++
                }
            }
        }
        return removed
    }

    fun fetchHeadMetadata(fileUrl: String): RemoteModelMetadata? {
        return runCatching {
            var currentUrl = fileUrl
            var hops = 0
            while (hops < 5) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    connectTimeout = 15000
                    readTimeout = 15000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == 307 || code == 308
                ) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrBlank()) return null
                    currentUrl = loc
                    hops++
                    continue
                }
                val length = conn.contentLengthLong
                val eTag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                val acceptRanges = conn.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) ?: true
                conn.disconnect()
                return if (code in 200..299) {
                    RemoteModelMetadata(contentLength = length, eTag = eTag, acceptsRanges = acceptRanges)
                } else {
                    null
                }
            }
            null
        }.getOrNull()
    }

    /** Publish a named Ara-Reason import only after copying and checking a private staging file. */
    fun importAraReasonModel(filename: String, isCancelled: () -> Boolean = { false }, openInput: () -> InputStream): File {
        require(filename == File(filename).name && ModelCatalog.isAraReasonGguf(filename))
        val target = getModelFile(filename)
        val key = target.absolutePath
        check(pinnedDownloads.add(key)) { "Model write already in progress: $filename" }
        try {
            requireModelImportActive(isCancelled)
            check(!target.exists()) { "Model already installed: $filename. Import under a different Ara-Reason filename." }
            val staged = File.createTempFile("ara-reason-import-", ".part", modelsDir)
            try {
                cancellableModelInput(openInput(), isCancelled).use { input ->
                    staged.outputStream().use { output -> input.copyTo(output); output.fd.sync() }
                }
                requireModelImportActive(isCancelled)
                validateAraReasonStagedImport(staged, filename, isCancelled)
                requireModelImportActive(isCancelled)
                check(!target.exists()) { "Model already installed: $filename" }
                Files.move(staged.toPath(), target.toPath()) // Same directory, no replacement.
                return target
            } finally {
                if (staged.exists() && !staged.delete()) throw ModelImportCleanupException()
            }
        } finally {
            pinnedDownloads.remove(key)
        }
    }

    /** Provider transfer already returned; checks occur before acquiring the install lease. */
    internal fun validateAraReasonStagedImport(staged: File, filename: String, isCancelled: () -> Boolean) {
        requireModelImportActive(isCancelled)
        require(ModelCatalog.isAraReasonGguf(filename))
        val isGguf = staged.inputStream().buffered().use { input ->
            input.read() == 0x47 && input.read() == 0x47 && input.read() == 0x55 && input.read() == 0x46
        }
        require(isGguf) { "Invalid GGUF file: $filename" }
        if (filename.equals(ModelCatalog.ARA_REASON_FILENAME, ignoreCase = true)) {
            val catalog = ModelCatalog.ENTRIES.single { it.filename == ModelCatalog.ARA_REASON_FILENAME }
            require(staged.length() == catalog.sizeBytes &&
                computeSha256(staged).equals(catalog.expectedSha256, ignoreCase = true)
            ) { "Imported file does not match the catalog size and SHA-256: $filename" }
        }
        requireModelImportActive(isCancelled)
    }

    /** Short install only; the caller owns the real worker lease. */
    internal fun publishPreparedImport(staged: StagedModelImport, isCancelled: () -> Boolean): File {
        val key = getModelFile(staged.filename).absolutePath
        check(pinnedDownloads.add(key)) { "Model write already in progress" }
        try {
            return publishStagedModelImport(modelsDir, staged, isCancelled)
        } finally {
            pinnedDownloads.remove(key)
        }
    }

    fun isPinnedDownloadInProgress(filename: String): Boolean =
        getModelFile(filename).absolutePath in pinnedDownloads

    fun downloadModelItemWithState(
        item: ModelReleaseItem,
        onStateUpdate: (DownloadState) -> Unit = {}
    ): Result<File> = downloadModelItemControlled(item, resetFlags = true, onStateUpdate = onStateUpdate)

    // The retained session initializes flags before dispatch, so a control
    // click between admission and actual worker entry is never overwritten.
    internal fun downloadPreparedModelItemWithState(
        item: ModelReleaseItem,
        onStateUpdate: (DownloadState) -> Unit = {}
    ): Result<File> = downloadModelItemControlled(item, resetFlags = false, onStateUpdate = onStateUpdate)

    private fun downloadModelItemControlled(
        item: ModelReleaseItem,
        resetFlags: Boolean,
        onStateUpdate: (DownloadState) -> Unit
    ): Result<File> {
        if (item.expectedSha256 == null) return downloadModelItemInternal(item, resetFlags, onStateUpdate)
        val key = getModelFile(item.filename).absolutePath
        if (!pinnedDownloads.add(key)) {
            return Result.failure(IllegalStateException("Model download already in progress: ${item.filename}"))
        }
        return try {
            downloadModelItemInternal(item, resetFlags, onStateUpdate)
        } finally {
            pinnedDownloads.remove(key)
        }
    }

    private fun downloadModelItemInternal(
        item: ModelReleaseItem,
        resetFlags: Boolean,
        onStateUpdate: (DownloadState) -> Unit
    ): Result<File> {
        val targetFile = getModelFile(item.filename)
        val partFile = File(modelsDir, "${item.filename}.part")
        val etagFile = File(modelsDir, "${item.filename}.etag")
        val downloadId = item.filename

        val pauseFlag = pauseFlags.computeIfAbsent(downloadId) { AtomicBoolean(false) }
        val cancelFlag = cancelFlags.computeIfAbsent(downloadId) { AtomicBoolean(false) }
        if (resetFlags) {
            pauseFlag.set(false)
            cancelFlag.set(false)
        }
        fun checkControl() {
            check(!cancelFlag.get()) { "Download cancelled by user" }
            check(!pauseFlag.get()) { "Download paused by user" }
        }

        return runCatching {
            checkControl()
            cleanupStalePartFiles()

            val pinnedHash = item.expectedSha256
            val expectedHash: String? = pinnedHash ?: item.checksumsUrl?.let { cUrl ->
                runCatching {
                    val content = fetchString(cUrl)
                    parseExpectedSha256(content, item.filename)
                }.getOrNull()
            }

            val remoteMeta = headMetadataProvider?.invoke(item.downloadUrl) ?: fetchHeadMetadata(item.downloadUrl)
            val remoteSize = remoteMeta?.contentLength?.takeIf { it > 0L } ?: 0L
            val authoritativeSize = if (pinnedHash != null) item.sizeBytes else remoteSize

            if (expectedHash != null && targetFile.exists() &&
                (pinnedHash == null || targetFile.length() == authoritativeSize) &&
                verifySha256(targetFile, expectedHash)
            ) {
                checkControl()
                val size = targetFile.length()
                onStateUpdate(DownloadState(size, size, 0.0, 0, DownloadStatus.COMPLETED))
                return@runCatching targetFile
            }
            if (expectedHash == null && targetFile.exists() && targetFile.length() > 0L) {
                val matchesHead = authoritativeSize <= 0L || targetFile.length() == authoritativeSize
                if (matchesHead) {
                    checkControl()
                    val size = targetFile.length()
                    onStateUpdate(DownloadState(size, size, 0.0, 0, DownloadStatus.COMPLETED))
                    return@runCatching targetFile
                }
            }

            checkControl()
            if (pinnedHash != null && remoteSize > 0L && remoteSize != authoritativeSize) {
                throw IllegalStateException("Published size changed for ${item.filename}: expected $authoritativeSize bytes, got $remoteSize bytes")
            }

            // If remote ETag changed since the partial file was started, reset .part cleanly
            val remoteETag = remoteMeta?.eTag
            if (remoteETag != null && partFile.exists()) {
                val savedETag = if (etagFile.exists()) etagFile.readText().trim() else null
                if (savedETag != null && savedETag != remoteETag) {
                    partFile.delete()
                }
            }
            if (remoteETag != null) {
                runCatching { etagFile.writeText(remoteETag) }
            }

            // StatFs free-space check (+10% safety margin)
            val plannedSize = if (authoritativeSize > 0L) authoritativeSize else item.sizeBytes.coerceAtLeast(0L)
            val existingPartBytes = if (partFile.exists()) partFile.length() else 0L
            val remainingBytes = (plannedSize - existingPartBytes).coerceAtLeast(0L)
            if (remainingBytes > 0L) {
                val requiredWithMargin = (remainingBytes * 1.10).toLong()
                val availableBytes = freeSpaceProvider(modelsDir)
                if (availableBytes in 0 until requiredWithMargin) {
                    throw IllegalStateException(
                        "Insufficient storage space for ${item.filename}: need ${requiredWithMargin / (1024 * 1024)} MB free (+10% margin), available ${availableBytes / (1024 * 1024)} MB"
                    )
                }
            }

            downloadResumableFile(
                fileUrl = item.downloadUrl,
                partFile = partFile,
                expectedLength = authoritativeSize,
                downloadId = downloadId,
                pauseFlag = pauseFlag,
                cancelFlag = cancelFlag,
                onStateUpdate = onStateUpdate
            )

            if (expectedHash != null) {
                onStateUpdate(DownloadState(partFile.length(), partFile.length(), 0.0, 0, DownloadStatus.VERIFYING))
                val computed = computeSha256(partFile)
                checkControl()
                if (!computed.equals(expectedHash.trim(), ignoreCase = true) ||
                    (pinnedHash != null && partFile.length() != authoritativeSize)
                ) {
                    partFile.delete()
                    throw IllegalStateException("SHA256 mismatch for ${item.filename}: expected $expectedHash, got $computed")
                }
            } else if (authoritativeSize > 0L) {
                onStateUpdate(DownloadState(partFile.length(), authoritativeSize, 0.0, 0, DownloadStatus.VERIFYING))
                if (partFile.length() != authoritativeSize) {
                    val actualSize = partFile.length()
                    partFile.delete()
                    throw IllegalStateException("File size mismatch for ${item.filename}: expected $authoritativeSize bytes, got $actualSize bytes")
                }
            }

            checkControl()
            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!partFile.renameTo(targetFile)) {
                throw IllegalStateException("Failed to rename ${partFile.name} to ${targetFile.name}")
            }
            etagFile.delete()

            val finalSize = targetFile.length()
            onStateUpdate(DownloadState(finalSize, finalSize, 0.0, 0, DownloadStatus.COMPLETED))
            targetFile
        }
    }

    private fun downloadResumableFile(
        fileUrl: String,
        partFile: File,
        expectedLength: Long,
        downloadId: String,
        pauseFlag: AtomicBoolean,
        cancelFlag: AtomicBoolean,
        onStateUpdate: (DownloadState) -> Unit
    ) {
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (expectedLength > 0L && existingBytes == expectedLength) {
            return
        }

        var currentUrl = fileUrl
        var connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = false
            if (existingBytes > 0) {
                setRequestProperty("Range", "bytes=$existingBytes-")
            }
        }

        var responseCode = connection.responseCode
        var hops = 0
        while (hops < 5 && (responseCode == HttpURLConnection.HTTP_MOVED_TEMP || responseCode == HttpURLConnection.HTTP_MOVED_PERM || responseCode == 307 || responseCode == 308)) {
            val redirectUrl = connection.getHeaderField("Location")
            connection.disconnect()
            if (redirectUrl.isNullOrEmpty()) break
            currentUrl = redirectUrl
            connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                if (existingBytes > 0) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            responseCode = connection.responseCode
            hops++
        }

        val isPartial = (responseCode == HttpURLConnection.HTTP_PARTIAL) // 206
        val appendMode = isPartial && existingBytes > 0

        if (responseCode !in 200..299) {
            throw IllegalStateException("Failed to download model: HTTP $responseCode from $fileUrl")
        }

        val contentLength = connection.contentLengthLong
        val totalBytes = when {
            isPartial && contentLength > 0 -> existingBytes + contentLength
            contentLength > 0 -> contentLength
            expectedLength > 0 -> expectedLength
            else -> existingBytes
        }

        var downloadedBytes = if (appendMode) existingBytes else 0L
        if (!appendMode && existingBytes > 0) {
            partFile.delete()
        }

        val startTime = System.currentTimeMillis()
        var lastCalcTime = startTime
        var lastCalcBytes = downloadedBytes

        val output = RandomAccessFile(partFile, "rw")
        if (appendMode) {
            output.seek(existingBytes)
        } else {
            output.setLength(0)
        }

        connection.inputStream.use { input ->
            output.use { raf ->
                val buffer = ByteArray(65536)
                var bytesRead: Int

                while (input.read(buffer).also { bytesRead = it } != -1) {
                    if (cancelFlag.get()) {
                        onStateUpdate(DownloadState(downloadedBytes, totalBytes, 0.0, 0, DownloadStatus.ERROR))
                        throw IllegalStateException("Download cancelled by user")
                    }
                    if (pauseFlag.get()) {
                        onStateUpdate(DownloadState(downloadedBytes, totalBytes, 0.0, 0, DownloadStatus.PAUSED))
                        throw IllegalStateException("Download paused by user")
                    }

                    raf.write(buffer, 0, bytesRead)
                    downloadedBytes += bytesRead

                    val now = System.currentTimeMillis()
                    val timeDiff = now - lastCalcTime
                    if (timeDiff >= 500) {
                        val bytesDiff = downloadedBytes - lastCalcBytes
                        val speedBytesPerSec = (bytesDiff * 1000.0) / timeDiff
                        val speedMBps = speedBytesPerSec / (1024.0 * 1024.0)
                        val remainingBytes = totalBytes - downloadedBytes
                        val etaSeconds = if (speedBytesPerSec > 1024.0 && remainingBytes > 0) {
                            (remainingBytes / speedBytesPerSec).toLong()
                        } else {
                            0L
                        }

                        lastCalcTime = now
                        lastCalcBytes = downloadedBytes

                        onStateUpdate(
                            DownloadState(
                                downloadedBytes = downloadedBytes,
                                totalBytes = totalBytes,
                                speedMBps = speedMBps,
                                etaSeconds = etaSeconds,
                                status = DownloadStatus.DOWNLOADING
                            )
                        )
                    }
                }
            }
        }
    }

    private fun fetchString(urlString: String): String {
        val url = URL(urlString)
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.instanceFollowRedirects = true
        if (conn.responseCode !in 200..299) {
            throw IllegalStateException("Failed to fetch $urlString: HTTP ${conn.responseCode}")
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }
}
