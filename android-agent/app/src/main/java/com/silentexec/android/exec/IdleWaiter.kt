package com.silentexec.android.exec

import com.silentexec.android.core.ScreenJournal

/**
 * Event-driven UI settling waiter.
 * Monitors AccessibilityEvent timestamps (TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOW_CONTENT_CHANGED)
 * and returns early as soon as the screen has been quiet for [quietWindowMs] (250ms)
 * after an action, up to a hard ceiling of [maxWaitMs] (1500ms).
 */
object IdleWaiter {

    const val DEFAULT_QUIET_WINDOW_MS = 250L
    const val DEFAULT_MAX_WAIT_MS = 1500L

    fun awaitSettled(
        maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
        quietWindowMs: Long = DEFAULT_QUIET_WINDOW_MS,
        pollIntervalMs: Long = 25L,
        isCancelled: () -> Boolean = { false },
        nowMs: () -> Long = { System.currentTimeMillis() },
        lastEventTimeProvider: () -> Long = { SilentExecAccessibilityService.lastAccessibilityEventAtMs.get() },
        sleepFn: (Long) -> Unit = { Thread.sleep(it) }
    ): Boolean {
        if (maxWaitMs <= 0L) return true
        val startTime = nowMs()
        val deadline = startTime + maxWaitMs

        while (!isCancelled()) {
            val current = nowMs()
            val lastEvent = lastEventTimeProvider()
            val quietSince = maxOf(startTime, lastEvent)
            if (current - quietSince >= quietWindowMs) {
                return true
            }
            if (current >= deadline) {
                return false
            }
            val nextWake = minOf(
                pollIntervalMs,
                (quietSince + quietWindowMs - current).coerceAtLeast(1L),
                (deadline - current).coerceAtLeast(1L)
            )
            try {
                sleepFn(nextWake)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    fun awaitSettled(
        maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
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
