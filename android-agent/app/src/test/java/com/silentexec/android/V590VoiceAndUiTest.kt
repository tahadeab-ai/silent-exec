package com.silentexec.android

import com.silentexec.android.voice.VoiceController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class V590VoiceAndUiTest {

    @Test
    fun testA_voiceLocaleDetectionArabicVsEnglish() {
        assertEquals(Locale("ar"), VoiceController.detectLocale("مرحبا بك في المساعد الصوتي"))
        assertEquals(Locale.US, VoiceController.detectLocale("Hello, opening YouTube now."))
    }

    @Test
    fun testB_stripMarkdownForSpeechProducesNaturalText() {
        val raw = """
            # Title
            Here is **bold** and `inlineCode()` and a [link](https://example.com).
            ```kotlin
            val x = 1
            ```
            Formula: ${'$'}${'$'}E = mc^2${'$'}${'$'}
        """.trimIndent()
        val spoken = VoiceController.stripMarkdownForSpeech(raw)
        assertFalse(spoken.contains("**"))
        assertFalse(spoken.contains("```"))
        assertFalse(spoken.contains("https://example.com"))
        assertTrue(spoken.contains("Title"))
        assertTrue(spoken.contains("bold"))
        assertTrue(spoken.contains("inlineCode()"))
        assertTrue(spoken.contains("link"))
    }
}
