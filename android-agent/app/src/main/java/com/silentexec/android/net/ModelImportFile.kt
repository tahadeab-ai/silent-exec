package com.silentexec.android.net

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal class ModelImportCleanupException : IOException("Temporary model import file could not be removed")

internal fun requireModelImportActive(cancelled: () -> Boolean) {
    if (cancelled()) throw IOException("Model import cancelled")
}

/** Temporary resolver grant is used only by this worker; never persist it. */
internal fun cancellableModelInput(input: InputStream, cancelled: () -> Boolean): InputStream =
    object : FilterInputStream(input) {
        override fun read(): Int {
            requireModelImportActive(cancelled)
            return super.read().also { requireModelImportActive(cancelled) }
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            requireModelImportActive(cancelled)
            return super.read(buffer, offset, length).also { requireModelImportActive(cancelled) }
        }
    }

/**
 * Install only a fully copied, nonempty file. Stage beside destination so the
 * move stays on its filesystem. The retained process owner serializes import,
 * removal and downloads; the move never requests replacement of an existing
 * model. This is copy integrity, not inference/model-format verification.
 */
internal fun installNewModelFile(
    directory: File,
    filename: String,
    cancelled: () -> Boolean,
    openInput: () -> InputStream
): File {
    require(filename == File(filename).name && filename.isNotBlank())
    requireModelImportActive(cancelled)
    val destination = File(directory, filename)
    check(!destination.exists()) { "A model with this filename already exists" }
    val staged = File.createTempFile("model-import-", ".part", directory)
    try {
        cancellableModelInput(openInput(), cancelled).use { input ->
            staged.outputStream().use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        requireModelImportActive(cancelled)
        check(staged.length() > 0) { "Selected model file is empty" }
        check(!destination.exists()) { "A model with this filename already exists" }
        // Same directory, no REPLACE_EXISTING and no deletion of the old model.
        Files.move(staged.toPath(), destination.toPath())
        return destination
    } finally {
        if (staged.exists() && !staged.delete()) throw ModelImportCleanupException()
    }
}

/** At most one potentially stuck provider transfer per process. This is NOT a native/runtime lease. */
internal object ModelImportTransferGate {
    private val occupied = AtomicBoolean(false)
    fun tryEnter(): Boolean = occupied.compareAndSet(false, true)
    fun leave() { check(occupied.compareAndSet(true, false)) }
    fun isOccupied(): Boolean = occupied.get()
}

/** A private, non-discoverable staging file. Only the admitted install worker may publish it. */
internal class StagedModelImport internal constructor(val file: File, val filename: String) {
    private data class Identity(val bytes: Long, val modified: FileTime, val fileKey: Any?)
    private var expected: Identity? = null

    private fun readIdentity(): Identity {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        check(attrs.isRegularFile) { "Staged model is not a regular file" }
        return Identity(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
    }

    fun initialFileKey(): Any? = readIdentity().fileKey

    fun seal(initialKey: Any?, copiedBytes: Long) {
        val identity = readIdentity()
        check(copiedBytes > 0L && identity.bytes == copiedBytes &&
            (initialKey == null || identity.fileKey == initialKey)) { "Staged model changed during transfer" }
        expected = identity
    }

    fun requireUnchanged() {
        check(expected != null && readIdentity() == expected) { "Staged model changed before publication" }
    }

    fun discard() {
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !file.delete()) {
            throw ModelImportCleanupException()
        }
    }
}

internal fun supportedLocalModelFilename(filename: String): Boolean =
    filename.isNotBlank() && filename == File(filename).name && filename == filename.trim() &&
        (filename.endsWith(".gguf", ignoreCase = true) ||
            filename.endsWith(".litertlm", ignoreCase = true) ||
            filename.endsWith(".task", ignoreCase = true))

internal fun stageModelImport(
    directory: File,
    filename: String,
    cancelled: () -> Boolean,
    openInput: () -> InputStream
): StagedModelImport {
    require(supportedLocalModelFilename(filename))
    requireModelImportActive(cancelled)
    val root = directory.canonicalFile
    val staging = File(root, ".model-import-staging")
    check(staging.isDirectory || staging.mkdir()) { "Unable to prepare model import staging" }
    check(!Files.isSymbolicLink(staging.toPath()) && staging.canonicalFile == staging) {
        "Model import staging is not a private directory"
    }
    // Do not lock, inspect or mutate the prospective destination during a
    // provider transfer. Only this unique .part is owned by this worker.
    val staged = StagedModelImport(File(staging, "incoming-${UUID.randomUUID()}.part"), filename)
    var created = false
    var initialKey: Any? = null
    var copiedBytes = 0L
    try {
        // Atomically create and open our unique path BEFORE the provider call.
        // Never reopen a potentially substituted staging path for writing.
        FileChannel.open(staged.file.toPath(), StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            created = true
            initialKey = staged.initialFileKey()
            val output = Channels.newOutputStream(channel)
            requireModelImportActive(cancelled)
            cancellableModelInput(openInput(), cancelled).use { input -> input.copyTo(output) }
            channel.force(true)
            copiedBytes = channel.size()
        }
        requireModelImportActive(cancelled)
        staged.seal(initialKey, copiedBytes)
        return staged
    } catch (failure: Throwable) {
        if (created) staged.discard()
        throw failure
    }
}

internal fun publishStagedModelImport(directory: File, staged: StagedModelImport, cancelled: () -> Boolean): File {
    require(supportedLocalModelFilename(staged.filename))
    val root = directory.canonicalFile
    val expectedStaging = File(root, ".model-import-staging")
    check(staged.file.parentFile == expectedStaging &&
        expectedStaging.canonicalFile == expectedStaging &&
        !Files.isSymbolicLink(staged.file.toPath()) && staged.file.isFile && staged.file.length() > 0L)
    staged.requireUnchanged()
    val destination = File(root, staged.filename)
    requireModelImportActive(cancelled)
    check(!Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) { "A model with this filename already exists" }
    // Same filesystem, no replacement. Caller holds a live process runtime
    // lease until this actual install attempt returns.
    Files.move(staged.file.toPath(), destination.toPath())
    return destination
}

/** Local-only installed models have no network download source. */
internal fun localImportedModelReleases(files: List<File>, knownFilenames: Set<String>): List<ModelReleaseItem> =
    files.asSequence()
        .filter { it.name !in knownFilenames && supportedLocalModelFilename(it.name) &&
            it.isFile && !Files.isSymbolicLink(it.toPath()) && it.length() > 0L }
        .distinctBy { it.name }
        .sortedBy { it.name }
        .map { ModelReleaseItem(tag = "local-import", filename = it.name, sizeBytes = it.length(),
            downloadUrl = "", checksumsUrl = null) }
        .toList()
