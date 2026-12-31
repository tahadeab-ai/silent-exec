package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Real MainActivity, actual composer/Send, actual native picker, actual
 * Android PackageManager fixtures; never replaces Activity content.
 * Dedicated disposable offline emulator only. The fixture does NOT press Open.
 * Absence of recorded route, telemetry or checkpoint is observed evidence,
 * not a direct counter of every possible driver/model function invocation.
 */
class LocalLauncherPickerUiFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val chosen = "com.silentexec.fixture.picker.beta"
    private val title = "Choose an app package (draft only)"
    private val labelGoal = "open SilentExec Picker Fixture 742"
    private val confirmation = "Open this app?"

    @Test fun realPickerOnlyRewritesDraftAndNewSendRequiresConfirmation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("localLauncherFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val settings = AppSettings(context)
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.executionMode = ExecutionMode.INTERACTIVE
        settings.fastRouterEnabled = true
        settings.activeModelFile = ""
        settings.onboardingReadinessShown = true
        settings.setLanguageAndApply("en")
        assertTrue("Fresh isolated checkpoint required", TaskStateStore.freshLocalLaunchAdmission(context) == FreshLocalLaunchAdmission.EMPTY)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var vm: SilentExecSessionViewModel
        try {
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
            }
            // am instrument starts/force-stops the target process, so a service
            // enabled before instrumentation can be disabled by Android. Enable
            // only now, on the dedicated disposable emulator, while UiAutomation
            // explicitly permits other accessibility services to run.
            val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            assertEquals("1", shell(automation, "getprop ro.kernel.qemu"))
            assertEquals("1", shell(automation, "settings get global airplane_mode_on"))
            assertEquals("0", shell(automation, "settings get global mobile_data"))
            assertTrue("Fixture Wi-Fi must remain disabled",
                shell(automation, "settings get global wifi_on") in setOf("0", "3"))
            val priorServices = shell(automation, "settings get secure enabled_accessibility_services")
            assertTrue("Fresh fixture must have no enabled accessibility service",
                priorServices.isEmpty() || priorServices == "null")
            val component = ComponentName(context, SilentExecAccessibilityService::class.java)
            val flattened = component.flattenToString()
            assertEquals("com.silentexec.android.debug/com.silentexec.android.exec.SilentExecAccessibilityService", flattened)
            assertEquals("", shell(automation, "settings put secure enabled_accessibility_services $flattened"))
            assertEquals("", shell(automation, "settings put secure accessibility_enabled 1"))
            assertEquals(flattened, shell(automation, "settings get secure enabled_accessibility_services"))
            assertEquals("1", shell(automation, "settings get secure accessibility_enabled"))
            inst.sendStatus(0, Bundle().apply { putString("local_picker_phase", "in_process_service_settings_verified") })
            val manager = context.getSystemService(AccessibilityManager::class.java)
            assertNotNull(manager)
            fun serviceConnected(): Boolean = main(inst) {
                val live = SilentExecAccessibilityService.get()
                val info = live?.serviceInfo?.resolveInfo?.serviceInfo
                live != null && info != null && ComponentName(info.packageName, info.name) == component &&
                    manager!!.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                        val row = it.resolveInfo?.serviceInfo
                        row != null && ComponentName(row.packageName, row.name) == component
                    }
            }
            awaitCondition("Actual screen-control service connection", 10_000L) { serviceConnected() }
            inst.sendStatus(0, Bundle().apply { putString("local_picker_phase", "actual_service_connection_verified") })
            awaitCondition("Actual focused and history-ready owner", 15_000L) {
                main(inst) {
                    MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        vm.hasRuntimeAdmission() && vm.chatState.historyLoaded &&
                        !vm.chatState.historyInteractionBlocked
                }
            }
            compose.onNodeWithTag("silentexec_nav_agent")
                .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
            awaitCondition("Actual Agent destination", 8_000L) {
                main(inst) { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode }
            }
            val session = main(inst) { vm.chatState.activeSessionId }
            // Dedicated fresh emulator process only: inspect closed metadata,
            // never emit raw diagnostic messages, draft content or screenshots.
            CrashDiagnosticStore.clearEvents()
            val initialModelLoad = PerformanceMetrics.modelLoadMs
            val initialFirstToken = PerformanceMetrics.lastFirstTokenMs
            val initialStep = PerformanceMetrics.lastAgentStep()
            val initialMessages = main(inst) { vm.chatState.messages.size }
            val initialTrace = main(inst) { vm.uiState.traceItems.size }
            fun noEffect(expectedDraft: String) {
                assertEquals(expectedDraft, main(inst) { vm.chatState.composerText })
                assertEquals(session, main(inst) { vm.chatState.activeSessionId })
                assertTrue(main(inst) { MainActivity.activeInstance === activity && activity.lifecycle.currentState == Lifecycle.State.RESUMED })
                assertFalse(main(inst) { vm.uiState.isRunning || vm.chatState.isStreaming || vm.chatState.isModelLoading })
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(context))
                assertTrue("Actual screen-control service remains connected", serviceConnected())
                assertEquals(initialMessages, main(inst) { vm.chatState.messages.size })
                assertEquals(initialTrace, main(inst) { vm.uiState.traceItems.size })
                assertEquals(initialModelLoad, PerformanceMetrics.modelLoadMs)
                assertEquals(initialFirstToken, PerformanceMetrics.lastFirstTokenMs)
                assertEquals(initialStep, PerformanceMetrics.lastAgentStep())
                val events = CrashDiagnosticStore.getEvents()
                assertTrue("Diagnostic ring must not have evicted observations",
                    events.size < CrashDiagnosticStore.MAX_EVENTS)
                assertTrue("No admitted runtime or recorded inference/action evidence",
                    events.none {
                        it.category.startsWith("AGENT_") || it.category.startsWith("LLAMA_") ||
                            it.category in setOf("PERF_MODEL_LOAD", "PERF_TTFT", "PERF_AGENT_STEP", "CHAT_ERR")
                    })
            }
            fun replaceDraft(expectedPrior: String, value: String) {
                // The closed conversation drawer retains a separate SetText
                // node ("Search chats..."). Pin the actual Agent editor by
                // its exact rendered placeholder or previously verified draft.
                noEffect(expectedPrior)
                assertTrue("Exact Agent composer owner before edit", main(inst) {
                    activity.hasWindowFocus() && vm.uiState.activeTab == AgentTab.AGENT &&
                        vm.chatState.isAgentMode && vm.chatState.activeSessionId == session
                })
                val exactText = hasText(expectedPrior.ifEmpty { "What should I do?" })
                val editor = hasSetTextAction() and (exactText or hasAnyDescendant(exactText))
                compose.onNode(editor).assertIsDisplayed().assertIsEnabled().performTextReplacement(value)
                compose.waitForIdle()
                assertTrue("Exact Agent composer owner after edit", main(inst) {
                    activity.hasWindowFocus() && vm.uiState.activeTab == AgentTab.AGENT &&
                        vm.chatState.isAgentMode && vm.chatState.activeSessionId == session
                })
                noEffect(value)
                inst.sendStatus(0, Bundle().apply { putString("local_picker_edit", "owned_agent_draft_verified") })
            }
            fun send() {
                compose.onNodeWithTag("silentexec_agent_compact_start")
                    .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
            }
            replaceDraft("", labelGoal)
            send()
            awaitNode(automation, context.packageName, title)
            awaitNode(automation, context.packageName, "com.silentexec.fixture.picker.alpha")
            val choice = awaitNode(automation, context.packageName, chosen, requireClickable = true)
            noEffect(labelGoal)
            tapCurrent(inst, choice, context.packageName, chosen)
            awaitCondition("Actual picker closed and same draft rewritten", 10_000L) {
                main(inst) { activity.hasWindowFocus() && vm.chatState.composerText == "open $chosen" }
            }
            noEffect("open $chosen")
            inst.sendStatus(0, Bundle().apply { putString("local_picker_phase", "choice_draft_only_verified") })

            send()
            awaitNode(automation, context.packageName, confirmation)
            awaitNode(automation, context.packageName, chosen, contains = true)
            awaitNode(automation, context.packageName, "android.app.Activity", contains = true)
            noEffect("open $chosen")
            // Confirmation is required; never press Open or allow a real launch.
            tapCurrent(inst, awaitNode(automation, context.packageName, "Cancel", requireClickable = true),
                context.packageName, "Cancel")
            awaitCondition("Actual host regained focus after cancel", 10_000L) {
                main(inst) { activity.hasWindowFocus() }
            }
            noEffect("open $chosen")
            inst.sendStatus(0, Bundle().apply { putString("local_picker_phase", "fresh_send_confirmation_required") })

            if (InstrumentationRegistry.getArguments().getString("livePickerExpiry") == "true") {
                replaceDraft("open $chosen", labelGoal)
                send()
                awaitNode(automation, context.packageName, title)
                noEffect(labelGoal)
                // Real host clock, no test-clock override; JVM tests cover exact
                // synchronous boundary. Verify the dialog actually stays visible
                // rather than accepting an early focus-loss dismissal as expiry.
                val visibleAt = SystemClock.elapsedRealtime()
                SystemClock.sleep(95_000L)
                assertEquals(1, visibleMatches(automation, context.packageName, title).size)
                assertFalse(main(inst) { activity.hasWindowFocus() })
                awaitCondition("Expired actual ambiguity dialog", 37_000L) {
                    main(inst) { activity.hasWindowFocus() } &&
                        visibleMatches(automation, context.packageName, title).isEmpty()
                }
                assertTrue(SystemClock.elapsedRealtime() - visibleAt >= 110_000L)
                noEffect(labelGoal)
                inst.sendStatus(0, Bundle().apply { putString("local_picker_phase", "actual_expiry_preserved_draft") })
            }
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }

    // Read to EOF so settings writes complete before their exact readback.
    // The owning disposable-emulator shell wrapper always restores both
    // secure settings, including on instrumentation failure or timeout.
    private fun shell(automation: UiAutomation, command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }.trim()

    private fun <T : Any> main(inst: Instrumentation, block: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = block() }
        return checkNotNull(result)
    }

    private fun awaitCondition(reason: String, timeoutMs: Long, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return
            SystemClock.sleep(100L)
        }
        assertTrue(reason, false)
    }

    private fun visibleMatches(
        automation: UiAutomation,
        pkg: String,
        expected: String,
        contains: Boolean = false
    ): List<AccessibilityNodeInfo> {
        val root = automation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != pkg) return emptyList()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val matches = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        var visits = 0
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (++visits > 768) return emptyList()
            val values = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            if (node.packageName?.toString() == pkg && node.isVisibleToUser && node.isEnabled &&
                values.any { if (contains) it.contains(expected) else if (expected == "Cancel") it.equals(expected, ignoreCase = true) else it == expected }) matches.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return matches
    }

    private fun awaitNode(
        automation: UiAutomation,
        pkg: String,
        expected: String,
        requireClickable: Boolean = false,
        contains: Boolean = false
    ): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        awaitCondition("Unique visible fixture UI node", 10_000L) {
            result = visibleMatches(automation, pkg, expected, contains)
                .filter { !requireClickable || it.isClickable }.singleOrNull()
            result != null
        }
        return checkNotNull(result)
    }

    private fun tapCurrent(inst: Instrumentation, node: AccessibilityNodeInfo, pkg: String, expected: String) {
        assertTrue("Current exact fixture row", node.refresh())
        assertEquals(pkg, node.packageName?.toString())
        assertTrue(node.isVisibleToUser && node.isEnabled && node.isClickable)
        assertTrue(listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).any { if (expected == "Cancel") it.equals(expected, ignoreCase = true) else it == expected })
        val bounds = Rect().also(node::getBoundsInScreen)
        assertTrue(bounds.width() > 0 && bounds.height() > 0)
        val now = SystemClock.uptimeMillis()
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try {
            inst.sendPointerSync(down)
            inst.sendPointerSync(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }
}
