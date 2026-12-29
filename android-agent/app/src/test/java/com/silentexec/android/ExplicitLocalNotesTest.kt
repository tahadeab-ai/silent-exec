package com.silentexec.android

import com.silentexec.android.core.ExplicitChatNote
import com.silentexec.android.core.ExplicitLocalNotes
import com.silentexec.android.core.MemoryItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ExplicitLocalNotesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun repeatedExplicitSavesHaveUniqueIdsAndVerifiedReopen() {
        val file = File(folder.root, ExplicitLocalNotes.FILE_NAME)
        val a = ExplicitLocalNotes.save(file, "ملاحظة تجريبية alpha").getOrThrow()
        val b = ExplicitLocalNotes.save(file, "ملاحظة تجريبية alpha").getOrThrow()
        assertTrue(a.id != b.id)
        val found = ExplicitLocalNotes.search(file, null, emptyList(), "alpha").getOrThrow().matches
        assertEquals(setOf(a.id, b.id), found.map { it.id }.toSet())
        assertTrue(folder.root.listFiles()!!.none { it.name.startsWith(".explicit-notes-") })
    }

    @Test
    fun invalidOrFullPersistenceIsNeverSilentlyOverwritten() {
        val file = File(folder.root, ExplicitLocalNotes.FILE_NAME)
        file.writeText("{corrupt")
        val corrupt = file.readBytes().toList()
        assertTrue(ExplicitLocalNotes.save(file, "new").isFailure)
        assertEquals(corrupt, file.readBytes().toList())
        val validPrefix = "[{\"id\":\"${UUID.randomUUID()}\",\"content\":\"".toByteArray()
        val invalidUtf8 = validPrefix + byteArrayOf(0xc3.toByte(), 0x28) +
            "\",\"updatedAt\":1}]".toByteArray()
        file.writeBytes(invalidUtf8)
        assertTrue(ExplicitLocalNotes.save(file, "new").isFailure)
        assertEquals(invalidUtf8.toList(), file.readBytes().toList())
        val full = List(200) { ExplicitChatNote(UUID.randomUUID().toString(), "note $it", it.toLong()) }
        file.writeText(Json.encodeToString(full))
        val fullBytes = file.readBytes().toList()
        assertTrue(ExplicitLocalNotes.save(file, "do not evict").isFailure)
        assertEquals(fullBytes, file.readBytes().toList())
        assertTrue(ExplicitLocalNotes.save(file, "x".repeat(8193)).isFailure)
        file.writeText(" ".repeat(256 * 1024 + 1))
        assertTrue(ExplicitLocalNotes.save(file, "new").isFailure)
        assertEquals(256 * 1024 + 1L, file.length())
    }

    @Test
    fun explicitSearchOnlyIncludesTaggedLegacyNotesWithoutModifyingThem() {
        val file = File(folder.root, ExplicitLocalNotes.FILE_NAME)
        ExplicitLocalNotes.save(file, "local alpha").getOrThrow()
        val legacy = File(folder.root, "memory.json")
        val old = MemoryItem(key = "note_old", content = "legacy alpha", category = "note")
        val general = MemoryItem(key = "note_other", content = "private alpha", category = "general")
        val agent = MemoryItem(key = "agent_fact", content = "agent alpha", category = "note")
        legacy.writeText(Json.encodeToString(listOf(old, general, agent)))
        val original = legacy.readBytes().toList()
        val result = ExplicitLocalNotes.search(file, legacy, listOf(old), "alpha").getOrThrow().matches
        assertEquals(setOf("local alpha", "legacy alpha"), result.map { it.content }.toSet())
        assertEquals(original, legacy.readBytes().toList())
        assertTrue(ExplicitLocalNotes.search(file, legacy, emptyList(), " ").isFailure)
        assertTrue(ExplicitLocalNotes.search(file, legacy, emptyList(), "x".repeat(257)).isFailure)
        legacy.writeText("invalid")
        val partial = ExplicitLocalNotes.search(file, legacy, emptyList(), "alpha").getOrThrow()
        assertTrue(partial.legacyUnavailable)
        assertEquals(listOf("local alpha"), partial.matches.map { it.content })
    }
}
