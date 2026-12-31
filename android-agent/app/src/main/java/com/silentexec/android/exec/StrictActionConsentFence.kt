package com.silentexec.android.exec

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Exact local review for a distinct click-capability prompt, not a launch-only
 * token. The current snapshot MUST be published by the actual Activity and
 * runtime owner on mutation (not the original dialog or a model response).
 * No raw window data, runtime secrets or persistence.
 */
internal class StrictActionReviewScope(
    val owner: Any,
    val runtimeOwner: Any,
    val runtimeIdentity: Any,
    val sessionId: String,
    val exactDraft: String,
    val revision: Long,
    val stamp: LocalLauncherReviewStamp,
    val launchGoal: String,
    val actionGoal: String,
    val source: InferenceSource,
    val mode: ExecutionMode,
    val fastPathEnabled: Boolean,
    val currentOwner: Boolean,
    val clickScope: ClickScope
) {
    enum class ClickScope { ONE_CHECKABLE_CLICK_ONLY }

    fun valid(): Boolean = currentOwner && sessionId.isNotBlank() &&
        exactDraft.isNotBlank() && revision >= 0 && revision < Long.MAX_VALUE &&
        stamp.valid() && launchGoal.isNotBlank() && actionGoal.isNotBlank() &&
        source == InferenceSource.OFFLINE && mode == ExecutionMode.INTERACTIVE &&
        fastPathEnabled && clickScope == ClickScope.ONE_CHECKABLE_CLICK_ONLY

    fun matches(origin: StrictActionReviewScope): Boolean =
        valid() && origin.valid() && owner === origin.owner &&
            runtimeOwner === origin.runtimeOwner && runtimeIdentity === origin.runtimeIdentity &&
            sessionId == origin.sessionId && exactDraft == origin.exactDraft &&
            revision == origin.revision && stamp == origin.stamp && launchGoal == origin.launchGoal &&
            actionGoal == origin.actionGoal && source == origin.source &&
            mode == origin.mode && fastPathEnabled == origin.fastPathEnabled &&
            clickScope == origin.clickScope

    override fun toString() = "StrictActionReviewScope(redacted)"
}

/**
 * Revocable local identity binding, not consent issuance. Its owner must be
 * the separate future confirmed strict dialog and immutable, pure current
 * scope reader. ConfirmedStrictSingleAction's private constructor/no issuer
 * keeps this pure testable gate inaccessible to all current run routes.
 */
internal class StrictActionConsentFence(
    internal val origin: StrictActionReviewScope,
    private val currentScope: () -> StrictActionReviewScope?
) {
    private val engineLock = AtomicReference<Any?>(null)
    private val consumed = AtomicBoolean(false)
    private val revoked = AtomicBoolean(false)

    private fun matchesCurrent(): Boolean {
        if (revoked.get()) return false
        val current = runCatching { currentScope() }.getOrNull()
        if (current?.matches(origin) != true) revoked.set(true)
        return !revoked.get()
    }

    /** Bind the distinct approved review once to this real originating engine. */
    fun bindUnderLock(lock: Any, runtimeIdentity: Any): Boolean {
        if (!Thread.holdsLock(lock) || runtimeIdentity !== origin.runtimeIdentity ||
            !origin.valid() || !matchesCurrent() || !engineLock.compareAndSet(null, lock)) {
            revoked.set(true)
            return false
        }
        return matchesCurrent()
    }

    fun consumeUnderLock(lock: Any): Boolean {
        if (!Thread.holdsLock(lock) || engineLock.get() !== lock ||
            !consumed.compareAndSet(false, true)) {
            revoked.set(true)
            return false
        }
        return matchesCurrent()
    }

    /** Pure and monotonic. A stale value cannot resurrect after restoration. */
    fun current(): Boolean = engineLock.get() != null && consumed.get() && matchesCurrent()

    fun revokeUnderLock(lock: Any) {
        // Wrong lock cannot authorize anything; fail closed.
        check(Thread.holdsLock(lock))
        revoked.set(true)
    }

    override fun toString() = "StrictActionConsentFence(redacted)"
}

/** Actual per-engine ordinal route custody. A strict reservation is never reused. */
internal class EngineRunRouteFence(private val lock: Any) {
    private enum class State { IDLE, LEGACY, STRICT }
    private var state = State.IDLE
    fun reserveLegacyUnderLock(): Boolean {
        check(Thread.holdsLock(lock))
        if (state != State.IDLE) return false
        state = State.LEGACY
        return true
    }

    fun releaseLegacyAfterDrainUnderLock() {
        check(Thread.holdsLock(lock))
        check(state == State.LEGACY)
        state = State.IDLE
    }

    fun reserveStrictUnderLock(): Boolean {
        check(Thread.holdsLock(lock))
        if (state != State.IDLE) return false
        state = State.STRICT
        return true
    }
}
