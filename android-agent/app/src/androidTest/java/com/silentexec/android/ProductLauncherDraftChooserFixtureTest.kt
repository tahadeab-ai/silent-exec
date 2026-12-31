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

import android.app.Dialog
import android.view.KeyEvent
import android.view.KeyCharacterMap
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.Platform
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.core.StrictClickCheckpointLease
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.ExplicitAppLaunchDispatch
import com.silentexec.android.exec.SensitiveScreenGuard
import com.silentexec.android.exec.StrictGenericActionGate
import com.silentexec.android.exec.StrictGenericAndroidDirectDriver
import com.silentexec.android.exec.StrictGenericDetailedResult
import com.silentexec.android.exec.StrictGenericObservationBudget
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import com.silentexec.android.ui.ProductLauncherDraftSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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

    private fun assertNoProductTargetCreationYet(expectedTargetCount: Int = 0) {
        require(expectedTargetCount in 0..1)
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
        val expectedTarget = "${inst.context.packageName}/${ProductChooserFixtureActivity::class.java.name}"
        var hostCount = 0
        var targetCount = 0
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
            assertTrue(fields[3] == expected || (expectedTargetCount == 1 && fields[3] == expectedTarget && hostCount > 0))
            assertTrue(fields.subList(4, 7).all { it == it.trim() && '"' !in it && '\\' !in it })
            if (fields[3] == expected) hostCount++ else targetCount++
            assertTrue(hostCount + targetCount <= 1024 && targetCount <= expectedTargetCount)
        }
        assertTrue(hostCount > 0 && targetCount == expectedTargetCount)
    }


    // A private exact state machine of the isolated fixture, not product
    // consent or a transferable permission. Only genuine review touch can
    // transition into the one-use reopen phase. No click capability exists.
    private class ForegroundFixtureFence(private val stagedAt: Long, private val deadline: Long) {
        enum class Phase { TARGET, HOST, DIALOG, REJECTED, APPROVED, READY, CLAIMED, SETTLED, REVOKED }
        private val state = AtomicReference(Phase.TARGET)
        fun phase() = state.get()
        fun revoke() {
            while (true) {
                val before = state.get()
                if (before == Phase.REVOKED || before == Phase.SETTLED) return
                if (state.compareAndSet(before, Phase.REVOKED)) return
            }
        }
        fun currentAt(now: Long, identityCurrent: Boolean): Boolean {
            if (!identityCurrent || now < stagedAt || now >= deadline) {
                revoke()
                return false
            }
            return state.get() != Phase.REVOKED
        }
        fun hostFocus(focused: Boolean) {
            while (true) {
                val before = state.get()
                val after = when {
                    focused && before == Phase.TARGET -> Phase.HOST
                    focused && before == Phase.APPROVED -> Phase.READY
                    !focused && before in setOf(Phase.HOST, Phase.READY) -> Phase.REVOKED
                    else -> return
                }
                if (state.compareAndSet(before, after)) return
            }
        }
        fun show() = state.compareAndSet(Phase.HOST, Phase.DIALOG)
        fun choose(positive: Boolean) = state.compareAndSet(Phase.DIALOG,
            if (positive) Phase.APPROVED else Phase.REJECTED)
        // Exact atomic phase also carries the host focus and synchronous
        // owner/session/settings mutation revocation witness. Callers pass
        // fresh cheap owner/service/clock checks at the actual marker claim
        // and again at settlement, never a pre-lock cached eligibility bit.
        fun claim(now: Long, identityCurrent: Boolean): Boolean =
            currentAt(now, identityCurrent) && state.compareAndSet(Phase.READY, Phase.CLAIMED)
        fun settle(now: Long, identityCurrent: Boolean): Boolean =
            currentAt(now, identityCurrent) && state.compareAndSet(Phase.CLAIMED, Phase.SETTLED)
    }

    private fun foregroundFenceDeterministicChecks() {
        fun ready(): ForegroundFixtureFence = ForegroundFixtureFence(10L, 100L).also {
            it.hostFocus(true); assertTrue(it.show()); assertTrue(it.choose(true)); it.hostFocus(true)
        }
        val expiredClaim = ready()
        assertFalse(expiredClaim.claim(100L, true))
        assertFalse(expiredClaim.claim(99L, true))
        val lostIdentity = ready()
        assertFalse(lostIdentity.currentAt(50L, false))
        assertFalse(lostIdentity.claim(51L, true))
        val lostFocus = ready()
        lostFocus.hostFocus(false)
        assertFalse(lostFocus.claim(50L, true))
        val revokedSettlement = ready()
        assertTrue(revokedSettlement.claim(50L, true))
        revokedSettlement.revoke()
        assertFalse(revokedSettlement.settle(51L, true))
        val expiredSettlement = ready()
        assertTrue(expiredSettlement.claim(99L, true))
        assertFalse(expiredSettlement.settle(100L, true))
        assertFalse(expiredSettlement.settle(99L, true))
        val changedServiceAfterClaim = ready()
        assertTrue(changedServiceAfterClaim.claim(50L, true))
        assertFalse(changedServiceAfterClaim.settle(51L, false))
        assertFalse(changedServiceAfterClaim.settle(52L, true))
        val settled = ready()
        assertTrue(settled.claim(50L, true))
        assertTrue(settled.settle(51L, true))
        settled.revoke()
        assertEquals(ForegroundFixtureFence.Phase.SETTLED, settled.phase())
        assertFalse(settled.settle(52L, true))
        inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "foreground_reopen_fence_regressions") })
    }

    private class ForegroundFixtureButton(context: android.content.Context,
        private val invalid: () -> Unit) : Button(context) {
        init { filterTouchesWhenObscured = true }
        override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
            if (event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                        MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0) {
                invalid(); return false
            }
            return super.onFilterTouchEventForSecurity(event)
        }
        override fun performClick(): Boolean = false
    }

    // Android's real quick-switch gesture (two APP_SWITCH key presses).
    // No private activity launch, task reorder, shell start, coordinate
    // fallback, or direct MainActivity callback. The following foreground
    // assertion, not the injected events, proves exact same-owner return.
    private fun quickSwitchPreviousTask() {
        val started = SystemClock.uptimeMillis()
        repeat(2) {
            val now = SystemClock.uptimeMillis()
            assertTrue(now - started <= 300L)
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val event = KeyEvent(now, SystemClock.uptimeMillis(), action,
                    KeyEvent.KEYCODE_APP_SWITCH, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD,
                    0, 0, InputDevice.SOURCE_KEYBOARD)
                assertTrue(ui.injectInputEvent(event, true))
            }
        }
    }

    private fun actualForegroundReviewCompatibility(selection: ProductLauncherDraftSelection) {
        val targetPackage = inst.context.packageName
        assertEquals("com.silentexec.android.debug.test", targetPackage)
        assertEquals(targetPackage, selection.stamp.identity.packageName)
        assertEquals(ProductChooserFixtureActivity::class.java.name, selection.stamp.identity.activityName)
        assertEquals(goal, selection.staged.exactGoal)
        assertSame(activity, selection.origin.owner)
        assertTrue(selection.stamp.valid())
        val service = requireNotNull(SilentExecAccessibilityService.get())
        val exactActivity = activity
        val exactVm = vm
        val session = main { vm.chatState.activeSessionId }
        val settings = AppSettings(ctx)
        val exactModel = settings.modelSelectionStamp()
        val deadline = selection.staged.stagedAtMs + 120_000L
        val targetWindow = requireNotNull(ui.rootInActiveWindow).windowId
        val identity = selection.stamp.identity

        fun unchanged(): Boolean {
            val root = ui.rootInActiveWindow ?: return false
            if (!root.refresh() || root.packageName?.toString() != targetPackage ||
                root.windowId != targetWindow) return false
            val row = root.findAccessibilityNodeInfosByText("Focus mode").filter {
                it.text?.toString() == "Focus mode"
            }.singleOrNull() ?: return false
            return row.refresh() && row.packageName?.toString() == targetPackage &&
                row.windowId == targetWindow && row.text?.toString() == "Focus mode" &&
                row.isCheckable && row.isVisibleToUser && !row.isChecked &&
                ui.rootInActiveWindow?.let {
                    it.packageName?.toString() == targetPackage && it.windowId == targetWindow
                } == true
        }

        fun exactActiveHost(): Boolean = main {
            MainActivity.activeInstance === exactActivity && !exactActivity.isDestroyed &&
                exactActivity.hasWindowFocus() && exactActivity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                vm === exactVm && exactVm.hasRuntimeAdmission() && exactVm.chatState.activeSessionId == session
        } && hostRoot() != null

        foregroundFenceDeterministicChecks()
        for (positive in listOf(false, true)) {
            // Previous rejection cannot transfer consent. A fresh strict
            // capture is required in the original actual target window.
            assertTrue("Exact synthetic control unchanged before capture", unchanged())
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            val fence = ForegroundFixtureFence(selection.staged.stagedAtMs, deadline)
            val installed = Any()
            val captured = CountDownLatch(1)
            val decided = CountDownLatch(1)
            val outcome = AtomicReference<String?>(null)
            val failure = AtomicReference<String?>(null)
            var dialog: Dialog? = null
            val hostDecor = main { exactActivity.window.decorView }
            val hostListener = ViewTreeObserver.OnWindowFocusChangeListener { focused -> fence.hostFocus(focused) }
            // Cheap exact referential evidence only inside checkpoint
            // locks. The synchronous MainActivity mutation/new-intent/
            // destroy/Stop hook and host-focus CAS carry session/revision
            // invalidation. Any observed mismatch irreversibly burns it.
            fun identityCurrent() = SilentExecAccessibilityService.get() === service &&
                MainActivity.activeInstance === exactActivity
            fun fastCurrent() = fence.currentAt(SystemClock.elapsedRealtime(), identityCurrent())
            fun current(): Boolean {
                if (!fastCurrent()) return false
                val eligible = !exactActivity.isDestroyed && exactVm.hasRuntimeAdmission() &&
                    settings.inferenceSource == InferenceSource.OFFLINE &&
                    settings.executionMode == ExecutionMode.INTERACTIVE && settings.fastRouterEnabled &&
                    settings.modelSelectionStamp() == exactModel && !exactVm.llamaEngine.isLoaded()
                if (!eligible) { fence.revoke(); return false }
                return fastCurrent()
            }
            fun hostOwned() = current() && fence.phase() == ForegroundFixtureFence.Phase.READY &&
                exactActiveHost()
            val worker = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                val lock = Any()
                var lease: StrictClickCheckpointLease? = null
                var stage = "initial_strict_capture"
                try {
                    check(current())
                    val initial = requireNotNull(service.observeStrictGenericDetailed("", StrictGenericObservationBudget(
                        externalCheck = { check(current()) })) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>)
                    val fresh = requireNotNull(service.observeStrictGenericDetailed("", StrictGenericObservationBudget(
                        externalCheck = { check(current()) })) as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>)
                    check(initial !== fresh && initial.planningWindow == fresh.planningWindow &&
                        fresh.planningWindow.packageName == targetPackage && fresh.planningWindow.windowId == targetWindow)
                    val row = fresh.planningWindow.elements.filter { it.isCheckable && it.isClickable }.single()
                    check(row.label == "Focus mode")
                    val ids = setOf(row.index)
                    val ticket = requireNotNull(StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(fresh.planningWindow),
                        CompactAgentTargetAdmission(ids, ids, emptySet()),
                        StrictGenericActionGate.Request(StrictGenericActionGate.Kind.CLICK,
                            StrictGenericActionGate.Target.Id(row.index))))
                    val original = requireNotNull(StrictGenericAndroidDirectDriver.create(service, ticket, fresh, ""))
                    check(original.readCheckableForReview { !current() } == false)
                    captured.countDown()
                    stage = "wait_visible_review"
                    while (current() && !decided.await(25, TimeUnit.MILLISECONDS)) { /* bounded by original deadline */ }
                    if (!current()) { outcome.set("revoked"); return@launch }
                    if (fence.phase() == ForegroundFixtureFence.Phase.REJECTED) {
                        outcome.set("rejected"); return@launch
                    }
                    // Actual dialog dismissed; exact same host must regain
                    // focus. No launch until this distinct approval is ready.
                    val until = minOf(deadline, SystemClock.elapsedRealtime() + 5_000L)
                    while (current() && fence.phase() == ForegroundFixtureFence.Phase.APPROVED &&
                        SystemClock.elapsedRealtime() < until) SystemClock.sleep(25)
                    stage = "host_reopen_scope"
                    check(hostOwned())
                    val cmd = ActionCommand(ActionType.OPEN_ANDROID_APP, target = targetPackage,
                        platform = Platform.ANDROID, confidence = 1.0)
                    fun allowed() = SafetyGate.evaluate(cmd) !is SafetyDecision.Block
                    fun safeHost(): String? {
                        if (!hostOwned()) return null
                        val observed = service.observeFastLaunchForeground()
                        return observed.signatureHash.takeIf {
                            observed.packageName == ctx.packageName && it.startsWith("${ctx.packageName}|") &&
                                it.removePrefix("${ctx.packageName}|").toIntOrNull()?.let { n -> n >= 0 } == true &&
                                observed.elements.isEmpty() && observed.planningWindow == null &&
                                observed.indexedTargets == null &&
                                SensitiveScreenGuard.evaluate(1, cmd, null, uiStrings = observed.elements) == null &&
                                allowed() && hostOwned()
                        }
                    }
                    stage = "host_reopen_identity"
                    val before = requireNotNull(safeHost())
                    val launch = AndroidExplicitAppLaunchDriver.forProductStagedSelection(ctx, selection.lookup,
                        selection.staged, service, ::hostOwned, { !current() })
                    check(launch.stillEligible(identity))
                    lease = synchronized(lock) {
                        if (fence.phase() == ForegroundFixtureFence.Phase.READY && fastCurrent())
                            TaskStateStore.beginStrictClickCheckpoint(ctx, strictGenericReviewCheckpoint())
                        else null
                    }
                    val owned = requireNotNull(lease)
                    stage = "exact_reopen_dispatch"
                    val launched = ExplicitAppLaunchDispatch(identity, ctx.packageName).run(launch,
                        claimAdmission = { selected ->
                            val host = safeHost()
                            val freshEligible = host == before && allowed() && current()
                            synchronized(lock) {
                                if (!freshEligible || selected != identity || !fastCurrent() ||
                                    fence.phase() != ForegroundFixtureFence.Phase.READY) return@synchronized false
                                var claimed = false
                                val marker = TaskStateStore.claimStrictClickCheckpoint(owned) {
                                    // Marker IO may take time. Re-read the
                                    // deadline/actual identities now, then
                                    // compete atomically with focus/revoke.
                                    claimed = fence.claim(SystemClock.elapsedRealtime(), identityCurrent())
                                }
                                marker && claimed
                            }
                        }, cancelled = { !current() })
                    // No action is dispatched. Exact original node/window,
                    // full strict sensitive guard and original checked state
                    // are mandatory after this real typed app reopen.
                    stage = "original_target_reproof"
                    val result = when {
                        launched != ExplicitAppLaunchDispatch.Outcome.APP_VISIBLE -> "reopen_not_verified"
                        !current() -> "scope_revoked"
                        !launch.stillEligible(identity) -> "stamp_reproof_unavailable"
                        service.verifyFastLaunchActivePackage() != targetPackage -> "target_not_active"
                        original.readCheckableForReview { !current() } != false -> "original_reproof_unavailable"
                        !current() || service.verifyFastLaunchActivePackage() != targetPackage -> "target_scope_lost"
                        else -> "reopened_original_unchanged"
                    }
                    if (result == "reopened_original_unchanged") {
                        val scopeFresh = current()
                        val settled = synchronized(lock) {
                            // A revoke/expiry that wins before settlement
                            // leaves the durable marker for review. No
                            // verification is published before exact retire.
                            if (!scopeFresh || !fence.settle(SystemClock.elapsedRealtime(), identityCurrent())) false
                            else {
                                check(TaskStateStore.retireStrictClickCheckpoint(owned))
                                true
                            }
                        }
                        outcome.set(if (settled) "reopened_original_unchanged" else "settlement_revoked")
                    } else {
                        // Keep any uncertain durable checkpoint. No new
                        // selection, rebind, retry, or second launch.
                        outcome.set(result)
                    }
                } catch (_: Exception) { failure.set(stage) }
                finally {
                    lease?.let { owned ->
                        if (!synchronized(lock) { TaskStateStore.releaseStrictClickCheckpointAfterDrain(owned) })
                            failure.set("lease_release_unavailable")
                    }
                    captured.countDown()
                }
            }
            try {
                assertTrue(main {
                    exactActivity.installForegroundReviewInvalidationForTest(installed) { fence.revoke(); decided.countDown() }
                })
                main {
                    assertFalse(exactActivity.hasWindowFocus())
                    assertTrue(hostDecor.viewTreeObserver.isAlive)
                    hostDecor.viewTreeObserver.addOnWindowFocusChangeListener(hostListener)
                }
                assertTrue(exactVm.agentModelWork.track(worker))
                assertTrue(worker.start())
                assertTrue(captured.await(15, TimeUnit.SECONDS))
                assertNull("Actual strict capture failed (fixed stage)", failure.get())
                assertFalse(worker.isCompleted)
                quickSwitchPreviousTask()
                assertTrue("Real Recents must return to same exact host Activity",
                    await(10_000) { exactActiveHost() && fence.phase() == ForegroundFixtureFence.Phase.HOST })
                assertTrue(current() && exactVm.agentModelWork.hasOutstandingWork())
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture",
                    if (positive) "actual_foreground_approve_same_host" else "actual_foreground_reject_same_host") })

                val app = "SilentExec chooser fixture\n\u2066$targetPackage\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
                val rows = listOf("Review one proposed control", "Selected application: $app",
                    "Your goal: $goal", "Control: Focus mode", "Checked state: Off → On",
                    "Review only. Approving reopens the app; no control action runs.")
                main {
                    check(current() && fence.show())
                    val d = Dialog(exactActivity)
                    dialog = d
                    val root = LinearLayout(exactActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        val pad = (16 * resources.displayMetrics.density).toInt()
                        setPadding(pad, pad, pad, pad)
                    }
                    val labels = rows.map { value ->
                        TextView(exactActivity).apply { text = value; textSize = 16f; root.addView(this) }
                    }
                    fun invalid() { fence.revoke(); decided.countDown(); d.dismiss() }
                    fun button(label: String, approve: Boolean): ForegroundFixtureButton {
                        var downTime = -1L
                        var pointerId = -1
                        var device = -1
                        var pressedAt = -1L
                        return ForegroundFixtureButton(exactActivity, ::invalid).apply {
                            text = label
                            setOnTouchListener { view, event ->
                                val decor = d.window?.decorView ?: run { invalid(); return@setOnTouchListener true }
                                val rootBounds = Rect()
                                val buttonBounds = Rect()
                                val valid = current() && fence.phase() == ForegroundFixtureFence.Phase.DIALOG &&
                                    d.isShowing && decor.hasWindowFocus() && exactActivity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                                    exactVm.chatState.activeSessionId == session && view === this &&
                                    view.isShown && view.isEnabled && view.windowToken === decor.windowToken &&
                                    root.getGlobalVisibleRect(rootBounds) && labels.zip(rows).all { (tv, expected) ->
                                        val b = Rect()
                                        tv.isShown && tv.windowToken === decor.windowToken && tv.text.toString() == expected &&
                                            tv.getGlobalVisibleRect(b) && rootBounds.contains(b) &&
                                            b.width() == tv.width && b.height() == tv.height
                                    } && view.getGlobalVisibleRect(buttonBounds) && rootBounds.contains(buttonBounds) &&
                                    buttonBounds.width() == view.width && buttonBounds.height() == view.height &&
                                    !buttonBounds.isEmpty && event.pointerCount == 1 && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                                    event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) == 0 &&
                                    event.x >= 0 && event.y >= 0 && event.x < view.width && event.y < view.height && text.toString() == label
                                if (!valid) { invalid(); return@setOnTouchListener true }
                                val now = SystemClock.elapsedRealtime()
                                when (event.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        if (downTime >= 0) invalid()
                                        else { downTime = event.downTime; pointerId = event.getPointerId(0)
                                            device = event.deviceId; pressedAt = now }
                                    }
                                    MotionEvent.ACTION_UP -> {
                                        if (downTime < 0 || downTime != event.downTime || pointerId != event.getPointerId(0) ||
                                            device != event.deviceId || now - pressedAt !in 0L..1_000L ||
                                            !fence.choose(approve)) invalid()
                                        else { decided.countDown(); d.dismiss() }
                                    }
                                    MotionEvent.ACTION_MOVE -> if (downTime != event.downTime ||
                                        pointerId != event.getPointerId(0) || device != event.deviceId) invalid()
                                    else -> invalid()
                                }
                                true
                            }
                        }
                    }
                    root.addView(button("Reject control", false))
                    root.addView(button("Approve and reopen app", true))
                    d.setContentView(root)
                    var shownFocus = false
                    val decor = requireNotNull(d.window).decorView
                    val listener = ViewTreeObserver.OnWindowFocusChangeListener { focus ->
                        if (focus) shownFocus = true
                        else if (shownFocus && fence.phase() == ForegroundFixtureFence.Phase.DIALOG) invalid()
                    }
                    decor.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                    d.setOnDismissListener {
                        if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                        if (fence.phase() == ForegroundFixtureFence.Phase.DIALOG) fence.revoke()
                        decided.countDown()
                    }
                    d.show()
                    d.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                }
                val buttonLabel = if (positive) "Approve and reopen app" else "Reject control"
                fun visibleButton(): AccessibilityNodeInfo? {
                    val root = hostRoot() ?: return null
                    if (!root.refresh() || root.packageName?.toString() != ctx.packageName) return null
                    fun exact(label: String): AccessibilityNodeInfo? =
                        root.findAccessibilityNodeInfosByText(label).filter { it.text?.toString() == label }.singleOrNull()?.takeIf {
                            it.refresh() && it.text?.toString() == label && it.isVisibleToUser &&
                                it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
                        }
                    if (!rows.all { exact(it) != null }) return null
                    return exact(buttonLabel)?.takeIf { it.isEnabled }
                }
                assertTrue("Actual owned review not fully visible", await(15_000) {
                    fence.phase() == ForegroundFixtureFence.Phase.DIALOG && visibleButton() != null
                })
                tap(requireNotNull(visibleButton())) { row, _ ->
                    assertEquals(buttonLabel, row.text?.toString())
                    assertEquals(row.windowId, requireNotNull(visibleButton()).windowId)
                }
                assertTrue("Actual counted foreground review did not drain", await(20_000) {
                    worker.isCompleted && !exactVm.agentModelWork.hasOutstandingWork()
                })
                assertNull("Strict foreground worker failed (fixed stage)", failure.get())
                if (!positive) {
                    assertEquals("rejected", outcome.get())
                    assertTrue(await(5_000) { exactActiveHost() })
                    assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    assertFalse(fence.claim(SystemClock.elapsedRealtime(), identityCurrent()))
                    assertNoProductTargetCreationYet(expectedTargetCount = 1)
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_foreground_reject_no_dispatch") })
                } else {
                    assertEquals("Exact original window/handle/state cannot be re-proven; halt before model",
                        "reopened_original_unchanged", outcome.get())
                    assertTrue(unchanged())
                    assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    assertFalse(fence.claim(SystemClock.elapsedRealtime(), identityCurrent()))
                    assertNoProductTargetCreationYet(expectedTargetCount = 1)
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_foreground_approve_reopened_original_no_control") })
                }
            } finally {
                fence.revoke(); decided.countDown()
                main {
                    dialog?.dismiss()
                    if (hostDecor.viewTreeObserver.isAlive) hostDecor.viewTreeObserver.removeOnWindowFocusChangeListener(hostListener)
                    exactActivity.removeForegroundReviewInvalidationForTest(installed)
                }
                worker.cancel()
                assertTrue("Actual foreground worker not drained", await(5_000) {
                    worker.isCompleted && !exactVm.agentModelWork.hasOutstandingWork()
                })
            }
            if (!positive) {
                quickSwitchPreviousTask()
                assertTrue("Actual user quick-switch must preserve original target window", await(10_000) { unchanged() })
            }
        }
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
                val reviewedSelection = requireNotNull(main { activity.productAppOpenApprovalForTest() }).selection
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
                if (InstrumentationRegistry.getArguments().getString("productForegroundReviewFixture") == "true")
                    actualForegroundReviewCompatibility(reviewedSelection)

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
