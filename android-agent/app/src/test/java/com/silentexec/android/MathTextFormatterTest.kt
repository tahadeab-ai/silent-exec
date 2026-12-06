package com.silentexec.android

import com.silentexec.android.ui.components.MathSegment
import com.silentexec.android.ui.components.MathTextFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MathTextFormatterTest {

    @Test
    fun convertLatex_convertsFractionsTextAndSymbolsCleanly() {
        val raw = """\text{Accuracy} = \frac{90}{100} \times 100\% \approx 90\%"""
        val converted = MathTextFormatter.convertLatex(raw)
        assertFalse("Should not contain raw \\frac", converted.contains("\\frac"))
        assertFalse("Should not contain raw \\text", converted.contains("\\text"))
        assertTrue("Expected Accuracy = 90 / 100: $converted", converted.contains("Accuracy = 90 / 100"))
        assertTrue("Expected × symbol: $converted", converted.contains("×"))
        assertTrue("Expected ≈ symbol: $converted", converted.contains("≈"))
        assertTrue("Expected % symbol: $converted", converted.contains("%"))
    }

    @Test
    fun parseSegments_splitsDisplayFormulaAndInlineMathForLtrRendering() {
        val input = """
            النتيجة هي \( x^2 + y^2 \) وتُحسب كالتالي:
            \[ \frac{90}{100} = 0.9 \]
            وهذه قيمة ممتازة.
        """.trimIndent()

        val segments = MathTextFormatter.parseSegments(input)
        assertEquals(3, segments.size)
        assertTrue(segments[0] is MathSegment.Prose)
        val firstProse = (segments[0] as MathSegment.Prose).text
        assertTrue("Inline superscript should convert: $firstProse", firstProse.contains("x² + y²"))

        assertTrue(segments[1] is MathSegment.DisplayFormula)
        val formula = (segments[1] as MathSegment.DisplayFormula).formula
        assertEquals("90 / 100 = 0.9", formula)

        assertTrue(segments[2] is MathSegment.Prose)
    }
}
