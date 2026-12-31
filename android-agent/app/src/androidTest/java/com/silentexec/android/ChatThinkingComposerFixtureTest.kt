package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Offline app UI, no model execution: verify the real persisted request control. */
class ChatThinkingComposerFixtureTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun thinkingComposerTogglesOnlyTheSelectedChatSetting() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        assertNull(checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)).activeNetwork)
        assertNull(SilentExecAccessibilityService.get())
        val settings = AppSettings(ctx)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldThinking = settings.thinkingModeEnabled
        val oldOnboarding = settings.onboardingReadinessShown
        val automation = inst.uiAutomation
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = "Qwen3.5-2B-Q4_K_M.gguf"
            settings.onboardingReadinessShown = true
            for (lang in listOf("en", "ar")) withFixtureLocale(inst, lang) {
                settings.thinkingModeEnabled = false
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
                    waitState(inst, "Chat history not ready") { vm.chatState.historyLoaded }
                    var count = 0
                    lateinit var session: String
                    val ar = lang == "ar"
                    val draft = if (ar) "مسودة اختبار التفكير" else "Thinking fixture draft"
                    inst.runOnMainSync {
                        assertEquals(AgentTab.CHAT, vm.uiState.activeTab)
                        assertEquals(ar, vm.uiState.isArabic)
                        assertEquals(settings.activeModelFile, vm.uiState.activeModelFile)
                        assertTrue(vm.chatState.acceptComposerText(draft))
                        count = vm.chatState.messages.size
                        session = vm.chatState.activeSessionId
                    }
                    val off = if (ar) "طلب التفكير متوقف" else "Thinking request off"
                    val on = if (ar) "طلب التفكير مفعّل" else "Thinking requested"
                    fun toggle(expectedBefore: String, expectedAfter: Boolean) {
                        val node = awaitControl(inst, activity, expectedBefore, true)
                        rootMatchedTouch(inst, activity, vm, node, hasTestTag("silentexec_chat_thinking"),
                            "thinking-toggle") {
                            findControls(inst)?.singleOrNull()?.takeIf {
                                it.isEnabled && it.isChecked == !expectedAfter &&
                                    it.stateDescription?.toString() == expectedBefore &&
                                    it.isClickable && it.actionList.any { a -> a.id == AccessibilityNodeInfo.ACTION_CLICK }
                            }
                        }
                        waitState(inst, "Setting did not persist") {
                            vm.uiState.thinkingModeEnabled == expectedAfter &&
                                settings.thinkingModeEnabled == expectedAfter
                        }
                        inst.runOnMainSync {
                            assertEquals(session, vm.chatState.activeSessionId)
                            assertEquals(draft, vm.chatState.composerText)
                            assertEquals(count, vm.chatState.messages.size)
                            assertFalse(vm.chatState.isStreaming)
                            assertFalse(vm.chatState.isModelLoading)
                            assertFalse(vm.uiState.isRunning)
                            assertFalse(vm.chatModelWork.hasOutstandingWork())
                            assertFalse(vm.agentModelWork.hasOutstandingWork())
                            assertNull(vm.activeEngine)
                        }
                    }
                    toggle(off, true)
                    toggle(on, false)
                    awaitControl(inst, activity, off, true)
                    inst.sendStatus(2, Bundle().apply { putString("chat_thinking", "$lang:toggle-setting-only") })
                    // Real IME must not hide or clip the new thinking control.
                    focusDraft(inst, activity, vm, draft)
                    waitState(inst, "Keyboard did not become visible") { imeVisible(activity) }
                    awaitControl(inst, activity, off, true)
                    val keyTime = SystemClock.uptimeMillis()
                    for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                        assertTrue(automation.injectInputEvent(android.view.KeyEvent(keyTime,
                            SystemClock.uptimeMillis(), action, android.view.KeyEvent.KEYCODE_BACK, 0), true))
                    }
                    waitState(inst, "Keyboard did not dismiss") { !imeVisible(activity) }
                    inst.runOnMainSync {
                        assertEquals(draft, vm.chatState.composerText)
                        assertEquals(count, vm.chatState.messages.size)
                        assertFalse(vm.uiState.thinkingModeEnabled)
                    }
                    inst.sendStatus(2, Bundle().apply { putString("chat_thinking", "$lang:ime-visible") })
                    // Synthetic route/model change: no load or inference, test capability UI.
                    inst.runOnMainSync { vm.uiState.activeModelFile = "unknown.gguf" }
                    awaitControl(inst, activity, if (ar) "غير متحقق لهذا النموذج" else "Not verified for this model", false)
                    inst.sendStatus(2, Bundle().apply { putString("chat_thinking", "$lang:unknown-disabled") })
                    // The provider can retain an obsolete child after the mode changes.
                    // Test the live Compose tree instead, with positive route evidence,
                    // and switch using a real, fully visible physical touch target.
                    val thinkingTag = "silentexec_chat_thinking"
                    val agentTag = "silentexec_nav_agent"
                    val chatTag = "silentexec_nav_chat"
                    composeRule.waitForIdle()
                    assertEquals(1, composeRule.onAllNodesWithTag(thinkingTag, useUnmergedTree = true)
                        .fetchSemanticsNodes().size)
                    composeRule.onNodeWithTag(thinkingTag).assertIsDisplayed()
                    val mode = composeRule.onNodeWithTag(agentTag)
                    mode.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                    val visible = mode.getBoundsInRoot()
                    assertEquals("Agent tab clipped", mode.getUnclippedBoundsInRoot(), visible)
                    assertTrue("Agent tab must have a full 48dp target",
                        visible.right - visible.left >= 48.dp && visible.bottom - visible.top >= 48.dp)
                    inst.runOnMainSync {
                        assertSame(activity, MainActivity.activeInstance)
                        assertEquals(AgentTab.CHAT, vm.uiState.activeTab)
                        assertFalse(vm.chatState.isAgentMode)
                    }
                    mode.performTouchInput { click() }
                    waitState(inst, "Agent destination must require review for the existing Chat draft") {
                        vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.requiresComposerModeReview &&
                            !vm.chatState.isAgentMode && vm.chatState.composerText == draft
                    }
                    composeRule.waitForIdle()
                    assertTrue("Thinking must not appear in Agent before explicit draft review",
                        composeRule.onAllNodesWithTag(thinkingTag, useUnmergedTree = true)
                            .fetchSemanticsNodes().isEmpty())
                    // Confirm the preserved draft belongs to the Agent route;
                    // this is a real, fully visible touch and never submits it.
                    val chooseLabel = if (ar) "اختيار الوكيل للمسودة المستعادة" else "Choose Agent for restored draft"
                    val choose = composeRule.onNodeWithContentDescription(chooseLabel)
                    choose.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                    val choiceBounds = choose.getBoundsInRoot()
                    assertEquals("Agent review choice clipped", choose.getUnclippedBoundsInRoot(), choiceBounds)
                    assertTrue("Agent review choice must have a full 48dp target",
                        choiceBounds.right - choiceBounds.left >= 48.dp &&
                            choiceBounds.bottom - choiceBounds.top >= 48.dp)
                    inst.runOnMainSync {
                        assertSame(activity, MainActivity.activeInstance)
                        assertEquals(session, vm.chatState.activeSessionId)
                        assertEquals(AgentTab.AGENT, vm.uiState.activeTab)
                        assertTrue(vm.chatState.requiresComposerModeReview)
                        assertFalse(vm.chatState.isAgentMode)
                        assertEquals(draft, vm.chatState.composerText)
                    }
                    choose.performTouchInput { click() }
                    waitState(inst, "Explicit Agent choice did not preserve draft") {
                        vm.uiState.activeTab == AgentTab.AGENT && vm.chatState.isAgentMode &&
                            !vm.chatState.requiresComposerModeReview && vm.chatState.composerText == draft
                    }
                    composeRule.waitForIdle()
                    composeRule.onNodeWithTag(chatTag)
                        .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                    assertTrue("Thinking belongs in Chat, not Agent",
                        composeRule.onAllNodesWithTag(thinkingTag, useUnmergedTree = true)
                            .fetchSemanticsNodes().isEmpty())
                    inst.runOnMainSync {
                        assertSame(activity, MainActivity.activeInstance)
                        assertEquals(session, vm.chatState.activeSessionId)
                        assertEquals(draft, vm.chatState.composerText)
                        assertEquals(count, vm.chatState.messages.size)
                        assertFalse(vm.uiState.thinkingModeEnabled)
                        assertFalse(settings.thinkingModeEnabled)
                        assertFalse(vm.chatState.isStreaming)
                        assertFalse(vm.chatState.isModelLoading)
                        assertFalse(vm.uiState.isRunning)
                        assertFalse(vm.chatModelWork.hasOutstandingWork())
                        assertFalse(vm.agentModelWork.hasOutstandingWork())
                        assertNull(vm.activeEngine)
                    }
                    inst.sendStatus(2, Bundle().apply { putString("chat_thinking", "$lang:agent-absent") })
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                }
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.thinkingModeEnabled = oldThinking
            settings.onboardingReadinessShown = oldOnboarding
        }
    }

    private fun imeVisible(activity: MainActivity): Boolean =
        androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true

    private fun findDraftEditor(inst: Instrumentation, draft: String): AccessibilityNodeInfo? {
        val pkg = inst.targetContext.packageName
        val root = inst.uiAutomation.rootInActiveWindow ?: return null
        val id = root.windowId
        if (root.packageName?.toString() != pkg) return null
        val area = Rect().also(root::getBoundsInScreen)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val out = mutableListOf<AccessibilityNodeInfo>()
        var scanned = 0
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            check(++scanned <= 512)
            if (n.windowId != id || n.packageName?.toString() != pkg) return null
            if (n.isEditable && n.text?.toString() == draft) {
                if (!n.refresh() || n.windowId != id || n.packageName?.toString() != pkg) return null
                val r = Rect().also(n::getBoundsInScreen)
                if (n.isEditable && n.isVisibleToUser && n.isEnabled && n.text?.toString() == draft &&
                    !r.isEmpty && area.contains(r) &&
                    n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) out.add(n)
            }
            for (i in 0 until n.childCount) queue.add(n.getChild(i) ?: return null)
        }
        val latest = inst.uiAutomation.rootInActiveWindow ?: return null
        if (latest.windowId != id || latest.packageName?.toString() != pkg ||
            Rect().also(latest::getBoundsInScreen) != area) return null
        check(out.size <= 1) { "Ambiguous owned draft editor" }
        return out.singleOrNull()
    }

    private fun focusDraft(inst: Instrumentation, activity: MainActivity, vm: SilentExecSessionViewModel, draft: String) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            composeRule.waitForIdle()
            val node = findDraftEditor(inst, draft)
            if (node != null) {
                rootMatchedTouch(inst, activity, vm, node,
                    hasSetTextAction() and hasText(draft, substring = false, ignoreCase = false),
                    "draft-focus") { findDraftEditor(inst, draft) }
                return
            }
            SystemClock.sleep(100)
        }
        error("Exact owned draft editor not available")
    }

    private fun waitState(inst: Instrumentation, label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < deadline) {
            composeRule.waitForIdle()
            var ok = false
            inst.runOnMainSync { ok = predicate() }
            if (ok) return
            SystemClock.sleep(100)
        }
        error(label)
    }

    private fun awaitControl(inst: Instrumentation, activity: MainActivity, state: String, enabled: Boolean): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 12_000
        val min = kotlin.math.ceil(48.0 * inst.targetContext.resources.displayMetrics.density).toInt()
        var previous: Pair<Int, Rect>? = null
        var stableSince = 0L
        val expectedChecked = state == "Thinking requested" || state == "طلب التفكير مفعّل"
        val observed = linkedSetOf<String>()
        fun record(sample: String) {
            if (observed.size < 24) observed.add(sample)
        }
        while (SystemClock.uptimeMillis() < deadline) {
            // The Compose rule installs a test frame clock. Wall-clock sleeps and
            // provider refresh alone cannot advance a queued recomposition.
            composeRule.waitForIdle()
            var owns = false
            inst.runOnMainSync { owns = MainActivity.activeInstance === activity && !activity.isFinishing && !activity.isDestroyed }
            check(owns) { "Thinking fixture lost Chat owner" }
            val controls = findControls(inst, ::record)
            if (controls != null) {
                record("complete count=${controls.size}")

                check(controls.size <= 1) { "Ambiguous Thinking controls" }
                val node = controls.singleOrNull()
                if (node != null && node.isEnabled == enabled && node.isChecked == expectedChecked &&
                    node.stateDescription?.toString() == state) {
                    val r = Rect().also(node::getBoundsInScreen)
                    if (r.width() >= min && r.height() >= min && (!enabled ||
                        (node.isClickable && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }))) {
                        val current = node.windowId to r
                        val now = SystemClock.uptimeMillis()
                        if (current != previous) stableSince = now
                        previous = current
                        if (now - stableSince >= 240L) return node
                        SystemClock.sleep(120)
                        continue
                    }
                }
            }
            previous = null
            SystemClock.sleep(100)
        }
        var ownerState = ""
        inst.runOnMainSync {
            val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
            ownerState = "requested=${vm.uiState.thinkingModeEnabled} " +
                "persisted=${AppSettings(inst.targetContext).thinkingModeEnabled} " +
                "historyLoaded=${vm.chatState.historyLoaded} blocked=${vm.chatState.historyInteractionBlocked} " +
                "review=${vm.chatState.requiresComposerModeReview} agent=${vm.chatState.isAgentMode} " +
                "streaming=${vm.chatState.isStreaming} loading=${vm.chatState.isModelLoading} running=${vm.uiState.isRunning}"
        }
        // Never accept a stale or missing platform node just because the live
        // Compose state is correct; include current semantics for diagnosis.
        val live = composeRule.onAllNodesWithTag("silentexec_chat_thinking", useUnmergedTree = true)
            .fetchSemanticsNodes().map { node -> node.config.toString() }
        error("Thinking control expected state=$state enabled=$enabled minPx=$min; " +
            "owner=$ownerState; observations=${observed.joinToString(" | ")}; live=$live")
    }

    /**
     * Accessibility establishes an exact, owned external target; Compose
     * maps a single physical touch to the actual root instead of injecting
     * ambiguous raw screen coordinates. Never retry an uncertain dispatch.
     */
    private fun rootMatchedTouch(
        inst: Instrumentation,
        activity: MainActivity,
        vm: SilentExecSessionViewModel,
        original: AccessibilityNodeInfo,
        matcher: SemanticsMatcher,
        category: String,
        revalidate: () -> AccessibilityNodeInfo?
    ) {
        val pkg = inst.targetContext.packageName
        val id = original.windowId
        val target = Rect().also(original::getBoundsInScreen)
        val density = activity.resources.displayMetrics.density
        val minimum = kotlin.math.ceil(48.0 * density).toInt()
        check(!target.isEmpty)
        if (category == "thinking-toggle") check(target.width() >= minimum && target.height() >= minimum)
        fun ownedWindow(): Rect {
            inst.runOnMainSync {
                check(MainActivity.activeInstance === activity && !activity.isDestroyed && !activity.isFinishing &&
                    vm.uiState.activeTab == AgentTab.CHAT && !vm.chatState.isAgentMode) {
                    "Chat owner changed before physical touch"
                }
            }
            val root = checkNotNull(inst.uiAutomation.rootInActiveWindow)
            check(root.windowId == id && root.packageName?.toString() == pkg)
            val window = checkNotNull(inst.uiAutomation.windows.singleOrNull { it.id == id && it.isActive }) {
                "Exact active Chat window not available"
            }
            val area = Rect().also(window::getBoundsInScreen)
            check(area.contains(Rect().also(root::getBoundsInScreen)) && area.contains(target))
            return area
        }
        composeRule.waitForIdle()
        val windowArea = ownedWindow()
        val collection = composeRule.onAllNodes(matcher)
        check(collection.fetchSemanticsNodes().size == 1) { "Exact rendered Chat target not unique" }
        val control = collection[0]
        control.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val visible = control.getBoundsInRoot()
        check(visible == control.getUnclippedBoundsInRoot() &&
            visible.right > visible.left && visible.bottom > visible.top)
        if (category == "thinking-toggle") {
            check(visible.right - visible.left >= 48.dp && visible.bottom - visible.top >= 48.dp)
        }
        val semantic = control.fetchSemanticsNode()
        val local = semantic.boundsInWindow
        val rootLayout = semantic.boundsInRoot
        // Accessibility reports adjusted touch bounds while boundsInWindow is
        // the actual layout. Only an exact editable draft may use the former.
        val rootTouch = semantic.touchBoundsInRoot
        val screenOffsetX = local.left - rootLayout.left + windowArea.left
        val screenOffsetY = local.top - rootLayout.top + windowArea.top
        val rendered = local.translate(windowArea.left.toFloat(), windowArea.top.toFloat())
        val expanded = rootTouch.translate(screenOffsetX, screenOffsetY)
        fun near(a: Float, b: Int): Boolean = kotlin.math.abs(a - b.toFloat()) <= 2f
        val exact = near(rendered.left, target.left) && near(rendered.top, target.top) &&
            near(rendered.right, target.right) && near(rendered.bottom, target.bottom)
        // Accept only an external editor rectangle between the full layout and
        // Compose's actual minimum-target-expanded bounds. A center tap must
        // be strictly inside both, not just inside the expanded hit region.
        val containsLayout = target.left <= rendered.left + 2f &&
            target.top <= rendered.top + 2f && target.right >= rendered.right - 2f &&
            target.bottom >= rendered.bottom - 2f
        val insideTouch = target.left >= expanded.left - 2f &&
            target.top >= expanded.top - 2f && target.right <= expanded.right + 2f &&
            target.bottom <= expanded.bottom + 2f
        val center = rendered.center
        val safeCenter = center.x > target.left + 2f && center.x < target.right - 2f &&
            center.y > target.top + 2f && center.y < target.bottom - 2f &&
            center.x > rendered.left + 2f && center.x < rendered.right - 2f &&
            center.y > rendered.top + 2f && center.y < rendered.bottom - 2f
        val screenPosition = semantic.positionOnScreen
        val mappingConsistent = kotlin.math.abs(screenPosition.x - rendered.left) <= 2f &&
            kotlin.math.abs(screenPosition.y - rendered.top) <= 2f
        val consistentMinimum = rendered.width > 0f && rendered.height > 0f &&
            kotlin.math.abs(local.width - rootLayout.width) <= 2f &&
            kotlin.math.abs(local.height - rootLayout.height) <= 2f &&
            expanded.width <= maxOf(rendered.width, minimum.toFloat()) + 2f &&
            expanded.height <= maxOf(rendered.height, minimum.toFloat()) + 2f &&
            kotlin.math.abs(expanded.center.x - center.x) <= 2f &&
            kotlin.math.abs(expanded.center.y - center.y) <= 2f
        val draftExpansion = category == "draft-focus" && original.isEditable &&
            hasSetTextAction().matches(semantic) && containsLayout && insideTouch &&
            safeCenter && consistentMinimum
        val geometry = "category=$category,external=$target,layout=$rendered,touch=$expanded,window=$windowArea,screenPosition=$screenPosition,minPx=$minimum"
        check(if (category == "draft-focus") mappingConsistent && safeCenter && (exact || draftExpansion) else exact) {
            "Displayed Chat touch geometry differs from owned external target: $geometry"
        }
        val latest = checkNotNull(revalidate()) { "Exact Chat target no longer available" }
        check(latest.windowId == id && latest.packageName?.toString() == pkg &&
            latest.isVisibleToUser && latest.isEnabled &&
            latest.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } &&
            Rect().also(latest::getBoundsInScreen) == target && ownedWindow() == windowArea)
        if (category == "draft-focus") check(latest.isEditable && latest == original)
        val fresh = collection.fetchSemanticsNodes().singleOrNull()
        check(fresh != null && fresh.id == semantic.id &&
            fresh.boundsInWindow == local && fresh.boundsInRoot == rootLayout &&
            fresh.touchBoundsInRoot == rootTouch && fresh.positionOnScreen == screenPosition &&
            control.getBoundsInRoot() == visible && control.getUnclippedBoundsInRoot() == visible) {
            "Rendered Chat target moved before physical touch: $geometry"
        }
        control.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        inst.sendStatus(2, Bundle().apply {
            putString("chat_thinking_touch", "root-mapped-touch,category=$category,window=$id,bounds=$target,density=$density")
        })
        control.performTouchInput { click() }
    }

    /** A complete owned tree is mandatory for visibility or absence. */
    private fun findControls(inst: Instrumentation, record: (String) -> Unit = {}): List<AccessibilityNodeInfo>? {
        val pkg = inst.targetContext.packageName
        val root = inst.uiAutomation.rootInActiveWindow ?: run { record("no root"); return null }
        if (root.packageName?.toString() != pkg) { record("foreign root"); return null }
        val id = root.windowId
        val area = Rect().also(root::getBoundsInScreen)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val out = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        var scanned = 0
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            check(++scanned <= 512)
            if (n.windowId != id || n.packageName?.toString() != pkg) return null
            val r = Rect().also(n::getBoundsInScreen)
            if (n.viewIdResourceName == "silentexec_chat_thinking") {
                // getChild can return an out-of-date framework cache entry even
                // when the VM already persisted a newer toggle state. Obtain the
                // actual current node from the app before testing its semantics.
                // Never accept an obsolete or foreign node or relax geometry.
                val beforeState = n.stateDescription?.toString()
                val beforeChecked = n.isChecked
                if (!n.refresh()) { record("tag obsolete on refresh"); return null }
                if (n.windowId != id || n.packageName?.toString() != pkg ||
                    n.viewIdResourceName != "silentexec_chat_thinking") {
                    record("tag identity changed on refresh"); return null
                }
                n.getBoundsInScreen(r)
                val afterState = n.stateDescription?.toString()
                if (beforeState != afterState || beforeChecked != n.isChecked) {
                    val transition = "cached=$beforeState/$beforeChecked fresh=$afterState/${n.isChecked}"
                    record(transition)
                    inst.sendStatus(2, Bundle().apply { putString("chat_thinking_refresh", transition) })
                }
                record("tag state=${n.stateDescription} enabled=${n.isEnabled} checked=${n.isChecked} " +
                    "clickable=${n.isClickable} clickAction=${n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }} " +
                    "visible=${n.isVisibleToUser} bounds=$r area=$area contains=${area.contains(r)}")
                if (n.isVisibleToUser && !r.isEmpty && area.contains(r)) out.add(n)
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: run { record("incomplete child"); return null }
                queue.add(child)
            }
        }
        val latest = inst.uiAutomation.rootInActiveWindow ?: return null
        if (latest.windowId != id || latest.packageName?.toString() != pkg) {
            record("root changed at end"); return null
        }
        return out
    }
}
