package com.silentexec.android.ui

import com.silentexec.android.core.AgentPhase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Test-only child. Delay the worker after normal phase publication, never the UI thread. */
internal object MissionPhaseFixtureGate {
    data class Hold(val phase: AgentPhase, val entered: CountDownLatch = CountDownLatch(1),
        val release: CountDownLatch = CountDownLatch(1))
    @Volatile var hold: Hold? = null
    fun awaitAfterPublication(phase: AgentPhase) {
        val current = hold?.takeIf { it.phase == phase } ?: return
        current.entered.countDown()
        check(current.release.await(45, TimeUnit.SECONDS)) { "Mission fixture phase gate timed out" }
    }
}
