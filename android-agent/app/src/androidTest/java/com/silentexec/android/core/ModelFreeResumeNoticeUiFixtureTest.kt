package com.silentexec.android.core

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

/** Actual ChatScreen notice with a durable synthetic checkpoint. No Resume click or dispatch. */
class ModelFreeResumeNoticeUiFixtureTest {
    @Test fun restoredCheckpointNoticeMatchesModeAndLocaleWithoutDispatch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        assertEquals("com.silentexec.android.debug", ctx.packageName)
        assertEquals("true", args.getString("modelFreeResumeNoticeFixture"))
        val language = checkNotNull(args.getString("fixtureLanguage")).also { check(it in listOf("en", "ar")) }
        val mode = checkNotNull(args.getString("fixtureCheckpointMode")).also { check(it in listOf("ordinary", "model-free")) }
        val ar = language == "ar"
        val modelFree = mode == "model-free"
        val connectivity = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val offlineDeadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < offlineDeadline) SystemClock.sleep(100)
        assertNull(connectivity.activeNetwork)
        val prefs = ctx.getSharedPreferences("silentexec_task_state", Context.MODE_PRIVATE)
        check(prefs.all.isEmpty()) { "Expected pristine app-owned checkpoint storage" }
        val settings = AppSettings(ctx)
        assertTrue(settings.activeModelFile.isBlank())
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.executionMode = ExecutionMode.INTERACTIVE
        settings.language = language
        settings.onboardingReadinessShown = true
        inst.runOnMainSync { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(language)) }
        val goal = if (ar) "افتح الإعدادات" else "open settings"
        checkNotNull(FastIntentRouter.select(goal, enabled = true, resumed = false))
        val checkpoint = PersistedTaskState(goal, AgentWorkingMemory(goal),
            checkpointId = "synthetic-notice-$language-$mode", modelFree = modelFree)
        assertTrue(TaskStateStore.save(ctx, checkpoint))
        assertEquals(checkpoint, TaskStateStore.load(ctx))
        assertNull(TaskStateStore.cleanupRetry(ctx))
        val before = prefs.all

        fun activeNodes(): List<AccessibilityNodeInfo> {
            val root = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
            if (root.packageName?.toString() != ctx.packageName) return emptyList()
            val pending = ArrayDeque<AccessibilityNodeInfo>()
            val result = mutableListOf<AccessibilityNodeInfo>()
            pending.add(root)
            while (pending.isNotEmpty() && result.size < 512) {
                val node = pending.removeFirst()
                result += node
                for (i in 0 until node.childCount.coerceAtMost(64)) {
                    runCatching { node.getChild(i) }.getOrNull()?.let(pending::addLast)
                }
            }
            return result
        }
        fun labels(node: AccessibilityNodeInfo): List<String> =
            listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
        fun clickable(node: AccessibilityNodeInfo): Boolean {
            var candidate: AccessibilityNodeInfo? = node
            repeat(6) {
                val current = candidate ?: return false
                if (current.isVisibleToUser && current.isClickable && current.isEnabled) return true
                candidate = runCatching { current.parent }.getOrNull()
            }
            return false
        }
        fun visible(nodes: List<AccessibilityNodeInfo>, text: String): Boolean =
            nodes.any { n -> n.isVisibleToUser && labels(n).any { it.contains(text) } }
        fun visibleAction(nodes: List<AccessibilityNodeInfo>, text: String): Boolean =
            nodes.any { n -> n.isVisibleToUser && clickable(n) && labels(n).any { label ->
                label.trim() == text || label.split('\n', ',').any { it.trim() == text }
            } }

        val heading = if (ar) "استئناف المهمة المتوقفة" else "Resume interrupted task"
        val resume = if (ar) "استئناف" else "Resume"
        val dismiss = if (ar) "تجاهل المهمة المتوقفة" else "Dismiss interrupted task"
        val englishNotice = "Previous actions may already have taken effect. Review the current state before resuming."
        val arabicNotice = "قد تكون الإجراءات السابقة نُفّذت بالفعل. راجع الحالة الفعلية قبل الاستئناف."
        val expectedNotice = if (ar) arabicNotice else englishNotice
        val otherNotice = if (ar) englishNotice else arabicNotice
        var activity: MainActivity? = null
        try {
            val current = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = current
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync { vm = ViewModelProvider(current)[SilentExecSessionViewModel::class.java] }
            val ownerDeadline = SystemClock.uptimeMillis() + 20_000
            while (!vm.hasRuntimeAdmission() && SystemClock.uptimeMillis() < ownerDeadline) SystemClock.sleep(100)
            assertTrue(vm.hasRuntimeAdmission())
            fun cardReady(nodes: List<AccessibilityNodeInfo>): Boolean =
                visible(nodes, heading) && visible(nodes, goal) && visibleAction(nodes, resume) &&
                    visibleAction(nodes, dismiss)
            val deadline = SystemClock.uptimeMillis() + 25_000
            while (SystemClock.uptimeMillis() < deadline) {
                val nodes = activeNodes()
                if (cardReady(nodes) && (!modelFree || visible(nodes, expectedNotice))) break
                SystemClock.sleep(100)
            }
            inst.waitForIdleSync()
            SystemClock.sleep(500)
            val nodes = activeNodes()
            assertTrue("Actual resumed task card and both controls must be visible", cardReady(nodes))
            assertEquals("Expected notice only for model-free checkpoint", modelFree, visible(nodes, expectedNotice))
            assertFalse("Wrong locale notice must not appear", visible(nodes, otherNotice))
            assertFalse(visibleAction(nodes, "Retry cleanup"))
            assertFalse(visibleAction(nodes, "إعادة محاولة الحذف"))
            inst.runOnMainSync {
                assertEquals(ar, vm.uiState.isArabic)
                assertEquals(language, current.resources.configuration.locales[0].language)
                assertEquals(if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR,
                    current.resources.configuration.layoutDirection)
                assertEquals(checkpoint, vm.uiState.resumableTask)
                assertFalse(vm.uiState.isRunning)
                assertFalse(vm.uiState.showPermissionsHub)
                assertTrue(vm.uiState.traceItems.isEmpty())
                assertNull(vm.activeEngine)
                assertNull(vm.activeAgentJob)
                assertNull(vm.activeChatJob)
                assertFalse(vm.chatState.isStreaming)
                assertFalse(vm.chatState.isModelLoading)
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
            }
            assertEquals(before, prefs.all)
            assertEquals(checkpoint, TaskStateStore.load(ctx))
            assertNull(TaskStateStore.cleanupRetry(ctx))
            assertNull(connectivity.activeNetwork)
            inst.sendStatus(2, Bundle().apply {
                putString("resume_notice_ui", "$language-$mode-notice-controls-verified-no-dispatch")
            })
        } finally {
            activity?.let { inst.runOnMainSync { it.finish() } }
            // Only synthetic state created by this fixture is retired.
            assertTrue(TaskStateStore.clearIfCurrent(ctx, checkpoint))
        }
    }
}
