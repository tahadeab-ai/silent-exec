package com.silentexec.android

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.ThemeMode
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Passive compact-layout diagnostic, NOT an action/acceptance fixture.
 * Clean disposable debug app; no clicks, scrolls, key events, permission grants,
 * screen captures, model loading or external app launches. Geometry is the
 * Android accessibility-reported rectangle, not intrinsic Compose layout.
 */
class AgentCompactPassiveLayoutTest {
    private data class OwnWindow(val id: Int, val root: Rect, val nodes: List<AccessibilityNodeInfo>)

    @Test
    fun passiveCompactAgentLayout() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit isolated passive diagnostic only", args.getString("agentCompactPassiveDiagnostic") == "true")
        check(ctx.packageName == "com.silentexec.android.debug")
        check(Build.VERSION.SDK_INT == 34)
        val scale = checkNotNull(args.getString("expectFontScale")?.toFloatOrNull())
        check(scale == 1.0f || scale == 1.3f)
        val theme = checkNotNull(args.getString("workspaceTheme"))
        check(theme == "light" || theme == "dark")
        val themeMode = if (theme == "dark") ThemeMode.DARK else ThemeMode.LIGHT
        val settings = AppSettings(ctx)
        val savedSource = settings.inferenceSource
        val savedModel = settings.activeModelFile
        val savedMode = settings.executionMode
        val savedOnboarding = settings.onboardingReadinessShown
        val ui = inst.uiAutomation
        val savedFlags = ui.serviceInfo.flags
        try {
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            checkOffline(inst)
            check(TaskStateStore.load(ctx) == null) { "Passive fixture requires an empty checkpoint" }
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.activeModelFile = "compact-passive-fixture-missing.gguf"
            settings.onboardingReadinessShown = true
            for (language in listOf("en", "ar")) withFixtureLocale(inst, language) {
                val ar = language == "ar"
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                lateinit var vm: SilentExecSessionViewModel
                var prepared = false
                val draft = if (ar) "اقرأ عنوان شاشة الاختبار المحلية" else "Read the local fixture screen label"
                var modelLabel = ""
                try {
                    awaitUiFixtureOwner(inst, activity)
                    inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
                    val loadDeadline = SystemClock.uptimeMillis() + 12_000
                    var historyReady = false
                    while (SystemClock.uptimeMillis() < loadDeadline && !historyReady) {
                        inst.runOnMainSync { historyReady = vm.chatState.historyLoaded }
                        if (!historyReady) SystemClock.sleep(100)
                    }
                    check(historyReady)
                    inst.runOnMainSync {
                        check(ownsOnMain(activity, vm))
                        checkIdleOnMain(vm)
                        check(vm.chatState.messages.isEmpty() && vm.chatState.pendingAttachments.isEmpty())
                        check(vm.chatState.composerText.isBlank() && !vm.chatState.requiresComposerModeReview)
                        check(vm.uiState.resumableTask == null && vm.uiState.unreadableCheckpoint == null)
                        check(activity.resources.configuration.locales[0].language == language)
                        check(activity.resources.configuration.layoutDirection ==
                            (if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR))
                        check(kotlin.math.abs(activity.resources.configuration.fontScale - scale) < 0.015f)
                        check(kotlin.math.abs(activity.resources.displayMetrics.density - 1f) < 0.02f)
                        val size = activity.windowManager.currentWindowMetrics.bounds
                        check(size.width() == 480 && size.height() == 420) { "Passive diagnostic requires exact compact 480x420 logical-pixel window" }
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.showEngineSwitcherSheet = false
                        vm.uiState.themeMode = themeMode
                        vm.chatState.chooseComposerMode(true)
                        vm.uiState.activeTab = AgentTab.AGENT
                        check(vm.chatState.acceptComposerText(draft))
                        modelLabel = vm.uiState.activeProviderLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose model" }
                        prepared = true
                    }
                    // Wait for an actual complete active Agent window, not just
                    // state publication. A positive Agent title or selected
                    // navigation identity is required; no actions while waiting.
                    val deadline = SystemClock.uptimeMillis() + 15_000
                    var first: OwnWindow? = null
                    while (SystemClock.uptimeMillis() < deadline && first == null) {
                        checkState(inst, activity, vm, draft, modelLabel, themeMode, ar, scale)
                        val candidate = snapshot(inst, activity, vm)
                        if (candidate != null && identifiesAgent(candidate, ar)) first = candidate
                        if (first == null) SystemClock.sleep(120)
                    }
                    val pin = checkNotNull(first) { "No complete active Agent shell for passive diagnostic" }
                    for (sample in 1..3) {
                        if (sample != 1) SystemClock.sleep(120)
                        checkState(inst, activity, vm, draft, modelLabel, themeMode, ar, scale)
                        val window = if (sample == 1) pin else
                            checkNotNull(snapshot(inst, activity, vm)) { "Lost complete active own window during passive samples" }
                        check(window.id == pin.id && window.root == pin.root && identifiesAgent(window, ar)) {
                            "Active Agent window changed during passive samples"
                        }
                        val viewport = unique(window, { it.viewIdResourceName == "silentexec_agent_workspace_scroll" })
                        val vpRect = viewport?.let(::rect)
                        val data = JSONObject()
                        data.put("locale", language)
                        data.put("theme", theme)
                        data.put("font100", if (scale == 1.0f) 100 else 130)
                        data.put("sample", sample)
                        putRect(data, "root", window.root)
                        inst.runOnMainSync {
                            val size = activity.windowManager.currentWindowMetrics.bounds
                            data.put("window_width", size.width())
                            data.put("window_height", size.height())
                            data.put("config_width_dp", activity.resources.configuration.screenWidthDp)
                            data.put("config_height_dp", activity.resources.configuration.screenHeightDp)
                        }
                        putRect(data, "viewport", vpRect)
                        data.put("viewport_present", if (viewport == null) 0 else 1)
                        data.put("viewport_visible", if (viewport?.isVisibleToUser == true) 1 else 0)
                        val header = listOf(
                            unique(window, { exact(it, if (ar) "وكيل SilentExec" else "SilentExec Agent") }),
                            unique(window, { exact(it, if (ar) "سجل الجلسات" else "Session history") }, action = true),
                            unique(window, { exact(it, if (ar) "الإعدادات" else "Settings") }, action = true,
                                excludeTag = "silentexec_nav_settings")
                        )
                        putRect(data, "header", union(*header.toTypedArray()))
                        data.put("header_visible_nodes", header.count { it?.isVisibleToUser == true })
                        val composer = listOf(
                            unique(window, { it.isEditable && it.text?.toString() == draft }),
                            unique(window, { exact(it, if (ar) "إرسال" else "Send") }, action = true),
                            unique(window, { exact(it, if (ar) "التبديل إلى وضع المحادثة" else "Switch to Chat mode") }, action = true)
                        )
                        putRect(data, "composer", union(*composer.toTypedArray()))
                        data.put("composer_visible_nodes", composer.count { it?.isVisibleToUser == true })
                        val modeStatus = unique(window, { exact(it, activity.getString(R.string.agent_mode_interactive_status)) })
                        val permissionStatus = unique(window, { exact(it, if (ar) "التحكم بالشاشة غير مفعّل" else "Screen control is off") })
                        putRect(data, "status_mode", modeStatus?.takeIf { it.isVisibleToUser }?.let(::rect))
                        putRect(data, "status_permission", permissionStatus?.takeIf { it.isVisibleToUser }?.let(::rect))
                        val nav = listOf("chat", "agent", "models", "settings").map { id ->
                            unique(window, { it.viewIdResourceName == "silentexec_nav_$id" })
                        }
                        putRect(data, "nav", union(*nav.toTypedArray()))
                        data.put("nav_present", nav.count { it != null })
                        data.put("nav_visible_nodes", nav.count { it?.isVisibleToUser == true })
                        data.put("nav_agent_selected", if (nav[1]?.isSelected == true) 1 else 0)
                        // Do not log the model label, draft, node text or ids. If
                        // inaccessible/offscreen semantics are absent, -1 means
                        // unknown reported rect/visibility fraction, not zero area.
                        describeControl(data, "model", window, { exact(it, modelLabel) }, vpRect)
                        describeControl(data, "mode", window, { exact(it, if (ar) "تفاعلي" else "Interactive") }, vpRect)
                        describeControl(data, "language", window, { exact(it, if (ar) "العربية" else "English") }, vpRect)
                        checkState(inst, activity, vm, draft, modelLabel, themeMode, ar, scale)
                        inst.sendStatus(2, Bundle().apply { putString("agent_compact_layout", data.toString()) })
                    }
                } finally {
                    inst.runOnMainSync {
                        if (prepared) {
                            checkIdleOnMain(vm)
                            check(vm.chatState.acceptComposerText(""))
                            vm.chatState.chooseComposerMode(false)
                            vm.uiState.activeTab = AgentTab.CHAT
                        }
                        activity.finish()
                    }
                    inst.waitForIdleSync()
                    checkOffline(inst)
                    check(TaskStateStore.load(ctx) == null) { "Passive fixture requires an empty checkpoint" }
                }
            }
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = savedFlags }
            settings.inferenceSource = savedSource
            settings.activeModelFile = savedModel
            settings.executionMode = savedMode
            settings.onboardingReadinessShown = savedOnboarding
            checkOffline(inst)
        }
    }

    private fun checkOffline(inst: Instrumentation) {
        val ctx = inst.targetContext
        check(checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)).activeNetwork == null) { "Passive fixture network is not offline" }
        assertTrue(ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
        check(SilentExecAccessibilityService.get() == null) { "Passive fixture unexpectedly has live screen service" }
    }

    private fun ownsOnMain(activity: MainActivity, vm: SilentExecSessionViewModel): Boolean =
        !activity.isDestroyed && !activity.isFinishing && MainActivity.activeInstance === activity &&
            vm.hasRuntimeAdmission() &&
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(activity)

    private fun checkIdleOnMain(vm: SilentExecSessionViewModel) {
        check(!vm.uiState.isRunning && !vm.chatState.isStreaming && !vm.chatState.isModelLoading)
        check(vm.activeEngine == null && vm.activeAgentJob == null && !vm.agentModelWork.hasOutstandingWork())
        check(vm.uiState.traceItems.isEmpty())
    }

    private fun checkState(
        inst: Instrumentation,
        activity: MainActivity,
        vm: SilentExecSessionViewModel,
        draft: String,
        modelLabel: String,
        theme: ThemeMode,
        ar: Boolean,
        scale: Float
    ) {
        checkOffline(inst)
        check(TaskStateStore.load(inst.targetContext) == null) { "Passive checkpoint changed" }
        inst.runOnMainSync {
            check(ownsOnMain(activity, vm))
            checkIdleOnMain(vm)
            check(vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode &&
                !vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft)
            check(!vm.uiState.showPermissionsHub && !vm.uiState.showEngineSwitcherSheet)
            check(vm.uiState.inferenceSource == InferenceSource.OFFLINE && vm.uiState.executionMode == ExecutionMode.INTERACTIVE)
            check(vm.uiState.themeMode == theme && vm.uiState.isArabic == ar)
            check(vm.uiState.activeProviderLabel.ifBlank { if (ar) "اختر نموذجًا" else "Choose model" } == modelLabel) { "Passive model label changed during sample" }
            check(vm.uiState.resumableTask == null && vm.uiState.unreadableCheckpoint == null)
            check(kotlin.math.abs(activity.resources.configuration.fontScale - scale) < 0.015f)
            check(!vm.uiState.accessibilityEnabled)
        }
    }

    private fun snapshot(inst: Instrumentation, activity: MainActivity, vm: SilentExecSessionViewModel): OwnWindow? {
        var own = false
        inst.runOnMainSync { own = ownsOnMain(activity, vm) }
        if (!own) return null
        val pkg = inst.targetContext.packageName
        val ui = inst.uiAutomation
        val root = ui.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg) return null
        val id = root.windowId
        val info = ui.windows.singleOrNull {
            it.id == id && it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: return null
        if (info.root?.packageName?.toString() != pkg) return null
        val area = rect(root)
        if (area.isEmpty) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            check(nodes.size < 512) { "Passive complete active tree exceeds 512-node budget" }
            val node = queue.removeFirst()
            if (node.windowId != id || node.packageName?.toString() != pkg) return null
            nodes.add(node)
            val childCount = node.childCount
            check(childCount <= 512 - nodes.size - queue.size) { "Passive complete active tree exceeds 512-node budget" }
            for (child in 0 until childCount) queue.add(node.getChild(child) ?: return null)
        }
        val latest = ui.rootInActiveWindow ?: return null
        inst.runOnMainSync { own = ownsOnMain(activity, vm) }
        if (!own || latest.windowId != id || latest.packageName?.toString() != pkg || rect(latest) != area) return null
        return OwnWindow(id, area, nodes)
    }

    private fun identifiesAgent(window: OwnWindow, ar: Boolean): Boolean =
        window.nodes.any {
            it.isVisibleToUser && (exact(it, if (ar) "وكيل SilentExec" else "SilentExec Agent") ||
                (it.viewIdResourceName == "silentexec_nav_agent" && it.isSelected))
        }

    private fun exact(node: AccessibilityNodeInfo, label: String): Boolean =
        node.text?.toString() == label || node.contentDescription?.toString() == label

    private fun logicalAction(window: OwnWindow, node: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        generateSequence(node) { it.parent }.take(32).firstOrNull {
            it.windowId == window.id && it.packageName?.toString() == node.packageName?.toString() &&
                it.isClickable && it.actionList.any { a -> a.id == AccessibilityNodeInfo.ACTION_CLICK }
        }

    private fun unique(
        window: OwnWindow,
        match: (AccessibilityNodeInfo) -> Boolean,
        action: Boolean = false,
        excludeTag: String? = null
    ): AccessibilityNodeInfo? {
        val matches = window.nodes.filter { match(it) }.mapNotNull { if (action) logicalAction(window, it) else it }
            .filter { excludeTag == null || it.viewIdResourceName != excludeTag }
            .distinctBy { listOf(rect(it), it.viewIdResourceName, it.className?.toString()) }
        check(matches.size <= 1) { "Ambiguous passive exact geometry target" }
        return matches.singleOrNull()
    }

    private fun describeControl(
        out: JSONObject,
        name: String,
        window: OwnWindow,
        match: (AccessibilityNodeInfo) -> Boolean,
        viewport: Rect?
    ) {
        val labels = window.nodes.filter { match(it) }
        val actions = labels.mapNotNull { logicalAction(window, it) }
            .distinctBy { listOf(rect(it), it.viewIdResourceName, it.className?.toString()) }
        check(actions.size <= 1) { "Ambiguous passive exact actionable control" }
        val action = actions.singleOrNull()
        val label = if (action == null) unique(window, match) else null
        val node = action ?: label
        val reported = node?.let(::rect)
        val geometry = if (reported == null || reported.isEmpty || viewport == null || viewport.isEmpty) null
            else Rect(reported).also { if (!it.intersect(viewport) || !it.intersect(window.root)) it.setEmpty() }
        val reportedArea = reported?.takeUnless { it.isEmpty }?.let { it.width() * it.height() } ?: -1
        val intersectionArea = geometry?.let { it.width() * it.height() } ?: -1
        val fraction = if (reportedArea > 0 && intersectionArea >= 0) (1000 * intersectionArea / reportedArea) else -1
        out.put("${name}_present", if (node == null) 0 else 1)
        out.put("${name}_action", if (action == null) 0 else 1)
        out.put("${name}_enabled", if (node?.isEnabled == true) 1 else 0)
        out.put("${name}_visible", if (node?.isVisibleToUser == true) 1 else 0)
        out.put("${name}_reported_area", reportedArea)
        out.put("${name}_intersection_area", intersectionArea)
        out.put("${name}_geometry_permille", fraction)
        out.put("${name}_visible48", if (action != null && action.isEnabled && action.isVisibleToUser &&
            geometry != null && geometry.width() >= 48 && geometry.height() >= 48) 1 else 0)
        putRect(out, name, reported)
        putRect(out, "${name}_clip", geometry)
    }

    private fun rect(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)

    private fun putRect(out: JSONObject, key: String, r: Rect?) {
        out.put("${key}_l", r?.left ?: -1)
        out.put("${key}_t", r?.top ?: -1)
        out.put("${key}_r", r?.right ?: -1)
        out.put("${key}_b", r?.bottom ?: -1)
    }

    private fun union(vararg nodes: AccessibilityNodeInfo?): Rect? {
        val areas = nodes.mapNotNull { n -> n?.takeIf { it.isVisibleToUser }?.let(::rect)?.takeUnless { it.isEmpty } }
        if (areas.isEmpty()) return null
        return Rect(areas.first()).apply { areas.drop(1).forEach { union(it) } }
    }
}
