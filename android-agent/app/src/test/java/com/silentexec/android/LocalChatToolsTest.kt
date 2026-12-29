package com.silentexec.android

import com.silentexec.android.core.LocalChatTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalChatToolsTest {
    @Test
    fun countsBilingualUnicodeWithoutNetwork() {
        assertEquals(
            "Unicode code points: 17\nWords: 3\nLines: 2",
            LocalChatTools.textStats("مرحبا hello\nworld")
        )
        assertTrue(LocalChatTools.textStats("مرحبا 🌍", ar = true).contains("المحارف (Unicode): 7"))
        assertTrue(runCatching { LocalChatTools.textStats("a".repeat(8193)) }.isFailure)
    }

    @Test
    fun csvSupportsQuotedFieldsEscapedQuotesAndNewlines() {
        val csv = "item,description\r\na,\"hi, \"\"there\"\"\"\r\nb,\"two\nlines\"\r\n"
        assertEquals(
            "Records (including header, if present): 3\nColumns per record: 2–2\nRectangular shape",
            LocalChatTools.csvShape(csv)
        )
        assertTrue(LocalChatTools.csvShape("a,b\n1").contains("inconsistent"))
        assertTrue(LocalChatTools.csvShape("a,=SUM(A1:A2)").contains("2–2")) // no formula evaluation
        assertTrue(runCatching { LocalChatTools.csvShape("a,\"unterminated") }.isFailure)
        assertTrue(runCatching { LocalChatTools.csvShape("\"a\"bad,b") }.isFailure)
    }

    @Test
    fun unitConversionsCheckDimensionsAndArabicDigits() {
        assertEquals("5000 m", LocalChatTools.convertUnits("5 km to m"))
        assertEquals("1500 g", LocalChatTools.convertUnits("١٫٥ kg إلى g"))
        assertEquals("90 min", LocalChatTools.convertUnits("1.5 h to min"))
        assertTrue(LocalChatTools.convertUnits("1 s to min").startsWith("≈ "))
        assertTrue(runCatching { LocalChatTools.convertUnits("5 kg to m") }.isFailure)
        assertTrue(runCatching { LocalChatTools.convertUnits("1e999 km to m") }.isFailure)
    }
}
