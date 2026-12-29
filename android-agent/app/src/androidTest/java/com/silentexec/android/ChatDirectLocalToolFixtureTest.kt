package com.silentexec.android

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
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
import org.junit.Test

/** Disposable offline emulator: production Chat Send dispatch, no GGUF or provider. */
class ChatDirectLocalToolFixtureTest {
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
        val deadline = SystemClock.uptimeMillis() + 12_000
        val min = kotlin.math.ceil(48.0 * inst.targetContext.resources.displayMetrics.density).toInt()
        data class Pin(val id: Int, val area: Rect, val target: Rect)
        fun ownsDraft(): Boolean {
            var owns = false
            inst.runOnMainSync {
                owns = MainActivity.activeInstance === activity && !activity.isFinishing && !activity.isDestroyed &&
                    vm.hasRuntimeAdmission() && vm.uiState.activeTab == AgentTab.CHAT &&
                    vm.chatState.activeSessionId == session && vm.chatState.composerText == query &&
                    !vm.chatState.isAgentMode && !vm.chatState.isStreaming && !vm.uiState.isRunning
            }
            return owns
        }
        fun sample(): Pin? {
            check(ownsDraft()) { "Chat owner or draft changed before dispatch" }
            val root = inst.uiAutomation.rootInActiveWindow
            if (root != null && root.packageName?.toString() == pkg) {
                val id = root.windowId
                val area = Rect().also(root::getBoundsInScreen)
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                val matches = mutableListOf<AccessibilityNodeInfo>()
                queue.add(root)
                var scanned = 0
                var complete = true
                while (queue.isNotEmpty()) {
                    val node = queue.removeFirst()
                    check(++scanned <= 512) { "Fixture window exceeded node budget" }
                    if (node.windowId != id || node.packageName?.toString() != pkg) {
                        complete = false
                        break
                    }
                    val r = Rect().also(node::getBoundsInScreen)
                    if (node.contentDescription?.toString() == label && node.isVisibleToUser &&
                        node.isEnabled && node.isClickable && !r.isEmpty && area.contains(r) &&
                        r.width() >= min && r.height() >= min &&
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) matches.add(node)
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i)
                        if (child == null) complete = false else queue.add(child)
                    }
                }
                if (complete) {
                    check(matches.size <= 1) { "Ambiguous Send control" }
                    if (matches.size == 1) {
                        val latest = inst.uiAutomation.rootInActiveWindow ?: return null
                        if (latest.windowId != id || latest.packageName?.toString() != pkg ||
                            Rect().also(latest::getBoundsInScreen) != area) return null
                        return Pin(id, Rect(area), Rect().also(matches.single()::getBoundsInScreen))
                    }
                }
            }
            return null
        }
        var previous: Pin? = null
        var stableSince = 0L
        while (SystemClock.uptimeMillis() < deadline) {
            val current = sample()
            val now = SystemClock.uptimeMillis()
            if (current == null || current != previous) stableSince = now
            previous = current
            if (current != null && now - stableSince >= 240L) {
                // One physical tap, only after exact live pin and draft re-check.
                // Never retry a possibly dispatched command (especially Notes).
                check(sample() == current && ownsDraft()) { "Send geometry or draft changed before tap" }
                val down = SystemClock.uptimeMillis()
                for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                    val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        current.target.exactCenterX(), current.target.exactCenterY(), 0)
                    try {
                        check(inst.uiAutomation.injectInputEvent(event, true)) { "Send touch was not delivered" }
                    } finally { event.recycle() }
                }
                return
            }
            SystemClock.sleep(120)
        }
        error("No stable unique full-size enabled Send control")
    }
}
