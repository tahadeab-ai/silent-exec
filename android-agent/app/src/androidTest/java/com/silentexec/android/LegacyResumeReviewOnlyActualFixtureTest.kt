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
import com.silentexec.android.core.AgentPhaseJournal
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskRouteProvenance
import com.silentexec.android.core.explicitAppLaunchReviewCheckpoint
import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.FreshLocalLaunchAdmission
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

/** Actual legacy Resume vs explicit review-only admission on disposable offline debug CI. */
class LegacyResumeReviewOnlyActualFixtureTest {
    @Test fun actualDisplayedCheckpointControlsDoNotEnterFreshLauncher() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("legacyResumeReviewFixture"))
        val language = checkNotNull(args.getString("fixtureLanguage"))
        val fixtureCase = checkNotNull(args.getString("fixtureCase"))
        check(language in listOf("en", "ar") && fixtureCase in listOf("legacy", "review"))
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
        val model = "ci-missing-legacy-resume-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, model)
        assertFalse(modelFile.exists())
        val goal = "open Notes"
        val checkpoint = if (fixtureCase == "legacy") PersistedTaskState(
            goal = goal, workingMemory = AgentWorkingMemory(goal = goal, maxSteps = 3),
            checkpointId = java.util.UUID.randomUUID().toString(), modelFree = false,
            routeProvenance = TaskRouteProvenance.LEGACY)
        else explicitAppLaunchReviewCheckpoint()
        val resumeLabel = if (language == "en") "Resume" else "استئناف"
        val reviewTitle = if (language == "en") "Review interrupted app launch" else "راجع فتح التطبيق السابق"
        val ordinaryTitle = if (language == "en") "Resume interrupted task" else "استئناف المهمة المتوقفة"
        val dismissLabel = if (language == "en") "Dismiss checkpoint" else "حذف النقطة"
        val errorMessage = if (language == "en") "The local model could not be loaded. Choose a compatible model in Models."
            else "تعذّر تحميل النموذج المحلي. اختر نموذجًا متوافقًا من تبويب النماذج."
        val reviewMessage = if (language == "en")
            "The previous app launch may have taken effect. Check the phone, then dismiss the checkpoint only; this neither replays nor undoes the launch."
        else "قد يكون طلب فتح التطبيق السابق نُفّذ. راجع الهاتف، ثم احذف نقطة المهمة فقط؛ لن يُعاد التنفيذ ولن يُتراجع عنه."
        lateinit var vm: SilentExecSessionViewModel
        var activity: MainActivity? = null
        var modifiedService = false
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("legacy_resume_review_fixture", value) })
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
        fun exactCheckpoint() {
            assertEquals(checkpoint, TaskStateStore.load(ctx))
            assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmission(ctx))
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
            mark("initial_accessibility_flag_one=" + (originalEnabled == "1"))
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
                val launched = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                activity = launched
                fun prepareCurrentOwner(current: MainActivity) {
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
                                !vm.chatState.requiresComposerModeReview && vm.uiState.resumableTask == checkpoint
                        }
                        ready
                    }
                }
                val focused = awaitFocusedFixtureHostOwner(inst, ui, pkg, language, launched, recoverInitialOwner = true)
                prepareCurrentOwner(focused)
                val settled = awaitFocusedFixtureHostOwner(inst, ui, pkg, language, focused)
                if (settled !== focused) prepareCurrentOwner(settled)
                assertSame(activity, awaitFocusedFixtureHostOwner(inst, ui, pkg, language, activity))
                if (fixtureCase == "legacy") {
                    val serviceInfo = ctx.packageManager.getServiceInfo(service, 0)
                    assertEquals(pkg, serviceInfo.processName)
                    assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", serviceInfo.permission)
                    // Bind only the fixture's own service after instrumentation.
                    // The missing local model prevents any actual Agent dispatch.
                    modifiedService = true
                    shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
                    shell("settings put secure accessibility_enabled 1")
                    assertEquals(service, ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")))
                    assertEquals("1", shell("settings get secure accessibility_enabled"))
                    await("Production service did not connect in fixture process", 30_000) {
                        SilentExecAccessibilityService.get() != null &&
                            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                                .singleOrNull()?.resolveInfo?.serviceInfo?.let { info ->
                                    ComponentName(info.packageName, info.name) == service
                                } == true
                    }
                    assertOffline()
                    mark("legacy_offline_service_connected_exact_saved_state")
                    control(ordinaryTitle, { true })
                    control(goal, { true })
                    val resume = exactActionButton(resumeLabel)
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.isRunning)
                        assertTrue(vm.uiState.traceItems.isEmpty())
                        CrashDiagnosticStore.clearEvents()
                        noModelWork()
                    }
                    exactCheckpoint()
                    assertTrue(topResumed(pkg) && stableOwner())
                    tap(resume)
                    await("Authenticated Resume did not reach genuine local preparation failure", 30_000) {
                        var done = false
                        inst.runOnMainSync {
                            done = !vm.uiState.isRunning && vm.activeEngine == null &&
                                !vm.agentModelWork.hasOutstandingWork() &&
                                vm.uiState.traceItems.filterIsInstance<TraceItem.Error>().any { it.message == errorMessage }
                        }
                        done && AgentPhaseJournal.describe(ctx, null) == null
                    }
                    inst.runOnMainSync {
                        val traces = vm.uiState.traceItems.toList()
                        assertEquals(goal, traces.filterIsInstance<TraceItem.UserGoal>().single().text)
                        assertEquals(errorMessage, traces.filterIsInstance<TraceItem.Error>().single().message)
                        assertTrue(traces.none { it is TraceItem.Reasoning || it is TraceItem.ActionResult ||
                            it is TraceItem.Observation || it is TraceItem.Summary || it is TraceItem.Confirmation })
                        assertEquals(checkpoint, vm.uiState.resumableTask)
                        assertNull(vm.uiState.currentPhase)
                        noModelWork()
                    }
                    val metadata = CrashDiagnosticStore.getEvents().filter { it.category == "AGENT_ADMISSION" }
                        .map { it.message }
                    assertEquals(listOf(
                        "route=GENERIC resumed=true source=OFFLINE mode=INTERACTIVE fast_path=true service_connected=true",
                        "denial=PREPARATION_FAILED"), metadata)
                    assertFalse(nodesContain(if (language == "en") "Open this app?" else "فتح هذا التطبيق؟"))
                    exactCheckpoint()
                    assertTrue(topResumed(pkg) && stableOwner())
                    assertOffline()
                    mark("actual_legacy_resume_generic_missing_model_no_dispatch_checkpoint_retained")
                } else {
                    // Review-only provenance can be dismissed, never submitted
                    // as a goal. No service enablement or model activity here.
                    assertTrue(noConfiguredOrBoundServices())
                    control(reviewTitle, { true })
                    control(reviewMessage, { true })
                    val dismiss = exactActionButton(dismissLabel)
                    assertFalse(nodesContain(checkpoint.goal))
                    assertNull(named(resumeLabel) { it.isClickable || it.isEnabled })
                    assertTrue(nodes(visibleOnly = false).none {
                        (it.text?.toString() == resumeLabel || it.contentDescription?.toString() == resumeLabel)
                    })
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.isRunning)
                        assertNull(vm.activeEngine)
                        assertTrue(vm.uiState.traceItems.isEmpty())
                        CrashDiagnosticStore.clearEvents()
                        noModelWork()
                    }
                    exactCheckpoint()
                    assertNull(AgentPhaseJournal.describe(ctx, null))
                    assertTrue(topResumed(pkg) && stableOwner())
                    mark("actual_review_only_no_resume_no_sentinel")
                    tap(dismiss)
                    await("Exact review-only record was not dismissed") {
                        var cleared = false
                        inst.runOnMainSync { cleared = vm.uiState.resumableTask == null && !vm.uiState.isRunning }
                        cleared && TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.EMPTY
                    }
                    assertNull(TaskStateStore.load(ctx))
                    assertNull(AgentPhaseJournal.describe(ctx, null))
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.isRunning)
                        assertNull(vm.activeEngine)
                        assertNull(vm.uiState.currentPhase)
                        assertTrue(vm.uiState.traceItems.isEmpty())
                        noModelWork()
                    }
                    assertTrue(CrashDiagnosticStore.getEvents().none { it.category == "AGENT_ADMISSION" })
                    assertTrue(noConfiguredOrBoundServices())
                    assertTrue(topResumed(pkg) && stableOwner())
                    assertOffline()
                    mark("actual_review_only_dismiss_exact_record_no_task_no_model")
                }
                inst.runOnMainSync { activity?.finish() }
                activity = null
            }
        } finally {
            if (modifiedService) {
                if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                else shell("settings put secure enabled_accessibility_services ''")
                when (originalEnabled) {
                    "0", "1" -> shell("settings put secure accessibility_enabled $originalEnabled")
                    "" -> shell("settings put secure accessibility_enabled ''")
                    "null" -> shell("settings delete secure accessibility_enabled")
                }
                await("Ordinary service did not disconnect after exact restoration") {
                    noConfiguredOrBoundServices()
                }
                assertEquals(originalServices, shell("settings get secure enabled_accessibility_services"))
                assertEquals(originalEnabled, shell("settings get secure accessibility_enabled"))
            }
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
