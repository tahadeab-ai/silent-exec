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
    @Test fun failedSaveShowsCleanupOnlyAcrossRecreationAndRejectsStaleHandle() {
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
        // Compose may merge several text/description properties into one
        // accessibility node; walk the actual active debug window instead of
        // requiring query results with an exact standalone Text property.
        fun activeNodes(): List<AccessibilityNodeInfo> {
            val root = inst.uiAutomation.rootInActiveWindow ?: return emptyList()
            if (root.packageName?.toString() != context.packageName) return emptyList()
            val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
            val found = mutableListOf<AccessibilityNodeInfo>()
            pending.add(root)
            while (!pending.isEmpty() && found.size < 512) {
                val node = pending.removeFirst()
                found += node
                for (index in 0 until node.childCount.coerceAtMost(64)) {
                    runCatching { node.getChild(index) }.getOrNull()?.let { pending.addLast(it) }
                }
            }
            return found
        }
        fun labels(node: AccessibilityNodeInfo): List<String> =
            listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
        fun visibleText(text: String): Boolean = activeNodes().any { node ->
            node.isVisibleToUser && labels(node).any { it.contains(text) }
        }
        fun exactActionLabel(node: AccessibilityNodeInfo, text: String): Boolean =
            labels(node).any { value ->
                value.trim() == text || value.split('\n', ',').any { it.trim() == text }
            }
        fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            var candidate: AccessibilityNodeInfo? = node
            repeat(6) {
                val current = candidate ?: return null
                if (current.isVisibleToUser && current.isClickable && current.isEnabled) return current
                candidate = runCatching { current.parent }.getOrNull()
            }
            return null
        }
        fun visibleActionLabel(text: String): Boolean = activeNodes().any { node ->
            node.isVisibleToUser && exactActionLabel(node, text) && clickableAncestor(node) != null
        }
        fun clickExact(text: String): Boolean {
            for (candidate in activeNodes()) {
                if (!candidate.isVisibleToUser || !exactActionLabel(candidate, text)) continue
                val action = clickableAncestor(candidate) ?: continue
                if (action.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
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
            val enButton = visibleActionLabel("Retry cleanup")
            val arHeading = visibleText("حذف نقطة الاستئناف غير مؤكد")
            val arButton = visibleActionLabel("إعادة محاولة الحذف")
            val retained = TaskStateStore.cleanupRetry(context) == expected
            val nodes = activeNodes()
            fun rawContains(text: String) = nodes.any { node -> labels(node).any { it.contains(text) } }
            var stateProbe = "resumed=false"
            if (current != null) {
                val vm = owner(current)
                inst.runOnMainSync {
                    val samePreferences = current.getSharedPreferences("silentexec_task_state", Context.MODE_PRIVATE) === prefs
                    val locale = current.resources.configuration.locales[0].language
                    // Read-only probe of this Activity's Compose state (debug
                    // fixture only); report booleans, never token ID or raw data.
                    val delegate = runCatching {
                        val field = MainActivity::class.java.getDeclaredField("checkpointCleanupRetry\$delegate")
                        field.isAccessible = true
                        field.get(current) as? androidx.compose.runtime.State<*>
                    }.getOrNull()
                    stateProbe = "resumed=true, localeEn=" + (locale == "en") +
                        ", localeAr=" + (locale == "ar") + ", settingsEn=" + (settings.language == "en") +
                        ", stateArabic=" + vm.uiState.isArabic + ", runtimeAdmitted=" + vm.hasRuntimeAdmission() +
                        ", chatTab=" + (vm.uiState.activeTab.name == "CHAT") +
                        ", agentTab=" + (vm.uiState.activeTab.name == "AGENT") +
                        ", agentMode=" + vm.chatState.isAgentMode + ", readinessModal=" + vm.uiState.showPermissionsHub +
                        ", isRunning=" + vm.uiState.isRunning + ", activityPrefsSame=" + samePreferences +
                        ", activityTokenMatches=" + (TaskStateStore.cleanupRetry(current) == expected) +
                        ", activityComposeStateReadable=" + (delegate != null) +
                        ", activityComposeTokenMatches=" + (delegate?.value == expected)
                }
            }
            return "targetForeground=" + targetForeground + ", retainedTokenMatches=" + retained +
                ", enHeading=" + enHeading + ", enButton=" + enButton +
                ", arHeading=" + arHeading + ", arButton=" + arButton +
                ", rawEnHeading=" + rawContains("Checkpoint cleanup uncertain") +
                ", rawEnRetry=" + rawContains("Retry cleanup") +
                ", rawArHeading=" + rawContains("حذف نقطة الاستئناف غير مؤكد") +
                ", rawArRetry=" + rawContains("إعادة محاولة الحذف") +
                ", chatHistoryVisible=" + (visibleText("Chat History") || visibleText("سجل المحادثات")) +
                ", chatNavVisible=" + (visibleText("Chat") || visibleText("محادثة")) +
                ", treeNonempty=" + nodes.isNotEmpty() + ", " + stateProbe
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
            val english = checkpoint("fixture-en-rejected-ordinary", false)
            assertFalse(TaskStateStore.saveToPreferences(prefs, english) { editor ->
                assertTrue(editor.commit())
                false
            })
            assertTrue(prefs.all.containsKey("active_task_json"))
            assertNull(TaskStateStore.load(context))
            val enHandle = checkNotNull(TaskStateStore.cleanupRetry(context))
            val first = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = first
            await("English cleanup banner", { cleanupProbe(enHandle) }) { visibleText("Checkpoint cleanup uncertain") && visibleActionLabel("Retry cleanup") }
            assertFalse(visibleActionLabel("Resume"))
            assertFalse(visibleText(english.goal))
            val vm = owner(first)
            inst.runOnMainSync { assertFalse(vm.uiState.isArabic) }
            assertEquals(enHandle, TaskStateStore.cleanupRetry(first))
            await("runtime owner admission") { vm.hasRuntimeAdmission() }
            assertIdle(vm)
            val next = recreate(first)
            activity = next
            assertSame(vm, owner(next))
            await("retained English cleanup banner", { cleanupProbe(enHandle) }) { visibleText("Checkpoint cleanup uncertain") && visibleActionLabel("Retry cleanup") }
            assertEquals(enHandle, TaskStateStore.cleanupRetry(context))
            assertEquals(enHandle, TaskStateStore.cleanupRetry(next))
            assertFalse(visibleActionLabel("Resume"))
            assertFalse(visibleText(english.goal))
            assertIdle(vm)
            mark("english_failed_ordinary_save_cleanup_only_survives_recreation")

            assertTrue(clickExact("Retry cleanup"))
            await("English durable retry") { TaskStateStore.cleanupRetry(context) == null && !visibleActionLabel("Retry cleanup") }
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

            val terminalHandle = failClear(checkpoint("fixture-ar-terminal", true))
            val arabic = checkpoint("fixture-ar-rejected-replacement", false)
            assertFalse(TaskStateStore.saveToPreferences(prefs, arabic) { editor ->
                assertTrue(editor.commit())
                false
            })
            val arHandle = checkNotNull(TaskStateStore.cleanupRetry(context))
            assertNotEquals(terminalHandle, arHandle)
            val rejectedSnapshot = prefs.all
            assertEquals(TaskCleanupResult.CHANGED, TaskStateStore.retryCleanupFromPreferences(prefs, terminalHandle))
            assertEquals(rejectedSnapshot, prefs.all)
            assertNull(TaskStateStore.load(context))
            settings.language = "ar"
            activity = recreate(next)
            await("Arabic cleanup banner", { cleanupProbe(arHandle) }) {
                visibleText("حذف نقطة الاستئناف غير مؤكد") && visibleActionLabel("إعادة محاولة الحذف")
            }
            val arActivity = checkNotNull(resumedActivity())
            activity = arActivity
            assertSame(vm, owner(arActivity))
            inst.runOnMainSync { assertTrue(vm.uiState.isArabic) }
            assertEquals(arHandle, TaskStateStore.cleanupRetry(context))
            assertEquals(arHandle, TaskStateStore.cleanupRetry(arActivity))
            assertFalse(visibleActionLabel("استئناف"))
            assertFalse(visibleText(arabic.goal))
            assertIdle(vm)
            assertTrue(clickExact("إعادة محاولة الحذف"))
            await("Arabic durable retry") {
                TaskStateStore.cleanupRetry(context) == null && !visibleActionLabel("إعادة محاولة الحذف")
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
            mark("arabic_failed_replacement_rotates_handle_and_cleans_durably")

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
            await("newer normal checkpoint card") { visibleText(newer.goal) && visibleActionLabel("استئناف") }
            assertFalse(visibleActionLabel("إعادة محاولة الحذف"))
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
