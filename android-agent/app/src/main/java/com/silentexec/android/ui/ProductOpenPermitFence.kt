package com.silentexec.android.ui

import java.util.concurrent.atomic.AtomicReference

/**
 * Pure process-local state for one actual approved app-open permit. The
 * exact engine lock is bound once; no Android, user callback or other lock
 * is acquired here. Revocation/focus loss and the launch claim compete at
 * one atomic state transition, never through independent predicates.
 */
internal class ProductOpenPermitFence {
    private data class State(
        val engine: Any? = null,
        val engineLock: Any? = null,
        val service: Any? = null,
        val focused: Boolean = true,
        val claimed: Boolean = false,
        val revoked: Boolean = false,
        val completed: Boolean = false
    )

    internal class ClaimSnapshot internal constructor(internal val identity: Any)
    private val state = AtomicReference(State())

    private fun State.live() = !revoked && !completed
    private fun State.canClaim(engine: Any, lock: Any, service: Any?) =
        live() && focused && !claimed && this.engine === engine && engineLock === lock &&
            service != null && this.service === service

    fun current(): Boolean = state.get().live()
    fun hostFocused(): Boolean = state.get().let { it.live() && it.focused && !it.claimed }
    fun claimedLaunch(): Boolean = state.get().claimed

    fun serviceCurrent(service: Any?): Boolean {
        while (true) {
            val before = state.get()
            if (!before.live() || before.service == null) return false
            if (service === before.service) return true
            // A detected disconnect/rebind permanently revokes this permit;
            // restoring the old referent later cannot revive host evidence.
            if (state.compareAndSet(before, before.copy(revoked = true))) return false
        }
    }

    fun bind(engine: Any, lock: Any, service: Any): Boolean {
        while (true) {
            val before = state.get()
            if (!before.live() || !before.focused || before.claimed ||
                before.engine != null || before.engineLock != null) return false
            if (state.compareAndSet(before, before.copy(engine = engine, engineLock = lock, service = service))) return true
        }
    }

    fun focusChanged(hasFocus: Boolean) {
        while (true) {
            val before = state.get()
            // A false focus event that wins before launch admission is
            // irreversible. Only an already-claimed launch expects transfer.
            val after = before.copy(focused = hasFocus,
                revoked = before.revoked || (!hasFocus && !before.claimed))
            if (state.compareAndSet(before, after)) return
        }
    }

    fun revoke() {
        while (true) {
            val before = state.get()
            if (before.revoked || state.compareAndSet(before, before.copy(revoked = true))) return
        }
    }

    // The verified terminal and revocation compete on the same state.
    // Caller already holds the actual engine checkpoint lock.
    fun settleVerified(engine: Any, lock: Any, service: Any?): Boolean {
        if (!Thread.holdsLock(lock)) return false
        val before = state.get()
        if (!before.live() || !before.claimed || before.engine !== engine ||
            before.engineLock !== lock || service == null || before.service !== service) return false
        return state.compareAndSet(before, before.copy(completed = true))
    }

    fun finish() {
        while (true) {
            val before = state.get()
            if (before.completed || state.compareAndSet(before, before.copy(completed = true))) return
        }
    }

    /**
     * Capture and commit are split only to keep an explicit exact CAS
     * witness. A concurrent focus/revoke change invalidates the witness;
     * no retry from a newly observed state is permitted for this claim.
     */
    internal fun captureClaim(engine: Any, lock: Any, service: Any?): ClaimSnapshot? {
        if (!Thread.holdsLock(lock)) return null
        val before = state.get()
        if (before.engine !== engine || before.engineLock !== lock) return null
        if (!serviceCurrent(service)) return null
        return if (before.canClaim(engine, lock, service)) ClaimSnapshot(before) else null
    }

    internal fun commitClaim(engine: Any, lock: Any, service: Any?, snapshot: ClaimSnapshot): Boolean {
        if (!Thread.holdsLock(lock)) return false
        val before = snapshot.identity as? State ?: return false
        if (before.engine !== engine || before.engineLock !== lock || !serviceCurrent(service)) return false
        if (!before.canClaim(engine, lock, service)) return false
        return state.compareAndSet(before, before.copy(claimed = true))
    }
}
