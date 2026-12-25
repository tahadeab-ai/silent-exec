package com.silentexec.android.exec

/**
 * Optional single-task search settling port. No execution or authorization is
 * provided here; the existing deterministic route must independently re-observe
 * and pass its normal indexed action, approval and verification gates.
 */
interface SearchWindowSettling : AutoCloseable {
    enum class State { SETTLED, TIMED_OUT, INVALIDATED, CLOCK_INVALID, INTERRUPTED }
    data class Outcome(val state: State, val acceptedEvents: Int)

    fun arm(window: IndexedPlanningWindow, maxWaitMs: Long): Boolean
    fun isArmed(): Boolean
    fun await(): Outcome
    override fun close()
}

/** The typed scoped execution result cannot imply success without its settling outcome. */
data class ScopedSearchClickExecution(
    val execution: ActionExecutionResult,
    val settling: SearchWindowSettling.Outcome? = null
)

/** A service-instance-local, single-owner adapter; holds only identity/timing metadata. */
internal class ScopedSearchWindowEvents(
    uptimeMs: () -> Long,
    private val readActive: () -> TaskWindowSettler.WindowKey?
) {
    private val lock = Any()
    private val router = TaskWindowSettler(uptimeMs)
    private var session: Session? = null
    private var route: Route? = null

    private class Route(
        val key: TaskWindowSettler.WindowKey,
        val lease: TaskWindowSettler.StepLease
    ) {
        var accepted = 0
    }

    fun begin(): SearchWindowSettling? = synchronized(lock) {
        if (session != null) return@synchronized null
        val owner = router.beginTask() ?: return@synchronized null
        Session(owner).also { session = it }
    }

    /**
     * Called only for original framework window-state/content events. Do not
     * inspect other windows' contents or keep an event object. Off-target events
     * never extend the quiet window. The worker independently rechecks active
     * identity even if no matching event arrives.
     */
    fun offer(packageName: String?, windowId: Int, eventUptimeMs: Long, kind: TaskWindowSettler.EventKind) {
        val current = synchronized(lock) {
            route?.takeIf { packageName == it.key.packageName && windowId == it.key.windowId }
        } ?: return
        // A service Binder/window read is outside the ownership lock so Stop
        // is never held behind it. Recheck the very same route before mutation.
        val active = runCatching(readActive).getOrNull()
        synchronized(lock) {
            if (route !== current) return
            if (active != current.key) {
                router.invalidate(current.lease)
                route = null
                return
            }
            if (router.offer(current.lease, current.key, kind, eventUptimeMs)) current.accepted++
        }
    }

    fun disconnect() = synchronized(lock) { session?.close() }

    private inner class Session(private val owner: TaskWindowSettler.TaskLease) : SearchWindowSettling {
        override fun arm(window: IndexedPlanningWindow, maxWaitMs: Long): Boolean {
            if (window.packageName.isBlank() || window.windowId < 0 || maxWaitMs !in 1L..1500L) return false
            val key = TaskWindowSettler.WindowKey(window.packageName, window.windowId, window.orientation)
            if (runCatching(readActive).getOrNull() != key) return false
            synchronized(lock) {
                if (session !== this) return false
                val quietMs = minOf(IdleWaiter.DEFAULT_QUIET_WINDOW_MS, (maxWaitMs - 1L).coerceAtLeast(1L))
                val lease = router.arm(owner, key, quietMs, maxWaitMs) ?: return false
                route = Route(key, lease)
                return true
            }
        }

        override fun isArmed(): Boolean {
            val current = synchronized(lock) {
                if (session !== this) null else route
            } ?: return false
            val active = runCatching(readActive).getOrNull()
            return synchronized(lock) {
                session === this && route === current && active == current.key && router.isLive(current.lease)
            }
        }

        override fun await(): SearchWindowSettling.Outcome {
            val current = synchronized(lock) {
                if (session !== this) null else route
            } ?: return SearchWindowSettling.Outcome(SearchWindowSettling.State.INVALIDATED, 0)
            val result = router.await(current.lease)
            val active = if (result == TaskWindowSettler.Result.SETTLED) runCatching(readActive).getOrNull() else null
            synchronized(lock) {
                if (session !== this || route !== current) {
                    return SearchWindowSettling.Outcome(SearchWindowSettling.State.INVALIDATED, current.accepted)
                }
                router.invalidate(current.lease)
                route = null
                val state = when (result) {
                    TaskWindowSettler.Result.SETTLED -> if (active == current.key) SearchWindowSettling.State.SETTLED
                        else SearchWindowSettling.State.INVALIDATED
                    TaskWindowSettler.Result.TIMED_OUT -> SearchWindowSettling.State.TIMED_OUT
                    TaskWindowSettler.Result.CLOCK_INVALID -> SearchWindowSettling.State.CLOCK_INVALID
                    TaskWindowSettler.Result.INTERRUPTED -> SearchWindowSettling.State.INTERRUPTED
                    else -> SearchWindowSettling.State.INVALIDATED
                }
                return SearchWindowSettling.Outcome(state, current.accepted)
            }
        }

        override fun close() = synchronized(lock) {
            if (session === this) {
                router.endTask(owner)
                route = null
                session = null
            }
        }
    }
}
