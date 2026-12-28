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
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.STRICT_GENERIC_REVIEW_GOAL
import com.silentexec.android.core.AgentPhaseJournal
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test

/**
 * Test-only foreground precondition reused from the verified #72 actual fixture.
 * Never accepts an arbitrary window or changes a protected/system screen.
 * A locale recreation may replace the initial Activity before any user input.
 */
internal fun awaitStrictReviewFixtureHostOwner(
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

/** Actual strict generic review-only recovery on a disposable offline debug emulator. */
class StrictGenericReviewOnlyActualFixtureTest {
    @Test fun actualStrictReviewBlocksFreshSendAndDismissesExactMarkerOnly() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("strictGenericReviewFixture"))
        val language = checkNotNull(args.getString("fixtureLanguage"))
        check(language in listOf("en", "ar"))
        val ctx = inst.targetContext
        val pkg = ctx.packageName
        assertEquals("com.silentexec.android.debug", pkg)
        assertEquals("com.silentexec.android.debug.test", inst.context.packageName)
        assertEquals(pkg, Application.getProcessName())
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        val cm = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val settings = AppSettings(ctx)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val originalReadiness = settings.onboardingReadinessShown
        val model = "ci-missing-strict-review-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, model)
        assertFalse(modelFile.exists())
        // Synthetic draft only; no installed app is a target.
        val goal = "CI review guard draft only"
        val checkpoint = strictGenericReviewCheckpoint()
        assertTrue(checkpoint.isStrictGenericReviewOnly())
        val resumeLabel = if (language == "en") "Resume" else "استئناف"
        val reviewTitle = if (language == "en") "Review interrupted screen task" else "راجع مهمة الشاشة السابقة"
        val dismissLabel = if (language == "en") "Dismiss checkpoint" else "حذف النقطة"
        val sendLabel = if (language == "en") "Send" else "إرسال"
        val newChatLabel = if (language == "en") "New Chat" else "محادثة جديدة"
        val reviewMessage = if (language == "en")
            "Previous screen actions may have taken effect. Review the phone manually, then dismiss the checkpoint only; this neither replays nor undoes any action."
        else "قد تكون إجراءات الشاشة السابقة نُفّذت. راجع الهاتف يدويًا، ثم احذف نقطة المهمة فقط؛ الحذف لا يعيد التنفيذ ولا يتراجع عن الإجراءات."
        lateinit var vm: SilentExecSessionViewModel
        var activity: MainActivity? = null
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("strict_generic_review_fixture", value) })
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
            assertTrue(shell("settings get global wifi_on") in listOf("0", "3"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            val defaults = shell("dumpsys connectivity").lineSequence()
                .map(String::trim).filter { it.startsWith("Active default network:") }.toList()
            assertEquals(1, defaults.size)
            assertTrue(defaults.single() in listOf("Active default network: none", "Active default network: null"))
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
        fun nodes(visibleOnly: Boolean = true): List<AccessibilityNodeInfo> {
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
                if (!visibleOnly || node.isVisibleToUser) visible.add(node)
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
        fun exactActionButton(label: String): AccessibilityNodeInfo {
            var found: AccessibilityNodeInfo? = null
            await("Expected unique accessible recovery button") {
                val matches = nodes().filter {
                    it.text?.toString() == label || it.contentDescription?.toString() == label
                }.mapNotNull { named ->
                    generateSequence(named) { it.parent }.firstOrNull {
                        it.packageName?.toString() == pkg && it.windowId == named.windowId &&
                            it.isVisibleToUser && it.isEnabled && it.isClickable
                    }
                }.distinct()
                found = matches.singleOrNull()
                found != null
            }
            return checkNotNull(found)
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
        fun nodesContain(text: String): Boolean = nodes(visibleOnly = false).any {
            it.text?.toString()?.contains(text) == true || it.contentDescription?.toString()?.contains(text) == true
        }
        fun exactCheckpoint(expected: PersistedTaskState = checkpoint) {
            assertEquals(expected, TaskStateStore.load(ctx))
            assertTrue(TaskStateStore.strictGenericReviewRequired(ctx))
            assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmission(ctx))
        }
        fun assertReviewCard(expected: PersistedTaskState) {
            control(reviewTitle, { true })
            control(reviewMessage, { true })
            exactActionButton(dismissLabel)
            val tree = nodes(visibleOnly = false)
            assertTrue(tree.isNotEmpty())
            assertTrue(tree.none {
                it.text?.toString() == resumeLabel || it.contentDescription?.toString() == resumeLabel
            })
            assertFalse(nodesContain(expected.goal))
            exactCheckpoint(expected)
            assertTrue(topResumed(pkg) && stableOwner())
        }
        fun editableDraft(): AccessibilityNodeInfo? =
            nodes().filter { it.isEditable && it.isEnabled && it.text?.toString() == goal }.singleOrNull()
        fun enterDraftThroughUi() {
            var editor: AccessibilityNodeInfo? = null
            await("Actual Agent composer unavailable") {
                editor = nodes().filter { it.isEditable && it.isEnabled }.singleOrNull()
                editor != null
            }
            assertTrue(checkNotNull(editor).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, goal) }))
            await("Actual synthetic draft not visible") { editableDraft() != null }
            SystemClock.sleep(300)
            if (ui.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.isVisibleToUser == true }) {
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            }
            await("Host composer did not return to active window") { topResumed(pkg) && editableDraft() != null }
            inst.runOnMainSync { assertEquals(goal, vm.chatState.composerText) }
        }
        fun assertIdleWithoutModelOrAdmission() {
            inst.runOnMainSync {
                assertFalse(vm.uiState.isRunning)
                assertNull(vm.activeEngine)
                assertNull(vm.uiState.currentPhase)
                assertTrue(vm.uiState.traceItems.isEmpty())
                noModelWork()
            }
            assertNull(AgentPhaseJournal.describe(ctx, null))
            assertTrue(CrashDiagnosticStore.getEvents().none { it.category == "AGENT_ADMISSION" })
        }
        // Outer shell snapshots these immediately before starting instrumentation.
        // FLAG_DONT_SUPPRESS permits UiAutomation without hiding bound services.
        // Android 15's manager list contains ordinary bound services, not UiAutomation.
        val outerServices = checkNotNull(args.getString("outerConfiguredServices"))
        val outerEnabled = checkNotNull(args.getString("outerAccessibilityEnabled"))
        assertTrue(outerServices in listOf("absent", "blank"))
        assertTrue(outerEnabled in listOf("absent", "disabled"))
        fun noConfiguredOrBoundServices(): Boolean =
            shell("settings get secure enabled_accessibility_services") in listOf("", "null") &&
                SilentExecAccessibilityService.get() == null &&
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).isEmpty()
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        try {
            assertOffline()
            assertNull(SilentExecAccessibilityService.get())
            assertTrue(originalServices in listOf("", "null"))
            assertTrue(originalEnabled in listOf("", "null", "0", "1"))
            assertTrue("A configured or bound ordinary service is present", noConfiguredOrBoundServices())
            assertNull(TaskStateStore.load(ctx))
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            // App-owned synthetic record in the clean disposable package only.
            assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmpty(ctx, checkpoint))
            exactCheckpoint()
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            withFixtureLocale(inst, language) {
                settings.onboardingReadinessShown = true
                settings.inferenceSource = InferenceSource.OFFLINE
                settings.activeModelFile = model
                settings.fastRouterEnabled = true
                settings.executionMode = ExecutionMode.INTERACTIVE
                assertEquals(language, settings.language)
                // Exercise the real core entry with actual app context and a
                // fresh unrelated synthetic goal, independently of MainActivity.
                // Any observer/decider/action/phase/capability touch is a failure.
                val directEvents = mutableListOf<AgentTraceEvent>()
                var directTouches = 0
                fun forbidden(): Nothing {
                    directTouches++
                    throw AssertionError("Strict direct core guard allowed work")
                }
                assertNull(AgentPhaseJournal.describe(ctx, null))
                CrashDiagnosticStore.clearEvents()
                AgentOrchestrator(
                    settings = settings,
                    context = ctx,
                    observer = ScreenObserver { forbidden() },
                    customDecider = { forbidden() },
                    verifiedPerformer = { _, _ -> forbidden() },
                    phaseObserver = { forbidden() },
                    screenControlAvailable = { forbidden() }
                ).run("CI direct core review guard only") { directEvents.add(it) }
                assertEquals(0, directTouches)
                assertEquals(1, directEvents.size)
                val directFailure = directEvents.single() as? AgentTraceEvent.Failed
                    ?: throw AssertionError("Strict direct core must emit only Failed")
                assertEquals(if (language == "en")
                    "This saved screen task is review-only. Check the phone manually; it will not be replayed."
                else "مهمة الشاشة المحفوظة للمراجعة فقط. تحقّق من الهاتف يدويًا؛ لن يُعاد تنفيذها.",
                    directFailure.message)
                assertFalse(directFailure.message.contains(checkpoint.goal))
                assertNull(AgentPhaseJournal.describe(ctx, null))
                assertFalse(modelFile.exists())
                assertTrue(CrashDiagnosticStore.getEvents().none {
                    it.category in setOf("AGENT_ADMISSION", "AGENT_BOUNDARY", "LLAMA_LOAD",
                        "LLAMA_AGENT_CTX", "AGENT_STEP", "LLAMA_INFER", "AGENT_OUTPUT")
                })
                exactCheckpoint()
                assertOffline()
                assertTrue(noConfiguredOrBoundServices())
                mark("actual_direct_core_guard_no_work")

                val launched = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                activity = launched
                fun prepareCurrentOwner(current: MainActivity, expected: PersistedTaskState = checkpoint) {
                    activity = current
                    inst.runOnMainSync {
                        vm = ViewModelProvider(current)[SilentExecSessionViewModel::class.java]
                        assertFalse(vm.uiState.showPermissionsHub)
                        vm.uiState.activeTab = AgentTab.AGENT
                        vm.chatState.isAgentMode = true
                        assertEquals(language, current.resources.configuration.locales[0].language)
                        assertTrue(settings.fastRouterEnabled && vm.uiState.fastRouterEnabled)
                        assertEquals(ExecutionMode.INTERACTIVE, vm.uiState.executionMode)
                    }
                    await("Chat history fixture not ready") {
                        var ready = false
                        inst.runOnMainSync {
                            ready = vm.chatState.historyLoaded && !vm.chatState.historyInteractionBlocked &&
                                !vm.chatState.requiresComposerModeReview && vm.uiState.resumableTask == expected
                        }
                        ready
                    }
                }
                val focused = awaitStrictReviewFixtureHostOwner(inst, ui, pkg, language, launched, recoverInitialOwner = true)
                prepareCurrentOwner(focused)
                val settled = awaitStrictReviewFixtureHostOwner(inst, ui, pkg, language, focused)
                if (settled !== focused) prepareCurrentOwner(settled)
                assertSame(activity, awaitStrictReviewFixtureHostOwner(inst, ui, pkg, language, activity))
                assertTrue(noConfiguredOrBoundServices())
                assertReviewCard(checkpoint)
                inst.runOnMainSync { CrashDiagnosticStore.clearEvents() }
                assertIdleWithoutModelOrAdmission()
                mark("actual_strict_review_only_no_resume_no_sentinel")

                // Actual Send must invoke the strict admission guard, rather
                // than merely appear unchanged because no control was tapped.
                enterDraftThroughUi()
                val send = exactActionButton(sendLabel)
                val toast = ui.executeAndWaitForEvent(
                    { tap(send, sync = false) },
                    { event -> event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        event.text.any { it.toString() == reviewMessage } }, 5_000)
                toast.recycle()
                await("Strict admission did not retain the editable draft") { editableDraft() != null }
                inst.runOnMainSync {
                    assertEquals(goal, vm.chatState.composerText)
                    assertEquals(checkpoint, vm.uiState.resumableTask)
                }
                assertReviewCard(checkpoint)
                assertIdleWithoutModelOrAdmission()
                assertOffline()
                mark("actual_strict_fresh_send_guard_notice_draft_retained")

                // Replace only this fixture's synthetic exact record. The
                // displayed card is intentionally still the old presentation.
                val staleDismiss = exactActionButton(dismissLabel)
                val newer = strictGenericReviewCheckpoint()
                assertNotEquals(checkpoint, newer)
                assertTrue(TaskStateStore.clearIfCurrent(ctx, checkpoint))
                assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmpty(ctx, newer))
                exactCheckpoint(newer)
                inst.runOnMainSync { assertEquals(checkpoint, vm.uiState.resumableTask) }
                tap(staleDismiss)
                await("Stale actual dismissal did not reload the newer marker") {
                    var reloaded = false
                    inst.runOnMainSync { reloaded = vm.uiState.resumableTask == newer }
                    reloaded
                }
                assertReviewCard(newer)
                assertIdleWithoutModelOrAdmission()
                mark("actual_stale_dismiss_preserves_newer_exact_marker")

                // A real New Chat remains available, but cannot retire the
                // process-wide review marker or dispatch the preserved draft.
                var beforeSession: String? = null
                inst.runOnMainSync { beforeSession = vm.chatState.activeSessionId }
                assertFalse(beforeSession.isNullOrEmpty())
                tap(exactActionButton(newChatLabel))
                var newSession: String? = null
                await("Actual new chat session was not created") {
                    inst.runOnMainSync { newSession = vm.chatState.activeSessionId }
                    !newSession.isNullOrEmpty() && newSession != beforeSession
                }
                assertReviewCard(newer)
                assertIdleWithoutModelOrAdmission()
                inst.runOnMainSync { assertEquals(goal, vm.chatState.composerText) }
                mark("actual_new_chat_preserves_review_marker_and_draft")

                tap(exactActionButton(dismissLabel))
                await("Exact strict review record was not dismissed") {
                    var cleared = false
                    inst.runOnMainSync {
                        cleared = vm.uiState.resumableTask == null && !vm.uiState.isRunning &&
                            vm.chatState.activeSessionId == newSession
                    }
                    cleared && TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.EMPTY
                }
                assertNull(TaskStateStore.load(ctx))
                assertFalse(TaskStateStore.strictGenericReviewRequired(ctx))
                inst.runOnMainSync {
                    assertEquals(newSession, vm.chatState.activeSessionId)
                    assertEquals(goal, vm.chatState.composerText)
                }
                await("Dismissed review card still visible") {
                    val tree = nodes(visibleOnly = false)
                    tree.isNotEmpty() && tree.none {
                        it.text?.toString() == reviewTitle || it.contentDescription?.toString() == reviewTitle
                    }
                }
                assertIdleWithoutModelOrAdmission()
                assertTrue(noConfiguredOrBoundServices())
                assertTrue(topResumed(pkg) && stableOwner())
                assertOffline()
                mark("actual_exact_dismiss_clears_marker_preserves_new_chat_no_model")
                // Compatibility case after all six original strict gates:
                // publish one user-authored ordinary legacy record, never a
                // strict marker or a model-free task. No actual app target.
                val legacy = PersistedTaskState(STRICT_GENERIC_REVIEW_GOAL,
                    AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL))
                assertFalse(legacy.modelFree)
                assertFalse(legacy.isLocalReviewOnly())
                assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmpty(ctx, legacy))
                assertEquals(legacy, TaskStateStore.load(ctx))
                assertFalse(TaskStateStore.strictGenericReviewRequired(ctx))
                assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmission(ctx))
                val slots = ctx.getSharedPreferences("silentexec_task_state", android.content.Context.MODE_PRIVATE).all
                assertTrue(slots.containsKey("active_task_json"))
                assertFalse(slots.containsKey("active_model_free_task_v1_json"))

                // Direct actual core guard must still refuse this reserved
                // user-authored text, even though its ordinary record is readable.
                val legacyEvents = mutableListOf<AgentTraceEvent>()
                AgentOrchestrator(
                    settings = settings, context = ctx, resumedCheckpoint = legacy,
                    observer = ScreenObserver { forbidden() },
                    customDecider = { forbidden() },
                    verifiedPerformer = { _, _ -> forbidden() },
                    phaseObserver = { forbidden() },
                    screenControlAvailable = { forbidden() }
                ).run(legacy.goal) { legacyEvents.add(it) }
                assertEquals(0, directTouches)
                assertEquals(1, legacyEvents.size)
                val legacyFailure = legacyEvents.single() as? AgentTraceEvent.Failed
                    ?: throw AssertionError("Reserved ordinary goal must emit only Failed")
                assertEquals(if (language == "en")
                    "This internal recovery marker is not a runnable command. Review the recovery card if present."
                else "علامة الاسترداد الداخلية ليست أمرًا قابلًا للتنفيذ. راجع بطاقة الاسترداد إن ظهرت.",
                    legacyFailure.message)
                assertEquals(legacy, TaskStateStore.load(ctx))
                assertIdleWithoutModelOrAdmission()

                // Exercise real Activity recovery hydration, not direct UI
                // ViewModel injection of a fabricated card or automatic Send.
                val oldOwner = checkNotNull(activity)
                inst.runOnMainSync { oldOwner.recreate() }
                val legacyOwner = awaitStrictReviewFixtureHostOwner(inst, ui, pkg, language,
                    oldOwner, excluding = oldOwner)
                prepareCurrentOwner(legacyOwner, legacy)
                assertSame(legacyOwner, awaitStrictReviewFixtureHostOwner(inst, ui, pkg, language, legacyOwner))
                val legacyTitle = if (language == "en") "Review saved task" else "راجع المهمة المحفوظة"
                val legacyNotice = if (language == "en")
                    "This saved task uses text now reserved for internal recovery, so it cannot be resumed. Check the phone, then dismiss the checkpoint; this does not undo any prior action."
                else "نص هذه المهمة المحفوظة أصبح محجوزًا للاسترداد الداخلي، لذا لا يمكن استئنافها. راجع الهاتف ثم احذف نقطة المهمة؛ الحذف لا يتراجع عن أي إجراء سابق."

                // The absence of Resume must come from a complete independent
                // active own-window tree, never a partial/null-child read.
                fun completeLegacyTree(): List<AccessibilityNodeInfo>? = runCatching {
                    val root = ui.rootInActiveWindow ?: return@runCatching null
                    val active = ui.windows.singleOrNull { it.isActive } ?: return@runCatching null
                    val windowRoot = active.root ?: return@runCatching null
                    if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION || root != windowRoot ||
                        root.packageName?.toString() != pkg || root.windowId != active.id) return@runCatching null
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    val complete = mutableListOf<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty()) {
                        val node = queue.removeFirst()
                        if (complete.size >= 512 || node.packageName?.toString() != pkg ||
                            node.windowId != root.windowId || node.isPassword) return@runCatching null
                        complete.add(node)
                        for (i in 0 until node.childCount) queue.add(checkNotNull(node.getChild(i)))
                    }
                    complete
                }.getOrNull()
                fun exactLabel(node: AccessibilityNodeInfo, label: String) =
                    node.text?.toString() == label || node.contentDescription?.toString() == label
                control(legacyTitle, { true })
                control(legacyNotice, { true })
                control(legacy.goal, { true })
                val legacyDismiss = exactActionButton(dismissLabel)
                await("Complete ordinary reserved recovery presentation unavailable") {
                    val complete = completeLegacyTree() ?: return@await false
                    complete.any { it.isVisibleToUser && exactLabel(it, legacyTitle) } &&
                        complete.any { it.isVisibleToUser && exactLabel(it, legacyNotice) } &&
                        complete.any { it.isVisibleToUser && exactLabel(it, legacy.goal) } &&
                        complete.none { exactLabel(it, resumeLabel) || exactLabel(it, reviewTitle) }
                }
                assertEquals(legacy, TaskStateStore.load(ctx))
                assertFalse(TaskStateStore.strictGenericReviewRequired(ctx))
                assertIdleWithoutModelOrAdmission()
                tap(legacyDismiss)
                await("Ordinary reserved checkpoint was not dismissed") {
                    var cleared = false
                    inst.runOnMainSync { cleared = vm.uiState.resumableTask == null && !vm.uiState.isRunning }
                    cleared && TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.EMPTY
                }
                assertNull(TaskStateStore.load(ctx))
                assertFalse(TaskStateStore.strictGenericReviewRequired(ctx))
                await("Ordinary reserved card still visible after dismissal") {
                    val complete = completeLegacyTree() ?: return@await false
                    complete.none { exactLabel(it, legacyTitle) || exactLabel(it, legacyNotice) || exactLabel(it, legacy.goal) }
                }
                inst.runOnMainSync {
                    assertEquals(newSession, vm.chatState.activeSessionId)
                    assertEquals(goal, vm.chatState.composerText)
                }
                exactActionButton(sendLabel)
                assertIdleWithoutModelOrAdmission()
                assertTrue(noConfiguredOrBoundServices())
                assertTrue(topResumed(pkg) && stableOwner())
                assertOffline()
                mark("actual_ordinary_reserved_goal_dismiss_only_core_denied_fresh_ui")
                inst.runOnMainSync { activity?.finish() }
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
            assertTrue(noConfiguredOrBoundServices())
            assertEquals(originalServices, shell("settings get secure enabled_accessibility_services"))
            assertEquals(originalEnabled, shell("settings get secure accessibility_enabled"))
            assertOffline()
        }
    }
}
