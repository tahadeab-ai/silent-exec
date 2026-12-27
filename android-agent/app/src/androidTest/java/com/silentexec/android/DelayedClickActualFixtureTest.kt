package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.IdleWaiter
import com.silentexec.android.exec.SilentExecAccessibilityService
import org.junit.Assert.*
import org.junit.Test

/** Diagnostic of the existing production verifier, not an Agent/model benchmark. */
class DelayedClickActualFixtureTest {
    @Test fun singleRealClickCanBeReportedUnverifiedBeforeDelayedUiTransition() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("delayedClickFixture"))
        val ctx = inst.targetContext
        val pkg = inst.context.packageName
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        assertEquals("com.silentexec.android.debug.test", pkg)
        val component = ComponentName(pkg, "com.silentexec.android.DelayedClickSyntheticActivity")
        val serviceComponent = ComponentName(ctx.packageName, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags
        fun shell(command: String): String =
            ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun assertIsolated() {
            assertNull(cm.activeNetwork)
            assertEquals("1", shell("settings get global airplane_mode_on"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            assertTrue(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
            val enabled = shell("settings get secure enabled_accessibility_services")
            assertEquals(serviceComponent, ComponentName.unflattenFromString(enabled))
        }
        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier("delayed_click_fixture_$key", "id", pkg).also { check(it != 0) })
        fun activeRoot(): AccessibilityNodeInfo? {
            val root = ui.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != pkg) return null
            val window = ui.windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
                ?: return null
            val windowRoot = window.root ?: return null
            if (window.id != root.windowId || windowRoot.windowId != window.id ||
                windowRoot.packageName?.toString() != pkg) return null
            return root
        }
        fun fixtureNode(key: String, expectedWindow: Int? = null): AccessibilityNodeInfo? {
            val root = activeRoot() ?: return null
            if (expectedWindow != null && root.windowId != expectedWindow) return null
            val wanted = fixtureId(key)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val found = mutableListOf<AccessibilityNodeInfo>()
            var visited = 0
            while (queue.isNotEmpty()) {
                check(++visited <= 256)
                val node = queue.removeFirst()
                check(node.packageName?.toString() == pkg && node.windowId == root.windowId && !node.isPassword)
                if (node.viewIdResourceName == wanted && node.isVisibleToUser && node.isEnabled) found.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return found.singleOrNull()
        }
        fun await(description: String, condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                if (condition()) return
                SystemClock.sleep(80)
            }
            error(description)
        }
        try {
            assertIsolated()
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            await("Production Accessibility service did not connect") { SilentExecAccessibilityService.get() != null }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            val info = inst.context.packageManager.getActivityInfo(component, 0)
            assertTrue(info.enabled && info.exported && info.processName == pkg)
            val launch = shell("am start -W -n ${component.flattenToString()}")
            assertTrue(launch.lineSequence().any { it.trim() == "Status: ok" })
            await("Synthetic delayed-click Activity not foreground") {
                activeRoot() != null && shell("dumpsys activity activities").lineSequence().any {
                    (it.contains("topResumedActivity") || it.contains("mResumedActivity")) &&
                        it.contains("$pkg/com.silentexec.android.DelayedClickSyntheticActivity")
                } && fixtureNode("button") != null && fixtureNode("state") != null
            }
            val root = checkNotNull(activeRoot())
            val windowId = root.windowId
            assertTrue(windowId >= 0)
            val button = checkNotNull(fixtureNode("button", windowId))
            assertTrue(button.isClickable && !button.isEditable && button.className?.toString() == "android.widget.Button")
            assertEquals("Open delayed synthetic details", button.text?.toString())
            assertEquals("Waiting for synthetic transition", fixtureNode("state", windowId)?.text?.toString())
            assertSame(service, SilentExecAccessibilityService.get())
            assertTrue("Fixture must be quiet before a measured click", IdleWaiter.awaitSettled(maxWaitMs = 1500L))
            val planning = checkNotNull(service.extractCompressedPlanningWindow())
            assertEquals(pkg, planning.packageName)
            assertEquals(windowId, planning.windowId)
            val target = planning.elements.single { it.resourceId == fixtureId("button") && it.isClickable }
            val beforeHash = service.computeScreenSignature()
            assertEquals(pkg, service.activePackageName())
            assertEquals(beforeHash, service.computeScreenSignature())
            assertEquals("Waiting for synthetic transition", fixtureNode("state", windowId)?.text?.toString())

            // One invocation of the unchanged production executor and real driver.
            // The fixture counter independently proves one actual click effect.
            val startedAt = SystemClock.uptimeMillis()
            val result = AndroidActionExecutor(ctx).executeVerified(
                ActionCommand(ActionType.UI_CLICK, target = "#${target.index}"), confirmed = true)
            val returnedAt = SystemClock.uptimeMillis()
            assertTrue("Expected actual legacy verification failure", result is ActionExecutionResult.VerificationFailed)
            assertTrue((result as ActionExecutionResult.VerificationFailed).reason.contains("screen hash, package, and state remained unchanged"))
            assertEquals("Waiting for synthetic transition", fixtureNode("state", windowId)?.text?.toString())
            assertEquals(pkg, service.activePackageName())
            assertEquals(beforeHash, service.computeScreenSignature())

            val pattern = Regex("""Synthetic details count=(\d+) clickAt=(\d+) changedAt=(\d+)""")
            var match: MatchResult? = null
            await("Delayed real UI transition not observed in original window") {
                match = fixtureNode("state", windowId)?.text?.toString()?.let(pattern::matchEntire)
                match != null
            }
            val observed = checkNotNull(match)
            val count = observed.groupValues[1].toInt()
            val clickedAt = observed.groupValues[2].toLong()
            val changedAt = observed.groupValues[3].toLong()
            assertEquals(1, count)
            assertTrue("Click time must occur within executor invocation", clickedAt in startedAt..returnedAt)
            assertTrue("Verifier must have returned before actual delayed UI transition", returnedAt < changedAt)
            assertTrue("Fixture scheduling must honor the 700ms delay", changedAt - clickedAt >= 700L)
            assertEquals(pkg, service.activePackageName())
            assertNotEquals(beforeHash, service.computeScreenSignature())
            SystemClock.sleep(250L)
            assertEquals(observed.value, fixtureNode("state", windowId)?.text?.toString())
            assertSame(service, SilentExecAccessibilityService.get())
            assertIsolated()
            inst.sendStatus(2, Bundle().apply {
                putString("delayed_click_actual", "one_real_click_legacy_verifier_returned_before_transition")
                putString("delayed_click_timing", "dispatches=$count verifier_ms=${returnedAt-startedAt} click_to_return_ms=${returnedAt-clickedAt} click_to_change_ms=${changedAt-clickedAt}")
            })
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
        }
    }
}
