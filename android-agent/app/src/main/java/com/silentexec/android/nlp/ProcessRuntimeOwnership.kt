package com.silentexec.android.nlp

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-level ownership contract for the native runtimes. One instance must
 * be shared by all session owners of the process-wide GGUF state. This class
 * does not load, cancel or unload any model. Ordinary work is shared within
 * one admitted owner; exclusive work must be requested explicitly.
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

    /**
     * Exclusive worker completion is an explicit cleanup attestation.
     * Closing a coroutine/UI request is not proof that native resources closed.
     */
    internal class ExclusiveWork internal constructor(
        private val current: () -> Boolean,
        private val onFinished: (Boolean) -> Unit
    ) {
        private val finished = AtomicBoolean(false)

        fun isActive(): Boolean = !finished.get() && current()

        fun finish(cleanupSucceeded: Boolean) {
            if (finished.compareAndSet(false, true)) onFinished(cleanupSucceeded)
        }
    }

    private class Slot(val owner: Owner) {
        var workers = 0
        var exclusiveToken: Any? = null
        var quarantined = false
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
        slot?.let { it.owner === owner && !it.retiring && !it.quarantined } == true
    }

    fun tryStartWork(owner: Owner): Work? = synchronized(lock) {
        val current = slot
        if (current == null || current.owner !== owner || current.retiring ||
            current.quarantined || current.exclusiveToken != null) {
            null
        } else {
            check(current.workers < Int.MAX_VALUE)
            current.workers++
            Work { workerReturned(owner) }
        }
    }

    /** Only an idle current owner can switch to an exclusive native worker. */
    fun tryStartExclusiveWork(owner: Owner): ExclusiveWork? = synchronized(lock) {
        val current = slot
        if (current == null || current.owner !== owner || current.retiring ||
            current.quarantined || current.workers != 0 || current.exclusiveToken != null) {
            return@synchronized null
        }
        val token = Any()
        current.exclusiveToken = token
        current.workers = 1
        ExclusiveWork(
            { isExclusiveActive(owner, token) },
            { success -> exclusiveReturned(owner, token, success) }
        )
    }

    fun isExclusiveBusy(owner: Owner): Boolean = synchronized(lock) {
        slot?.let { it.owner === owner && (it.exclusiveToken != null || it.quarantined) } == true
    }

    private fun isExclusiveActive(owner: Owner, token: Any): Boolean = synchronized(lock) {
        slot?.let {
            it.owner === owner && it.exclusiveToken === token && !it.retiring && !it.quarantined
        } == true
    }

    /**
     * Lifecycle-only hold around a stop request. It grants NO native access
     * and must be accepted even while an exclusive worker owns the runtime.
     * SessionRuntimeOwner serializes this reservation with final retirement.
     */
    fun tryStartRetirementHold(owner: Owner): Work? = synchronized(lock) {
        val current = slot
        if (current == null || current.owner !== owner || current.retiring) return@synchronized null
        check(current.workers < Int.MAX_VALUE)
        current.workers++
        Work { workerReturned(owner) }
    }

    private fun exclusiveReturned(owner: Owner, token: Any, cleanupSucceeded: Boolean) {
        val ready = synchronized(lock) {
            val current = slot
            if (current == null || current.owner !== owner || current.exclusiveToken !== token) return
            check(current.workers > 0)
            current.exclusiveToken = null
            if (!cleanupSucceeded) current.quarantined = true
            current.workers--
            takeCleanupIfDrained(current)
        }
        ready?.invoke()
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
            !current.retiring || !current.cleanupDispatched || current.workers != 0 ||
            current.quarantined || current.exclusiveToken != null) {
            false
        } else {
            slot = null
            true
        }
    }
}
