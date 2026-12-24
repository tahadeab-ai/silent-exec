package com.silentexec.android.nlp

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-level ownership contract for the native runtimes. One instance must
 * be shared by all session owners of the process-wide GGUF state. This class
 * does not load, cancel or unload any model and is not yet connected to the UI.
 *
 * Acquire an owner before any native access, reserve work before dispatch, and
 * close the work lease only when the actual worker returns (or was prevented
 * from starting). Cancellation of an awaiting coroutine is not a drain.
 * Retirement closes admission immediately. The callback must only enqueue
 * cleanup off the UI thread; it runs outside the monitor, at most once.
 * Release ownership only after all native resources are actually closed.
 */
internal class ProcessRuntimeOwnership {
    internal class Owner internal constructor()

    internal class Work internal constructor(private val onClosed: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) onClosed()
        }
    }

    private class Slot(val owner: Owner) {
        var workers = 0
        var retiring = false
        var cleanupDispatched = false
        var onDrained: (() -> Unit)? = null
    }

    private val lock = Any()
    private var slot: Slot? = null

    fun tryAcquire(): Owner? = synchronized(lock) {
        if (slot != null) null else Owner().also { slot = Slot(it) }
    }

    fun isActive(owner: Owner): Boolean = synchronized(lock) {
        slot?.let { it.owner === owner && !it.retiring } == true
    }

    fun tryStartWork(owner: Owner): Work? = synchronized(lock) {
        val current = slot
        if (current == null || current.owner !== owner || current.retiring) {
            null
        } else {
            check(current.workers < Int.MAX_VALUE)
            current.workers++
            Work { workerReturned(owner) }
        }
    }

    /**
     * Called once for final destruction, never for configuration recreation.
     * If posting cleanup fails or cleanup itself fails, leave this owner in
     * retirement: a new owner must not race uncertain native resource state.
     */
    fun beginRetirement(owner: Owner, scheduleCleanup: () -> Unit): Boolean {
        val ready = synchronized(lock) {
            val current = slot
            if (current == null || current.owner !== owner || current.retiring) return false
            current.retiring = true
            current.onDrained = scheduleCleanup
            takeCleanupIfDrained(current)
        }
        ready?.invoke()
        return true
    }

    private fun workerReturned(owner: Owner) {
        val ready = synchronized(lock) {
            val current = slot
            if (current == null || current.owner !== owner) return
            check(current.workers > 0)
            current.workers--
            takeCleanupIfDrained(current)
        }
        ready?.invoke()
    }

    // Monitor held. Take (rather than copy) the single cleanup callback.
    private fun takeCleanupIfDrained(current: Slot): (() -> Unit)? {
        if (!current.retiring || current.workers != 0 || current.cleanupDispatched) return null
        val callback = checkNotNull(current.onDrained)
        current.cleanupDispatched = true
        current.onDrained = null
        return callback
    }

    /**
     * Invoke only after the owner has successfully closed both runtime
     * instances and their owning executors. A stale completion cannot release
     * a replacement owner. False does not release uncertain resources.
     */
    fun finishRetirement(owner: Owner, cleanupSucceeded: Boolean): Boolean = synchronized(lock) {
        val current = slot
        if (!cleanupSucceeded || current == null || current.owner !== owner ||
            !current.retiring || !current.cleanupDispatched || current.workers != 0) {
            false
        } else {
            slot = null
            true
        }
    }
}
