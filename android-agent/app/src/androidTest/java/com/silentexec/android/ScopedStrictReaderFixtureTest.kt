package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictGenericDetailedResult
import com.silentexec.android.exec.StrictGenericExpectedReadScope
import com.silentexec.android.exec.StrictGenericObservationBudget
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.exec.StrictGenericWindowIdentity
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One disposable, offline API31 native scope gate. Test harness starts only
 * its two exact signer-verified synthetic activities as external setup; no
 * product route, launch request, click/type, model, screenshot or persistence.
 * Pure JVM spies establish ordering; real results below do not independently
 * instrument every Android getter.
 */
class ScopedStrictReaderFixtureTest {
    private val alpha = "com.silentexec.fixture.scopedreader.alpha"
    private val beta = "com.silentexec.fixture.scopedreader.beta"
    private lateinit var inst: Instrumentation
    private lateinit var ui: UiAutomation

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        inst.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use {
            val bytes = ByteArray(8193)
            var size = 0
            while (size < bytes.size) {
                val n = it.read(bytes, size, bytes.size - size)
                if (n < 0) break
                if (n == 0) break
                size += n
            }
            check(size <= 8192) { "Fixture shell response exceeded bound" }
            String(bytes, 0, size, Charsets.UTF_8).trim()
        }

    private fun marker(name: String) =
        inst.sendStatus(2, Bundle().apply { putString("scoped_reader_fixture", name) })

    private fun await(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < timeoutMs) {
            if (predicate()) return true
            SystemClock.sleep(100L)
        }
        return false
    }

    private fun exactRoot(pkg: String): AccessibilityNodeInfo? {
        val root = ui.rootInActiveWindow ?: return null
        // Do not inspect children or text for a wrong owner; no inactive fallback.
        if (root.packageName?.toString() != pkg || root.windowId < 0) return null
        if (!root.refresh() || root.packageName?.toString() != pkg || !root.isVisibleToUser) return null
        return root
    }

    private fun verifyOwnedTarget(pkg: String, signer: String) {
        assertTrue("Synthetic target only", pkg == alpha || pkg == beta)
        val pm = inst.targetContext.packageManager
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signing = requireNotNull(info.signingInfo)
        val cert = signing.apkContentsSigners.singleOrNull()
        assertTrue("Exactly one current fixture signer", !signing.hasMultipleSigners() && cert != null)
        val digest = MessageDigest.getInstance("SHA-256").digest(requireNotNull(cert).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertTrue("Exact job fixture signer", digest == signer)
        @Suppress("DEPRECATION")
        val activity = pm.getActivityInfo(ComponentName(pkg, "$pkg.ScopedFixtureActivity"), 0)
        assertTrue("Exact enabled exported synthetic activity", activity.packageName == pkg &&
            activity.name == "$pkg.ScopedFixtureActivity" && activity.enabled &&
            activity.applicationInfo.enabled && activity.exported && activity.permission.isNullOrEmpty())
    }

    private fun startOwnedTarget(pkg: String, signer: String) {
        verifyOwnedTarget(pkg, signer)
        // Instrumentation-owned setup only. Fixed component, current user,
        // one start, no model/Agent/app-launch helper and no arbitrary shell.
        val response = when (pkg) {
            alpha -> shell("am start -W --user 0 -n com.silentexec.fixture.scopedreader.alpha/.ScopedFixtureActivity")
            beta -> shell("am start -W --user 0 -n com.silentexec.fixture.scopedreader.beta/.ScopedFixtureActivity")
            else -> error("Not an owned target")
        }
        assertTrue("Exact setup activity start", response.lines().count { it == "Status: ok" } == 1 &&
            response.lines().none { it.startsWith("Warning") || it.startsWith("Error") })
        assertTrue("Owned target must become actual active root", await(8_000L) { exactRoot(pkg) != null })
        verifyOwnedTarget(pkg, signer)
    }

    private fun targetNode(pkg: String, id: String): AccessibilityNodeInfo {
        assertTrue(pkg == alpha || pkg == beta)
        assertTrue(id in setOf("first_control", "second_control", "protected_field"))
        val root = requireNotNull(exactRoot(pkg))
        val window = root.windowId
        val rows = root.findAccessibilityNodeInfosByViewId("$pkg:id/$id")
        assertTrue("Exactly one owned fixture node", rows.size == 1)
        val node = rows.single()
        assertTrue("Current exact owned fixture node", node.refresh() && node.packageName?.toString() == pkg &&
            node.windowId == window && node.isVisibleToUser && node.isEnabled &&
            exactRoot(pkg)?.let { it == root && it.windowId == window } == true)
        return node
    }

    private fun unchangedControls(pkg: String) {
        for (id in listOf("first_control", "second_control")) {
            val node = targetNode(pkg, id)
            assertTrue("Actual fixture checkable unchanged", node.isCheckable && !node.isChecked)
        }
    }

    private fun denied(value: StrictGenericPlanningResult, reason: StrictGenericPlanningResult.Denial) {
        assertTrue("Actual scoped planning denied with exact category",
            value is StrictGenericPlanningResult.Unavailable && value.reason == reason)
    }

    private fun deniedDetailed(value: StrictGenericDetailedResult<AccessibilityNodeInfo>,
                               reason: StrictGenericPlanningResult.Denial) {
        assertTrue("Actual scoped detailed denied with exact category",
            value is StrictGenericDetailedResult.Unavailable && value.result.reason == reason)
    }

    @Test fun actualOwnedScopedFramesAndProtectedWrongRootStayReadOnly() {
        inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("scopedReaderFixture"))
        val signer = requireNotNull(args.getString("scopedReaderSigner"))
        assertTrue(signer.matches(Regex("[0-9a-f]{64}")))
        val ctx = inst.targetContext
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        assertEquals(31, android.os.Build.VERSION.SDK_INT)
        assertTrue(android.os.Build.SUPPORTED_ABIS.contains("x86_64"))
        assertTrue(Process.myUserHandle() == UserHandle.getUserHandleForUid(0))
        ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals("1", shell("settings get global airplane_mode_on"))
        assertEquals("0", shell("settings get global mobile_data"))
        assertTrue(shell("settings get global wifi_on") in setOf("0", "3"))
        val previousServices = shell("settings get secure enabled_accessibility_services")
        assertTrue(previousServices in setOf("", "null"))
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val flattened = component.flattenToString()
        assertEquals("com.silentexec.android.debug/com.silentexec.android.exec.SilentExecAccessibilityService", flattened)
        val oldUiFlags = requireNotNull(ui.serviceInfo).flags
        var host: MainActivity? = null
        try {
            assertEquals("", shell("settings put secure enabled_accessibility_services $flattened"))
            assertEquals("", shell("settings put secure accessibility_enabled 1"))
            assertEquals(flattened, shell("settings get secure enabled_accessibility_services"))
            assertEquals("1", shell("settings get secure accessibility_enabled"))
            val info = requireNotNull(ui.serviceInfo)
            info.flags = oldUiFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            ui.serviceInfo = info
            assertTrue((requireNotNull(ui.serviceInfo).flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0)
            val manager = ctx.getSystemService(AccessibilityManager::class.java)
            assertNotNull(manager)
            assertTrue("Exact actual service registration", await(10_000L) {
                main {
                    val live = SilentExecAccessibilityService.get()
                    val declared = live?.serviceInfo?.resolveInfo?.serviceInfo
                    live != null && declared != null && ComponentName(declared.packageName, declared.name) == component &&
                        manager!!.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                            val row = it.resolveInfo?.serviceInfo
                            row != null && ComponentName(row.packageName, row.name) == component
                        }
                }
            })
            val service = requireNotNull(SilentExecAccessibilityService.get())
            fun budget() = StrictGenericObservationBudget(externalCheck = {
                check(SilentExecAccessibilityService.get() === service)
            })
            marker("actual_service_connected")

            val settings = AppSettings(ctx)
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.activeModelFile = ""
            settings.onboardingReadinessShown = true
            settings.setLanguageAndApply("en")
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            host = activity
            val vm = main {
                ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].also {
                    it.uiState.showPermissionsHub = false
                }
            }
            assertTrue("Exact own activity foreground and owner ready", await(15_000L) {
                main {
                    MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        vm.hasRuntimeAdmission() && vm.chatState.historyLoaded
                } && exactRoot(ctx.packageName) != null
            })
            CrashDiagnosticStore.clearEvents()
            val initialModelLoad = PerformanceMetrics.modelLoadMs
            val initialToken = PerformanceMetrics.lastFirstTokenMs
            val initialStep = PerformanceMetrics.lastAgentStep()
            val initialTrace = main { vm.uiState.traceItems.size }
            val initialMessages = main { vm.chatState.messages.size }
            fun noEffect() {
                assertTrue(main {
                    MainActivity.activeInstance === activity && vm.hasRuntimeAdmission() &&
                        vm.activeEngine == null && vm.activeAgentJob == null &&
                        !vm.agentModelWork.hasOutstandingWork() && !vm.uiState.isRunning &&
                        !vm.chatState.isStreaming && !vm.chatState.isModelLoading &&
                        vm.uiState.traceItems.size == initialTrace && vm.chatState.messages.size == initialMessages
                })
                assertTrue(SilentExecAccessibilityService.get() === service)
                assertFalse(vm.llamaEngine.isLoaded())
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertEquals(initialModelLoad, PerformanceMetrics.modelLoadMs)
                assertEquals(initialToken, PerformanceMetrics.lastFirstTokenMs)
                assertEquals(initialStep, PerformanceMetrics.lastAgentStep())
                val events = CrashDiagnosticStore.getEvents()
                assertTrue(events.size < CrashDiagnosticStore.MAX_EVENTS)
                assertTrue("No model or Agent dispatch telemetry observed",
                    events.none { it.category.startsWith("AGENT_") || it.category.startsWith("LLAMA_") ||
                        it.category in setOf("PERF_MODEL_LOAD", "PERF_TTFT", "PERF_AGENT_STEP", "CHAT_ERR") })
            }

            denied(service.observeScopedStrictGenericPlanning(StrictGenericExpectedReadScope(alpha), time = budget()),
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
            deniedDetailed(service.observeScopedStrictGenericDetailed(
                StrictGenericExpectedReadScope(ctx.packageName), time = budget()),
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
            noEffect()
            marker("actual_self_root_denied")

            startOwnedTarget(alpha, signer)
            unchangedControls(alpha)
            val rootBefore = requireNotNull(exactRoot(alpha))
            val first = service.observeScopedStrictGenericPlanning(StrictGenericExpectedReadScope(alpha), time = budget())
            assertTrue("Actual first scoped frame", first is StrictGenericPlanningResult.Ready)
            val firstFrame = (first as StrictGenericPlanningResult.Ready).planningWindow
            assertTrue("Actual owned first window", firstFrame.packageName == alpha &&
                firstFrame.windowId == rootBefore.windowId && firstFrame.orientation in 1..2)
            val identity = StrictGenericWindowIdentity(alpha, firstFrame.windowId, firstFrame.orientation)
            val second = service.observeScopedStrictGenericDetailed(
                StrictGenericExpectedReadScope(alpha, identity), time = budget())
            assertTrue("Actual second independent scoped detailed frame", second is StrictGenericDetailedResult.Ready<*>)
            val secondFrame = (second as StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>).planningWindow
            assertTrue("Two exact distinct planning windows agree", firstFrame !== secondFrame && firstFrame == secondFrame)
            assertTrue("Exact synthetic offered controls", firstFrame.elements.filter { it.isClickable && it.isCheckable }
                .map { it.label }.toSet() == setOf("Reading mode", "Wide margins"))
            assertTrue("Root identity still exact", exactRoot(alpha)?.let { it == rootBefore && it.windowId == identity.windowId } == true)
            unchangedControls(alpha)
            noEffect()
            marker("actual_two_stable_scoped_frames")

            val wrongId = if (identity.windowId == Int.MAX_VALUE) identity.windowId - 1 else identity.windowId + 1
            deniedDetailed(service.observeScopedStrictGenericDetailed(
                StrictGenericExpectedReadScope(alpha, identity.copy(windowId = wrongId)), time = budget()),
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
            denied(service.observeScopedStrictGenericPlanning(StrictGenericExpectedReadScope(beta), time = budget()),
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
            unchangedControls(alpha)
            noEffect()
            marker("actual_wrong_window_package_denied")

            startOwnedTarget(beta, signer)
            assertTrue("Actual owned protected field visible and password", targetNode(beta, "protected_field").isPassword)
            denied(service.observeScopedStrictGenericPlanning(
                StrictGenericExpectedReadScope(alpha, identity), time = budget()),
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
            deniedDetailed(service.observeScopedStrictGenericDetailed(
                StrictGenericExpectedReadScope(beta), time = budget()),
                StrictGenericPlanningResult.Denial.UNSAFE_CONTENT)
            unchangedControls(beta)
            noEffect()
            marker("actual_other_foreground_and_password_denied")
            marker("actual_read_only_state_unchanged")
        } finally {
            host?.let { main { it.finish() } }
            val currentInfo = requireNotNull(ui.serviceInfo)
            currentInfo.flags = oldUiFlags
            ui.serviceInfo = currentInfo
            assertEquals(oldUiFlags, requireNotNull(ui.serviceInfo).flags)
            if (previousServices == "null") shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services ''")
            // The outer runner checks the original state after UiAutomation unregisters.
            shell("settings put secure accessibility_enabled 0")
        }
    }
}
