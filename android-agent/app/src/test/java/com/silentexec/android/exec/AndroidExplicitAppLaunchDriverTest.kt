package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class AndroidExplicitAppLaunchDriverTest {
    private val host = "com.silentexec.android.debug"
    private val identity = LocalLauncherIdentity("com.example.notes", "com.example.notes.MainActivity")
    private val stamp = LocalLauncherReviewStamp(identity, "Notes", 10123, 7L, 100L, 200L, "a".repeat(64))
    private val window = ExplicitLaunchHostWindow(host, 3, 1)

    private class Fixture(
        var stamp: LocalLauncherReviewStamp?,
        var window: ExplicitLaunchHostWindow?
    ) : ExplicitAppLaunchPlatform {
        var eligible = true
        var cancelled = false
        var now = 0L
        var revalidations = 0
        var stampReads = 0
        var hostReads = 0
        var prepared = 0
        var starts = 0
        var visibleReads = 0
        var beforeStart: () -> Unit = {}
        var onHostRead: () -> Unit = {}
        var onPrepare: () -> Unit = {}
        var onReadVisible: () -> String? = { null }
        override fun stillEligible(identity: LocalLauncherIdentity): Boolean {
            revalidations++
            return eligible
        }
        override fun readReviewStamp(identity: LocalLauncherIdentity): LocalLauncherReviewStamp? {
            stampReads++
            return stamp
        }
        override fun safeHostWindow(): ExplicitLaunchHostWindow? {
            hostReads++
            onHostRead()
            return window
        }
        override fun prepareExactStart(identity: LocalLauncherIdentity): (() -> Unit)? {
            prepared++
            onPrepare()
            return {
                starts++
                beforeStart()
            }
        }
        override fun strictActivePackage(): String? {
            visibleReads++
            return onReadVisible()
        }
    }

    private fun driver(f: Fixture, reviewed: LocalLauncherReviewStamp = stamp) =
        AndroidExplicitAppLaunchDriver(reviewed, host, f, { f.cancelled }, { f.now }, { f.now += it })

    private fun run(
        f: Fixture,
        d: AndroidExplicitAppLaunchDriver = driver(f),
        claim: (LocalLauncherIdentity) -> Boolean = { true }
    ) = ExplicitAppLaunchDispatch(identity, host).run(d, claim, { f.cancelled })

    @Test fun singleStartAfterSynchronousAdmissionThenIndependentExactForeground() {
        val f = Fixture(stamp, window)
        val d = driver(f)
        var claims = 0
        f.beforeStart = { assertEquals(1, claims) }
        f.onReadVisible = { if (f.visibleReads >= 2) identity.packageName else "fixture.other" }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE, run(f, d) { selected ->
            assertEquals(identity, selected)
            assertEquals(2, f.hostReads)
            assertEquals(2, f.revalidations)
            assertEquals(2, f.stampReads)
            assertEquals(1, f.prepared)
            assertEquals(0, f.starts)
            claims++
            true
        })
        assertEquals(1, claims)
        assertEquals(1, f.starts)
        assertEquals(2, f.visibleReads)
        // The driver itself is also one-use, even if a caller improperly
        // creates a second core one-shot object around it.
        assertFalse(d.dispatchExact(identity) { error("No second admission") })
        assertEquals(1, f.starts)
    }

    @Test fun changedReviewedMaterialOrIneligibleComponentDoesNotPrepareOrStart() {
        val variants = listOf(
            null, stamp.copy(displayedLabel = "Other"),
            stamp.copy(uid = stamp.uid + 1), stamp.copy(versionCode = stamp.versionCode + 1),
            stamp.copy(firstInstallTime = stamp.firstInstallTime + 1),
            stamp.copy(lastUpdateTime = stamp.lastUpdateTime + 1),
            stamp.copy(currentSignerSha256Set = "b".repeat(64)),
            stamp.copy(identity = identity.copy(activityName = "com.example.notes.Alias"))
        )
        for (changed in variants) {
            val f = Fixture(changed, window)
            assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
                run(f) { error("No admission for changed stamp") })
            assertEquals(0, f.prepared)
            assertEquals(0, f.starts)
            assertEquals(0, f.visibleReads)
        }
        val missing = Fixture(stamp, window).apply { eligible = false }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH, run(missing))
        assertEquals(0, missing.stampReads)
        assertEquals(0, missing.starts)
    }

    @Test fun changedInstallDuringSecondRequeryOrChangedHostBlocksFinalAdmission() {
        val stale = Fixture(stamp, window)
        stale.onHostRead = { if (stale.hostReads == 1) stale.stamp = stamp.copy(lastUpdateTime = 201L) }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            run(stale) { error("No admission") })
        assertEquals(0, stale.starts)

        for (changed in listOf(null, window.copy(windowId = 4), window.copy(orientation = 2),
            window.copy(packageName = "fixture.other"))) {
            val f = Fixture(stamp, window)
            f.onPrepare = { f.window = changed }
            assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
                run(f) { error("No admission after host changes") })
            assertEquals(0, f.starts)
            assertEquals(0, f.visibleReads)
        }
    }

    @Test fun missingHostDeniedAdmissionAndStopBeforeAdmissionNeverStart() {
        val blank = Fixture(stamp, null)
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            run(blank) { error("No host") })
        assertEquals(0, blank.prepared)
        val denied = Fixture(stamp, window)
        var claims = 0
        assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH,
            run(denied) { claims++; false })
        assertEquals(1, claims)
        assertEquals(0, denied.starts)
        val stopped = Fixture(stamp, window)
        stopped.onHostRead = { if (stopped.hostReads == 2) stopped.cancelled = true }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
            run(stopped) { error("Stopped before admission") })
        assertEquals(0, stopped.starts)
    }

    @Test fun postAdmissionThrowAndStopAreUncertainNotReplay() {
        val throws = Fixture(stamp, window)
        throws.beforeStart = { error("Synthetic start failure") }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN, run(throws))
        assertEquals(1, throws.starts)
        assertEquals(0, throws.visibleReads)
        val stopped = Fixture(stamp, window)
        stopped.beforeStart = { stopped.cancelled = true }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED, run(stopped))
        assertEquals(1, stopped.starts)
        assertEquals(0, stopped.visibleReads)
    }

    @Test fun missingForegroundAndCancellationDuringPollAreBoundedNoRetry() {
        val unchanged = Fixture(stamp, window)
        unchanged.onReadVisible = { "fixture.other" }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED, run(unchanged))
        assertEquals(1, unchanged.starts)
        assertTrue(unchanged.visibleReads in 1..21)
        assertTrue(unchanged.now in 1L..2_000L)
        val cancelled = Fixture(stamp, window)
        cancelled.onReadVisible = { cancelled.cancelled = true; identity.packageName }
        assertEquals(ExplicitAppLaunchDispatch.Outcome.DISPATCHED_UNVERIFIED, run(cancelled))
        assertEquals(1, cancelled.starts)
        assertEquals(1, cancelled.visibleReads)
    }

    @Test fun malformedOrPrivateReviewMaterialIsNotDisplayedInStringRepresentations() {
        assertFalse(stamp.toString().contains(stamp.displayedLabel))
        assertFalse(stamp.toString().contains(identity.packageName))
        assertFalse(stamp.toString().contains(stamp.currentSignerSha256Set))
        assertTrue(stamp.valid())
        for (invalid in listOf(stamp.copy(displayedLabel = "No\u202Etes"),
            stamp.copy(firstInstallTime = 0), stamp.copy(lastUpdateTime = 99),
            stamp.copy(currentSignerSha256Set = "invalid"),
            stamp.copy(currentSignerSha256Set = "a".repeat(64) + "," + "a".repeat(64)))) {
            assertFalse(invalid.valid())
            val f = Fixture(invalid, window)
            assertEquals(ExplicitAppLaunchDispatch.Outcome.UNAVAILABLE_BEFORE_DISPATCH, run(f, driver(f, invalid)))
            assertEquals(0, f.revalidations)
            assertEquals(0, f.starts)
        }
    }
}
