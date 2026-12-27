package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AgentPhaseJournal
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.*
import org.junit.Test

/** Actual pre-composer-clear admission for disconnected real routes. No external app is launched. */
class AllRealRoutesPermissionFixtureTest {
    @Test fun disconnectedRealRoutesPreserveDraftWithoutModelOrHandoff() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("allRealRoutesPermissionFixture"))
        val language = checkNotNull(InstrumentationRegistry.getArguments().getString("fixtureLanguage"))
        val mode = ExecutionMode.valueOf(checkNotNull(InstrumentationRegistry.getArguments().getString("fixtureMode")))
        check(language in listOf("en", "ar") && mode in listOf(ExecutionMode.INTERACTIVE, ExecutionMode.SILENT))
        val ctx = inst.targetContext
        val pkg = ctx.packageName
        assertEquals("com.silentexec.android.debug", pkg)
        assertEquals("com.silentexec.android.debug.test", inst.context.packageName)
        assertEquals(pkg, Application.getProcessName())
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val settings = AppSettings(ctx)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val originalReadiness = settings.onboardingReadinessShown
        val model = "ci-missing-real-route-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, model)
        assertFalse(modelFile.exists())
        val launch = if (language == "en") "open phone settings" else "افتح إعدادات الهاتف"
        val whatsapp = if (language == "en") "open WhatsApp and search for Fixture" else "افتح واتس اب و ابحث عن أحمد"
        // Use the exact known English compound grammar in both UI locales;
        // Arabic UI still must show the Arabic permission guidance.
        val youtube = "open YouTube and search for llms and open First video"
        val generalNotice = if (language == "en")
            "Screen control is not connected. Enable SilentExec in Manage permissions, then retry manually. Chat and simulation do not need this permission."
        else "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات ثم أعد المحاولة يدوياً. للمحادثة أو المحاكاة لا تحتاج إلى هذه الصلاحية."
        val launchNotice = if (language == "en")
            "Screen control is not connected. Enable SilentExec in Manage permissions and send this draft manually."
        else "التحكم بالشاشة غير متصل. فعّل خدمة SilentExec من إدارة الأذونات وأرسل المسودة يدويًا."
        lateinit var vm: SilentExecSessionViewModel
        var activity: MainActivity? = null
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("all_real_routes_permission_fixture", value) })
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
        fun control(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            var result: AccessibilityNodeInfo? = null
            await("Fixture exact visible control unavailable: $label") {
                result = named(label, predicate)
                result != null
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
        fun assertDisconnected() {
            assertTrue(shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
            assertNull(SilentExecAccessibilityService.get())
        }
        try {
            assertOffline()
            assertDisconnected()
            assertNull(TaskStateStore.load(ctx))
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            withFixtureLocale(inst, language) {
                settings.onboardingReadinessShown = true
                settings.inferenceSource = InferenceSource.OFFLINE
                settings.activeModelFile = model
                settings.fastRouterEnabled = true
                settings.executionMode = mode
                val launched = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                activity = launched
                awaitUiFixtureOwner(inst, launched)
                inst.runOnMainSync {
                    vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                    vm.uiState.showPermissionsHub = false
                    vm.uiState.activeTab = AgentTab.AGENT
                    vm.chatState.isAgentMode = true
                    assertEquals(language, launched.resources.configuration.locales[0].language)
                    assertTrue(vm.uiState.fastRouterEnabled)
                    assertEquals(mode, vm.uiState.executionMode)
                    assertEquals(mode, settings.executionMode)
                }
                await("Chat history fixture not ready") {
                    var ready = false
                    inst.runOnMainSync { ready = vm.chatState.historyLoaded && !vm.chatState.historyInteractionBlocked && !vm.chatState.requiresComposerModeReview }
                    ready
                }
                val cases = mutableListOf(Triple("launch", launch,
                    if (mode == ExecutionMode.INTERACTIVE) launchNotice else generalNotice),
                    Triple("whatsapp", whatsapp, generalNotice))
                if (mode == ExecutionMode.INTERACTIVE) cases.add(Triple("youtube_compound", youtube, generalNotice))
                for ((label, goal, notice) in cases) {
                    assertOffline()
                    assertDisconnected()
                    await("Fixture host window not active") { topResumed(pkg) && stableOwner() }
                    val initial = mutableListOf<TraceItem>()
                    var initialPhase: com.silentexec.android.core.AgentPhase? = null
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.isRunning)
                        assertTrue(vm.uiState.traceItems.isEmpty())
                        vm.chatState.composerText = goal
                        initial.addAll(vm.uiState.traceItems)
                        initialPhase = vm.uiState.currentPhase
                        CrashDiagnosticStore.clearEvents()
                        noModelWork()
                    }
                    control(goal, { it.isEditable && it.isEnabled })
                    val send = control(if (language == "en") "Send" else "إرسال", { it.isClickable && it.isEnabled })
                    val toast = ui.executeAndWaitForEvent(
                        { tap(send, sync = false) },
                        { event -> event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.text.any { it.toString() == notice } }, 5_000)
                    toast.recycle()
                    control(goal, { it.isEditable && it.isEnabled })
                    SystemClock.sleep(300)
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.isRunning)
                        assertNull(vm.activeEngine)
                        assertEquals(initial, vm.uiState.traceItems.toList())
                        assertEquals(initialPhase, vm.uiState.currentPhase)
                        assertEquals(goal, vm.chatState.composerText)
                        assertEquals(mode, settings.executionMode)
                        assertTrue(settings.fastRouterEnabled)
                        noModelWork()
                    }
                    assertNull(TaskStateStore.load(ctx))
                    assertNull(AgentPhaseJournal.describe(ctx, null))
                    val route = when (label) {
                        "launch" -> if (mode == ExecutionMode.INTERACTIVE) "UNAVAILABLE" else "EXACT_LAUNCH"
                        "whatsapp" -> "DETERMINISTIC_SEARCH"
                        else -> "ONE_SHOT_SEARCH"
                    }
                    val metadata = CrashDiagnosticStore.getEvents().filter { it.category == "AGENT_ADMISSION" }.map { it.message }
                    assertEquals(listOf("route=$route resumed=false source=OFFLINE mode=${mode.name} fast_path=true service_connected=false",
                        "denial=SERVICE_DISCONNECTED"), metadata)
                    assertDisconnected()
                    assertTrue(topResumed(pkg) && stableOwner())
                    mark(label + "_draft_retained_no_task_no_model_no_handoff")
                }
                assertOffline()
                inst.runOnMainSync { launched.finish() }
                activity = null
            }
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            inst.runOnMainSync { activity?.finish() }
            settings.inferenceSource = originalSource
            settings.activeModelFile = originalModel
            settings.executionMode = originalMode
            settings.fastRouterEnabled = originalFast
            settings.onboardingReadinessShown = originalReadiness
            assertDisconnected()
            assertOffline()
        }
    }
}
