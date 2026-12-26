package com.silentexec.android.ui

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Test-only child; not part of the product commit or release.
internal object HistoryHydrationFixtureGate {
    @Volatile var release: CountDownLatch? = null
    val entrants = AtomicInteger(0)
    fun awaitBeforeLoad() {
        val block = release ?: return
        entrants.incrementAndGet()
        check(block.await(35, TimeUnit.SECONDS)) { "History hydration fixture gate timed out" }
    }
}
