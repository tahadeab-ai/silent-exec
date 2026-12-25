package com.silentexec.android.exec

/**
 * A task-scoped, local settling signal. It never starts tasks or authorizes actions.
 *
 * The adapter must provide Android SystemClock.uptimeMillis for [uptimeMs] and
 * pass only window-state/content events carrying their original uptime timestamp.
 * Each step requires a newly verified active window; a settled result is only
 * a hint to re-observe it, not proof of active-window identity or action success.
 */
internal class TaskWindowSettler(private val uptimeMs: () -> Long) {
    class TaskLease internal constructor()
    class StepLease internal constructor()

    data class WindowKey(val packageName: String, val windowId: Int, val orientation: Int) {
        init {
            require(packageName.isNotBlank() && windowId >= 0)
        }
    }

    enum class EventKind { WINDOW_STATE, WINDOW_CONTENT, OTHER }
    enum class Result { PENDING, SETTLED, TIMED_OUT, INVALIDATED, CLOCK_INVALID, INTERRUPTED }

    private class Step(
        val lease: StepLease,
        val window: WindowKey,
        val startedAt: Long,
        val quietMs: Long,
        val maxWaitMs: Long
    ) {
        var lastClock = startedAt
        var lastEventAt = startedAt
        var quietSince = startedAt
        var terminal: Result? = null
    }

    private val monitor = java.lang.Object()
    private var lastObservedClock = -1L
    private var task: TaskLease? = null
    private var step: Step? = null

    /** The caller invokes this only for an explicitly started foreground task. */
    fun beginTask(): TaskLease? = synchronized(monitor) {
        if (task != null) return@synchronized null
        TaskLease().also { task = it }
    }

    /** A fresh step invalidates the previous step, even when its window key matches. */
    fun arm(
        owner: TaskLease,
        window: WindowKey,
        quietMs: Long = 250L,
        maxWaitMs: Long = 1500L
    ): StepLease? = synchronized(monitor) {
        require(quietMs in 1L..maxWaitMs && maxWaitMs in 1L..1500L)
        if (task !== owner) return@synchronized null
        step = null
        monitor.notifyAll()
        val now = monotonicNow() ?: return@synchronized null
        StepLease().also { step = Step(it, window, now, quietMs, maxWaitMs) }
    }

    /** Snapshot only the opaque lease, never content. The event must carry its original timestamp. */
    fun activeStep(): StepLease? = synchronized(monitor) { step?.lease }

    /**
     * Route one allowed event using the lease captured by the adapter. Old leases,
     * wrong windows/rotations, pre-arm timestamps, future timestamps, duplicates and
     * out-of-order timestamps are ignored. Accepted events coalesce to one timestamp.
     * The quiet interval starts at delivery (not an earlier queued event's time).
     */
    fun offer(
        lease: StepLease,
        window: WindowKey,
        kind: EventKind,
        eventUptimeMs: Long
    ): Boolean = synchronized(monitor) {
        if (kind == EventKind.OTHER) return@synchronized false
        val s = step?.takeIf { it.lease === lease && it.window == window } ?: return@synchronized false
        if (s.terminal != null) return@synchronized false
        val now = readClock(s) ?: return@synchronized false
        if (now - s.startedAt >= s.maxWaitMs) {
            terminate(s, Result.TIMED_OUT)
            return@synchronized false
        }
        if (eventUptimeMs <= s.lastEventAt || eventUptimeMs > now) return@synchronized false
        s.lastEventAt = eventUptimeMs
        s.quietSince = now
        monitor.notifyAll()
        true
    }

    /** Stop or invalidate only the specified current step. No stale cancellation can affect a new step. */
    fun invalidate(lease: StepLease): Boolean = synchronized(monitor) {
        if (step?.lease !== lease) return@synchronized false
        step = null
        monitor.notifyAll()
        true
    }

    /** End ownership on Stop, task completion, service disconnect or failure. */
    fun endTask(owner: TaskLease): Boolean = synchronized(monitor) {
        if (task !== owner) return@synchronized false
        task = null
        step = null
        monitor.notifyAll()
        true
    }

    /**
     * Check current ownership and hard deadline without consuming the quiet
     * interval. The executor uses this before the first dispatch (and fallback).
     */
    fun isLive(lease: StepLease): Boolean = synchronized(monitor) {
        val s = step?.takeIf { it.lease === lease } ?: return@synchronized false
        if (s.terminal != null) return@synchronized false
        val now = readClock(s) ?: return@synchronized false
        if (now - s.startedAt >= s.maxWaitMs) {
            terminate(s, Result.TIMED_OUT)
            return@synchronized false
        }
        true
    }

    /** Nonblocking state inspection (also suitable for deterministic tests). */
    fun inspect(lease: StepLease): Result = synchronized(monitor) {
        val s = step?.takeIf { it.lease === lease } ?: return@synchronized Result.INVALIDATED
        evaluate(s)
    }

    /**
     * Worker-thread-only condition wait; no fixed-interval polling and no work queued.
     * A separate monotonic real-time watchdog bounds blocking even with a frozen
     * injected clock. Cancellation wakes the worker immediately via monitor notification.
     */
    fun await(lease: StepLease): Result = synchronized(monitor) {
        val initialStep = step?.takeIf { it.lease === lease } ?: return@synchronized Result.INVALIDATED
        val beganNs = System.nanoTime()
        val budgetNs = initialStep.maxWaitMs * 1_000_000L
        while (true) {
            val s = step?.takeIf { it.lease === lease } ?: return@synchronized Result.INVALIDATED
            if (Thread.currentThread().isInterrupted) {
                step = null
                monitor.notifyAll()
                return@synchronized Result.INTERRUPTED
            }
            val remainingNs = budgetNs - (System.nanoTime() - beganNs)
            if (remainingNs <= 0L) return@synchronized terminate(s, Result.TIMED_OUT)
            val result = evaluate(s)
            if (result != Result.PENDING) return@synchronized result
            val remainingQuiet = s.quietMs - (s.lastClock - s.quietSince)
            val remainingHard = s.maxWaitMs - (s.lastClock - s.startedAt)
            val watchdogMs = (remainingNs + 999_999L) / 1_000_000L
            val wakeMs = minOf(remainingQuiet, remainingHard, watchdogMs).coerceAtLeast(1L)
            try {
                monitor.wait(wakeMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                if (step?.lease !== lease) return@synchronized Result.INVALIDATED
                step = null
                monitor.notifyAll()
                return@synchronized Result.INTERRUPTED
            }
        }
        @Suppress("UNREACHABLE_CODE")
        Result.INVALIDATED
    }

    private fun evaluate(s: Step): Result {
        s.terminal?.let { return it }
        val now = readClock(s) ?: return Result.CLOCK_INVALID
        // Hard deadline takes precedence over a coincident quiet interval.
        if (now - s.startedAt >= s.maxWaitMs) return terminate(s, Result.TIMED_OUT)
        if (now - s.quietSince >= s.quietMs) return terminate(s, Result.SETTLED)
        return Result.PENDING
    }

    private fun monotonicNow(): Long? {
        val now = uptimeMs()
        if (now < 0L || now < lastObservedClock) return null
        lastObservedClock = now
        return now
    }

    private fun readClock(s: Step): Long? {
        val now = monotonicNow()
        if (now == null) {
            terminate(s, Result.CLOCK_INVALID)
            return null
        }
        s.lastClock = now
        return now
    }

    private fun terminate(s: Step, result: Result): Result {
        // A completed lease is immutable. Re-arming or stopping invalidates it.
        if (s.terminal == null) {
            s.terminal = result
            monitor.notifyAll()
        }
        return s.terminal!!
    }
}
