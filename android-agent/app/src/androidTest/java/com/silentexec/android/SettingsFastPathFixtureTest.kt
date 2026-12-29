package com.silentexec.android

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.*
import org.junit.Test

/** Real MainActivity + accessibility + Android Settings, only on the opt-in disposable CI emulator. */
class SettingsFastPathFixtureTest {
    @Test fun bilingualSettingsLaunchWithoutModelAndPreview() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("settingsFastPathFixture"))
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val model = "ci-missing-fastpath-" + java.util.UUID.randomUUID() + ".gguf"
        val file = OnDeviceLlamaEngine.resolveCanonicalModelFile(context, model)
        assertFalse(file.exists())
        val serviceComponent = ComponentName(context, SilentExecAccessibilityService::class.java)
        val a11y = requireNotNull(context.getSystemService(AccessibilityManager::class.java))
        fun shell(command: String): String = automation.executeShellCommand(command).let { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        assertTrue("Expected disposable emulator service state", originalServices in listOf("", "null"))
        // UiAutomation itself can set ACCESSIBILITY_ENABLED to 1 even when
        // no persistent accessibility service is enabled. Require the empty
        // service list above, not a false global accessibility flag.
        assertTrue("Unexpected accessibility flag", originalEnabled in listOf("", "null", "0", "1"))
        var serviceModified = false
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel

        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("settings_fast_path", value) })
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun foreground(): String = automation.rootInActiveWindow?.packageName?.toString().orEmpty()
        fun backToHost() {
            shell("am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity")
            await("SilentExec not foreground") { foreground() == context.packageName }
            await("Active launch observer could not verify host") {
                var packageName: String? = null
                inst.runOnMainSync {
                    packageName = SilentExecAccessibilityService.get()?.observeFastLaunchForeground()?.packageName
                }
                packageName == context.packageName
            }
        }
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = model
            settings.fastRouterEnabled = true
            settings.executionMode = ExecutionMode.INTERACTIVE
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            // am instrument restarts the target process. Enabling the service before that
            // restart races Android's service binding and can leave it disconnected.
            // Enable only now, after UiAutomation requested DONT_SUPPRESS and the app launched.
            fun isOurService(info: AccessibilityServiceInfo): Boolean {
                val service = info.resolveInfo?.serviceInfo ?: return false
                return ComponentName(service.packageName, service.name) == serviceComponent
            }
            assertTrue("Fixture service is not installed", a11y.installedAccessibilityServiceList.any(::isOurService))
            serviceModified = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            assertEquals(serviceComponent.flattenToString(), shell("settings get secure enabled_accessibility_services"))
            assertEquals("1", shell("settings get secure accessibility_enabled"))
            await("AccessibilityManager did not enable fixture service") {
                a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any(::isOurService)
            }
            mark("service_enabled_after_instrumentation_start")
            await("Accessibility service not connected in target process", 30_000) {
                var connected = false
                inst.runOnMainSync { connected = SilentExecAccessibilityService.get() != null }
                connected
            }
            mark("service_bound_in_target_process")
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
            backToHost()

            fun runGoal(goal: String, arabic: Boolean, mode: ExecutionMode, expected: AgentCompletionSource?) {
                inst.runOnMainSync {
                    settings.executionMode = mode
                    vm.uiState.isArabic = arabic
                    vm.uiState.traceItems.clear()
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                    CrashDiagnosticStore.clearEvents()
                    assertTrue(launched.tryStartFloatingAgentGoal(goal))
                }
                await("Agent failed to terminate") {
                    var done = false
                    inst.runOnMainSync {
                        done = !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork()
                    }
                    done
                }
                inst.runOnMainSync {
                    val traces = vm.uiState.traceItems.toList()
                    val errors = traces.filterIsInstance<TraceItem.Error>()
                    val summaries = traces.filterIsInstance<TraceItem.Summary>()
                    val actions = traces.filterIsInstance<TraceItem.ActionResult>()
                    assertEquals(1, actions.size)
                    if (expected == null) {
                        assertTrue("Missing application must fail", errors.isNotEmpty())
                        assertTrue("Missing exact package", errors.any { it.message.contains("not found", ignoreCase = true) })
                        assertTrue(summaries.isEmpty())
                        assertFalse(actions.single().success)
                    } else {
                        assertTrue("Agent error: ${errors.map { it.message }}", errors.isEmpty())
                        val summary = summaries.single()
                        assertEquals(expected, summary.source)
                        assertEquals(1, summary.stepsTaken)
                        assertTrue(actions.single().success)
                    }
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                    val forbidden = setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "AGENT_STEP", "LLAMA_INFER", "AGENT_OUTPUT")
                    assertTrue(CrashDiagnosticStore.getEvents().none { it.category in forbidden })
                    assertFalse(file.exists())
                }
            }

            runGoal("Open Settings", false, ExecutionMode.DRY_RUN, AgentCompletionSource.LAUNCH_PREVIEW)
            assertEquals(context.packageName, foreground())
            mark("preview_no_launch_no_model")

            runGoal("Open Settings", false, ExecutionMode.INTERACTIVE, AgentCompletionSource.APP_VISIBLE)
            await("English Settings foreground not verified by independent UI automation") { foreground() == "com.android.settings" }
            mark("english_settings_visible_no_model")
            if (InstrumentationRegistry.getArguments().getString("genericAdmissionDiagnosticsFixture") == "true") {
                // A benign, already-open system Settings screen on the disposable emulator.
                // Observe only. Never click or write Settings, and never log its labels or nodes.
                val svc = checkNotNull(SilentExecAccessibilityService.get())
                val pkg = "com.android.settings"
                data class Pin(val window: Int, val orientation: Int)
                fun pin(): Pin? {
                    var result: Pin? = null
                    inst.runOnMainSync {
                        val root = svc.rootInActiveWindow ?: return@runOnMainSync
                        val active = svc.windows.filter {
                            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
                        }.singleOrNull() ?: return@runOnMainSync
                        val activeRoot = active.root ?: return@runOnMainSync
                        val independent = automation.rootInActiveWindow ?: return@runOnMainSync
                        if (root.packageName?.toString() != pkg || activeRoot.packageName?.toString() != pkg ||
                            independent.packageName?.toString() != pkg ||
                            root.windowId != active.id || activeRoot.windowId != active.id ||
                            independent.windowId != active.id) return@runOnMainSync
                        result = Pin(active.id, svc.resources.configuration.orientation)
                    }
                    return result
                }
                await("Active independent Settings identity unavailable") { pin() != null }
                val pinned = checkNotNull(pin())
                val previous = CrashDiagnosticStore.getEvents().lastOrNull()
                var traceBefore = emptyList<TraceItem>()
                inst.runOnMainSync { traceBefore = vm.uiState.traceItems.toList() }
                fun verify(window: com.silentexec.android.exec.IndexedPlanningWindow?) {
                    check(window != null && window.packageName == pkg && window.windowId == pinned.window &&
                        window.orientation == pinned.orientation && window.elements.isNotEmpty())
                    check(pin() == pinned)
                }
                verify(svc.extractCompressedPlanningWindow())
                verify(svc.extractCompressedPlanningWindowForAdmission(
                    com.silentexec.android.exec.AgentAdmissionDiagnostics.GenericPlanningPhase.INITIAL))
                val poll = svc.awaitNonSelfWindowWithNodesForAdmission(context.packageName, 2000L, 200L)
                check(poll.first == pkg && poll.second.isNotEmpty() && pin() == pinned)
                verify(svc.extractCompressedPlanningWindowForAdmission(
                    com.silentexec.android.exec.AgentAdmissionDiagnostics.GenericPlanningPhase.AFTER_POLL))
                val events = CrashDiagnosticStore.getEvents()
                val offset = if (previous == null) 0 else {
                    val index = events.indexOfFirst { it === previous }
                    check(index >= 0)
                    index + 1
                }
                // Successful planning adds no rejection detail; the explicit poll
                // alone publishes the closed-token outcome, without screen text or identity.
                check(events.drop(offset).filter { it.category == "AGENT_OBSERVATION" }.map { it.message } ==
                    listOf("observer=GENERIC phase=POLL poll=READY returned_identity=true returned_elements=true"))
                inst.runOnMainSync {
                    check(vm.uiState.traceItems.toList() == traceBefore)
                    assertFalse(vm.uiState.isRunning)
                    assertFalse(vm.agentModelWork.hasOutstandingWork())
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                }
                mark("generic_settings_ready_observation_redacted_no_dispatch")
            }
            backToHost()

            runGoal("افتح الإعدادات", true, ExecutionMode.INTERACTIVE, AgentCompletionSource.APP_VISIBLE)
            await("Arabic Settings foreground not verified by independent UI automation") { foreground() == "com.android.settings" }
            mark("arabic_settings_visible_no_model")
            backToHost()

            // No real WhatsApp is installed or contacted. Only the absence
            // contract is verified against a disposable offline emulator.
            assertFalse(shell("pm path com.whatsapp").contains("package:"))
            runGoal("Open WhatsApp", false, ExecutionMode.DRY_RUN, AgentCompletionSource.LAUNCH_PREVIEW)
            assertEquals(context.packageName, foreground())
            mark("whatsapp_preview_no_launch_no_model")
            runGoal("Open WhatsApp", false, ExecutionMode.INTERACTIVE, null)
            assertEquals(context.packageName, foreground())
            mark("english_missing_whatsapp_no_model")
            runGoal("افتح واتساب", true, ExecutionMode.INTERACTIVE, null)
            assertEquals(context.packageName, foreground())
            mark("arabic_missing_whatsapp_no_model")
            // The hosted Google APIs image may include YouTube. The CI
            // runner disables that stock app on the disposable emulator.
            // Refuse to dispatch if the package is actually launchable.
            val youtubePresent = shell("pm path com.google.android.youtube").contains("package:")
            val youtubeDisabled = shell("pm list packages -d").lineSequence()
                .any { it.trim() == "package:com.google.android.youtube" }
            assertTrue("YouTube must be absent or disabled in the offline fixture", !youtubePresent || youtubeDisabled)
            runGoal("Open YouTube", false, ExecutionMode.DRY_RUN, AgentCompletionSource.LAUNCH_PREVIEW)
            assertEquals(context.packageName, foreground())
            mark("youtube_preview_no_launch_no_model")
            runGoal("Open YouTube", false, ExecutionMode.INTERACTIVE, null)
            assertEquals(context.packageName, foreground())
            mark("english_unavailable_youtube_no_model")
            runGoal("افتح اليوتيوب", true, ExecutionMode.INTERACTIVE, null)
            assertEquals(context.packageName, foreground())
            mark("arabic_unavailable_youtube_no_model")
        } finally {
            if (serviceModified) {
                shell("settings delete secure enabled_accessibility_services")
                if (originalEnabled in listOf("0", "1")) shell("settings put secure accessibility_enabled $originalEnabled")
                else shell("settings delete secure accessibility_enabled")
            }
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = originalSource
            settings.activeModelFile = originalModel
            settings.executionMode = originalMode
            settings.fastRouterEnabled = originalFast
        }
    }
}
