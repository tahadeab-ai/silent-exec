package com.silentexec.android.exec

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import org.junit.Assert.*
import org.junit.Test

/** Identity/route ordering only. No UI approval, provider, model or Android action is simulated. */
class StrictActionConsentFenceTest {
    private val owner = Any()
    private val runtimeOwner = Any()
    private val runtime = Any()
    private val stamp = LocalLauncherReviewStamp(
        LocalLauncherIdentity("com.example.synthetic", "com.example.synthetic.Main"),
        "Synthetic fixture", 123, 1, 1, 2, "a".repeat(64))

    private fun scope(
        o: Any = owner, rOwner: Any = runtimeOwner, r: Any = runtime,
        session: String = "session", draft: String = "exact synthetic goal",
        revision: Long = 1, target: LocalLauncherReviewStamp = stamp,
        launch: String = "Open com.example.synthetic",
        action: String = "Turn on Focus mode.", current: Boolean = true,
        source: InferenceSource = InferenceSource.OFFLINE,
        mode: ExecutionMode = ExecutionMode.INTERACTIVE
    ) = StrictActionReviewScope(o, rOwner, r, session, draft, revision, target,
        launch, action, source, mode, true, current,
        StrictActionReviewScope.ClickScope.ONE_CHECKABLE_CLICK_ONLY)

    @Test fun exactCurrentScopeCanBindAndConsumeOnlyOnce() {
        val lock = Any()
        val origin = scope()
        val fence = StrictActionConsentFence(origin) { scope() }
        assertFalse(fence.current())
        synchronized(lock) {
            assertTrue(fence.bindUnderLock(lock, runtime))
            assertFalse(fence.current())
            assertTrue(fence.consumeUnderLock(lock))
            assertTrue(fence.current())
            assertFalse(fence.consumeUnderLock(lock))
            assertFalse(fence.current())
        }
    }

    @Test fun changedIdentityNeverResurrectsAfterOriginalScopeRestored() {
        val lock = Any()
        val origin = scope()
        val changed = listOf(scope(o = Any()), scope(rOwner = Any()), scope(r = Any()),
            scope(session = "other"), scope(draft = "other"), scope(revision = 2),
            scope(target = stamp.copy(lastUpdateTime = 3)), scope(launch = "other"), scope(action = "other"),
            scope(current = false), scope(mode = ExecutionMode.DRY_RUN))
        for (other in changed) {
            var live = origin
            val fence = StrictActionConsentFence(origin) { live }
            synchronized(lock) {
                assertTrue(fence.bindUnderLock(lock, runtime))
                assertTrue(fence.consumeUnderLock(lock))
            }
            live = other
            assertFalse(fence.current())
            live = origin
            assertFalse(fence.current())
        }
    }

    @Test fun wrongRuntimeOrUnheldLockRevokesAttempt() {
        val lock = Any()
        val a = StrictActionConsentFence(scope()) { scope() }
        synchronized(lock) {
            assertFalse(a.bindUnderLock(lock, Any()))
            assertFalse(a.bindUnderLock(lock, runtime))
        }
        val b = StrictActionConsentFence(scope()) { scope() }
        assertFalse(b.bindUnderLock(lock, runtime))
        synchronized(lock) { assertFalse(b.bindUnderLock(lock, runtime)) }
    }

    @Test fun scopeMutationBeforeConsumeAndExplicitRevokeAreMonotonic() {
        val lock = Any()
        var current = scope()
        val origin = current
        val a = StrictActionConsentFence(origin) { current }
        synchronized(lock) {
            assertTrue(a.bindUnderLock(lock, runtime))
            current = scope(revision = 2)
            assertFalse(a.consumeUnderLock(lock))
            current = origin
            assertFalse(a.current())
        }
        val b = StrictActionConsentFence(origin) { current }
        synchronized(lock) {
            assertTrue(b.bindUnderLock(lock, runtime))
            assertTrue(b.consumeUnderLock(lock))
            b.revokeUnderLock(lock)
            assertFalse(b.current())
        }
    }

    @Test fun routeFenceForbidsConcurrentLegacyAndStrictThenNeverReusesStrict() {
        val lock = Any()
        val route = EngineRunRouteFence(lock)
        synchronized(lock) {
            assertTrue(route.reserveLegacyUnderLock())
            assertFalse(route.reserveLegacyUnderLock())
            assertFalse(route.reserveStrictUnderLock())
            route.releaseLegacyAfterDrainUnderLock()
            assertTrue(route.reserveStrictUnderLock())
            assertFalse(route.reserveLegacyUnderLock())
            assertFalse(route.reserveStrictUnderLock())
        }
    }
}
