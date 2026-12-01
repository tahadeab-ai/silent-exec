package com.silentexec.android.exec

import com.silentexec.android.core.ScreenJournal

/**
 * Event-driven UI settling waiter (inspired by OpenPhoneUse MIT).
 * Polls UI snapshots and returns early as soon as two consecutive snapshots
 * 150ms apart match and no ProgressBar is actively blocking, up to maxWaitMs (1500ms).
 */
object IdleWaiter {

    fun awaitSettled(
        maxWaitMs: Long = 1500L,
        pollIntervalMs: Long = 150L,
        isCancelled: () -> Boolean = { false },
        snapshotProvider: () -> Pair<String, List<String>>
    ): Boolean {
        if (maxWaitMs <= 0L) return true
        val deadline = System.currentTimeMillis() + maxWaitMs
        var previousHash: String? = null

        while (System.currentTimeMillis() < deadline && !isCancelled()) {
            val (pkg, lines) = snapshotProvider()
            val hasProgressBar = lines.any { it.contains("ProgressBar", ignoreCase = true) }
            val currentHash = ScreenJournal.computeDigitAgnosticHash(pkg, lines)

            if (!hasProgressBar && lines.isNotEmpty() && previousHash == currentHash) {
                return true
            }
            previousHash = currentHash

            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            try {
                Thread.sleep(minOf(pollIntervalMs, remaining))
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }
}
