package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.*
import org.junit.Test

/** Actual UI preference and first-task acceptance, only on isolated offline debug CI. */
class FastPathPreferenceRecoveryFixtureTest {
    @Test fun disabledFastPathPreservesDraftAndExplicitlyEnabledSettingsLaunchVerifiesForeground() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("fastPathPreferenceFixture"))
        val ctx = inst.targetContext
        val pkg = ctx.packageName
        assertEquals("com.silentexec.android.debug", pkg)
        assertEquals("com.silentexec.android.debug.test", inst.context.packageName)
        assertEquals(pkg, Application.getProcessName())
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags
        val service = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val settings = AppSettings(ctx)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val originalReadiness = settings.onboardingReadinessShown
        val model = "ci-missing-explicit-launch-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, model)
        assertFalse(modelFile.exists())
        val goal = "open phone settings"
        val notice = "Fast Path is off. Enable Fast Path in Settings to open this app, or open it manually. Your draft is preserved."
        lateinit var vm: SilentExecSessionViewModel
        var activity: MainActivity? = null
        var modifiedService = false

        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("fast_path_preference_fixture", value) })
        fun await(label: String, timeout: Long = 15_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun assertOffline() {
            assertNull(cm.activeNetwork)
            assertEquals("1", shell("settings get global airplane_mode_on"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            assertTrue(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
        }
        fun topResumed(expected: String): Boolean =
            shell("dumpsys activity activities").lineSequence().any {
                (it.contains("topResumedActivity") || it.contains("mResumedActivity")) && it.contains("$expected/")
            }
        fun stableOwner(): Boolean {
            val root = ui.rootInActiveWindow ?: return false
            if (root.packageName?.toString() != pkg) return false
            val window = ui.windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
                ?: return false
            val windowRoot = window.root ?: return false
            return root.windowId == window.id && windowRoot.windowId == window.id &&
                windowRoot.packageName?.toString() == pkg
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            if (!stableOwner()) return emptyList()
            val root = ui.rootInActiveWindow ?: return emptyList()
            if (root.packageName?.toString() != pkg) return emptyList()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val visible = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            var visits = 0
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                check(++visits <= 512) { "Fixture own-window search exceeded bound" }
                if (node.packageName?.toString() != pkg || node.windowId != root.windowId || node.isPassword) return emptyList()
                if (node.isVisibleToUser) visible.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return visible
        }
        fun named(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
            nodes().filter {
                (it.text?.toString() == label || it.contentDescription?.toString() == label) && predicate(it)
            }.singleOrNull()
        fun control(label: String, predicate: (AccessibilityNodeInfo) -> Boolean, scroll: Boolean = false): AccessibilityNodeInfo {
            var result: AccessibilityNodeInfo? = null
            var scrolls = 0
            var lastScrollAt = 0L
            await("Fixture exact visible control unavailable: $label") {
                result = named(label, predicate)
                if (result != null) true
                else {
                    val now = SystemClock.uptimeMillis()
                    if (scroll && scrolls < 5 && now - lastScrollAt >= 700L) {
                        val viewport = nodes().filter { n ->
                            n.isScrollable && n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
                        }.maxByOrNull { n -> Rect().also(n::getBoundsInScreen).height() }
                        if (viewport != null) {
                            scrolls++
                            lastScrollAt = now
                            check(viewport.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                        }
                    }
                    false
                }
            }
            return checkNotNull(result)
        }
        fun tap(node: AccessibilityNodeInfo, sync: Boolean = true) {
            check(stableOwner()) { "Fixture lost actual active host window before UI tap" }
            check(node.refresh() && node.isVisibleToUser && node.isEnabled && node.isClickable)
            check(node.packageName?.toString() == pkg && node.windowId == ui.rootInActiveWindow?.windowId)
            val bounds = Rect().also(node::getBoundsInScreen)
            check(!bounds.isEmpty)
            val down = SystemClock.uptimeMillis()
            fun inject(action: Int) {
                val motion = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try {
                    motion.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    check(ui.injectInputEvent(motion, sync))
                } finally { motion.recycle() }
            }
            inject(MotionEvent.ACTION_DOWN)
            inject(MotionEvent.ACTION_UP)
        }
        fun noModelWork() {
            assertFalse(vm.llamaEngine.isLoaded())
            assertFalse(vm.liteRtLmRuntime.isLoaded())
            assertFalse(vm.agentModelWork.hasOutstandingWork())
            assertFalse(modelFile.exists())
            val forbidden = setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "AGENT_STEP", "LLAMA_INFER", "AGENT_OUTPUT")
            assertTrue(CrashDiagnosticStore.getEvents().none { it.category in forbidden })
        }
        fun showSettings() {
            inst.runOnMainSync { vm.uiState.activeTab = AgentTab.SETTINGS }
        }
        fun showAgent() {
            inst.runOnMainSync {
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
        }
        fun toggle(expectedBefore: Boolean, expectedAfter: Boolean) {
            val button = control("Fast Path", { it.isCheckable && it.isClickable && it.isEnabled && it.isChecked == expectedBefore }, scroll = true)
            tap(button)
            await("Preference readback did not match actual switch") {
                var readback = false
                inst.runOnMainSync { readback = settings.fastRouterEnabled == expectedAfter && vm.uiState.fastRouterEnabled == expectedAfter }
                readback && named("Fast Path") { it.isCheckable && it.isChecked == expectedAfter } != null
            }
        }
        fun ownLaunchObservation(): Boolean {
            val observed = SilentExecAccessibilityService.get()?.observeFastLaunchForeground()
            return observed?.packageName == pkg && observed.elements.isEmpty() && observed.signatureHash.isNotBlank()
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        try {
            assertOffline()
            assertNull(TaskStateStore.load(ctx))
            assertTrue(originalServices in listOf("", "null"))
            assertTrue(originalEnabled in listOf("", "null", "0", "1"))
            assertNull(SilentExecAccessibilityService.get())
            val serviceInfo = ctx.packageManager.getServiceInfo(service, 0)
            assertEquals(pkg, serviceInfo.processName)
            assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", serviceInfo.permission)
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            withFixtureLocale(inst, "en") {
                settings.onboardingReadinessShown = true
                settings.inferenceSource = InferenceSource.OFFLINE
                settings.activeModelFile = model
                settings.fastRouterEnabled = true
                settings.executionMode = ExecutionMode.INTERACTIVE
                val launched = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                activity = launched
                awaitUiFixtureOwner(inst, launched)
                inst.runOnMainSync {
                    vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                    vm.uiState.showPermissionsHub = false
                    assertEquals("en", launched.resources.configuration.locales[0].language)
                    assertTrue(vm.uiState.fastRouterEnabled)
                    assertEquals(ExecutionMode.INTERACTIVE, vm.uiState.executionMode)
                }
                // The production service must bind after instrumentation starts.
                // No screen-control enablement occurs outside this disposable fixture.
                modifiedService = true
                shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
                shell("settings put secure accessibility_enabled 1")
                assertEquals(service, ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")))
                assertEquals("1", shell("settings get secure accessibility_enabled"))
                await("Production service did not connect in instrumentation process", 30_000) {
                    SilentExecAccessibilityService.get() != null &&
                        manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                            it.resolveInfo?.serviceInfo?.let { info -> ComponentName(info.packageName, info.name) } == service
                        }
                }
                mark("service_bound_after_instrumentation_offline")
                await("Chat history fixture not ready") {
                    var ready = false
                    inst.runOnMainSync { ready = vm.chatState.historyLoaded && !vm.chatState.historyInteractionBlocked && !vm.chatState.requiresComposerModeReview }
                    ready
                }
                inst.runOnMainSync {
                    assertFalse(vm.uiState.isRunning)
                    assertTrue(vm.uiState.traceItems.isEmpty())
                    CrashDiagnosticStore.clearEvents()
                    noModelWork()
                }
                showSettings()
                toggle(expectedBefore = true, expectedAfter = false)
                showAgent()
                inst.runOnMainSync { vm.chatState.composerText = goal }
                val draft = control(goal, { it.isEditable && it.isEnabled })
                assertTrue(draft.isEditable)
                val send = control("Send", { it.isClickable && it.isEnabled })
                val initial = mutableListOf<TraceItem>()
                var initialPhase: com.silentexec.android.core.AgentPhase? = null
                inst.runOnMainSync {
                    initial.addAll(vm.uiState.traceItems)
                    initialPhase = vm.uiState.currentPhase
                }
                assertTrue(topResumed(pkg))
                val toast = ui.executeAndWaitForEvent(
                    { tap(send, sync = false) },
                    { event -> event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        event.text.any { it.toString() == notice } }, 5_000)
                toast.recycle()
                control(goal, { it.isEditable && it.isEnabled })
                inst.runOnMainSync {
                    assertFalse(vm.uiState.isRunning)
                    assertNull(vm.activeEngine)
                    assertEquals(initial, vm.uiState.traceItems.toList())
                    assertEquals(initialPhase, vm.uiState.currentPhase)
                    assertEquals(goal, vm.chatState.composerText)
                    assertFalse(settings.fastRouterEnabled)
                    assertFalse(vm.uiState.fastRouterEnabled)
                    noModelWork()
                }
                assertNull(TaskStateStore.load(ctx))
                assertTrue(topResumed(pkg) && stableOwner())
                mark("disabled_real_send_preserved_draft_no_task_no_model")
                showSettings()
                toggle(expectedBefore = false, expectedAfter = true)
                showAgent()
                control(goal, { it.isEditable && it.isEnabled })
                await("Own active screen unavailable to strict production launch observer") {
                    topResumed(pkg) && stableOwner() && ownLaunchObservation()
                }
                // Preference changes alone must not send, resume or dispatch.
                inst.runOnMainSync {
                    assertTrue(settings.fastRouterEnabled && vm.uiState.fastRouterEnabled)
                    assertEquals(initial, vm.uiState.traceItems.toList())
                    assertEquals(initialPhase, vm.uiState.currentPhase)
                    assertEquals(goal, vm.chatState.composerText)
                    assertFalse(vm.uiState.isRunning)
                    assertNull(vm.activeEngine)
                    noModelWork()
                }
                assertNull(TaskStateStore.load(ctx))
                // Let queued preference callbacks settle before the one explicit Send.
                SystemClock.sleep(1_000)
                inst.runOnMainSync {
                    assertFalse(vm.uiState.isRunning)
                    assertEquals(initial, vm.uiState.traceItems.toList())
                    assertEquals(goal, vm.chatState.composerText)
                    noModelWork()
                }
                assertNull(TaskStateStore.load(ctx))
                assertTrue(topResumed(pkg) && stableOwner() && ownLaunchObservation())
                mark("enabled_switch_readback_no_auto_execution_own_foreground")
                tap(control("Send", { it.isClickable && it.isEnabled }))
                await("Exact Android Settings app not independently foreground") {
                    topResumed("com.android.settings") &&
                        ui.rootInActiveWindow?.packageName?.toString() == "com.android.settings"
                }
                await("Actual Agent route did not terminate") {
                    var done = false
                    inst.runOnMainSync { done = !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork() }
                    done
                }
                inst.runOnMainSync {
                    val traces = vm.uiState.traceItems.toList()
                    assertTrue(traces.filterIsInstance<TraceItem.Error>().isEmpty())
                    assertTrue(traces.filterIsInstance<TraceItem.Confirmation>().isEmpty())
                    val observation = traces.filterIsInstance<TraceItem.Observation>().single()
                    assertEquals(pkg, observation.packageName)
                    val action = traces.filterIsInstance<TraceItem.ActionResult>().single()
                    assertTrue(action.success)
                    val reason = traces.filterIsInstance<TraceItem.Reasoning>().single()
                    assertEquals("open_android_app", reason.actionWire)
                    assertEquals("com.android.settings", reason.target)
                    val summary = traces.filterIsInstance<TraceItem.Summary>().single()
                    assertEquals(AgentCompletionSource.APP_VISIBLE, summary.source)
                    assertEquals(1, summary.stepsTaken)
                    assertEquals(1, traces.filterIsInstance<TraceItem.UserGoal>().count { it.text == goal })
                    assertTrue(vm.chatState.composerText.isEmpty())
                    noModelWork()
                }
                assertNull(TaskStateStore.load(ctx))
                assertOffline()
                assertTrue(topResumed("com.android.settings"))
                mark("explicit_real_send_one_settings_launch_verified_no_model")
                // Return only to our own fixture; do not interact with Settings contents.
                shell("am start -W --activity-reorder-to-front -n $pkg/com.silentexec.android.ui.MainActivity")
                await("Fixture host did not return to foreground") { topResumed(pkg) && stableOwner() }
                mark("host_returned_checkpoint_retired_offline")
                inst.runOnMainSync { launched.finish() }
                activity = null
            }
        } finally {
            if (modifiedService) {
                if (originalServices in listOf("", "null")) shell("settings delete secure enabled_accessibility_services")
                else shell("settings put secure enabled_accessibility_services $originalServices")
                if (originalEnabled in listOf("0", "1")) shell("settings put secure accessibility_enabled $originalEnabled")
                else shell("settings delete secure accessibility_enabled")
            }
            ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = originalSource
            settings.activeModelFile = originalModel
            settings.executionMode = originalMode
            settings.fastRouterEnabled = originalFast
            settings.onboardingReadinessShown = originalReadiness
            assertTrue(shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
            assertOffline()
        }
    }
}
