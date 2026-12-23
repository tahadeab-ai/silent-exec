package com.silentexec.android

import com.silentexec.android.nlp.GgufFileStamp
import com.silentexec.android.nlp.isLiteRtModelMatch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiteRtSelectedFileTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun onlyTheLoadedUnchangedFileMayBeReused() {
        val a = files.newFile("a.litertlm").apply { writeText("fixture A") }
        val b = files.newFile("b.litertlm").apply { writeText("fixture B") }
        val loadedA = requireNotNull(GgufFileStamp.read(a))
        assertTrue(isLiteRtModelMatch(a, loadedA))
        assertFalse(isLiteRtModelMatch(b, loadedA))
        assertFalse(isLiteRtModelMatch(a, null))
        a.appendText(" changed")
        assertFalse(isLiteRtModelMatch(a, loadedA))
        assertTrue(a.delete())
        assertFalse(isLiteRtModelMatch(a, loadedA))
    }
}
