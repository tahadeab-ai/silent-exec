package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.database.Cursor
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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

/**
 * Test-only foreground precondition, shared by the two actual fixture suites.
 * Never accepts an arbitrary window or changes a protected/system screen.
 * A locale recreation may replace the initial Activity before any user input.
 */
internal fun awaitFocusedFixtureHostOwner(
    inst: android.app.Instrumentation,
    ui: UiAutomation,
    host: String,
    language: String,
    initial: MainActivity?,
    excluding: MainActivity? = null,
    recoverInitialOwner: Boolean = false
): MainActivity {
    assertEquals("com.silentexec.android.debug", host)
    assertEquals(host, inst.targetContext.packageName)
    val ctx = inst.targetContext
    val normalLauncher = "com.google.android.apps.nexuslauncher"
    val mainComponent = "$host/com.silentexec.android.ui.MainActivity"
    fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

    fun topApp(dump: String, pkg: String): Boolean = dump.lineSequence().any {
        (it.contains("topResumedActivity") || it.contains("mResumedActivity")) && it.contains("$pkg/")
    }

    fun exactActiveAppRoot(expected: String, strictLauncher: Boolean = false): Boolean {
        val root = ui.rootInActiveWindow ?: return false
        val windows = ui.windows
        if (windows.isEmpty()) return false
        if (strictLauncher && windows.any { it.isActive && it.type != AccessibilityWindowInfo.TYPE_APPLICATION })
            return false
        val window = windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull()
            ?: return false
        val windowRoot = window.root ?: return false
        return root.packageName?.toString() == expected && windowRoot.packageName?.toString() == expected &&
            root.windowId == window.id && windowRoot.windowId == window.id &&
            (!strictLauncher || (root.isVisibleToUser && windowRoot.isVisibleToUser &&
                root.childCount > 0 && windowRoot.childCount > 0))
    }

    fun ownActiveRoot(): Boolean = exactActiveAppRoot(host)

    data class Probe(
        val candidate: MainActivity?,
        val sameInitial: Boolean,
        val excluded: Boolean,
        val destroyed: Boolean,
        val finishing: Boolean,
        val resumed: Boolean,
        val focus: Boolean,
        val runtime: Boolean,
        val locale: Boolean,
        val readiness: Boolean,
        val otherSheet: Boolean,
        val running: Boolean,
        val history: Boolean
    ) {
        val ready: Boolean get() = candidate != null && !excluded && !destroyed && !finishing &&
            resumed && focus && runtime && locale && !readiness && !otherSheet
        // Never stringify candidate/activity, package or window contents.
        fun sanitized(): String =
            "candidate=${candidate != null} same_initial=$sameInitial excluded=$excluded destroyed=$destroyed " +
                "finishing=$finishing resumed=$resumed focus=$focus runtime=$runtime locale=$locale " +
                "readiness=$readiness other_sheet=$otherSheet running=$running history=$history"
        override fun toString() = sanitized()
    }

    var readinessDismissed = false
    var reassertedOwnHost = false
    fun probe(): Probe {
        var result: Probe? = null
        inst.runOnMainSync {
            val candidate = MainActivity.activeInstance
            val destroyed = candidate?.isDestroyed == true
            val finishing = candidate?.isFinishing == true
            val resumed = candidate != null &&
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(candidate)
            val vm = if (candidate != null && !destroyed && !finishing && resumed && candidate !== excluding)
                ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java] else null
            val admission = vm?.hasRuntimeAdmission() == true
            val expectedLocale = candidate?.resources?.configuration?.locales?.get(0)?.language == language
            val readiness = vm?.uiState?.showPermissionsHub == true
            if (recoverInitialOwner && !readinessDismissed && readiness && admission && expectedLocale) {
                // Same explicitly known own onboarding sheet as the prior
                // fixture's setup; never clear a system dialog or a task prompt.
                vm!!.uiState.showPermissionsHub = false
                readinessDismissed = true
            }
            result = Probe(candidate, candidate != null && candidate === initial, candidate != null && candidate === excluding,
                destroyed, finishing, resumed, candidate?.hasWindowFocus() == true, admission, expectedLocale,
                vm?.uiState?.showPermissionsHub == true,
                vm?.uiState?.showEngineSwitcherSheet == true || vm?.uiState?.activeTakeOverPrompt != null,
                vm?.uiState?.isRunning == true, vm?.chatState?.historyLoaded == true)
        }
        return checkNotNull(result)
    }

    data class ErrorFlags(val own: Boolean, val launcher: Boolean, val any: Boolean)
    fun anrFlags(windowDump: String): ErrorFlags {
        val focused = windowDump.lineSequence().filter { it.contains("mCurrentFocus") || it.contains("mFocusedApp") }.toList()
        val errors = focused.filter { it.contains("Application Not Responding:") || it.contains("Application Error:") }
        return ErrorFlags(errors.any { it.contains(host) }, errors.any { it.contains(normalLauncher) }, errors.isNotEmpty())
    }

    val started = SystemClock.uptimeMillis()
    val deadline = started + 20_000
    var last = probe()
    var lastReassertProbeAt = started
    while (SystemClock.uptimeMillis() < deadline) {
        last = probe()
        if (last.ready && topApp(shell("dumpsys activity activities"), host) && ownActiveRoot()) {
            // Recheck the exact resumed/focused owner after the independent
            // Android foreground read; never return a stale locale instance.
            val verified = probe()
            if (verified.ready && verified.candidate === last.candidate)
                return checkNotNull(verified.candidate)
        }
        if (recoverInitialOwner && !reassertedOwnHost && SystemClock.uptimeMillis() - started >= 3_000 &&
            SystemClock.uptimeMillis() - lastReassertProbeAt >= 1_000 &&
            (last.candidate == null || last.destroyed || last.finishing || !last.resumed)) {
            lastReassertProbeAt = SystemClock.uptimeMillis()
            val activities = shell("dumpsys activity activities")
            val errors = anrFlags(shell("dumpsys window windows"))
            val unlocked = ctx.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false
            val interactive = ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
            // A top-resumed launcher alone is not a proved active launcher
            // window. Require the independent exact active root/window too,
            // including a nonempty visible root and absence of active system
            // overlays; an empty/unknown window result cannot authorize relaunch.
            if (!topApp(activities, host) && topApp(activities, normalLauncher) &&
                !errors.any && unlocked && interactive &&
                exactActiveAppRoot(normalLauncher, strictLauncher = true) &&
                shell("dumpsys activity activities").let { current ->
                    !topApp(current, host) && topApp(current, normalLauncher)
                } && !anrFlags(shell("dumpsys window windows")).any &&
                ctx.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false &&
                ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
                exactActiveAppRoot(normalLauncher, strictLauncher = true)) {
                // One bounded reassertion of our own app after a normal
                // launcher focus transition, before any real fixture Send.
                reassertedOwnHost = true
                shell("am start -W --activity-reorder-to-front -n $mainComponent")
            }
        }
        SystemClock.sleep(100)
    }
    last = probe()
    val activities = shell("dumpsys activity activities")
    val errors = anrFlags(shell("dumpsys window windows"))
    val keyguardLocked = ctx.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked != false
    val interactive = ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
    val imeVisible = ui.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.isVisibleToUser == true }
    val otherWindowActive = ui.windows.any { it.isActive && it.type != AccessibilityWindowInfo.TYPE_APPLICATION }
    error("Actual resumed/focused MainActivity owner unavailable: ${last.sanitized()} " +
        "top_host=${topApp(activities, host)} root_host=${ownActiveRoot()} " +
        "launcher_top=${topApp(activities, normalLauncher)} launcher_root=${exactActiveAppRoot(normalLauncher, strictLauncher = true)} " +
        "own_anr=${errors.own} launcher_anr=${errors.launcher} any_anr=${errors.any} " +
        "ime_visible=$imeVisible non_app_active=$otherWindowActive locked=$keyguardLocked interactive=$interactive " +
        "readiness_dismissed=$readinessDismissed own_reasserted=$reassertedOwnHost")
}

/** Actual MainActivity review and separate test-APK launch, disposable offline emulator only. */
class ExplicitLocalLauncherActualFixtureTest {
    @Test fun exactFixturePackageReviewRequiresFreshOpenAndStartsExactlyOnce() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("explicitLocalLauncherFixture"))
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        assertEquals("com.silentexec.android.debug", host)
        assertEquals("com.silentexec.android.debug.test", fixture)
        assertEquals(host, Application.getProcessName())
        val component = ComponentName(fixture, "com.silentexec.android.ExplicitAppLaunchSyntheticActivity")
        val label = "Fixture Atlas"
        val goal = "open $fixture"
        val title = "Open this app?"
        val statement = "Only this app will be opened. No other actions will be attempted."
        val disconnectedNotice = "Screen control is not connected. Enable SilentExec in Manage permissions and send this draft manually."
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags
        val service = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val settings = AppSettings(ctx)
        val originalSource = settings.inferenceSource
        val originalMode = settings.executionMode
        val originalModel = settings.activeModelFile
        val originalFast = settings.fastRouterEnabled
        val originalReadiness = settings.onboardingReadinessShown
        val model = "ci-missing-explicit-launcher-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, model)
        assertFalse(modelFile.exists())
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        var modifiedService = false

        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("explicit_local_launcher_fixture", value) })
        fun await(message: String, timeout: Long = 15_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            error(message)
        }
        fun assertOffline() {
            assertNull(cm.activeNetwork)
            assertEquals("1", shell("settings get global airplane_mode_on"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            assertTrue(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
        }
        fun topResumed(expected: String): Boolean =
            shell("dumpsys activity activities").lineSequence().any { line ->
                (line.contains("topResumedActivity") || line.contains("mResumedActivity")) &&
                    line.contains("$expected/")
            }
        fun activeRoot(expected: String): AccessibilityNodeInfo? {
            val root = ui.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != expected) return null
            val window = ui.windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .singleOrNull() ?: return null
            val windowRoot = window.root ?: return null
            return root.takeIf {
                it.windowId == window.id && windowRoot.windowId == window.id &&
                    windowRoot.packageName?.toString() == expected
            }
        }
        fun nodes(expected: String): List<AccessibilityNodeInfo> {
            val root = activeRoot(expected) ?: return emptyList()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val visible = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            var visits = 0
            while (queue.isNotEmpty()) {
                check(++visits <= 512) { "Fixture own-window traversal exceeded bound" }
                val node = queue.removeFirst()
                if (node.packageName?.toString() != expected || node.windowId != root.windowId || node.isPassword)
                    return emptyList()
                if (node.isVisibleToUser) visible.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return visible
        }
        fun hasText(text: String, exact: Boolean = true): Boolean =
            nodes(host).any { node ->
                listOf(node.text?.toString().orEmpty(), node.contentDescription?.toString().orEmpty()).any {
                    if (exact) it == text else it.contains(text)
                }
            }
        fun exactButton(label: String): AccessibilityNodeInfo {
            var found: AccessibilityNodeInfo? = null
            await("Expected unique accessible fixture button") {
                val matches = nodes(host).filter {
                    it.text?.toString() == label || it.contentDescription?.toString() == label
                }.mapNotNull { named ->
                    generateSequence(named) { it.parent }.firstOrNull {
                        it.packageName?.toString() == host && it.windowId == named.windowId &&
                            it.isVisibleToUser && it.isEnabled && it.isClickable
                    }
                }.distinct()
                found = matches.singleOrNull()
                found != null
            }
            return checkNotNull(found)
        }
        fun tap(node: AccessibilityNodeInfo, sync: Boolean = true) {
            val root = checkNotNull(activeRoot(host)) { "Fixture host window unavailable before tap" }
            check(node.refresh() && node.isVisibleToUser && node.isClickable && node.isEnabled)
            check(node.windowId == root.windowId && node.packageName?.toString() == host)
            val bounds = Rect().also(node::getBoundsInScreen)
            check(!bounds.isEmpty)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try {
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    check(ui.injectInputEvent(event, sync))
                } finally { event.recycle() }
            }
        }
        fun editableDraft(): AccessibilityNodeInfo? =
            nodes(host).filter { it.isEditable && it.isEnabled && it.text?.toString() == goal }.singleOrNull()
        fun enterDraftThroughUi() {
            var editor: AccessibilityNodeInfo? = null
            await("Actual Agent composer is unavailable") {
                editor = nodes(host).filter { it.isEditable && it.isEnabled }.singleOrNull()
                editor != null
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, goal)
            }
            assertTrue("Actual editable composer rejected set-text",
                checkNotNull(editor).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            await("Actual draft not visible") { editableDraft() != null }
            // A real input method may appear after set-text. Dismiss it only
            // when independently observed; never use Back blindly on the app.
            SystemClock.sleep(300)
            if (ui.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.isVisibleToUser == true }) {
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            }
            await("Host composer did not return to active window") { topResumed(host) && editableDraft() != null }
            inst.runOnMainSync { assertEquals(goal, vm.chatState.composerText) }
        }
        fun counter(): Pair<Int, Int> {
            // Fixed test-only provider, queried as the actual target app UID.
            // The provider owns the same private prefs as the synthetic Activity;
            // starting its process for a read never starts that Activity.
            val fixtureUid = ctx.packageManager.getApplicationInfo(fixture, 0).uid
            assertTrue(fixtureUid != Process.myUid())
            assertEquals(Process.myUserHandle(), UserHandle.getUserHandleForUid(fixtureUid))
            val uri = Uri.parse("content://$fixture.explicit_launcher_fixture/counter")
            val read = checkNotNull(ctx.contentResolver.query(uri, null, null, null, null)) {
                "Exact synthetic counter provider unavailable"
            }
            read.use {
                assertEquals(listOf("initialized", "starts", "invalid", "owner_uid"), it.columnNames.toList())
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                for (index in 0..3) assertEquals(Cursor.FIELD_TYPE_INTEGER, it.getType(index))
                val initialized = it.getInt(0)
                val starts = it.getInt(1)
                val invalid = it.getInt(2)
                assertEquals(fixtureUid, it.getInt(3))
                assertFalse(it.moveToNext())
                assertTrue(initialized in 0..1 && starts >= 0 && invalid in 0..starts)
                if (initialized == 0) {
                    assertEquals(0, starts)
                    assertEquals(0, invalid)
                } else assertTrue(starts >= 1)
                return starts to invalid
            }
        }
        fun noModelWork() {
            assertFalse(vm.llamaEngine.isLoaded())
            assertFalse(vm.liteRtLmRuntime.isLoaded())
            assertFalse(vm.agentModelWork.hasOutstandingWork())
            assertFalse(modelFile.exists())
            val forbidden = setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "LLAMA_INFER", "AGENT_OUTPUT")
            assertTrue(CrashDiagnosticStore.getEvents().none { it.category in forbidden })
        }
        fun owner(excluding: MainActivity? = null, recoverInitial: Boolean = false): MainActivity =
            awaitFocusedFixtureHostOwner(inst, ui, host, "en", activity, excluding, recoverInitial)
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        try {
            assertOffline()
            assertTrue(originalServices in listOf("", "null"))
            assertTrue(originalEnabled in listOf("", "null", "0", "1"))
            assertNull(SilentExecAccessibilityService.get())
            assertNull(TaskStateStore.load(ctx))
            assertFalse(topResumed(fixture))
            assertEquals(0 to 0, counter())
            assertFalse(topResumed(fixture))
            mark("fixture_counter_provider_owner_zero_no_activity")
            val serviceInfo = ctx.packageManager.getServiceInfo(service, 0)
            assertEquals(host, serviceInfo.processName)
            assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", serviceInfo.permission)
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            // The test APK exposes one ordinary launcher component, scoped to
            // this package only. No broad app-list query and no fixture prelaunch.
            val launchers = ctx.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(fixture), 0)
            val launcher = checkNotNull(launchers.single().activityInfo)
            assertEquals(component, ComponentName(launcher.packageName, launcher.name))
            assertTrue(launcher.exported && launcher.enabled && launcher.permission.isNullOrBlank())
            assertEquals(label, launcher.loadLabel(ctx.packageManager).toString())
            mark("fixture_manifest_scope_no_prelaunch_offline")
            withFixtureLocale(inst, "en") {
                settings.onboardingReadinessShown = true
                settings.inferenceSource = InferenceSource.OFFLINE
                settings.activeModelFile = model
                settings.fastRouterEnabled = true
                settings.executionMode = ExecutionMode.INTERACTIVE
                val initialActivity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                activity = initialActivity
                fun prepareCurrentOwner(current: MainActivity) {
                    activity = current
                    inst.runOnMainSync {
                        vm = ViewModelProvider(current)[SilentExecSessionViewModel::class.java]
                        assertFalse(vm.uiState.showPermissionsHub)
                        vm.uiState.activeTab = AgentTab.AGENT
                        vm.chatState.isAgentMode = true
                        assertEquals("en", current.resources.configuration.locales[0].language)
                        assertTrue(vm.uiState.fastRouterEnabled)
                        assertEquals(ExecutionMode.INTERACTIVE, vm.uiState.executionMode)
                    }
                    await("Chat history not ready") {
                        var ready = false
                        inst.runOnMainSync { ready = vm.chatState.historyLoaded && !vm.chatState.requiresComposerModeReview }
                        ready
                    }
                }
                val focused = owner(recoverInitial = true)
                prepareCurrentOwner(focused)
                val settled = owner()
                if (settled !== focused) prepareCurrentOwner(settled)
                assertSame(activity, owner())
                enterDraftThroughUi()
                lateinit var initialTrace: List<TraceItem>
                var initialPhase: com.silentexec.android.core.AgentPhase? = null
                inst.runOnMainSync {
                    initialTrace = vm.uiState.traceItems.toList()
                    assertTrue(initialTrace.isEmpty())
                    initialPhase = vm.uiState.currentPhase
                    CrashDiagnosticStore.clearEvents()
                    noModelWork()
                }

                fun noLaunchYet() {
                    inst.runOnMainSync {
                        assertEquals(goal, vm.chatState.composerText)
                        assertEquals(initialTrace, vm.uiState.traceItems.toList())
                        assertEquals(initialPhase, vm.uiState.currentPhase)
                        assertFalse(vm.uiState.isRunning)
                        assertNull(vm.activeEngine)
                        noModelWork()
                    }
                    assertNull(TaskStateStore.load(ctx))
                    assertEquals(0 to 0, counter())
                    assertTrue(topResumed(host))
                }
                fun awaitDraftWithoutReview() {
                    await("Review did not dismiss to the unchanged editable draft") {
                        editableDraft() != null && !hasText(title)
                    }
                    noLaunchYet()
                }
                fun openReview() {
                    owner()
                    assertTrue(editableDraft() != null)
                    tap(exactButton("Send"))
                    await("Actual exact app review unavailable") {
                        hasText(title) && hasText(label, false) &&
                            hasText(fixture, false) && hasText(component.className, false) &&
                            hasText(statement, false)
                    }
                    noLaunchYet()
                }

                val sendDisconnected = exactButton("Send")
                val toast = ui.executeAndWaitForEvent(
                    { tap(sendDisconnected, sync = false) },
                    { event -> event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        event.text.any { it.toString() == disconnectedNotice } }, 5_000)
                toast.recycle()
                awaitDraftWithoutReview()
                assertNull(SilentExecAccessibilityService.get())
                mark("disconnected_real_send_draft_retained_zero_launch")

                // Enable only the production service, after instrumentation and
                // non-suppressing UiAutomation are already running.
                modifiedService = true
                shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
                shell("settings put secure accessibility_enabled 1")
                assertEquals(service, ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")))
                assertEquals("1", shell("settings get secure accessibility_enabled"))
                await("Production service did not bind in instrumentation process", 30_000) {
                    SilentExecAccessibilityService.get() != null &&
                        manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                            it.resolveInfo?.serviceInfo?.let { info -> ComponentName(info.packageName, info.name) } == service
                        }
                }
                awaitDraftWithoutReview()
                assertOffline()
                mark("service_bound_after_instrumentation_no_auto_execution")

                openReview()
                tap(exactButton("Cancel"))
                awaitDraftWithoutReview()
                mark("review_cancel_zero_launch")

                openReview()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitDraftWithoutReview()
                mark("review_back_zero_launch")

                openReview()
                val old = checkNotNull(activity)
                inst.runOnMainSync { old.recreate() }
                val replacement = owner(excluding = old)
                activity = replacement
                inst.runOnMainSync {
                    vm = ViewModelProvider(replacement)[SilentExecSessionViewModel::class.java]
                }
                awaitDraftWithoutReview()
                mark("review_recreated_zero_launch")

                openReview()
                tap(exactButton("Open"))
                await("Exact separate fixture is not independently foreground") {
                    topResumed(fixture) && activeRoot(fixture) != null
                }
                val markerId = inst.context.resources.getResourceName(
                    inst.context.resources.getIdentifier("explicit_launcher_fixture_marker", "id", fixture).also { check(it != 0) })
                await("Actual fixture launcher marker missing") {
                    nodes(fixture).singleOrNull {
                        it.viewIdResourceName == markerId && it.text?.toString() == "Fixture starts=1 invalid=0"
                    } != null
                }
                assertEquals(1 to 0, counter())
                await("Actual Agent task did not terminate") {
                    var done = false
                    inst.runOnMainSync { done = !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork() && vm.activeEngine == null }
                    done
                }
                inst.runOnMainSync {
                    val trace = vm.uiState.traceItems.toList()
                    assertTrue(trace.filterIsInstance<TraceItem.Error>().isEmpty())
                    assertEquals(1, trace.filterIsInstance<TraceItem.UserGoal>().count { it.text == goal })
                    val summary = trace.filterIsInstance<TraceItem.Summary>().single()
                    assertEquals(AgentCompletionSource.APP_VISIBLE, summary.source)
                    assertEquals(1, summary.stepsTaken)
                    assertTrue(vm.chatState.composerText.isEmpty())
                    assertNull(vm.uiState.resumableTask)
                    assertNull(vm.uiState.unreadableCheckpoint)
                    noModelWork()
                }
                assertNull(TaskStateStore.load(ctx))
                assertNull(TaskStateStore.cleanupRetry(ctx))
                assertEquals(com.silentexec.android.core.FreshLocalLaunchAdmission.EMPTY,
                    TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertOffline()
                assertTrue(topResumed(fixture))
                mark("explicit_open_verified_one_exact_intent_no_model")
                // Return only to our host. Never prelaunch or touch the target's
                // UI from the test harness; its saved counter is independent.
                shell("am start -W --activity-reorder-to-front -n $host/com.silentexec.android.ui.MainActivity")
                val returned = owner()
                activity = returned
                inst.runOnMainSync { vm = ViewModelProvider(returned)[SilentExecSessionViewModel::class.java] }
                await("Host did not return") { topResumed(host) && activeRoot(host) != null }
                SystemClock.sleep(1_000)
                assertEquals(1 to 0, counter())
                assertNull(TaskStateStore.load(ctx))
                assertNull(TaskStateStore.cleanupRetry(ctx))
                assertEquals(com.silentexec.android.core.FreshLocalLaunchAdmission.EMPTY,
                    TaskStateStore.freshLocalLaunchAdmission(ctx))
                inst.runOnMainSync {
                    assertFalse(vm.uiState.isRunning)
                    assertNull(vm.activeEngine)
                    assertNull(vm.activeAgentJob)
                    assertFalse(vm.agentModelWork.hasOutstandingWork())
                    assertNull(vm.uiState.resumableTask)
                    assertNull(vm.uiState.unreadableCheckpoint)
                    noModelWork()
                }
                assertTrue(topResumed(host) && activeRoot(host) != null)
                val returnedNodes = nodes(host)
                assertTrue("Host UI must be observable to prove card absence", returnedNodes.isNotEmpty())
                assertTrue(returnedNodes.none { node ->
                    listOf(node.text?.toString(), node.contentDescription?.toString()).any {
                        it == "Review interrupted app launch" || it == "Dismiss checkpoint"
                    }
                })
                assertOffline()
                mark("host_return_checkpoint_retired_starts_remain_one")
                inst.runOnMainSync { returned.finish() }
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
            settings.executionMode = originalMode
            settings.activeModelFile = originalModel
            settings.fastRouterEnabled = originalFast
            settings.onboardingReadinessShown = originalReadiness
            assertTrue(shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
            assertOffline()
        }
    }
}
