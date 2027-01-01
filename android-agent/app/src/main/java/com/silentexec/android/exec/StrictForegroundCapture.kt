package com.silentexec.android.exec

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Immutable main-thread origin; worker checks only its fence and storage revision. */
internal data class StrictCaptureOrigin(
    val sessionId: String, val mutationRevision: Long, val checkpointRevision: Long,
    val source: String, val mode: String
) {
    override fun toString() = "StrictCaptureOrigin(redacted)"
}

/**
 * Fixed, ephemeral categories for the isolated lifecycle diagnostic. No
 * screen data, count, app/window ID, goal, time, or exception string.
 * These fields are never admission inputs or persisted/logged by the app.
 */
internal enum class StrictCapturePhase { NOT_STARTED, PROBE, FIRST_FRAME, SECOND_FRAME, COMPARE, RECORD }
internal enum class StrictCaptureReason {
    PENDING, OWNER_OR_PERMIT, WINDOW_EPOCH, NO_TARGET, FRAME_DENIED, REUSED_OR_MISMATCHED_FRAME,
    RECORD_REJECTED, RECORDED, EXCEPTION
}
internal data class StrictCaptureWorkerDiagnostic(
    val phase: StrictCapturePhase = StrictCapturePhase.NOT_STARTED,
    val reason: StrictCaptureReason = StrictCaptureReason.PENDING,
    val denial: StrictGenericPlanningResult.Denial? = null,
    val stage: StrictGenericPlanningResult.FailureStage? = null
)
internal enum class StrictCapturePlatformPhase {
    NONE, INITIAL, PROBE, FIRST_PRE, FIRST_POST, SECOND_PRE, SECOND_POST, WRAPPER
}
internal enum class StrictCapturePlatformReason { NONE, OWNER_BEFORE, PROFILE, STAMP, OWNER_AFTER, EXCEPTION }
internal data class StrictCapturePlatformDiagnostic(
    val phase: StrictCapturePlatformPhase = StrictCapturePlatformPhase.NONE,
    val reason: StrictCapturePlatformReason = StrictCapturePlatformReason.NONE
)
internal enum class StrictCaptureLifecycleDiagnostic {
    SELECT, ARMED, AWAY, LEAVE_DENIED, ARM_PROFILE_DENIED, RETURN_NO_COUNT,
    RETURN_SCOPE_OR_SERVICE_DENIED, RETURNING, PUBLICATION_WAIT_FOCUS,
    PUBLICATION_SCOPE_DENIED, PUBLICATION_FENCE_DENIED, PUBLISHED
}
internal enum class StrictCaptureClearDiagnostic { NONE, FOCUS, MUTATION, CHECKPOINT, EXPIRY, GENERIC }
internal enum class StrictCaptureIntentDiagnostic { NONE, PLAIN_LAUNCHER_RETURN, OTHER_INTENT_REVOKED }

/** Only a payload-free, exact host launcher return may retain an Away scope. */
internal object StrictCaptureLauncherReturn {
    fun preservesAway(away: Boolean, action: String?, categories: Set<String>?,
                      exactHost: Boolean, noPayload: Boolean): Boolean =
        away && exactHost && noPayload && action == "android.intent.action.MAIN" &&
            categories == setOf("android.intent.category.LAUNCHER")
}
internal data class StrictCaptureDiagnosticSnapshot(
    val worker: StrictCaptureWorkerDiagnostic,
    val platform: StrictCapturePlatformDiagnostic,
    val lifecycle: StrictCaptureLifecycleDiagnostic,
    val clear: StrictCaptureClearDiagnostic,
    val intent: StrictCaptureIntentDiagnostic = StrictCaptureIntentDiagnostic.NONE
)

/** Revoked synchronously before releasing the whole-page runtime reservation. */
internal class StrictCaptureSession(val origin: StrictCaptureOrigin) {
    private val open = AtomicBoolean(true)
    private val workerDiagnostic = AtomicReference(StrictCaptureWorkerDiagnostic())
    private val platformDiagnostic = AtomicReference(StrictCapturePlatformDiagnostic())
    private val lifecycleDiagnostic = AtomicReference(StrictCaptureLifecycleDiagnostic.SELECT)
    private val clearDiagnostic = AtomicReference(StrictCaptureClearDiagnostic.NONE)
    private val intentDiagnostic = AtomicReference(StrictCaptureIntentDiagnostic.NONE)
    fun noteWorker(value: StrictCaptureWorkerDiagnostic) { workerDiagnostic.set(value) }
    fun notePlatform(value: StrictCapturePlatformDiagnostic) { platformDiagnostic.set(value) }
    fun noteLifecycle(value: StrictCaptureLifecycleDiagnostic) { lifecycleDiagnostic.set(value) }
    fun noteClear(value: StrictCaptureClearDiagnostic) {
        clearDiagnostic.compareAndSet(StrictCaptureClearDiagnostic.NONE, value)
    }
    fun noteIntent(value: StrictCaptureIntentDiagnostic) { intentDiagnostic.set(value) }
    fun diagnosticSnapshot() = StrictCaptureDiagnosticSnapshot(workerDiagnostic.get(),
        platformDiagnostic.get(), lifecycleDiagnostic.get(), clearDiagnostic.get(), intentDiagnostic.get())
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
    fun noteWorker(phase: StrictCapturePhase, reason: StrictCaptureReason,
                   denied: StrictGenericPlanningResult.Unavailable? = null) {
        session?.noteWorker(StrictCaptureWorkerDiagnostic(phase, reason, denied?.reason, denied?.stage))
    }
    fun notePlatform(value: StrictCapturePlatformDiagnostic) { session?.notePlatform(value) }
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
        var phase = StrictCapturePhase.PROBE
        fun fail(reason: StrictCaptureReason): Boolean {
            permit.noteWorker(phase, reason)
            return false
        }
        if (!allowed()) return fail(StrictCaptureReason.OWNER_OR_PERMIT)
        // At most 60 metadata-only probes, absolute shared permit deadline.
        // An epoch-inconsistent candidate is not an admitted window: discard
        // its metadata and wait within the same bounded pre-admission loop.
        // Once an epoch-stable exact target is admitted, never retry or rebind.
        var window: StrictGenericWindowIdentity? = null
        var probes = 0
        var revision = 0L
        var inconsistentProbe = false
        while (window == null && probes < 60) {
            if (!allowed()) return fail(StrictCaptureReason.OWNER_OR_PERMIT)
            probes++
            val beforeProbe = epoch()
            val candidate = probe()
            if (candidate != null) {
                if (epoch() == beforeProbe) {
                    window = candidate
                    revision = beforeProbe
                } else {
                    inconsistentProbe = true
                }
            }
            if (!allowed()) return fail(StrictCaptureReason.OWNER_OR_PERMIT)
            if (window == null) pause()
        }
        val target = window ?: return fail(when {
            !allowed() -> StrictCaptureReason.OWNER_OR_PERMIT
            inconsistentProbe -> StrictCaptureReason.WINDOW_EPOCH
            else -> StrictCaptureReason.NO_TARGET
        })
        var guardFailure: StrictCaptureReason? = null
        val guard: () -> Unit = {
            // Same short-circuit predicate, no extra owner/storage/epoch read.
            check(allowed().also { if (!it) guardFailure = StrictCaptureReason.OWNER_OR_PERMIT } &&
                (epoch() == revision).also { if (!it) guardFailure = StrictCaptureReason.WINDOW_EPOCH })
        }
        fun ready(result: StrictGenericPlanningResult): StrictGenericPlanningResult.Ready? {
            if (result is StrictGenericPlanningResult.Ready) return result
            permit.noteWorker(phase, guardFailure ?: StrictCaptureReason.FRAME_DENIED,
                result as? StrictGenericPlanningResult.Unavailable)
            return null
        }
        return try {
            phase = StrictCapturePhase.FIRST_FRAME
            guard()
            val first = ready(frame(target, guard)) ?: return false
            guard()
            phase = StrictCapturePhase.SECOND_FRAME
            val second = ready(frame(target, guard)) ?: return false
            guard()
            phase = StrictCapturePhase.COMPARE
            val a = first.planningWindow
            val b = second.planningWindow
            if (first === second || a === b || a != b ||
                a.packageName != target.packageName || a.windowId != target.windowId ||
                a.orientation != target.orientation) fail(StrictCaptureReason.REUSED_OR_MISMATCHED_FRAME)
            else {
                phase = StrictCapturePhase.RECORD
                permit.record(a.elements.size).also { recorded ->
                    permit.noteWorker(phase, if (recorded) StrictCaptureReason.RECORDED else StrictCaptureReason.RECORD_REJECTED)
                }
            }
        } catch (_: Exception) { fail(guardFailure ?: StrictCaptureReason.EXCEPTION) }
    }
}
