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
import com.silentexec.android.ui.ProductLauncherSearchRowBinding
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
    private var fixtureArabic = false
    private fun label(en: String, ar: String) = if (fixtureArabic) ar else en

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

    private fun tap(node: AccessibilityNodeInfo, notAfterElapsedMs: Long? = null,
                    verifyRow: ((AccessibilityNodeInfo, Rect) -> Unit)? = null) {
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
            assertTrue("Physical touch admission deadline expired", notAfterElapsedMs == null ||
                SystemClock.elapsedRealtime() < notAfterElapsedMs)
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
            "Load apps", "عرض التطبيقات" -> "load_timeout"
            "Use selected app", "اختيار التطبيق" -> "select_timeout"
            "Cancel", "إلغاء" -> "cancel_timeout"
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

    private var chooserSearchOrdinal = 0

    private fun pickSyntheticApp() {
        val ordinal = ++chooserSearchOrdinal
        assertTrue("Bounded synthetic picker invocations", ordinal in 1..16)
        val exact = "SilentExec chooser fixture accessibility test\n\u2066${inst.context.packageName}\u2069\n\u2066${ProductChooserFixtureActivity::class.java.name}\u2069"
        val useLabel = label("Use selected app", "اختيار التطبيق")
        val noMatchText = label("No matching eligible apps. Change or clear search.",
            "لا توجد تطبيقات مؤهلة مطابقة. غيّر البحث أو امسحه.")
        val clearLabel = label("Clear search", "مسح البحث")
        val targetQuery = "chooser fixture accessibility test"
        fun state() = main { activity.productChooserSearchStateForTest() }
        fun textIs(expected: String): Boolean = main {
            (activity.productChooserSearchStateForTest()?.exactInput as? android.widget.EditText)
                ?.text?.toString() == expected
        }
        assertTrue("Actual loaded search projection unavailable", await(15_000L) {
            hostRoot()?.findAccessibilityNodeInfosByText(useLabel)?.any {
                it.text?.toString() == useLabel && it.isVisibleToUser
            } == true && state()?.let { it.queryValid && it.snapshotCount > 0 &&
                it.resultCount == it.snapshotCount && !it.selected && !it.useEnabled && !it.imeVisible } == true
        })
        val initial = requireNotNull(state())
        assertTrue(textIs(""))
        if (fixtureArabic) main {
            val input = initial.exactInput as android.widget.EditText
            assertEquals(android.view.View.LAYOUT_DIRECTION_RTL, input.layoutDirection)
        }

        fun sameScope(s: com.silentexec.android.ui.ProductChooserSearchStateForTest): Boolean =
            s.exactInput === initial.exactInput && s.exactSnapshot === initial.exactSnapshot &&
                s.snapshotCount == initial.snapshotCount

        fun assertFreshNativeList(before: com.silentexec.android.ui.ProductChooserSearchStateForTest,
                                  after: com.silentexec.android.ui.ProductChooserSearchStateForTest) = main {
            val old = before.exactList as android.widget.ListView
            val fresh = after.exactList as android.widget.ListView
            assertNotSame("Every edited projection owns a new native list", old, fresh)
            assertNull("Retired list must be detached from the owned shell", old.parent)
            assertFalse(old.isAttachedToWindow)
            assertNull("Retired native click listener must be revoked", old.onItemClickListener)
            assertNull("Retired adapter must be detached", old.adapter)
            assertTrue("Fresh native list is attached", fresh.isAttachedToWindow)
            assertNotNull(fresh.onItemClickListener)
            assertEquals(1, fresh.headerViewsCount)
            assertEquals(android.widget.AdapterView.INVALID_POSITION, fresh.checkedItemPosition)
        }

        fun typeThroughActualIme(query: String): com.silentexec.android.ui.ProductChooserSearchStateForTest {
            val before = requireNotNull(state())
            assertTrue(sameScope(before) && !before.imeVisible && textIs(""))
            val root = requireNotNull(hostRoot())
            val input = allNodes(root).singleOrNull {
                it.className?.toString() == "android.widget.EditText" && it.isEditable &&
                    it.isVisibleToUser && it.isEnabled && it.packageName?.toString() == ctx.packageName &&
                    it.windowId == root.windowId
            }
            assertNotNull("Exact visible native search input unavailable", input)
            tap(requireNotNull(input)) { node, bounds ->
                assertTrue(node.isEditable && node.windowId == root.windowId)
                assertTrue(Rect().apply { root.getBoundsInScreen(this) }.contains(bounds))
            }
            assertTrue("Actual owned search IME did not become visible", await(8_000L) {
                state()?.let { sameScope(it) && it.imeVisible } == true
            })
            // Input is delivered as real key events to the focused native
            // EditText with a verified visible IME. No direct filter call,
            // ACTION_SET_TEXT shortcut, paste or private state mutation.
            inst.sendStringSync(query)
            assertTrue("Actual focused synthetic search text/projection mismatched", await(8_000L) {
                state()?.let { sameScope(it) && it.imeVisible && it.revision > before.revision &&
                    it.queryValid && !it.selected && !it.useEnabled } == true && textIs(query)
            })
            val typed = requireNotNull(state())
            assertFreshNativeList(before, typed)
            shell("input keyevent KEYCODE_BACK")
            assertTrue("Android Back must hide IME without dismissing the owned chooser", await(8_000L) {
                state()?.let { sameScope(it) && !it.imeVisible && it.revision == typed.revision &&
                    !it.selected && !it.useEnabled } == true && textIs(query)
            })
            return requireNotNull(state())
        }

        fun clearActualSearch() {
            val before = requireNotNull(state())
            assertTrue(sameScope(before) && !before.imeVisible && !textIs(""))
            val root = requireNotNull(hostRoot())
            val clear = allNodes(root).singleOrNull {
                it.contentDescription?.toString() == clearLabel && it.isVisibleToUser && it.isClickable &&
                    it.isEnabled && it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
            }
            assertNotNull("Exact clear-search affordance unavailable", clear)
            tap(requireNotNull(clear)) { node, bounds ->
                assertEquals(clearLabel, node.contentDescription?.toString())
                assertTrue(Rect().apply { root.getBoundsInScreen(this) }.contains(bounds))
            }
            assertTrue("User clear must discard selection and restore same immutable snapshot", await(5_000L) {
                state()?.let { sameScope(it) && it.revision > before.revision &&
                    it.resultCount == initial.snapshotCount && it.queryValid && !it.selected &&
                    !it.useEnabled } == true && textIs("")
            })
            assertFreshNativeList(before, requireNotNull(state()))
        }

        data class NativeRowEvidence(val list: android.widget.ListView,
                                     val row: android.widget.CheckedTextView,
                                     val bounds: Rect)
        data class AccessibleRowEvidence(val root: AccessibilityNodeInfo, val row: AccessibilityNodeInfo,
                                         val native: NativeRowEvidence)
        var readyTouches = 0

        fun touchExactMatchedRow(typed: com.silentexec.android.ui.ProductChooserSearchStateForTest) {
            assertTrue(sameScope(typed) && typed.resultCount == 1 && !typed.selected && !typed.useEnabled &&
                !typed.imeVisible && typed.queryValid)
            val start = SystemClock.elapsedRealtime()
            val deadline = start + 8_000L
            fun withinReadDeadline() = SystemClock.elapsedRealtime() in start until deadline
            fun sameProjection(current: com.silentexec.android.ui.ProductChooserSearchStateForTest) =
                sameScope(current) && current.exactList === typed.exactList &&
                    current.revision == typed.revision && current.resultCount == 1 &&
                    current.queryValid && !current.selected && !current.useEnabled && !current.imeVisible

            // The only pending operation here is a bounded observation
            // of the already issued, user-filtered projection. No scroll,
            // state change, another query, or fallback coordinates.
            fun nativeRow(): NativeRowEvidence? = main {
                val current = requireNotNull(activity.productChooserSearchStateForTest()) {
                    "Owned chooser lost before row readiness"
                }
                assertTrue("Chooser projection changed before row readiness", sameProjection(current))
                val input = current.exactInput as? android.widget.EditText ?: return@main null
                val list = current.exactList as? android.widget.ListView ?: return@main null
                val adapter = list.adapter ?: return@main null
                if (!input.isAttachedToWindow || !list.isAttachedToWindow || !list.isShown ||
                    !list.isEnabled || !list.hasWindowFocus() || list.windowToken == null ||
                    list.windowToken !== input.windowToken || !list.isLaidOut ||
                    list.isLayoutRequested || list.headerViewsCount != 1 ||
                    list.checkedItemPosition != android.widget.AdapterView.INVALID_POSITION ||
                    adapter.count != 2) return@main null
                val rowIndex = 1 - list.firstVisiblePosition
                if (rowIndex !in 0 until list.childCount) return@main null
                val row = list.getChildAt(rowIndex) as? android.widget.CheckedTextView ?: return@main null
                val binding = row.tag as? ProductLauncherSearchRowBinding ?: return@main null
                if (row.parent !== list || list.getPositionForView(row) != 1 ||
                    !row.isAttachedToWindow || !row.isShown || !row.isEnabled || !row.isLaidOut ||
                    row.isLayoutRequested || row.isChecked || row.windowToken !== list.windowToken ||
                    row.text.toString() != exact || binding.owner !== list || binding.position != 0 ||
                    binding.shownText != exact || binding.projection.snapshot !== typed.exactSnapshot ||
                    binding.projection.revision != typed.revision || !binding.projection.queryValid ||
                    binding.projection.choices.singleOrNull() !== binding.choice ||
                    adapter.getItem(1) !== binding.choice) return@main null
                val rowLocal = Rect()
                val listLocal = Rect()
                if (row.width <= 0 || row.height <= 0 ||
                    !row.getLocalVisibleRect(rowLocal) || rowLocal != Rect(0, 0, row.width, row.height) ||
                    !list.getLocalVisibleRect(listLocal)) return@main null
                val rowLocation = IntArray(2)
                val listLocation = IntArray(2)
                row.getLocationOnScreen(rowLocation)
                list.getLocationOnScreen(listLocation)
                rowLocal.offset(rowLocation[0], rowLocation[1])
                listLocal.offset(listLocation[0], listLocation[1])
                if (!listLocal.contains(rowLocal)) return@main null
                NativeRowEvidence(list, row, rowLocal)
            }

            fun accessibleRow(native: NativeRowEvidence): AccessibleRowEvidence? {
                val root = hostRoot() ?: return null
                if (!root.refresh() || !root.isVisibleToUser ||
                    root.packageName?.toString() != ctx.packageName) return null
                val matches = root.findAccessibilityNodeInfosByText("SilentExec chooser fixture accessibility test")
                    .filter { it.text?.toString() == exact }
                val row = matches.singleOrNull() ?: return null
                if (!row.refresh() || row.text?.toString() != exact || !row.isVisibleToUser ||
                    !row.isEnabled || !row.isCheckable || row.isChecked ||
                    row.packageName?.toString() != ctx.packageName || row.windowId != root.windowId) return null
                val parent = row.parent ?: return null
                if (!parent.refresh() || parent.className?.toString() != "android.widget.ListView" ||
                    parent.packageName?.toString() != ctx.packageName || parent.windowId != root.windowId ||
                    !parent.isVisibleToUser || !parent.isEnabled) return null
                val bounds = Rect().apply { row.getBoundsInScreen(this) }
                if (bounds.width() <= 0 || bounds.height() <= 0 || bounds != native.bounds ||
                    !Rect().apply { parent.getBoundsInScreen(this) }.contains(bounds) ||
                    !Rect().apply { root.getBoundsInScreen(this) }.contains(bounds)) return null
                val latest = hostRoot() ?: return null
                if (!latest.refresh() || latest.packageName?.toString() != ctx.packageName ||
                    latest != root || latest.windowId != root.windowId) return null
                return AccessibleRowEvidence(root, row, native)
            }

            fun sameNative(a: NativeRowEvidence, b: NativeRowEvidence) =
                a.list === b.list && a.row === b.row && a.bounds == b.bounds

            fun proveReady(): AccessibleRowEvidence? {
                if (!withinReadDeadline()) return null
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                val before = nativeRow() ?: return null
                val accessible = accessibleRow(before) ?: return null
                val after = nativeRow() ?: return null
                return accessible.takeIf { sameNative(before, after) && withinReadDeadline() }
            }

            var readiness: AccessibleRowEvidence? = null
            while (withinReadDeadline() && readiness == null) {
                readiness = proveReady()
                if (readiness == null && withinReadDeadline()) SystemClock.sleep(50)
            }
            assertTrue("Exact visible native and accessible row did not become ready before deadline",
                readiness != null && withinReadDeadline())
            val admitted = requireNotNull(readiness)
            // Exactly one real touch. All checks are performed again before
            // input; a changed/root-lost/expired proof fails, never retried.
            tap(admitted.row, notAfterElapsedMs = deadline) { node, bounds ->
                val current = requireNotNull(proveReady()) { "Exact ready row no longer current before touch" }
                assertTrue("Ready row changed before physical touch",
                    withinReadDeadline() && sameNative(admitted.native, current.native) &&
                        admitted.root == current.root && node == current.row &&
                        bounds == current.native.bounds && node.text?.toString() == exact &&
                        node.isVisibleToUser && node.isEnabled && node.isCheckable && !node.isChecked)
                inst.sendStatus(2, Bundle().apply {
                    putString("product_chooser_row_ready_fixture",
                        "picker=$ordinal;touch=${++readyTouches};same_projection=true;" +
                            "native_visible=true;accessible_unique_contained=true")
                })
                // Marker delivery may yield. Reprove exact same evidence
                // once afterwards; fail closed rather than touch stale UI.
                val afterMarker = requireNotNull(proveReady()) { "Ready row lost after readiness marker" }
                assertTrue("Ready row changed after readiness marker",
                    withinReadDeadline() && sameNative(current.native, afterMarker.native) &&
                        current.root == afterMarker.root && node == afterMarker.row &&
                        bounds == afterMarker.native.bounds)
            }
            assertTrue("Actual exact row touch must enable selection, never launch", await(5_000L) {
                state()?.let { sameScope(it) && it.exactList === typed.exactList &&
                    it.revision == typed.revision && it.resultCount == 1 &&
                    it.selected && it.useEnabled } == true
            })
            assertNull(main { activity.productLauncherDraftForTest() })
            assertNull(main { activity.productAppOpenApprovalForTest() })
            assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
        }

        var noMatch = false
        var clearedSelection = false
        if (ordinal == 1) {
            val missing = typeThroughActualIme("zzsyntheticnomatchzz")
            assertEquals(0, missing.resultCount)
            assertFalse(missing.useEnabled)
            val root = requireNotNull(hostRoot())
            assertTrue(root.findAccessibilityNodeInfosByText(noMatchText).any {
                it.text?.toString() == noMatchText && it.isVisibleToUser &&
                    it.packageName?.toString() == ctx.packageName && it.windowId == root.windowId
            })
            noMatch = true
            clearActualSearch()
        }
        val typed = typeThroughActualIme(targetQuery)
        assertEquals("A user-typed exact synthetic search should expose one row, not auto-select it",
            1, typed.resultCount)
        touchExactMatchedRow(typed)
        if (ordinal == 1) {
            // Genuine user Clear invalidates the already checked choice.
            // Re-entering the same query still cannot revive it (A→empty→A).
            clearActualSearch()
            val repeated = typeThroughActualIme(targetQuery)
            assertTrue(repeated.revision > typed.revision && !repeated.selected && !repeated.useEnabled)
            clearedSelection = true
            touchExactMatchedRow(repeated)
        }
        inst.sendStatus(2, Bundle().apply {
            putString("product_chooser_search_fixture",
                "picker=$ordinal;ime_verified=true;snapshot_same=true;target_unique=true;no_auto_select=true;" +
                "no_match_tested=$noMatch;checked_choice_cleared=$clearedSelection;exact_row_touched=true")
        })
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
        assertTrue(fixtureMode == "normal" || fixtureMode == "postclaim" || fixtureMode == "review200" ||
            fixtureMode == "searchArabic200")
        fixtureArabic = fixtureMode == "searchArabic200"
        val largeReview = fixtureMode == "review200"
        if (largeReview) goal = "Inspect the selected synthetic application and determine whether the focus mode option is visible; this is a deliberately long draft used to verify that the app-open review presents all details before approval."
        if (fixtureArabic) goal = "افتح التطبيق التجريبي المختار للتحقق من شاشته فقط مع الحفاظ على نص المهمة دون تنفيذ أي إجراء إضافي."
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
            settings.setLanguageAndApply(if (fixtureArabic) "ar" else "en")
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
            if (largeReview || fixtureArabic) main {
                val bounds = activity.windowManager.currentWindowMetrics.bounds
                assertEquals(360, bounds.width()); assertEquals(640, bounds.height())
                assertEquals(160, activity.resources.configuration.densityDpi)
                assertEquals(2f, activity.resources.configuration.fontScale, 0.01f)
            }
            compose.onNodeWithTag("silentexec_nav_agent").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            assertTrue(await(8_000) { main { vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode } })
            val prior = main { vm.chatState.composerText }
            val exact = hasText(prior.ifEmpty { label("What should I do?", "ماذا تريد أن أفعل؟") })
            compose.onNode(hasSetTextAction() and (exact or hasAnyDescendant(exact)))
                .assertIsDisplayed().assertIsEnabled().performTextReplacement(goal)
            compose.waitForIdle()
            assertEquals(goal, main { vm.chatState.composerText })
            // The normal product entry exists BEFORE arming the synthetic scroll seam.
            workspaceNode("product_select_app").assertIsDisplayed().assertIsEnabled()
            assertTrue(main { activity.enableProductReviewQualificationForTest() })
            workspaceNode("product_select_app").assertIsDisplayed().assertIsEnabled()
                .performTouchInput { click() }
            tapButton(label("Load apps", "عرض التطبيقات"))
            pickSyntheticApp()
            tapButton(label("Use selected app", "اختيار التطبيق"))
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
            if (fixtureArabic) {
                // Separate actual Arabic RTL/200% search-only qualification.
                // The original arbitrary draft survives; no app review or launch.
                assertTrue(main { vm.uiState.isArabic })
                workspaceNode("product_cancel_selection").assertIsDisplayed().assertIsEnabled()
                    .performTouchInput { click() }
                assertNull(main { activity.productLauncherDraftForTest() })
                assertNull(main { activity.productAppOpenApprovalForTest() })
                assertFalse(vm.llamaEngine.isLoaded())
                assertEquals(FreshLocalLaunchAdmission.EMPTY, TaskStateStore.freshLocalLaunchAdmission(ctx))
                assertNoProductTargetCreationYet()
                inst.sendStatus(2, Bundle().apply { putString("product_chooser_fixture", "actual_arabic_200_search_draft_cancel_no_dispatch") })
                return
            }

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
