package com.silentexec.android.ui

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal enum class HistorySaveFailure { TOO_LARGE, UNCONFIRMED }

internal class HistorySnapshotTooLargeException : IOException("History exceeds safe save limit")

internal data class HistoryByteFingerprint(val size: Long, val sha256: ByteArray) {
    fun matches(other: HistoryByteFingerprint): Boolean =
        size == other.size && MessageDigest.isEqual(sha256, other.sha256)
}

/** Count actual serialized UTF-8 bytes, with or without a destination. */
internal class BoundedHistoryOutputStream(
    private val destination: OutputStream?,
    private val limit: Long
) : OutputStream() {
    init { require(limit > 0L) }
    private var written = 0L
    private val digest = MessageDigest.getInstance("SHA-256")
    private var finalized = false

    private fun admit(count: Int) {
        check(!finalized)
        if (count.toLong() > limit - written) throw HistorySnapshotTooLargeException()
    }

    override fun write(value: Int) {
        admit(1)
        destination?.write(value)
        digest.update(value.toByte())
        written++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        admit(length)
        destination?.write(bytes, offset, length)
        digest.update(bytes, offset, length)
        written += length
    }

    override fun flush() { destination?.flush() }

    /** One-shot: a finished digest can no longer accept writes. */
    fun fingerprint(): HistoryByteFingerprint {
        check(!finalized)
        finalized = true
        return HistoryByteFingerprint(written, digest.digest())
    }
}

private fun historyFileAttributesOrNull(file: File): BasicFileAttributes? =
    try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

/** Verify what the non-mutating committed reader will see, without allocating its JSON text. */
internal fun verifyCommittedHistoryBytes(file: File, expected: HistoryByteFingerprint) {
    check(historyFileAttributesOrNull(File(file.path + ".bak")) == null &&
        historyFileAttributesOrNull(File(file.path + ".new")) == null) { "History commit is incomplete" }
    val attributes = requireNotNull(historyFileAttributesOrNull(file)) { "Missing committed history" }
    check(attributes.isRegularFile && attributes.size() == expected.size) { "History size could not be verified" }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteBuffer.allocate(64 * 1024)
    var read = 0L
    FileChannel.open(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
        check(channel.size() == expected.size)
        while (true) {
            val count = channel.read(buffer)
            if (count < 0) break
            check(count > 0 && count.toLong() <= expected.size - read) { "History changed while verifying" }
            read += count
            buffer.flip()
            digest.update(buffer)
            buffer.clear()
        }
        check(channel.size() == expected.size)
    }
    check(expected.matches(HistoryByteFingerprint(read, digest.digest()))) { "History bytes could not be verified" }
}
