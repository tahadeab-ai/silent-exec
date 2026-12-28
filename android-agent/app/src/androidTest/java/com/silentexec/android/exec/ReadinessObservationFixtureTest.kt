package com.silentexec.android.exec

import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * Observational experiment only. No StrictGenericActionGate tickets, no
 * dispatch, no model, no permissions changes, no external package/data.
 * Real readiness is measured against the separately installed test APK.
 */
class ReadinessObservationFixtureTest {
    private data class EventMark(val windowId: Int, val observedAt: Long, val serial: Long, val trialStart: Long)
    private data class Active(val id: Int, val orientation: Int)
    private enum class Timing { QUIET, NO_EVENT, CHANGING, STOPPED }
    private data class Sample(
        val readiness: Timing?,
        val firstReady: Boolean,
        val finalLabelPresent: Boolean,
        val consecutiveEqual: Boolean,
        val firstDenial: StrictGenericPlanningResult.Denial?,
        val elapsedMs: Long
    )

    private fun timing(now: Long, launch: Long, window: Active, last: EventMark?, stopped: Boolean): Timing {
        if (stopped) return Timing.STOPPED
        if (last == null || last.windowId != window.id || last.observedAt < launch || last.trialStart != launch) return Timing.NO_EVENT
        return if (now >= last.observedAt && now - last.observedAt >= 250L) Timing.QUIET else Timing.CHANGING
    }

    @Test fun pureClockRejectsMissingWrongWindowAndStop() {
        val active = Active(4, 1)
        assertEquals(Timing.NO_EVENT, timing(500, 100, active, null, false))
        assertEquals(Timing.NO_EVENT, timing(500, 100, active, EventMark(9, 200, 1, 100), false))
        assertEquals(Timing.NO_EVENT, timing(500, 100, active, EventMark(4, 99, 1, 100), false))
        assertEquals(Timing.NO_EVENT, timing(500, 100, active, EventMark(4, 300, 2, 99), false))
        assertEquals(Timing.CHANGING, timing(500, 100, active, EventMark(4, 300, 2, 100), false))
        assertEquals(Timing.QUIET, timing(550, 100, active, EventMark(4, 300, 2, 100), false))
        assertEquals(Timing.STOPPED, timing(550, 100, active, EventMark(4, 300, 2, 100), true))
    }

    @Test fun compareIndependentImmediateAndEventSettledFrames() {
        val inst = InstrumentationRegistry.getInstrumentation()
        // Match the existing disposable CI fixture pattern. Never opt in on a user's phone.
        check(InstrumentationRegistry.getArguments().getString("readinessObservationFixture") == "true")
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        check(inst.context.packageName == ctx.packageName + ".test")
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String): String = automation.executeShellCommand(command).let {
            ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
                input.readBytes().toString(Charsets.UTF_8).trim()
            }
        }
        // Reuse the existing owned-search fixture's disposable emulator setup:
        // enable ONLY the already-declared app service after instrumentation
        // starts, and restore settings. Never execute on a physical phone.
        check(shell("getprop ro.kernel.qemu") == "1")
        check(Build.VERSION.SDK_INT == 31)
        val connectivity = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        check(connectivity.activeNetwork == null)
        // The host shell sampled the canonical disabled baseline before
        // starting instrumentation. Android 12 UiAutomation itself makes
        // ACCESSIBILITY_ENABLED=1; that is not an enabled ordinary service.
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("readinessBaselineEnabled") == "ZERO")
        val oldServices = when (args.getString("readinessBaselineServices")) {
            "ABSENT" -> "null"
            "EMPTY" -> ""
            else -> error("Unknown pre-instrumentation service-list baseline")
        }
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val componentValue = component.flattenToString()
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("readiness_setup", value)
        })
        fun storedServices() = shell("settings get secure enabled_accessibility_services")
        fun ordinaryServices() = manager.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        fun emptyOrdinary() = ordinaryServices().isEmpty() &&
            SilentExecAccessibilityService.get() == null
        fun currentAutomationOnly() = shell("settings get secure accessibility_enabled") == "1" &&
            storedServices() == oldServices && emptyOrdinary()

        // A missing/changed list or unexpected ordinary service is terminal.
        check(currentAutomationOnly()) { "Automation-only baseline not verified" }
        mark("automation_derived_one_no_ordinary_services")
        val host = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        var ownedChange = false
        try {
            check(currentAutomationOnly()) { "Automation-only baseline changed before service enable" }
            ownedChange = true
            shell("settings put secure enabled_accessibility_services $componentValue")
            val hostDeadline = SystemClock.uptimeMillis() + 30_000L
            fun bound(): Boolean {
                check(storedServices() == componentValue)
                check(shell("settings get secure accessibility_enabled") == "1")
                val current = ordinaryServices().map {
                    val info = checkNotNull(it.resolveInfo?.serviceInfo)
                    ComponentName(info.packageName, info.name)
                }
                check(current.isEmpty() || current == listOf(component)) {
                    "Unexpected ordinary accessibility service"
                }
                return current == listOf(component) &&
                    SilentExecAccessibilityService.get()?.rootInActiveWindow?.packageName?.toString() == ctx.packageName
            }
            while (SystemClock.uptimeMillis() < hostDeadline && !bound()) {
                check(!Thread.currentThread().isInterrupted)
                SystemClock.sleep(100L)
            }
            check(bound()) { "Fixture could not establish the sole bound service and real host" }
            mark("sole_owned_service_bound")
            compareBound(inst, automation, checkNotNull(SilentExecAccessibilityService.get()))
            check(connectivity.activeNetwork == null)
        } finally {
            try {
                if (ownedChange) {
                    // Restore only our owned, allowlisted change. Never
                    // overwrite an unrelated service list introduced meanwhile.
                    val current = storedServices()
                    check(current == componentValue || current == oldServices) {
                        "Unrelated service list appeared; refusing overwrite"
                    }
                    if (current == componentValue) {
                        when (oldServices) {
                            "null" -> shell("settings delete secure enabled_accessibility_services")
                            "" -> shell("settings put secure enabled_accessibility_services ''")
                            else -> error("Invalid pre-instrumentation baseline")
                        }
                    }
                    // Do not write ACCESSIBILITY_ENABLED while UiAutomation
                    // is still running. Android 12 derives that flag itself.
                    val cleanupDeadline = SystemClock.uptimeMillis() + 5_000L
                    while (SystemClock.uptimeMillis() < cleanupDeadline && !emptyOrdinary()) {
                        check(storedServices() == oldServices)
                        val currentServices = ordinaryServices().map {
                            val info = checkNotNull(it.resolveInfo?.serviceInfo)
                            ComponentName(info.packageName, info.name)
                        }
                        check(currentServices.isEmpty() || currentServices == listOf(component))
                        SystemClock.sleep(100L)
                    }
                    check(currentAutomationOnly()) { "Ordinary service restoration not independently verified" }
                    mark("ordinary_baseline_restored_while_automation_running")
                }
            } finally {
                inst.runOnMainSync { host.finish() }
            }
        }
    }

    private fun compareBound(
        inst: Instrumentation,
        automation: UiAutomation,
        service: SilentExecAccessibilityService
    ) {
        val targetContext = inst.targetContext
        val testPkg = inst.context.packageName
        val testComponent = ComponentName(testPkg, ReadinessProbeActivity::class.java.name)

        val event = AtomicReference<EventMark?>(null)
        val launchAt = AtomicReference<Long?>(null)
        val listener = UiAutomation.OnAccessibilityEventListener { observed ->
            val started = launchAt.get() ?: return@OnAccessibilityEventListener
            val type = observed.eventType
            if (observed.packageName?.toString() != testPkg || observed.windowId < 0 ||
                observed.eventTime < started ||
                (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                 type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                 !(Build.VERSION.SDK_INT < 33 && type == AccessibilityEvent.TYPE_VIEW_FOCUSED)))
                return@OnAccessibilityEventListener
            val now = SystemClock.uptimeMillis()
            // Do not access source, text, extras, or retain a platform event.
            event.updateAndGet { previous ->
                if (launchAt.get() != started) previous else
                    EventMark(observed.windowId, now, (previous?.serial ?: 0L) + 1L, started)
            }
        }

        fun serviceCurrent() = SilentExecAccessibilityService.get() === service
        fun active(): Active? = runCatching {
            if (!serviceCurrent()) return@runCatching null
            val root = service.rootInActiveWindow ?: return@runCatching null
            if (root.packageName?.toString() != testPkg) return@runCatching null
            val window = root.window ?: return@runCatching null
            val active = service.windows.orEmpty().singleOrNull { it.isActive } ?: return@runCatching null
            if (window.id != root.windowId || active.id != window.id ||
                window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                !window.isActive || !root.isVisibleToUser || root.childCount == 0 ||
                active.root != root) return@runCatching null
            val orientation = service.resources.configuration.orientation
            if (orientation !in 1..2) return@runCatching null
            Active(window.id, orientation)
        }.getOrNull()

        fun trial(waitForQuiet: Boolean): Sample {
            check(serviceCurrent() && service.rootInActiveWindow?.packageName?.toString() == targetContext.packageName)
            launchAt.set(null)
            event.set(null)
            val started = SystemClock.uptimeMillis()
            launchAt.set(started)
            val deadline = started + 2_500L
            fun stopped() = Thread.currentThread().isInterrupted || !serviceCurrent()
            fun validTime() = !stopped() && SystemClock.uptimeMillis() < deadline
            // Launch ONLY the exact synthetic test activity, in a new test task.
            targetContext.startActivity(Intent(ReadinessProbeActivity.PROBE_ACTION)
                .setComponent(testComponent)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
            var acquired: Active? = null
            while (validTime() && acquired == null) {
                acquired = active()
                if (acquired == null) SystemClock.sleep(20L)
            }
            val expected = acquired ?: return Sample(
                if (stopped()) Timing.STOPPED else Timing.NO_EVENT, false, false, false, null,
                SystemClock.uptimeMillis() - started)
            var readiness: Timing? = null
            var quietMark: EventMark? = null
            if (waitForQuiet) {
                do {
                    if (!validTime() || active() != expected) {
                        return Sample(if (stopped()) Timing.STOPPED else readiness, false, false, false, null,
                            SystemClock.uptimeMillis() - started)
                    }
                    val candidate = event.get()
                    readiness = timing(SystemClock.uptimeMillis(), started, expected, candidate, stopped())
                    if (readiness == Timing.QUIET) quietMark = candidate
                    else SystemClock.sleep(20L)
                } while (readiness != Timing.QUIET)
            }
            // No event, timer, or header is authorization. Full, independent
            // production strict reads retain every existing guard and budget.
            fun snapshot(): StrictGenericPlanningResult {
                if (!validTime() || active() != expected) return StrictGenericPlanningResult.Unavailable(
                    StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
                val budget = StrictGenericObservationBudget(externalCheck = {
                    check(validTime())
                })
                return when (val result = service.observeStrictGenericDetailed("Fixture", budget)) {
                    is StrictGenericDetailedResult.Ready<*> -> {
                        val p = result.planningWindow
                        if (p.packageName != testPkg || p.windowId != expected.id || p.orientation != expected.orientation ||
                            active() != expected || !validTime()) StrictGenericPlanningResult.Unavailable(
                            StrictGenericPlanningResult.Denial.WINDOW_CHANGED)
                        else StrictGenericPlanningResult.Ready(p)
                    }
                    is StrictGenericDetailedResult.Unavailable -> result.result
                }
            }
            if (waitForQuiet && (quietMark == null || event.get() != quietMark ||
                    timing(SystemClock.uptimeMillis(), started, expected, quietMark, stopped()) != Timing.QUIET))
                return Sample(Timing.CHANGING, false, false, false, null, SystemClock.uptimeMillis() - started)
            val first = snapshot()
            val second = if (validTime() && active() == expected) snapshot() else null
            val a = (first as? StrictGenericPlanningResult.Ready)?.planningWindow
            val b = (second as? StrictGenericPlanningResult.Ready)?.planningWindow
            val uninterruptedTiming = !waitForQuiet || (quietMark != null && event.get() == quietMark)
            val final = a?.elements?.any { it.label == ReadinessProbeActivity.FINAL_LABEL } == true
            return Sample(readiness, a != null, final, a != null && a == b && validTime() && active() == expected && uninterruptedTiming,
                (first as? StrictGenericPlanningResult.Unavailable)?.reason,
                SystemClock.uptimeMillis() - started)
        }

        // Check the synthetic activity is owned by the actual test APK and not by
        // a third-party target. Exact explicit intent; no fallback or shell input.
        val activityInfo = inst.context.packageManager.getActivityInfo(testComponent, 0)
        check(activityInfo.packageName == testPkg && activityInfo.name == testComponent.className &&
            activityInfo.applicationInfo.packageName == testPkg && activityInfo.processName == testPkg &&
            activityInfo.exported && activityInfo.permission.isNullOrBlank())
        automation.setOnAccessibilityEventListener(listener)
        try {
            val immediate = trial(false)
            launchAt.set(null)
            // New sequence only after the first test-only Activity auto-closes.
            // Do not reuse the frame, events, or any previous test task as proof.
            val betweenTrials = SystemClock.uptimeMillis() + 6_000L
            while (SystemClock.uptimeMillis() < betweenTrials &&
                service.rootInActiveWindow?.packageName?.toString() != targetContext.packageName) {
                check(serviceCurrent())
                SystemClock.sleep(40L)
            }
            check(service.rootInActiveWindow?.packageName?.toString() == targetContext.packageName) {
                "Fixture did not return to host"
            }
            val settled = trial(true)
            // Redacted fixed-schema counts/categories, no labels, IDs or content.
            android.util.Log.i("ReadinessFixture", "immediate ready=${immediate.firstReady} final=${immediate.finalLabelPresent} equal=${immediate.consecutiveEqual} denial=${immediate.firstDenial} elapsedMs=${immediate.elapsedMs}")
            android.util.Log.i("ReadinessFixture", "settled timing=${settled.readiness} ready=${settled.firstReady} final=${settled.finalLabelPresent} equal=${settled.consecutiveEqual} denial=${settled.firstDenial} elapsedMs=${settled.elapsedMs}")
            assertEquals(Timing.QUIET, settled.readiness)
            assertTrue("Settled strict observations must both reflect final synthetic frame",
                settled.firstReady && settled.finalLabelPresent && settled.consecutiveEqual)
            // An immediate successful trial is an inconclusive comparative result,
            // never overwritten or claimed as proof that timing caused failure.
        } finally {
            launchAt.set(null)
            automation.setOnAccessibilityEventListener(null)
        }
    }
}
