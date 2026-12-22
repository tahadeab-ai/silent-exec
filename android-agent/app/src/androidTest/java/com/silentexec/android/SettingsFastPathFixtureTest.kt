package com.silentexec.android

import android.app.UiAutomation
import android.content.Intent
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
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val model = "ci-missing-fastpath-" + java.util.UUID.randomUUID() + ".gguf"
        val file = OnDeviceLlamaEngine.resolveCanonicalModelFile(context, model)
        assertFalse(file.exists())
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
            automation.executeShellCommand("am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity")
                .let { descriptor -> android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() } }
            await("SilentExec not foreground") { foreground() == context.packageName }
            await("Active launch observer could not verify host") {
                SilentExecAccessibilityService.get()?.observeFastLaunchForeground()?.packageName == context.packageName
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
            await("Accessibility service not connected") { SilentExecAccessibilityService.get() != null }
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
            backToHost()

            fun runGoal(goal: String, arabic: Boolean, mode: ExecutionMode, expected: AgentCompletionSource) {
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
                    assertTrue("Agent error: ${errors.map { it.message }}", errors.isEmpty())
                    val summary = traces.filterIsInstance<TraceItem.Summary>().single()
                    assertEquals(expected, summary.source)
                    assertEquals(1, summary.stepsTaken)
                    val actions = traces.filterIsInstance<TraceItem.ActionResult>()
                    assertEquals(1, actions.size)
                    assertTrue(actions.single().success)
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
            backToHost()

            runGoal("افتح الإعدادات", true, ExecutionMode.INTERACTIVE, AgentCompletionSource.APP_VISIBLE)
            await("Arabic Settings foreground not verified by independent UI automation") { foreground() == "com.android.settings" }
            mark("arabic_settings_visible_no_model")
            backToHost()
        } finally {
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = originalSource
            settings.activeModelFile = originalModel
            settings.executionMode = originalMode
            settings.fastRouterEnabled = originalFast
        }
    }
}
