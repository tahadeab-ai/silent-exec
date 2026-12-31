package com.silentexec.android

import android.app.Activity
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.AccessibilityServiceInfo
import com.silentexec.android.exec.ProductCheckablePrompt
import com.silentexec.android.exec.StrictGenericDetailedResult
import com.silentexec.android.exec.StrictGenericObservationBudget
import com.silentexec.android.ui.ProductControlReviewOverlay
import com.silentexec.android.ui.ProductOverlayAdmissionFence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.FreshLocalLaunchAdmission
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.ProductChooserReadHold
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Test APK launcher metadata only. This Activity must never be started. */
class ProductChooserFixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        content.addView(android.widget.TextView(this).apply { text = "Synthetic observe target" })
        content.addView(android.widget.CheckBox(this).apply { text = "Focus mode"; isChecked = false })
        setContentView(content)
    }
}

class ProductLauncherDraftChooserFixtureTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private lateinit var ui: UiAutomation
    private lateinit var activity: MainActivity
    private lateinit var vm: SilentExecSessionViewModel
    private val goal = "Enable focus mode if available"

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun await(timeout: Long, condition: () -> Boolean): Boolean {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < timeout) {
            if (condition()) return true
            SystemClock.sleep(50)
        }
        return false
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))
        .bufferedReader().use { it.readText() }.trim()

    private fun hostRoot(): AccessibilityNodeInfo? =
        ui.rootInActiveWindow?.takeIf { it.packageName?.toString() == ctx.packageName }

    private fun tap(node: AccessibilityNodeInfo, verifyRow: ((AccessibilityNodeInfo, Rect) -> Unit)? = null) {
        assertTrue(node.refresh())
        assertTrue(node.isVisibleToUser && node.isEnabled)
        assertEquals(ctx.packageName, node.packageName?.toString())
        val bounds = Rect().apply { node.getBoundsInScreen(this) }
        assertTrue(bounds.width() > 0 && bounds.height() > 0)
        verifyRow?.invoke(node, bounds)
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY(), 0)
        val up = MotionEvent.obtain(now, now + 30, MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.exactCenterY(), 0)
        try {
            down.source = InputDevice.SOURCE_TOUCHSCREEN
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(ui.injectInputEvent(down, true))
            assertTrue(ui.injectInputEvent(up, true))
        } finally { down.recycle(); up.recycle() }
    }

    // Synthetic-only observational diagnostics. Do not change the touch or
    // authorization oracle. No raw text/package/class, bounds, IDs or tree.
    private fun observeChooser(stage: String) {
        check(stage in setOf("row_before_touch", "row_after_touch", "load_timeout",
            "select_timeout", "cancel_timeout", "review_timeout"))
        val summary = try {
            val hostFocused = main { activity.hasWindowFocus() }
            val scroll = main { activity.productChooserScrollStateForTest() }
            val root = ui.rootInActiveWindow
            val rootState = when {
                root == null -> "absent"
                root.packageName?.toString() != ctx.packageName -> "foreign"
                else -> "owned"
            }
            val fields = mutableListOf("stage=$stage", "root=$rootState",
                "host_focus=$hostFocused", "scroll_generation=${scroll?.generation ?: "unknown"}",
                "scroll_idle=${scroll?.idle ?: "unknown"}")
            if (rootState == "owned") {
                val owned = requireNotNull(root)
                val rootClass = when (owned.className?.toString()) {
                    "android.app.Dialog" -> "dialog"
                    "android.widget.FrameLayout" -> "frame"
                    "android.widget.LinearLayout" -> "linear"
                    "android.view.ViewGroup" -> "group"
                    else -> "other"
                }
                val window = owned.window
                fields += "root_class=$rootClass"
                fields += "window_focus=${window?.isFocused ?: "unknown"}"
                fields += "window_active=${window?.isActive ?: "unknown"}"
                fields += "window_type=${when (window?.type) {
                    android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
                    null -> "unknown"
                    else -> "other"
                }}"
                fields += "root_visible=${owned.isVisibleToUser}"
                val rootBounds = Rect().apply { owned.getBoundsInScreen(this) }
                val exact = "SilentExec chooser fixture\n\u2066${inst.context.packageName}\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
                fun count(key: String, query: String, wanted: String) {
                    val candidates = owned.findAccessibilityNodeInfosByText(query)
                    if (candidates.size > 32) {
                        fields += "$key=over_limit"
                        return
                    }
                    val matches = candidates.filter {
                        it.packageName?.toString() == ctx.packageName &&
                            it.windowId == owned.windowId && it.text?.toString() == wanted
                    }
                    fields += "$key=${matches.size}"
                    fields += "${key}_visible=${matches.count { it.isVisibleToUser }}"
                    fields += "${key}_enabled=${matches.count { it.isEnabled }}"
                    fields += "${key}_clickable=${matches.count { it.isClickable }}"
                    fields += "${key}_checkable=${matches.count { it.isCheckable }}"
                    fields += "${key}_checked=${matches.count { it.isChecked }}"
                    fields += "${key}_focused=${matches.count { it.isFocused }}"
                    fields += "${key}_ready=${matches.count { it.isVisibleToUser && it.isEnabled && it.isClickable }}"
                    fields += "${key}_inside=${matches.count {
                        val b = Rect().apply { it.getBoundsInScreen(this) }
                        !b.isEmpty && rootBounds.contains(b)
                    }}"
                    fields += "${key}_center_inside=${matches.count {
                        val b = Rect().apply { it.getBoundsInScreen(this) }
                        !b.isEmpty && rootBounds.contains(b.centerX(), b.centerY())
                    }}"
                    if (key == "row" && matches.size == 1) {
                        val parent = matches.single().parent
                        fields += "row_parent_list=${parent?.className?.toString() == "android.widget.ListView"}"
                        fields += "row_parent_clickable=${parent?.isClickable ?: "unknown"}"
                    }
                }
                count("row", "SilentExec chooser fixture", exact)
                count("positive", "Use selected app", "Use selected app")
                count("load", "Load apps", "Load apps")
                count("cancel", "Cancel", "Cancel")
                count("review", "Approve app access", "Approve app access")
            }
            fields.joinToString(";")
        } catch (_: Exception) {
            "stage=$stage;observation=unavailable"
        }
        inst.sendStatus(2, Bundle().apply { putString("product_chooser_observation", summary) })
    }

    private fun tapButton(label: String) {
        fun find() = hostRoot()?.findAccessibilityNodeInfosByText(label)?.singleOrNull {
            it.text?.toString() == label && it.isClickable && it.isVisibleToUser && it.isEnabled
        }
        val ready = await(15_000) { find() != null }
        if (!ready) observeChooser(when (label) {
            "Load apps" -> "load_timeout"
            "Use selected app" -> "select_timeout"
            "Cancel" -> "cancel_timeout"
            "Approve app access" -> "review_timeout"
            else -> error("Unexpected synthetic chooser button")
        })
        assertTrue("Exact visible chooser button unavailable", ready)
        tap(requireNotNull(find()))
    }

    private fun allNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            result.add(node)
            assertTrue("Bounded visible chooser tree", result.size <= 1024)
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return result
    }

    private fun pickSyntheticApp() {
        val targetPkg = inst.context.packageName
        val targetClass = ProductChooserFixtureActivity::class.java.name
        val exact = "SilentExec chooser fixture\n\u2066$targetPkg\u2069\n\u2066$targetClass\u2069"
        val started = SystemClock.elapsedRealtime()
        fun remaining() = (15_000L - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L)
        assertTrue(await(remaining()) {
            hostRoot()?.findAccessibilityNodeInfosByText("Use selected app")?.any {
                it.text?.toString() == "Use selected app"
            } == true && main { activity.productChooserScrollStateForTest()?.idle == true }
        })
        val monitor = requireNotNull(main { activity.productChooserScrollStateForTest() })
        assertTrue(monitor.idle)
        fun currentIdle() = main { activity.productChooserScrollStateForTest() }?.takeIf {
            it.exactMonitor === monitor.exactMonitor && it.idle
        }
        repeat(32) {
            assertTrue("Original chooser deadline expired", remaining() > 0)
            val idle = requireNotNull(currentIdle())
            val root = requireNotNull(hostRoot())
            val matches = root.findAccessibilityNodeInfosByText("SilentExec chooser fixture").filter {
                it.text?.toString() == exact && it.isVisibleToUser
            }
            assertTrue(matches.size <= 1)
            if (matches.size == 1) {
                observeChooser("row_before_touch")
                // Reacquire the exact row after the observation and real
                // native idle. No stale coordinate, fallback or second tap.
                val freshRoot = requireNotNull(hostRoot())
                assertEquals(root.windowId, freshRoot.windowId)
                val fresh = freshRoot.findAccessibilityNodeInfosByText("SilentExec chooser fixture").singleOrNull {
                    it.text?.toString() == exact && it.isVisibleToUser &&
                        it.packageName?.toString() == ctx.packageName && it.windowId == freshRoot.windowId
                }
                assertNotNull("Exact fresh synthetic chooser row unavailable", fresh)
                tap(requireNotNull(fresh)) { row, bounds ->
                    assertEquals(exact, row.text?.toString())
                    assertEquals(freshRoot.windowId, row.windowId)
                    assertTrue(row.isClickable && row.isCheckable && !row.isChecked)
                    val parent = requireNotNull(row.parent)
                    assertTrue(parent.refresh())
                    assertEquals("android.widget.ListView", parent.className?.toString())
                    assertEquals(ctx.packageName, parent.packageName?.toString())
                    assertEquals(row.windowId, parent.windowId)
                    assertTrue(parent.isVisibleToUser && parent.isEnabled)
                    val listBounds = Rect().apply { parent.getBoundsInScreen(this) }
                    assertTrue("Exact row must be contained in visible ListView", listBounds.contains(bounds))
                    assertTrue(listBounds.contains(bounds.centerX(), bounds.centerY()))
                    assertTrue(freshRoot.refresh())
                    assertEquals(ctx.packageName, freshRoot.packageName?.toString())
                    assertEquals(row.windowId, requireNotNull(hostRoot()).windowId)
                    val rootBounds = Rect().apply { freshRoot.getBoundsInScreen(this) }
                    assertTrue(rootBounds.contains(bounds))
                    val nowIdle = requireNotNull(currentIdle())
                    assertEquals(idle.generation, nowIdle.generation)
                    assertTrue("Original chooser deadline expired", remaining() > 0)
                }
                observeChooser("row_after_touch")
                return
            }
            val list = allNodes(root).singleOrNull { it.className?.toString() == "android.widget.ListView" &&
                it.isVisibleToUser && it.isScrollable }
            assertNotNull("Synthetic chooser row unavailable", list)
            assertTrue(requireNotNull(list).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            // API31 AbsListView accessibility scroll is a 200ms FLING.
            // Wait for its native generation to advance and idle callback,
            // not a guessed sleep or a tap that merely stops scrolling.
            assertTrue("Actual native chooser scroll did not settle", await(remaining()) {
                currentIdle()?.let { it.generation > idle.generation } == true
            })
        }
        fail("Synthetic launcher row not reachable")
    }

    private fun awaitActualOpenReview() {
        val selected = "Selected application: SilentExec chooser fixture\n\u2066${inst.context.packageName}\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
        val expected = listOf("Review app access", "Your goal: $goal", selected,
            "This approval is only for opening this app, observing its screen, and proposing one action. No control may be clicked without a separate confirmation.")
        assertTrue("Exact visible first app-open review unavailable", await(15_000) {
            val root = hostRoot() ?: return@await false
            expected.all { label ->
                root.findAccessibilityNodeInfosByText(label).count {
                    it.text?.toString() == label && it.isVisibleToUser &&
                        it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
                } == 1
            } && root.findAccessibilityNodeInfosByText("Approve app access").count {
                it.text?.toString() == "Approve app access" && it.isVisibleToUser && it.isEnabled &&
                    it.isClickable && it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
            } == 1
        })
    }

    private fun assertNoProductTargetCreationYet() {
        // Isolated emulator, exact event tag only. Bounded, no raw log
        // output. The host runner independently validates final creation
        // records and requires exactly one selected synthetic target.
        val bytes = java.io.ByteArrayOutputStream()
        // API31 UiAutomationConnection uses Runtime.exec(String), not a
        // shell. Its wildcard filter argument must contain no shell quotes.
        ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(
            "logcat -b events -d -v brief wm_create_activity:V am_create_activity:V *:S")).use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                assertTrue(bytes.size() + n <= 1_048_576)
                bytes.write(buffer, 0, n)
            }
        }
        val data = bytes.toByteArray()
        assertTrue(data.isNotEmpty() && data.last() == 10.toByte())
        assertTrue(data.all { it == 10.toByte() || (it.toInt() and 255) in 32..126 })
        val expected = "${ctx.packageName}/${MainActivity::class.java.name}"
        val pattern = Regex("""I/wm_create_activity\( *([1-9][0-9]{0,9})\): \[([^\[\]\r\n]*)\]""")
        var hostCount = 0
        var headerSeen = false
        for (line in data.toString(Charsets.US_ASCII).dropLast(1).split("\n")) {
            if (line == "--------- beginning of events" && !headerSeen && hostCount == 0) {
                headerSeen = true; continue
            }
            val match = requireNotNull(pattern.matchEntire(line)) {
                // No raw line, unknown tag, component, payload, PID or
                // address in the failure. Fixed categories only.
                val kind = when {
                    line.isEmpty() -> "empty"
                    line.startsWith("--------- beginning of ") -> "unexpected_header"
                    line.startsWith("I/am_create_activity(") -> "legacy_tag"
                    line.startsWith("I/wm_create_activity(") -> "known_tag_schema"
                    line.length >= 2 && line[0] in "VDIWEF" && line[1] == '/' -> "other_tag_or_level"
                    else -> "unknown_format"
                }
                val lengthBucket = when (line.length) {
                    in 0..80 -> "short"
                    in 81..256 -> "medium"
                    else -> "long"
                }
                "Unexpected creation record: kind=$kind; length=$lengthBucket; host_count=$hostCount; header_seen=$headerSeen"
            }
            assertTrue(match.groupValues[1].toLong() in 1L..Int.MAX_VALUE.toLong())
            val fields = match.groupValues[2].split(",")
            assertEquals(8, fields.size)
            for (index in listOf(0, 1, 2, 7)) {
                assertTrue(fields[index].matches(Regex("-?(?:0|[1-9][0-9]{0,9})")))
                assertTrue(fields[index].toLong() in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
            }
            assertTrue(fields[0] == "0" && fields[2].toLong() >= 0)
            assertTrue(fields[3] == expected)
            assertTrue(fields.subList(4, 7).all { it == it.trim() && '"' !in it && '\\' !in it })
            hostCount++
            assertTrue(hostCount <= 1024)
        }
        assertTrue(hostCount > 0)
    }


    // Actual no-weight compatibility only, not the product proposal runner.
    // Only the sole checkable control of the exact signed synthetic target
    // can be selected. No model output or production route is injected.
    private fun actualOverlayCompatibility() {
        assertTrue(Settings.canDrawOverlays(ctx))
        assertEquals("com.silentexec.android.debug.test", inst.context.packageName)
        val service = requireNotNull(SilentExecAccessibilityService.get())
        val targetPackage = inst.context.packageName
        val originalWindow = requireNotNull(ui.rootInActiveWindow).windowId
        val exactActivity = activity
        val exactVm = vm
        fun current(): Boolean = SilentExecAccessibilityService.get() === service &&
            MainActivity.activeInstance === exactActivity && vm === exactVm &&
            exactVm.hasRuntimeAdmission() && !exactActivity.isDestroyed && !exactVm.llamaEngine.isLoaded()
        fun unchanged(): Boolean {
            val root = ui.rootInActiveWindow ?: return false
            if (!root.refresh() || root.packageName?.toString() != targetPackage ||
                root.windowId != originalWindow) return false
            val rows = root.findAccessibilityNodeInfosByText("Focus mode").filter {
                it.text?.toString() == "Focus mode"
            }
            val row = rows.singleOrNull() ?: return false
            if (!row.refresh() || row.packageName?.toString() != targetPackage ||
                row.windowId != originalWindow || row.text?.toString() != "Focus mode" ||
                !row.isCheckable || !row.isVisibleToUser || row.isChecked) return false
            return ui.rootInActiveWindow?.let {
                it.packageName?.toString() == targetPackage && it.windowId == originalWindow
            } == true
        }
        val originalFlags = ui.serviceInfo.flags
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        try {
            for (positive in listOf(false, true)) {
                assertTrue(current() && unchanged())
                assertFalse(ProductOverlayAdmissionFence.blocked())
                val overlay = ProductControlReviewOverlay(ctx)
                val outcome = AtomicReference<ProductControlReviewOverlay.Result?>(null)
                val workerFailure = AtomicReference<Throwable?>(null)
                val worker = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                    try {
                        val first = requireNotNull(service.observeStrictGenericDetailed("", StrictGenericObservationBudget(
                            externalCheck = { check(current()) })) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>)
                        val fresh = requireNotNull(service.observeStrictGenericDetailed("", StrictGenericObservationBudget(
                            externalCheck = { check(current()) })) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>)
                        check(first !== fresh && first.planningWindow == fresh.planningWindow)
                        check(fresh.planningWindow.packageName == targetPackage &&
                            fresh.planningWindow.windowId == originalWindow)
                        val exact = fresh.planningWindow.elements.filter { it.isCheckable && it.isClickable }.single()
                        check(exact.label == "Focus mode")
                        val prompt = requireNotNull(ProductCheckablePrompt.prepare(service, fresh, goal, { !current() }))
                        check(prompt.offeredCount == 1)
                        val proposal = requireNotNull(prompt.parseOnce("{\"action\":\"click\",\"id\":${exact.index}}", { !current() }))
                        check(proposal.label == "Focus mode" && !proposal.checkedBefore)
                        val app = "SilentExec chooser fixture\n\u2066$targetPackage\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
                        val reviewed = overlay.awaitReview(proposal, app, goal, ::current)
                        check(proposal.freshCurrent { !current() })
                        outcome.set(reviewed)
                    } catch (failure: Throwable) { workerFailure.set(failure) }
                }
                assertTrue(vm.agentModelWork.track(worker))
                try {
                    assertTrue(worker.start())
                    val app = "SilentExec chooser fixture\n\u2066$targetPackage\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
                    val expectedRows = listOf("Review one proposed control", "Selected application: $app",
                        "Your goal: $goal", "Control: Focus mode", "Checked state: Off → On",
                        "Review only. No control action runs in this qualification.")
                    val buttonLabel = if (positive) "Approve this control" else "Reject control"
                    fun button(): AccessibilityNodeInfo? {
                        val windows = ui.windows
                        if (windows.size > 16) return null
                        val owned = windows.filter { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }
                            .mapNotNull { w -> w.root?.takeIf { root ->
                                root.packageName?.toString() == ctx.packageName && root.windowId == w.id &&
                                root.refresh() && root.packageName?.toString() == ctx.packageName && root.windowId == w.id
                            } }
                        val root = owned.singleOrNull() ?: return null
                        fun exact(label: String): AccessibilityNodeInfo? {
                            val rows = root.findAccessibilityNodeInfosByText(label).filter { it.text?.toString() == label }
                            val row = rows.singleOrNull() ?: return null
                            return row.takeIf { it.refresh() && it.text?.toString() == label &&
                                it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId &&
                                it.isVisibleToUser }
                        }
                        if (!expectedRows.all { exact(it) != null }) return null
                        val b = exact(buttonLabel) ?: return null
                        if (!b.isEnabled) return null
                        val rb = Rect().apply { root.getBoundsInScreen(this) }
                        val bb = Rect().apply { b.getBoundsInScreen(this) }
                        return b.takeIf { !bb.isEmpty && rb.contains(bb) }
                    }
                    assertTrue("Actual strict owned overlay not ready; halt before model transfer",
                        await(15_000) { worker.isCompleted || button() != null } &&
                            !worker.isCompleted && button() != null)
                    assertTrue(ProductOverlayAdmissionFence.blocked() && vm.agentModelWork.hasOutstandingWork())
                    val competing = Job()
                    try { assertFalse(vm.agentModelWork.track(competing)) } finally { competing.cancel() }
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture",
                        if (positive) "actual_overlay_approve_ready_admission_blocked"
                        else "actual_overlay_reject_ready_admission_blocked") })
                    tap(requireNotNull(button())) { row, _ ->
                        assertEquals(buttonLabel, row.text?.toString())
                        assertEquals(row.windowId, requireNotNull(button()).windowId)
                    }
                    assertTrue("Exact overlay worker did not drain", await(35_000) {
                        worker.isCompleted && !vm.agentModelWork.hasOutstandingWork()
                    })
                    assertTrue("Actual strict overlay worker failed", workerFailure.get() == null)
                    if (positive) assertTrue(outcome.get() is ProductControlReviewOverlay.Result.Approved)
                    else assertSame(ProductControlReviewOverlay.Result.RejectedByUser, outcome.get())
                    assertFalse(ProductOverlayAdmissionFence.blocked())
                    assertTrue(unchanged())
                    assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture",
                        if (positive) "actual_overlay_approve_unchanged_no_weight"
                        else "actual_overlay_reject_unchanged_no_weight") })
                } finally {
                    overlay.cancel()
                    worker.cancel()
                    assertTrue("Owned overlay worker cleanup not acknowledged", await(5_000) {
                        worker.isCompleted && !vm.agentModelWork.hasOutstandingWork() &&
                            !ProductOverlayAdmissionFence.blocked()
                    })
                }
            }
        } finally { ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags } }
    }

    @Test fun actualVisibleChooserStagesOnlyAndRotationRevokes() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("productLauncherChooserFixture") == "true")
        assumeTrue(BuildConfig.DEBUG && ctx.packageName == "com.silentexec.android.debug")
        assumeTrue(android.os.Build.VERSION.SDK_INT == 31 &&
            android.os.Build.SUPPORTED_ABIS.contains("x86_64"))
        // The host fixture has already verified accessibility disabled
        // and no pre-existing user services. Read the actual Secure state
        // BEFORE acquiring UiAutomation: Android 12's automation service
        // itself sets ACCESSIBILITY_ENABLED to 1 while registered.
        val previousServices = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val previousEnabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED)
        assertTrue("Pre-automation user services must be empty", previousServices.isNullOrEmpty())
        assertTrue("Pre-automation accessibility must be disabled", previousEnabled == "0")
        ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        assertEquals("1", shell("getprop ro.kernel.qemu"))
        assertEquals("1", shell("settings get global airplane_mode_on"))
        assertEquals("0", shell("settings get global mobile_data"))
        assertTrue(shell("settings get global wifi_on") in setOf("0", "3"))
        assertTrue("Automation registration must not change the user-service list",
            shell("settings get secure enabled_accessibility_services") == (previousServices ?: "null"))
        assertEquals("Actual UiAutomation must own the enabled state", "1",
            shell("settings get secure accessibility_enabled"))
        inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_automation_registration_preflight") })
        val service = ComponentName(ctx, SilentExecAccessibilityService::class.java).flattenToString()
        assertEquals("com.silentexec.android.debug/com.silentexec.android.exec.SilentExecAccessibilityService", service)
        try {
            assertEquals("", shell("settings put secure enabled_accessibility_services $service"))
            assertEquals("", shell("settings put secure accessibility_enabled 1"))
            assertTrue(await(20_000) { SilentExecAccessibilityService.get() != null })
            val settings = AppSettings(ctx)
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.executionMode = ExecutionMode.INTERACTIVE
            settings.fastRouterEnabled = true
            settings.onboardingReadinessShown = true
            settings.setLanguageAndApply("en")
            activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            main {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
            }
            assertTrue(await(20_000) { main {
                MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                    vm.hasRuntimeAdmission() && vm.chatState.historyLoaded && !vm.chatState.historyInteractionBlocked
            } })
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            assertTrue(await(8_000) { main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode } })
            val prior = main { vm.chatState.composerText }
            val exact = hasText(prior.ifEmpty { "What should I do?" })
            compose.onNode(hasSetTextAction() and (exact or hasAnyDescendant(exact)))
                .assertIsDisplayed().assertIsEnabled().performTextReplacement(goal)
            compose.waitForIdle()
            assertEquals(goal, main { vm.chatState.composerText })
            assertTrue(main { activity.enableProductReviewQualificationForTest() })
            compose.onNodeWithTag("product_select_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            tapButton("Load apps")
            pickSyntheticApp()
            tapButton("Use selected app")
            assertTrue(await(15_000) { main { activity.productLauncherDraftForTest() != null } })
            val selection = requireNotNull(main { activity.productLauncherDraftForTest() })
            assertEquals(goal, selection.origin.exactDraft)
            assertEquals(inst.context.packageName, selection.stamp.identity.packageName)
            assertEquals(ProductChooserFixtureActivity::class.java.name, selection.stamp.identity.activityName)
            assertEquals("SilentExec chooser fixture", selection.stamp.displayedLabel)
            assertTrue(selection.stamp.valid())
            assertEquals(ctx.packageName, requireNotNull(hostRoot()).packageName?.toString())
            assertEquals(goal, main { vm.chatState.composerText })
            assertTrue(main { vm.activeEngine == null && !vm.agentModelWork.hasOutstandingWork() && !vm.uiState.isRunning })
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_visible_draft_only") })

            // The actual visible Agent workspace is the normal qualification
            // entry. App-open review is distinct from choosing the app.
            assertNull(main { activity.productAppOpenApprovalForTest() })
            compose.onNodeWithTag("product_review_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            awaitActualOpenReview()
            tapButton("Cancel")
            assertTrue(await(5_000) { main { activity.hasWindowFocus() && !vm.agentModelWork.hasOutstandingWork() } })
            assertSame(selection, main { activity.productLauncherDraftForTest() })
            assertNull(main { activity.productAppOpenApprovalForTest() })
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_open_review_cancel_no_dispatch") })

            compose.onNodeWithTag("product_review_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            awaitActualOpenReview()
            tapButton("Approve app access")
            assertTrue(await(15_000) { main { activity.productAppOpenApprovalForTest() != null } })
            val approved = requireNotNull(main { activity.productAppOpenApprovalForTest() })
            assertSame(selection, approved.selection)
            assertEquals(goal, approved.selection.staged.exactGoal)
            assertEquals(ctx.packageName, requireNotNull(hostRoot()).packageName?.toString())
            assertTrue(main { vm.activeEngine == null && !vm.agentModelWork.hasOutstandingWork() && !vm.uiState.isRunning })
            assertFalse(vm.llamaEngine.isLoaded())
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_open_review_positive_no_dispatch") })


            // An actual composer edit revokes the prior approval. Restore
            // the goal; it must not revive the earlier selection/approval.
            compose.onNode(hasSetTextAction() and (hasText(goal) or hasAnyDescendant(hasText(goal))))
                .performTextReplacement("Different safe goal")
            compose.waitForIdle()
            assertNull(main { activity.productAppOpenApprovalForTest() })
            compose.onNode(hasSetTextAction() and (hasText("Different safe goal") or hasAnyDescendant(hasText("Different safe goal"))))
                .performTextReplacement(goal)
            compose.waitForIdle()
            assertNull(main { activity.productAppOpenApprovalForTest() })
            compose.onNodeWithTag("product_select_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            tapButton("Load apps")
            pickSyntheticApp()
            val old = activity
            main { old.recreate() }
            assertTrue(await(20_000) { main {
                val newOwner = MainActivity.activeInstance
                old.isDestroyed && newOwner != null && newOwner !== old && newOwner.hasWindowFocus() &&
                    newOwner.lifecycle.currentState == Lifecycle.State.RESUMED
            } })
            activity = requireNotNull(main { MainActivity.activeInstance })
            main { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
            assertNull(main { old.productLauncherDraftForTest() })
            assertNull(main { activity.productLauncherDraftForTest() })
            assertEquals(goal, main { vm.chatState.composerText })
            assertTrue(main { vm.activeEngine == null && !vm.agentModelWork.hasOutstandingWork() && !vm.uiState.isRunning })
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_rotation_revoked_no_dispatch") })

            // Actual owned worker enters a deterministic noncooperative
            // test seam before any launcher query. Rotate while held.
            val hold = ProductChooserReadHold()
            try {
                assertTrue(main { activity.openProductLauncherDraftChooserForTest(hold) })
                tapButton("Load apps")
                assertTrue("Synthetic read did not enter", hold.awaitEntered(10_000L))
                assertFalse(hold.hasExited())
                assertTrue(main { vm.agentModelWork.hasOutstandingWork() })
                val oldHeld = activity
                val retained = vm
                main { oldHeld.recreate() }
                assertTrue(await(20_000) { main {
                    val newOwner = MainActivity.activeInstance
                    oldHeld.isDestroyed && newOwner != null && newOwner !== oldHeld &&
                        newOwner.hasWindowFocus() && newOwner.lifecycle.currentState == Lifecycle.State.RESUMED
                } })
                activity = requireNotNull(main { MainActivity.activeInstance })
                main { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
                assertSame(retained, vm)
                assertFalse("Rotation must not finish the held read", hold.hasExited())
                assertTrue(main { vm.agentModelWork.hasOutstandingWork() })
                assertFalse("New Activity must not admit while old read drains",
                    main { activity.openProductLauncherDraftChooserForTest() })
                assertNull(main { activity.productLauncherDraftForTest() })
                assertTrue(main { vm.activeEngine == null && !vm.uiState.isRunning })
                assertFalse(vm.llamaEngine.isLoaded())
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_held_read_rotation_new_owner_blocked") })

                hold.releaseForTest()
                assertTrue("Exact counted read did not drain", await(10_000) {
                    hold.hasExited() && !vm.agentModelWork.hasOutstandingWork()
                })
                assertNull(main { activity.productLauncherDraftForTest() })
                assertTrue("Chooser must be available after actual drain",
                    main { activity.openProductLauncherDraftChooserForTest() })
                tapButton("Cancel")
                assertTrue(await(5_000) { main { activity.hasWindowFocus() } })
                assertTrue(main { vm.activeEngine == null && !vm.uiState.isRunning &&
                    !vm.agentModelWork.hasOutstandingWork() })
                assertFalse(vm.llamaEngine.isLoaded())
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_held_read_drain_new_owner_available") })

                fun selectAndApprove() {
                    assertTrue(main { activity.enableProductReviewQualificationForTest() })
                    compose.onNodeWithTag("product_select_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    tapButton("Load apps")
                    pickSyntheticApp()
                    tapButton("Use selected app")
                    assertTrue(await(15_000) { main { activity.productLauncherDraftForTest() != null } })
                    compose.onNodeWithTag("product_review_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    awaitActualOpenReview()
                    tapButton("Approve app access")
                    assertTrue(await(15_000) { main { activity.productAppOpenApprovalForTest() != null } })
                }

                // Stop on a real counted worker before any read or dispatch.
                selectAndApprove()
                val stopHold = ProductChooserReadHold()
                try {
                    assertTrue(main { activity.armProductOpenHoldForTest(stopHold) })
                    compose.onNodeWithTag("product_open_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    assertTrue("Actual open worker must enter", stopHold.awaitEntered(10_000L))
                    assertTrue(main { vm.activeEngine != null && vm.uiState.isRunning &&
                        vm.agentModelWork.hasOutstandingWork() })
                    compose.onNode(hasClickAction() and hasText("Stop agent task"))
                        .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
                    assertTrue(await(5_000) { main { vm.activeEngine == null && !vm.uiState.isRunning } })
                    assertFalse(stopHold.hasExited())
                    stopHold.releaseForTest()
                    assertTrue(await(10_000) { stopHold.hasExited() && !vm.agentModelWork.hasOutstandingWork() })
                    assertNull(main { activity.productOpenOutcomeForTest() })
                    assertEquals(ctx.packageName, requireNotNull(hostRoot()).packageName?.toString())
                    assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    assertFalse(vm.llamaEngine.isLoaded())
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_open_stop_before_dispatch") })
                } finally { stopHold.releaseForTest() }

                selectAndApprove()
                assertNull(main { activity.productOpenOutcomeForTest() })
                assertNoProductTargetCreationYet()
                compose.onNodeWithTag("product_open_app").assertIsDisplayed().assertIsEnabled()
                    .performTouchInput { click() }
                assertTrue("Exact product observed terminal missing", await(15_000) {
                    main { activity.productOpenOutcomeForTest() ==
                        com.silentexec.android.exec.AgentOrchestrator.ProductOpenOutcome.APP_OBSERVED }
                })
                val target = requireNotNull(ui.rootInActiveWindow)
                assertEquals(inst.context.packageName, target.packageName?.toString())
                assertTrue(target.refresh())
                assertEquals(inst.context.packageName, target.packageName?.toString())
                val exactLabel = target.findAccessibilityNodeInfosByText("Synthetic observe target").singleOrNull {
                    it.text?.toString() == "Synthetic observe target" && it.isVisibleToUser &&
                        it.packageName?.toString() == inst.context.packageName && it.windowId == target.windowId
                }
                assertNotNull(exactLabel)
                val checkbox = target.findAccessibilityNodeInfosByText("Focus mode").singleOrNull {
                    it.text?.toString() == "Focus mode" && it.isVisibleToUser &&
                        it.packageName?.toString() == inst.context.packageName && it.windowId == target.windowId
                }
                assertNotNull(checkbox)
                assertTrue(requireNotNull(checkbox).refresh())
                assertTrue(checkbox.isCheckable && !checkbox.isChecked)
                assertTrue(main { vm.activeEngine == null && !vm.uiState.isRunning &&
                    !vm.agentModelWork.hasOutstandingWork() })
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertFalse(vm.llamaEngine.isLoaded())
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_selected_app_observed_no_control") })
                if (InstrumentationRegistry.getArguments().getString("productOverlayCompatibilityFixture") == "true")
                    actualOverlayCompatibility()

            } finally { hold.releaseForTest() }
        } finally {
            if (::activity.isInitialized) main { activity.finish() }
            // Restore only the actual previously empty user-service list.
            // The outer host gate verifies the enabled state after the
            // instrumentation-owned UiAutomation unregisters.
            if (previousServices == null) shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services ''")
            shell("settings put secure accessibility_enabled 0")
        }
    }
}
