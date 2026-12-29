package com.silentexec.android.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID

@Serializable
internal data class ExplicitChatNote(
    val id: String,
    val content: String,
    val updatedAt: Long
)

/**
 * Explicit local Notes, separate from MemoryStore's automatic Agent prompt
 * retrieval. No network, implicit collection, auto-eviction or model dispatch.
 * All readers/writers are serialized within the app process. The fixed private
 * file is provisioned by the host, never specified by a user or model.
 */
internal object ExplicitLocalNotes {
    data class SearchResult(val matches: List<ExplicitChatNote>, val legacyUnavailable: Boolean)
    const val FILE_NAME = "explicit_chat_notes.json"
    private const val MAX_NOTES = 200
    private const val MAX_NOTE_CHARS = 8192
    private const val MAX_QUERY_CHARS = 256
    private const val MAX_FILE_BYTES = 256 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun readBounded(file: File): String {
        require(file.isFile && file.length() <= MAX_FILE_BYTES)
        val out = ByteArrayOutputStream()
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(out.size() + count <= MAX_FILE_BYTES)
                out.write(buffer, 0, count)
            }
        }
        return out.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    private fun read(file: File): List<ExplicitChatNote> {
        if (!file.exists()) return emptyList()
        val values = json.decodeFromString<List<ExplicitChatNote>>(readBounded(file))
        require(values.size <= MAX_NOTES && values.map { it.id }.toSet().size == values.size)
        require(values.all {
            runCatching { UUID.fromString(it.id).toString() == it.id }.getOrDefault(false) &&
                it.content.isNotBlank() && it.content.length <= MAX_NOTE_CHARS
        })
        return values
    }

    /** Returns success only after a same-directory atomic replacement and readback. */
    @Synchronized
    fun save(file: File, raw: String): Result<ExplicitChatNote> = runCatching {
        val content = raw.trim()
        require(content.length in 1..MAX_NOTE_CHARS && content.isNotBlank())
        val old = read(file) // malformed or over-limit data blocks the write
        require(old.size < MAX_NOTES)
        val item = ExplicitChatNote(UUID.randomUUID().toString(), content, System.currentTimeMillis())
        require(old.none { it.id == item.id })
        val next = old + item
        val bytes = json.encodeToString(next).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FILE_BYTES)
        val parent = requireNotNull(file.parentFile)
        require(parent.isDirectory)
        val temp = Files.createTempFile(parent.toPath(), ".explicit-notes-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            // Android's java.nio.file.Files is available at this app's minSdk26.
            // Fail closed if the filesystem cannot perform the atomic move.
            Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            check(read(file) == next) // no success badge on unverified persistence
            item
        } finally {
            // Remove only our temporary name if the move did not consume it.
            try { Files.deleteIfExists(temp) } catch (_: Exception) {}
        }
    }

    /**
     * The old explicit /skill note commands used the generic MemoryStore.
     * Search their own note-category records read-only, but do not copy them
     * into an automatic model prompt or rewrite the old memory file.
     */
    @Synchronized
    fun search(
        file: File, legacyFile: File?, legacyInMemory: List<MemoryItem>, rawQuery: String
    ): Result<SearchResult> = runCatching {
        val query = rawQuery.trim()
        require(query.length in 1..MAX_QUERY_CHARS)
        val terms = query.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotBlank() }.distinct()
        require(terms.size in 1..12)
        val legacyRead = runCatching {
            if (legacyFile?.exists() == true) {
                json.decodeFromString<List<MemoryItem>>(readBounded(legacyFile)).also { require(it.size <= MAX_NOTES) }
            } else emptyList()
        }
        val legacy = (legacyInMemory.take(MAX_NOTES) + legacyRead.getOrDefault(emptyList()))
            .filter { it.category == "note" && it.key.startsWith("note_") && it.content.isNotBlank() }
            .distinctBy { it.id }
            .map { ExplicitChatNote(it.id, it.content.take(MAX_NOTE_CHARS), it.updatedAt) }
        val matches = (read(file) + legacy).distinctBy { it.id }.map { item ->
            val body = item.content.lowercase(Locale.ROOT)
            item to terms.count { body.contains(it) }
        }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<ExplicitChatNote, Int>> { it.second }
                .thenByDescending { it.first.updatedAt }.thenBy { it.first.id })
            .take(5).map { it.first }
        SearchResult(matches, legacyRead.isFailure)
    }
}
