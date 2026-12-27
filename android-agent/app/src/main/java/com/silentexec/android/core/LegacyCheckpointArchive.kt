package com.silentexec.android.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/**
 * Opaque single-file preservation of an already-loaded legacy checkpoint.
 * Store raw UTF-16 code units, not a Unicode encoding that could normalize
 * malformed surrogate pairs. No JSON parsing or large temporary byte array.
 *
 * A process-death prefix is reusable only if every byte matches the current
 * expected representation. A full existing archive is never rewritten.
 * Anything else is left alone, including files of unknown provenance.
 */
internal object LegacyCheckpointArchive {
    const val FILE_NAME = "agent_checkpoint_preserved_v2.bin"
    private const val CHUNK_BYTES = 64 * 1024
    private const val DISK_RESERVE_BYTES = 1024 * 1024L

    fun preserve(
        root: File, slot: String, raw: String,
        syncDirectory: (File) -> Unit
    ): Boolean = runCatching {
        if (raw.length > TaskStateStore.MAX_FILE_QUARANTINE_CHARS ||
            slot !in setOf("active_task_json", "active_model_free_task_v1_json")) return false
        val dir = root.toPath()
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false
        val path = dir.resolve(FILE_NAME)
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false

        // Include both origin and length; distinct complete archives cannot
        // look like shorter valid prefixes of this record.
        val header = ("SilentExec checkpoint UTF-16 v2\u0000" + slot + "\u0000").toByteArray(Charsets.UTF_8) +
            ByteBuffer.allocate(4).putInt(raw.length).array()
        val length = header.size.toLong() + raw.length.toLong() * 2L
        val scratch = ByteArray(CHUNK_BYTES)
        val expected = ByteArray(CHUNK_BYTES)
        fun fill(offset: Long, count: Int) {
            for (i in 0 until count) {
                val pos = offset + i
                expected[i] = if (pos < header.size.toLong()) header[pos.toInt()] else {
                    val unitIndex = pos - header.size
                    val unit = raw[(unitIndex / 2).toInt()].code
                    (if (unitIndex % 2L == 0L) unit ushr 8 else unit).toByte()
                }
            }
        }
        fun matchesPrefix(channel: FileChannel, size: Long): Boolean {
            channel.position(0)
            var offset = 0L
            while (offset < size) {
                val count = minOf(CHUNK_BYTES.toLong(), size - offset).toInt()
                fill(offset, count)
                val input = ByteBuffer.wrap(scratch, 0, count)
                while (input.hasRemaining()) {
                    if (channel.read(input) <= 0) return false
                }
                for (i in 0 until count) if (expected[i] != scratch[i]) return false
                offset += count
            }
            return true
        }
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val size = channel.size()
            if (size > length || !matchesPrefix(channel, size)) return false
            val remaining = length - size
            if (remaining > 0 && root.usableSpace < remaining + DISK_RESERVE_BYTES) return false
            channel.position(size)
            var offset = size
            while (offset < length) {
                val count = minOf(CHUNK_BYTES.toLong(), length - offset).toInt()
                fill(offset, count)
                val output = ByteBuffer.wrap(expected, 0, count)
                while (output.hasRemaining()) {
                    if (channel.write(output) <= 0) return false
                }
                offset += count
            }
            channel.force(true)
            if (channel.size() != length || !matchesPrefix(channel, length)) return false
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        syncDirectory(root)
        true
    }.getOrDefault(false)
}
