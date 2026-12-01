package com.silentexec.android

import com.silentexec.android.core.ScreenJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenJournalTest {

    @Test
    fun appendDigest_compressesHistoryToOneLine() {
        val journal = ScreenJournal()
        journal.appendDigest(
            stepIndex = 1,
            packageName = "com.google.android.youtube",
            actionDescription = "tapped [3] \"Search\"",
            outcome = "OK"
        )
        val lines = journal.historyLines()
        assertEquals(1, lines.size)
        assertEquals(
            "Step 1: [com.google.android.youtube] tapped [3] \"Search\" -> OK",
            lines[0]
        )
    }

    @Test
    fun recordCurrentScreen_detectsDigitAgnosticLoop() {
        val journal = ScreenJournal()
        journal.recordCurrentScreen(
            "com.google.android.youtube",
            listOf(
                "[1] TextView \"12:01\" (100,50)",
                "[2] Button \"Search\" clickable (950,150)",
                "[3] TextView \"1,234 views\" (500,800)"
            )
        )
        assertFalse(journal.isStuck())
        assertNull(journal.stuckWarning())

        // Same screen with changed clock & view count digits
        journal.recordCurrentScreen(
            "com.google.android.youtube",
            listOf(
                "[1] TextView \"12:05\" (100,50)",
                "[2] Button \"Search\" clickable (950,150)",
                "[3] TextView \"9,876 views\" (500,800)"
            )
        )
        assertTrue("Digit-only changes must still trigger stuck detection", journal.isStuck())
        assertNotNull(journal.stuckWarning())
        assertTrue(journal.stuckWarning()!!.contains("Screen unchanged"))
    }
}
