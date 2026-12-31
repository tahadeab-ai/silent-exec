package com.silentexec.android

import android.app.UiAutomation
import android.content.Intent
import android.content.ComponentName
import android.os.ParcelFileDescriptor
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictClickFixtureProfile
import com.silentexec.android.exec.StrictSingleClickOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Actual UI touch approval, actual local GGUF and actual strict Android click. */
class StrictClickRealFixtureTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private lateinit var ui: UiAutomation

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < timeoutMs) {
            if (condition()) return true
            SystemClock.sleep(100)
        }
        return false
    }

    // Exact fixed disposable-emulator settings only; owning shell wrapper
    // restores the original values on every exit/timeout.
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
            .bufferedReader().use { it.readText() }.trim()

    private fun marker(value: String) = inst.sendStatus(2, Bundle().apply {
        putString("strict_click_fixture", value)
    })

    private fun node(pkg: String, id: String): AccessibilityNodeInfo? {
        val root = ui.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg) return null
        return root.findAccessibilityNodeInfosByViewId(id).singleOrNull {
            it.packageName?.toString() == pkg && it.isVisibleToUser
        }
    }

    /** Use actual delivered touch input, never invoke approval listener or mutate flags. */
    private fun tapHost(id: String) {
        assertTrue("Focused fixture host button is unavailable", waitUntil(15_000) {
            node(ctx.packageName, id)?.isEnabled == true
        })
        val n = requireNotNull(node(ctx.packageName, id))
        val r = Rect()
        n.getBoundsInScreen(r)
        assertTrue("Empty host touch target", r.width() > 0 && r.height() > 0)
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
            r.exactCenterX(), r.exactCenterY(), 0)
        val up = MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP,
            r.exactCenterX(), r.exactCenterY(), 0)
        try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(ui.injectInputEvent(down, true))
            assertTrue(ui.injectInputEvent(up, true))
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun start(pkg: String): StrictClickFixtureActivity {
        // Own debug host only, target package allowlisted by actual activity.
        val intent = Intent(ctx, StrictClickFixtureActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(StrictClickFixtureActivity.PACKAGE_EXTRA, pkg)
        return inst.startActivitySync(intent) as StrictClickFixtureActivity
    }

    private fun close(activity: StrictClickFixtureActivity) {
        // Teardown after actual worker completion only. Never clear marker or
        // fabricate a result to force the pair to proceed.
        inst.runOnMainSync { activity.finish() }
        assertTrue("Old fixture host did not retire", waitUntil(10_000) { activity.isDestroyed })
    }

    @Test fun pairedActualModelChoiceAndCheckedTransition() {
        assumeTrue(StrictClickFixtureProfile.enabled(ctx))
        assertEquals("true", InstrumentationRegistry.getArguments().getString("strictClickFixture"))
        assertTrue("Fixture build/profile is not admitted", StrictClickFixtureProfile.enabled(ctx))
        ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals("1", shell("settings get global airplane_mode_on"))
        assertEquals("0", shell("settings get global mobile_data"))
        assertTrue(shell("settings get global wifi_on") in setOf("0", "3"))
        assertTrue(shell("settings get secure enabled_accessibility_services") in setOf("", "null"))
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java).flattenToString()
        assertEquals("com.silentexec.android.debug/com.silentexec.android.exec.SilentExecAccessibilityService", component)
        assertEquals("", shell("settings put secure enabled_accessibility_services $component"))
        assertEquals("", shell("settings put secure accessibility_enabled 1"))
        assertEquals(component, shell("settings get secure enabled_accessibility_services"))
        assertEquals("1", shell("settings get secure accessibility_enabled"))
        marker("disposable_in_process_service_settings_verified")
        assertTrue("Real Accessibility service not connected", waitUntil(20_000) {
            SilentExecAccessibilityService.get() != null
        })
        assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))

        // Negative consent: genuine touch on Cancel before any approval.
        val denied = start("com.silentexec.fixture.strictclick.alpha")
        try {
            assertTrue(waitUntil(15_000) { node(ctx.packageName, "android:id/button1")?.isEnabled == true })
            tapHost("android:id/button2")
            assertTrue(waitUntil(5_000) { StrictClickFixtureActivity.completion.get() != null })
            val cancelled = requireNotNull(StrictClickFixtureActivity.completion.get())
            assertFalse(cancelled.approved)
            assertFalse(cancelled.modelLoaded)
            assertNull(cancelled.evidence)
            assertEquals("cancelled_before_worker", cancelled.failureKind)
            assertEquals(ctx.packageName, ui.rootInActiveWindow?.packageName?.toString())
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            marker("actual_ui_cancel_no_model_or_launch")
        } finally { close(denied) }

        // Real engine Stop while its tracked preparation worker is active.
        // No fake consent or preselected action; the same UI buttons are used.
        val stopping = start("com.silentexec.fixture.strictclick.alpha")
        try {
            assertTrue(waitUntil(15_000) { node(ctx.packageName, "android:id/button1")?.isEnabled == true })
            tapHost("android:id/button1")
            assertTrue("Approval did not transition to tracked worker", waitUntil(3_000) {
                stopping.hasTrackedPreparation()
            })
            tapHost("android:id/button2")
            assertTrue(waitUntil(300_000) { StrictClickFixtureActivity.completion.get() != null })
            val stopped = requireNotNull(StrictClickFixtureActivity.completion.get())
            assertTrue(stopped.approved)
            assertEquals("stopped_during_preparation", stopped.failureKind)
            assertTrue(stopped.preparationStopAdmitted)
            assertTrue(stopped.ownerRetired)
            assertNull(stopped.evidence)
            assertEquals(ctx.packageName, ui.rootInActiveWindow?.packageName?.toString())
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            marker("actual_ui_stop_before_model_action")
        } finally { close(stopping) }

        val ids = mutableListOf<Int>()
        // Frozen counterfactual: reversed layout then normal. Same exact goal.
        for (suffix in listOf("beta", "alpha")) {
            val pkg = "com.silentexec.fixture.strictclick.$suffix"
            val host = start(pkg)
            try {
                assertTrue(waitUntil(15_000) { node(ctx.packageName, "android:id/button1")?.isEnabled == true })
                // Actual UI touch, no direct consent setter.
                tapHost("android:id/button1")
                assertTrue("Strict model worker did not drain", waitUntil(300_000) {
                    StrictClickFixtureActivity.completion.get() != null
                })
                val result = requireNotNull(StrictClickFixtureActivity.completion.get())
                assertTrue(result.ownerRetired)
                assertTrue(result.approved)
                assertTrue("Pinned actual native model not loaded", result.modelLoaded)
                assertNull("Worker failure", result.failureKind)
                val evidence = requireNotNull(result.evidence)
                assertTrue("Actual GGUF inference not called", evidence.actualInferenceRequested)
                assertEquals("Both eligible controls must be offered", 2, evidence.offeredCount)
                ids += requireNotNull(evidence.selectedId)
                assertEquals(StrictSingleClickOrder.Finish.ONE_ACTION_VERIFIED, evidence.finish)
                assertTrue("Store lease not released after true worker drain", evidence.exactLeaseReleased)

                // Independent actual app/window oracle. No oracle ID passed to
                // the model; it chose from actual observed numeric label IDs.
                assertTrue("Synthetic target not current", waitUntil(5_000) {
                    ui.rootInActiveWindow?.packageName?.toString() == pkg
                })
                val target = requireNotNull(node(pkg, "$pkg:id/focus_mode"))
                val decoy = requireNotNull(node(pkg, "$pkg:id/compact_view"))
                assertTrue(target.isCheckable && target.isChecked)
                assertTrue(decoy.isCheckable && !decoy.isChecked)
                assertEquals(target.windowId, decoy.windowId)
                assertEquals("Changes: 1", node(pkg, "$pkg:id/focus_changes")?.text?.toString())
                assertNull("Decoy must not have had an action", node(pkg, "$pkg:id/compact_changes"))
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                marker("actual_model_single_checked_effect_" + suffix)
            } finally {
                // Only host teardown here. The test runner may reset ONLY the
                // disposable fixture app before the next case.
                close(host)
            }
        }
        assertEquals("The same goal must use two different actual offered IDs", 2, ids.toSet().size)
        marker("counterfactual_distinct_selected_ids_verified")
    }
}
