package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.app.Application
import android.content.ComponentName
import android.net.ConnectivityManager
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.SilentExecAccessibilityService
import org.junit.Test

/** Read-only legacy observer baseline: no Agent run, model or stale UI dispatch. */
class GenericInactiveWindowActualFixtureTest {
    @Test fun observeInactiveFixtureOnlyIfRealSplitTopologyProven() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("genericInactiveWindow") == "true")
        val ctx = inst.targetContext
        val pkg = inst.context.packageName
        check(ctx.packageName == "com.silentexec.android.debug" && pkg == "com.silentexec.android.debug.test")
        val component = ComponentName(pkg, "com.silentexec.android.GenericInactiveWindowSyntheticActivity")
        val serviceComponent = ComponentName(ctx.packageName, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags

        fun shell(command: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

        fun assertIsolated(serviceEnabled: Boolean) {
            check(cm.activeNetwork == null) { "Unexpected default network" }
            check(shell("settings get global airplane_mode_on") == "1")
            check(shell("settings get global mobile_data") == "0")
            check(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            check(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
            val enabledServices = shell("settings get secure enabled_accessibility_services")
            val enabled = shell("settings get secure accessibility_enabled")
            if (serviceEnabled) {
                check(enabled == "1" && ComponentName.unflattenFromString(enabledServices) == serviceComponent)
            } else {
                check(enabledServices == "null" || enabledServices.isEmpty())
                // Non-suppressing UiAutomation itself may set this global
                // flag without an enabled user accessibility service.
                check(enabled == "null" || enabled == "0" || enabled == "1")
            }
        }

        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier("generic_inactive_fixture_$key", "id", pkg).also { check(it != 0) })


        data class WindowEvidence(
            val activeId: Int, val fixtureId: Int, val fixtureInactive: Boolean,
            val fixtureBounds: Rect, val hostBounds: Rect?
        )

        fun exactFixtureNode(root: AccessibilityNodeInfo, key: String): AccessibilityNodeInfo? {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val found = mutableListOf<AccessibilityNodeInfo>()
            var visited = 0
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (++visited > 256 || node.packageName?.toString() != pkg ||
                    node.windowId != root.windowId || node.isPassword) return null
                if (node.isVisibleToUser && node.viewIdResourceName == fixtureId(key)) found.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return found.singleOrNull()
        }

        // Only inspect host package/window identity, never host text or child nodes.
        // The sole content read is the fixed synthetic fixture marker.
        fun evidence(windows: List<AccessibilityWindowInfo>?, activeRoot: AccessibilityNodeInfo?,
                     split: Boolean): WindowEvidence? {
            val root = activeRoot ?: return null
            val apps = windows.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            if (apps.size != if (split) 2 else 1) return null
            val active = apps.filter { it.isActive }.singleOrNull() ?: return null
            val expectedActive = if (split) ctx.packageName else pkg
            if (!active.isFocused || active.id != root.windowId ||
                root.packageName?.toString() != expectedActive) return null
            val fixture = apps.filter { it.root?.packageName?.toString() == pkg }.singleOrNull() ?: return null
            val aRoot = fixture.root ?: return null
            val activeWindowRoot = active.root ?: return null
            if (activeWindowRoot.windowId != root.windowId ||
                activeWindowRoot.packageName?.toString() != expectedActive ||
                aRoot.windowId != fixture.id || !aRoot.isVisibleToUser) return null
            val marker = exactFixtureNode(aRoot, "marker") ?: return null
            if (marker.text?.toString() != "Fixture A synthetic marker") return null
            val aBounds = Rect().also(fixture::getBoundsInScreen)
            val markerBounds = Rect().also(marker::getBoundsInScreen)
            if (aBounds.isEmpty || markerBounds.isEmpty || !aBounds.contains(markerBounds)) return null
            if (!split) {
                if (active.id != fixture.id || !fixture.isFocused) return null
                return WindowEvidence(active.id, fixture.id, false, aBounds, null)
            }
            if (fixture.id == active.id || fixture.isActive || fixture.isFocused) return null
            val hostBounds = Rect().also(active::getBoundsInScreen)
            if (hostBounds.isEmpty || Rect.intersects(aBounds, hostBounds)) return null
            return WindowEvidence(active.id, fixture.id, true, aBounds, hostBounds)
        }

        fun agreed(service: SilentExecAccessibilityService, split: Boolean): WindowEvidence? {
            val automation = evidence(ui.windows, ui.rootInActiveWindow, split)
            val accessibility = evidence(service.windows, service.rootInActiveWindow, split)
            return automation?.takeIf { it == accessibility }
        }

        fun awaitAgreed(service: SilentExecAccessibilityService, split: Boolean): WindowEvidence {
            val end = SystemClock.uptimeMillis() + 12_000
            var previous: WindowEvidence? = null
            var samples = 0
            while (SystemClock.uptimeMillis() < end) {
                val now = agreed(service, split)
                samples++
                if (now != null && now == previous) return now
                previous = now
                SystemClock.sleep(250)
            }
            inst.sendStatus(2, Bundle().apply {
                putString("generic_inactive_topology_unavailable",
                    "split=$split samples=$samples automationApplications=${ui.windows.orEmpty().count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }} serviceApplications=${service.windows.orEmpty().count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }}")
            })
            error("Real dual-provider window topology not established; no inference or stale dispatch attempted")
        }

        fun await(description: String, condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                if (condition()) return
                SystemClock.sleep(80)
            }
            error(description)
        }

        // am instrument force-stops the target. Enable only from this
        // running process after the non-suppressing UiAutomation connection.
        // The outer disposable workflow independently restores these exact
        // original settings if instrumentation times out or fails.
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        check(originalServices == "null" || originalServices.isEmpty())
        check(originalEnabled == "null" || originalEnabled == "0" || originalEnabled == "1")
        var enableAttempted = false
        try {
            assertIsolated(serviceEnabled = false)
            check(Application.getProcessName() == ctx.packageName &&
                ctx.applicationInfo.processName == ctx.packageName)
            val serviceInfo = ctx.packageManager.getServiceInfo(serviceComponent, 0)
            check(serviceInfo.enabled && !serviceInfo.exported && serviceInfo.processName == ctx.packageName &&
                serviceInfo.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE")
            check(SilentExecAccessibilityService.get() == null)
            check(TaskStateStore.load(ctx) == null) { "Fixture requires a fresh checkpoint store" }
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            enableAttempted = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            await("Production service unavailable") { SilentExecAccessibilityService.get() != null }
            assertIsolated(serviceEnabled = true)
            val service = checkNotNull(SilentExecAccessibilityService.get())
            val info = inst.context.packageManager.getActivityInfo(component, 0)
            check(info.enabled && info.exported && info.processName == pkg)
            val launch = shell("am start -W -n ${component.flattenToString()}")
            check(launch.lineSequence().any { it.trim() == "Status: ok" })

            val a = awaitAgreed(service, split = false)
            val observer = AgentOrchestrator.defaultObserver()
            val sanity = observer.observe()
            check(sanity.packageName == pkg && sanity.planningWindow?.windowId == a.fixtureId &&
                sanity.elements.any { it.contains("Fixture A synthetic marker") })
            check(agreed(service, split = false) == a)
            inst.sendStatus(2, Bundle().apply {
                putString("generic_inactive_a_active", "dual_provider_exact_fixture_active_legacy_read_only")
                putString("generic_inactive_a_identity", "fixtureWindow=${a.fixtureId} active=true focused=true type=application markerVisible=true providersAgree=true")
            })

            // One ordinary test-setup action on the current synthetic button.
            // It is not an Agent action. The visible fixture opens only our
            // fixed debug host via Android's public LAUNCH_ADJACENT API.
            val active = checkNotNull(ui.rootInActiveWindow)
            check(active.packageName?.toString() == pkg && active.windowId == a.fixtureId)
            val adjacent = checkNotNull(exactFixtureNode(active, "adjacent"))
            check(adjacent.isClickable && adjacent.isEnabled && agreed(service, split = false) == a)
            check(adjacent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Synthetic setup click rejected" }
            val split = awaitAgreed(service, split = true)
            check(split.fixtureInactive && split.activeId != split.fixtureId)
            inst.sendStatus(2, Bundle().apply {
                putString("generic_inactive_split_proven", "host_active_fixture_inactive_visible_dual_provider_twice")
                putString("generic_inactive_split_identity", "hostWindow=${split.activeId} hostActive=true hostFocused=true fixtureWindow=${split.fixtureId} fixtureActive=false fixtureFocused=false markerVisible=true appBoundsDisjoint=true providersAgree=true")
            })

            // Only one legacy read under the proven split topology. No model,
            // Agent execution, synthetic stale action, or host content exposure.
            val legacy = observer.observe()
            check(agreed(service, split = true) == split)
            val selected = when {
                legacy.packageName == pkg && legacy.planningWindow?.windowId == split.fixtureId &&
                    legacy.elements.any { it.contains("Fixture A synthetic marker") } ->
                    "inactive_fixture_selected"
                legacy.packageName.isBlank() && legacy.elements.isEmpty() -> "unavailable_no_inactive_selection"
                else -> error("Legacy observation returned a different or unverified source")
            }
            check(TaskStateStore.load(ctx) == null)
            check(SilentExecAccessibilityService.get() === service)
            assertIsolated(serviceEnabled = true)
            inst.sendStatus(2, Bundle().apply {
                putString("generic_inactive_legacy_outcome", selected)
                putString("generic_inactive_scope", "read_only_no_agent_no_model_no_stale_dispatch")
            })
        } finally {
            try {
                if (enableAttempted) {
                    if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services ''")
                    if (originalEnabled == "null") shell("settings delete secure accessibility_enabled")
                    else shell("settings put secure accessibility_enabled $originalEnabled")
                    check(shell("settings get secure enabled_accessibility_services") == originalServices)
                    check(shell("settings get secure accessibility_enabled") == originalEnabled)
                }
            } finally {
                ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            }
        }
    }
}
