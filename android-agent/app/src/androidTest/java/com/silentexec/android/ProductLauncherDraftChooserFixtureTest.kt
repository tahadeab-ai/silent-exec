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

    private var chooserDiagnosticOrdinal = 0

    private fun pickSyntheticApp() {
        val targetPkg = inst.context.packageName
        val targetClass = ProductChooserFixtureActivity::class.java.name
        val exact = "SilentExec chooser fixture accessibility test\n\u2066$targetPkg\u2069\n\u2066$targetClass\u2069"
        val started = SystemClock.elapsedRealtime()
        fun remaining() = (15_000L - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0L)
        val ordinal = ++chooserDiagnosticOrdinal
        assertTrue("Bounded synthetic picker invocations", ordinal in 1..16)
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
        data class Evidence(
            val generation: Int = -1,
            val afterGeneration: Int = -1,
            val rootRefreshed: Boolean = false,
            val listRefreshed: Boolean = false,
            val rootSame: Boolean = false,
            val listSame: Boolean = false,
            val idle: Boolean = false,
            val targetExact: Int = -1,
            val targetVisible: Int = -1,
            val targetContained: Boolean = false,
            val parentExact: Boolean = false,
            val forward: Boolean = false,
            val backward: Boolean = false,
            val listNonempty: Boolean = false,
            val listWithinRoot: Boolean = false
        )
        fun emit(iteration: Int, category: String, evidence: Evidence) {
            check(iteration in 1..32)
            check(category in setOf("deadline_expired", "monitor_changed_or_busy", "root_unavailable",
                "root_changed", "list_unavailable_or_ambiguous", "list_changed_or_stale",
                "list_geometry_unavailable", "target_ambiguous", "target_identity_mismatch",
                "target_contained", "preaction_reproof_failed", "target_absent_no_forward",
                "target_partial_no_forward", "forward_ready", "forward_return_false",
                "forward_true_not_settled", "forward_advanced", "target_state_changed", "iteration_limit"))
            val e = evidence
            inst.sendStatus(2, Bundle().apply {
                // Fixed categories, counts and booleans only. No row text,
                // component names, raw coordinates, node IDs or tree dump.
                putString("product_chooser_scroll_iteration",
                    "picker=$ordinal;iteration=$iteration;category=$category;generation=${e.generation};" +
                    "after_generation=${e.afterGeneration};root_refreshed=${e.rootRefreshed};" +
                    "list_refreshed=${e.listRefreshed};root_same=${e.rootSame};list_same=${e.listSame};" +
                    "idle=${e.idle};target_exact_count=${e.targetExact};target_visible_count=${e.targetVisible};" +
                    "target_contained=${e.targetContained};target_parent_exact=${e.parentExact};" +
                    "forward=${e.forward};backward=${e.backward};list_nonempty=${e.listNonempty};" +
                    "list_within_root=${e.listWithinRoot}")
            })
        }
        fun failClosed(iteration: Int, category: String, evidence: Evidence): Nothing {
            emit(iteration, category, evidence)
            throw AssertionError("Synthetic chooser iteration $iteration: $category")
        }
        fun exactVisibleList(root: AccessibilityNodeInfo): AccessibilityNodeInfo? =
            allNodes(root).filter {
                it.className?.toString() == "android.widget.ListView" && it.isVisibleToUser
            }.singleOrNull()?.takeIf {
                it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
            }
        fun advertised(node: AccessibilityNodeInfo, action: Int) = node.actionList.any { it.id == action }

        var originalRoot: AccessibilityNodeInfo? = null
        var originalList: AccessibilityNodeInfo? = null
        var expectedGeneration = monitor.generation
        repeat(32) { index ->
            val iteration = index + 1
            var evidence = Evidence(generation = expectedGeneration)
            if (remaining() <= 0L) failClosed(iteration, "deadline_expired", evidence)
            val idle = currentIdle() ?: failClosed(iteration, "monitor_changed_or_busy", evidence)
            evidence = evidence.copy(generation = idle.generation, idle = idle.idle)
            if (idle.generation != expectedGeneration)
                failClosed(iteration, "monitor_changed_or_busy", evidence)
            val root = hostRoot() ?: failClosed(iteration, "root_unavailable", evidence)
            val rootRefreshed = root.refresh()
            val freshRoot = hostRoot()
            val rootSame = rootRefreshed && freshRoot != null && root == freshRoot &&
                root.packageName?.toString() == ctx.packageName && root.windowId == freshRoot.windowId &&
                (originalRoot == null || originalRoot == freshRoot)
            evidence = evidence.copy(rootRefreshed = rootRefreshed, rootSame = rootSame)
            if (!rootSame || freshRoot == null) failClosed(iteration, "root_changed", evidence)
            if (originalRoot == null) originalRoot = freshRoot

            val list = exactVisibleList(freshRoot)
                ?: failClosed(iteration, "list_unavailable_or_ambiguous", evidence)
            val listRefreshed = list.refresh()
            val rootAfterListRefresh = hostRoot()
            val exactList = rootAfterListRefresh?.let { exactVisibleList(it) }
            val sameRootAfterList = rootAfterListRefresh != null && rootAfterListRefresh == originalRoot &&
                rootAfterListRefresh.windowId == freshRoot.windowId
            val listSame = listRefreshed && exactList != null && list == exactList &&
                list.packageName?.toString() == ctx.packageName &&
                list.windowId == freshRoot.windowId &&
                list.isVisibleToUser && list.isEnabled &&
                (originalList == null || originalList == exactList)
            evidence = evidence.copy(rootSame = rootSame && sameRootAfterList,
                listRefreshed = listRefreshed, listSame = listSame)
            if (!sameRootAfterList || !listSame || exactList == null || rootAfterListRefresh == null)
                failClosed(iteration, "list_changed_or_stale", evidence)
            if (originalList == null) originalList = exactList

            val rootBounds = Rect().apply { rootAfterListRefresh.getBoundsInScreen(this) }
            val listBounds = Rect().apply { exactList.getBoundsInScreen(this) }
            evidence = evidence.copy(forward = advertised(exactList, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD),
                backward = advertised(exactList, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD),
                listNonempty = !listBounds.isEmpty, listWithinRoot = !listBounds.isEmpty && rootBounds.contains(listBounds))
            if (!evidence.listNonempty || !evidence.listWithinRoot)
                failClosed(iteration, "list_geometry_unavailable", evidence)
            val matches = rootAfterListRefresh.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test")
                .filter { it.text?.toString() == exact }
            val visible = matches.filter { it.isVisibleToUser }
            evidence = evidence.copy(targetExact = matches.size, targetVisible = visible.size)
            if (matches.size > 1 || visible.size > 1)
                failClosed(iteration, "target_ambiguous", evidence)
            val row = visible.singleOrNull()
            val parent = row?.parent
            val parentExact = parent != null && parent == exactList
            val rowBounds = Rect().apply { row?.getBoundsInScreen(this) }
            val contained = row != null && parentExact && !rowBounds.isEmpty &&
                listBounds.contains(rowBounds) && rootBounds.contains(rowBounds)
            evidence = evidence.copy(targetContained = contained, parentExact = parentExact)
            if (row != null && (row.packageName?.toString() != ctx.packageName ||
                    row.windowId != rootAfterListRefresh.windowId || !parentExact))
                failClosed(iteration, "target_identity_mismatch", evidence)

            if (contained) {
                emit(iteration, "target_contained", evidence)
                observeChooser("row_before_touch")
                // Reacquire the exact row after the observation and real
                // native idle. No stale coordinate, fallback or second tap.
                val touchRoot = requireNotNull(hostRoot())
                assertEquals(originalRoot, touchRoot)
                assertEquals(rootAfterListRefresh.windowId, touchRoot.windowId)
                assertEquals(originalList, exactVisibleList(touchRoot))
                val touchMatches = touchRoot.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test")
                    .filter { it.text?.toString() == exact }
                assertEquals(1, touchMatches.size)
                val fresh = touchMatches.singleOrNull {
                    it.isVisibleToUser && it.packageName?.toString() == ctx.packageName && it.windowId == touchRoot.windowId
                }
                assertNotNull("Exact fresh synthetic chooser row unavailable", fresh)
                tap(requireNotNull(fresh)) { tappedRow, bounds ->
                    assertEquals(exact, tappedRow.text?.toString())
                    assertEquals(touchRoot.windowId, tappedRow.windowId)
                    assertTrue(tappedRow.isClickable && tappedRow.isCheckable && !tappedRow.isChecked)
                    val tapParent = requireNotNull(tappedRow.parent)
                    assertTrue(tapParent.refresh())
                    assertEquals(originalList, tapParent)
                    assertEquals("android.widget.ListView", tapParent.className?.toString())
                    assertEquals(ctx.packageName, tapParent.packageName?.toString())
                    assertEquals(tappedRow.windowId, tapParent.windowId)
                    assertTrue(tapParent.isVisibleToUser && tapParent.isEnabled)
                    val tapListBounds = Rect().apply { tapParent.getBoundsInScreen(this) }
                    assertTrue("Exact row must be contained in visible ListView", tapListBounds.contains(bounds))
                    assertTrue(tapListBounds.contains(bounds.centerX(), bounds.centerY()))
                    assertTrue(touchRoot.refresh())
                    assertEquals(ctx.packageName, touchRoot.packageName?.toString())
                    assertEquals(touchRoot, requireNotNull(hostRoot()))
                    assertEquals(tappedRow.windowId, requireNotNull(hostRoot()).windowId)
                    val touchRootBounds = Rect().apply { touchRoot.getBoundsInScreen(this) }
                    assertTrue(touchRootBounds.contains(bounds))
                    val nowIdle = requireNotNull(currentIdle())
                    assertEquals(idle.generation, nowIdle.generation)
                    assertTrue("Original chooser deadline expired", remaining() > 0)
                }
                observeChooser("row_after_touch")
                return
            }

            // Revalidate the same native root/list and exact idle generation
            // before each original accessibility forward action. The action
            // must actually be advertised; no blind swipe or backward retry.
            val beforeActionRoot = hostRoot()
            val finalRootRefreshed = beforeActionRoot?.refresh() == true
            val finalListRefreshed = exactList.refresh()
            val liveRoot = hostRoot()
            val liveList = liveRoot?.let { exactVisibleList(it) }
            val beforeActionIdle = currentIdle()
            val finalRootSame = finalRootRefreshed && liveRoot != null &&
                beforeActionRoot == liveRoot && liveRoot == originalRoot && liveRoot.windowId == exactList.windowId
            val finalListSame = finalListRefreshed && liveList != null && liveList == exactList &&
                exactList == originalList && exactList.packageName?.toString() == ctx.packageName &&
                exactList.isVisibleToUser && exactList.isEnabled
            val stillSame = finalRootSame && finalListSame &&
                beforeActionIdle?.generation == idle.generation && remaining() > 0L
            evidence = evidence.copy(rootRefreshed = evidence.rootRefreshed && finalRootRefreshed,
                listRefreshed = evidence.listRefreshed && finalListRefreshed,
                rootSame = evidence.rootSame && finalRootSame,
                listSame = evidence.listSame && finalListSame,
                idle = beforeActionIdle?.idle == true,
                forward = advertised(exactList, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD),
                backward = advertised(exactList, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            if (!stillSame || liveRoot == null || liveList == null)
                failClosed(iteration, "preaction_reproof_failed", evidence)
            val liveRootBounds = Rect().apply { liveRoot.getBoundsInScreen(this) }
            val liveListBounds = Rect().apply { liveList.getBoundsInScreen(this) }
            val liveMatches = liveRoot.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test")
                .filter { it.text?.toString() == exact }
            val liveVisible = liveMatches.filter { it.isVisibleToUser }
            val liveRow = liveVisible.singleOrNull()
            val liveParentExact = liveRow?.parent == liveList && liveRow != null
            val liveRowBounds = Rect().apply { liveRow?.getBoundsInScreen(this) }
            val liveContained = liveRow != null && liveParentExact && !liveRowBounds.isEmpty &&
                liveListBounds.contains(liveRowBounds) && liveRootBounds.contains(liveRowBounds)
            val unchangedTarget = liveMatches.size == matches.size && liveVisible.size == visible.size &&
                liveRow == row && liveContained == contained && liveParentExact == parentExact
            evidence = evidence.copy(targetExact = liveMatches.size, targetVisible = liveVisible.size,
                targetContained = liveContained, parentExact = liveParentExact,
                listNonempty = !liveListBounds.isEmpty,
                listWithinRoot = !liveListBounds.isEmpty && liveRootBounds.contains(liveListBounds))
            if (liveMatches.size > 1 || liveVisible.size > 1)
                failClosed(iteration, "target_ambiguous", evidence)
            if (!unchangedTarget || (liveRow != null && (liveRow.packageName?.toString() != ctx.packageName ||
                        liveRow.windowId != liveRoot.windowId || !liveParentExact)))
                failClosed(iteration, "target_state_changed", evidence)
            if (!evidence.listNonempty || !evidence.listWithinRoot)
                failClosed(iteration, "list_geometry_unavailable", evidence)
            if (!evidence.forward) failClosed(iteration,
                if (row == null) "target_absent_no_forward" else "target_partial_no_forward", evidence)
            if (!exactList.isScrollable || currentIdle()?.generation != idle.generation ||
                hostRoot() != originalRoot || remaining() <= 0L)
                failClosed(iteration, "preaction_reproof_failed", evidence)
            if (!advertised(exactList, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                failClosed(iteration, if (row == null) "target_absent_no_forward" else "target_partial_no_forward",
                    evidence.copy(forward = false))
            emit(iteration, "forward_ready", evidence)
            if (!exactList.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                failClosed(iteration, "forward_return_false", evidence)
            // Same real API31 native idle/generation gate; no guessed delay.
            val settled = await(remaining()) {
                currentIdle()?.let { it.generation > idle.generation } == true
            }
            val afterIdle = currentIdle()
            evidence = evidence.copy(afterGeneration = afterIdle?.generation ?: -1)
            if (!settled || afterIdle == null || afterIdle.generation <= idle.generation)
                failClosed(iteration, "forward_true_not_settled", evidence)
            expectedGeneration = afterIdle.generation
            emit(iteration, "forward_advanced", evidence)
        }
        failClosed(32, "iteration_limit", Evidence(generation = expectedGeneration))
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

    private fun exactReviewRows(): LinkedHashMap<String, String> = linkedMapOf(
        "goal" to "Your goal: $goal",
        "app" to "Selected application: SilentExec chooser fixture accessibility test",
        "package" to "Package: \u2066${inst.context.packageName}\u2069",
        "component" to "Component: \u2066${ProductChooserFixtureActivity::class.java.name}\u2069",
        "limit" to "Open and verify this app only. No control will be used, and your task is not completed."
    )

    /**
     * Read-only actual native footer/layout proof through the existing exact
     * debug-owned modal seam. No replacement a11y containment predicate.
     */
    private fun assertActualReviewFooter(initialScroll: Any, positiveEnabled: Boolean?,
                                         fits: Boolean, atTop: Boolean) = main {
        val state = requireNotNull(activity.productReviewPresentationForTest())
        assertSame(initialScroll, state.exactScroll)
        assertTrue(state.identityReady && !vm.agentModelWork.hasOutstandingWork())
        val scroll = state.exactScroll as android.widget.ScrollView
        assertTrue(scroll.isAttachedToWindow && scroll.isShown && scroll.hasWindowFocus() &&
            scroll.isLaidOut && !scroll.isLayoutRequested)
        assertEquals(state.scrollY, scroll.scrollY)
        if (atTop) assertEquals(0, state.scrollY) else assertTrue(state.scrollY > 0)
        assertEquals(1, scroll.childCount)
        val content = scroll.getChildAt(0)
        val viewportHeight = scroll.height - scroll.paddingTop - scroll.paddingBottom
        assertTrue(viewportHeight > 0 && content.height > 0)
        if (fits) {
            assertTrue(content.height <= viewportHeight)
            assertFalse(scroll.canScrollVertically(1) || scroll.canScrollVertically(-1))
        } else {
            assertTrue(content.height > viewportHeight)
            if (atTop) assertTrue(scroll.canScrollVertically(1))
        }
        val decor = scroll.rootView
        val minHeight = (48 * activity.resources.displayMetrics.density).toInt()
        fun button(id: Int, label: String, enabled: Boolean?) {
            val view = requireNotNull(decor.findViewById<android.view.View>(id) as? android.widget.Button)
            val visible = Rect()
            assertEquals(label, view.text.toString())
            assertTrue(view.isAttachedToWindow && view.isShown && view.hasWindowFocus() &&
                view.isFocusable && view.isImportantForAccessibility && view.isClickable &&
                view.windowToken != null && view.windowToken === scroll.windowToken &&
                view.width > 0 && view.height >= minHeight)
            assertTrue(view.getLocalVisibleRect(visible))
            assertEquals(Rect(0, 0, view.width, view.height), visible)
            assertTrue(view.scrollX == 0 && view.scrollY == 0)
            val layout = requireNotNull(view.layout)
            assertEquals(label, layout.text.toString())
            assertTrue(layout.lineCount in 1..64)
            assertTrue(layout.width > 0 &&
                layout.width <= view.width - view.totalPaddingLeft - view.totalPaddingRight)
            assertNull(view.ellipsize)
            for (line in 0 until layout.lineCount) {
                assertEquals(0, layout.getEllipsisCount(line))
                val left = layout.getLineLeft(line)
                val right = layout.getLineRight(line)
                val top = layout.getLineTop(line)
                val bottom = layout.getLineBottom(line)
                assertTrue(left.isFinite() && right.isFinite() && left >= 0f && right >= left &&
                    right <= layout.width && bottom > top && view.totalPaddingTop + top >= 0 &&
                    view.totalPaddingTop + bottom <= view.height - view.totalPaddingBottom)
            }
            if (enabled != null) assertEquals(enabled, view.isEnabled)
        }
        button(android.R.id.button2, "Cancel", true)
        button(android.R.id.button1, "Approve app access", positiveEnabled)
    }

    private fun captureReviewFooterSnapshot(stage: String, waitedPositive: Boolean,
                                            initialScroll: Any, initialRoot: AccessibilityNodeInfo,
                                            expected: Map<String, String>) {
        check(stage in setOf("identity_ready", "after_presentation"))
        val fields = mutableListOf<String>()
        val activeRoot = ui.rootInActiveWindow
        val root = activeRoot?.takeIf { it.packageName?.toString() == ctx.packageName }
        val rootClass = when {
            activeRoot == null -> "absent"
            root == null -> "foreign"
            else -> when (root.className?.toString()) {
            null -> "other"
            "android.app.Dialog" -> "dialog"
            "android.widget.FrameLayout" -> "frame"
            "android.widget.LinearLayout" -> "linear"
            "android.view.ViewGroup" -> "group"
            else -> "other"
            }
        }
        fields += listOf("root_owned=${root?.packageName?.toString() == ctx.packageName}",
            "root_class=$rootClass", "root_visible=${root?.isVisibleToUser == true}",
            "root_window_active=${root?.window?.isActive == true}",
            "root_window_focused=${root?.window?.isFocused == true}",
            "root_same=${root == initialRoot && root?.windowId == initialRoot.windowId}")
        if (root == null) {
            emitReviewDiagnostic(stage, fields + "owned_root_lost=true")
            return
        }
        val tree = allNodes(root)
        val scrolls = tree.filter { it.className?.toString() == "android.widget.ScrollView" }
        val visibleScroll = scrolls.filter { it.isVisibleToUser }
        val ownedVisibleScroll = visibleScroll.filter {
            it.packageName?.toString() == ctx.packageName && it.windowId == root?.windowId
        }
        val originalCandidates = ownedVisibleScroll.filter { it.isScrollable }
        val rootBounds = Rect().apply { root?.getBoundsInScreen(this) }
        fun fullBounds(node: AccessibilityNodeInfo): Boolean {
            val b = Rect().apply { node.getBoundsInScreen(this) }
            return !b.isEmpty && !rootBounds.isEmpty && rootBounds.contains(b)
        }
        fun hasAction(node: AccessibilityNodeInfo, action: Int) = node.actionList.any { it.id == action }
        val buttonNodes = root?.findAccessibilityNodeInfosByText("Approve app access").orEmpty().filter {
            it.text?.toString() == "Approve app access" && it.packageName?.toString() == ctx.packageName &&
                it.windowId == root?.windowId
        }
        assertTrue(buttonNodes.size <= 1024)
        val positive = reviewButton(root)
        fields += listOf(
            "tree_nodes=${tree.size}", "scroll_class_count=${scrolls.size}",
            "scroll_visible_count=${visibleScroll.size}",
            "scroll_owned_visible_count=${ownedVisibleScroll.size}",
            "scroll_original_candidates=${originalCandidates.size}",
            "scroll_enabled_count=${ownedVisibleScroll.count { it.isEnabled }}",
            "scroll_forward_count=${ownedVisibleScroll.count { hasAction(it, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }}",
            "scroll_backward_count=${ownedVisibleScroll.count { hasAction(it, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) }}",
            "scroll_contained_count=${ownedVisibleScroll.count(::fullBounds)}",
            "positive_exact_count=${buttonNodes.size}",
            "positive_visible_count=${buttonNodes.count { it.isVisibleToUser }}",
            "positive_clickable_count=${buttonNodes.count { it.isClickable }}",
            "positive_enabled_count=${buttonNodes.count { it.isEnabled }}",
            "positive_original_present=${positive != null}",
            "positive_original_enabled=${positive?.isEnabled == true}",
            "positive_original_contained=${positive?.let(::fullBounds) == true}",
            "waited_positive=$waitedPositive")
        for ((key, text) in expected) {
            val nodes = root.findAccessibilityNodeInfosByText(text).filter {
                it.text?.toString() == text && it.packageName?.toString() == ctx.packageName &&
                    it.windowId == root.windowId
            }
            assertTrue(nodes.size <= 1024)
            fields += listOf("${key}_a11y_exact=${nodes.size}",
                "${key}_a11y_visible=${nodes.count { it.isVisibleToUser }}")
        }

        fields += main {
            val state = activity.productReviewPresentationForTest()
            val scroll = state?.exactScroll as? android.widget.ScrollView
            val decor = scroll?.rootView
            val nativeButton = decor?.findViewById<android.view.View>(android.R.id.button1) as? android.widget.Button
            val nativeCancel = decor?.findViewById<android.view.View>(android.R.id.button2) as? android.widget.Button
            val content = if (scroll != null && scroll.childCount == 1)
                scroll.getChildAt(0) as? android.widget.LinearLayout else null
            val nativeRows = if (content != null && content.childCount <= 16)
                (0 until content.childCount).mapNotNull { content.getChildAt(it) as? android.widget.TextView }
                else emptyList()
            val viewport = Rect()
            val vpVisible = scroll?.getGlobalVisibleRect(viewport) == true
            val positiveBounds = Rect()
            val fullButton = nativeButton != null && nativeButton.width > 0 && nativeButton.height > 0 &&
                nativeButton.getLocalVisibleRect(positiveBounds) &&
                positiveBounds == Rect(0, 0, nativeButton.width, nativeButton.height)
            val cancelBounds = Rect()
            val fullCancel = nativeCancel != null && nativeCancel.width > 0 && nativeCancel.height > 0 &&
                nativeCancel.getLocalVisibleRect(cancelBounds) &&
                cancelBounds == Rect(0, 0, nativeCancel.width, nativeCancel.height)
            val measuredViewport = scroll?.let { it.height - it.paddingTop - it.paddingBottom } ?: 0
            val native = mutableListOf(
                "seam_ready=${state?.identityReady == true}",
                "seam_same=${state?.exactScroll === initialScroll}",
                "worker_drained=${!vm.agentModelWork.hasOutstandingWork()}",
                "engine_idle=${vm.activeEngine == null && !vm.uiState.isRunning}",
                "view_scroll_present=${scroll != null}",
                "view_exact_scroll_class=${scroll?.javaClass == android.widget.ScrollView::class.java}",
                "view_scroll_accessibility_class_exact=${scroll?.accessibilityClassName?.toString() == "android.widget.ScrollView"}",
                "view_scroll_accessibility_important=${scroll?.isImportantForAccessibility == true}",
                "view_scroll_focusable=${scroll?.isFocusable == true}",
                "view_scroll_enabled=${scroll?.isEnabled == true}",
                "view_scroll_attached=${scroll?.isAttachedToWindow == true}",
                "view_scroll_shown=${scroll?.isShown == true}",
                "view_scroll_focus=${scroll?.hasWindowFocus() == true}",
                "view_scroll_layout_ready=${scroll != null && scroll.isLaidOut && !scroll.isLayoutRequested}",
                "view_scroll_y_zero=${state?.scrollY == 0}",
                "view_viewport_visible=$vpVisible",
                "view_viewport_nonempty=${vpVisible && !viewport.isEmpty}",
                "view_scroll_child_count=${scroll?.childCount?.takeIf { it in 0..1024 } ?: -1}",
                "view_content_child_count=${content?.childCount?.takeIf { it in 0..1024 } ?: -1}",
                "view_content_present=${content != null}",
                "view_content_nonempty=${content != null && content.height > 0}",
                "view_content_fits=${content != null && measuredViewport > 0 && content.height > 0 && content.height <= measuredViewport}",
                "view_content_taller=${content != null && measuredViewport > 0 && content.height > measuredViewport}",
                "view_can_forward=${scroll?.canScrollVertically(1) == true}",
                "view_can_backward=${scroll?.canScrollVertically(-1) == true}",
                "view_positive_present=${nativeButton != null}",
                "view_positive_text_exact=${nativeButton?.text?.toString() == "Approve app access"}",
                "view_positive_shown=${nativeButton?.isShown == true}",
                "view_positive_focus=${nativeButton?.hasWindowFocus() == true}",
                "view_positive_enabled=${nativeButton?.isEnabled == true}",
                "view_positive_clickable=${nativeButton?.isClickable == true}",
                "view_positive_full=$fullButton",
                "view_positive_token_same=${nativeButton != null && scroll != null && nativeButton.windowToken != null &&
                    nativeButton.windowToken === scroll.windowToken}",
                "view_cancel_present=${nativeCancel != null}",
                "view_cancel_text_exact=${nativeCancel?.text?.toString() == "Cancel"}",
                "view_cancel_shown=${nativeCancel?.isShown == true}",
                "view_cancel_focus=${nativeCancel?.hasWindowFocus() == true}",
                "view_cancel_enabled=${nativeCancel?.isEnabled == true}",
                "view_cancel_clickable=${nativeCancel?.isClickable == true}",
                "view_cancel_full=$fullCancel",
                "view_cancel_token_same=${nativeCancel != null && scroll != null && nativeCancel.windowToken != null &&
                    nativeCancel.windowToken === scroll.windowToken}")
            for ((key, text) in expected) {
                val matching = nativeRows.filter { it.text.toString() == text }
                val row = matching.singleOrNull()
                val layout = row?.layout
                val lineCount = layout?.lineCount?.takeIf { it in 1..1024 } ?: -1
                val tokenSame = row != null && decor != null && row.windowToken != null && row.windowToken === decor.windowToken
                val layoutTextExact = layout?.text?.toString() == text
                val ellipsized = layout != null && lineCount > 0 &&
                    (0 until lineCount).any { layout.getEllipsisCount(it) != 0 }
                val rowRect = Rect()
                val rowOrigin = android.graphics.Point()
                val globalRect = row?.getGlobalVisibleRect(rowRect, rowOrigin) == true &&
                    vpVisible && rowRect.intersect(viewport)
                val localRect = Rect()
                val localVisible = row?.getLocalVisibleRect(localRect) == true
                val rowScrollZero = row != null && row.scrollX == 0 && row.scrollY == 0
                var globalLines = if (lineCount > 0) 0 else -1
                var localLines = if (lineCount > 0) 0 else -1
                if (row != null && layout != null && lineCount > 0 && rowScrollZero) {
                    for (line in 0 until lineCount) {
                        val left = row.totalPaddingLeft + kotlin.math.floor(layout.getLineLeft(line)).toInt()
                        val right = row.totalPaddingLeft + kotlin.math.ceil(layout.getLineRight(line)).toInt()
                        val top = row.totalPaddingTop + layout.getLineTop(line)
                        val bottom = row.totalPaddingTop + layout.getLineBottom(line)
                        if (right >= left && bottom > top) {
                            if (globalRect && rowOrigin.x + left >= rowRect.left && rowOrigin.x + right <= rowRect.right &&
                                rowOrigin.y + top >= rowRect.top && rowOrigin.y + bottom <= rowRect.bottom) globalLines++
                            if (localVisible && left >= localRect.left && right <= localRect.right &&
                                top >= localRect.top && bottom <= localRect.bottom) localLines++
                        }
                    }
                }
                native += listOf("${key}_view_exact=${matching.size}",
                    "${key}_view_attached=${row?.isAttachedToWindow == true}",
                    "${key}_view_shown=${row?.isShown == true}",
                    "${key}_view_token_same=$tokenSame",
                    "${key}_view_layout_exact=$layoutTextExact",
                    "${key}_view_layout_ready=${row != null && row.isLaidOut && !row.isLayoutRequested}",
                    "${key}_view_ellipsized=$ellipsized",
                    "${key}_view_alpha_one=${row?.alpha == 1f}",
                    "${key}_view_scroll_zero=$rowScrollZero",
                    "${key}_view_global_visible=$globalRect",
                    "${key}_view_local_visible=$localVisible",
                    "${key}_view_lines=$lineCount",
                    "${key}_view_global_lines=$globalLines",
                    "${key}_view_local_lines=$localLines",
                    "${key}_view_all_global_lines=${lineCount > 0 && globalLines == lineCount}",
                    "${key}_view_all_local_lines=${lineCount > 0 && localLines == lineCount}")
            }
            native
        }
        // Preserve the original pre-refresh observations above.
        // This only tests whether the exact owned root/list handles are
        // refreshable; no accessibility action or hidden view mutation.
        val rootRefresh = root.refresh()
        val refreshed = ownedVisibleScroll.count { it.refresh() }
        val refreshedRoot = hostRoot()
        fields += listOf("root_refreshed=$rootRefresh", "scroll_refresh_success_count=$refreshed",
            "root_same_after_refresh=${refreshedRoot != null && root == refreshedRoot &&
                root.windowId == refreshedRoot.windowId}")
        emitReviewDiagnostic(stage, fields)
    }


    private fun emitReviewDiagnostic(stage: String, fields: List<String>) {
        // Synthetic exact-match booleans/counts only. Do not log text,
        // raw bounds, coordinates, class names, package names or IDs.
        assertTrue(stage in setOf("identity_ready", "after_presentation"))
        inst.sendStatus(2, Bundle().apply {
            putString("product_chooser_review_diagnostic", "stage=$stage;" + fields.joinToString(";"))
        })
    }

    private fun awaitActualOpenReview(requireInitialDisabled: Boolean = false, captureGeometry: Boolean = false) {
        val exactRows = exactReviewRows()
        val expected = exactRows.values.toList()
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
        val initialRoot = requireNotNull(hostRoot())
        assertActualReviewFooter(initial.exactScroll, if (requireInitialDisabled) false else null,
            fits = !requireInitialDisabled, atTop = true)
        if (captureGeometry) captureReviewFooterSnapshot("identity_ready", false,
            initial.exactScroll, initialRoot, exactRows)
        if (!requireInitialDisabled) {
            // The short normal synthetic review must fit in its real body.
            // Do not invent a scroll when the native view cannot scroll.
            assertTrue("Fitting owned review never enabled its fully visible footer", await(minOf(remaining(), 800L)) {
                hostRoot()?.let(::reviewButton)?.isEnabled == true
            })
            val root = requireNotNull(hostRoot())
            assertEquals(initialRoot, root)
            for (label in expected) assertEquals(1, root.findAccessibilityNodeInfosByText(label).count {
                it.text?.toString() == label && it.isVisibleToUser &&
                    it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
            })
            assertActualReviewFooter(initial.exactScroll, true, fits = true, atTop = true)
            if (captureGeometry) captureReviewFooterSnapshot("after_presentation", true,
                initial.exactScroll, initialRoot, exactRows)
            return
        }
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
                assertTrue(state.scrollY > initial.scrollY)
                assertActualReviewFooter(initial.exactScroll, true, fits = false, atTop = false)
                if (captureGeometry) captureReviewFooterSnapshot("after_presentation", true,
                    initial.exactScroll, initialRoot, exactRows)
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
        assertTrue(fixtureMode == "normal" || fixtureMode == "postclaim" || fixtureMode == "review200")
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
            awaitActualOpenReview(requireInitialDisabled = largeReview, captureGeometry = true)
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
