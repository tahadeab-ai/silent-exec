package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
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
 * real same-owner return. Target transition is fixed test-harness setup,
 * not evidence of manual launcher/Recents navigation or product launch.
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

    private fun back() {
        val now = SystemClock.uptimeMillis()
        assertTrue(ui.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true))
        assertTrue(ui.injectInputEvent(KeyEvent(now, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true))
    }

    @Test fun actualConsentCaptureReturnStopAndCompetingAdmission() {
        inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("foregroundProductFixture") == "true")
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

            val settings = AppSettings(ctx)
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.fastRouterEnabled = false
            settings.activeModelFile = ""
            settings.onboardingReadinessShown = true
            settings.setLanguageAndApply("en")
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            host = activity
            val vm = main {
                ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].also {
                    it.uiState.showPermissionsHub = false
                }
            }
            assertTrue("Exact own activity foreground and owner ready", await(15_000L) {
                main {
                    MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                        vm.hasRuntimeAdmission() && vm.chatState.historyLoaded
                } && exactRoot(ctx.packageName) != null
            })
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            assertTrue("Actual Agent destination", await(8_000L) {
                main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode }
            })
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
                assertTrue("Exact original host ready", await(8_000L) { hostFocused() })
                touch("Inspect an app (read-only)")
                compose.onNodeWithText("Read-only screen inspection").assertIsDisplayed()
                val reservation = ownedJob(activity, "captureReservation")
                val session = currentCaptureSession()
                assertTrue("Fresh open capture scope", session.isOpen() &&
                    seenScopes.none { it.session === session || it.reservation === reservation || it.work === reservation })
                assertTrue("Whole-page owner blocks competing runtime work",
                    vm.agentModelWork.hasOutstandingWork() && reservation.isActive)
                val probe = MainActivity::class.java.getDeclaredMethod("submitAgentUiGoal",
                    String::class.java, Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
                // Test-only invocation of the actual ordinary admission wrapper.
                // No fast routes, model file, launch phrase, target or action command.
                assertEquals(false, main { probe.invoke(activity, "Fixture admission probe 742", true) })
                noEffect(requireIdle = false)
                val editable = compose.onNode(hasSetTextAction() and
                    (hasText("Exact app name or package") or hasAnyDescendant(hasText("Exact app name or package"))))
                editable.assertIsDisplayed().performTouchInput { click() }
                editable.performTextReplacement(alpha)
                compose.waitForIdle()
                // Back closes an actual visible IME only; never blind Back.
                if (main { activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }) {
                    back()
                    assertTrue("Actual IME hidden before consent", await(5_000L) {
                        main { activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == false }
                    })
                }
                touch("Review app")
                compose.waitUntil(10_000L) {
                    compose.onAllNodesWithText("Scoped Reader Fixture alpha", substring = false).fetchSemanticsNodes().size == 1
                }
                compose.onNodeWithText("Scoped Reader Fixture alpha", substring = false).assertIsDisplayed()
                compose.onNodeWithText(alpha, substring = false).assertIsDisplayed()
                compose.onNodeWithText("Allow one local inspection of this app?", substring = true).assertIsDisplayed()
                touch("Start read-only inspection")
                compose.onNodeWithText("Switch to the selected app yourself now.", substring = true).assertIsDisplayed()
                val work = ownedJob(activity, "captureWork")
                assertTrue("Capture is armed but not started while host is visible", !work.isActive && !work.isCompleted)
                assertTrue(hostFocused())
                assertTrue("Same explicitly armed session and independently fresh worker",
                    currentCaptureSession() === session && session.isOpen() && work !== reservation &&
                        seenScopes.none { it.work === work || it.reservation === work })
                noEffect(requireIdle = false)
                return ArmedScope(work, reservation, session).also { seenScopes.add(it) }
            }

            fun awaitHostReturn() {
                assertTrue("Actual same original host resumed and focused", await(8_000L) { hostFocused() })
            }

            fun assertClosed(scope: ArmedScope) {
                assertTrue("Revoked scope and both actual jobs drained", await(5_000L) {
                    !scope.session.isOpen() && scope.work.isCompleted && scope.reservation.isCompleted &&
                        !vm.agentModelWork.hasOutstandingWork()
                })
                noEffect()
            }

            // Three distinct successful capture scopes, in one isolated native
            // invocation, same original host/profile/unchanged conversation.
            // The fixture-owned target setup is a real activity transition,
            // not evidence of user launcher/Recents navigation. Do not force
            // stop, clear, retry or reuse a target if a new start is not proved.
            var priorCount: Int? = null
            repeat(3) { iteration ->
                val number = iteration + 1
                val positive = prepare()
                marker("actual_product_repeat_${number}_visible_review_start_and_admission_denied")
                startOwnedTarget(alpha, signer, repeatedAlpha = number > 1)
                assertTrue("Original host genuinely left foreground", await(5_000L) {
                    main { MainActivity.activeInstance === activity && !activity.hasWindowFocus() &&
                        activity.lifecycle.currentState != Lifecycle.State.RESUMED }
                })
                assertTrue("Owned capture worker actually completed while target active", await(30_000L) { positive.work.isCompleted })
                unchangedControls(alpha)
                assertTrue("Target still foreground before actual Back", exactRoot(alpha) != null)
                back()
                awaitHostReturn()
                try {
                    compose.waitUntil(8_000L) {
                        compose.onAllNodesWithText("Offered controls observed:", substring = true).fetchSemanticsNodes().size == 1
                    }
                    compose.onNodeWithText("The selected app was observed in two matching local frames.", substring = true)
                        .assertIsDisplayed()
                    val count = readOfferedCount(ctx.packageName)
                    assertTrue("At least the two synthetic actionable controls, bounded offered map", count in 2..128)
                    assertTrue("Repeated synthetic result count agrees", priorCount == null || priorCount == count)
                    priorCount = count
                    val completed = positive.session.diagnosticSnapshot()
                    assertTrue("Exact recorded and published diagnostic categories",
                        completed.worker.phase == StrictCapturePhase.RECORD &&
                            completed.worker.reason == StrictCaptureReason.RECORDED &&
                            completed.lifecycle == StrictCaptureLifecycleDiagnostic.PUBLISHED &&
                            completed.clear == StrictCaptureClearDiagnostic.NONE)
                } catch (failure: Throwable) {
                    runCatching { reportCaptureFailure(positive.session) }.onFailure {
                        runCatching { inst.sendStatus(2, Bundle().apply { putString("foreground_capture_redacted", "DIAGNOSTIC_UNAVAILABLE") }) }
                    }
                    // Never count late or missing UI as success, even if other repetitions passed.
                    throw failure
                }
                assertTrue("Whole-page lease retained after actual worker completion",
                    positive.reservation.isActive && vm.agentModelWork.hasOutstandingWork())
                noEffect(requireIdle = false)
                touch("Close")
                assertClosed(positive)
                marker("actual_product_repeat_${number}_count_only_return_closed")
            }

            // Stop while armed, before any target transition. Never start a model/action.
            val stopped = prepare()
            touch("Stop / close")
            assertTrue("Stopped armed lazy job drained", await(5_000L) {
                stopped.work.isCompleted && !vm.agentModelWork.hasOutstandingWork()
            })
            try {
                compose.onAllNodesWithText("Offered controls observed:", substring = true).assertCountEquals(0)
                assertTrue(hostFocused())
            } catch (failure: Throwable) {
                runCatching { reportCaptureFailure(stopped.session) }.onFailure {
                    runCatching { inst.sendStatus(2, Bundle().apply { putString("foreground_capture_redacted", "DIAGNOSTIC_UNAVAILABLE") }) }
                }
                throw failure
            }
            assertClosed(stopped)
            marker("actual_product_stop_before_switch_no_result")

            // Wrong owned target while awaiting alpha, then actual early Back.
            val early = prepare()
            startOwnedTarget(beta, signer)
            assertTrue("Wrong synthetic target genuinely foreground", exactRoot(beta) != null)
            assertTrue("Original host paused before early return", await(5_000L) {
                main { MainActivity.activeInstance === activity && !activity.hasWindowFocus() &&
                    activity.lifecycle.currentState != Lifecycle.State.RESUMED }
            })
            assertTrue("Early return occurs while actual worker is outstanding", early.work.isActive && !early.work.isCompleted)
            back()
            awaitHostReturn()
            try {
                compose.waitUntil(8_000L) {
                    compose.onAllNodesWithText("Inspection was unavailable or stopped.", substring = true).fetchSemanticsNodes().size == 1
                }
                compose.onNodeWithText("Inspection was unavailable or stopped.", substring = true).assertIsDisplayed()
                compose.onAllNodesWithText("Offered controls observed:", substring = true).assertCountEquals(0)
            } catch (failure: Throwable) {
                runCatching { reportCaptureFailure(early.session) }.onFailure {
                    runCatching { inst.sendStatus(2, Bundle().apply { putString("foreground_capture_redacted", "DIAGNOSTIC_UNAVAILABLE") }) }
                }
                throw failure
            }
            touch("Close")
            assertTrue("Early return capture drained", await(5_000L) {
                early.work.isCompleted && !vm.agentModelWork.hasOutstandingWork()
            })
            assertClosed(early)
            assertEquals(5, seenScopes.size)
            marker("actual_product_early_wrong_target_return_no_result")
            marker("actual_product_read_only_state_unchanged")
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
