package com.silentexec.android

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictClickFixtureEvidence
import com.silentexec.android.exec.StrictClickFixtureProfile
import com.silentexec.android.exec.StrictSingleClickOrder
import com.silentexec.android.exec.strictMainActionLifetimeCurrent
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Same actual paired fixtures and pinned local GGUF as the established
 * strict-click proof, but this materially different route uses the real
 * MainActivity Agent composer, visible action review, retained VM and Stop.
 */
class StrictMainActivityRealFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private lateinit var ui: UiAutomation
    private lateinit var vm: SilentExecSessionViewModel
    private lateinit var activity: MainActivity

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
    private fun await(timeout: Long, condition: () -> Boolean): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < timeout) {
            if (condition()) return true
            SystemClock.sleep(100)
        }
        return false
    }
    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
        .bufferedReader().use { it.readText() }.trim()
    private fun marker(name: String) = inst.sendStatus(2, Bundle().apply { putString("strict_main_fixture", name) })
    private data class EffectOracle(
        val targetCheckable: Boolean, val targetChecked: Boolean,
        val decoyCheckable: Boolean, val decoyChecked: Boolean,
        val targetCount: Int?, val decoyCount: Int?
    )

    /** Independent exact active fixture root/window, raw uniqueness and fresh node identity. */
    private fun checkedEffectOracle(pkg: String): EffectOracle {
        val root = requireNotNull(ui.rootInActiveWindow)
        assertEquals(pkg, root.packageName?.toString())
        val window = root.windowId
        assertTrue(window >= 0)
        assertTrue("Independent root refresh failed", root.refresh())
        assertEquals(pkg, root.packageName?.toString())
        assertEquals(window, root.windowId)
        fun find(name: String): AccessibilityNodeInfo? {
            val exact = "$pkg:id/$name"
            val candidates = root.findAccessibilityNodeInfosByViewId(exact)
            assertTrue("Ambiguous independent fixture resource", candidates.size <= 1)
            val node = candidates.singleOrNull() ?: return null
            fun assertIdentity() {
                assertEquals(pkg, node.packageName?.toString())
                assertEquals(window, node.windowId)
                assertEquals(exact, node.viewIdResourceName)
                assertTrue(node.isVisibleToUser)
            }
            assertIdentity()
            assertTrue("Independent node refresh failed", node.refresh())
            assertIdentity()
            return node
        }
        val target = requireNotNull(find("focus_mode"))
        val decoy = requireNotNull(find("compact_view"))
        fun count(name: String): Int? {
            val node = find(name) ?: return null
            return requireNotNull(Regex("""\AChanges: ([0-9]+)\z""").matchEntire(
                requireNotNull(node.text?.toString()))?.groupValues?.get(1)?.toIntOrNull())
        }
        val result = EffectOracle(target.isCheckable, target.isChecked, decoy.isCheckable,
            decoy.isChecked, count("focus_changes"), count("compact_changes"))
        val active = requireNotNull(ui.rootInActiveWindow)
        assertEquals(pkg, active.packageName?.toString())
        assertEquals(window, active.windowId)
        assertTrue("Active window refresh failed", active.refresh())
        assertEquals(pkg, active.packageName?.toString())
        assertEquals(window, active.windowId)
        return result
    }
    private fun tap(text: String, requireClickable: Boolean = true) {
        fun target(): AccessibilityNodeInfo? {
            val root = ui.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != ctx.packageName) return null
            val matches = mutableListOf<AccessibilityNodeInfo>()
            val nodes = ArrayDeque<AccessibilityNodeInfo>()
            nodes.add(root)
            while (nodes.isNotEmpty()) {
                val n = nodes.removeFirst()
                if ((n.text?.toString() == text || n.contentDescription?.toString() == text) &&
                    n.packageName?.toString() == ctx.packageName && n.isEnabled &&
                    n.isVisibleToUser && (!requireClickable || n.isClickable)) matches.add(n)
                for (i in 0 until n.childCount) n.getChild(i)?.let(nodes::add)
            }
            return matches.singleOrNull()
        }
        assertTrue("Exact real UI button unavailable", await(15_000) { target() != null })
        val n = requireNotNull(target())
        val bounds = Rect().apply { n.getBoundsInScreen(this) }
        assertTrue(bounds.width() > 0 && bounds.height() > 0)
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY(), 0)
        val up = MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.exactCenterY(), 0)
        try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(ui.injectInputEvent(down, true))
            assertTrue(ui.injectInputEvent(up, true))
        } finally { down.recycle(); up.recycle() }
    }

    private fun tapActualStopControl() {
        try {
            // Actual unique rendered semantics node, physical touch injection
            // through Compose. No call to the private Activity Stop method.
            compose.onNodeWithTag("silentexec_agent_stop")
                .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        } catch (failure: Throwable) {
            val root = ui.rootInActiveWindow
            val host = root?.packageName?.toString() == ctx.packageName
            val tagCount = if (host) root?.findAccessibilityNodeInfosByViewId("silentexec_agent_stop")?.size ?: 0 else 0
            val labelCount = if (host) root?.findAccessibilityNodeInfosByText("Stop agent task")?.size ?: 0 else 0
            val waiting = vm.activeStrictFixtureHold.get()?.isWaiting(vm.strictMainPreparationEngine.get()) == true
            marker("stop_ui_diagnostic_host=" + host + "_tag_count=" + tagCount.coerceAtMost(8) +
                "_label_count=" + labelCount.coerceAtMost(8) + "_waiting=" + waiting)
            throw failure
        }
    }

    private fun verifyModel(file: File): Boolean {
        if (!file.isFile || file.length() != 1280835840L) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } ==
            "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"
    }

    private fun actualReview(suffix: String) {
        val prior = main { vm.chatState.composerText }
        val goal = "One checkable action in com.silentexec.fixture.strictclick.$suffix:\nTurn on Focus mode."
        val exact = hasText(prior.ifEmpty { "What should I do?" })
        compose.onNode(hasSetTextAction() and (exact or hasAnyDescendant(exact)))
            .assertIsDisplayed().assertIsEnabled().performTextReplacement(goal)
        compose.waitForIdle()
        assertEquals(goal, main { vm.chatState.composerText })
        compose.onNodeWithTag("silentexec_agent_compact_start")
            .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
        assertTrue("Actual visible strict dialog unavailable", await(15_000) {
            val root = ui.rootInActiveWindow
            root != null && root.packageName?.toString() == ctx.packageName &&
                root.findAccessibilityNodeInfosByText("Open app and allow one checkable click?").isNotEmpty() &&
                root.findAccessibilityNodeInfosByText("Turn on Focus mode.").isNotEmpty()
        })
        assertEquals(goal, main { vm.chatState.composerText })
        assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
    }

    @Test fun realMainComposerConsentAndPairedModelAction() {
        assumeTrue(StrictClickFixtureProfile.enabled(ctx))
        assumeTrue(!StrictClickFixtureProfile.inferenceDiagnosticEnabled(ctx))
        assumeTrue(!StrictClickFixtureProfile.correlationDiagnosticEnabled(ctx))
        assumeTrue(InstrumentationRegistry.getArguments().getString("strictMainActivityFixture") == "true")
        assertFalse(strictMainActionLifetimeCurrent(-1L, 0L))
        assertFalse(strictMainActionLifetimeCurrent(1L, 0L))
        assertTrue(strictMainActionLifetimeCurrent(100L, 299_999L + 100L))
        assertFalse(strictMainActionLifetimeCurrent(100L, 300_000L + 100L))
        assertFalse(strictMainActionLifetimeCurrent(100L, Long.MAX_VALUE))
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
        assertTrue(await(20_000) { SilentExecAccessibilityService.get() != null })
        val staged = File(ctx.filesDir, "ci-strict-click-fixture.gguf")
        val modelName = "Qwen3.5-2B-Q4_K_M.gguf"
        val canonical = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, modelName)
        assertTrue("Exact staged model required", verifyModel(staged))
        assertFalse("Never overwrite an existing model", canonical.exists())
        canonical.parentFile?.mkdirs()
        if (!staged.renameTo(canonical)) {
            staged.inputStream().use { input -> canonical.outputStream().use { input.copyTo(it) } }
            assertTrue(verifyModel(canonical))
            assertTrue(staged.delete())
        }
        assertTrue(verifyModel(canonical))
        val settings = AppSettings(ctx)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.executionMode = ExecutionMode.INTERACTIVE
        settings.fastRouterEnabled = true
        settings.activeModelFile = modelName
        settings.contextWindowSize = 4096
        settings.onboardingReadinessShown = true
        settings.setLanguageAndApply("en")
        assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
        activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            main {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
            }
            assertTrue(await(20_000) { main {
                MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                    vm.hasRuntimeAdmission() && vm.chatState.historyLoaded && !vm.chatState.historyInteractionBlocked
            } })
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            assertTrue(await(8_000) { main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode } })
            actualReview("alpha")
            tap("Cancel")
            assertTrue(await(5_000) { main { activity.hasWindowFocus() && vm.activeEngine == null &&
                !vm.agentModelWork.hasOutstandingWork() } })
            assertNull(vm.strictMainFixtureEvidence.get())
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            marker("actual_main_dialog_cancel_no_action")

            // Real Stop is admitted only if the counted worker is active;
            // if it races past preparation the fixture fails, not fabricated.
            actualReview("alpha")
            val hold = requireNotNull(main {
                vm.armStrictMainPreparationHoldForTest(ctx, vm.chatState.composerText)
            })
            tap("Allow one click")
            assertTrue(await(5_000) { main { activity.hasWindowFocus() &&
                vm.strictMainActionEngine != null && vm.strictMainPreparationEngine.get() === vm.strictMainActionEngine &&
                vm.agentModelWork.hasOutstandingWork() && hold.isWaiting(vm.strictMainActionEngine) } })
            tapActualStopControl()
            assertTrue(await(300_000) { main { !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork() } })
            assertTrue(vm.strictMainFixtureStopAdmitted.get())
            assertTrue(vm.strictMainFixtureStopTerminal.get())
            assertFalse(vm.strictMainFixtureEvidence.get()?.actualInferenceRequested == true)
            assertEquals(ctx.packageName, ui.rootInActiveWindow?.packageName?.toString())
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            marker("actual_main_owned_preload_stop_no_action")

            val offered = mutableListOf<Pair<Int, Int>>()
            val selectedIds = mutableListOf<Int>()
            var previous: StrictClickFixtureEvidence? = null
            var betaGeneration = 0L
            for (suffix in listOf("beta", "alpha")) {
                val pkg = "com.silentexec.fixture.strictclick.$suffix"
                val beforeLoaded = vm.llamaEngine.isLoaded()
                val beforeGeneration = vm.llamaEngine.nativeGetLoadedModelGeneration(canonical.absolutePath)
                if (suffix == "beta") {
                    assertFalse(beforeLoaded)
                    assertEquals(0L, beforeGeneration)
                } else {
                    assertTrue(beforeLoaded)
                    assertEquals(betaGeneration, beforeGeneration)
                }
                actualReview(suffix)
                assertNull(vm.activeStrictFixtureHold.get())
                main {
                    assertTrue(vm.strictMainFixtureEvidence.get() === previous)
                    assertFalse(vm.uiState.isRunning)
                    assertFalse(vm.agentModelWork.hasOutstandingWork())
                    assertNull(freshStrictFixtureTerminal(vm.strictMainFixtureEvidence.get(), previous, pkg,
                        { it.actionTerminal?.targetPackage }, ownerDrained = true))
                }
                var matched: StrictClickFixtureEvidence? = null
                tap("Allow one click")
                assertTrue(await(300_000) { main {
                    matched = freshStrictFixtureTerminal(vm.strictMainFixtureEvidence.get(), previous, pkg,
                        { it.actionTerminal?.targetPackage },
                        !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork() &&
                            vm.strictMainActionEngine == null && vm.activeEngine == null)
                    matched != null
                } })
                val evidence = requireNotNull(matched)
                val correlation = requireNotNull(evidence.actionTerminal)
                assertTrue(evidence !== previous)
                assertTrue(evidence.actualInferenceRequested)
                assertTrue(correlation.rawReturned)
                assertNull(evidence.inferenceDiagnostic)
                assertNull(evidence.correlationDiagnostic)
                assertEquals(2, evidence.offeredCount)
                val focus = requireNotNull(correlation.focusId)
                val compact = requireNotNull(correlation.decoyId)
                assertTrue(focus != compact)
                offered += focus to compact
                val selected = evidence.selectedId
                val role = when (selected) {
                    focus -> "target"
                    compact -> "decoy"
                    null -> "no_selection"
                    else -> error("Selected ID not offered")
                }
                val afterGeneration = vm.llamaEngine.nativeGetLoadedModelGeneration(canonical.absolutePath)
                assertTrue(afterGeneration > 0)
                if (suffix == "beta") betaGeneration = afterGeneration
                else assertEquals(betaGeneration, afterGeneration)
                val ctxLimit = vm.llamaEngine.getActiveContextSize()
                assertTrue(ctxLimit in 1..4096)
                val requestedKv = requireNotNull(vm.llamaEngine.loadedKvRequest).name
                val effectiveKv = requireNotNull(vm.llamaEngine.loadedEffectiveKvQuant).name
                assertTrue(await(5_000) { ui.rootInActiveWindow?.packageName?.toString() == pkg })
                val actual = checkedEffectOracle(pkg)
                val checkpoint = TaskStateStore.freshLocalLaunchAdmission(ctx)
                marker("actual_main_action_observed_" + suffix + "_focus_id=" + focus +
                    "_decoy_id=" + compact + "_selected=" + (selected ?: 0) + "_role=" + role +
                    "_finish=" + (evidence.finish?.name ?: "none") + "_lease_released=" + evidence.exactLeaseReleased +
                    "_before_loaded=" + beforeLoaded + "_before_generation=" + beforeGeneration +
                    "_after_generation=" + afterGeneration + "_context=" + ctxLimit +
                    "_requested_kv=" + requestedKv + "_effective_kv=" + effectiveKv +
                    "_target_checkable=" + actual.targetCheckable + "_target_checked=" + actual.targetChecked +
                    "_decoy_checkable=" + actual.decoyCheckable + "_decoy_checked=" + actual.decoyChecked +
                    "_target_count=" + (actual.targetCount ?: -1) + "_decoy_count=" + (actual.decoyCount ?: -1) +
                    "_checkpoint=" + checkpoint.name)
                assertEquals(StrictSingleClickOrder.Finish.ONE_ACTION_VERIFIED, evidence.finish)
                assertTrue(evidence.exactLeaseReleased)
                assertEquals("target", role)
                selectedIds += requireNotNull(selected)
                assertTrue(actual.targetCheckable && actual.targetChecked)
                assertTrue(actual.decoyCheckable && !actual.decoyChecked)
                assertEquals(1, actual.targetCount)
                assertNull(actual.decoyCount)
                assertEquals(FreshLocalLaunchAdmission.EMPTY, checkpoint)
                marker("actual_main_checked_effect_" + suffix)
                previous = evidence
                assertTrue(ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                assertTrue(await(10_000) { main { MainActivity.activeInstance === activity && activity.hasWindowFocus() } })
            }
            assertEquals(2, selectedIds.toSet().size)
            assertEquals(offered[0].first, offered[1].second)
            assertEquals(offered[0].second, offered[1].first)
            marker("actual_main_counterfactual_ids_verified")
        } finally {
            main { activity.finish() }
            assertTrue(await(10_000) { activity.isDestroyed })
            // Delete only the exact app-owned imported fixture file after
            // the actual retained runtime owner acknowledged final drain.
            assertTrue("Retained runtime did not retire", await(30_000) { vm.strictMainFixtureRetirement.get() != null })
            assertEquals(true, vm.strictMainFixtureRetirement.get())
            assertTrue("Exact owned model cleanup failed", canonical.delete())
            assertFalse(canonical.exists())
            marker("actual_main_owned_model_cleanup_verified")
        }
    }
}
