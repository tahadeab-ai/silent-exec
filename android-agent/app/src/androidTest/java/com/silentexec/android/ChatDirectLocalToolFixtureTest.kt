package com.silentexec.android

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
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.ChatHistoryStore
import com.silentexec.android.ui.ChatRole
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Disposable offline emulator: production Chat Send dispatch, no GGUF or provider. */
class ChatDirectLocalToolFixtureTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun localToolsUseOwnedChatWithoutModelOrDeviceActions() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        assertOffline(inst)
        val settings = AppSettings(ctx)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        val oldOnboarding = settings.onboardingReadinessShown
        val skills = SkillRegistry.listSkills().associate { it.id to it.enabled }
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = "fixture-no-model-${java.util.UUID.randomUUID()}.gguf"
            settings.onboardingReadinessShown = true
            for (id in listOf("math_evaluator", "text_stats", "csv_shape", "unit_convert")) {
                assertTrue(SkillRegistry.toggleSkill(id, true))
            }
            for (lang in listOf("en", "ar")) withFixtureLocale(inst, lang) {
                val ar = lang == "ar"
                val activity = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                    }
                    waitState(inst, "History must hydrate") { vm.chatState.historyLoaded }
                    lateinit var session: String
                    inst.runOnMainSync {
                        assertEquals(ar, vm.uiState.isArabic)
                        assertEquals(AgentTab.CHAT, vm.uiState.activeTab)
                        assertFalse(vm.chatState.isAgentMode)
                        session = vm.chatState.activeSessionId
                        assertTrue(vm.chatState.pendingAttachments.isEmpty())
                    }

                    fun checkTurn(query: String, expected: String, skill: String?, phase: String) {
                        var before = 0
                        inst.runOnMainSync {
                            assertEquals(session, vm.chatState.activeSessionId)
                            before = vm.chatState.messages.size
                            assertTrue(vm.chatState.acceptComposerText(query))
                        }
                        clickSend(inst, activity, vm, ar, session, query)
                        waitState(inst, "Direct local command did not complete: $phase") {
                            vm.chatState.messages.size == before + 2 && !vm.chatState.isStreaming &&
                                !vm.chatModelWork.hasOutstandingWork()
                        }
                        inst.runOnMainSync {
                            val turns = vm.chatState.messages.drop(before)
                            assertEquals(ChatRole.USER, turns.first().role)
                            assertEquals(query.trim(), turns.first().content)
                            val response = turns.last()
                            assertEquals(if (skill == null) ChatRole.SYSTEM_ERROR else ChatRole.ASSISTANT, response.role)
                            assertEquals(expected, response.content)
                            assertEquals(if (skill == null) emptyList<String>() else listOf(skill), response.usedSkills)
                            assertFalse(response.isStreaming)
                            assertTrue(vm.chatState.composerText.isEmpty())
                            assertEquals(session, vm.chatState.activeSessionId)
                            assertTrue(vm.chatState.pendingAttachments.isEmpty())
                            assertFalse(vm.uiState.isRunning)
                            assertFalse(vm.chatState.isModelLoading)
                            assertFalse(vm.chatModelWork.hasOutstandingWork())
                            assertFalse(vm.agentModelWork.hasOutstandingWork())
                            assertNull(vm.activeEngine)
                            assertTrue(vm.uiState.traceItems.isEmpty())
                        }
                        assertOffline(inst)
                        inst.sendStatus(2, Bundle().apply { putString("local_chat_tools", "$lang:$phase") })
                    }

                    checkTurn("=6*7", "42", "math_evaluator", "math")
                    val words = if (ar) "المحارف (Unicode): 11\nالكلمات: 2\nالأسطر: 1" else
                        "Unicode code points: 11\nWords: 2\nLines: 1"
                    checkTurn("/skill text_stats hello world", words, "text_stats", "text")
                    val csv = if (ar) "السجلات (شاملة العنوان إن وُجد): 2\nأعمدة كل سجل: 2–2\nشكل منتظم" else
                        "Records (including header, if present): 2\nColumns per record: 2–2\nRectangular shape"
                    checkTurn("/skill csv_shape a,b\n1,2", csv, "csv_shape", "csv")
                    checkTurn(if (ar) "حوّل ٥ km إلى m" else "convert 5 km to m", "5000 m", "unit_convert", "conversion")
                    assertTrue(SkillRegistry.toggleSkill("unit_convert", false))
                    checkTurn("/skill unit_convert 5 km to m", if (ar) "المهارة معطلة." else "This skill is disabled.", null, "disabled")
                    assertTrue(SkillRegistry.toggleSkill("unit_convert", true))
                    checkTurn("/skill device_control open settings", if (ar) "الأداة المحلية غير متاحة." else "That local tool is not available.", null, "unsupported")
                    // Explicit private Notes are separate from model memory and
                    // use a verified local file. Use unique synthetic fixture text.
                    val unique = "FIXTURE-NOTE-" + java.util.UUID.randomUUID().toString()
                    checkTurn("/skill save_note $unique",
                        if (ar) "حُفظت الملاحظة محليًا وتم التحقق من قراءتها."
                        else "Note saved locally and read back successfully.", "memory_notes", "note-save")
                    checkTurn("/skill search_notes $unique", "- $unique", "memory_notes", "note-search")
                    inst.runOnMainSync {
                        assertTrue(vm.chatState.messages.takeLast(4).all { it.localOnlyEvidence })
                    }
                    // Read through the durable writer queue; verified content is local.
                    val stored = ChatHistoryStore.loadSessions(ctx).single { it.id == session }
                    assertTrue(stored.messages.any { it.role == ChatRole.ASSISTANT && it.content == "5000 m" })
                    assertTrue(stored.messages.any { it.role == ChatRole.SYSTEM_ERROR && it.content ==
                        (if (ar) "المهارة معطلة." else "This skill is disabled.") })
                    inst.sendStatus(2, Bundle().apply { putString("local_chat_tools", "$lang:durable") })
                    // Exercise actual retained note admission with an immediate duplicate
                    // and navigation, before the main-thread completion can run.
                    val movedNote = "FIXTURE-ORIGIN-" + java.util.UUID.randomUUID().toString()
                    var other = ""
                    inst.runOnMainSync {
                        assertTrue(vm.submitExplicitLocalNote(ctx, "/skill save_note $movedNote", ar))
                        assertTrue(vm.chatModelWork.hasOutstandingWork())
                        assertFalse(vm.submitExplicitLocalNote(ctx, "/skill save_note $movedNote", ar))
                        MainActivity::class.java.getDeclaredMethod("newChatSession")
                            .apply { isAccessible = true }.invoke(activity)
                        other = vm.chatState.activeSessionId
                        assertNotEquals(session, other)
                        assertTrue(vm.chatState.messages.isEmpty())
                    }
                    waitState(inst, "Retained note did not finish") {
                        !vm.chatModelWork.hasOutstandingWork()
                    }
                    inst.runOnMainSync {
                        assertEquals(other, vm.chatState.activeSessionId)
                        assertTrue(vm.chatState.messages.isEmpty())
                        val origin = vm.chatState.sessions.single { it.id == session }.messages
                        assertEquals(1, origin.count { it.role == ChatRole.USER && it.content == "/skill save_note $movedNote" })
                        val response = origin.last()
                        assertEquals(ChatRole.ASSISTANT, response.role)
                        assertTrue(response.localOnlyEvidence)
                        assertEquals(listOf("memory_notes"), response.usedSkills)
                        assertEquals(if (ar) "حُفظت الملاحظة محليًا وتم التحقق من قراءتها."
                            else "Note saved locally and read back successfully.", response.content)
                    }
                    val durableOrigin = ChatHistoryStore.loadSessions(ctx).single { it.id == session }.messages
                    assertTrue(durableOrigin.last().localOnlyEvidence)
                    assertEquals(listOf("memory_notes"), durableOrigin.last().usedSkills)
                    val search = SkillRegistry.resolveExplicitLocalNote(ctx, "/skill search_notes $movedNote", ar)
                    assertTrue(search?.succeeded == true)
                    assertEquals("- $movedNote", search?.text)
                    assertOffline(inst)
                    inst.sendStatus(2, Bundle().apply { putString("local_chat_tools", "$lang:note-origin") })
                } finally {
                    inst.runOnMainSync { activity.finish() }
                    inst.waitForIdleSync()
                }
            }
        } finally {
            for ((id, enabled) in skills) SkillRegistry.toggleSkill(id, enabled)
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
            settings.onboardingReadinessShown = oldOnboarding
        }
    }

    private fun assertOffline(inst: Instrumentation) {
        val context = inst.targetContext
        assertNull(checkNotNull(context.getSystemService(ConnectivityManager::class.java)).activeNetwork)
        assertNull(SilentExecAccessibilityService.get())
    }

    private fun waitState(inst: Instrumentation, label: String, predicate: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 12_000
        while (SystemClock.uptimeMillis() < end) {
            var ok = false
            inst.runOnMainSync { ok = predicate() }
            if (ok) return
            SystemClock.sleep(100)
        }
        error(label)
    }

    private fun clickSend(
        inst: Instrumentation, activity: MainActivity, vm: SilentExecSessionViewModel,
        ar: Boolean, session: String, query: String
    ) {
        val pkg = inst.targetContext.packageName
        val label = if (ar) "إرسال" else "Send"
        val min = kotlin.math.ceil(48.0 * inst.targetContext.resources.displayMetrics.density).toInt()
        fun ownsDraft(): Boolean {
            var owns = false
            inst.runOnMainSync {
                owns = MainActivity.activeInstance === activity && !activity.isFinishing && !activity.isDestroyed &&
                    androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).contains(activity) &&
                    vm.hasRuntimeAdmission() && vm.uiState.activeTab == AgentTab.CHAT &&
                    vm.chatState.activeSessionId == session && vm.chatState.composerText == query &&
                    vm.chatState.canSubmitConversationDestination(
                        AgentTab.CHAT, vm.uiState.activeTab, session, vm.uiState.isRunning, false
                    ) && !vm.chatModelWork.hasOutstandingWork() && !vm.agentModelWork.hasOutstandingWork()
            }
            return owns
        }

        data class ProviderPin(val windowId: Int, val area: Rect, val target: Rect)
        data class ProviderObservation(val pin: ProviderPin?, val details: String)
        data class LivePin(
            val semanticId: Int,
            val visible: androidx.compose.ui.unit.DpRect,
            val root: androidx.compose.ui.unit.DpRect,
            val screen: androidx.compose.ui.geometry.Rect
        )

        // Preserve the external Accessibility gate. Synchronize the actual
        // Compose tree before every provider sample, then refresh each node
        // rather than accepting old provider-cache entries across recomposition.
        fun providerSample(): ProviderObservation {
            composeRule.waitForIdle()
            inst.waitForIdleSync()
            check(ownsDraft()) { "Chat owner or draft changed before provider sample" }
            val root = inst.uiAutomation.rootInActiveWindow
                ?: return ProviderObservation(null, "root=missing")
            if (root.packageName?.toString() != pkg) return ProviderObservation(null, "root=foreign")
            val id = root.windowId
            if (!root.refresh() || root.windowId != id || root.packageName?.toString() != pkg) {
                return ProviderObservation(null, "root=stale")
            }
            val area = Rect().also(root::getBoundsInScreen)
            if (area.isEmpty) return ProviderObservation(null, "root=empty")
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val matches = mutableListOf<Rect>()
            queue.add(root)
            var scanned = 0
            var complete = true
            var refreshFailures = 0
            var exact = 0
            var enabled = 0
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                check(++scanned <= 512) { "Fixture window exceeded node budget" }
                if (node.windowId != id || node.packageName?.toString() != pkg) {
                    complete = false
                    break
                }
                if (!node.refresh() || node.windowId != id || node.packageName?.toString() != pkg) {
                    refreshFailures++
                    complete = false
                    continue
                }
                if (node.contentDescription?.toString() == label) {
                    exact++
                    if (node.isEnabled) enabled++
                    val r = Rect().also(node::getBoundsInScreen)
                    if (node.isVisibleToUser && node.isEnabled && node.isClickable &&
                        !r.isEmpty && area.contains(r) && r.width() >= min && r.height() >= min &&
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                        matches.add(Rect(r))
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i)
                    if (child == null) complete = false else queue.add(child)
                }
            }
            val latest = inst.uiAutomation.rootInActiveWindow
            if (latest == null || latest.windowId != id || latest.packageName?.toString() != pkg ||
                !latest.refresh() || latest.windowId != id || latest.packageName?.toString() != pkg ||
                Rect().also(latest::getBoundsInScreen) != area) complete = false
            val details = "complete=$complete refresh_failures=$refreshFailures exact=$exact enabled=$enabled qualified=${matches.size}"
            if (!complete || exact != 1 || matches.size != 1) return ProviderObservation(null, details)
            return ProviderObservation(ProviderPin(id, Rect(area), matches.single()), details)
        }

        fun diagnostic(snapshot: String, live: String) {
            inst.sendStatus(2, Bundle().apply {
                putString("local_chat_send_geometry", "${if (ar) "ar" else "en"} live=$live external=$snapshot")
            })
        }

        val control = composeRule.onNodeWithContentDescription(label, useUnmergedTree = true)
        fun livePin(): LivePin {
            composeRule.waitForIdle()
            assertTrue("Exact Chat owner, route, draft, or admission changed before dispatch", ownsDraft())
            val matches = composeRule.onAllNodesWithContentDescription(label, useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertEquals("Send must be unique in the live Compose tree", 1, matches.size)
            control.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val node = control.fetchSemanticsNode()
            assertEquals(matches.single().id, node.id)
            val visible = control.getBoundsInRoot()
            assertEquals("Send is clipped in the live Compose tree", control.getUnclippedBoundsInRoot(), visible)
            assertTrue("Send must have a full 48dp target",
                visible.right - visible.left >= 48.dp && visible.bottom - visible.top >= 48.dp)
            val root = composeRule.onRoot(useUnmergedTree = true)
            root.assertIsDisplayed()
            val rootBounds = root.getBoundsInRoot()
            assertTrue("Send lies outside the owned Compose root",
                visible.left >= rootBounds.left && visible.right <= rootBounds.right &&
                    visible.top >= rootBounds.top && visible.bottom <= rootBounds.bottom)

            // Semantics boundsInWindow is in pixels. Convert to screen coordinates
            // with the actual owning decor view's screen/window translation,
            // rather than assuming status-bar or root offsets.
            val locationOnScreen = IntArray(2)
            val locationInWindow = IntArray(2)
            lateinit var window: androidx.compose.ui.geometry.Rect
            inst.runOnMainSync {
                assertSame(activity, MainActivity.activeInstance)
                val decor = activity.window.decorView
                assertTrue(decor.isAttachedToWindow)
                decor.getLocationOnScreen(locationOnScreen)
                decor.getLocationInWindow(locationInWindow)
                window = node.boundsInWindow
            }
            val dx = locationOnScreen[0] - locationInWindow[0]
            val dy = locationOnScreen[1] - locationInWindow[1]
            val screen = androidx.compose.ui.geometry.Rect(
                window.left + dx, window.top + dy, window.right + dx, window.bottom + dy)
            assertTrue("Live window bounds are invalid", screen.left.isFinite() && screen.top.isFinite() &&
                screen.right.isFinite() && screen.bottom.isFinite() && !screen.isEmpty)
            return LivePin(node.id, visible, rootBounds, screen)
        }

        var last = "not_sampled"
        fun sampleBoth(): Pair<ProviderPin, LivePin>? {
            val external = providerSample()
            last = external.details
            val live = livePin()
            val provider = external.pin ?: return null
            val p = provider.target
            val c = live.screen
            // Both gates independently require full-size unclipped dimensions.
            // Only allow a one-pixel coordinate rounding difference, never a
            // smaller touch target or a different position/window.
            val agrees = kotlin.math.abs(p.left - c.left) <= 1f && kotlin.math.abs(p.top - c.top) <= 1f &&
                kotlin.math.abs(p.right - c.right) <= 1f && kotlin.math.abs(p.bottom - c.bottom) <= 1f
            last = "${external.details} geometry_agrees=$agrees"
            return if (agrees) provider to live else null
        }

        // Preserve the original bounded stable-target gate and exact single
        // pointer dispatch. Fail closed if the refreshed external gate or
        // independent Compose geometry cannot establish the same target.
        val deadline = SystemClock.uptimeMillis() + 12_000
        var previous: Pair<ProviderPin, LivePin>? = null
        var stableSince = 0L
        try {
            while (SystemClock.uptimeMillis() < deadline) {
                val current = sampleBoth()
                val now = SystemClock.uptimeMillis()
                if (current == null || current != previous) stableSince = now
                previous = current
                if (current != null && now - stableSince >= 240L) {
                    check(sampleBoth() == current && ownsDraft()) { "Send geometry or draft changed before tap" }
                    assertOffline(inst)
                    diagnostic(last, "unique-full-size-enabled-agreed")
                    val target = current.first.target
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                        val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                            target.exactCenterX(), target.exactCenterY(), 0)
                        try {
                            check(inst.uiAutomation.injectInputEvent(event, true)) { "Send touch was not delivered" }
                        } finally { event.recycle() }
                    }
                    return
                }
                SystemClock.sleep(120)
            }
            error("No stable unique full-size enabled Send control in both trees: $last")
        } catch (failure: Throwable) {
            diagnostic(last, "blocked")
            throw failure
        }
    }
}
