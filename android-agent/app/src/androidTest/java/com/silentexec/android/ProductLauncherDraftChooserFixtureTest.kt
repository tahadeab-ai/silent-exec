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
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Owned synthetic launcher target. Only the final exact app-open may start it. */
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
    private var goal = "Enable focus mode if available"

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        inst.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun workspaceNode(tag: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("silentexec_agent_workspace_scroll")
            .performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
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
                val exact = "SilentExec chooser fixture accessibility test\n\u2066${inst.context.packageName}\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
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
                count("row", "SilentExec chooser fixture accessibility test", exact)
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

    /**
     * Diagnostic only: replay at most the original first accessibility-list
     * scroll decision. Never touch/select a row or approve/open an app.
     * Capture only fixed categories, counts and geometry booleans.
     */
    private fun diagnoseFirstChooserScrollOnce() {
        val started = SystemClock.elapsedRealtime()
        fun remaining() = (15_000L - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L)
        assertTrue(await(remaining()) {
            hostRoot()?.findAccessibilityNodeInfosByText("Use selected app")?.any {
                it.text?.toString() == "Use selected app"
            } == true && main { activity.productChooserScrollStateForTest()?.idle == true }
        })
        val monitor = requireNotNull(main { activity.productChooserScrollStateForTest() })
        assertTrue(monitor.idle)
        val exact = "SilentExec chooser fixture accessibility test\n\u2066${inst.context.packageName}\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"

        data class Snapshot(
            val root: AccessibilityNodeInfo?,
            val list: AccessibilityNodeInfo?,
            val contained: Boolean,
            val targetVisibleCount: Int,
            val summary: String
        )

        fun snapshot(root: AccessibilityNodeInfo?): Snapshot {
            val state = main { activity.productChooserScrollStateForTest() }
            val fields = mutableListOf(
                "root_owned=${root?.packageName?.toString() == ctx.packageName}",
                "monitor_same=${state?.exactMonitor === monitor.exactMonitor}",
                "idle=${state?.idle ?: false}",
                "generation=${state?.generation ?: -1}"
            )
            if (root == null || root.packageName?.toString() != ctx.packageName)
                return Snapshot(null, null, false, 0, fields.joinToString(";"))
            val all = allNodes(root)
            val classMatches = all.filter { it.className?.toString() == "android.widget.ListView" }
            val eligible = classMatches.filter { it.isVisibleToUser && it.isScrollable }
            val list = eligible.singleOrNull()
            val rows = root.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test")
                .filter { it.text?.toString() == exact }
            assertTrue("Bounded exact target diagnostic", rows.size <= 1024)
            val visibleRows = rows.filter { it.isVisibleToUser }
            val row = visibleRows.singleOrNull()
            val rowBounds = Rect().apply { row?.getBoundsInScreen(this) }
            val parent = row?.parent
            val parentBounds = Rect().apply { parent?.getBoundsInScreen(this) }
            val rootBounds = Rect().apply { root.getBoundsInScreen(this) }
            val listBounds = Rect().apply { list?.getBoundsInScreen(this) }
            val contained = row != null && parent != null && !rowBounds.isEmpty &&
                parentBounds.contains(rowBounds) && rootBounds.contains(rowBounds)
            fun action(node: AccessibilityNodeInfo?, actionId: Int) =
                node?.actionList?.any { it.id == actionId } == true
            val collectionRows = list?.collectionInfo?.rowCount?.takeIf { it in 0..1024 }
            val directChildren = list?.childCount?.takeIf { it in 0..1024 }
            val visibleIndexes = if (list != null && directChildren != null) {
                (0 until directChildren).mapNotNull { index ->
                    list.getChild(index)?.takeIf { child ->
                        child.isVisibleToUser && child.packageName?.toString() == ctx.packageName &&
                            child.windowId == root.windowId
                    }?.collectionItemInfo?.rowIndex?.takeIf { it in 0..1024 }
                }
            } else emptyList()
            fields += listOf(
                "list_class_count=${classMatches.size}",
                "list_eligible_count=${eligible.size}",
                "list_owner=${list?.packageName?.toString() == ctx.packageName}",
                "list_window=${list?.windowId == root.windowId}",
                "list_enabled=${list?.isEnabled == true}",
                "list_visible=${list?.isVisibleToUser == true}",
                "list_scrollable=${list?.isScrollable == true}",
                "list_forward=${action(list, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)}",
                "list_backward=${action(list, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)}",
                "list_nonempty=${!listBounds.isEmpty}",
                "list_within_root=${!listBounds.isEmpty && rootBounds.contains(listBounds)}",
                "collection_rows=${collectionRows ?: -1}",
                "direct_children=${directChildren ?: -1}",
                "visible_index_count=${visibleIndexes.size}",
                "first_row_visible=${visibleIndexes.any { it == 0 }}",
                "last_row_visible=${collectionRows != null && collectionRows > 0 && visibleIndexes.any { it == collectionRows - 1 }}",
                "target_exact_count=${rows.size}",
                "target_visible_count=${visibleRows.size}",
                "target_owner=${row?.packageName?.toString() == ctx.packageName}",
                "target_window=${row?.windowId == root.windowId}",
                "target_parent_list=${parent?.className?.toString() == "android.widget.ListView"}",
                "target_parent_exact_list=${parent != null && parent == list}",
                "target_checkable=${row?.isCheckable == true}",
                "target_enabled=${row?.isEnabled == true}",
                "target_nonempty=${!rowBounds.isEmpty}",
                "target_parent_contains=${!rowBounds.isEmpty && parentBounds.contains(rowBounds)}",
                "target_root_contains=${!rowBounds.isEmpty && rootBounds.contains(rowBounds)}",
                "target_original_contained=$contained"
            )
            return Snapshot(root, list, contained, visibleRows.size, fields.joinToString(";"))
        }

        fun emit(stage: String, value: String) {
            check(stage in setOf("before_refresh", "after_refresh", "after_action"))
            // All value fragments are fixed keys and bounded numbers/booleans
            // or fixed decisions; never send node text, component, raw bounds,
            // raw accessibility tree or accessibility IDs.
            inst.sendStatus(2, Bundle().apply {
                putString("product_chooser_scroll_diagnostic", "stage=$stage;$value")
            })
        }
        val before = snapshot(hostRoot())
        emit("before_refresh", before.summary)
        val originalRoot = before.root
        val originalList = before.list
        val rootRefreshed = originalRoot?.refresh() == true
        val listRefreshed = originalList?.refresh() == true
        val refreshedRoot = hostRoot()
        val after = snapshot(refreshedRoot)
        val sameRoot = rootRefreshed && originalRoot != null && refreshedRoot != null &&
            originalRoot == refreshedRoot && originalRoot.packageName?.toString() == ctx.packageName &&
            originalRoot.windowId == refreshedRoot.windowId
        val sameList = listRefreshed && originalList != null && after.list != null &&
            originalList == after.list && originalList.packageName?.toString() == ctx.packageName &&
            originalList.windowId == refreshedRoot?.windowId &&
            originalList.className?.toString() == "android.widget.ListView" &&
            originalList.isVisibleToUser && originalList.isScrollable
        val exactIdle = main { activity.productChooserScrollStateForTest() }?.let {
            it.exactMonitor === monitor.exactMonitor && it.generation == monitor.generation && it.idle
        } == true
        emit("after_refresh", after.summary +
            ";root_refreshed=$rootRefreshed;list_refreshed=$listRefreshed;same_root=$sameRoot;same_list=$sameList;exact_idle=$exactIdle")
        val actionRoot = hostRoot()
        val rootAtAction = actionRoot != null && actionRoot == refreshedRoot &&
            originalList != null && actionRoot.windowId == originalList.windowId &&
            originalList.packageName?.toString() == ctx.packageName
        val decision = when {
            before.targetVisibleCount > 1 || after.targetVisibleCount > 1 -> "target_ambiguous_no_touch"
            before.contained -> "row_already_contained_no_touch"
            originalList == null -> "original_list_unavailable"
            after.contained -> "row_became_contained_no_touch"
            !sameRoot || !sameList || !exactIdle || !rootAtAction || remaining() == 0L -> "identity_or_deadline_blocked"
            else -> "one_original_forward_action"
        }
        var attempted = false
        var result = false
        var settled = false
        if (decision == "one_original_forward_action") {
            attempted = true
            // Same original API31 accessibility action, one attempt. False
            // remains real evidence; no fallback swipe, tap, retry or selection.
            result = requireNotNull(originalList).performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            if (result) {
                settled = await(remaining()) {
                    main { activity.productChooserScrollStateForTest() }?.let {
                        it.exactMonitor === monitor.exactMonitor && it.generation > monitor.generation && it.idle
                    } == true
                }
            }
        }
        val post = snapshot(hostRoot())
        val finalState = main { activity.productChooserScrollStateForTest() }
        emit("after_action", post.summary +
            ";decision=$decision;root_at_action=$rootAtAction;attempted=$attempted;forward_return=$result;settled_after_true=$settled;" +
            "generation_advanced=${finalState?.let {
                it.exactMonitor === monitor.exactMonitor && it.generation > monitor.generation
            } == true}")
    }

    private fun pickSyntheticApp() {
        val targetPkg = inst.context.packageName
        val targetClass = ProductChooserFixtureActivity::class.java.name
        val exact = "SilentExec chooser fixture accessibility test\n\u2066$targetPkg\u2069\n\u2066$targetClass\u2069"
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
            val matches = root.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test").filter {
                it.text?.toString() == exact && it.isVisibleToUser
            }
            assertTrue(matches.size <= 1)
            val contained = matches.singleOrNull()?.let { row ->
                val p = row.parent ?: return@let false
                val rowBounds = Rect().apply { row.getBoundsInScreen(this) }
                val listBounds = Rect().apply { p.getBoundsInScreen(this) }
                val rootBounds = Rect().apply { root.getBoundsInScreen(this) }
                rowBounds.width() > 0 && rowBounds.height() > 0 &&
                    listBounds.contains(rowBounds) && rootBounds.contains(rowBounds)
            } == true
            if (contained) {
                observeChooser("row_before_touch")
                // Reacquire the exact row after the observation and real
                // native idle. No stale coordinate, fallback or second tap.
                val freshRoot = requireNotNull(hostRoot())
                assertEquals(root.windowId, freshRoot.windowId)
                val fresh = freshRoot.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test").singleOrNull {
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

    private fun reviewButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByText("Approve app access").singleOrNull {
            it.text?.toString() == "Approve app access" && it.isVisibleToUser && it.isClickable &&
                it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
        }

    private fun scrollReviewByOverlap(root: AccessibilityNodeInfo) {
        val scroll = requireNotNull(allNodes(root).singleOrNull {
            it.className?.toString() == "android.widget.ScrollView" && it.isVisibleToUser && it.isScrollable &&
                it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
        })
        assertTrue(scroll.refresh() && root.refresh())
        assertEquals(root.windowId, requireNotNull(hostRoot()).windowId)
        val b = Rect().apply { scroll.getBoundsInScreen(this) }
        val outer = Rect().apply { root.getBoundsInScreen(this) }
        assertTrue(b.width() > 40 && b.height() > 80 && outer.contains(b))
        val x = b.exactCenterX()
        val fromY = b.top + b.height() * 0.75f
        val toY = b.top + b.height() * 0.25f
        val downAt = SystemClock.uptimeMillis()
        fun inject(action: Int, y: Float) {
            val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
            try { event.source = InputDevice.SOURCE_TOUCHSCREEN; assertTrue(ui.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        inject(MotionEvent.ACTION_DOWN, fromY)
        for (step in 1..10) {
            SystemClock.sleep(45L) // Actual slow overlap-scroll gesture duration.
            inject(MotionEvent.ACTION_MOVE, fromY + (toY - fromY) * step / 10f)
        }
        SystemClock.sleep(100L) // Finger holds still before UP to avoid a fling.
        inject(MotionEvent.ACTION_UP, toY)
    }

    private fun awaitActualOpenReview(requireInitialDisabled: Boolean = false) {
        val expected = listOf("Your goal: $goal",
            "Selected application: SilentExec chooser fixture accessibility test",
            "Package: \u2066${inst.context.packageName}\u2069",
            "Component: \u2066${ProductChooserFixtureActivity::class.java.name}\u2069",
            "Open and verify this app only. No control will be used, and your task is not completed.")
        val start = SystemClock.elapsedRealtime()
        fun remaining() = (25_000L - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0)
        assertTrue("Exact owned review and real identity check unavailable", await(remaining()) {
            val root = hostRoot() ?: return@await false
            root.findAccessibilityNodeInfosByText("Review app access").any {
                it.text?.toString() == "Review app access" && it.isVisibleToUser &&
                    it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
            } && reviewButton(root) != null && main { activity.productReviewPresentationForTest()?.identityReady == true &&
                !vm.agentModelWork.hasOutstandingWork() }
        })
        val initial = requireNotNull(main { activity.productReviewPresentationForTest() })
        if (requireInitialDisabled) {
            assertEquals(0, initial.scrollY)
            assertFalse("Identity-ready but unread rows must not enable approval",
                requireNotNull(reviewButton(requireNotNull(hostRoot()))).isEnabled)
        }
        val seen = mutableSetOf<String>()
        repeat(40) {
            assertTrue("Original review deadline expired", remaining() > 0)
            val state = requireNotNull(main { activity.productReviewPresentationForTest() })
            assertSame(initial.exactScroll, state.exactScroll)
            assertTrue(state.identityReady)
            val root = requireNotNull(hostRoot())
            for (label in expected) {
                val exact = root.findAccessibilityNodeInfosByText(label).filter {
                    it.text?.toString() == label && it.isVisibleToUser &&
                        it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
                }
                assertTrue(exact.size <= 1)
                if (exact.singleOrNull()?.refresh() == true) seen.add(label)
            }
            val button = requireNotNull(reviewButton(root))
            if (button.isEnabled) {
                assertEquals(expected.toSet(), seen)
                if (requireInitialDisabled) assertTrue(state.scrollY > initial.scrollY)
                return
            }
            // If the final actual frame has just been drawn, let its
            // posted visibility gate update before requesting another scroll.
            if (await(minOf(remaining(), 800L)) {
                    hostRoot()?.let(::reviewButton)?.isEnabled == true
                }) return@repeat
            scrollReviewByOverlap(requireNotNull(hostRoot()))
            assertTrue("Actual owned review did not scroll", await(remaining()) {
                main { activity.productReviewPresentationForTest()?.let {
                    it.exactScroll === initial.exactScroll && it.identityReady && it.scrollY > state.scrollY
                } == true }
            })
        }
        fail("Actual review never presented every required row")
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

    @Test fun actualVisibleChooserStagesOnlyAndRotationRevokes() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("productLauncherChooserFixture") == "true")
        val fixtureMode = InstrumentationRegistry.getArguments().getString("productOpenMode")
        assertTrue(fixtureMode == "normal" || fixtureMode == "postclaim" || fixtureMode == "review200" ||
            fixtureMode == "scrollDiagnostic")
        val largeReview = fixtureMode == "review200"
        if (largeReview) goal = "Inspect the selected synthetic application and determine whether the focus mode option is visible; this is a deliberately long draft used to verify that the app-open review presents all details before approval."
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
            if (largeReview) main {
                val bounds = activity.windowManager.currentWindowMetrics.bounds
                assertEquals(360, bounds.width()); assertEquals(640, bounds.height())
                assertEquals(160, activity.resources.configuration.densityDpi)
                assertEquals(2f, activity.resources.configuration.fontScale, 0.01f)
            }
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            assertTrue(await(8_000) { main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode } })
            val prior = main { vm.chatState.composerText }
            val exact = hasText(prior.ifEmpty { "What should I do?" })
            compose.onNode(hasSetTextAction() and (exact or hasAnyDescendant(exact)))
                .assertIsDisplayed().assertIsEnabled().performTextReplacement(goal)
            compose.waitForIdle()
            assertEquals(goal, main { vm.chatState.composerText })
            // The normal product entry exists BEFORE arming the synthetic scroll seam.
            workspaceNode("product_select_app").assertIsDisplayed().assertIsEnabled()
            assertTrue(main { activity.enableProductReviewQualificationForTest() })
            workspaceNode("product_select_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            tapButton("Load apps")
            if (fixtureMode == "scrollDiagnostic") {
                diagnoseFirstChooserScrollOnce()
                // Only the actual visible Cancel is touched after the bounded
                // diagnostic. A collected false scroll is not UI success.
                assertNoProductTargetCreationYet()
                tapButton("Cancel")
                assertTrue(await(5_000L) { main {
                    activity.hasWindowFocus() && activity.productLauncherDraftForTest() == null &&
                        activity.productAppOpenApprovalForTest() == null &&
                        vm.activeEngine == null && !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork()
                } })
                assertFalse(vm.llamaEngine.isLoaded())
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertNoProductTargetCreationYet()
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_first_scroll_diagnostic_no_dispatch") })
                return
            }
            pickSyntheticApp()
            tapButton("Use selected app")
            assertTrue(await(15_000) { main { activity.productLauncherDraftForTest() != null } })
            val selection = requireNotNull(main { activity.productLauncherDraftForTest() })
            assertEquals(goal, selection.origin.exactDraft)
            assertEquals(inst.context.packageName, selection.stamp.identity.packageName)
            assertEquals(ProductChooserFixtureActivity::class.java.name, selection.stamp.identity.activityName)
            assertEquals("SilentExec chooser fixture accessibility test", selection.stamp.displayedLabel)
            assertTrue(selection.stamp.valid())
            assertEquals(ctx.packageName, requireNotNull(hostRoot()).packageName?.toString())
            assertEquals(goal, main { vm.chatState.composerText })
            assertTrue(main { vm.activeEngine == null && !vm.agentModelWork.hasOutstandingWork() && !vm.uiState.isRunning })
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_visible_draft_only") })

            // The actual visible Agent workspace is the normal qualification
            // entry. App-open review is distinct from choosing the app.
            assertNull(main { activity.productAppOpenApprovalForTest() })
            workspaceNode("product_review_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            awaitActualOpenReview(requireInitialDisabled = largeReview)
            tapButton("Cancel")
            assertTrue(await(5_000) { main { activity.hasWindowFocus() && !vm.agentModelWork.hasOutstandingWork() } })
            assertSame(selection, main { activity.productLauncherDraftForTest() })
            assertNull(main { activity.productAppOpenApprovalForTest() })
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
            inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_open_review_cancel_no_dispatch") })

            workspaceNode("product_review_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            awaitActualOpenReview(requireInitialDisabled = largeReview)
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


            if (largeReview) {
                assertNoProductTargetCreationYet()
                workspaceNode("product_cancel_selection").assertIsDisplayed().assertIsEnabled()
                    .performTouchInput { click() }
                assertNull(main { activity.productLauncherDraftForTest() })
                assertNull(main { activity.productAppOpenApprovalForTest() })
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertFalse(vm.llamaEngine.isLoaded())
                assertTrue(main { vm.activeEngine == null && !vm.uiState.isRunning &&
                    !vm.agentModelWork.hasOutstandingWork() })
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_large_review_presented_no_dispatch") })
                return
            }

            if (fixtureMode == "postclaim") {
                // Distinct run in a fresh disposable guest app/data state.
                val afterVisible = ProductChooserReadHold()
                try {
                    assertTrue(main { activity.armProductPostclaimHoldForTest(afterVisible) })
                    assertNoProductTargetCreationYet()
                    workspaceNode("product_open_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    assertTrue("Actual exact native APP_VISIBLE must precede hold",
                        afterVisible.awaitEntered(10_000L))
                    assertFalse(afterVisible.hasExited())
                    assertTrue(main { vm.activeEngine != null && vm.uiState.isRunning &&
                        vm.agentModelWork.hasOutstandingWork() })
                    val root = requireNotNull(ui.rootInActiveWindow)
                    assertTrue(root.refresh())
                    assertEquals(inst.context.packageName, root.packageName?.toString())
                    val exactService = requireNotNull(SilentExecAccessibilityService.get())
                    assertTrue(exactService.observeFastLaunchForeground(expectedPackage = ctx.packageName).packageName.isEmpty())
                    assertEquals(inst.context.packageName,
                        exactService.verifyFastLaunchActivePackage(expectedPackage = inst.context.packageName))
                    assertTrue(exactService.verifyFastLaunchActivePackage(expectedPackage = ctx.packageName).isEmpty())
                    val checkbox = root.findAccessibilityNodeInfosByText("Focus mode").singleOrNull {
                        it.text?.toString() == "Focus mode" && it.isVisibleToUser &&
                            it.packageName?.toString() == inst.context.packageName && it.windowId == root.windowId
                    }
                    assertNotNull(checkbox)
                    assertTrue(requireNotNull(checkbox).refresh())
                    assertTrue(checkbox.isCheckable && !checkbox.isChecked)
                    assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_postclaim_app_visible_no_control") })

                    // User returns and presses actual visible Stop. Never
                    // dispatch a host Intent or invoke a private cancel API.
                    shell("input keyevent KEYCODE_BACK")
                    assertTrue(await(15_000L) { main {
                        MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                            activity.lifecycle.currentState == Lifecycle.State.RESUMED
                    } })
                    assertSame(exactService, SilentExecAccessibilityService.get())
                    assertTrue(exactService.verifyFastLaunchActivePackage(expectedPackage = inst.context.packageName).isEmpty())
                    assertTrue(exactService.observeFastLaunchForeground(expectedPackage = inst.context.packageName).packageName.isEmpty())
                    compose.onNode(hasClickAction() and hasText("Stop agent task"))
                        .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
                    assertTrue(main { vm.activeEngine != null && vm.uiState.isRunning &&
                        vm.agentModelWork.hasOutstandingWork() })
                    assertFalse(afterVisible.hasExited())
                    afterVisible.releaseForTest()
                    assertTrue(await(10_000L) { afterVisible.hasExited() &&
                        !vm.agentModelWork.hasOutstandingWork() && main {
                            activity.productOpenOutcomeForTest() ==
                                com.silentexec.android.exec.AgentOrchestrator.ProductOpenOutcome.REVIEW_ONLY
                        } })
                    workspaceNode("product_open_notice").assertTextEquals(
                        "The app may have opened, but verification was incomplete. Check before retrying.")
                    assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertTrue(main { vm.activeEngine == null && !vm.uiState.isRunning &&
                        !vm.agentModelWork.hasOutstandingWork() })
                    compose.onNode(hasSetTextAction() and (hasText(goal) or hasAnyDescendant(hasText(goal))))
                        .performTextReplacement("A different synthetic draft")
                    workspaceNode("product_open_notice").assertTextEquals(
                        "A previous app-open attempt may have taken effect. Check the phone before another attempt.")
                    assertEquals(FreshLocalLaunchAdmission.OCCUPIED, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_postclaim_stop_review_marker_retained") })
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_scoped_foreign_root_and_previous_warning") })
                } finally { afterVisible.releaseForTest() }
                return
            }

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
            workspaceNode("product_select_app").assertIsDisplayed().assertIsEnabled()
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
                    workspaceNode("product_select_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    tapButton("Load apps")
                    pickSyntheticApp()
                    tapButton("Use selected app")
                    assertTrue(await(15_000) { main { activity.productLauncherDraftForTest() != null } })
                    workspaceNode("product_review_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    awaitActualOpenReview()
                    tapButton("Approve app access")
                    assertTrue(await(15_000) { main { activity.productAppOpenApprovalForTest() != null } })
                }

                // User can discard an approved selection without launching.
                selectAndApprove()
                workspaceNode("product_cancel_selection").assertIsDisplayed().assertIsEnabled()
                    .performTouchInput { click() }
                assertNull(main { activity.productLauncherDraftForTest() })
                assertNull(main { activity.productAppOpenApprovalForTest() })
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertNoProductTargetCreationYet()
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_selection_cancel_no_dispatch") })

                // Real original selection expiry; no fake clock or renewed approval.
                selectAndApprove()
                assertTrue("Actual 120-second selection expiry missing", await(125_000L) {
                    main { activity.productLauncherDraftForTest() == null &&
                        activity.productAppOpenApprovalForTest() == null }
                })
                workspaceNode("product_open_notice").assertTextEquals("Selection expired. Choose again.")
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertNoProductTargetCreationYet()
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_open_expired_no_dispatch") })

                // Stop on a real counted worker before any read or dispatch.
                selectAndApprove()
                val stopHold = ProductChooserReadHold()
                try {
                    assertTrue(main { activity.armProductOpenHoldForTest(stopHold) })
                    workspaceNode("product_open_app").assertIsDisplayed().assertIsEnabled()
                        .performTouchInput { click() }
                    assertTrue("Actual open worker must enter", stopHold.awaitEntered(10_000L))
                    assertTrue(main { vm.activeEngine != null && vm.uiState.isRunning &&
                        vm.agentModelWork.hasOutstandingWork() })
                    compose.onNode(hasClickAction() and hasText("Stop agent task"))
                        .assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
                    assertTrue(main { vm.activeEngine != null && vm.uiState.isRunning &&
                        vm.agentModelWork.hasOutstandingWork() })
                    assertFalse(stopHold.hasExited())
                    stopHold.releaseForTest()
                    assertTrue(await(10_000) { stopHold.hasExited() && !vm.agentModelWork.hasOutstandingWork() &&
                        main { activity.productOpenOutcomeForTest() ==
                            com.silentexec.android.exec.AgentOrchestrator.ProductOpenOutcome.NO_DISPATCH } })
                    workspaceNode("product_open_notice").assertTextEquals("No app launch was dispatched.")
                    assertEquals(ctx.packageName, requireNotNull(hostRoot()).packageName?.toString())
                    assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                    assertFalse(vm.llamaEngine.isLoaded())
                    inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_open_stop_before_dispatch") })
                } finally { stopHold.releaseForTest() }

                selectAndApprove()
                assertEquals(com.silentexec.android.exec.AgentOrchestrator.ProductOpenOutcome.NO_DISPATCH,
                    main { activity.productOpenOutcomeForTest() })
                assertNoProductTargetCreationYet()
                workspaceNode("product_open_app").assertIsDisplayed().assertIsEnabled()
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
                // Return by Android Back, not a background host launch. The
                // same Activity publishes a truthful terminal to its workspace.
                shell("input keyevent KEYCODE_BACK")
                assertTrue(await(15_000L) { main {
                    MainActivity.activeInstance === activity && activity.hasWindowFocus() &&
                        activity.lifecycle.currentState == Lifecycle.State.RESUMED
                } })
                workspaceNode("product_open_notice").assertTextEquals(
                    "App opened and screen verified. No other action ran.")
                assertEquals(goal, main { vm.chatState.composerText })
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                compose.onNode(hasSetTextAction() and (hasText(goal) or hasAnyDescendant(hasText(goal))))
                    .performTextReplacement("A different synthetic draft")
                compose.waitForIdle()
                assertEquals("NONE", main { activity.productNoticeForTest() })
                workspaceNode("product_select_app").assertIsDisplayed()
                compose.onNodeWithText("App opened and screen verified. No other action ran.").assertDoesNotExist()
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_same_host_truthful_terminal") })
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_new_draft_clears_previous_success") })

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
