package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.app.Application
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewTreeObserver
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
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.ExplicitAppIdentityResult
import com.silentexec.android.exec.ExplicitLocalSearchEntryParser
import com.silentexec.android.exec.ExplicitLocalSearchMission
import com.silentexec.android.exec.LocalLauncherLookup
import com.silentexec.android.exec.LocalLauncherLookupRequest
import com.silentexec.android.exec.LocalSearchEntryCustody
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictGenericDetailedResult
import com.silentexec.android.exec.StrictGenericSearchEntryMarker
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.LocalLauncherConfirmationScope
import com.silentexec.android.ui.LocalSearchEntryConfirmation
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Test

/**
 * Actual detached mission, actual strict observer/direct actions and durable
 * TaskStateStore, only on disposable offline own APKs. The test-owned dialog
 * and synthetic exact draft/owner fence are NOT production Main search consent
 * or a claim that ordinary composer Send is wired to this mission.
 */
class LocalSearchMissionActualFixtureTest {
    private enum class HostSetupIssue {
        CANDIDATE_MISSING, DESTROYED, FINISHING, NOT_RESUMED, NOT_FOCUSED, RUNTIME_DENIED,
        LOCALE_MISMATCH, OWN_READINESS_SHEET, OTHER_OWN_SHEET, TOP_HOST_MISSING, ROOT_HOST_MISSING,
        NORMAL_HOME_UNPROVEN, SYSTEM_ERROR_FOCUS, DEVICE_LOCKED, DISPLAY_NOT_INTERACTIVE,
        NON_APP_ACTIVE, OWN_RECOVERY_ATTEMPTED, OWNER_PROOF_UNSTABLE
    }

    @Test fun exactLaunchSearchAndTypeThenNoNavigationRetainsReview() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("localSearchMissionFixture") == "true")
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        check(host == "com.silentexec.android.debug" && fixture == host + ".test" &&
            Application.getProcessName() == host)
        val component = ComponentName(fixture, "com.silentexec.android.LocalSearchMissionSyntheticActivity")
        val serviceComponent = ComponentName(host, SilentExecAccessibilityService::class.java.name)
        val fixtureLabel = "Fixture Catalog"
        val expectedText = "fixture query"
        val exactDraft = "open $fixture and enter $expectedText in search"
        val request = (ExplicitLocalSearchEntryParser.parse(exactDraft) as? ExplicitLocalSearchEntryParser.Result.Candidate)
            ?.request ?: error("Exact fixture parser did not recognize local search")
        check(request.literalQuery == expectedText && request.launchGoal == "open $fixture")
        val lookupRequest = LocalLauncherLookupRequest(request.launchGoal, offline = true, interactive = true,
            fastEnabled = true, freshUserSend = true, localLookupApproved = true)
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val originalFlags = ui.serviceInfo.flags
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val settings = AppSettings(ctx)
        val oldSource = settings.inferenceSource
        val oldMode = settings.executionMode
        val oldFast = settings.fastRouterEnabled
        val oldModel = settings.activeModelFile
        val oldReady = settings.onboardingReadinessShown
        val missingModel = "ci-missing-local-search-" + java.util.UUID.randomUUID() + ".gguf"
        val modelFile = OnDeviceLlamaEngine.resolveCanonicalModelFile(ctx, missingModel)
        check(!modelFile.exists())
        var modifiedService = false
        var currentActivity: MainActivity? = null

        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("local_search_mission_fixture", value) })
        fun await(label: String, timeout: Long = 15_000L, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < end) {
                if (predicate()) return
                SystemClock.sleep(50)
            }
            error(label)
        }
        fun offline() {
            check(network.activeNetwork == null)
            check(shell("settings get global airplane_mode_on") == "1")
            check(shell("settings get global mobile_data") == "0")
            check(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            val defaults = shell("dumpsys connectivity").lineSequence().map(String::trim)
                .filter { it.startsWith("Active default network:") }.toList()
            check(defaults.size == 1 && defaults.single() in listOf("Active default network: none", "Active default network: null"))
        }
        fun boundComponents(): List<ComponentName?> = manager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map {
                it.resolveInfo?.serviceInfo?.let { info -> ComponentName(info.packageName, info.name) }
            }
        fun noOrdinaryService(): Boolean =
            shell("settings get secure enabled_accessibility_services") in listOf("", "null") &&
                SilentExecAccessibilityService.get() == null && boundComponents().isEmpty()
        fun exactServiceBound(service: SilentExecAccessibilityService): Boolean =
            SilentExecAccessibilityService.get() === service && boundComponents() == listOf(serviceComponent) &&
                shell("settings get secure accessibility_enabled") == "1" &&
                ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")) == serviceComponent
        fun activeRoot(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?, expected: String): AccessibilityNodeInfo? {
            val all = windows.orEmpty()
            if (root == null || all.size > 64 || root.packageName?.toString() != expected) return null
            val active = all.singleOrNull { it.isActive } ?: return null
            if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION || root.windowId != active.id) return null
            val windowRoot = active.root ?: return null
            return root.takeIf { windowRoot == root && windowRoot.packageName?.toString() == expected &&
                windowRoot.windowId == active.id }
        }
        fun uiRoot(expected: String) = activeRoot(ui.windows, ui.rootInActiveWindow, expected)
        fun serviceRoot(service: SilentExecAccessibilityService, expected: String) =
            activeRoot(service.windows, service.rootInActiveWindow, expected)
        fun nodes(root: AccessibilityNodeInfo, expected: String): List<AccessibilityNodeInfo> {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val visible = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                check(++visited <= 512 && node.packageName?.toString() == expected &&
                    node.windowId == root.windowId && !node.isPassword)
                if (node.isVisibleToUser) visible.add(node)
                for (i in 0 until node.childCount) queue.add(checkNotNull(node.getChild(i)))
            }
            return visible
        }
        fun topResumed(target: ComponentName): Boolean =
            shell("dumpsys activity activities").lineSequence().any { line ->
                (line.contains("topResumedActivity") || line.contains("mResumedActivity")) &&
                    line.split(Regex("\\s+")).any { it == target.flattenToString() || it == target.flattenToShortString() }
            }
        fun freshStore() = check(TaskStateStore.load(ctx) == null && TaskStateStore.cleanupRetry(ctx) == null &&
            TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.EMPTY &&
            !TaskStateStore.strictGenericReviewRequired(ctx))
        data class Counters(val starts: Int, val invalid: Int, val clicks: Int, val text: Int, val exact: Int, val submits: Int)
        val empty = Counters(0, 0, 0, 0, 0, 0)
        val filled = Counters(1, 0, 1, 1, 1, 0)
        val partial = Counters(2, 0, 2, 1, 1, 0)
        val fixtureUid = ctx.packageManager.getApplicationInfo(fixture, 0).uid
        check(fixtureUid != Process.myUid() && UserHandle.getUserHandleForUid(fixtureUid) == Process.myUserHandle())
        fun counter(): Counters {
            val uri = Uri.parse("content://$fixture.local_search_mission_fixture/counter")
            val cursor = checkNotNull(ctx.contentResolver.query(uri, null, null, null, null))
            cursor.use {
                check(it.columnNames.toList() == listOf("initialized", "starts", "invalid", "clicks",
                    "text_changes", "exact_text", "submits", "owner_uid"))
                check(it.count == 1 && it.moveToFirst())
                for (i in 0..7) check(it.getType(i) == Cursor.FIELD_TYPE_INTEGER)
                val initialized = it.getInt(0)
                val values = Counters(it.getInt(1), it.getInt(2), it.getInt(3), it.getInt(4), it.getInt(5), it.getInt(6))
                check(it.getInt(7) == fixtureUid && !it.moveToNext() && initialized in 0..1)
                if (initialized == 0) check(values == empty) else check(values.starts >= 1)
                return values
            }
        }
        fun markerValue(c: Counters) = "Fixture starts=${c.starts} invalid=${c.invalid} search=${c.clicks}" +
            " text=${c.text} exact=${c.exact} submit=${c.submits}"
        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier(key, "id", fixture).also { check(it != 0) })
        fun fixtureState(root: AccessibilityNodeInfo?, expected: Counters, input: Boolean): Int? = runCatching {
            root ?: return@runCatching null
            val visible = nodes(root, fixture)
            val marker = visible.singleOrNull { it.viewIdResourceName == fixtureId("local_search_mission_marker") }
                ?: return@runCatching null
            if (marker.text?.toString() != markerValue(expected) || Rect().also(marker::getBoundsInScreen).isEmpty)
                return@runCatching null
            val buttons = visible.filter { it.viewIdResourceName == fixtureId("search_button") }
            val fields = visible.filter { it.viewIdResourceName == fixtureId("search_input") }
            val control = if (input) {
                if (buttons.isNotEmpty()) return@runCatching null
                val field = fields.singleOrNull() ?: return@runCatching null
                if (!field.isEnabled || !field.isEditable || field.text?.toString() != expectedText)
                    return@runCatching null
                field
            } else {
                if (fields.isNotEmpty()) return@runCatching null
                val button = buttons.singleOrNull() ?: return@runCatching null
                if (!button.isClickable || !button.isEnabled || button.text?.toString() != "Search") return@runCatching null
                button
            }
            if (Rect().also(control::getBoundsInScreen).isEmpty) return@runCatching null
            root.windowId
        }.getOrNull()
        fun awaitFixture(service: SilentExecAccessibilityService, expected: Counters, input: Boolean) {
            var previous = -1
            var since = 0L
            await("Exact owned native fixture final state unavailable") {
                val u = fixtureState(uiRoot(fixture), expected, input)
                val v = fixtureState(serviceRoot(service, fixture), expected, input)
                if (u == null || u != v) { previous = -1; false }
                else if (u != previous) { previous = u; since = SystemClock.uptimeMillis(); false }
                else SystemClock.uptimeMillis() - since >= 250L
            }
            check(topResumed(component) && counter() == expected && exactServiceBound(service))
        }
        fun owner(recoverInitial: Boolean = false): MainActivity {
            val hostComponent = ComponentName(host, MainActivity::class.java.name)
            val normalLauncher = "com.google.android.apps.nexuslauncher"
            data class Probe(val candidate: MainActivity?, val issues: Set<HostSetupIssue>) {
                val ready get() = candidate != null && issues.isEmpty()
            }
            fun probe(): Probe {
                var result: Probe? = null
                inst.runOnMainSync {
                    val candidate = MainActivity.activeInstance
                    val issues = mutableSetOf<HostSetupIssue>()
                    if (candidate == null) issues.add(HostSetupIssue.CANDIDATE_MISSING)
                    if (candidate?.isDestroyed == true) issues.add(HostSetupIssue.DESTROYED)
                    if (candidate?.isFinishing == true) issues.add(HostSetupIssue.FINISHING)
                    val resumed = candidate != null && ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED).contains(candidate)
                    if (!resumed) issues.add(HostSetupIssue.NOT_RESUMED)
                    if (candidate?.hasWindowFocus() != true) issues.add(HostSetupIssue.NOT_FOCUSED)
                    if (candidate?.resources?.configuration?.locales?.get(0)?.language != "en")
                        issues.add(HostSetupIssue.LOCALE_MISMATCH)
                    val vm = if (candidate != null && resumed && !candidate.isDestroyed && !candidate.isFinishing)
                        ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java] else null
                    if (vm?.hasRuntimeAdmission() != true) issues.add(HostSetupIssue.RUNTIME_DENIED)
                    if (vm?.uiState?.showPermissionsHub == true) issues.add(HostSetupIssue.OWN_READINESS_SHEET)
                    if (vm?.uiState?.showEngineSwitcherSheet == true || vm?.uiState?.activeTakeOverPrompt != null)
                        issues.add(HostSetupIssue.OTHER_OWN_SHEET)
                    result = Probe(candidate, issues)
                }
                return checkNotNull(result)
            }
            fun exactTopPackage(expected: String): Boolean {
                val lines = shell("dumpsys activity activities").lineSequence().filter {
                    it.contains("topResumedActivity") || it.contains("mResumedActivity")
                }
                val packages = lines.flatMap { line ->
                    Regex("(?:^|\\s)([a-zA-Z0-9_.]+)/[^\\s}]+").findAll(line).map { it.groupValues[1] }
                }.toList()
                return packages.isNotEmpty() && packages.all { it == expected }
            }
            fun ownNormalHomeRoot(): Boolean {
                val root = uiRoot(normalLauncher) ?: return false
                return root.isVisibleToUser && root.childCount > 0
            }
            fun focusLines(dump: String): List<String> = dump.lineSequence().map(String::trim)
                .filter { it.startsWith("mCurrentFocus=") }.toList()
            fun hasErrorFocus(dump: String): Boolean = dump.lineSequence().any { line ->
                (line.contains("mCurrentFocus") || line.contains("mFocusedApp")) &&
                    (line.contains("Application Not Responding:") || line.contains("Application Error:"))
            }
            fun normalFocus(dump: String): Boolean {
                val focus = focusLines(dump).singleOrNull() ?: return false
                return !hasErrorFocus(dump) &&
                    Regex("^mCurrentFocus=Window\\{[^}]*\\s" + Regex.escape(normalLauncher) + "/[^\\s}]+\\s*\\}$").matches(focus)
            }
            fun unlocked(): Boolean = ctx.getSystemService(android.app.KeyguardManager::class.java)?.isDeviceLocked == false
            fun interactive(): Boolean = ctx.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true
            fun exactNormalHome(): Boolean {
                val full = shell("dumpsys window")
                val displays = shell("dumpsys window displays")
                return unlocked() && interactive() && normalFocus(full) && normalFocus(displays) &&
                    exactTopPackage(normalLauncher) && ownNormalHomeRoot()
            }
            val started = SystemClock.uptimeMillis()
            val deadline = started + 15_000L
            var last = probe()
            var lastRecoveryCheck = started
            var recovered = false
            while (SystemClock.uptimeMillis() < deadline) {
                last = probe()
                if (last.ready && topResumed(hostComponent) && uiRoot(host) != null) {
                    // Never return an old locale instance or a stale owner
                    // after the independent Android foreground read.
                    val verified = probe()
                    if (verified.ready && verified.candidate === last.candidate &&
                        SystemClock.uptimeMillis() < deadline) return checkNotNull(verified.candidate)
                }
                val now = SystemClock.uptimeMillis()
                val noHostOwner = last.issues.any { it in setOf(HostSetupIssue.CANDIDATE_MISSING,
                    HostSetupIssue.DESTROYED, HostSetupIssue.FINISHING, HostSetupIssue.NOT_RESUMED) }
                if (recoverInitial && !recovered && noHostOwner && now - started >= 3_000L &&
                    now - lastRecoveryCheck >= 1_000L && deadline - now >= 2_000L) {
                    lastRecoveryCheck = now
                    if (exactNormalHome() && counter() == empty && noOrdinaryService() &&
                        TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.EMPTY) {
                        // Revalidate the precise same normal launcher before
                        // the one test-only own-host reassertion. No popup
                        // dismissal, fixture start, or external app action.
                        val current = probe()
                        val stillNoHost = current.issues.any { it in setOf(HostSetupIssue.CANDIDATE_MISSING,
                            HostSetupIssue.DESTROYED, HostSetupIssue.FINISHING, HostSetupIssue.NOT_RESUMED) }
                        if (stillNoHost && exactNormalHome() && SystemClock.uptimeMillis() < deadline) {
                            recovered = true
                            shell("am start --activity-reorder-to-front -n " + hostComponent.flattenToString())
                        }
                    }
                }
                SystemClock.sleep(50)
            }
            last = probe()
            val issues = last.issues.toMutableSet()
            if (!topResumed(hostComponent)) issues.add(HostSetupIssue.TOP_HOST_MISSING)
            if (uiRoot(host) == null) issues.add(HostSetupIssue.ROOT_HOST_MISSING)
            if (!exactNormalHome()) issues.add(HostSetupIssue.NORMAL_HOME_UNPROVEN)
            if (hasErrorFocus(shell("dumpsys window"))) issues.add(HostSetupIssue.SYSTEM_ERROR_FOCUS)
            if (!unlocked()) issues.add(HostSetupIssue.DEVICE_LOCKED)
            if (!interactive()) issues.add(HostSetupIssue.DISPLAY_NOT_INTERACTIVE)
            if (ui.windows.any { it.isActive && it.type != AccessibilityWindowInfo.TYPE_APPLICATION })
                issues.add(HostSetupIssue.NON_APP_ACTIVE)
            if (recovered) issues.add(HostSetupIssue.OWN_RECOVERY_ATTEMPTED)
            if (issues.isEmpty()) issues.add(HostSetupIssue.OWNER_PROOF_UNSTABLE)
            error("Actual focused host Activity unavailable: " + issues.joinToString("|") { it.name })
        }
        fun noModelWork(activity: MainActivity) {
            inst.runOnMainSync {
                val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                check(vm.hasRuntimeAdmission() && !vm.uiState.isRunning && vm.activeEngine == null &&
                    vm.activeAgentJob == null && !vm.agentModelWork.hasOutstandingWork() &&
                    !vm.llamaEngine.isLoaded() && !vm.liteRtLmRuntime.isLoaded())
            }
            check(!modelFile.exists() && CrashDiagnosticStore.getEvents().none {
                it.category in setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "LLAMA_INFER", "AGENT_ADMISSION", "AGENT_OUTPUT")
            })
        }
        fun tapOwnDialogPositive(label: String, statement: String) {
            var match: AccessibilityNodeInfo? = null
            await("Actual test-owned search dialog not visible", 5_000L) {
                val root = uiRoot(host) ?: return@await false
                val visible = nodes(root, host)
                val body = visible.any { it.text?.toString()?.contains(statement) == true }
                val named = visible.filter { it.text?.toString() == label && it.isClickable && it.isEnabled }
                match = if (body) named.singleOrNull() else null
                match != null
            }
            val node = checkNotNull(match)
            val root = checkNotNull(uiRoot(host))
            check(node.refresh() && node.windowId == root.windowId && node.packageName?.toString() == host &&
                node.text?.toString() == label && node.isVisibleToUser && node.isEnabled && node.isClickable)
            val bounds = Rect().also(node::getBoundsInScreen)
            check(!bounds.isEmpty && Rect().also(root::getBoundsInScreen).contains(bounds))
            val downAt = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(ui.injectInputEvent(event, true))
                } finally { event.recycle() }
                if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(45)
            }
        }

        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        check(originalServices in listOf("", "null") && originalEnabled in listOf("", "null", "0", "1"))
        try {
            offline()
            check(noOrdinaryService())
            freshStore()
            check(counter() == empty && !topResumed(component))
            val launchers = ctx.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER).setPackage(fixture), 0)
            val launcher = checkNotNull(launchers.single().activityInfo)
            check(ComponentName(launcher.packageName, launcher.name) == component && launcher.exported &&
                launcher.enabled && launcher.permission.isNullOrBlank() &&
                launcher.loadLabel(ctx.packageManager).toString() == fixtureLabel)
            val serviceInfo = ctx.packageManager.getServiceInfo(serviceComponent, 0)
            check(serviceInfo.enabled && !serviceInfo.exported && serviceInfo.processName == host &&
                serviceInfo.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE")
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            settings.onboardingReadinessShown = true
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.fastRouterEnabled = true
            settings.activeModelFile = missingModel
            withFixtureLocale(inst, "en") {
                currentActivity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                val initial = owner(recoverInitial = true)
                currentActivity = initial
                await("Host history unavailable") {
                    var ready = false
                    inst.runOnMainSync {
                        val vm = ViewModelProvider(initial)[SilentExecSessionViewModel::class.java]
                        ready = vm.chatState.historyLoaded && !vm.chatState.requiresComposerModeReview
                    }
                    ready
                }
                inst.runOnMainSync { CrashDiagnosticStore.clearEvents() }
                noModelWork(initial)
                modifiedService = true
                shell("settings put secure enabled_accessibility_services " + serviceComponent.flattenToString())
                shell("settings put secure accessibility_enabled 1")
                await("Exact production service unavailable", 30_000L) {
                    SilentExecAccessibilityService.get()?.let(::exactServiceBound) == true
                }
                val service = checkNotNull(SilentExecAccessibilityService.get())
                check(counter() == empty && !topResumed(component))
                freshStore()
                mark("actual_mission_exact_launcher_service_zero_prelaunch")

                fun runMission(activity: MainActivity, before: Counters, expectedOutcome: LocalSearchEntryCustody.Outcome,
                               expectedCounter: Counters): PersistedTaskState {
                    freshStore()
                    check(counter() == before && exactServiceBound(service))
                    offline()
                    noModelWork(activity)
                    val selected = LocalLauncherLookup.forApplication(ctx).resolve(lookupRequest) as?
                        ExplicitAppIdentityResult.Candidate ?: error("Exact real local launcher unavailable")
                    check(selected.identity.packageName == fixture && selected.identity.activityName == component.className)
                    val stamp = checkNotNull(AndroidExplicitAppLaunchDriver.captureReviewStamp(ctx, lookupRequest, selected.identity))
                    @Suppress("DEPRECATION")
                    val packageInfo = ctx.packageManager.getPackageInfo(fixture, PackageManager.GET_SIGNING_CERTIFICATES)
                    val signers = checkNotNull(packageInfo.signingInfo).apkContentsSigners.map { sig ->
                        MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                            .joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
                    }.distinct().sorted().joinToString(",")
                    check(stamp.valid() && stamp.identity == selected.identity && stamp.uid == fixtureUid &&
                        stamp.displayedLabel == fixtureLabel && stamp.currentSignerSha256Set == signers &&
                        signers.isNotBlank())
                    val focus = AtomicBoolean(false)
                    lateinit var listener: ViewTreeObserver.OnWindowFocusChangeListener
                    lateinit var scope: LocalLauncherConfirmationScope
                    val ownerCurrent = AtomicBoolean(true)
                    val published = AtomicBoolean(false)
                    val stopped = AtomicBoolean(false)
                    val engineLock = Any()
                    var dialog: AlertDialog? = null
                    inst.runOnMainSync {
                        val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        check(MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                            !activity.isDestroyed && !activity.isFinishing &&
                            vm.chatState.historyLoaded && !vm.uiState.isRunning && vm.hasRuntimeAdmission() &&
                            vm.activeEngine == null && vm.activeAgentJob == null && vm.chatState.pendingAttachments.isEmpty())
                        focus.set(activity.hasWindowFocus())
                        listener = ViewTreeObserver.OnWindowFocusChangeListener { focus.set(it) }
                        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                        // Deliberately test-owned draft/intent context, not Main
                        // composer Send. Actual owner, idle runtime, service,
                        // source, store and focus are independently established.
                        scope = LocalLauncherConfirmationScope(activity, vm.chatState.activeSessionId, exactDraft,
                            settings.inferenceSource, settings.executionMode, settings.fastRouterEnabled,
                            currentOwner = true, resumed = true, agentMode = true, historyReady = true,
                            composerModeReviewed = true, attachmentsEmpty = true, runtimeIdle = true,
                            checkpoint = LocalLauncherConfirmationScope.Checkpoint.EMPTY, serviceConnected = true)
                    }
                    val watched = AtomicReference<PersistedTaskState?>(null)
                    val mismatch = AtomicBoolean(false)
                    val monitorRun = AtomicBoolean(false)
                    var monitor: Thread? = null
                    try {
                        val confirmation = checkNotNull(LocalSearchEntryConfirmation.begin(scope, request, stamp,
                            host, focus.get(), SystemClock.elapsedRealtime()))
                        val review = checkNotNull(confirmation.reviewText(false))
                        check(review.body.contains(expectedText) && review.body.contains(fixture) &&
                            review.body.contains(component.className) && review.body.contains("will not issue a submit"))
                        val approved = AtomicBoolean(false)
                        val dismissed = AtomicBoolean(false)
                        inst.runOnMainSync {
                            val own = AlertDialog.Builder(activity).setTitle(review.title).setMessage(review.body)
                                .setPositiveButton(review.positive, null).setNegativeButton("Cancel", null).create()
                            dialog = own
                            own.setOnDismissListener {
                                dismissed.set(confirmation.onDialogDismissed(SystemClock.elapsedRealtime()))
                            }
                            own.show()
                            val button = own.getButton(AlertDialog.BUTTON_POSITIVE)
                            button.setAllCaps(false)
                            button.setOnClickListener {
                                approved.set(confirmation.approve(scope,
                                    own.isShowing && own.window?.decorView?.hasWindowFocus() == true &&
                                        MainActivity.activeInstance === activity && SilentExecAccessibilityService.get() === service,
                                    SystemClock.elapsedRealtime()))
                                own.dismiss()
                            }
                        }
                        tapOwnDialogPositive(review.positive, "will not issue a submit")
                        await("Actual exact fixture approval did not return host focus", 2_000L) {
                            approved.get() && dismissed.get() && focus.get() && uiRoot(host) != null
                        }
                        check(counter() == before)
                        val freshStamp = AndroidExplicitAppLaunchDriver.captureReviewStamp(ctx, lookupRequest, selected.identity)
                        check(freshStamp == stamp)
                        val consumed = confirmation.consumeAfterDismiss(scope, focus.get(), freshStamp, SystemClock.elapsedRealtime())
                            as? LocalSearchEntryConfirmation.AfterDismiss.Consumed ?: error("Exact fixture search consent not consumed")
                        val diagnosticPath = mutableListOf<ExplicitLocalSearchMission.Diagnostic>()
                        var diagnosticOverflow = false
                        val mission = ExplicitLocalSearchMission(ctx, consumed.entry, engineLock,
                            currentStartScope = {
                                scope.takeIf { ownerCurrent.get() && focus.get() &&
                                    MainActivity.activeInstance === activity && SilentExecAccessibilityService.get() === service }
                            }, ownerCurrent = {
                                ownerCurrent.get() && published.get() && MainActivity.activeInstance === activity &&
                                    SilentExecAccessibilityService.get() === service
                            }, hostOwnedAndFocused = {
                                ownerCurrent.get() && focus.get() && MainActivity.activeInstance === activity
                            }, externallyStopped = stopped::get, stageObserver = { event ->
                                if (diagnosticPath.size < 64) diagnosticPath.add(event) else diagnosticOverflow = true
                            })
                        monitorRun.set(true)
                        monitor = Thread {
                            while (monitorRun.get()) {
                                val observed = runCatching { TaskStateStore.load(ctx) }.getOrElse {
                                    mismatch.set(true); null
                                }
                                if (observed != null) {
                                    if (!observed.isStrictGenericReviewOnly()) mismatch.set(true)
                                    val old = watched.get()
                                    if (old == null) watched.compareAndSet(null, observed)
                                    else if (old != observed) mismatch.set(true)
                                }
                                SystemClock.sleep(20)
                            }
                        }.apply { name = "fixture-review-readback"; start() }
                        freshStore()
                        inst.runOnMainSync {
                            val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                            check(MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                                !vm.uiState.isRunning && vm.activeEngine == null && vm.activeAgentJob == null &&
                                vm.hasRuntimeAdmission())
                            synchronized(engineLock) {
                                check(mission.admitStart())
                                published.set(true)
                            }
                        }
                        val runStarted = System.nanoTime()
                        val outcome = mission.run()
                        val runElapsedMs = (System.nanoTime() - runStarted) / 1_000_000L
                        monitorRun.set(false)
                        monitor?.join(2_000L)
                        check(monitor?.isAlive == false)
                        val counts = counter()
                        val retained = TaskStateStore.load(ctx)
                        val observed = watched.get()
                        inst.sendStatus(2, Bundle().apply {
                            putString("local_search_mission_outcome",
                                "outcome=${outcome.name} expected=${expectedOutcome.name} observedMarkerDuringRun=${observed != null}" +
                                " stableMarker=${!mismatch.get()} expectedCounters=${counts == expectedCounter}" +
                                " retainedReview=${retained?.isStrictGenericReviewOnly() == true} runElapsedMs=$runElapsedMs")
                        })
                        if (outcome != expectedOutcome || counts != expectedCounter || mismatch.get() ||
                            observed?.isStrictGenericReviewOnly() != true) {
                            // Fixed enum path recorded during the ORIGINAL mission;
                            // no query, identity, node, raw screen or replay.
                            inst.sendStatus(2, Bundle().apply {
                                putString("local_search_mission_stage_path", "overflow=$diagnosticOverflow path=" +
                                    diagnosticPath.joinToString("|") { event ->
                                        listOf(event.stage.name, event.state.name, event.denial?.name ?: "none",
                                            event.observationStage?.name ?: "none", event.launchOutcome?.name ?: "none",
                                            event.directEffect?.name ?: "none", event.custodyOutcome?.name ?: "none",
                                            event.directDiagnostic?.name ?: "none").joinToString(":")
                                    })
                            })
                            // This is failure diagnosis only. A later snapshot
                            // must never turn an unverified mission into success.
                            // No admission, action, recovery or replay occurs.
                            fun syntheticCounters(value: Counters) =
                                "starts=${value.starts} invalid=${value.invalid} search=${value.clicks}" +
                                    " text=${value.text} exact=${value.exact} submit=${value.submits}"
                            fun counterFacts(root: AccessibilityNodeInfo?, value: Counters): String = runCatching {
                                root ?: return@runCatching "ownedActive=false"
                                val visible = nodes(root, fixture)
                                val marker = visible.singleOrNull {
                                    it.viewIdResourceName == fixtureId("local_search_mission_marker")
                                }
                                val buttons = visible.filter { it.viewIdResourceName == fixtureId("search_button") }
                                val fields = visible.filter { it.viewIdResourceName == fixtureId("search_input") }
                                val button = buttons.singleOrNull()
                                val field = fields.singleOrNull()
                                "ownedActive=true markerExact=${marker?.text?.toString() == markerValue(value)}" +
                                    " buttonCount=${buttons.size} buttonEnabled=${button?.isEnabled == true}" +
                                    " buttonExact=${button?.text?.toString() == "Search"}" +
                                    " fieldCount=${fields.size} fieldEnabled=${field?.isEnabled == true}" +
                                    " fieldEditable=${field?.isEditable == true} fieldBlank=${field != null &&
                                        field.text.isNullOrBlank() && field.hintText.isNullOrBlank()}" +
                                    " fieldExact=${field?.text?.toString() == expectedText}"
                            }.getOrDefault("fixtureFactsUnavailable=true")
                            fun sampleFailure(whenRead: String, value: Counters) {
                                val u = runCatching { uiRoot(fixture) }.getOrNull()
                                val v = runCatching { serviceRoot(service, fixture) }.getOrNull()
                                val top = runCatching { topResumed(component) }.getOrDefault(false)
                                val hostActive = runCatching { uiRoot(host) != null }.getOrDefault(false)
                                val exactBound = runCatching { exactServiceBound(service) }.getOrDefault(false)
                                inst.sendStatus(2, Bundle().apply {
                                    putString("local_search_mission_failure_counters",
                                        "when=$whenRead ${syntheticCounters(value)} fixtureResumed=$top hostActive=$hostActive" +
                                            " sameOwnedWindow=${u != null && v != null && u.windowId == v.windowId}" +
                                            " serviceBound=$exactBound ownerExact=${MainActivity.activeInstance === activity}" +
                                            " hostFocus=${focus.get()} published=${published.get()} externallyStopped=${stopped.get()}" +
                                            " UIA[${counterFacts(u, value)}] Service[${counterFacts(v, value)}]")
                                })
                            }
                            sampleFailure("immediate", counts)
                            SystemClock.sleep(250)
                            val laterCounts = runCatching { counter() }.getOrNull()
                            if (laterCounts != null) sampleFailure("later_read", laterCounts)
                            else inst.sendStatus(2, Bundle().apply {
                                putString("local_search_mission_failure_counters", "when=later_read counterUnavailable=true")
                            })
                            val recheckedStamp = runCatching {
                                AndroidExplicitAppLaunchDriver.captureReviewStamp(ctx, lookupRequest, selected.identity) == stamp
                            }.getOrDefault(false)
                            val observation = runCatching {
                                val u = uiRoot(fixture)
                                val v = serviceRoot(service, fixture)
                                if (u == null || v == null || u.windowId != v.windowId || !exactServiceBound(service))
                                    return@runCatching "observationSkipped=true ownedExactWindow=false"
                                when (val fresh = service.observeStrictGenericDetailed("open search input")) {
                                    is StrictGenericDetailedResult.Unavailable ->
                                        "ready=false reason=${fresh.result.reason.name} stage=${fresh.result.stage?.name ?: "none"}"
                                    is StrictGenericDetailedResult.Ready<*> -> {
                                        val owned = fresh.planningWindow.packageName == fixture &&
                                            fresh.planningWindow.windowId == u.windowId
                                        if (!owned) return@runCatching "ready=true ownedExactWindow=false"
                                        val searchCandidates = fresh.planningWindow.elements.count {
                                            StrictGenericSearchEntryMarker.prepare(
                                                StrictGenericSearchEntryMarker.SearchScope(fixture), fresh, it.index) != null
                                        }
                                        val field = fresh.preDedupBindings.singleOrNull {
                                            it.rawSnapshot.resourceId == fixtureId("search_input")
                                        }
                                        "ready=true ownedExactWindow=true markerCandidates=$searchCandidates" +
                                            " fieldOffered=${field != null && fresh.offeredSourceIds.values.count {
                                                it == field.sourceId } == 1}" +
                                            " fieldEditable=${field?.rawSnapshot?.isEditable == true}" +
                                            " fieldBlank=${field != null && field.rawSnapshot.text.isBlank()}" +
                                            " fieldExact=${field?.rawSnapshot?.text == expectedText}"
                                    }
                                }
                            }.getOrDefault("observationUnavailable=true")
                            inst.sendStatus(2, Bundle().apply {
                                putString("local_search_mission_failure_observation",
                                    "stampCurrent=$recheckedStamp $observation")
                            })
                        }
                        check(outcome == expectedOutcome && counts == expectedCounter && !mismatch.get() &&
                            observed != null && observed.isStrictGenericReviewOnly())
                        check(mission.run() == LocalSearchEntryCustody.Outcome.ALREADY_USED)
                        check(!mission.admitStart())
                        if (expectedOutcome == LocalSearchEntryCustody.Outcome.FIELD_FILLED) {
                            check(mission.markCancelledOrReadCommitted() == outcome)
                            freshStore()
                        } else {
                            check(mission.markCancelledOrReadCommitted() == null)
                            check(retained == observed && TaskStateStore.load(ctx) == observed &&
                                TaskStateStore.strictGenericReviewRequired(ctx) &&
                                TaskStateStore.freshLocalLaunchAdmission(ctx) == FreshLocalLaunchAdmission.OCCUPIED)
                        }
                        check(counter() == expectedCounter)
                        return observed
                    } finally {
                        monitorRun.set(false)
                        monitor?.join(2_000L)
                        synchronized(engineLock) { ownerCurrent.set(false); stopped.set(true) }
                        inst.runOnMainSync {
                            dialog?.dismiss()
                            val observer = activity.window.decorView.viewTreeObserver
                            if (observer.isAlive) observer.removeOnWindowFocusChangeListener(listener)
                        }
                    }
                }

                val positiveOwner = owner()
                currentActivity = positiveOwner
                val firstMarker = runMission(positiveOwner, empty, LocalSearchEntryCustody.Outcome.FIELD_FILLED, filled)
                awaitFixture(service, filled, input = true)
                noModelWork(positiveOwner)
                freshStore()
                offline()
                mark("actual_mission_launch_search_type_once_no_submit_review_retired")

                // Return only to own host. Never press anything in the
                // fixture or change its counters between the two missions.
                val launch = shell("am start -W --activity-reorder-to-front -n $host/com.silentexec.android.ui.MainActivity")
                check(launch.lineSequence().any { it.trim() == "Status: ok" })
                val secondOwner = owner()
                currentActivity = secondOwner
                check(counter() == filled)
                val secondMarker = runMission(secondOwner, filled, LocalSearchEntryCustody.Outcome.REVIEW_REQUIRED, partial)
                check(firstMarker != secondMarker)
                awaitFixture(service, partial, input = false)
                noModelWork(secondOwner)
                check(TaskStateStore.load(ctx) == secondMarker && TaskStateStore.strictGenericReviewRequired(ctx))
                offline()
                mark("actual_mission_no_navigation_no_type_exact_review_retained")
                mark("actual_mission_no_model_network_submit_or_replay")
                // Do not retire the negative marker: disposal belongs to the
                // enclosing fresh emulator workflow, not the tested mission.
            }
        } finally {
            try {
                if (modifiedService) {
                    if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services ''")
                    when (originalEnabled) {
                        "0", "1" -> shell("settings put secure accessibility_enabled " + originalEnabled)
                        "" -> shell("settings put secure accessibility_enabled ''")
                        "null" -> shell("settings delete secure accessibility_enabled")
                    }
                    await("Ordinary service did not disconnect") { noOrdinaryService() }
                    check(shell("settings get secure enabled_accessibility_services") == originalServices &&
                        shell("settings get secure accessibility_enabled") == originalEnabled)
                }
            } finally {
                ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
                inst.runOnMainSync { currentActivity?.finish() }
                settings.inferenceSource = oldSource
                settings.executionMode = oldMode
                settings.fastRouterEnabled = oldFast
                settings.activeModelFile = oldModel
                settings.onboardingReadinessShown = oldReady
                offline()
            }
        }
    }
}
