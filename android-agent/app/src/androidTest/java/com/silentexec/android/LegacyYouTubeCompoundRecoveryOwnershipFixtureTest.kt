package com.silentexec.android

import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.EmptyTaskSaveResult
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Real recovery card and exact-owner dismissal on a disposable, offline emulator. */
class LegacyYouTubeCompoundRecoveryOwnershipFixtureTest {
    @Test fun olderCompoundOnlyOffersReviewAndExactCheckpointDismissal() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("legacyYouTubeRecoveryFixture"))
        val locale = checkNotNull(args.getString("fixtureLocale"))
        assertTrue(locale in listOf("en", "ar"))
        val arabic = locale == "ar"
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun assertOffline() {
            assertEquals("1", shell("settings get global airplane_mode_on"))
            assertEquals("0", shell("settings get global mobile_data"))
            assertTrue(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            assertTrue(Regex("(?im)^\\s*Active default network:\\s*(?:none|null)\\s*$").containsMatchIn(shell("dumpsys connectivity")))
            assertTrue(shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
            assertNull(SilentExecAccessibilityService.get())
        }
        assertOffline()
        val settings = AppSettings(context)
        val oldSource = settings.inferenceSource
        val oldModel = settings.activeModelFile
        fun saved(query: String): PersistedTaskState {
            val goal = if (arabic) "افتح يوتيوب وابحث عن $query ثم افتح أول فيديو"
                else "open YouTube and search for $query and open the first video"
            return PersistedTaskState(
                goal = goal,
                workingMemory = AgentWorkingMemory(goal),
                stepHistory = listOf("Prior synthetic model action"),
                checkpointId = UUID.randomUUID().toString(),
                modelFree = false
            )
        }
        val first = saved(if (arabic) "الذكاء" else "llms")
        val replacement = saved(if (arabic) "البرمجة" else "nlp")
        val dismissLabel = if (arabic) "حذف النقطة" else "Dismiss checkpoint"
        val noticeLabel = if (arabic) "لا يمكن استئناف مهمة يوتيوب القديمة بأمان"
            else "This older YouTube task cannot be resumed safely"
        fun visibleNodes(): List<AccessibilityNodeInfo> {
            val root = automation.rootInActiveWindow ?: return emptyList()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val result = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (node.isVisibleToUser && node.packageName?.toString() == context.packageName) result.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return result
        }
        fun await(label: String, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun contains(node: AccessibilityNodeInfo, value: String) =
            node.text?.toString()?.contains(value) == true || node.contentDescription?.toString()?.contains(value) == true
        fun card(goal: String): Rect {
            var result: Rect? = null
            await("Review-only checkpoint card not visible") {
                val nodes = visibleNodes()
                if (nodes.none { contains(it, goal) } || nodes.none { contains(it, noticeLabel) }) return@await false
                assertTrue(nodes.none {
                    it.text?.toString() in setOf("Resume", "استئناف") ||
                        it.contentDescription?.toString() in setOf("Resume", "استئناف")
                })
                val label = nodes.firstOrNull {
                    it.text?.toString() == dismissLabel || it.contentDescription?.toString() == dismissLabel
                } ?: return@await false
                val action = generateSequence(label) { it.parent }.firstOrNull {
                    it.isVisibleToUser && it.isClickable && it.isEnabled && it.packageName?.toString() == context.packageName
                } ?: return@await false
                val bounds = Rect().also(action::getBoundsInScreen)
                if (bounds.isEmpty) return@await false
                val minimum = 48 * context.resources.displayMetrics.density
                assertTrue(bounds.width() >= minimum - 1 && bounds.height() >= minimum - 1)
                result = bounds
                true
            }
            return checkNotNull(result)
        }
        fun tap(bounds: Rect) {
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX(), bounds.exactCenterY(), 0)
                try { assertTrue(automation.injectInputEvent(event, false)) } finally { event.recycle() }
            }
        }
        fun mark(stage: String) {
            inst.sendStatus(2, Bundle().apply { putString("legacy_youtube_recovery", "$locale:$stage") })
        }
        try {
            assertEquals(EmptyTaskSaveResult.SAVED, TaskStateStore.saveIfEmpty(context, first))
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = "missing-legacy-checkpoint-${UUID.randomUUID()}.gguf"
            withFixtureLocale(inst, locale) {
                val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
                try {
                    awaitUiFixtureOwner(inst, activity)
                    lateinit var vm: SilentExecSessionViewModel
                    inst.runOnMainSync {
                        vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                        vm.uiState.showPermissionsHub = false
                        vm.uiState.activeTab = AgentTab.CHAT
                        vm.chatState.isAgentMode = false
                        assertEquals(arabic, vm.uiState.isArabic)
                        assertEquals(first, vm.uiState.resumableTask)
                        assertFalse(vm.uiState.isRunning)
                        assertFalse(vm.agentModelWork.hasOutstandingWork())
                    }
                    val staleDismiss = card(first.goal)
                    assertEquals(first, TaskStateStore.load(context))
                    mark("localized_review_only")
                    // Simulate a newer fixture-owned checkpoint before the user taps the old card.
                    assertTrue(TaskStateStore.save(context, replacement))
                    tap(staleDismiss)
                    val currentDismiss = card(replacement.goal)
                    assertEquals(replacement, TaskStateStore.load(context))
                    mark("stale_dismiss_preserves_newer")
                    tap(currentDismiss)
                    await("Explicit dismissal did not remove exact current fixture checkpoint") {
                        var cleared = false
                        inst.runOnMainSync { cleared = vm.uiState.resumableTask == null }
                        cleared && TaskStateStore.load(context) == null
                    }
                    inst.runOnMainSync {
                        assertFalse(vm.uiState.isRunning)
                        assertFalse(vm.agentModelWork.hasOutstandingWork())
                        assertFalse(vm.llamaEngine.isLoaded())
                        assertFalse(vm.liteRtLmRuntime.isLoaded())
                    }
                    assertOffline()
                    mark("exact_dismiss_no_replay")
                } finally {
                    inst.runOnMainSync { activity.finish() }
                }
            }
        } finally {
            // Only remove fixture-owned checkpoint, never an unknown replacement.
            TaskStateStore.clearIfCurrent(context, first)
            TaskStateStore.clearIfCurrent(context, replacement)
            settings.inferenceSource = oldSource
            settings.activeModelFile = oldModel
        }
    }
}
