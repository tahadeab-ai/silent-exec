package com.silentexec.android

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.ui.IncomingDraft
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.MAX_INCOMING_DRAFT_CHARS
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

/** Synthetic launch payloads only; no model load or execution is requested. */
class IncomingDraftLifecycleFixtureTest {
    @Test
    fun realRelaunchAndSavedStatePreserveSingleEditableComposer() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("incomingDraftLifecycleFixture"))
        val context = inst.targetContext
        val application = context.applicationContext as Application
        val initial = "fixture initial shared A"
        val edited = "fixture edited composer B"
        val saved = AtomicReference<Bundle>()
        val first = inst.startActivitySync(
            Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_TEXT, initial)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ) as MainActivity
        val observer = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivityDestroyed(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
                // Keep the real Bundle reference: MainActivity writes its keys
                // after super returns. Read only once recreation has completed.
                if (activity === first) saved.set(outState)
            }
        }
        fun evidence(stage: String) {
            inst.sendStatus(0, Bundle().apply { putString("incoming_draft_lifecycle", stage) })
        }
        fun onMain(predicate: () -> Boolean): Boolean {
            var value = false
            inst.runOnMainSync { value = predicate() }
            return value
        }
        fun await(label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (onMain(predicate)) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun resumed(activity: MainActivity): Boolean =
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(activity)
        lateinit var vm: SilentExecSessionViewModel
        var replacement: MainActivity? = null
        val store = ViewModelStore()
        application.registerActivityLifecycleCallbacks(observer)
        try {
            inst.runOnMainSync {
                vm = ViewModelProvider(first)[SilentExecSessionViewModel::class.java]
                val info = context.packageManager.getActivityInfo(first.componentName, 0)
                assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, info.launchMode)
                assertEquals(ActivityInfo.DOCUMENT_LAUNCH_NEVER, info.documentLaunchMode)
                assertTrue(vm.hasRuntimeAdmission())
                assertEquals(initial, vm.chatState.composerText)
                assertTrue(vm.pendingIncomingDraft.initialHandled)
            }
            val originalTask = first.taskId
            // A real startActivity without launch flags would previously
            // instantiate another MainActivity and wait behind the live VM.
            inst.runOnMainSync {
                first.startActivity(Intent(first, MainActivity::class.java)
                    .setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "fixture same task share"))
            }
            await("Same-task launch did not reuse the admitted owner") {
                MainActivity.activeInstance === first && resumed(first) &&
                    vm.chatState.composerText == "$initial\n\nfixture same task share" &&
                    first.taskId == originalTask && vm.hasRuntimeAdmission()
            }
            evidence("same_task_real_intent_reuses_owner")

            // Request a new document/task from a backgrounded Activity; the
            // single-task/document-never contract must return to the owner.
            android.os.ParcelFileDescriptor.AutoCloseInputStream(
                inst.uiAutomation.executeShellCommand("input keyevent 3")
            ).use { it.readBytes() }
            await("MainActivity did not background") { !resumed(first) }
            context.startActivity(Intent(context, MainActivity::class.java)
                .setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "fixture document share")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK))
            await("Document/task launch lost the live owner or payload") {
                MainActivity.activeInstance === first && resumed(first) &&
                    vm.chatState.composerText == "$initial\n\nfixture same task share\n\nfixture document share" &&
                    first.taskId == originalTask && vm.hasRuntimeAdmission()
            }
            evidence("document_real_intent_reuses_owner")

            inst.runOnMainSync {
                vm.chatState.composerText = edited
                first.recreate()
            }
            await("Activity recreation did not preserve edited composer") {
                val active = MainActivity.activeInstance
                if (active != null && active !== first && resumed(active) && first.isDestroyed &&
                    ViewModelProvider(active)[SilentExecSessionViewModel::class.java] === vm &&
                    vm.chatState.composerText == edited && vm.hasRuntimeAdmission()) {
                    replacement = active
                    true
                } else false
            }
            evidence("real_recreation_preserves_edited_composer")

            // The OS-produced save-state is also fed to a fresh VM. This
            // isolates the process-restoration contract without claiming a
            // real process kill or writing a second copy of pending payloads.
            inst.runOnMainSync {
                val state = checkNotNull(saved.get())
                assertTrue(state.getBoolean("silentexec.initial_draft_handled"))
                assertEquals(edited, state.getString("silentexec.composer_draft"))
                val fresh = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[SilentExecSessionViewModel::class.java]
                assertTrue(state.containsKey("silentexec.composer_agent_mode"))
                fresh.restoreComposerOnce(state.getString("silentexec.composer_draft"),
                    state.getBoolean("silentexec.composer_agent_mode"), state.getBoolean("silentexec.composer_mode_review"))
                fresh.pendingIncomingDraft.offerInitial(state.getBoolean("silentexec.initial_draft_handled")) {
                    error("The original launch payload must not be replayed")
                }
                assertEquals(edited, fresh.chatState.composerText)
                assertEquals(state.getBoolean("silentexec.composer_agent_mode"), fresh.chatState.isAgentMode)
                assertFalse(fresh.chatState.requiresComposerModeReview)
                assertNull(fresh.pendingIncomingDraft.take())
                fresh.restoreComposerOnce("stale")
                assertEquals(edited, fresh.chatState.composerText)
                fresh.pendingIncomingDraft.offer(IncomingDraft("fixture fresh share", command = false))
                assertEquals("fixture fresh share", fresh.pendingIncomingDraft.take()?.text)
                store.clear()
            }
            evidence("actual_saved_bundle_fresh_vm_rejects_replay")

            val next = checkNotNull(replacement)
            inst.runOnMainSync {
                next.startActivity(Intent(next, MainActivity::class.java)
                    .setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "fixture fresh post-restore share"))
            }
            await("Fresh share after recreation was not delivered") {
                MainActivity.activeInstance === next && resumed(next) &&
                    vm.chatState.composerText == "$edited\n\nfixture fresh post-restore share" &&
                    vm.hasRuntimeAdmission() && !vm.uiState.isRunning &&
                    vm.activeEngine == null && !vm.chatState.isStreaming
            }
            // Exercise the actual Activity callback with a too-large share.
            // It must neither replace nor silently truncate the existing draft.
            inst.runOnMainSync {
                val beforeLargeShare = vm.chatState.composerText
                val beforeMode = vm.chatState.isAgentMode
                val deliver = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                    .apply { isAccessible = true }
                deliver.invoke(next, Intent(Intent.ACTION_SEND)
                    .putExtra(Intent.EXTRA_TEXT, "x".repeat(MAX_INCOMING_DRAFT_CHARS + 1)))
                assertEquals(beforeLargeShare, vm.chatState.composerText)
                assertEquals(beforeMode, vm.chatState.isAgentMode)
                assertFalse(vm.uiState.isRunning)
                assertNull(vm.activeEngine)
            }
            evidence("fresh_real_delivery_after_recreation_no_execution")
        } finally {
            application.unregisterActivityLifecycleCallbacks(observer)
            inst.runOnMainSync {
                store.clear()
                (replacement ?: MainActivity.activeInstance ?: first).finish()
            }
        }
    }
}
