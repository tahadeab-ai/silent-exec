package com.silentexec.android

import android.app.UiAutomation
import android.content.Intent
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Disposable offline emulator, no model bytes, no external application actions. */
class AgentScreenControlAdmissionFixtureTest {
    @Test fun actualSendDeniesGenericAgentWithoutScreenControlButNotChatOrPreview() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("screenControlAdmissionFixture"))
        val locale = args.getString("fixtureLocale")
        assertTrue("Use one fresh emulator invocation per locale", locale in listOf("en", "ar"))
        val arabic = locale == "ar"
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(cmd: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(cmd)).bufferedReader().use { it.readText().trim() }
        fun assertOfflineAndUnconnected() {
            assertTrue("No persistent accessibility services may be enabled",
                shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
            assertEquals("1", shell("settings get global airplane_mode_on"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue("Wi-Fi must be disabled at service level",
                Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            assertTrue("No active default network allowed",
                Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$")
                    .containsMatchIn(shell("dumpsys connectivity")))
            assertNull(SilentExecAccessibilityService.get())
        }
        fun mark(stage: String) {
            inst.sendStatus(2, Bundle().apply { putString("screen_control_admission", "$locale:$stage") })
        }
        fun await(message: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error(message)
        }
        fun mainCondition(predicate: () -> Boolean): Boolean {
            var result = false
            inst.runOnMainSync { result = predicate() }
            return result
        }
        val send = if (arabic) "إرسال" else "Send"
        fun findSend(): Rect {
            var result: Rect? = null
            await("The real localized Send action is not visible/enabled") {
                val root = ui.rootInActiveWindow ?: return@await false
                val nodes = ArrayDeque<AccessibilityNodeInfo>()
                nodes.add(root)
                while (nodes.isNotEmpty()) {
                    val node = nodes.removeFirst()
                    if (node.packageName?.toString() == context.packageName &&
                        node.contentDescription?.toString() == send &&
                        node.isVisibleToUser && node.isClickable && node.isEnabled) {
                        val bounds = Rect().also(node::getBoundsInScreen)
                        if (!bounds.isEmpty) { result = bounds; return@await true }
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::add)
                }
                false
            }
            return checkNotNull(result)
        }
        fun tap(bounds: Rect) {
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try { assertTrue(ui.injectInputEvent(event, false)) } finally { event.recycle() }
            }
        }

        assertOfflineAndUnconnected()
        val settings = AppSettings(context)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldMode = settings.executionMode
        val oldFast = settings.fastRouterEnabled
        val model = "ci-screen-control-missing-" + java.util.UUID.randomUUID() + ".gguf"
        assertFalse(OnDeviceLlamaEngine.resolveCanonicalModelFile(context, model).exists())
        val phasePrefs = context.getSharedPreferences("agent_phase_diagnostic", Context.MODE_PRIVATE)
        val phaseChanges = AtomicInteger(0)
        val phaseListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> phaseChanges.incrementAndGet() }
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.fastRouterEnabled = true
            settings.activeModelFile = model
            withFixtureLocale(inst, checkNotNull(locale)) {
                val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    val agentDraft = if (arabic) "افحص تفاصيل الشاشة التجريبية" else "Inspect the visible synthetic fixture details"
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.activeTab = AgentTab.AGENT
                        vm.chatState.isAgentMode = true
                        assertEquals(arabic, vm.uiState.isArabic)
                    }
                    await("Fresh history did not hydrate") { mainCondition { vm.chatState.historyLoaded } }
                    var originalCount = 0
                    var originalTraces = 0
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.accessibilityEnabled)
                        assertFalse(vm.llamaEngine.isLoaded())
                        assertFalse(vm.liteRtLmRuntime.isLoaded())
                        assertNull(TaskStateStore.load(context))
                        assertTrue("A fresh phase journal is required", phasePrefs.all.isEmpty())
                        assertFalse(vm.agentModelWork.hasOutstandingWork())
                        originalCount = vm.chatState.messages.size
                        originalTraces = vm.uiState.traceItems.size
                        vm.chatState.composerText = agentDraft
                        CrashDiagnosticStore.clearEvents()
                        phasePrefs.registerOnSharedPreferenceChangeListener(phaseListener)
                    }
                    val bounds = findSend()
                    val message = if (arabic) "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات"
                        else "Screen control is not connected. Enable SilentExec in Manage permissions"
                    // Require an actual notification accessibility event from this click.
                    // If an emulator suppresses text Toast events, the fixture fails, not a guessed pass.
                    val reported = ui.executeAndWaitForEvent({ tap(bounds) }, { event ->
                        event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.packageName?.toString() in listOf(context.packageName, "com.android.systemui") &&
                            event.text.joinToString(" ").contains(message)
                    }, 8_000)
                    reported.recycle()
                    SystemClock.sleep(600)
                    inst.waitForIdleSync()
                    inst.runOnMainSync {
                        assertEquals(agentDraft, vm.chatState.composerText)
                        assertEquals(originalCount, vm.chatState.messages.size)
                        assertEquals(originalTraces, vm.uiState.traceItems.size)
                        assertEquals(0, phaseChanges.get())
                        assertFalse(vm.uiState.isRunning)
                        assertFalse(vm.agentModelWork.hasOutstandingWork())
                        assertFalse(vm.llamaEngine.isLoaded())
                        assertFalse(vm.liteRtLmRuntime.isLoaded())
                        assertNull(TaskStateStore.load(context))
                        assertTrue(CrashDiagnosticStore.getEvents().none {
                            it.category.startsWith("AGENT_") || it.category.startsWith("MODEL_LOAD")
                        })
                        phasePrefs.unregisterOnSharedPreferenceChangeListener(phaseListener)
                    }
                    assertOfflineAndUnconnected()
                    mark("generic_denied_localized_draft_unchanged_no_runtime")
                    // No model is staged; reaching the ordinary missing-model outcome proves
                    // the permission gate did not intercept Chat or generic DRY_RUN.
                    val chatDraft = if (arabic) "سؤال تجريبي محلي" else "Synthetic local chat fixture"
                    inst.runOnMainSync {
                        vm.uiState.activeTab = AgentTab.CHAT
                        vm.chatState.isAgentMode = false
                        vm.chatState.composerText = chatDraft
                    }
                    tap(findSend())
                    await("Chat did not reach ordinary missing-model outcome") {
                        mainCondition {
                            vm.chatState.messages.size >= originalCount + 2 &&
                                !vm.chatState.isStreaming && !vm.chatState.isModelLoading &&
                                !vm.chatModelWork.hasOutstandingWork()
                        }
                    }
                    inst.runOnMainSync {
                        val turns = vm.chatState.messages.drop(originalCount)
                        assertEquals(listOf(ChatRole.USER, ChatRole.SYSTEM_ERROR), turns.map { it.role })
                        assertEquals(chatDraft, turns.first().content)
                        val chatError = if (arabic) "تعذّر تجهيز النموذج المحلي." else "The local model could not be prepared."
                        assertTrue(turns.last().content.contains(chatError))
                        assertFalse(vm.uiState.accessibilityEnabled)
                    }
                    assertOfflineAndUnconnected()
                    mark("chat_reaches_missing_model_without_screen_control")
                    inst.runOnMainSync {
                        settings.executionMode = ExecutionMode.DRY_RUN
                        vm.uiState.executionMode = ExecutionMode.DRY_RUN
                        vm.uiState.activeTab = AgentTab.AGENT
                        vm.chatState.isAgentMode = true
                        vm.chatState.composerText = agentDraft
                    }
                    tap(findSend())
                    val previewError = if (arabic) "تعذّر تحميل النموذج المحلي" else "The local model could not be loaded."
                    await("DRY_RUN did not reach ordinary model preparation outcome") {
                        mainCondition {
                            !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork() &&
                                vm.uiState.traceItems.filterIsInstance<TraceItem.Error>().any { it.message.contains(previewError) }
                        }
                    }
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.accessibilityEnabled)
                        assertFalse(vm.llamaEngine.isLoaded())
                        assertFalse(vm.liteRtLmRuntime.isLoaded())
                        assertNull(TaskStateStore.load(context))
                        assertTrue(vm.uiState.traceItems.any { it is TraceItem.UserGoal && it.text == agentDraft })
                    }
                    assertOfflineAndUnconnected()
                    mark("dry_run_reaches_missing_model_without_screen_control")
                } finally {
                    inst.runOnMainSync {
                        phasePrefs.unregisterOnSharedPreferenceChangeListener(phaseListener)
                        activity.finish()
                    }
                }
            }
        } finally {
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.executionMode = oldMode
            settings.fastRouterEnabled = oldFast
        }
    }
}
