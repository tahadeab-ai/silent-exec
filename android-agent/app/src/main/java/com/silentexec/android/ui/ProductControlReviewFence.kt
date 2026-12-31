package com.silentexec.android.ui

import java.util.concurrent.atomic.AtomicReference

/** Exact review-local touch/evidence ordering; no UI, Android or Binder. */
internal class ProductControlReviewFence {
    enum class Phase { CHECKING, READY, TOUCHING, VERIFYING, VERIFIED, TERMINAL }
    internal class Touch internal constructor(val positive: Boolean, internal val started: Long)
    private var phase = Phase.CHECKING
    private var lastTime = -1L
    private var proofAt = -1L
    private var touch: Touch? = null

    private fun clock(now: Long): Boolean {
        if (now < 0 || now < lastTime) { phase = Phase.TERMINAL; return false }
        lastTime = now
        return true
    }

    @Synchronized fun phase() = phase

    @Synchronized fun beginRefresh(now: Long): Boolean {
        if (phase != Phase.READY || !clock(now) || now - proofAt < 250L) return false
        phase = Phase.CHECKING
        return true
    }

    @Synchronized fun recordActiveProof(now: Long): Boolean {
        if (phase != Phase.CHECKING || !clock(now)) return false
        proofAt = now
        phase = Phase.READY
        return true
    }

    @Synchronized fun beginTouch(positive: Boolean, now: Long): Touch? {
        if (phase != Phase.READY || !clock(now) || now - proofAt !in 0L..500L) return null
        val exact = Touch(positive, now)
        touch = exact
        phase = Phase.TOUCHING
        return exact
    }

    @Synchronized fun finishTouch(exact: Touch, now: Long): Boolean {
        if (!clock(now) || phase != Phase.TOUCHING || touch !== exact ||
            now - exact.started !in 0L..1_000L) { phase = Phase.TERMINAL; return false }
        phase = Phase.VERIFYING
        return true
    }

    @Synchronized fun expireTouch(now: Long): Boolean {
        if (phase != Phase.TOUCHING) return phase == Phase.TERMINAL
        if (!clock(now)) return true
        if (phase == Phase.TOUCHING && now - (touch?.started ?: now) > 1_000L) {
            phase = Phase.TERMINAL; return true
        }
        return phase == Phase.TERMINAL
    }

    @Synchronized fun pendingTouch(): Touch? = touch.takeIf { phase == Phase.VERIFYING }

    @Synchronized fun recordPostTouchProof(exact: Touch, now: Long): Boolean {
        if (!clock(now) || phase != Phase.VERIFYING || touch !== exact) return false
        proofAt = now
        phase = Phase.VERIFIED
        return true
    }

    @Synchronized fun consumeVerified(exact: Touch, now: Long): Boolean {
        if (!clock(now) || phase != Phase.VERIFIED || touch !== exact ||
            now - proofAt !in 0L..500L) { phase = Phase.TERMINAL; return false }
        phase = Phase.TERMINAL
        touch = null
        return true
    }

    @Synchronized fun invalidate() { phase = Phase.TERMINAL; touch = null }
}

/**
 * Process-owned exact overlay custody independent of task recovery markers.
 * An uncertain orphan is terminal until process restart; no replacement,
 * no new runtime or device action, no automatic removal retry.
 */
internal class ProductOverlayCustody {
    private class State(val owner: Any, val orphan: Boolean)
    private val state = AtomicReference<State?>(null)
    fun reserve(owner: Any): Boolean = state.compareAndSet(null, State(owner, false))
    fun blocked(): Boolean = state.get() != null
    fun orphaned(): Boolean = state.get()?.orphan == true
    fun markUncertain(owner: Any): Boolean {
        while (true) {
            val before = state.get()?.takeIf { it.owner === owner } ?: return false
            if (before.orphan || state.compareAndSet(before, State(owner, true))) return true
        }
    }
    fun releaseVerified(owner: Any): Boolean {
        val before = state.get()?.takeIf { it.owner === owner && !it.orphan } ?: return false
        return state.compareAndSet(before, null)
    }
}

internal object ProductOverlayAdmissionFence {
    private val custody = ProductOverlayCustody()
    fun reserve(owner: Any) = custody.reserve(owner)
    fun blocked() = custody.blocked()
    fun orphaned() = custody.orphaned()
    fun markUncertain(owner: Any) = custody.markUncertain(owner)
    fun releaseVerified(owner: Any) = custody.releaseVerified(owner)
}
