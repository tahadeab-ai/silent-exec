package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class YouTubeSearchDispatchTest {
    private class Fake : YouTubeSearchDispatch.Driver {
        var attempts = 0
        var observations = 0
        var query: String? = null
        var available = true
        var throws = false
        var foreground: String? = YouTubeSearchHarness.PACKAGE
        override fun dispatchExactYouTube(query: String): Boolean {
            attempts++
            this.query = query
            if (throws) throw IllegalStateException("uncertain")
            return available
        }
        override fun observeForeground(): String? { observations++; return foreground }
    }
    private val goal = "open YouTube and search for llms"
    @Test fun exactLiteralDispatchedOnceButNeverResultsVerified() {
        val driver = Fake()
        assertEquals(YouTubeSearchDispatch.Outcome.DISPATCHED_APP_VISIBLE,
            YouTubeSearchDispatch.run(goal, true, false, driver) { false })
        assertEquals("llms", driver.query)
        assertEquals(1, driver.attempts)
        assertEquals(1, driver.observations)
    }
    @Test fun cancelledAmbiguousResumedNeverDispatch() {
        val d = Fake()
        assertEquals(YouTubeSearchDispatch.Outcome.CANCELLED_BEFORE_DISPATCH,
            YouTubeSearchDispatch.run(goal, true, false, d) { true })
        assertEquals(YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE,
            YouTubeSearchDispatch.run(goal, true, true, d) { false })
        assertEquals(YouTubeSearchDispatch.Outcome.NOT_ELIGIBLE,
            YouTubeSearchDispatch.run("$goal then play", true, false, d) { false })
        assertEquals(0, d.attempts)
    }
    @Test fun unavailableOrUncertainDoesNotRetryOrObserve() {
        val unavailable = Fake().apply { available = false }
        assertEquals(YouTubeSearchDispatch.Outcome.UNAVAILABLE,
            YouTubeSearchDispatch.run(goal, true, false, unavailable) { false })
        assertEquals(1, unavailable.attempts)
        assertEquals(0, unavailable.observations)
        val uncertain = Fake().apply { throws = true }
        assertEquals(YouTubeSearchDispatch.Outcome.DISPATCH_ATTEMPT_UNCERTAIN,
            YouTubeSearchDispatch.run(goal, true, false, uncertain) { false })
        assertEquals(1, uncertain.attempts)
        assertEquals(0, uncertain.observations)
    }
    @Test fun wrongForegroundOrCancelledAfterDispatchUnverified() {
        val other = Fake().apply { foreground = "fixture.other" }
        assertEquals(YouTubeSearchDispatch.Outcome.DISPATCHED_UNVERIFIED,
            YouTubeSearchDispatch.run(goal, true, false, other) { false })
        val cancelled = Fake()
        assertEquals(YouTubeSearchDispatch.Outcome.DISPATCHED_UNVERIFIED,
            YouTubeSearchDispatch.run(goal, true, false, cancelled) { cancelled.attempts > 0 })
        assertEquals(1, cancelled.attempts)
        assertEquals(0, cancelled.observations)
    }
}
