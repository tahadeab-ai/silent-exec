package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.view.KeyEvent
import android.view.WindowInsets
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import kotlinx.coroutines.Job
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictCaptureSession
import com.silentexec.android.exec.StrictCapturePhase
import com.silentexec.android.exec.StrictCaptureReason
import com.silentexec.android.exec.StrictCaptureLifecycleDiagnostic
import com.silentexec.android.exec.StrictCaptureClearDiagnostic
import com.silentexec.android.exec.StrictCaptureIntentDiagnostic
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Real MainActivity capture consent, actual signed synthetic foreground and
 * same-owner UI launcher/Recents return and a distinct synthetic new-work
 * intent. Target transition alone is fixed test-harness setup, not evidence
 * of a product launch. No shell/direct activity-start fallback for a positive
 * launcher or Recents return.
 * No model, action, screenshot, persisted observation or user input.
 */
class StrictForegroundProductFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val alpha = "com.silentexec.fixture.scopedreader.alpha"
    private val beta = "com.silentexec.fixture.scopedreader.beta"
    private lateinit var inst: Instrumentation
    private lateinit var ui: UiAutomation

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        inst.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use {
            val bytes = ByteArray(8193)
            var size = 0
            while (size < bytes.size) {
                val n = it.read(bytes, size, bytes.size - size)
                if (n < 0) break
                if (n == 0) break
                size += n
            }
            check(size <= 8192) { "Fixture shell response exceeded bound" }
            String(bytes, 0, size, Charsets.UTF_8).trim()
        }

    private fun marker(name: String) =
        inst.sendStatus(2, Bundle().apply { putString("scoped_reader_fixture", name) })

    private fun await(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < timeoutMs) {
            if (predicate()) return true
            SystemClock.sleep(100L)
        }
        return false
    }

    private fun exactRoot(pkg: String): AccessibilityNodeInfo? {
        val root = ui.rootInActiveWindow ?: return null
        // Do not inspect children or text for a wrong owner; no inactive fallback.
        if (root.packageName?.toString() != pkg || root.windowId < 0) return null
        if (!root.refresh() || root.packageName?.toString() != pkg || !root.isVisibleToUser) return null
        return root
    }

    private fun verifyOwnedTarget(pkg: String, signer: String) {
        assertTrue("Synthetic target only", pkg == alpha || pkg == beta)
        val pm = inst.targetContext.packageManager
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signing = requireNotNull(info.signingInfo)
        val cert = signing.apkContentsSigners.singleOrNull()
        assertTrue("Exactly one current fixture signer", !signing.hasMultipleSigners() && cert != null)
        val digest = MessageDigest.getInstance("SHA-256").digest(requireNotNull(cert).toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertTrue("Exact job fixture signer", digest == signer)
        @Suppress("DEPRECATION")
        val activity = pm.getActivityInfo(ComponentName(pkg, "$pkg.ScopedFixtureActivity"), 0)
        assertTrue("Exact enabled exported synthetic activity", activity.packageName == pkg &&
            activity.name == "$pkg.ScopedFixtureActivity" && activity.enabled &&
            activity.applicationInfo.enabled && activity.exported && activity.permission.isNullOrEmpty())
    }

    private enum class SetupStartStatus {
        OK, REUSED_TASK_WARNING, REUSED_INSTANCE_WARNING, OTHER_WARNING,
        ERROR, MISSING_OK, MULTIPLE_OK
    }

    private fun startOwnedTarget(pkg: String, signer: String, repeatedAlpha: Boolean = false) {
        require(!repeatedAlpha || pkg == alpha)
        verifyOwnedTarget(pkg, signer)
        // Instrumentation-owned setup only. A repeated alpha needs a fresh
        // task, not a retained root launcher task brought back by Android 12.
        // NEW_TASK + MULTIPLE_TASK are fixed flags for repeat alpha only.
        // No force-stop, clear, retry, arbitrary component or product action.
        val response = when (pkg) {
            alpha -> if (repeatedAlpha) {
                shell("am start -W --user 0 -f 0x18000000 -n com.silentexec.fixture.scopedreader.alpha/.ScopedFixtureActivity")
            } else {
                shell("am start -W --user 0 -n com.silentexec.fixture.scopedreader.alpha/.ScopedFixtureActivity")
            }
            beta -> shell("am start -W --user 0 -n com.silentexec.fixture.scopedreader.beta/.ScopedFixtureActivity")
            else -> error("Not an owned target")
        }
        val lines = response.lines()
        val ok = lines.count { it == "Status: ok" }
        val status = when {
            lines.any { it.startsWith("Error") } -> SetupStartStatus.ERROR
            lines.any { it.startsWith("Warning: Activity not started, its current task has been brought to the front") } ->
                SetupStartStatus.REUSED_TASK_WARNING
            lines.any { it.startsWith("Warning: Activity not started, intent has been delivered to currently running top-most instance") } ->
                SetupStartStatus.REUSED_INSTANCE_WARNING
            lines.any { it.startsWith("Warning") } -> SetupStartStatus.OTHER_WARNING
            ok == 0 -> SetupStartStatus.MISSING_OK
            ok != 1 -> SetupStartStatus.MULTIPLE_OK
            else -> SetupStartStatus.OK
        }
        if (status != SetupStartStatus.OK) {
            // Fixed enum only; never log the shell response or raw UI data.
            inst.sendStatus(2, Bundle().apply { putString("scoped_reader_setup_status", status.name) })
        }
        // Same acceptance as before: exactly one OK, no warning or error.
        assertTrue("Exact setup activity start", status == SetupStartStatus.OK)
        assertTrue("Owned target must become actual active root", await(8_000L) { exactRoot(pkg) != null })
        verifyOwnedTarget(pkg, signer)
    }

    private fun targetNode(pkg: String, id: String): AccessibilityNodeInfo {
        assertTrue(pkg == alpha || pkg == beta)
        assertTrue(id in setOf("first_control", "second_control", "protected_field"))
        val root = requireNotNull(exactRoot(pkg))
        val window = root.windowId
        val rows = root.findAccessibilityNodeInfosByViewId("$pkg:id/$id")
        assertTrue("Exactly one owned fixture node", rows.size == 1)
        val node = rows.single()
        assertTrue("Current exact owned fixture node", node.refresh() && node.packageName?.toString() == pkg &&
            node.windowId == window && node.isVisibleToUser && node.isEnabled &&
            exactRoot(pkg)?.let { it == root && it.windowId == window } == true)
        return node
    }

    private fun unchangedControls(pkg: String) {
        for (id in listOf("first_control", "second_control")) {
            val node = targetNode(pkg, id)
            assertTrue("Actual fixture checkable unchanged", node.isCheckable && !node.isChecked)
        }
    }

    // Read only two exact job handles, not a permit's private state/content.
    private fun ownedJob(host: MainActivity, field: String): Job {
        assertTrue(field == "captureWork" || field == "captureReservation")
        return main {
            MainActivity::class.java.getDeclaredField(field).let {
                it.isAccessible = true
                requireNotNull(it.get(host) as? Job)
            }
        }
    }

    private enum class VisibleCapturePage {
        SELECT, REVIEWING, REVIEW, ARMED, RETURNING_OR_AWAY, RESULT,
        FAILED, FAILED_PROFILE, AGENT, UNKNOWN_OR_AMBIGUOUS
    }

    // Only known fixed semantics are queried on the actual owned host.
    // No raw UI tree, text, captured count, screenshot, or private state output.
    private fun visibleCapturePage(): VisibleCapturePage {
        val queries = listOf(
            Triple(VisibleCapturePage.SELECT, "Review app", false),
            Triple(VisibleCapturePage.REVIEWING, "Checking the selected installed app…", false),
            Triple(VisibleCapturePage.REVIEW, "Start read-only inspection", false),
            Triple(VisibleCapturePage.ARMED, "Switch to the selected app yourself now.", true),
            Triple(VisibleCapturePage.RETURNING_OR_AWAY, "Returning to inspection…", false),
            Triple(VisibleCapturePage.RESULT, "Offered controls observed:", true),
            Triple(VisibleCapturePage.FAILED, "Inspection was unavailable or stopped.", true),
            Triple(VisibleCapturePage.FAILED_PROFILE, "Inspection requires one verified associated profile", true),
            Triple(VisibleCapturePage.AGENT, "Inspect an app (read-only)", false)
        )
        return queries.filter { (_, label, substring) ->
            runCatching {
                compose.onAllNodesWithText(label, substring = substring).fetchSemanticsNodes().size == 1 &&
                    run { compose.onNodeWithText(label, substring = substring).assertIsDisplayed(); true }
            }.getOrDefault(false)
        }.singleOrNull()?.first ?: VisibleCapturePage.UNKNOWN_OR_AMBIGUOUS
    }

    private fun reportCaptureFailure(session: StrictCaptureSession) {
        val snapshot = session.diagnosticSnapshot()
        val visible = visibleCapturePage()
        inst.sendStatus(2, Bundle().apply {
            putString("foreground_capture_redacted",
                "phase=${snapshot.worker.phase.name};reason=${snapshot.worker.reason.name};" +
                    "denial=${snapshot.worker.denial?.name ?: "NONE"};stage=${snapshot.worker.stage?.name ?: "NONE"};" +
                    "platform_phase=${snapshot.platform.phase.name};platform_reason=${snapshot.platform.reason.name};" +
                    "lifecycle=${snapshot.lifecycle.name};" +
                    "clear=${snapshot.clear.name};visible=${visible.name}")
        })
    }

    private fun touch(text: String) {
        compose.onAllNodesWithText(text, substring = false).assertCountEquals(1)
        compose.onNodeWithText(text, substring = false)
            .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            .performTouchInput { click() }
    }

    private fun readOfferedCount(pkg: String): Int {
        assertNotNull(exactRoot(pkg))
        compose.onAllNodesWithText("Offered controls observed:", substring = true).assertCountEquals(1)
        val countNode = compose.onNodeWithText("Offered controls observed:", substring = true)
            .assertIsDisplayed().fetchSemanticsNode()
        val value = countNode.config[SemanticsProperties.Text].single().text
        val count = requireNotNull(Regex("Offered controls observed: ([0-9]+)").matchEntire(value))
            .groupValues[1].toInt()
        // The actual rendered result may expose only the count, not either
        // synthetic control label. No private Activity result read/set.
        compose.onAllNodesWithText("Reading mode", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Wide margins", substring = true).assertCountEquals(0)
        return count
    }

    private fun navigationKey(code: Int) {
        require(code in setOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH))
        val now = SystemClock.uptimeMillis()
        assertTrue(ui.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0), true))
        assertTrue(ui.injectInputEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, code, 0), true))
    }
    private fun back() = navigationKey(KeyEvent.KEYCODE_BACK)

    private fun systemHomePackage(): String {
        val pm = inst.targetContext.packageManager
        val resolved = requireNotNull(pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo)
        val flags = resolved.applicationInfo.flags
        assertTrue("Exact enabled default system Home",
            resolved.enabled && resolved.applicationInfo.enabled && resolved.exported &&
                (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0 &&
                resolved.packageName != "android" && resolved.packageName != inst.targetContext.packageName)
        return resolved.packageName
    }

    // Read only the verified active owned root or resolved system Home. Exact
    // visible actionable node, bounded traversal, no raw UI output or guessed
    // parent/coordinate. Ambiguity is HOLD, not another action.
    private fun uniqueAction(pkg: String, label: String, exactResource: String? = null): AccessibilityNodeInfo? {
        val root = exactRoot(pkg) ?: return null
        val window = root.windowId
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        val matches = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            check(++visited <= 512) { "Navigation tree bound" }
            if (node.packageName?.toString() != pkg || node.windowId != window) continue
            check(node.childCount <= 64) { "Navigation tree bound" }
            if (node.isVisibleToUser && node.isEnabled && node.isClickable &&
                node.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id } &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label) &&
                (exactResource == null || node.viewIdResourceName == exactResource)) {
                matches.add(node)
                check(matches.size == 1) { "Ambiguous navigation target" }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
                check(queue.size <= 512) { "Navigation tree bound" }
            }
        }
        return matches.singleOrNull()
    }

    private fun clickVerified(pkg: String, node: AccessibilityNodeInfo, label: String,
                              exactResource: String? = null, beforeAction: () -> Unit = {}) {
        val current = requireNotNull(exactRoot(pkg))
        check(node.refresh() && node.windowId == current.windowId && node.packageName?.toString() == pkg &&
            node.isVisibleToUser && node.isEnabled && node.isClickable &&
            node.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id } &&
            (node.text?.toString() == label || node.contentDescription?.toString() == label) &&
            (exactResource == null || node.viewIdResourceName == exactResource)) { "Changed navigation target" }
        check(uniqueAction(pkg,label,exactResource) == node) { "Navigation target no longer unique" }
        beforeAction()
        assertTrue("Verified UI navigation action accepted",
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id))
    }

    private enum class PreConsentStage {
        SETTINGS,
        FRESH_CHECKPOINT,
        HOST_LAUNCH,
        HOST_VIEWMODEL,
        HOST_READY_AND_ROOT,
        AGENT_NAVIGATION,
        DRAFT_OWNER_EMPTY,
        DRAFT_MATCH,
        DRAFT_REPLACEMENT,
        DRAFT_IDLE,
        DRAFT_IME,
        DRAFT_VERIFY,
        SYSTEM_HOME_IDENTITY,
        LAUNCHER_LABEL,
        LAUNCHER_IDENTITY,
        BASELINE_STATE,
        CAPTURE_HOST_READY,
        CAPTURE_OPEN_UI,
        CAPTURE_RESERVATION,
        COMPETING_ADMISSION,
        PRECONSENT_NO_EFFECT,
        APP_QUERY_EDIT,
        QUERY_IME,
        REVIEW_APP,
        REVIEW_IDENTITY,
        REVIEW_COPY,
        START_INSPECTION,
        ARMED_COPY,
        ARMED_WORKER,
        ARMED_HOST_ROOT,
        ARMED_SCOPE,
        ARMED_NO_EFFECT
    }

    private enum class PostConsentPhase {
        LAUNCHER_SWITCH,
        LAUNCHER_RETURN,
        LAUNCHER_VERIFY,
        RECENTS_PREPARE,
        RECENTS_SWITCH,
        RECENTS_RETURN,
        RECENTS_VERIFY,
        NEW_WORK_PREPARE,
        NEW_WORK_SWITCH,
        NEW_WORK_INTENT,
        NEW_WORK_REVIEW,
        EARLY_PREPARE,
        EARLY_SWITCH,
        EARLY_RETURN,
        EARLY_VERIFY,
        FINAL
    }

    private enum class PostConsentStage {
        PREPARE_ENTRY,
        TARGET_START,
        HOST_PAUSE,
        WORKER_FINISH,
        WORKER_RECORD_STATE,
        TARGET_CONTROLS,
        EARLY_OUTSTANDING,
        TARGET_ROOT,
        HOME_KEY,
        HOME_ROOT,
        HOME_ICON_LOOKUP,
        HOME_DRAWER_LOOKUP,
        HOME_DRAWER_CLICK,
        HOME_DRAWER_WAIT,
        HOME_ICON_RELOOKUP,
        HOME_ICON_CLICK,
        HOST_RETURN,
        RECENTS_KEY,
        RECENTS_ROOT,
        RECENTS_TASK_WAIT,
        RECENTS_TASK_LOOKUP,
        RECENTS_TASK_CLICK,
        COUNT_VISIBLE,
        COUNT_COPY,
        COUNT_VALUE,
        COUNT_STATE,
        RESERVATION_EFFECT,
        CLOSE,
        CLOSED_DRAIN,
        CLOSED_NO_EFFECT,
        RECENTS_INTENT,
        NEW_INTENT_REQUEST,
        NEW_REVOKED_REVIEW,
        NEW_INTENT_STATE,
        NEW_DRAFT,
        NEW_DIALOG_ROOT,
        NEW_REVIEW_TITLE,
        NEW_IGNORE_LOOKUP,
        NEW_IGNORE_CLICK,
        NEW_REVIEW_CLEARED,
        NEW_NO_COUNT,
        EARLY_INTENT_STATE,
        EARLY_UNAVAILABLE,
        EARLY_NO_COUNT,
        EARLY_RETURN_STATE,
        EARLY_SCOPE_COUNT,
        FINAL_MARKER
    }

    @Test fun actualLauncherRecentsNewWorkAndEarlyReturn() {
        inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("foregroundLauncherReturnFixture") == "true")
        assertEquals("true", args.getString("scopedReaderFixture"))
        val signer = requireNotNull(args.getString("scopedReaderSigner"))
        assertTrue(signer.matches(Regex("[0-9a-f]{64}")))
        val ctx = inst.targetContext
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        assertEquals(31, android.os.Build.VERSION.SDK_INT)
        assertTrue(android.os.Build.SUPPORTED_ABIS.contains("x86_64"))
        assertTrue(Process.myUserHandle() == UserHandle.getUserHandleForUid(0))
        ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals("1", shell("settings get global airplane_mode_on"))
        assertEquals("0", shell("settings get global mobile_data"))
        assertTrue(shell("settings get global wifi_on") in setOf("0", "3"))
        val previousServices = shell("settings get secure enabled_accessibility_services")
        assertTrue(previousServices in setOf("", "null"))
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val flattened = component.flattenToString()
        assertEquals("com.silentexec.android.debug/com.silentexec.android.exec.SilentExecAccessibilityService", flattened)
        val oldUiFlags = requireNotNull(ui.serviceInfo).flags
        var host: MainActivity? = null
        var preConsentStage: PreConsentStage? = null
        var postConsentPhase: PostConsentPhase? = null
        var postConsentStage: String? = null
        fun trackPreConsent(stage: PreConsentStage) {
            if (preConsentStage != null) preConsentStage = stage
            else if (postConsentPhase == PostConsentPhase.RECENTS_PREPARE ||
                postConsentPhase == PostConsentPhase.NEW_WORK_PREPARE ||
                postConsentPhase == PostConsentPhase.EARLY_PREPARE) {
                postConsentStage = stage.name
            }
        }
        fun beginPostConsent(phase: PostConsentPhase, stage: PostConsentStage) {
            postConsentPhase = phase
            postConsentStage = stage.name
        }
        fun trackPostConsent(stage: PostConsentStage) {
            if (postConsentPhase != null) postConsentStage = stage.name
        }
        try {
            assertEquals("", shell("settings put secure enabled_accessibility_services $flattened"))
            assertEquals("", shell("settings put secure accessibility_enabled 1"))
            assertEquals(flattened, shell("settings get secure enabled_accessibility_services"))
            assertEquals("1", shell("settings get secure accessibility_enabled"))
            val info = requireNotNull(ui.serviceInfo)
            info.flags = oldUiFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            ui.serviceInfo = info
            assertTrue((requireNotNull(ui.serviceInfo).flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0)
            val manager = ctx.getSystemService(AccessibilityManager::class.java)
            assertNotNull(manager)
            assertTrue("Exact actual service registration", await(10_000L) {
                main {
                    val live = SilentExecAccessibilityService.get()
                    val declared = live?.serviceInfo?.resolveInfo?.serviceInfo
                    live != null && declared != null && ComponentName(declared.packageName, declared.name) == component &&
                        manager!!.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                            val row = it.resolveInfo?.serviceInfo
                            row != null && ComponentName(row.packageName, row.name) == component
                        }
                }
            })
            val service = requireNotNull(SilentExecAccessibilityService.get())
            marker("actual_service_connected")
            preConsentStage = PreConsentStage.SETTINGS

            val settings = AppSettings(ctx)
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.fastRouterEnabled = false
            settings.activeModelFile = ""
            settings.onboardingReadinessShown = true
            settings.setLanguageAndApply("en")
            trackPreConsent(PreConsentStage.FRESH_CHECKPOINT)
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            trackPreConsent(PreConsentStage.HOST_LAUNCH)
            val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            host = activity
            trackPreConsent(PreConsentStage.HOST_VIEWMODEL)
            val vm = main {
                ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].also {
                    it.uiState.showPermissionsHub = false
                }
            }
            trackPreConsent(PreConsentStage.HOST_READY_AND_ROOT)
            assertTrue("Exact own activity foreground and owner ready", await(15_000L) {
                main {
                    MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        vm.hasRuntimeAdmission() && vm.chatState.historyLoaded
                } && exactRoot(ctx.packageName) != null
            })
            trackPreConsent(PreConsentStage.AGENT_NAVIGATION)
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            assertTrue("Actual Agent destination", await(8_000L) {
                main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode }
            })
            trackPreConsent(PreConsentStage.DRAFT_OWNER_EMPTY)
            val draftSession = main {
                assertTrue("Exact fresh Agent composer owner and empty draft",
                    MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        vm.hasRuntimeAdmission() && vm.uiState.activeTab == AgentTab.AGENT &&
                        vm.chatState.isAgentMode && vm.chatState.composerText.isEmpty())
                vm.chatState.activeSessionId
            }
            trackPreConsent(PreConsentStage.DRAFT_MATCH)
            // The closed conversation drawer retains its own SetText node.
            // Reuse the exact Agent placeholder/descendant matcher from the
            // existing LocalLauncherPickerUiFixtureTest, never the drawer.
            val exactPlaceholder = hasText("What should I do?", substring = false, ignoreCase = false)
            val draftEditor = hasSetTextAction() and (exactPlaceholder or hasAnyDescendant(exactPlaceholder))
            compose.onAllNodes(draftEditor).assertCountEquals(1)
            val editableDraft = compose.onNode(draftEditor)
            editableDraft.assertIsDisplayed().assertIsEnabled()
            trackPreConsent(PreConsentStage.DRAFT_REPLACEMENT)
            editableDraft.performTextReplacement("Fixture retained draft")
            trackPreConsent(PreConsentStage.DRAFT_IDLE)
            compose.waitForIdle()
            trackPreConsent(PreConsentStage.DRAFT_IME)
            if (main { activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }) {
                back()
                assertTrue(await(5_000L) { main {
                    activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false
                } })
            }
            trackPreConsent(PreConsentStage.DRAFT_VERIFY)
            assertTrue("Exact Agent composer owner after edit and IME handling", main {
                MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                    vm.hasRuntimeAdmission() && vm.uiState.activeTab == AgentTab.AGENT &&
                    vm.chatState.isAgentMode && vm.chatState.activeSessionId == draftSession
            })
            assertEquals("Fixture retained draft", main { vm.chatState.composerText })
            trackPreConsent(PreConsentStage.SYSTEM_HOME_IDENTITY)
            val homePackage = systemHomePackage()
            trackPreConsent(PreConsentStage.LAUNCHER_LABEL)
            @Suppress("DEPRECATION")
            val appLabel = ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(ctx.packageName,0)).toString()
            assertTrue("Bounded exact own app label", appLabel.isNotBlank() && appLabel.length <= 80)
            trackPreConsent(PreConsentStage.LAUNCHER_IDENTITY)
            @Suppress("DEPRECATION")
            val launcherMatches = ctx.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
                .filter { it.loadLabel(ctx.packageManager).toString() == appLabel }
            val hostLauncher = requireNotNull(launcherMatches.singleOrNull()?.activityInfo)
            assertTrue("Exact unique own installed launcher label",
                hostLauncher.packageName == ctx.packageName && hostLauncher.name == MainActivity::class.java.name &&
                    hostLauncher.enabled && hostLauncher.exported && hostLauncher.applicationInfo.enabled)
            trackPreConsent(PreConsentStage.BASELINE_STATE)
            CrashDiagnosticStore.clearEvents()
            val initialModelLoad = PerformanceMetrics.modelLoadMs
            val initialToken = PerformanceMetrics.lastFirstTokenMs
            val initialStep = PerformanceMetrics.lastAgentStep()
            val initialTrace = main { vm.uiState.traceItems.size }
            val initialDraft = main { vm.chatState.composerText }
            val initialSession = main { vm.chatState.activeSessionId }
            val initialCheckpointRevision = TaskStateStore.checkpointRecoveryRevision.value
            assertEquals("", AppSettings(ctx).activeModelFile)
            val initialMessages = main { vm.chatState.messages.size }
            fun noEffect(requireIdle: Boolean = true) {
                assertTrue(main {
                    MainActivity.activeInstance === activity && vm.hasRuntimeAdmission() &&
                        vm.activeEngine == null && vm.activeAgentJob == null &&
                        (!requireIdle || !vm.agentModelWork.hasOutstandingWork()) && !vm.uiState.isRunning &&
                        !vm.chatState.isStreaming && !vm.chatState.isModelLoading &&
                        !vm.chatModelWork.hasOutstandingWork() && vm.chatState.composerText == initialDraft &&
                        vm.chatState.activeSessionId == initialSession &&
                        vm.uiState.traceItems.size == initialTrace && vm.chatState.messages.size == initialMessages
                })
                assertTrue(SilentExecAccessibilityService.get() === service)
                assertFalse(vm.llamaEngine.isLoaded())
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertEquals(initialCheckpointRevision, TaskStateStore.checkpointRecoveryRevision.value)
                assertEquals(initialModelLoad, PerformanceMetrics.modelLoadMs)
                assertEquals(initialToken, PerformanceMetrics.lastFirstTokenMs)
                assertEquals(initialStep, PerformanceMetrics.lastAgentStep())
                val events = CrashDiagnosticStore.getEvents()
                assertTrue(events.size < CrashDiagnosticStore.MAX_EVENTS)
                assertTrue("No model or Agent dispatch telemetry observed",
                    events.none { it.category.startsWith("AGENT_") || it.category.startsWith("LLAMA_") ||
                        it.category in setOf("PERF_MODEL_LOAD", "PERF_TTFT", "PERF_AGENT_STEP", "CHAT_ERR") })
            }

            fun hostFocused(): Boolean = main {
                MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED && vm.hasRuntimeAdmission()
            } && exactRoot(ctx.packageName) != null

            data class ArmedScope(val work: Job, val reservation: Job, val session: StrictCaptureSession)
            val seenScopes = mutableListOf<ArmedScope>()

            fun currentCaptureSession(): StrictCaptureSession = main {
                MainActivity::class.java.getDeclaredField("captureSession").let {
                    it.isAccessible = true
                    requireNotNull(it.get(activity) as? StrictCaptureSession)
                }
            }

            fun prepare(): ArmedScope {
                trackPreConsent(PreConsentStage.CAPTURE_HOST_READY)
                assertTrue("Exact original host ready", await(8_000L) { hostFocused() })
                trackPreConsent(PreConsentStage.CAPTURE_OPEN_UI)
                touch("Inspect an app (read-only)")
                compose.onNodeWithText("Read-only screen inspection").assertIsDisplayed()
                trackPreConsent(PreConsentStage.CAPTURE_RESERVATION)
                val reservation = ownedJob(activity, "captureReservation")
                val session = currentCaptureSession()
                assertTrue("Fresh open capture scope", session.isOpen() &&
                    seenScopes.none { it.session === session || it.reservation === reservation || it.work === reservation })
                assertTrue("Whole-page owner blocks competing runtime work",
                    vm.agentModelWork.hasOutstandingWork() && reservation.isActive)
                trackPreConsent(PreConsentStage.COMPETING_ADMISSION)
                val probe = MainActivity::class.java.getDeclaredMethod("submitAgentUiGoal",
                    String::class.java, Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
                // Test-only invocation of the actual ordinary admission wrapper.
                // No fast routes, model file, launch phrase, target or action command.
                assertEquals(false, main { probe.invoke(activity, "Fixture admission probe 742", true) })
                trackPreConsent(PreConsentStage.PRECONSENT_NO_EFFECT)
                noEffect(requireIdle = false)
                trackPreConsent(PreConsentStage.APP_QUERY_EDIT)
                val editable = compose.onNode(hasSetTextAction() and
                    (hasText("Exact app name or package") or hasAnyDescendant(hasText("Exact app name or package"))))
                editable.assertIsDisplayed().performTouchInput { click() }
                editable.performTextReplacement(alpha)
                compose.waitForIdle()
                trackPreConsent(PreConsentStage.QUERY_IME)
                // Back closes an actual visible IME only; never blind Back.
                if (main { activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }) {
                    back()
                    assertTrue("Actual IME hidden before consent", await(5_000L) {
                        main { activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false }
                    })
                }
                trackPreConsent(PreConsentStage.REVIEW_APP)
                touch("Review app")
                compose.waitUntil(10_000L) {
                    compose.onAllNodesWithText("Scoped Reader Fixture alpha", substring = false).fetchSemanticsNodes().size == 1
                }
                trackPreConsent(PreConsentStage.REVIEW_IDENTITY)
                compose.onNodeWithText("Scoped Reader Fixture alpha", substring = false).assertIsDisplayed()
                compose.onNodeWithText(alpha, substring = false).assertIsDisplayed()
                compose.onNodeWithText("Allow one local inspection of this app?", substring = true).assertIsDisplayed()
                trackPreConsent(PreConsentStage.REVIEW_COPY)
                compose.onNodeWithText("Both matching screen observations must finish within 30 seconds of Start.", substring = true).assertIsDisplayed()
                compose.onNodeWithText("Return here within 60 seconds of Start to see the count.", substring = true).assertIsDisplayed()
                trackPreConsent(PreConsentStage.START_INSPECTION)
                touch("Start read-only inspection")
                trackPreConsent(PreConsentStage.ARMED_COPY)
                compose.onNodeWithText("Switch to the selected app yourself now.", substring = true).assertIsDisplayed()
                compose.onNodeWithText("Both observations must finish within 30 seconds of Start.", substring = true).assertIsDisplayed()
                compose.onNodeWithText("Return here within 60 seconds of Start.", substring = true).assertIsDisplayed()
                trackPreConsent(PreConsentStage.ARMED_WORKER)
                val work = ownedJob(activity, "captureWork")
                assertTrue("Capture is armed but not started while host is visible", !work.isActive && !work.isCompleted)
                trackPreConsent(PreConsentStage.ARMED_HOST_ROOT)
                assertTrue(hostFocused())
                trackPreConsent(PreConsentStage.ARMED_SCOPE)
                assertTrue("Same explicitly armed session and independently fresh worker",
                    currentCaptureSession() === session && session.isOpen() && work !== reservation &&
                        seenScopes.none { it.work === work || it.reservation === work })
                trackPreConsent(PreConsentStage.ARMED_NO_EFFECT)
                noEffect(requireIdle = false)
                return ArmedScope(work, reservation, session).also { seenScopes.add(it) }
            }

            fun awaitHostReturn() {
                assertTrue("Actual same original host resumed and focused", await(8_000L) { hostFocused() })
            }

            fun assertClosed(scope: ArmedScope) {
                trackPostConsent(PostConsentStage.CLOSED_DRAIN)
                assertTrue("Revoked scope and both actual jobs drained", await(5_000L) {
                    !scope.session.isOpen() && scope.work.isCompleted && scope.reservation.isCompleted &&
                        !vm.agentModelWork.hasOutstandingWork()
                })
                trackPostConsent(PostConsentStage.CLOSED_NO_EFFECT)
                noEffect()
            }

            fun switchAndWait(scope: ArmedScope, target: String, repeatedAlpha: Boolean = false, recorded: Boolean) {
                trackPostConsent(PostConsentStage.TARGET_START)
                startOwnedTarget(target, signer, repeatedAlpha)
                trackPostConsent(PostConsentStage.HOST_PAUSE)
                assertTrue("Original host genuinely left foreground", await(5_000L) {
                    main { MainActivity.activeInstance === activity && !activity.hasWindowFocus() &&
                        activity.lifecycle.currentState != Lifecycle.State.RESUMED }
                })
                if (recorded) {
                    trackPostConsent(PostConsentStage.WORKER_FINISH)
                    assertTrue("Actual recorded worker finished", await(30_000L) { scope.work.isCompleted })
                    trackPostConsent(PostConsentStage.WORKER_RECORD_STATE)
                    val diagnostic = scope.session.diagnosticSnapshot()
                    assertTrue(diagnostic.worker.phase == StrictCapturePhase.RECORD &&
                        diagnostic.worker.reason == StrictCaptureReason.RECORDED)
                    trackPostConsent(PostConsentStage.TARGET_CONTROLS)
                    unchangedControls(target)
                } else {
                    trackPostConsent(PostConsentStage.EARLY_OUTSTANDING)
                    assertTrue("Early return still has outstanding worker", scope.work.isActive && !scope.work.isCompleted)
                }
                trackPostConsent(PostConsentStage.TARGET_ROOT)
                assertTrue(exactRoot(target) != null)
            }

            fun launcherReturn(early: Boolean = false, beforeClick: () -> Unit = {}) {
                trackPostConsent(PostConsentStage.HOME_KEY)
                navigationKey(KeyEvent.KEYCODE_HOME)
                trackPostConsent(PostConsentStage.HOME_ROOT)
                assertTrue("Resolved system Home foreground", await(5_000L) { exactRoot(homePackage) != null })
                trackPostConsent(PostConsentStage.HOME_ICON_LOOKUP)
                var icon = uniqueAction(homePackage, appLabel)
                if (icon == null) {
                    // Only an actual, uniquely identified All apps control;
                    // never swipe blind, launch directly or probe other apps.
                    trackPostConsent(PostConsentStage.HOME_DRAWER_LOOKUP)
                    val drawer = requireNotNull(uniqueAction(homePackage,"All apps")) { "Launcher icon unavailable" }
                    trackPostConsent(PostConsentStage.HOME_DRAWER_CLICK)
                    clickVerified(homePackage, drawer, "All apps")
                    trackPostConsent(PostConsentStage.HOME_DRAWER_WAIT)
                    assertTrue("Own launcher icon visible in drawer", await(5_000L) {
                        uniqueAction(homePackage,appLabel) != null
                    })
                    trackPostConsent(PostConsentStage.HOME_ICON_RELOOKUP)
                    icon = uniqueAction(homePackage,appLabel)
                }
                trackPostConsent(PostConsentStage.HOME_ICON_CLICK)
                clickVerified(homePackage, requireNotNull(icon), appLabel, beforeAction = beforeClick)
                marker(if (early) "actual_early_launcher_icon_clicked" else "actual_launcher_icon_clicked")
                trackPostConsent(PostConsentStage.HOST_RETURN)
                awaitHostReturn()
            }

            fun recentsReturn() {
                trackPostConsent(PostConsentStage.RECENTS_KEY)
                navigationKey(KeyEvent.KEYCODE_APP_SWITCH)
                trackPostConsent(PostConsentStage.RECENTS_ROOT)
                assertTrue("Resolved system overview foreground", await(5_000L) { exactRoot(homePackage) != null })
                val taskResource = "$homePackage:id/task_view"
                trackPostConsent(PostConsentStage.RECENTS_TASK_WAIT)
                assertTrue("One exact labelled existing task card", await(5_000L) {
                    uniqueAction(homePackage,appLabel,taskResource) != null
                })
                trackPostConsent(PostConsentStage.RECENTS_TASK_LOOKUP)
                val task = requireNotNull(uniqueAction(homePackage,appLabel,taskResource))
                trackPostConsent(PostConsentStage.RECENTS_TASK_CLICK)
                clickVerified(homePackage,task,appLabel,taskResource)
                marker("actual_recents_task_clicked")
                trackPostConsent(PostConsentStage.HOST_RETURN)
                awaitHostReturn()
            }

            var priorCount: Int? = null
            fun verifyCountAndClose(scope: ArmedScope, launcher: Boolean) {
                try {
                    trackPostConsent(PostConsentStage.COUNT_VISIBLE)
                    compose.waitUntil(8_000L) {
                        compose.onAllNodesWithText("Offered controls observed:", substring = true).fetchSemanticsNodes().size == 1
                    }
                    trackPostConsent(PostConsentStage.COUNT_COPY)
                    compose.onNodeWithText("The selected app was observed in two matching local frames.", substring = true).assertIsDisplayed()
                    trackPostConsent(PostConsentStage.COUNT_VALUE)
                    val count = readOfferedCount(ctx.packageName)
                    assertTrue(count in 2..128 && (priorCount == null || priorCount == count))
                    priorCount = count
                    trackPostConsent(PostConsentStage.COUNT_STATE)
                    val completed = scope.session.diagnosticSnapshot()
                    assertTrue(completed.worker.phase == StrictCapturePhase.RECORD &&
                        completed.worker.reason == StrictCaptureReason.RECORDED &&
                        completed.lifecycle == StrictCaptureLifecycleDiagnostic.PUBLISHED &&
                        completed.clear == StrictCaptureClearDiagnostic.NONE)
                    if (launcher) assertEquals(StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN,completed.intent)
                    else assertTrue(completed.intent in setOf(StrictCaptureIntentDiagnostic.NONE,
                        StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN))
                } catch (failure: Throwable) {
                    runCatching { reportCaptureFailure(scope.session) }
                    throw failure
                }
                trackPostConsent(PostConsentStage.RESERVATION_EFFECT)
                assertTrue(scope.reservation.isActive && vm.agentModelWork.hasOutstandingWork())
                noEffect(requireIdle = false)
                trackPostConsent(PostConsentStage.CLOSE)
                touch("Close")
                assertClosed(scope)
            }

            val launcher = prepare()
            marker("actual_launcher_visible_consent")
            preConsentStage = null
            beginPostConsent(PostConsentPhase.LAUNCHER_SWITCH, PostConsentStage.TARGET_START)
            switchAndWait(launcher,alpha,recorded = true)
            beginPostConsent(PostConsentPhase.LAUNCHER_RETURN, PostConsentStage.HOME_KEY)
            launcherReturn()
            beginPostConsent(PostConsentPhase.LAUNCHER_VERIFY, PostConsentStage.COUNT_VISIBLE)
            verifyCountAndClose(launcher,launcher = true)
            marker("actual_launcher_intent_count_closed")

            beginPostConsent(PostConsentPhase.RECENTS_PREPARE, PostConsentStage.PREPARE_ENTRY)
            val recent = prepare()
            marker("actual_recents_visible_consent")
            beginPostConsent(PostConsentPhase.RECENTS_SWITCH, PostConsentStage.TARGET_START)
            switchAndWait(recent,alpha,repeatedAlpha = true,recorded = true)
            beginPostConsent(PostConsentPhase.RECENTS_RETURN, PostConsentStage.RECENTS_KEY)
            recentsReturn()
            beginPostConsent(PostConsentPhase.RECENTS_VERIFY, PostConsentStage.RECENTS_INTENT)
            val recentIntent = recent.session.diagnosticSnapshot().intent
            verifyCountAndClose(recent,launcher = false)
            marker(if (recentIntent == StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN)
                "actual_recents_plain_intent_count_closed" else "actual_recents_no_intent_count_closed")

            beginPostConsent(PostConsentPhase.NEW_WORK_PREPARE, PostConsentStage.PREPARE_ENTRY)
            val newWork = prepare()
            marker("actual_new_work_visible_consent")
            beginPostConsent(PostConsentPhase.NEW_WORK_SWITCH, PostConsentStage.TARGET_START)
            switchAndWait(newWork,alpha,repeatedAlpha = true,recorded = true)
            beginPostConsent(PostConsentPhase.NEW_WORK_INTENT, PostConsentStage.NEW_INTENT_REQUEST)
            // Fixed synthetic non-launcher share. This explicit Intent is
            // only the negative new-work fixture, never a positive return.
            val incoming = Intent(ctx,MainActivity::class.java).setAction(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT,"Fixture new share")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(incoming)
            marker("actual_new_work_intent_requested")
            beginPostConsent(PostConsentPhase.NEW_WORK_REVIEW, PostConsentStage.NEW_REVOKED_REVIEW)
            assertTrue("New work revoked exact prior session and surfaced review", await(8_000L) {
                main {
                    MainActivity.activeInstance === activity && activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        !newWork.session.isOpen() && vm.pendingIncomingDraft.review?.text == "Fixture new share"
                } && exactRoot(ctx.packageName) != null
            })
            trackPostConsent(PostConsentStage.NEW_INTENT_STATE)
            assertEquals(StrictCaptureIntentDiagnostic.OTHER_INTENT_REVOKED,newWork.session.diagnosticSnapshot().intent)
            trackPostConsent(PostConsentStage.NEW_DRAFT)
            assertTrue("Existing draft preserved before review", main { vm.chatState.composerText == initialDraft })
            trackPostConsent(PostConsentStage.NEW_DIALOG_ROOT)
            val dialog = requireNotNull(exactRoot(ctx.packageName))
            trackPostConsent(PostConsentStage.NEW_REVIEW_TITLE)
            val reviewTitles = dialog.findAccessibilityNodeInfosByText("Shared text from another app")
            assertTrue(reviewTitles.size <= 64 && reviewTitles.count {
                it.packageName?.toString() == ctx.packageName && it.windowId == dialog.windowId &&
                    it.isVisibleToUser && it.text?.toString() == "Shared text from another app"
            } == 1)
            trackPostConsent(PostConsentStage.NEW_IGNORE_LOOKUP)
            val ignore = requireNotNull(uniqueAction(ctx.packageName,"Ignore")) { "Exact synthetic review Ignore unavailable" }
            trackPostConsent(PostConsentStage.NEW_IGNORE_CLICK)
            clickVerified(ctx.packageName,ignore,"Ignore")
            trackPostConsent(PostConsentStage.HOST_RETURN)
            awaitHostReturn()
            trackPostConsent(PostConsentStage.NEW_REVIEW_CLEARED)
            assertTrue(main { vm.pendingIncomingDraft.review == null })
            trackPostConsent(PostConsentStage.NEW_NO_COUNT)
            compose.onAllNodesWithText("Offered controls observed:", substring = true).assertCountEquals(0)
            assertClosed(newWork)
            marker("actual_new_work_intent_revoked_review_ignored")

            beginPostConsent(PostConsentPhase.EARLY_PREPARE, PostConsentStage.PREPARE_ENTRY)
            val early = prepare()
            marker("actual_early_launcher_visible_consent")
            beginPostConsent(PostConsentPhase.EARLY_SWITCH, PostConsentStage.TARGET_START)
            switchAndWait(early,beta,recorded = false)
            beginPostConsent(PostConsentPhase.EARLY_RETURN, PostConsentStage.HOME_KEY)
            launcherReturn(early = true) {
                assertTrue("Actual early launcher selection still has outstanding worker",
                    early.work.isActive && !early.work.isCompleted)
            }
            beginPostConsent(PostConsentPhase.EARLY_VERIFY, PostConsentStage.EARLY_INTENT_STATE)
            assertEquals(StrictCaptureIntentDiagnostic.PLAIN_LAUNCHER_RETURN,early.session.diagnosticSnapshot().intent)
            trackPostConsent(PostConsentStage.EARLY_UNAVAILABLE)
            compose.waitUntil(8_000L) {
                compose.onAllNodesWithText("Inspection was unavailable or stopped.", substring = true).fetchSemanticsNodes().size == 1
            }
            trackPostConsent(PostConsentStage.EARLY_NO_COUNT)
            compose.onAllNodesWithText("Offered controls observed:", substring = true).assertCountEquals(0)
            trackPostConsent(PostConsentStage.EARLY_RETURN_STATE)
            val earlyDiagnostic = early.session.diagnosticSnapshot()
            assertTrue("Early synchronous return rejected count and late recording",
                earlyDiagnostic.lifecycle == StrictCaptureLifecycleDiagnostic.RETURN_NO_COUNT &&
                    earlyDiagnostic.worker.reason != StrictCaptureReason.RECORDED &&
                    earlyDiagnostic.clear == StrictCaptureClearDiagnostic.NONE)
            trackPostConsent(PostConsentStage.CLOSE)
            touch("Close")
            assertClosed(early)
            trackPostConsent(PostConsentStage.EARLY_SCOPE_COUNT)
            assertEquals(4,seenScopes.size)
            marker("actual_early_launcher_intent_no_count_closed")
            beginPostConsent(PostConsentPhase.FINAL, PostConsentStage.FINAL_MARKER)
            marker("actual_read_only_state_unchanged")
            postConsentPhase = null
            postConsentStage = null
        } catch (failure: Throwable) {
            val stage = preConsentStage
            if (stage != null) {
                // Fixed failure-only enum; the original exception and strict
                // receipt remain authoritative. No raw assertion or UI data.
                runCatching {
                    inst.sendStatus(2, Bundle().apply {
                        putString("launcher_preconsent_stage", stage.name)
                    })
                }
            } else {
                val phase = postConsentPhase
                val postStage = postConsentStage
                if (phase != null && postStage != null) {
                    runCatching {
                        inst.sendStatus(2, Bundle().apply {
                            putString("launcher_postconsent_stage", phase.name + ":" + postStage)
                        })
                    }
                }
            }
            throw failure
        } finally {
            host?.let { main { it.finish() } }
            val currentInfo = requireNotNull(ui.serviceInfo)
            currentInfo.flags = oldUiFlags
            ui.serviceInfo = currentInfo
            assertEquals(oldUiFlags, requireNotNull(ui.serviceInfo).flags)
            if (previousServices == "null") shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services ''")
            // The outer runner checks the original state after UiAutomation unregisters.
            shell("settings put secure accessibility_enabled 0")
        }
    }
}
