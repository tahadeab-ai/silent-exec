package com.silentexec.android

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Parcel
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.MAX_COMPOSER_CHARS
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicReference

/** Actual UI input, Activity save/recreation and fresh VM contract; no process-kill claim or dispatch. */
class ComposerBoundedModeFixtureTest {
    @Test fun actualComposerRejectsOversizeAndRestoresExplicitRoutingMode() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("composerBoundedModeFixture") == "true")
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        val application = context.applicationContext as Application
        val target = AtomicReference<Activity>()
        val saved = AtomicReference<Bundle>()
        val observer = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivityDestroyed(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
                if (activity === target.get()) saved.set(outState)
            }
        }
        val first = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        var current = first
        lateinit var vm: SilentExecSessionViewModel
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("composer_bounded_mode", value) })
        fun onMain(predicate: () -> Boolean): Boolean {
            var result = false
            inst.runOnMainSync { result = predicate() }
            return result
        }
        fun await(label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            inst.uiAutomation.rootInActiveWindow?.let(queue::add)
            var visited = 0
            while (queue.isNotEmpty() && visited++ < 2000) {
                val node = queue.removeFirst()
                if (node.packageName?.toString() == context.packageName && node.isVisibleToUser && predicate(node)) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return null
        }
        fun quiet(): Boolean = !vm.uiState.isRunning && vm.activeEngine == null &&
            !vm.chatState.isStreaming && vm.chatState.messages.isEmpty()
        fun recreateAndCapture(): Bundle {
            val previous = current
            target.set(previous)
            saved.set(null)
            inst.runOnMainSync { previous.recreate() }
            await("Retained owner did not recreate") {
                onMain {
                    val next = MainActivity.activeInstance
                    if (next != null && next !== previous && previous.isDestroyed &&
                        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(next) &&
                        ViewModelProvider(next)[SilentExecSessionViewModel::class.java] === vm && vm.hasRuntimeAdmission()) {
                        current = next
                        true
                    } else false
                }
            }
            return checkNotNull(saved.get())
        }
        fun checkFresh(bundle: Bundle, draft: String, agent: Boolean, review: Boolean) {
            inst.runOnMainSync {
                assertTrue(bundle.containsKey("silentexec.composer_agent_mode"))
                assertEquals(draft, bundle.getString("silentexec.composer_draft"))
                assertEquals(agent, bundle.getBoolean("silentexec.composer_agent_mode"))
                assertEquals(review, bundle.getBoolean("silentexec.composer_mode_review"))
                val parcel = Parcel.obtain()
                try {
                    parcel.writeBundle(bundle)
                    assertTrue("Actual fixture Bundle unexpectedly large", parcel.dataSize() < 512 * 1024)
                } finally { parcel.recycle() }
                val store = ViewModelStore()
                try {
                    val fresh = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[SilentExecSessionViewModel::class.java]
                    fresh.restoreComposerOnce(bundle.getString("silentexec.composer_draft"),
                        bundle.getBoolean("silentexec.composer_agent_mode"), bundle.getBoolean("silentexec.composer_mode_review"))
                    assertEquals(draft, fresh.chatState.composerText)
                    assertEquals(agent, fresh.chatState.isAgentMode)
                    assertEquals(review, fresh.chatState.requiresComposerModeReview)
                    assertEquals(if (agent) AgentTab.AGENT else AgentTab.CHAT, fresh.uiState.activeTab)
                    assertFalse(fresh.uiState.isRunning)
                    assertFalse(fresh.chatState.isStreaming)
                    assertNull(fresh.activeEngine)
                    fresh.restoreComposerOnce("stale", !agent, !review)
                    assertEquals(draft, fresh.chatState.composerText)
                    assertEquals(agent, fresh.chatState.isAgentMode)
                    assertEquals(review, fresh.chatState.requiresComposerModeReview)
                } finally { store.clear() }
            }
        }

        application.registerActivityLifecycleCallbacks(observer)
        try {
            val draft = "  fixture Agent draft  "
            inst.runOnMainSync {
                vm = ViewModelProvider(first)[SilentExecSessionViewModel::class.java]
                assertTrue(vm.hasRuntimeAdmission())
                vm.uiState.showPermissionsHub = false
                vm.chatState.messages.clear()
                vm.chatState.chooseComposerMode(true)
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.composerText = draft
            }
            await("Actual composer not visible") { find { it.isEditable && it.text?.toString()?.trim() == draft.trim() } != null }
            val field = checkNotNull(find { it.isEditable && it.text?.toString() == draft })
            field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "x".repeat(MAX_COMPOSER_CHARS + 1))
            })
            await("Actual oversized input did not trigger bounded composer") {
                onMain { vm.chatState.composerText == draft && vm.chatState.composerLimitExceeded && quiet() }
            }
            await("Bilingual oversized input notice not visible") {
                find { it.text?.toString() in setOf("النص كبير جدًا. لم تتغير مسودتك؛ استخدم نصًا أقصر.",
                    "Text is too large. Your draft is unchanged; use a shorter text.") } != null
            }
            mark("actual_oversized_input_preserves_draft_and_warning")
            inst.runOnMainSync {
                current.acceptVoiceTranscript("y".repeat(MAX_COMPOSER_CHARS + 1))
                assertEquals(draft, vm.chatState.composerText)
                assertTrue(vm.chatState.composerLimitExceeded)
                assertTrue(quiet())
            }
            val savedAgent = recreateAndCapture()
            checkFresh(savedAgent, draft, true, false)
            assertTrue(onMain { vm.chatState.composerText == draft && vm.chatState.isAgentMode && quiet() })
            mark("actual_agent_bundle_fresh_and_retained_mode_no_execution")

            // Select only the metadata for the Chat-only model; do not load weights.
            val settings = AppSettings(context)
            val originalSource = settings.inferenceSource
            val originalModel = settings.activeModelFile
            val originalUiModel = vm.uiState.activeModelFile
            try {
                inst.runOnMainSync {
                    settings.inferenceSource = InferenceSource.OFFLINE
                    settings.activeModelFile = "ara-reason-qwen3-1.7b-grpo-Q4_K_M.gguf"
                    vm.uiState.activeModelFile = settings.activeModelFile
                }
                val sharedText = "fixture share with chat-only selected"
                val preservedAgentDraft = "$draft\n\n$sharedText"
                inst.runOnMainSync {
                    current.startActivity(Intent(current, MainActivity::class.java)
                        .setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, sharedText))
                }
                await("Share into restored Agent draft changed routing or was lost") {
                    onMain { vm.chatState.isAgentMode && vm.chatState.composerText == preservedAgentDraft && quiet() }
                }
                mark("actual_chat_only_share_preserves_agent_draft_mode")
                await("Agent Send control unavailable") {
                    find { it.isEnabled && it.contentDescription?.toString() in setOf("Send", "إرسال") } != null
                }
                val blockedSend = checkNotNull(find { it.isEnabled && it.contentDescription?.toString() in setOf("Send", "إرسال") })
                assertTrue(blockedSend.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                inst.waitForIdleSync()
                assertTrue(onMain { vm.chatState.isAgentMode && vm.chatState.composerText == preservedAgentDraft &&
                    !vm.llamaEngine.isLoaded() && !vm.liteRtLmRuntime.isLoaded() && quiet() })
                mark("actual_chat_only_block_retains_agent_draft_and_mode")
            } finally {
                inst.runOnMainSync {
                    settings.inferenceSource = originalSource
                    settings.activeModelFile = originalModel
                    vm.uiState.activeModelFile = originalUiModel
                }
            }

            val chatDraft = "fixture Chat draft"
            inst.runOnMainSync {
                vm.chatState.chooseComposerMode(false)
                vm.uiState.activeTab = AgentTab.CHAT
                vm.chatState.composerText = chatDraft
                assertFalse(vm.chatState.composerLimitExceeded)
            }
            checkFresh(recreateAndCapture(), chatDraft, false, false)
            assertTrue(onMain { !vm.chatState.isAgentMode && quiet() })
            mark("actual_chat_bundle_fresh_and_retained_mode_no_execution")

            inst.runOnMainSync {
                val legacyStore = ViewModelStore()
                try {
                    val legacy = ViewModelProvider(legacyStore, ViewModelProvider.NewInstanceFactory())[SilentExecSessionViewModel::class.java]
                    legacy.restoreComposerOnce("legacy unknown mode")
                    assertTrue(legacy.chatState.requiresComposerModeReview)
                    assertEquals("legacy unknown mode", legacy.chatState.composerText)
                    assertFalse(legacy.uiState.isRunning)
                } finally { legacyStore.clear() }
                val oversizedStore = ViewModelStore()
                try {
                    val oversized = ViewModelProvider(oversizedStore, ViewModelProvider.NewInstanceFactory())[SilentExecSessionViewModel::class.java]
                    oversized.restoreComposerOnce("z".repeat(MAX_COMPOSER_CHARS + 1))
                    assertEquals("", oversized.chatState.composerText)
                    assertTrue(oversized.chatState.composerRestoreRejected)
                    assertTrue(oversized.chatState.requiresComposerModeReview)
                } finally { oversizedStore.clear() }
                // Reproduce that fresh-VM review state in the live fixture UI.
                vm.chatState.requireComposerModeReview()
            }
            checkFresh(recreateAndCapture(), chatDraft, false, true)
            await("Restored mode-review choices not visible") {
                find { it.contentDescription?.toString() in setOf("Choose Chat for restored draft", "اختيار المحادثة للمسودة المستعادة") } != null
            }
            val send = find { it.contentDescription?.toString() in setOf("Send", "إرسال") }
            assertNotNull(send)
            assertFalse(checkNotNull(send).isEnabled)
            val choice = checkNotNull(find { it.contentDescription?.toString() in setOf("Choose Chat for restored draft", "اختيار المحادثة للمسودة المستعادة") })
            assertTrue(choice.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await("Explicit user mode choice did not clear review") {
                onMain { !vm.chatState.requiresComposerModeReview && !vm.chatState.isAgentMode &&
                    vm.chatState.composerText == chatDraft && quiet() }
            }
            mark("legacy_review_saved_send_disabled_explicit_choice_no_execution")
        } finally {
            application.unregisterActivityLifecycleCallbacks(observer)
            inst.runOnMainSync { current.finish() }
        }
    }
}
