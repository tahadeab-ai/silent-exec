package com.silentexec.android.exec

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import org.junit.Assert.*
import org.junit.Test

class DisplaySettingsFastPathTest {
    private val english = "Open Settings and show display settings"
    private val arabic = "افتح الإعدادات واعرض إعدادات الشاشة"
    private val displayClass = "com.android.settings.Settings\$DisplaySettingsActivity"
    private val generalClass = "com.android.settings.homepage.SettingsHomepageActivity"
    private val pkg = DisplaySettingsEvidence.PACKAGE

    @Test fun exactBilingualRouteOnly() {
        assertEquals(FastIntent.DISPLAY_SETTINGS, FastIntentRouter.select(english, true, false))
        assertEquals(FastIntent.DISPLAY_SETTINGS, FastIntentRouter.select(arabic, true, false))
        assertEquals(FastIntent.ANDROID_SETTINGS, FastIntentRouter.select("Open Settings", true, false))
        assertNull(FastIntentRouter.select("$english and turn on Bluetooth", true, false))
        assertNull(FastIntentRouter.select("$arabic ثم فعّل البلوتوث", true, false))
        assertNull(FastIntentRouter.select(english, false, false))
        assertNull(FastIntentRouter.select(arabic, true, true))
    }

    @Test fun evidenceRequiresFreshExactClassAndWindowAndOwnTicket() {
        val gate = DisplaySettingsEvidence()
        val ticket = checkNotNull(gate.arm(setOf(displayClass), 100))
        assertNull(gate.arm(setOf(displayClass), 101))
        assertFalse(gate.matches(ticket, pkg, 8, 101))
        // Fresh-looking event received before dispatch must never be retained.
        gate.record(pkg, displayClass, 8, 101)
        assertFalse(gate.matches(ticket, pkg, 8, 101))
        assertTrue(gate.markDispatched(ticket, 102))
        assertFalse(gate.markDispatched(ticket, 103))
        gate.record(pkg, displayClass, 8, 99)
        gate.record(pkg, displayClass, 8, 101)
        gate.record(pkg, displayClass, 8, 102)
        assertFalse(gate.matches(ticket, pkg, 8, 103))
        gate.record(pkg, generalClass, 8, 103)
        assertFalse(gate.matches(ticket, pkg, 8, 103))
        gate.record(pkg, displayClass, 8, 104)
        assertTrue(gate.matches(ticket, pkg, 8, 105))
        assertFalse(gate.matches(ticket, pkg, 9, 105))
        assertFalse(gate.matches(ticket, "other", 8, 105))
        gate.record(pkg, generalClass, 8, 106)
        assertFalse(gate.matches(ticket, pkg, 8, 106))
        gate.record(pkg, displayClass, 8, 105)
        assertFalse(gate.matches(ticket, pkg, 8, 107))
        gate.record(pkg, displayClass, 8, 107)
        assertTrue(gate.matches(ticket, pkg, 8, 108))
        assertFalse(gate.matches(ticket, pkg, 8, 3101))
        gate.end(ticket)
        val next = checkNotNull(gate.arm(setOf(displayClass), 4000))
        gate.end(ticket)
        assertFalse(gate.markDispatched(ticket, 4001))
        assertFalse(gate.matches(next, pkg, 8, 4001))
        assertTrue(gate.markDispatched(next, 4001))
        gate.record(pkg, displayClass, 8, 4001)
        assertFalse(gate.matches(next, pkg, 8, 4002))
        gate.record(pkg, displayClass, 8, 4002)
        assertFalse(gate.matches(ticket, pkg, 8, 4002))
        assertTrue(gate.matches(next, pkg, 8, 4002))
        gate.clear()
        assertFalse(gate.matches(next, pkg, 8, 4003))
    }

    @Test fun onlyCertifiedOwnOverlayWithSameActiveAppMayPreserveProof() {
        val gate = DisplaySettingsEvidence()
        val ticket = checkNotNull(gate.arm(setOf(displayClass), 100))
        assertTrue(gate.markDispatched(ticket, 101))
        // Certified overlay alone is never proof.
        gate.record("com.silentexec.android", "Overlay", 19, 102, 8)
        assertFalse(gate.matches(ticket, pkg, 8, 102))
        gate.record(pkg, displayClass, 8, 103)
        gate.record("com.silentexec.android", "Overlay", 19, 104, 8)
        assertTrue(gate.matches(ticket, pkg, 8, 105))
        // A stale overlay cannot replace identity; an unknown overlay or a true
        // app transition still invalidates, irrespective of its package.
        gate.record("com.silentexec.android", "Overlay", 19, 102, 9)
        assertTrue(gate.matches(ticket, pkg, 8, 105))
        gate.record("com.silentexec.android", "Overlay", 19, 106)
        assertFalse(gate.matches(ticket, pkg, 8, 106))
        gate.record(pkg, displayClass, 8, 107)
        gate.record("com.silentexec.android", "Overlay", 19, 108, 9)
        assertFalse(gate.matches(ticket, pkg, 8, 108))
        gate.record(pkg, displayClass, 8, 109)
        gate.record("com.silentexec.android", "MainActivity", 10, 110)
        assertFalse(gate.matches(ticket, pkg, 8, 110))
        gate.record(pkg, displayClass, 8, 111)
        gate.record(pkg, generalClass, 8, 112)
        assertFalse(gate.matches(ticket, pkg, 8, 112))
    }

    @Test fun deliveryLeaseRequiresReadbackAndRejectsStaleCleanup() {
        var observed: Long? = 100L
        val writes = mutableListOf<Long>()
        val gate = DisplaySettingsDeliveryLease<Any>({ observed }, { writes.add(it); true })
        val first = Any()
        val next = Any()
        assertTrue(gate.reserve(first))
        assertFalse(gate.ready(first))
        assertFalse(gate.reserve(next))
        observed = 0L
        assertTrue(gate.ready(first))
        assertFalse(gate.restore(first))
        assertTrue(gate.pendingRestore(first))
        assertFalse(gate.ready(first))
        assertFalse(gate.reserve(next))
        observed = 100L
        assertTrue(gate.restore(first))
        assertTrue(gate.reserve(next))
        observed = 0L
        val previousWrites = writes.toList()
        assertTrue(gate.restore(first))
        assertEquals(previousWrites, writes)
        assertTrue(gate.ready(next))
        assertFalse(gate.restore(next))
        observed = 100L
        assertTrue(gate.restore(next))
        assertNull(gate.current())
    }

    @Test fun failedAcquisitionCannotAdoptUnexpectedZeroAndRestoresCapturedPolicy() {
        var observed: Long? = null
        val writes = mutableListOf<Long>()
        val gate = DisplaySettingsDeliveryLease<Any>({ observed }, {
            writes.add(it)
            if (it == 0L) { observed = 0L; false }
            else { observed = 100L; true }
        })
        val ticket = Any()
        assertFalse(gate.reserve(ticket))
        observed = 0L
        assertFalse(gate.reserve(ticket))
        assertTrue(writes.isEmpty())
        observed = 100L
        assertFalse(gate.reserve(ticket))
        assertEquals(listOf(0L, 100L), writes)
        assertNull(gate.current())
        assertEquals(100L, observed)
    }

    @Test fun samePackageNeverShortCircuitsAndFailureNeverFallsBack() {
        for (verified in listOf(true, false)) {
            val events = mutableListOf<AgentTraceEvent>()
            var calls = 0
            AgentOrchestrator(
                settings = AppSettings().apply {
                    executionMode = ExecutionMode.INTERACTIVE
                    inferenceSource = InferenceSource.OFFLINE
                },
                observer = ScreenObserver { ScreenObservation(pkg, emptyList()) },
                customDecider = { error("Display route must not load a model") },
                approvalAwarePerformer = { _, _, _ -> error("Must not use generic launch") },
                fastIntent = FastIntent.DISPLAY_SETTINGS,
                fastLaunchForeground = { error("Package-only verification must not run") },
                displaySettingsPerformer = { cmd, mode, _, cancelled ->
                    calls++
                    assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                    assertEquals(pkg, cmd.target)
                    assertEquals(ExecutionMode.INTERACTIVE, mode)
                    assertFalse(cancelled())
                    if (verified) ActionExecutionResult.Success("panel", verified = true)
                    else ActionExecutionResult.VerificationFailed("wrong panel")
                },
                settleDelayMs = 0L
            ).run(english, { events.add(it) })
            assertEquals(1, calls)
            assertEquals(1, events.filterIsInstance<AgentTraceEvent.Acted>().size)
            if (verified) {
                assertEquals(AgentCompletionSource.APP_VISIBLE, events.filterIsInstance<AgentTraceEvent.Finished>().single().source)
            } else {
                assertTrue(events.last() is AgentTraceEvent.Failed)
                assertTrue(events.none { it is AgentTraceEvent.Finished })
            }
        }
    }

    @Test fun stopBeforeDispatchAndAfterReturnNeverFinishes() {
        for (stopDuringDispatch in listOf(false, true)) {
            val events = mutableListOf<AgentTraceEvent>()
            var calls = 0
            lateinit var agent: AgentOrchestrator
            agent = AgentOrchestrator(
                settings = AppSettings().apply {
                    executionMode = ExecutionMode.INTERACTIVE
                    inferenceSource = InferenceSource.OFFLINE
                },
                observer = ScreenObserver {
                    if (!stopDuringDispatch) agent.cancel()
                    ScreenObservation(pkg, emptyList())
                },
                customDecider = { error("No model") },
                approvalAwarePerformer = { _, _, _ -> error("No generic launch") },
                fastIntent = FastIntent.DISPLAY_SETTINGS,
                displaySettingsPerformer = { _, _, _, cancelled ->
                    calls++
                    agent.cancel()
                    assertTrue(cancelled())
                    ActionExecutionResult.Success("panel", verified = true)
                },
                settleDelayMs = 0L
            )
            agent.run(arabic, { events.add(it) })
            assertEquals(if (stopDuringDispatch) 1 else 0, calls)
            assertTrue(events.last() is AgentTraceEvent.Cancelled)
            assertTrue(events.none { it is AgentTraceEvent.Finished })
        }
    }

    @Test fun previewUsesTypedRouteAndIsNotCompletionProof() {
        val events = mutableListOf<AgentTraceEvent>()
        AgentOrchestrator(
            settings = AppSettings().apply {
                executionMode = ExecutionMode.DRY_RUN
                inferenceSource = InferenceSource.OFFLINE
            },
            observer = ScreenObserver { ScreenObservation(pkg, emptyList()) },
            customDecider = { error("No model") },
            approvalAwarePerformer = { _, _, _ -> error("No generic launch") },
            fastIntent = FastIntent.DISPLAY_SETTINGS,
            fastLaunchForeground = { error("No actual foreground proof in simulation") },
            displaySettingsPerformer = { _, mode, _, _ ->
                assertEquals(ExecutionMode.DRY_RUN, mode)
                ActionExecutionResult.Success("DRY_RUN simulated: Display settings", true)
            },
            settleDelayMs = 0L
        ).run(english, { events.add(it) })
        assertEquals(AgentCompletionSource.LAUNCH_PREVIEW, events.filterIsInstance<AgentTraceEvent.Finished>().single().source)
    }
}
