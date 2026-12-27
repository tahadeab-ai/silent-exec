package com.silentexec.android.core

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class LegacyCheckpointArchiveTest {
    @get:Rule val folder = TemporaryFolder()
    private val slot = "active_task_json"
    private val header = ("SilentExec checkpoint UTF-16 v2\u0000" + slot + "\u0000").toByteArray(Charsets.UTF_8)

    @Test fun exactCodeUnitsIncludingUnpairedSurrogatesAndInterruptedPrefix() {
        val root = folder.newFolder()
        val raw = "تجربة🧪\uD800\u0000\uDC00" + "x".repeat(65_537)
        val expected = ByteBuffer.allocate(header.size + 4 + raw.length * 2).put(header).putInt(raw.length)
        raw.forEach { expected.putChar(it) }
        val bytes = expected.array()
        val file = root.resolve(LegacyCheckpointArchive.FILE_NAME)
        // Simulate process death leaving an odd-length exact prefix.
        file.writeBytes(bytes.copyOfRange(0, 65_535))
        var synced = 0
        assertTrue(LegacyCheckpointArchive.preserve(root, slot, raw) { synced++ })
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(1, synced)
        // A second verified call is read-only for the data bytes.
        assertTrue(LegacyCheckpointArchive.preserve(root, slot, raw) { synced++ })
        assertArrayEquals(bytes, file.readBytes())
        val mismatched = raw.replaceRange(raw.lastIndex, raw.length, "y")
        assertFalse(LegacyCheckpointArchive.preserve(root, slot, mismatched) { error("Mismatch must not sync") })
        assertArrayEquals(bytes, file.readBytes())
        assertFalse(LegacyCheckpointArchive.preserve(root, "active_model_free_task_v1_json", raw) { error("Wrong slot") })
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun directorySyncFailureCanRetrySameVerifiedBytesWithoutOverwrite() {
        val root = folder.newFolder()
        val raw = "!".repeat(65_537)
        val file = root.resolve(LegacyCheckpointArchive.FILE_NAME)
        assertFalse(LegacyCheckpointArchive.preserve(root, slot, raw) { throw java.io.IOException("simulated") })
        val attempted = file.readBytes()
        assertTrue(LegacyCheckpointArchive.preserve(root, slot, raw) { })
        assertArrayEquals(attempted, file.readBytes())
        // A mismatching partial prefix remains exactly as found.
        RandomAccessFile(file, "rw").use { it.setLength(3); it.seek(0); it.writeByte(0) }
        val prior = file.readBytes()
        assertFalse(LegacyCheckpointArchive.preserve(root, slot, raw) { error("Mismatch") })
        assertArrayEquals(prior, file.readBytes())
    }
}
