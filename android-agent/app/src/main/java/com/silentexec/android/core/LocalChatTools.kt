package com.silentexec.android.core

import java.math.BigDecimal
import java.math.MathContext
import java.util.Locale

/**
 * Bounded local-only operations on explicit chat text. They perform no IO,
 * access no files or device APIs, and never evaluate executable expressions.
 */
internal object LocalChatTools {
    const val MAX_TEXT_CHARS = 8192
    private val wordPattern = Regex("[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}]*")

    fun normalizeNumbers(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            append(when (ch) {
                in '٠'..'٩' -> '0' + (ch - '٠')
                in '۰'..'۹' -> '0' + (ch - '۰')
                '٫' -> '.'
                else -> ch
            })
        }
    }

    private fun checkedText(input: String): String {
        require(input.isNotBlank() && input.length <= MAX_TEXT_CHARS)
        return input
    }

    fun textStats(input: String, ar: Boolean = false): String {
        val text = checkedText(input)
        val chars = text.codePointCount(0, text.length)
        val words = wordPattern.findAll(text).count()
        val lines = text.lineSequence().count()
        return if (ar) "المحارف (Unicode): $chars\nالكلمات: $words\nالأسطر: $lines"
        else "Unicode code points: $chars\nWords: $words\nLines: $lines"
    }

    /**
     * RFC 4180-style comma-separated shape check with LF/CRLF support.
     * Every record (including a header, if present) is counted. Quoted
     * newlines and escaped quotes are respected; no formula is evaluated.
     */
    fun csvShape(input: String, ar: Boolean = false): String {
        val text = checkedText(input)
        var rows = 0
        var columns = 1
        var minCols = Int.MAX_VALUE
        var maxCols = 0
        var inQuote = false
        var afterQuote = false
        var fieldStart = true
        var rowHasInput = false
        var i = 0

        fun finishRow() {
            rows++
            minCols = minOf(minCols, columns)
            maxCols = maxOf(maxCols, columns)
            columns = 1
            fieldStart = true
            afterQuote = false
            rowHasInput = false
        }

        while (i < text.length) {
            val ch = text[i]
            if (inQuote) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') i++
                    else {
                        inQuote = false
                        afterQuote = true
                    }
                }
                i++
                continue
            }
            when (ch) {
                ',' -> {
                    columns++
                    fieldStart = true
                    afterQuote = false
                    rowHasInput = true
                }
                '\r', '\n' -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    finishRow()
                }
                '"' -> {
                    require(fieldStart && !afterQuote)
                    inQuote = true
                    fieldStart = false
                    rowHasInput = true
                }
                else -> {
                    require(!afterQuote)
                    fieldStart = false
                    rowHasInput = true
                }
            }
            i++
        }
        require(!inQuote)
        if (rowHasInput || columns > 1 || afterQuote) finishRow()
        require(rows > 0)
        return if (ar) {
            "السجلات (شاملة العنوان إن وُجد): $rows\nأعمدة كل سجل: $minCols–$maxCols\n" +
                if (minCols == maxCols) "شكل منتظم" else "تحذير: سجلات بأعداد أعمدة مختلفة"
        } else {
            "Records (including header, if present): $rows\nColumns per record: $minCols–$maxCols\n" +
                if (minCols == maxCols) "Rectangular shape" else "Warning: inconsistent column counts"
        }
    }

    private data class UnitFactor(val dimension: String, val factor: BigDecimal)
    private val units = mapOf(
        "mm" to UnitFactor("length", BigDecimal("0.001")),
        "cm" to UnitFactor("length", BigDecimal("0.01")),
        "m" to UnitFactor("length", BigDecimal.ONE),
        "km" to UnitFactor("length", BigDecimal("1000")),
        "g" to UnitFactor("mass", BigDecimal("0.001")),
        "kg" to UnitFactor("mass", BigDecimal.ONE),
        "s" to UnitFactor("time", BigDecimal.ONE),
        "min" to UnitFactor("time", BigDecimal("60")),
        "h" to UnitFactor("time", BigDecimal("3600"))
    )
    private val conversionPattern = Regex(
        "^([+-]?(?:[0-9]{1,18}(?:\\.[0-9]{1,12})?|\\.[0-9]{1,12}))\\s+([a-z]+)\\s+(?:to|إلى|الى)\\s+([a-z]+)$"
    )

    fun isUnitConversionExpression(input: String): Boolean {
        if (input.length !in 1..128) return false
        val match = conversionPattern.matchEntire(normalizeNumbers(input.trim()).lowercase(Locale.ROOT)) ?: return false
        return match.groupValues[2] in units && match.groupValues[3] in units
    }

    fun convertUnits(input: String): String {
        require(input.length in 1..128)
        val match = requireNotNull(conversionPattern.matchEntire(normalizeNumbers(input.trim()).lowercase(Locale.ROOT)))
        val (number, from, to) = match.destructured
        val a = requireNotNull(units[from])
        val b = requireNotNull(units[to])
        require(a.dimension == b.dimension)
        val base = number.toBigDecimal().multiply(a.factor)
        val exact = runCatching { base.divide(b.factor) }.getOrNull()
        val converted = (exact ?: base.divide(b.factor, MathContext.DECIMAL128)).stripTrailingZeros().toPlainString()
        return (if (exact == null) "≈ " else "") + converted + " " + to
    }
}
