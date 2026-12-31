package com.silentexec.android

import android.app.UiAutomation
import android.content.ComponentName
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.Platform
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.LocalLauncherIdentity
import com.silentexec.android.exec.LocalLauncherLookupRequest
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictClickFixtureProfile
import com.silentexec.android.exec.StrictClickFixturePrompt
import com.silentexec.android.exec.StrictGenericActionGate
import com.silentexec.android.exec.StrictGenericAndroidDirectDriver
import com.silentexec.android.exec.StrictGenericDetailedResult
import com.silentexec.android.exec.StrictGenericDirectAttempt
import com.silentexec.android.exec.StrictGenericObservationBudget
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.exec.StrictSingleClickTransaction
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Isolated no-weight mapping diagnostic, NOT Agent/model qualification.
 * The instrumentation test itself selects the known synthetic target ID,
 * never supplies that ID to a model or production UI/consent issuer.
 * Uses actual signed fixture APKs, strict observation, rendered offer map,
 * exact direct Android driver, real store lease, independent refreshed oracle.
 * Both cases retain the same live process/service/store, but no native runtime.
 */
class StrictClickMappingDiagnosticTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private lateinit var ui: UiAutomation

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
        .bufferedReader().use { it.readText() }.trim()
    private fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("strict_mapping_diagnostic", value) })
    private fun await(timeout: Long, condition: () -> Boolean): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < timeout) {
            if (condition()) return true
            SystemClock.sleep(100)
        }
        return false
    }

    private data class Oracle(
        val windowId: Int, val focusCheckable: Boolean, val focusChecked: Boolean,
        val decoyCheckable: Boolean, val decoyChecked: Boolean,
        val focusCount: Int?, val decoyCount: Int?
    )

    /** Independent UIAutomation snapshot, never used as a production proposal. */
    private fun oracle(pkg: String, refresh: Boolean): Oracle {
        val root = requireNotNull(ui.rootInActiveWindow)
        assertEquals(pkg, root.packageName?.toString())
        if (refresh) assertTrue("Independent root refresh failed", root.refresh())
        val window = root.windowId
        assertTrue(window >= 0)
        fun find(name: String): AccessibilityNodeInfo? {
            val exact = "$pkg:id/$name"
            val candidates = root.findAccessibilityNodeInfosByViewId(exact).filter {
                it.packageName?.toString() == pkg && it.windowId == window && it.isVisibleToUser
            }
            assertTrue("Ambiguous independent fixture resource", candidates.size <= 1)
            val node = candidates.singleOrNull() ?: return null
            if (refresh) assertTrue("Independent node refresh failed", node.refresh())
            assertEquals(pkg, node.packageName?.toString())
            assertEquals(window, node.windowId)
            assertEquals(exact, node.viewIdResourceName)
            assertTrue(node.isVisibleToUser)
            return node
        }
        val focus = requireNotNull(find("focus_mode"))
        val decoy = requireNotNull(find("compact_view"))
        fun counter(name: String): Int? {
            val node = find(name) ?: return null
            val text = requireNotNull(node.text?.toString())
            return requireNotNull(Regex("""\AChanges: ([0-9]+)\z""").matchEntire(text)?.groupValues?.get(1)?.toIntOrNull())
        }
        val result = Oracle(window, focus.isCheckable, focus.isChecked,
            decoy.isCheckable, decoy.isChecked, counter("focus_changes"), counter("compact_changes"))
        val active = requireNotNull(ui.rootInActiveWindow)
        assertEquals(pkg, active.packageName?.toString())
        assertEquals(window, active.windowId)
        return result
    }

    private fun noWeights() {
        val roots = listOfNotNull(ctx.filesDir, File(ctx.filesDir, "models"),
            ctx.getExternalFilesDir(null)?.let { File(it, "models") })
        assertTrue("Diagnostic must not have any model file", roots.all { dir ->
            !dir.exists() || (dir.isDirectory && dir.listFiles()?.none {
                it.isFile && (it.extension.equals("gguf", true) || it.extension.equals("litertlm", true))
            } == true)
        })
    }

    @Test fun exactRenderedIdToRealCheckedNodeOnBothLayoutsWithoutModel() {
        assumeTrue(StrictClickFixtureProfile.enabled(ctx))
        assumeTrue(InstrumentationRegistry.getArguments().getString("strictClickMappingDiagnostic") == "true")
        noWeights()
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
        assertTrue(await(20_000) { SilentExecAccessibilityService.get() != null })
        val service = requireNotNull(SilentExecAccessibilityService.get())
        marker("actual_diagnostic_service_connected")

        // Two real fixture layouts with the same retained live service and
        // independently claimed/released store ownership on the test worker.
        val offeredMaps = mutableListOf<Map<String, Int>>()
        for (suffix in listOf("beta", "alpha")) {
            val pkg = "com.silentexec.fixture.strictclick.$suffix"
            val identity = LocalLauncherIdentity(pkg, "$pkg.ToggleActivity")
            assertTrue(StrictClickFixtureProfile.allowedIdentity(identity))
            val request = LocalLauncherLookupRequest("Open $pkg", offline = true,
                interactive = true, fastEnabled = true, freshUserSend = true, localLookupApproved = true)
            val stamp = requireNotNull(AndroidExplicitAppLaunchDriver.captureReviewStamp(ctx, request, identity))
            assertTrue(StrictClickFixtureProfile.allowedStamp(ctx, stamp))
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            // Explicit test setup launch of the signed synthetic fixture, NOT
            // a production consent/launcher proof. No other package may run.
            val launched = shell("am start -W -n $pkg/$pkg.ToggleActivity")
            assertTrue(launched.lineSequence().any { it.trim() == "Status: ok" })
            assertTrue(await(10_000) { ui.rootInActiveWindow?.packageName?.toString() == pkg })
            val before = oracle(pkg, refresh = true)
            assertTrue(before.focusCheckable && before.decoyCheckable)
            assertFalse(before.focusChecked || before.decoyChecked)
            assertNull(before.focusCount)
            assertNull(before.decoyCount)

            fun read(): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> =
                requireNotNull(service.observeStrictGenericDetailed("", StrictGenericObservationBudget(externalCheck = {
                    check(SilentExecAccessibilityService.get() === service)
                })) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>)
            val first = read()
            val fresh = read()
            assertNotSame(first, fresh)
            assertEquals(first.planningWindow, fresh.planningWindow)
            assertEquals(pkg, fresh.planningWindow.packageName)
            assertEquals(before.windowId, fresh.planningWindow.windowId)
            val plan = StrictSingleClickTransaction.Plan(service, fresh)
            val prompt = requireNotNull(StrictClickFixturePrompt.prepare(plan, StrictClickFixtureProfile.ACTION_GOAL))
            assertEquals(setOf("Focus mode", "Compact view"), prompt.actualLabelIds.keys)
            assertEquals(2, prompt.offered.clickableIds.size)
            val focusId = requireNotNull(prompt.actualLabelIds["Focus mode"])
            val decoyId = requireNotNull(prompt.actualLabelIds["Compact view"])
            assertNotEquals(focusId, decoyId)
            fun rawResource(id: Int): String {
                val source = requireNotNull(fresh.offeredSourceIds[id])
                return fresh.preDedupBindings.single { it.sourceId == source }.rawSnapshot.resourceId
            }
            // Verify the exact rendered label's offered ID points to the
            // independently known synthetic resource, not an assumed order.
            assertEquals("$pkg:id/focus_mode", rawResource(focusId))
            assertEquals("$pkg:id/compact_view", rawResource(decoyId))
            if (offeredMaps.isNotEmpty()) {
                val prior = offeredMaps.single()
                assertEquals(prior.keys, prompt.actualLabelIds.keys)
                assertEquals(prior.values.toSet(), prompt.actualLabelIds.values.toSet())
                assertTrue(prior.all { (label, id) -> prompt.actualLabelIds[label] != id })
            }
            offeredMaps += prompt.actualLabelIds
            marker("actual_mapping_offer_" + suffix + "_focus_id=" + focusId + "_decoy_id=" + decoyId)

            val ticket = requireNotNull(StrictGenericActionGate.bind(
                StrictGenericPlanningResult.Ready(plan.planningWindow),
                prompt.offered, StrictGenericActionGate.Request(StrictGenericActionGate.Kind.CLICK,
                    StrictGenericActionGate.Target.Id(focusId))
            ))
            assertTrue(ticket.nodeKey.isCheckable)
            val action = ActionCommand(ActionType.UI_CLICK, target = focusId.toString(),
                platform = Platform.ANDROID, confidence = 1.0)
            assertEquals(SafetyDecision.AllowSilent, SafetyGate.evaluate(action))
            assertEquals(stamp, AndroidExplicitAppLaunchDriver.captureReviewStamp(ctx, request, identity))
            assertTrue(StrictClickFixtureProfile.allowedStamp(ctx, stamp))
            val driver = requireNotNull(StrictGenericAndroidDirectDriver.create(service, ticket, fresh, ""))
            val lock = Any()
            val lease = requireNotNull(TaskStateStore.beginStrictClickCheckpoint(ctx, strictGenericReviewCheckpoint()))
            try {
                val attempt = StrictGenericDirectAttempt(ticket, driver, lock)
                var begun: StrictGenericActionGate.AttemptReceipt? = null
                val beginNanos = System.nanoTime()
                fun cancelled(): Boolean {
                    val elapsed = System.nanoTime() - beginNanos
                    return SilentExecAccessibilityService.get() !== service || elapsed < 0L || elapsed >= 15_000_000_000L
                }
                // This is TEST-ONLY explicit authority for the exact verified
                // synthetic fixture. It does NOT demonstrate user approval or
                // mint a production action token. Real driver reproof remains.
                val result = attempt.run(cancelled = ::cancelled,
                    fence = StrictGenericDirectAttempt.AdmissionFence { commit ->
                        synchronized(lock) {
                            if (cancelled() || begun != null) return@synchronized null
                            val claimed = TaskStateStore.claimStrictClickCheckpoint(lease) {
                                begun = commit(StrictGenericDirectAttempt.AdmissionState(
                                    serviceConnected = SilentExecAccessibilityService.get() === service,
                                    policyAndApprovalCurrent = !cancelled(),
                                    checkpointCurrent = true, cancelled = cancelled()))
                            }
                            begun.takeIf { claimed }
                        }
                    })
                assertTrue(result is StrictGenericDirectAttempt.Result.Admitted)
                val admitted = result as StrictGenericDirectAttempt.Result.Admitted
                val receipt = requireNotNull(begun)
                assertTrue(synchronized(lock) {
                    driver.consumeVerifiedSingleClickUnderLock(attempt, receipt, admitted, lock)
                })
                // Compare independent unrefreshed versus one refreshed oracle,
                // never poll for the favorable answer. No data enters action.
                val cached = oracle(pkg, refresh = false)
                val actual = oracle(pkg, refresh = true)
                marker("actual_mapping_oracle_" + suffix + "_cache_coherent=" + (cached == actual) +
                    "_focus_checked=" + actual.focusChecked + "_decoy_checked=" + actual.decoyChecked +
                    "_focus_count_one=" + (actual.focusCount == 1) + "_decoy_count_absent=" + (actual.decoyCount == null))
                assertEquals(before.windowId, actual.windowId)
                assertTrue(actual.focusCheckable && actual.focusChecked)
                assertTrue(actual.decoyCheckable && !actual.decoyChecked)
                assertEquals(1, actual.focusCount)
                assertNull(actual.decoyCount)
                assertTrue(synchronized(lock) { TaskStateStore.retireStrictClickCheckpoint(lease) })
            } finally {
                // On uncertainty release only ephemeral exact worker lease;
                // preserve any durable review marker, never retry the action.
                assertTrue(synchronized(lock) { TaskStateStore.releaseStrictClickCheckpointAfterDrain(lease) })
            }
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            marker("actual_mapping_checked_" + suffix)
            shell("am force-stop $pkg")
            // Same process and exact service, no runtime or model handoff.
            assertSame(service, SilentExecAccessibilityService.get())
        }
        assertEquals(offeredMaps[0].keys, offeredMaps[1].keys)
        assertEquals(offeredMaps[0].values.toSet(), offeredMaps[1].values.toSet())
        assertTrue(offeredMaps[0].all { (label, id) -> offeredMaps[1][label] != id })
        marker("actual_mapping_counterfactual_ids_verified")
        noWeights()
        marker("actual_mapping_no_weights_no_model_path")
    }
}
