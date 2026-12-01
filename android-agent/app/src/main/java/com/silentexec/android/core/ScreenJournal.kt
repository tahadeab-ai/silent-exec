package com.silentexec.android.core

import java.security.MessageDigest

/**
 * Single-Full-Screen + 1-Line History Compression and Digit-Agnostic Loop Detection
 * (inspired by OpenPhoneUse MIT + ClosePaw Apache-2.0).
 */
class ScreenJournal {

    private val entries = mutableListOf<String>()
    private var currentScreenLines: List<String> = emptyList()
    private var currentPackage: String = ""
    private val recentHashes = mutableListOf<String>()
    private var lastStuckWarning: String? = null

    fun recordCurrentScreen(packageName: String, compressedLines: List<String>) {
        currentPackage = packageName
        currentScreenLines = compressedLines
        val hash = computeDigitAgnosticHash(packageName, compressedLines)
        recentHashes.add(hash)
        if (recentHashes.size > 6) {
            recentHashes.removeAt(0)
        }
        lastStuckWarning = if (isStuck()) {
            "WARNING: Screen unchanged after last action. Try a different element, scroll, or back."
        } else {
            null
        }
    }

    fun appendDigest(
        stepIndex: Int,
        packageName: String,
        actionDescription: String,
        outcome: String
    ) {
        val pkg = packageName.ifBlank { "unknown" }
        entries.add("Step $stepIndex: [$pkg] $actionDescription -> $outcome")
    }

    fun historyLines(): List<String> = entries.toList()

    fun currentScreen(): List<String> = currentScreenLines

    fun stuckWarning(): String? = lastStuckWarning

    fun consecutiveSameScreenCount(): Int {
        if (recentHashes.isEmpty()) return 0
        val latest = recentHashes.last()
        var count = 0
        for (i in recentHashes.indices.reversed()) {
            if (recentHashes[i] == latest) count++ else break
        }
        return count
    }

    fun isStuck(): Boolean = consecutiveSameScreenCount() >= 2

    fun reset() {
        entries.clear()
        currentScreenLines = emptyList()
        currentPackage = ""
        recentHashes.clear()
        lastStuckWarning = null
    }

    companion object {
        private val DIGIT_REGEX = Regex("\\d+")
        private val COORD_REGEX = Regex("\\(\\d+,\\d+\\)")

        /**
         * Computes a digit-agnostic hash of package + top element labels so clocks,
         * timestamps, or view counts do not mask an unchanged screen.
         */
        fun computeDigitAgnosticHash(packageName: String, lines: List<String>): String {
            val normalizedTop = lines.take(12).joinToString("|") { line ->
                line.replace(COORD_REGEX, "")
                    .replace(DIGIT_REGEX, "#")
                    .trim()
                    .lowercase()
            }
            val payload = "${packageName.trim().lowercase()}::$normalizedTop"
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
