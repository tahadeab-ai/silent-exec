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
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.LocalSearchMissionFixtureDiagnostics
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

/** Real gated MainActivity composer/consent and native mission, disposable offline own APKs only. */
class LocalSearchMissionMainUiActualFixtureTest {
    @Test fun actualComposerDeclineThenApproveSearchEntryOnce() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("localSearchMissionMainUiFixture"))
        check(BuildConfig.DEBUG && BuildConfig.LOCAL_SEARCH_ENTRY_FIXTURE)
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        assertEquals("com.silentexec.android.debug", host)
        assertEquals("com.silentexec.android.debug.test", fixture)
        assertEquals(host, Application.getProcessName())
        val component = ComponentName(fixture, "com.silentexec.android.LocalSearchMissionSyntheticActivity")
        val label = "Fixture Catalog"
        val expectedText = "fixture query"
        val goal = "open $fixture and enter $expectedText in search"
        val title = "Open app and fill search only"
        val statement = "SilentExec will not issue a submit or open-results action."
        val positiveLabel = "Open and fill search"
        val expectedSummary = "Verified search input filled. SilentExec did not issue submit or open results."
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
        val model = "ci-missing-local-search-main-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, model)
        assertFalse(modelFile.exists())
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        var modifiedService = false

        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("local_search_mission_main_ui_fixture", value) })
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
            val defaults = shell("dumpsys connectivity").lineSequence().map(String::trim)
                .filter { it.startsWith("Active default network:") }.toList()
            check(defaults.size == 1 && defaults.single() in listOf("Active default network: none", "Active default network: null"))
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
        data class Counters(val starts: Int, val invalid: Int, val clicks: Int, val text: Int, val exact: Int, val submits: Int)
        val empty = Counters(0, 0, 0, 0, 0, 0)
        val filled = Counters(1, 0, 1, 1, 1, 0)
        fun counter(): Counters {
            // Independent test-APK private synchronous counters, read-only
            // provider checked by exact real host package/UID. No target launch.
            val fixtureUid = ctx.packageManager.getApplicationInfo(fixture, 0).uid
            assertTrue(fixtureUid != Process.myUid())
            assertEquals(Process.myUserHandle(), UserHandle.getUserHandleForUid(fixtureUid))
            val uri = Uri.parse("content://$fixture.local_search_mission_fixture/counter")
            val read = checkNotNull(ctx.contentResolver.query(uri, null, null, null, null))
            read.use {
                assertEquals(listOf("initialized", "starts", "invalid", "clicks", "text_changes",
                    "exact_text", "submits", "owner_uid"), it.columnNames.toList())
                assertEquals(1, it.count)
                assertTrue(it.moveToFirst())
                for (i in 0..7) assertEquals(Cursor.FIELD_TYPE_INTEGER, it.getType(i))
                val initialized = it.getInt(0)
                val result = Counters(it.getInt(1), it.getInt(2), it.getInt(3), it.getInt(4), it.getInt(5), it.getInt(6))
                assertEquals(fixtureUid, it.getInt(7))
                assertFalse(it.moveToNext())
                assertTrue(initialized in 0..1)
                if (initialized == 0) assertEquals(empty, result) else assertTrue(result.starts >= 1)
                return result
            }
        }
        fun freshStore() = check(TaskStateStore.load(ctx) == null && TaskStateStore.cleanupRetry(ctx) == null &&
            TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.EMPTY &&
            !TaskStateStore.strictGenericReviewRequired(ctx))
        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier(key, "id", fixture).also { check(it != 0) })
        fun exactServiceBound(actual: SilentExecAccessibilityService): Boolean =
            SilentExecAccessibilityService.get() === actual &&
                ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")) == service &&
                shell("settings get secure accessibility_enabled") == "1" &&
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map {
                    it.resolveInfo?.serviceInfo?.let { info -> ComponentName(info.packageName, info.name) }
                } == listOf(service)
        fun fixtureRoot(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            val all = windows.orEmpty()
            if (root == null || all.size > 64 || root.packageName?.toString() != fixture) return null
            val active = all.singleOrNull { it.isActive } ?: return null
            val windowRoot = active.root ?: return null
            return root.takeIf { active.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                root.windowId == active.id && windowRoot == root &&
                windowRoot.packageName?.toString() == fixture && windowRoot.windowId == active.id }
        }
        fun positiveFixtureState(root: AccessibilityNodeInfo?): Int? = runCatching {
            root ?: return@runCatching null
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val visible = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            var visits = 0
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                check(++visits <= 256 && node.packageName?.toString() == fixture &&
                    node.windowId == root.windowId && !node.isPassword)
                if (node.isVisibleToUser) visible.add(node)
                for (i in 0 until node.childCount) queue.add(checkNotNull(node.getChild(i)))
            }
            val marker = visible.singleOrNull { it.viewIdResourceName == fixtureId("local_search_mission_marker") }
                ?: return@runCatching null
            val field = visible.singleOrNull { it.viewIdResourceName == fixtureId("search_input") }
                ?: return@runCatching null
            if (marker.text?.toString() != "Fixture starts=1 invalid=0 search=1 text=1 exact=1 submit=0" ||
                visible.any { it.viewIdResourceName == fixtureId("search_button") } ||
                !field.isEnabled || !field.isEditable || field.text?.toString() != expectedText ||
                Rect().also(marker::getBoundsInScreen).isEmpty || Rect().also(field::getBoundsInScreen).isEmpty)
                return@runCatching null
            root.windowId
        }.getOrNull()
        fun awaitVerifiedFixture(actual: SilentExecAccessibilityService) {
            var previous = -1
            var since = 0L
            await("Actual owned target exact filled field unavailable") {
                val a = positiveFixtureState(fixtureRoot(ui.windows, ui.rootInActiveWindow))
                val b = positiveFixtureState(fixtureRoot(actual.windows, actual.rootInActiveWindow))
                if (a == null || a != b) { previous = -1; false }
                else if (previous != a) { previous = a; since = SystemClock.uptimeMillis(); false }
                else SystemClock.uptimeMillis() - since >= 250L
            }
            check(exactServiceBound(actual) && topResumed(fixture) && counter() == filled)
        }
        fun noModelWork() {
            assertFalse(vm.llamaEngine.isLoaded())
            assertFalse(vm.liteRtLmRuntime.isLoaded())
            assertFalse(vm.agentModelWork.hasOutstandingWork())
            assertNull(vm.activeAgentJob)
            assertFalse(modelFile.exists())
            val forbidden = setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "LLAMA_INFER", "AGENT_ADMISSION", "AGENT_OUTPUT")
            assertTrue(CrashDiagnosticStore.getEvents().none { it.category in forbidden })
        }
        fun owner(excluding: MainActivity? = null): MainActivity {
            var result: MainActivity? = null
            await("Actual resumed/focused MainActivity owner unavailable") {
                inst.runOnMainSync {
                    val candidate = MainActivity.activeInstance
                    if (candidate != null && candidate !== excluding && !candidate.isDestroyed &&
                        !candidate.isFinishing && candidate.hasWindowFocus() &&
                        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(candidate) &&
                        ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java].hasRuntimeAdmission()) result = candidate
                }
                result != null
            }
            return checkNotNull(result)
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        try {
            assertOffline()
            assertTrue(originalServices in listOf("", "null"))
            assertTrue(originalEnabled in listOf("", "null", "0", "1"))
            assertNull(SilentExecAccessibilityService.get())
            assertTrue(manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).isEmpty())
            freshStore()
            assertFalse(topResumed(fixture))
            assertEquals(empty, counter())
            assertFalse(topResumed(fixture))
            val serviceInfo = ctx.packageManager.getServiceInfo(service, 0)
            assertEquals(host, serviceInfo.processName)
            assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", serviceInfo.permission)
            assertTrue(serviceInfo.enabled && !serviceInfo.exported)
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            val launchers = ctx.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(fixture), 0)
            val launcher = checkNotNull(launchers.single().activityInfo)
            assertEquals(component, ComponentName(launcher.packageName, launcher.name))
            assertTrue(launcher.exported && launcher.enabled && launcher.permission.isNullOrBlank())
            assertEquals(label, launcher.loadLabel(ctx.packageManager).toString())
            withFixtureLocale(inst, "en") {
                settings.onboardingReadinessShown = true
                settings.inferenceSource = InferenceSource.OFFLINE
                settings.activeModelFile = model
                settings.fastRouterEnabled = true
                settings.executionMode = ExecutionMode.INTERACTIVE
                val initialActivity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                activity = initialActivity
                awaitUiFixtureOwner(inst, initialActivity)
                inst.runOnMainSync {
                    vm = ViewModelProvider(initialActivity)[SilentExecSessionViewModel::class.java]
                    assertEquals("en", initialActivity.resources.configuration.locales[0].language)
                    assertTrue(vm.uiState.fastRouterEnabled)
                    assertEquals(ExecutionMode.INTERACTIVE, vm.uiState.executionMode)
                    assertEquals(InferenceSource.OFFLINE, vm.uiState.inferenceSource)
                }
                await("Chat history not ready") {
                    var ready = false
                    inst.runOnMainSync { ready = vm.chatState.historyLoaded && !vm.chatState.requiresComposerModeReview }
                    ready
                }
                owner()
                // Actual mode control, not test mutation of Agent/composer state.
                var agentMode = false
                inst.runOnMainSync { agentMode = vm.chatState.isAgentMode }
                if (!agentMode) tap(exactButton("Switch to Agent mode"))
                await("Actual Agent composer not selected") {
                    var active = false
                    inst.runOnMainSync { active = vm.chatState.isAgentMode && !vm.chatState.requiresComposerModeReview }
                    active && hasText("Switch to Chat mode")
                }
                modifiedService = true
                shell("settings put secure enabled_accessibility_services ${service.flattenToString()}")
                shell("settings put secure accessibility_enabled 1")
                await("Exact production accessibility service unavailable", 30_000L) {
                    SilentExecAccessibilityService.get()?.let(::exactServiceBound) == true
                }
                val actualService = checkNotNull(SilentExecAccessibilityService.get())
                assertOffline()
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
                    freshStore()
                    assertEquals(empty, counter())
                    assertTrue(topResumed(host))
                }
                fun openReview() {
                    owner()
                    assertNotNull(editableDraft())
                    tap(exactButton("Send"))
                    await("Actual distinct local search consent dialog unavailable") {
                        hasText(title) && hasText(label, false) &&
                            hasText(fixture, false) && hasText(component.className, false) &&
                            hasText("Exact text: \"$expectedText\"", false) && hasText(statement, false) &&
                            hasText("The selected app may react to the entered text or use its own network.", false) &&
                            hasText(positiveLabel)
                    }
                    noLaunchYet()
                }
                noLaunchYet()
                mark("actual_main_search_gate_config_exact_zero_prelaunch")
                openReview()
                tap(exactButton("Cancel"))
                await("Decline did not return to unchanged editable draft") {
                    editableDraft() != null && !hasText(title)
                }
                noLaunchYet()
                mark("actual_main_search_decline_draft_preserved_zero_launch")

                // A second, actual fresh Send is necessary before approval.
                openReview()
                val monitorRun = AtomicBoolean(true)
                val marker = AtomicReference<PersistedTaskState?>(null)
                val mismatch = AtomicBoolean(false)
                val monitor = Thread {
                    while (monitorRun.get()) {
                        val observed = runCatching { TaskStateStore.load(ctx) }.getOrElse {
                            mismatch.set(true); null
                        }
                        if (observed != null) {
                            if (!observed.isStrictGenericReviewOnly()) mismatch.set(true)
                            val prior = marker.get()
                            if (prior == null) marker.compareAndSet(null, observed)
                            else if (prior != observed) mismatch.set(true)
                        }
                        SystemClock.sleep(20)
                    }
                }.apply { name = "main-ui-fixture-checkpoint-readback"; start() }
                try {
                    tap(exactButton(positiveLabel))
                    // Do not return to the host or touch the target before
                    // the real owned worker settles and drains. A failure is
                    // reported as failure even if actual counters later change.
                    await("Owned local search mission did not reach terminal state", 25_000L) {
                        var terminal = false
                        inst.runOnMainSync {
                            val trace = vm.uiState.traceItems
                            terminal = (trace.any { it is TraceItem.Summary || it is TraceItem.Error }) &&
                                !vm.uiState.isRunning && vm.activeEngine == null && vm.activeAgentJob == null &&
                                !vm.agentModelWork.hasOutstandingWork()
                        }
                        terminal
                    }
                } catch (failure: Throwable) {
                    val value = runCatching { counter() }.getOrNull()
                    var running = false
                    var engine = false
                    var hasTerminal = false
                    inst.runOnMainSync {
                        running = vm.uiState.isRunning
                        engine = vm.activeEngine != null
                        hasTerminal = vm.uiState.traceItems.any { it is TraceItem.Summary || it is TraceItem.Error }
                    }
                    inst.sendStatus(2, Bundle().apply {
                        putString("local_search_mission_main_ui_wait_failure",
                            "running=$running engine=$engine terminal=$hasTerminal counterAvailable=${value != null}" +
                                " starts=${value?.starts ?: -1} search=${value?.clicks ?: -1} text=${value?.text ?: -1}" +
                                " submit=${value?.submits ?: -1} retainedReview=${TaskStateStore.load(ctx)?.isStrictGenericReviewOnly() == true}")
                    })
                    throw failure
                } finally {
                    monitorRun.set(false)
                    monitor.join(2_000L)
                    check(!monitor.isAlive)
                }
                val count = counter()
                var summaryExact = false
                var redactedTrace = false
                var errors = -1
                inst.runOnMainSync {
                    val trace = vm.uiState.traceItems.toList()
                    errors = trace.filterIsInstance<TraceItem.Error>().size
                    val summary = trace.filterIsInstance<TraceItem.Summary>().singleOrNull()
                    summaryExact = summary != null && summary.source == AgentCompletionSource.SEARCH_ENTERED &&
                        summary.stepsTaken == 3 && summary.text == expectedSummary
                    redactedTrace = trace.filterIsInstance<TraceItem.UserGoal>().singleOrNull()?.text == "Local search input" &&
                        !trace.toString().contains(expectedText) && !trace.toString().contains(fixture)
                }
                inst.sendStatus(2, Bundle().apply {
                    putString("local_search_mission_main_ui_outcome",
                        "summaryExact=$summaryExact redactedTrace=$redactedTrace errors=$errors" +
                            " starts=${count.starts} invalid=${count.invalid} search=${count.clicks} text=${count.text}" +
                            " exact=${count.exact} submit=${count.submits} observedMarker=${marker.get() != null}" +
                            " stableMarker=${!mismatch.get()} retainedReview=${TaskStateStore.load(ctx)?.isStrictGenericReviewOnly() == true}")
                })
                check(summaryExact && redactedTrace && errors == 0 && count == filled &&
                    marker.get()?.isStrictGenericReviewOnly() == true && !mismatch.get())
                freshStore()
                noModelWork()
                awaitVerifiedFixture(actualService)
                assertOffline()
                mark("actual_main_search_approved_exactly_once_field_filled_no_submit")
                // Only after the owned terminal outcome and actual target
                // state are verified, return to the real MainActivity.
                val launch = shell("am start -W --activity-reorder-to-front -n $host/com.silentexec.android.ui.MainActivity")
                check(launch.lineSequence().any { it.trim() == "Status: ok" })
                val returned = owner()
                activity = returned
                inst.runOnMainSync {
                    vm = ViewModelProvider(returned)[SilentExecSessionViewModel::class.java]
                    val trace = vm.uiState.traceItems.toList()
                    val summary = trace.filterIsInstance<TraceItem.Summary>().single()
                    check(summary.source == AgentCompletionSource.SEARCH_ENTERED && summary.stepsTaken == 3 &&
                        summary.text == expectedSummary && trace.filterIsInstance<TraceItem.Error>().isEmpty())
                    check(vm.chatState.composerText.isEmpty())
                    noModelWork()
                }
                SystemClock.sleep(500)
                check(counter() == filled)
                freshStore()
                assertOffline()
                mark("actual_main_search_terminal_redacted_checkpoint_retired_no_model")
                // Separate evidence, not a forced event or success criterion:
                // an ordinary real success may not exercise the bounded retry.
                val postProof = checkNotNull(LocalSearchMissionFixtureDiagnostics.snapshot())
                check(postProof.terminal == com.silentexec.android.exec.LocalSearchEntryCustody.Outcome.FIELD_FILLED &&
                    postProof.clickPost == com.silentexec.android.exec.StrictGenericDirectDiagnostic.POST_READY &&
                    postProof.typePostTerminal == com.silentexec.android.exec.StrictGenericDirectDiagnostic.TYPE_POST_READY)
                inst.sendStatus(2, Bundle().apply {
                    putString("local_search_mission_main_ui_retry_entered", postProof.clickPostRetryEntered.toString())
                    putString("local_search_mission_main_ui_type_retry_entered", postProof.typePostRetryEntered.toString())
                })
                inst.runOnMainSync { returned.finish() }
                activity = null
            }
        } catch (failure: Throwable) {
            // Failure only: process-local, fixed enum/boolean categories from
            // the latest actual gated mission. Never read a raw draft, model,
            // package, service tree or exception text for this report; do not
            // wait for a different result or change any acceptance assertion.
            runCatching {
                val d = LocalSearchMissionFixtureDiagnostics.snapshot()
                val facts = if (d == null) "available=false" else
                    "available=true stage=${d.stage.name} launch=${d.launch?.name ?: "none"}" +
                        " readDenial=${d.readDenial?.name ?: "none"} strictDenial=${d.strictDenial?.name ?: "none"}" +
                        " strictStage=${d.strictStage?.name ?: "none"} fenceStep=${d.fenceStep?.name ?: "none"}" +
                        " fenceOutcome=${d.fenceOutcome?.name ?: "none"} click=${d.click?.name ?: "none"} type=${d.type?.name ?: "none"}" +
                        " clickPrepareReason=${d.clickPrepareReason?.name ?: "none"} clickPrepareStage=${d.clickPrepareStage?.name ?: "none"}" +
                        " clickPrepareProgress=${d.clickPrepareProgress?.name ?: "none"} clickRunner=${d.clickRunner?.name ?: "none"}" +
                        " clickPost=${d.clickPost?.name ?: "none"} clickPostRetryEntered=${d.clickPostRetryEntered}" +
                        " clickQuietEntered=${d.clickQuietEntered} clickQuietState=${d.clickQuietState?.name ?: "none"}" +
                        " clickQuietElapsed=${d.clickQuietElapsed?.name ?: "none"} clickQuietGap=${d.clickQuietGap?.name ?: "none"} clickQuietChurn=${d.clickQuietChurn?.name ?: "none"}" +
                        " typePrepareReason=${d.typePrepareReason?.name ?: "none"} typePrepareStage=${d.typePrepareStage?.name ?: "none"}" +
                        " typePrepareProgress=${d.typePrepareProgress?.name ?: "none"} typeRunner=${d.typeRunner?.name ?: "none"}" +
                        " typeAction=${d.typeAction?.name ?: "none"} typePostRead=${d.typePostRead?.name ?: "none"}" +
                        " typePostReadReason=${d.typePostReadReason?.name ?: "none"} typePostReadStage=${d.typePostReadStage?.name ?: "none"}" +
                        " typePostReproof=${d.typePostReproof?.name ?: "none"} typePostReadback=${d.typePostReadback?.name ?: "none"}" +
                        " typePostTerminal=${d.typePostTerminal?.name ?: "none"} typePostRetryEntered=${d.typePostRetryEntered}" +
                        " typeQuietEntered=${d.typeQuietEntered} typeQuietState=${d.typeQuietState?.name ?: "none"}" +
                        " typeQuietElapsed=${d.typeQuietElapsed?.name ?: "none"} typeQuietGap=${d.typeQuietGap?.name ?: "none"} typeQuietChurn=${d.typeQuietChurn?.name ?: "none"}" +
                        " leasePhase=${d.lease?.phase?.name ?: "none"} leaseEvent=${d.lease?.lastEvent?.name ?: "none"}" +
                        " leaseDenial=${d.lease?.lastDenial?.name ?: "none"} leaseDirty=${d.lease?.dirty ?: false}" +
                        " leaseRevoked=${d.lease?.revoked ?: false} leaseWindowRelation=${d.lease?.eventWindowRelation?.name ?: "none"}" +
                        " overlayShowQueued=${d.overlay.showQueued} overlayShowExecuted=${d.overlay.showExecuted}" +
                        " overlayWindowAdded=${d.overlay.windowAdded} overlayBackgroundQueued=${d.overlay.backgroundQueued}" +
                        " overlayBackgroundExecuted=${d.overlay.backgroundExecuted} overlayVisible=${d.overlay.visibilityVisible}" +
                        " overlayGone=${d.overlay.visibilityGone}" +
                        " eventOverlayAvailable=${d.lease?.overlayAtEvent != null}" +
                        " eventOverlayShowQueued=${d.lease?.overlayAtEvent?.showQueued ?: false}" +
                        " eventOverlayShowExecuted=${d.lease?.overlayAtEvent?.showExecuted ?: false}" +
                        " eventOverlayWindowAdded=${d.lease?.overlayAtEvent?.windowAdded ?: false}" +
                        " eventOverlayBackgroundQueued=${d.lease?.overlayAtEvent?.backgroundQueued ?: false}" +
                        " eventOverlayBackgroundExecuted=${d.lease?.overlayAtEvent?.backgroundExecuted ?: false}" +
                        " eventOverlayVisible=${d.lease?.overlayAtEvent?.visibilityVisible ?: false}" +
                        " eventOverlayGone=${d.lease?.overlayAtEvent?.visibilityGone ?: false}" +
                        " terminal=${d.terminal?.name ?: "none"}" +
                        " exceptionAt=${d.exceptionAt?.name ?: "none"}"
                inst.sendStatus(2, Bundle().apply { putString("local_search_mission_diag_failure", facts) })
            }
            throw failure
        } finally {
            try {
                if (modifiedService) {
                    if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services ''")
                    when (originalEnabled) {
                        "0", "1" -> shell("settings put secure accessibility_enabled $originalEnabled")
                        "" -> shell("settings put secure accessibility_enabled ''")
                        "null" -> shell("settings delete secure accessibility_enabled")
                    }
                    await("Ordinary service did not disconnect") {
                        SilentExecAccessibilityService.get() == null &&
                            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).isEmpty()
                    }
                    check(shell("settings get secure enabled_accessibility_services") == originalServices &&
                        shell("settings get secure accessibility_enabled") == originalEnabled)
                }
            } finally {
                ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            }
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
