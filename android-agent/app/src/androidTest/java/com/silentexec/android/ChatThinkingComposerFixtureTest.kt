package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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
        val gallery = InstrumentationRegistry.getArguments().getString("finalWorkspaceGallery") == "true"
        val dark = InstrumentationRegistry.getArguments().getString("galleryTheme") == "dark"
        val oldTheme = settings.themeMode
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
            if (gallery) settings.themeMode = if (dark) com.silentexec.android.core.ThemeMode.DARK else com.silentexec.android.core.ThemeMode.LIGHT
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
                        val root = checkNotNull(automation.rootInActiveWindow)
                        check(root.windowId == node.windowId && root.packageName?.toString() == ctx.packageName)
                        tapOnce(inst, Rect().also(node::getBoundsInScreen))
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
                    if (gallery) {
                        awaitControl(inst, activity, on, true)
                        captureFinalWorkspaceGallery(inst, activity, lang, dark, "chat-thinking-on")
                    }
                    toggle(on, false)
                    awaitControl(inst, activity, off, true)
                    if (gallery) captureFinalWorkspaceGallery(inst, activity, lang, dark, "chat-thinking-off")
                    inst.sendStatus(2, Bundle().apply { putString("chat_thinking", "$lang:toggle-setting-only") })
                    // Real IME must not hide or clip the new thinking control.
                    focusDraft(inst, draft)
                    waitState(inst, "Keyboard did not become visible") { imeVisible(activity) }
                    awaitControl(inst, activity, off, true)
                    if (gallery) {
                        assertTrue(imeVisible(activity))
                        captureFinalWorkspaceGallery(inst, activity, lang, dark, "chat-thinking-ime")
                    }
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
                    val agentLabel = if (ar) "التبديل إلى وضع الوكيل" else "Switch to Agent mode"
                    val chatLabel = if (ar) "التبديل إلى وضع المحادثة" else "Switch to Chat mode"
                    composeRule.waitForIdle()
                    assertEquals(1, composeRule.onAllNodesWithTag(thinkingTag, useUnmergedTree = true)
                        .fetchSemanticsNodes().size)
                    composeRule.onNodeWithTag(thinkingTag).assertIsDisplayed()
                    val mode = composeRule.onNodeWithContentDescription(agentLabel)
                    mode.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
                    val visible = mode.getBoundsInRoot()
                    assertEquals("Mode switch clipped", mode.getUnclippedBoundsInRoot(), visible)
                    assertTrue("Mode switch must have a full 48dp target",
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
                    composeRule.onNodeWithContentDescription(chatLabel)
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
            if (gallery) settings.themeMode = oldTheme
        }
    }

    private fun imeVisible(activity: MainActivity): Boolean =
        androidx.core.view.ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true

    private fun focusDraft(inst: Instrumentation, draft: String) {
        val pkg = inst.targetContext.packageName
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            composeRule.waitForIdle()
            val root = inst.uiAutomation.rootInActiveWindow
            if (root != null && root.packageName?.toString() == pkg) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val out = mutableListOf<AccessibilityNodeInfo>()
                val id = root.windowId
                var complete = true
                var scanned = 0
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val n = queue.removeFirst()
                    check(++scanned <= 512)
                    if (n.windowId != id || n.packageName?.toString() != pkg) { complete = false; break }
                    if (n.isEditable && n.isVisibleToUser && n.isEnabled && n.text?.toString() == draft &&
                        n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) out.add(n)
                    for (i in 0 until n.childCount) {
                        val child = n.getChild(i)
                        if (child == null) complete = false else queue.add(child)
                    }
                }
                if (complete) {
                    check(out.size <= 1) { "Ambiguous owned draft editor" }
                    if (out.size == 1) {
                        val latest = checkNotNull(inst.uiAutomation.rootInActiveWindow)
                        check(latest.windowId == id && latest.packageName?.toString() == pkg)
                        val area = Rect().also(root::getBoundsInScreen)
                        val target = Rect().also(out.single()::getBoundsInScreen)
                        check(!target.isEmpty && area.contains(target)) { "Editor is clipped" }
                        tapOnce(inst, target)
                        return
                    }
                }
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

    /** One physical action only; never loop on an uncertain dispatched input. */
    private fun tapOnce(inst: Instrumentation, target: Rect) {
        check(!target.isEmpty)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                target.exactCenterX(), target.exactCenterY(), 0)
            try {
                check(inst.uiAutomation.injectInputEvent(event, true)) { "Fixture touch was not delivered" }
            } finally { event.recycle() }
        }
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
