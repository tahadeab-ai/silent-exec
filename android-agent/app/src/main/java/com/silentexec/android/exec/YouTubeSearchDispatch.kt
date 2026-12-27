package com.silentexec.android.exec

/** Bounded one-shot contract. The adapter must dispatch only an explicit
 * YouTube ACTION_SEARCH, without browser fallback, and verify foreground
 * using the existing bounded, cancellation-aware Accessibility observer. */
internal object YouTubeSearchDispatch {
    interface Driver {
        /** False only when no action was dispatched (e.g. unresolved intent). */
        fun dispatchExactYouTube(query: String): Boolean
        /** The adapter must cap waiting; no retry or arbitrary UI actions. */
        fun observeForeground(): String?
    }

    enum class Outcome {
        NOT_ELIGIBLE, CANCELLED_BEFORE_DISPATCH, UNAVAILABLE,
        DISPATCH_ATTEMPT_UNCERTAIN, DISPATCHED_UNVERIFIED, DISPATCHED_APP_VISIBLE
    }

    // None of these outcomes proves that search results loaded. In particular,
    // an exception during dispatch can mean the action took effect: never retry.
    fun run(goal: String, enabled: Boolean, resumed: Boolean,
        driver: Driver, beforeDispatch: () -> Unit = {}, cancelled: () -> Boolean): Outcome {
        val query = YouTubeSearchHarness.parseTask(goal, enabled, resumed)?.query ?: return Outcome.NOT_ELIGIBLE
        if (cancelled()) return Outcome.CANCELLED_BEFORE_DISPATCH
        // Recording the phase may synchronously block or deliver Stop.
        beforeDispatch()
        if (cancelled()) return Outcome.CANCELLED_BEFORE_DISPATCH
        try {
            if (!driver.dispatchExactYouTube(query)) return if (cancelled())
                Outcome.CANCELLED_BEFORE_DISPATCH else Outcome.UNAVAILABLE
        } catch (_: Exception) {
            return Outcome.DISPATCH_ATTEMPT_UNCERTAIN
        }
        if (cancelled()) return Outcome.DISPATCHED_UNVERIFIED
        val foreground = try { driver.observeForeground() } catch (_: Exception) { null }
        return if (!cancelled() && foreground == YouTubeSearchHarness.PACKAGE)
            Outcome.DISPATCHED_APP_VISIBLE else Outcome.DISPATCHED_UNVERIFIED
    }
}
