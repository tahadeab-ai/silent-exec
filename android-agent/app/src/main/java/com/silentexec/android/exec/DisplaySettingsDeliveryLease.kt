package com.silentexec.android.exec

/** Owner fence for the short-lived Display verification delivery policy. */
internal class DisplaySettingsDeliveryLease<T : Any>(
    private val readTimeout: () -> Long?,
    private val writeTimeout: (Long) -> Boolean
) {
    private var owner: T? = null
    private var original: Long? = null
    private var restoring = false

    @Synchronized fun reserve(ticket: T): Boolean {
        if (owner != null) return false
        val current = readTimeout() ?: return false
        // The known service policy is 100 ms. Never adopt an unexpected zero
        // (which could belong to a failed earlier restoration) as the original.
        if (current != 100L) return false
        owner = ticket
        original = current
        restoring = false
        if (writeTimeout(0L)) return true
        restore(ticket)
        return false
    }

    @Synchronized fun ready(ticket: T): Boolean =
        owner === ticket && !restoring && readTimeout() == 0L

    @Synchronized fun current(): T? = owner
    @Synchronized fun pendingRestore(ticket: T): Boolean = owner === ticket && restoring

    /** Idempotent owner-only cleanup; keep fence until actual policy readback. */
    @Synchronized fun restore(ticket: T): Boolean {
        if (owner !== ticket) return true
        val value = checkNotNull(original)
        restoring = true
        // Always issue the original policy even if readback still appears
        // unchanged: a previous set(0) may not yet be reflected in readback.
        if (!writeTimeout(value) || readTimeout() != value) return false
        owner = null
        original = null
        restoring = false
        return true
    }
}
