package com.silentexec.android.ui.components

/**
 * Clean, pure-Kotlin LaTeX math formatter for Chat bubbles.
 * Converts display math (`\[ ... \]`, `$$ ... $$`) and inline math (`\( ... \)`, `$ ... $`)
 * into readable Unicode math expressions and splits text into prose vs. LTR-forced formula blocks.
 */
sealed interface MathSegment {
    data class Prose(val text: String) : MathSegment
    data class DisplayFormula(val formula: String) : MathSegment
}

object MathTextFormatter {

    private val DISPLAY_BLOCK_REGEX = Regex("""\\\[([\s\S]*?)\\\]|\$\$([\s\S]*?)\$\$""")
    private val INLINE_PAREN_REGEX = Regex("""\\\(([\s\S]*?)\\\)""")
    private val INLINE_DOLLAR_REGEX = Regex("""(?<!\$)\$(?!\$)([^\$\n]+?)(?<!\$)\$(?!\$)""")

    private val GREEK_AND_SYMBOLS = listOf(
        "\\times" to "×",
        "\\cdot" to "·",
        "\\div" to "÷",
        "\\pm" to "±",
        "\\approx" to "≈",
        "\\neq" to "≠",
        "\\ne" to "≠",
        "\\leq" to "≤",
        "\\le" to "≤",
        "\\geq" to "≥",
        "\\ge" to "≥",
        "\\infty" to "∞",
        "\\sum" to "∑",
        "\\prod" to "∏",
        "\\int" to "∫",
        "\\partial" to "∂",
        "\\nabla" to "∇",
        "\\rightarrow" to "→",
        "\\to" to "→",
        "\\leftarrow" to "←",
        "\\Rightarrow" to "⇒",
        "\\alpha" to "α",
        "\\beta" to "β",
        "\\gamma" to "γ",
        "\\delta" to "δ",
        "\\epsilon" to "ε",
        "\\theta" to "θ",
        "\\lambda" to "λ",
        "\\mu" to "μ",
        "\\pi" to "π",
        "\\sigma" to "σ",
        "\\tau" to "τ",
        "\\phi" to "φ",
        "\\omega" to "ω",
        "\\%" to "%"
    )

    private val SUPERSCRIPTS = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '-' to '⁻', '+' to '⁺', 'n' to 'ⁿ'
    )

    /**
     * Splits [raw] into Prose segments (with inline math formatted cleanly) and
     * DisplayFormula segments (which should be rendered in an LTR-forced formula card).
     */
    fun parseSegments(raw: String): List<MathSegment> {
        if (raw.isBlank()) return emptyList()
        val segments = mutableListOf<MathSegment>()
        var cursor = 0
        for (match in DISPLAY_BLOCK_REGEX.findAll(raw)) {
            if (match.range.first > cursor) {
                val prose = formatInlineMath(raw.substring(cursor, match.range.first))
                if (prose.isNotBlank()) segments.add(MathSegment.Prose(prose))
            }
            val inner = (match.groupValues[1].ifBlank { match.groupValues[2] }).trim()
            if (inner.isNotEmpty()) {
                segments.add(MathSegment.DisplayFormula(convertLatex(inner)))
            }
            cursor = match.range.last + 1
        }
        if (cursor < raw.length) {
            val tail = formatInlineMath(raw.substring(cursor))
            if (tail.isNotBlank()) segments.add(MathSegment.Prose(tail))
        }
        return segments
    }

    fun formatInlineMath(text: String): String {
        var out = INLINE_PAREN_REGEX.replace(text) { m -> convertLatex(m.groupValues[1]) }
        out = INLINE_DOLLAR_REGEX.replace(out) { m -> convertLatex(m.groupValues[1]) }
        return out
    }

    /**
     * Converts LaTeX commands inside an expression into clean Unicode math text.
     */
    fun convertLatex(expr: String): String {
        var s = expr.trim()
        // Unwrap \text{...}, \mathrm{...}, \mathbf{...}
        s = unwrapCommand(s, "\\text")
        s = unwrapCommand(s, "\\mathrm")
        s = unwrapCommand(s, "\\mathbf")

        // Convert \frac{a}{b} -> a / b (or (a) / (b) if compound)
        s = replaceFractions(s)

        // Convert \sqrt{x} -> √(x)
        s = replaceSqrt(s)

        // Replace symbols & Greek letters
        for ((cmd, uni) in GREEK_AND_SYMBOLS) {
            s = s.replace(cmd, uni)
        }

        // Replace simple superscripts ^{2} or ^2
        s = replaceSuperscripts(s)

        // Clean stray braces & multiple spaces
        s = s.replace("\\left", "").replace("\\right", "")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    private fun unwrapCommand(input: String, cmd: String): String {
        var s = input
        var idx = s.indexOf("$cmd{")
        while (idx >= 0) {
            val braceStart = idx + cmd.length
            val braceEnd = findMatchingBrace(s, braceStart)
            if (braceEnd <= braceStart) break
            val inner = s.substring(braceStart + 1, braceEnd)
            s = s.substring(0, idx) + inner + s.substring(braceEnd + 1)
            idx = s.indexOf("$cmd{")
        }
        return s
    }

    private fun replaceFractions(input: String): String {
        var s = input
        var idx = s.indexOf("\\frac{")
        while (idx >= 0) {
            val numStart = idx + 5
            val numEnd = findMatchingBrace(s, numStart)
            if (numEnd <= numStart || numEnd + 1 >= s.length || s[numEnd + 1] != '{') break
            val denStart = numEnd + 1
            val denEnd = findMatchingBrace(s, denStart)
            if (denEnd <= denStart) break
            val num = s.substring(numStart + 1, numEnd).trim()
            val den = s.substring(denStart + 1, denEnd).trim()
            val numFmt = if (num.contains(' ') || num.contains('+') || num.contains('-')) "($num)" else num
            val denFmt = if (den.contains(' ') || den.contains('+') || den.contains('-')) "($den)" else den
            val replacement = "$numFmt / $denFmt"
            s = s.substring(0, idx) + replacement + s.substring(denEnd + 1)
            idx = s.indexOf("\\frac{")
        }
        return s
    }

    private fun replaceSqrt(input: String): String {
        var s = input
        var idx = s.indexOf("\\sqrt{")
        while (idx >= 0) {
            val bStart = idx + 5
            val bEnd = findMatchingBrace(s, bStart)
            if (bEnd <= bStart) break
            val inner = s.substring(bStart + 1, bEnd).trim()
            s = s.substring(0, idx) + "√($inner)" + s.substring(bEnd + 1)
            idx = s.indexOf("\\sqrt{")
        }
        return s
    }

    private fun replaceSuperscripts(input: String): String {
        var s = Regex("""\^\{([0-9+\-n]+)\}""").replace(input) { m ->
            m.groupValues[1].map { SUPERSCRIPTS[it] ?: it }.joinToString("")
        }
        s = Regex("""\^([0-9n])""").replace(s) { m ->
            SUPERSCRIPTS[m.groupValues[1][0]]?.toString() ?: m.groupValues[0]
        }
        return s
    }

    private fun findMatchingBrace(s: String, openIdx: Int): Int {
        if (openIdx < 0 || openIdx >= s.length || s[openIdx] != '{') return -1
        var depth = 0
        for (i in openIdx until s.length) {
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }
}
