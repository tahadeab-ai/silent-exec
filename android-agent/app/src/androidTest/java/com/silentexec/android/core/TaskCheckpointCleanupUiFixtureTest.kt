package com.silentexec.android.core

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Actual cleanup-only ChatScreen on a disposable offline debug emulator. */
class TaskCheckpointCleanupUiFixtureTest {
    @Test fun failedTerminalClearShowsCleanupOnlyAcrossRecreationAndRetriesDurably() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("taskCleanupUiFixture"))
        assertEquals("com.silentexec.android.debug", context.packageName)
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        assertNull(connectivity.activeNetwork)
        val prefs = context.getSharedPreferences("silentexec_task_state", Context.MODE_PRIVATE)
        val disk = File(context.applicationInfo.dataDir, "shared_prefs/silentexec_task_state.xml")
        val settings = AppSettings(context)
        check(prefs.all.isEmpty()) { "Expected pristine emulator checkpoint storage" }
        assertTrue(settings.activeModelFile.isBlank())
        settings.inferenceSource = InferenceSource.OFFLINE
        settings.executionMode = ExecutionMode.INTERACTIVE
        settings.language = "en"
        // This fixture targets the already-dismissed readiness state. The
        // first-launch permissions hub is a modal; do not grant permissions.
        settings.onboardingReadinessShown = true
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("task_cleanup_ui", value) })
        fun checkpoint(id: String, modelFree: Boolean) = PersistedTaskState(
            "synthetic checkpoint " + id, AgentWorkingMemory("synthetic checkpoint " + id),
            checkpointId = id, modelFree = modelFree
        )
        fun visibleText(text: String): Boolean = inst.uiAutomation.rootInActiveWindow
            ?.takeIf { it.packageName?.toString() == context.packageName }
            ?.findAccessibilityNodeInfosByText(text)
            ?.any { it.isVisibleToUser && (it.text?.toString() == text || it.contentDescription?.toString() == text) } == true
        fun clickExact(text: String): Boolean {
            val root = inst.uiAutomation.rootInActiveWindow ?: return false
            if (root.packageName?.toString() != context.packageName) return false
            for (candidate in root.findAccessibilityNodeInfosByText(text)) {
                if (!candidate.isVisibleToUser || (candidate.text?.toString() != text && candidate.contentDescription?.toString() != text)) continue
                var node: AccessibilityNodeInfo? = candidate
                repeat(6) {
                    val current = node ?: return@repeat
                    if (current.isClickable && current.isEnabled &&
                        current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    node = current.parent
                }
            }
            return false
        }
        fun await(label: String, diagnostics: (() -> String)? = null, condition: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 25_000
            do {
                if (condition()) return
                SystemClock.sleep(100)
            } while (SystemClock.uptimeMillis() < end)
            error("Fixture did not observe " + label + (diagnostics?.invoke()?.let { "; " + it } ?: ""))
        }
        fun resumedActivity(): MainActivity? {
            var current: MainActivity? = null
            inst.runOnMainSync {
                current = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
            }
            return current
        }
        fun recreate(old: MainActivity): MainActivity {
            inst.runOnMainSync { old.recreate() }
            await("replacement activity") { resumedActivity()?.let { it !== old } == true }
            return checkNotNull(resumedActivity())
        }
        fun owner(activity: MainActivity): SilentExecSessionViewModel {
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync { vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java] }
            return vm
        }
        fun cleanupProbe(expected: TaskCleanupRetry): String {
            val current = resumedActivity()
            val targetForeground = inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName
            val enHeading = visibleText("Checkpoint cleanup uncertain")
            val enButton = visibleText("Retry cleanup")
            val arHeading = visibleText("حذف نقطة الاستئناف غير مؤكد")
            val arButton = visibleText("إعادة محاولة الحذف")
            val retained = TaskStateStore.cleanupRetry(context) == expected
            var stateProbe = "resumed=false"
            if (current != null) {
                val vm = owner(current)
                inst.runOnMainSync {
                    val samePreferences = current.getSharedPreferences("silentexec_task_state", Context.MODE_PRIVATE) === prefs
                    val locale = current.resources.configuration.locales[0].language
                    stateProbe = "resumed=true, localeEn=" + (locale == "en") +
                        ", localeAr=" + (locale == "ar") + ", settingsEn=" + (settings.language == "en") +
                        ", stateArabic=" + vm.uiState.isArabic + ", runtimeAdmitted=" + vm.hasRuntimeAdmission() +
                        ", chatTab=" + (vm.uiState.activeTab.name == "CHAT") +
                        ", agentTab=" + (vm.uiState.activeTab.name == "AGENT") +
                        ", agentMode=" + vm.chatState.isAgentMode + ", readinessModal=" + vm.uiState.showPermissionsHub +
                        ", isRunning=" + vm.uiState.isRunning + ", activityPrefsSame=" + samePreferences +
                        ", activityTokenMatches=" + (TaskStateStore.cleanupRetry(current) == expected)
                }
            }
            return "targetForeground=" + targetForeground + ", retainedTokenMatches=" + retained +
                ", enHeading=" + enHeading + ", enButton=" + enButton +
                ", arHeading=" + arHeading + ", arButton=" + arButton + ", " + stateProbe
        }
        fun assertIdle(vm: SilentExecSessionViewModel) {
            inst.runOnMainSync {
                assertFalse(vm.uiState.isRunning)
                assertFalse(vm.uiState.showPermissionsHub)
                assertNull(vm.activeEngine)
                assertNull(vm.activeAgentJob)
                assertNull(vm.activeChatJob)
                assertFalse(vm.chatState.isStreaming)
                assertFalse(vm.chatState.isModelLoading)
                assertFalse(vm.llamaEngine.isLoaded())
                assertFalse(vm.liteRtLmRuntime.isLoaded())
                assertTrue(vm.uiState.traceItems.isEmpty())
            }
        }
        fun failClear(state: PersistedTaskState): TaskCleanupRetry {
            assertTrue(TaskStateStore.save(context, state))
            assertFalse(TaskStateStore.retireFromPreferences(prefs, state) { editor ->
                // Actual app-private transaction mutates the map and storage;
                // inject false acknowledgment, not a physical disk failure.
                assertTrue(editor.commit())
                false
            })
            assertTrue(prefs.all.isEmpty())
            assertNull(TaskStateStore.load(context))
            return checkNotNull(TaskStateStore.cleanupRetry(context))
        }

        var activity: MainActivity? = null
        try {
            val english = checkpoint("fixture-en", true)
            val enHandle = failClear(english)
            val first = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = first
            await("English cleanup banner", { cleanupProbe(enHandle) }) { visibleText("Checkpoint cleanup uncertain") && visibleText("Retry cleanup") }
            assertFalse(visibleText("Resume"))
            assertFalse(visibleText(english.goal))
            val vm = owner(first)
            inst.runOnMainSync { assertFalse(vm.uiState.isArabic) }
            assertEquals(enHandle, TaskStateStore.cleanupRetry(first))
            await("runtime owner admission") { vm.hasRuntimeAdmission() }
            assertIdle(vm)
            val next = recreate(first)
            activity = next
            assertSame(vm, owner(next))
            await("retained English cleanup banner", { cleanupProbe(enHandle) }) { visibleText("Checkpoint cleanup uncertain") && visibleText("Retry cleanup") }
            assertEquals(enHandle, TaskStateStore.cleanupRetry(context))
            assertEquals(enHandle, TaskStateStore.cleanupRetry(next))
            assertFalse(visibleText("Resume"))
            assertFalse(visibleText(english.goal))
            assertIdle(vm)
            mark("english_cleanup_only_survives_activity_recreation")

            assertTrue(clickExact("Retry cleanup"))
            await("English durable retry") { TaskStateStore.cleanupRetry(context) == null && !visibleText("Retry cleanup") }
            assertNull(TaskStateStore.load(context))
            assertEquals(setOf("task_cleanup_ack_v1"), prefs.all.keys)
            val firstMarker = prefs.getString("task_cleanup_ack_v1", null)
            assertFalse(firstMarker.isNullOrBlank())
            val firstXml = disk.readText()
            assertTrue(firstXml.contains(checkNotNull(firstMarker)))
            assertFalse(firstXml.contains("active_task_json"))
            assertFalse(firstXml.contains("active_model_free_task_v1_json"))
            assertIdle(vm)
            mark("english_ui_retry_commits_marker_and_slots_absent")

            val arabic = checkpoint("fixture-ar", false)
            val arHandle = failClear(arabic)
            settings.language = "ar"
            activity = recreate(next)
            await("Arabic cleanup banner", { cleanupProbe(arHandle) }) {
                visibleText("حذف نقطة الاستئناف غير مؤكد") && visibleText("إعادة محاولة الحذف")
            }
            val arActivity = checkNotNull(resumedActivity())
            activity = arActivity
            assertSame(vm, owner(arActivity))
            inst.runOnMainSync { assertTrue(vm.uiState.isArabic) }
            assertEquals(arHandle, TaskStateStore.cleanupRetry(context))
            assertEquals(arHandle, TaskStateStore.cleanupRetry(arActivity))
            assertFalse(visibleText("استئناف"))
            assertFalse(visibleText(arabic.goal))
            assertIdle(vm)
            assertTrue(clickExact("إعادة محاولة الحذف"))
            await("Arabic durable retry") {
                TaskStateStore.cleanupRetry(context) == null && !visibleText("إعادة محاولة الحذف")
            }
            assertNull(TaskStateStore.load(context))
            assertEquals(setOf("task_cleanup_ack_v1"), prefs.all.keys)
            val secondMarker = prefs.getString("task_cleanup_ack_v1", null)
            assertFalse(secondMarker.isNullOrBlank())
            assertNotEquals(firstMarker, secondMarker)
            val secondXml = disk.readText()
            assertTrue(secondXml.contains(checkNotNull(secondMarker)))
            assertFalse(secondXml.contains("active_task_json"))
            assertFalse(secondXml.contains("active_model_free_task_v1_json"))
            assertIdle(vm)
            mark("arabic_ordinary_checkpoint_cleanup_only_durable")

            val newer = checkpoint("fixture-newer", true)
            assertTrue(TaskStateStore.save(context, newer))
            var attempted = false
            assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, arHandle) {
                attempted = true
                it.commit()
            })
            assertFalse(attempted)
            assertEquals(newer, TaskStateStore.load(context))
            val finalActivity = recreate(arActivity)
            activity = finalActivity
            assertSame(vm, owner(finalActivity))
            await("newer normal checkpoint card") { visibleText(newer.goal) && visibleText("استئناف") }
            assertFalse(visibleText("إعادة محاولة الحذف"))
            assertIdle(vm)
            assertEquals(newer, TaskStateStore.load(context))
            assertTrue(TaskStateStore.clearIfCurrent(context, newer))
            assertNull(connectivity.activeNetwork)
            mark("stale_cleanup_handle_preserves_newer_task_no_dispatch")
        } finally {
            TaskStateStore.clear(context)
            activity?.let { current -> inst.runOnMainSync { current.finish() } }
        }
    }
}
