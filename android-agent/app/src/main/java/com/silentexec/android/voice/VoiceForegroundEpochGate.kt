package com.silentexec.android.voice

/**
 * Retained owner boundary for foreground-only experimental voice work.
 * MainActivity is the only lifecycle issuer. Tokens carry no Activity,
 * Context, view or coroutine; they are safe to retain on a draining worker.
 * Revocation signals cancellation, never releases native or asset leases.
 */
internal class VoiceForegroundEpochGate {
    internal class Epoch internal constructor() {
        private val lock = Any()
        @Volatile private var active = true
        private val cancellations = java.util.IdentityHashMap<Any, () -> Unit>()

        fun isActive(): Boolean = active

        /** At most one transition and one draft owner, bound to exact work identity. */
        fun bindCancellation(identity: Any, cancel: () -> Unit): Boolean = synchronized(lock) {
            if (!active || cancellations.containsKey(identity) || cancellations.size >= 2) false
            else { cancellations[identity] = cancel; true }
        }

        /** A stale completion cannot detach a newer work item. */
        fun detachCancellation(identity: Any) = synchronized(lock) {
            cancellations.remove(identity)
            Unit
        }

        internal fun invalidate(): List<() -> Unit> = synchronized(lock) {
            if (!active) return@synchronized emptyList()
            active = false
            cancellations.values.toList().also { cancellations.clear() }
        }
    }

    private val lock = Any()
    private var current: Epoch? = null
    private var quarantined = false

    /** Issue a new identity after the caller has proved resumed runtime ownership. */
    fun resume(): Epoch? {
        val epoch = Epoch()
        val cancellation = synchronized(lock) {
            if (quarantined) return null
            current?.invalidate().orEmpty().also { current = epoch }
        }
        cancelAll(cancellation)
        return epoch.takeIf { owns(it) }
    }

    /** Old Activity teardown cannot revoke a replacement Activity's epoch. */
    fun pause(epoch: Epoch) {
        val cancellation = synchronized(lock) {
            if (current !== epoch) return
            current = null
            epoch.invalidate()
        }
        cancelAll(cancellation)
    }

    fun retire() {
        val cancellation = synchronized(lock) {
            current?.invalidate().orEmpty().also { current = null }
        }
        cancelAll(cancellation)
    }

    fun owns(epoch: Epoch): Boolean = synchronized(lock) {
        !quarantined && current === epoch && epoch.isActive()
    }

    private fun cancelAll(cancellations: List<() -> Unit>) {
        // Signal each independently outside all locks. An unexpected callback
        // exception denies future voice admission; it cannot attest native or
        // asset cleanup. Ordinary runtime work remains guarded by its own lease.
        var failed = false
        for (cancel in cancellations) {
            try { cancel() } catch (_: Exception) { failed = true }
        }
        if (failed) {
            val replacement = synchronized(lock) {
                quarantined = true
                current?.invalidate().orEmpty().also { current = null }
            }
            for (cancel in replacement) {
                try { cancel() } catch (_: Exception) { /* Already fail-closed. */ }
            }
        }
    }
}
