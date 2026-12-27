package com.silentexec.android.ui

import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/** All calls run on the existing path-owned serial history queue. */
internal object HistoryPreservation {
    internal const val MAX_READ_BYTES = 64L * 1024 * 1024
    // Leave modest room for directory entries and the subsequent empty atomic
    // history write. This is a preflight, not a guarantee against concurrent IO.
    internal const val RECOVERY_RESERVE_BYTES = 1024L * 1024
    private const val MAX_PRESERVATIONS = 4
    private const val MAX_PENDING_PRESERVATIONS = 4
    private val PENDING_NAME = Regex("pending-history-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val ARCHIVE_NAME = Regex("history-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private const val BUFFER_BYTES = 64 * 1024
    private data class Component(val path: Path, val size: Long)

    private fun attributesOrNull(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }

    private fun components(file: File): List<Component> =
        listOf(file, File(file.path + ".bak"), File(file.path + ".new")).mapNotNull {
            val path = it.toPath()
            val attrs = attributesOrNull(path) ?: return@mapNotNull null
            // Preservation streams arbitrary regular file sizes; the separate
            // committed-reader budget must not make a large file irreplaceable.
            require(attrs.isRegularFile && attrs.size() >= 0L) { "Unsupported history file" }
            Component(path, attrs.size())
        }

    /**
     * Read without AtomicFile.openRead's side effects on .bak/.new. The legacy
     * backup is authoritative when present, as in AtomicFile; a .new alone is
     * an interrupted write, not permission to invent an empty history.
     */
    fun readCommitted(file: File, maxReadBytes: Long = MAX_READ_BYTES): String? {
        require(maxReadBytes in 1..MAX_READ_BYTES) { "Invalid history read limit" }
        check(attributesOrNull(requireNotNull(file.parentFile).toPath())?.isDirectory == true) { "History directory unavailable" }
        val components = components(file)
        val committed = components.firstOrNull { it.path == File(file.path + ".bak").toPath() }
            ?: components.firstOrNull { it.path == file.toPath() }
        if (committed == null) {
            check(components.isEmpty()) { "Interrupted history write" }
            return null
        }
        check(committed.size <= maxReadBytes) { "History exceeds read limit" }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        FileChannel.open(committed.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            check(channel.size() == committed.size) { "History changed while reading" }
            val reader = InputStreamReader(java.nio.channels.Channels.newInputStream(channel), decoder)
            val result = StringBuilder()
            val chars = CharArray(8192)
            while (true) {
                val n = reader.read(chars)
                if (n < 0) break
                check(n > 0 && result.length.toLong() + n <= maxReadBytes) { "History exceeds read limit" }
                result.append(chars, 0, n)
            }
            check(channel.size() == committed.size) { "History changed while reading" }
            return result.toString()
        }
    }

    /**
     * Preserve every exact active component, including interrupted writes,
     * before the caller may create fresh history. No original is moved,
     * truncated or deleted here. Only a completed, durable archive consumes
     * the normal recovery quota. A crashed attempt remains in its explicitly
     * pending namespace, separate from completed archives.
     */
    fun preserve(
        file: File, privateRoot: File, syncDirectory: (File) -> Unit,
        usableBytes: (File) -> Long = { it.usableSpace }
    ): File {
        check(attributesOrNull(requireNotNull(file.parentFile).toPath())?.isDirectory == true) { "History directory unavailable" }
        val source = components(file)
        check(source.isNotEmpty()) { "No history to preserve" }
        val required = requiredRecoverySpace(source.map { it.size })
        val root = privateRoot.toPath()
        val parent = requireNotNull(privateRoot.parentFile)
        check(attributesOrNull(parent.toPath())?.isDirectory == true) { "Recovery parent unavailable" }
        val rootAttributes = attributesOrNull(root)
        if (rootAttributes == null) {
            // Root is not created when the actual destination filesystem is short of space.
            requireRecoverySpace(parent, required, usableBytes)
            Files.createDirectory(root)
        }
        check(attributesOrNull(root)?.isDirectory == true) { "Invalid recovery directory" }
        syncDirectory(parent)
        requireRecoverySpace(privateRoot, RECOVERY_RESERVE_BYTES, usableBytes)
        val pendingDirectories = mutableListOf<Path>()
        Files.newDirectoryStream(root).use { children ->
            var archives = 0
            for (child in children) {
                check(attributesOrNull(child)?.isDirectory == true) { "Invalid recovery directory" }
                val name = child.fileName.toString()
                when {
                    ARCHIVE_NAME.matches(name) -> check(++archives < MAX_PRESERVATIONS) { "Recovery storage limit" }
                    PENDING_NAME.matches(name) -> {
                        check(pendingDirectories.size < MAX_PENDING_PRESERVATIONS) { "Interrupted recovery storage limit" }
                        pendingDirectories.add(child)
                    }
                    else -> error("Invalid recovery directory")
                }
            }
        }
        check(attributesOrNull(root)?.isDirectory == true) { "Invalid recovery directory" }
        // A fully copied uncommitted attempt can be reverified on retry; partial
        // or uncertain orphan directories are left alone. Never select an old
        // completed archive for mutation or deletion.
        val names = source.map { it.path.fileName.toString() }.toSet()
        val reusable = pendingDirectories.firstOrNull { pending -> matchesSource(pending, source, names) }
        val created = reusable == null
        val staging = reusable ?: run {
            check(pendingDirectories.size < MAX_PENDING_PRESERVATIONS) { "Interrupted recovery storage limit" }
            Files.createDirectory(root.resolve("pending-history-${UUID.randomUUID()}"))
        }
        val directory = root.resolve(staging.fileName.toString().removePrefix("pending-"))
        val owned = requireNotNull(attributesOrNull(staging))
        check(owned.isDirectory) { "Invalid recovery directory" }
        var promoted = false
        var completeCopy: List<Pair<Component, ByteArray>>? = null
        try {
            syncDirectory(privateRoot)
            val verified = if (created) {
                requireRecoverySpace(staging.toFile(), required, usableBytes)
                source.map { component ->
                    val destination = staging.resolve(component.path.fileName.toString())
                    val expectedDigest = transfer(component, destination)
                    check(expectedDigest.contentEquals(digest(Component(destination, component.size)))) { "History preservation verification failed" }
                    component to expectedDigest
                }
            } else {
                // The earlier attempt might have died before flushing files.
                // Force each already matched regular file again before promotion.
                source.map { component ->
                    val destination = staging.resolve(component.path.fileName.toString())
                    val expectedDigest = digest(component)
                    check(expectedDigest.contentEquals(digest(Component(destination, component.size)))) { "History preservation verification failed" }
                    FileChannel.open(destination, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
                    component to expectedDigest
                }
            }
            completeCopy = verified
            syncDirectory(staging.toFile())
            syncDirectory(privateRoot)
            check(components(file) == source) { "History components changed" }
            verifyBytes(staging, verified)
            check(attributesOrNull(directory) == null) { "Unexpected recovery destination" }
            // The same-directory atomic rename is the only path to a completed
            // archive. An unsupported move or failed sync never allows reset.
            Files.move(staging, directory, StandardCopyOption.ATOMIC_MOVE)
            promoted = true
            syncDirectory(privateRoot)
            check(components(file) == source) { "History components changed after preservation" }
            verifyBytes(directory, verified)
            return directory.toFile()
        } catch (failure: Exception) {
            try {
                if (promoted) {
                    // All bytes were verified before promotion, so preserve
                    // them on a final sync failure. Move only this attempt
                    // back to its pending name to allow exact re-verification.
                    // If rollback fails, leave the promoted archive untouched.
                    check(attributesOrNull(root)?.isDirectory == true) { "Invalid recovery directory" }
                    val actual = requireNotNull(attributesOrNull(directory))
                    check(actual.isDirectory && (owned.fileKey() == null || owned.fileKey() == actual.fileKey()) &&
                        attributesOrNull(staging) == null) { "Recovery attempt changed" }
                    Files.move(directory, staging, StandardCopyOption.ATOMIC_MOVE)
                } else if (created) {
                    // Only the actually created, not-yet-promoted directory
                    // is eligible for cleanup. Never delete an orphan or an
                    // archive that was returned to the caller.
                    // Retain a complete copy if the originals have since changed.
                    completeCopy?.let { copy ->
                        check(components(file) == source && copy.all { (component, expected) ->
                            expected.contentEquals(digest(component))
                        }) { "History changed while preserving" }
                    }
                    cleanupAttempt(root, staging, owned, names)
                }
                syncDirectory(privateRoot)
            } catch (cleanupFailure: Exception) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
            throw failure
        }
    }

    private fun matchesSource(pending: Path, source: List<Component>, names: Set<String>): Boolean =
        try {
            check(attributesOrNull(pending)?.isDirectory == true) { "Invalid recovery directory" }
            Files.newDirectoryStream(pending).use { children ->
                check(children.map { it.fileName.toString() }.toSet() == names) { "Incomplete recovery attempt" }
            }
            source.all { component ->
                digest(component).contentEquals(digest(Component(
                    pending.resolve(component.path.fileName.toString()), component.size)))
            }
        } catch (_: Exception) {
            false
        }

    private fun verifyBytes(directory: Path, verified: List<Pair<Component, ByteArray>>) {
        verified.forEach { (component, expected) ->
            check(expected.contentEquals(digest(component))) { "History changed while preserving" }
            check(expected.contentEquals(digest(Component(directory.resolve(component.path.fileName.toString()), component.size)))) {
                "History preservation changed during verification"
            }
        }
    }

    private fun cleanupAttempt(root: Path, directory: Path, owned: BasicFileAttributes, names: Set<String>) {
        check(directory.parent == root && PENDING_NAME.matches(directory.fileName.toString())) { "Invalid recovery cleanup path" }
        check(attributesOrNull(root)?.isDirectory == true) { "Invalid recovery directory" }
        val actual = attributesOrNull(directory) ?: return
        check(actual.isDirectory && (owned.fileKey() == null || owned.fileKey() == actual.fileKey())) {
            "Recovery attempt changed"
        }
        // Flat, explicit files only. Inspect all entries before deleting any.
        // NOFOLLOW rejects symlinks, unknown names, and nested directories.
        val entries = Files.newDirectoryStream(directory).use { children ->
            children.toList().also { paths ->
                check(paths.all { it.parent == directory && it.fileName.toString() in names &&
                    attributesOrNull(it)?.isRegularFile == true }) { "Unexpected recovery component" }
            }
        }
        entries.forEach { entry ->
            check(attributesOrNull(entry)?.isRegularFile == true) { "Recovery component changed" }
            Files.delete(entry)
        }
        Files.delete(directory)
    }

    internal fun requiredRecoverySpace(componentSizes: List<Long>): Long {
        require(componentSizes.size in 1..3) { "Invalid history component count" }
        var required = RECOVERY_RESERVE_BYTES
        for (size in componentSizes) {
            check(size >= 0L && size <= Long.MAX_VALUE - required) { "History size overflow" }
            required += size
        }
        return required
    }

    private fun requireRecoverySpace(root: File, required: Long, usableBytes: (File) -> Long) {
        check(attributesOrNull(root.toPath())?.isDirectory == true) { "Invalid recovery directory" }
        check(usableBytes(root) >= required) { "Insufficient private recovery storage" }
    }

    internal fun preserveThenReset(
        file: File, privateRoot: File, syncDirectory: (File) -> Unit,
        usableBytes: (File) -> Long = { it.usableSpace }, reset: () -> Unit
    ): File {
        val directory = preserve(file, privateRoot, syncDirectory, usableBytes)
        reset()
        return directory
    }

    private fun digest(component: Component): ByteArray = transfer(component, null)

    private fun transfer(component: Component, destination: Path?): ByteArray {
        val attrs = attributesOrNull(component.path)
        check(attrs?.isRegularFile == true && attrs.size() == component.size) { "History file changed" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(component.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { source ->
            check(source.size() == component.size) { "History size changed" }
            val output = destination?.let {
                FileChannel.open(it, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            }
            output.use { target ->
                val buffer = ByteBuffer.allocate(BUFFER_BYTES)
                var total = 0L
                while (true) {
                    buffer.clear()
                    val count = source.read(buffer)
                    if (count < 0) break
                    check(count > 0) { "Cannot read history" }
                    check(count.toLong() <= component.size - total) { "History size changed" }
                    total += count
                    buffer.flip()
                    digest.update(buffer.asReadOnlyBuffer())
                    if (target != null) {
                        while (buffer.hasRemaining()) check(target.write(buffer) > 0) { "Cannot preserve history" }
                    }
                }
                check(total == component.size && source.size() == component.size) { "History size changed" }
                target?.force(true)
            }
        }
        return digest.digest()
    }
}
