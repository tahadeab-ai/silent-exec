package com.silentexec.android

import com.silentexec.android.nlp.GgufFileStamp
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GgufFileStampTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun distinguishesSameSizeModelsWithTheSameTimestamp() {
        val a = files.newFile("a.gguf").apply { writeText("fixture A") }
        val b = files.newFile("b.gguf").apply { writeText("fixture B") }
        val mtime = FileTime.fromMillis(1700000000000L)
        Files.setLastModifiedTime(a.toPath(), mtime)
        Files.setLastModifiedTime(b.toPath(), mtime)
        assertNotNull(GgufFileStamp.read(a))
        assertNotNull(GgufFileStamp.read(b))
        assertNotEquals(GgufFileStamp.read(a), GgufFileStamp.read(b))
        assertEquals(GgufFileStamp.read(a), GgufFileStamp.read(a.absoluteFile))
    }

    @Test
    fun changedFileAndDeletionInvalidateTheStamp() {
        val a = files.newFile("a.gguf").apply { writeText("fixture") }
        Files.setLastModifiedTime(a.toPath(), FileTime.fromMillis(1700000000000L))
        val initial = GgufFileStamp.read(a)
        assertNotNull(initial)
        Files.setLastModifiedTime(a.toPath(), FileTime.fromMillis(1700001000000L))
        assertNotEquals(initial, GgufFileStamp.read(a))
        val modified = GgufFileStamp.read(a)
        a.appendText(" resized")
        assertNotEquals(modified, GgufFileStamp.read(a))
        Files.delete(a.toPath())
        assertNull(GgufFileStamp.read(a))
    }

    @Test
    fun emptyFilesAndDirectoriesAreNotReusable() {
        assertNull(GgufFileStamp.read(files.newFile("empty.gguf")))
        assertNull(GgufFileStamp.read(files.newFolder("directory.gguf")))
    }
}
