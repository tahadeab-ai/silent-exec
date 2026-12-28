package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.content.ComponentName
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Test

/** Actual strict local collector only. No Agent run, dispatch, model or external app. */
class StrictGenericActualFixtureTest {
    @Test fun actualActiveFixtureAndSensitiveResourceDenied() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("strictGenericFixture") == "true")
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        check(host == "com.silentexec.android.debug" && fixture == host + ".test")
        check(Application.getProcessName() == host)
        val serviceComponent = ComponentName(host, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val fixtureComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericSyntheticActivity")
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val manager = checkNotNull(ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java))
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val originalFlags = ui.serviceInfo.flags
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("strict_generic_fixture", value) })
        fun await(label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < end) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun offline() {
            check(network.activeNetwork == null)
            check(shell("settings get global airplane_mode_on") == "1")
            check(shell("settings get global mobile_data") == "0")
            check(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            val defaults = shell("dumpsys connectivity").lineSequence()
                .map(String::trim).filter { it.startsWith("Active default network:") }.toList()
            check(defaults.size == 1 && defaults.single() in listOf("Active default network: none", "Active default network: null"))
        }
        fun boundComponents(): List<ComponentName?> = manager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map {
                it.resolveInfo?.serviceInfo?.let { info -> ComponentName(info.packageName, info.name) }
            }
        fun noOrdinaryService(): Boolean =
            shell("settings get secure enabled_accessibility_services") in listOf("", "null") &&
                SilentExecAccessibilityService.get() == null && boundComponents().isEmpty()
        fun exactServiceBound(service: SilentExecAccessibilityService): Boolean =
            SilentExecAccessibilityService.get() === service && boundComponents() == listOf(serviceComponent) &&
                shell("settings get secure accessibility_enabled") == "1" &&
                ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")) == serviceComponent
        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier(key, "id", fixture).also { check(it != 0) })
        fun activeRoot(expected: String): AccessibilityNodeInfo? {
            val root = ui.rootInActiveWindow ?: return null
            val windows = ui.windows.orEmpty()
            val active = windows.filter { it.isActive }.singleOrNull() ?: return null
            if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION || !active.isFocused ||
                root.windowId != active.id || root.packageName?.toString() != expected ||
                !root.isVisibleToUser) return null
            val windowRoot = active.root ?: return null
            if (windowRoot != root || windowRoot.packageName?.toString() != expected ||
                windowRoot.windowId != active.id) return null
            return root
        }
        fun fixtureNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val found = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                check(found.size < 256 && node.packageName?.toString() == fixture &&
                    node.windowId == root.windowId && !node.isPassword)
                found.add(node)
                for (i in 0 until node.childCount) queue.add(checkNotNull(node.getChild(i)))
            }
            return found
        }
        fun exactNode(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
            fixtureNodes(root).filter { it.isVisibleToUser && it.viewIdResourceName == fixtureId(id) }.singleOrNull()
        fun visibleMarkerZero(root: AccessibilityNodeInfo): Boolean =
            exactNode(root, "strict_generic_marker")?.text?.toString() == "Fixture actions=0"
        fun currentFixture(): AccessibilityNodeInfo = checkNotNull(activeRoot(fixture))
        fun safeSetupTap(id: String) {
            val root = currentFixture()
            val node = checkNotNull(exactNode(root, id))
            val bounds = Rect().also(node::getBoundsInScreen)
            check(node.isClickable && node.isEnabled && !bounds.isEmpty && activeRoot(fixture) == root)
            // Only these fixed synthetic state switches are ever touched.
            check(id == "strict_generic_negative" || id == "strict_generic_empty")
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun freshStore() = check(TaskStateStore.load(ctx) == null &&
            TaskStateStore.cleanupRetry(ctx) == null &&
            TaskStateStore.freshLocalLaunchAdmission(ctx) == com.silentexec.android.core.FreshLocalLaunchAdmission.EMPTY)

        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        check(originalServices in listOf("", "null") && originalEnabled in listOf("", "null", "0", "1"))
        var modifiedService = false
        try {
            offline()
            check(noOrdinaryService())
            freshStore()
            val ownServiceInfo = ctx.packageManager.getServiceInfo(serviceComponent, 0)
            check(ownServiceInfo.enabled && !ownServiceInfo.exported && ownServiceInfo.processName == host &&
                ownServiceInfo.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE")
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            modifiedService = true
            shell("settings put secure enabled_accessibility_services " + serviceComponent.flattenToString())
            shell("settings put secure accessibility_enabled 1")
            await("Exact production service unavailable") {
                SilentExecAccessibilityService.get()?.let(::exactServiceBound) == true
            }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            val info = inst.context.packageManager.getActivityInfo(fixtureComponent, 0)
            check(info.enabled && info.exported && info.processName == fixture)
            check(shell("am start -W -n " + fixtureComponent.flattenToString()).lineSequence()
                .any { it.trim() == "Status: ok" })
            await("Active synthetic catalog unavailable") {
                activeRoot(fixture)?.let { root ->
                    visibleMarkerZero(root) && exactNode(root, "strict_generic_catalog")?.let {
                        it.isClickable && it.isEnabled && it.text?.toString() == "Catalog"
                    } == true
                } == true
            }
            val positiveRoot = currentFixture()
            val positive = service.observeStrictGenericPlanning()
            check(positive is StrictGenericPlanningResult.Ready)
            check(positive.planningWindow.packageName == fixture &&
                positive.planningWindow.windowId == positiveRoot.windowId &&
                positive.planningWindow.elements.any { it.label == "Catalog" && it.isClickable } &&
                positive.planningWindow.elements.any { it.label == "Fixture actions=0" })
            check(activeRoot(fixture) == positiveRoot && visibleMarkerZero(currentFixture()))
            freshStore()
            mark("active_fixture_positive_exact_catalog_zero_actions")

            safeSetupTap("strict_generic_negative")
            await("Actual resource-only negative fixture unavailable") {
                activeRoot(fixture)?.let { root ->
                    visibleMarkerZero(root) && exactNode(root, "checkout")?.let {
                        it.isEnabled && it.isClickable && it.text.isNullOrBlank() &&
                            it.contentDescription.isNullOrBlank()
                    } == true
                } == true
            }
            val negativeRoot = currentFixture()
            val negative = service.observeStrictGenericPlanning()
            check(negative == StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.UNSAFE_CONTENT))
            check(activeRoot(fixture) == negativeRoot && visibleMarkerZero(currentFixture()) &&
                exactNode(currentFixture(), "checkout") != null)
            freshStore()
            mark("real_resource_only_checkout_denied_zero_actions")

            safeSetupTap("strict_generic_empty")
            await("Actual empty synthetic screen not observed") {
                activeRoot(fixture)?.let { root ->
                    fixtureNodes(root).filter { it.isVisibleToUser }.none {
                        !it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank() ||
                            it.isClickable || it.isEditable || it.isCheckable || it.isScrollable
                    }
                } == true
            }
            val emptyRoot = currentFixture()
            val empty = service.observeStrictGenericPlanning()
            check(empty is StrictGenericPlanningResult.Unavailable)
            check(activeRoot(fixture) == emptyRoot)
            freshStore()
            mark("actual_empty_fixture_no_planning_snapshot")

            // Return only to the exact own debug app. No external app or screen.
            val launch = shell("am start -W --activity-reorder-to-front -n " +
                host + "/com.silentexec.android.ui.MainActivity")
            check(launch.lineSequence().any { it.trim() == "Status: ok" })
            await("Own debug host not active") {
                activeRoot(host) != null && MainActivity.activeInstance != null
            }
            val selfRoot = checkNotNull(activeRoot(host))
            check(service.observeStrictGenericPlanning() == StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE))
            check(activeRoot(host) == selfRoot && exactServiceBound(service))
            inst.runOnMainSync {
                val activity = checkNotNull(MainActivity.activeInstance)
                check(!activity.isDestroyed && !activity.isFinishing)
                val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                check(vm.hasRuntimeAdmission() && !vm.uiState.isRunning && vm.activeEngine == null &&
                    vm.activeAgentJob == null && !vm.agentModelWork.hasOutstandingWork() &&
                    !vm.llamaEngine.isLoaded() && !vm.liteRtLmRuntime.isLoaded())
            }
            check(CrashDiagnosticStore.getEvents().none {
                it.category in setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "LLAMA_INFER", "AGENT_ADMISSION", "AGENT_OUTPUT")
            })
            freshStore()
            offline()
            mark("actual_self_host_denied_no_agent_or_model_request")
        } finally {
            try {
                if (modifiedService) {
                    if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services ''")
                    when (originalEnabled) {
                        "0", "1" -> shell("settings put secure accessibility_enabled " + originalEnabled)
                        "" -> shell("settings put secure accessibility_enabled ''")
                        "null" -> shell("settings delete secure accessibility_enabled")
                    }
                    await("Ordinary service did not disconnect") { noOrdinaryService() }
                    check(shell("settings get secure enabled_accessibility_services") == originalServices)
                    check(shell("settings get secure accessibility_enabled") == originalEnabled)
                }
            } finally {
                ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            }
        }
    }
}
