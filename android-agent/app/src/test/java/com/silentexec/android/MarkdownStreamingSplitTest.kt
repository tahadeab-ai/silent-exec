package com.silentexec.android

import com.silentexec.android.ui.components.MarkdownParser
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownStreamingSplitTest {
    @Test
    fun optimizedSplitMatchesLegacyAcrossDeterministicMarkdownFragments() {
        val atoms = listOf(
            "", "\n", "\n\n", "\n\n\n", "paragraph", "نص", "  ",
            "\r\n\r\n", "\t", "| a | b |", "| :--- | ---: |", ":--- | ---:",
            "```", "```kotlin", "\u0060\u0060", "\u0060\u0060\u0060\u0060",
            "\u0060\u0060\u0060\u0060\u0060\u0060\u0060\u0060"
        )
        val explicitCases = listOf(
            "", "\n\n", "\n\n\n", "intro\n\n\nlive",
            "intro\n\n```kotlin\n\nval x = 0\n\n",
            "intro\n\n```kotlin\n\nval x = 0\n\n```\n\ntail",
            "intro\n\n| heading | value |\n\n| --- | --- |\n\n| one | two |",
            "intro\n\n| heading | value |\n\n:--- | ---:\n\nrest"
        )
        val random = Random(680)
        val generated = List(1500) {
            buildString {
                repeat(random.nextInt(0, 35)) { append(atoms[random.nextInt(atoms.size)]) }
            }
        }
        for (input in explicitCases + generated) {
            assertEquals("Streaming input: ${input.replace("\n", "\\n")}",
                legacySplitIndex(input), MarkdownParser.findSafeStreamingSplitIndex(input))
        }
    }

    @Test
    fun longUnclosedFenceKeepsLatestSafeBoundaryBeforeCode() {
        val prefix = "intro\n\nsummary"
        val openCode = "```kotlin\n" + "val x = 0\n\n".repeat(12_000)
        val input = "$prefix\n\n$openCode"
        assertEquals(prefix.length, MarkdownParser.findSafeStreamingSplitIndex(input))
        val closedCode = "$input```\n\nnext paragraph"
        assertEquals(closedCode.lastIndexOf("\n\n"), MarkdownParser.findSafeStreamingSplitIndex(closedCode))
    }

    private fun legacySplitIndex(input: String): Int {
        var searchEnd = input.length
        while (searchEnd > 0) {
            val idx = input.lastIndexOf("\n\n", startIndex = (searchEnd - 1).coerceAtLeast(0))
            if (idx <= 0) return -1
            val prefix = input.substring(0, idx)
            val suffix = input.substring(idx + 2)
            if (FENCE.findAll(prefix).count() % 2 != 0) {
                searchEnd = idx
                continue
            }
            val before = prefix.substringAfterLast('\n').trim()
            val after = suffix.substringBefore('\n').trim()
            if (before.startsWith("|") && (TABLE_SEPARATOR.matches(after) || after.startsWith("|"))) {
                searchEnd = idx
                continue
            }
            return idx
        }
        return -1
    }

    private companion object {
        val TABLE_SEPARATOR = Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$")
        val FENCE = Regex("```")
    }
}
