package com.silentexec.android.exec

import java.util.concurrent.atomic.AtomicBoolean

/** Immutable main-thread origin; worker checks only its fence and storage revision. */
internal data class StrictCaptureOrigin(
    val sessionId: String, val mutationRevision: Long, val checkpointRevision: Long,
    val source: String, val mode: String
) {
    override fun toString() = "StrictCaptureOrigin(redacted)"
}

/** Revoked synchronously before releasing the whole-page runtime reservation. */
internal class StrictCaptureSession(val origin: StrictCaptureOrigin) {
    private val open = AtomicBoolean(true)
    fun isOpen(): Boolean = open.get()
    fun matches(current: StrictCaptureOrigin): Boolean = isOpen() && origin == current
    @Synchronized fun revoke() { open.set(false) }
    /**
     * Linearize count-only publication against Stop and checkpoint mutations.
     * Lock order is session -> checkpoint monitor. The callback does only a
     * bounded local publication; failure handling/cancellation belongs outside.
     */
    @Synchronized fun publishIfCurrent(
        current: StrictCaptureOrigin,
        checkpointMonitor: Any,
        checkpointCurrent: () -> Boolean,
        publish: () -> Boolean
    ): Boolean {
        if (!matches(current)) return false
        return synchronized(checkpointMonitor) {
            if (!checkpointCurrent()) false else publish()
        }
    }
}

/** Ephemeral, one-use owner permit. No Android entry points, persistence, or action. */
internal class StrictForegroundCapturePermit(
    private val session: StrictCaptureSession? = null,
    private val nowMs: () -> Long
) {
    private sealed interface State {
        data object Armed : State
        data object Away : State
        data class Captured(val count: Int) : State
        data class Returned(val count: Int) : State
        data object Closed : State
    }
    private val created = nowMs()
    private var state: State = State.Armed
    private fun within(limit: Long): Boolean {
        val elapsed = nowMs() - created
        return session?.isOpen() != false && elapsed >= 0L && elapsed < limit
    }
    @Synchronized fun leave(): Boolean {
        if (!within(CAPTURE_MS) || state !== State.Armed) return false
        state = State.Away
        return true
    }
    @Synchronized fun canRead(): Boolean = within(CAPTURE_MS) && state === State.Away
    @Synchronized fun record(count: Int): Boolean {
        if (count !in 1..MAX_COUNT || !within(CAPTURE_MS) || state !== State.Away) return false
        state = State.Captured(count)
        return true
    }
    /** Any host return before both actual frames revokes the permit. */
    @Synchronized fun returned(): Int? {
        val old = state
        state = if (old is State.Captured && within(RETURN_MS)) State.Returned(old.count) else State.Closed
        return (state as? State.Returned)?.count
    }
    @Synchronized fun returnedCount(): Int? =
        (state as? State.Returned)?.count?.takeIf { within(RETURN_MS) }
    @Synchronized fun stop() { state = State.Closed }
    companion object {
        const val CAPTURE_MS = 30_000L
        const val RETURN_MS = 60_000L
        const val MAX_COUNT = 128
    }
}

/**
 * Read-only abstraction over the native reader. Probes do not expose content.
 * After the first proven target, any failure terminates; no retries or fallback.
 */
internal class StrictForegroundCapture(
    private val permit: StrictForegroundCapturePermit,
    private val valid: () -> Boolean,
    private val probe: () -> StrictGenericWindowIdentity?,
    private val epoch: () -> Long,
    private val frame: (StrictGenericWindowIdentity, () -> Unit) -> StrictGenericPlanningResult,
    private val pause: () -> Unit
) {
    private fun allowed() = permit.canRead() && valid()
    fun capture(): Boolean {
        if (!allowed()) return false
        // At most 60 metadata-only probes, absolute shared permit deadline.
        var window: StrictGenericWindowIdentity? = null
        var probes = 0
        var revision = 0L
        while (window == null && probes < 60) {
            if (!allowed()) return false
            probes++
            val beforeProbe = epoch()
            window = probe()
            if (window != null) {
                if (epoch() != beforeProbe) return false
                revision = beforeProbe
            }
            if (!allowed()) return false
            if (window == null) pause()
        }
        val target = window ?: return false
        val guard: () -> Unit = {
            check(allowed() && epoch() == revision)
        }
        return try {
            guard()
            val first = frame(target, guard) as? StrictGenericPlanningResult.Ready ?: return false
            guard()
            val second = frame(target, guard) as? StrictGenericPlanningResult.Ready ?: return false
            guard()
            val a = first.planningWindow
            val b = second.planningWindow
            if (first === second || a === b || a != b ||
                a.packageName != target.packageName || a.windowId != target.windowId ||
                a.orientation != target.orientation) false
            else permit.record(a.elements.size)
        } catch (_: Exception) { false }
    }
}
