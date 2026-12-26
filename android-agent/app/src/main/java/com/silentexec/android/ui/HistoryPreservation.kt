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
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/** All calls run on the existing path-owned serial history queue. */
internal object HistoryPreservation {
    private const val MAX_READ_BYTES = 64L * 1024 * 1024
    // Leave modest room for directory entries and the subsequent empty atomic
    // history write. This is a preflight, not a guarantee against concurrent IO.
    internal const val RECOVERY_RESERVE_BYTES = 1024L * 1024
    private const val MAX_PRESERVATIONS = 4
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
     * before the caller may create fresh history. No old component is moved,
     * truncated or deleted here. Failed/partial copies are never used to
     * authorize reset, and existing preservation directories are never removed.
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
        // Recheck the actual private root after any creation/directory metadata IO.
        requireRecoverySpace(privateRoot, required, usableBytes)
        Files.newDirectoryStream(root).use { children ->
            var count = 0
            for (child in children) {
                check(++count < MAX_PRESERVATIONS && child.fileName.toString().startsWith("history-") &&
                    attributesOrNull(child)?.isDirectory == true) { "Recovery storage limit or invalid directory" }
            }
        }
        check(attributesOrNull(root)?.isDirectory == true) { "Invalid recovery directory" }
        val directory = Files.createDirectory(root.resolve("history-${UUID.randomUUID()}"))
        syncDirectory(privateRoot)
        requireRecoverySpace(directory.toFile(), required, usableBytes)
        val verified = source.map { component ->
            val destination = directory.resolve(component.path.fileName.toString())
            val expectedDigest = transfer(component, destination)
            check(expectedDigest.contentEquals(digest(Component(destination, component.size)))) { "History preservation verification failed" }
            component to expectedDigest
        }
        // Directory entries as well as file contents must be durable before
        // replacing the originals. Revalidate the exact source set and bytes.
        syncDirectory(directory.toFile())
        syncDirectory(privateRoot)
        check(components(file) == source) { "History components changed" }
        verified.forEach { (component, expected) ->
            check(expected.contentEquals(digest(component))) { "History changed while preserving" }
            check(expected.contentEquals(digest(Component(directory.resolve(component.path.fileName.toString()), component.size)))) {
                "History preservation changed during verification"
            }
        }
        return directory.toFile()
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
