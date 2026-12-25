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
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.ui.IncomingDraft
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.MAX_INCOMING_DRAFT_CHARS
import com.silentexec.android.ui.SilentExecSessionViewModel
import kotlinx.coroutines.Job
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
        // On this disposable fixture, acknowledge the unrelated first-launch
        // readiness sheet so it cannot obscure the consent dialog on recreation.
        // This writes only the existing preference, grants no permission.
        AppSettings(context).onboardingReadinessShown = true
        assertTrue(AppSettings(context).onboardingReadinessShown)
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
        fun clickReview(accept: Boolean) {
            val en = if (accept) "Add to draft" else "Ignore"
            val ar = if (accept) "إضافة إلى المسودة" else "تجاهل"
            val expectedId = if (accept) "android:id/button1" else "android:id/button2"
            val deadline = SystemClock.uptimeMillis() + 15_000
            var appWindow = false
            var titleVisible = false
            var actionCount = 0
            var rawTitle = false
            var rawButton = false
            var visibleButton = false
            var nodeCount = 0
            while (SystemClock.uptimeMillis() < deadline) {
                val root = inst.uiAutomation.rootInActiveWindow
                appWindow = root?.packageName?.toString() == context.packageName
                titleVisible = false
                actionCount = 0
                rawTitle = false
                rawButton = false
                visibleButton = false
                nodeCount = 0
                if (root != null && appWindow) {
                    val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
                    val nodes = mutableListOf<AccessibilityNodeInfo>()
                    queue.add(root)
                    while (queue.isNotEmpty() && nodes.size < 512) {
                        val node = queue.removeFirst()
                        nodes += node
                        for (index in 0 until node.childCount.coerceAtMost(64)) {
                            runCatching { node.getChild(index) }.getOrNull()?.let { queue.addLast(it) }
                        }
                    }
                    fun labels(node: AccessibilityNodeInfo) =
                        listOfNotNull(node.text?.toString()?.trim(), node.contentDescription?.toString()?.trim())
                    nodeCount = nodes.size
                    fun titleMatch(node: AccessibilityNodeInfo) =
                        node.packageName?.toString() == context.packageName &&
                            labels(node).any { it.equals("Shared text from another app", ignoreCase = true) ||
                                it == "نص مشترك من تطبيق آخر" }
                    fun buttonLabel(node: AccessibilityNodeInfo) =
                        node.packageName?.toString() == context.packageName &&
                            labels(node).any { it.equals(en, ignoreCase = true) || it == ar }
                    rawTitle = nodes.any(::titleMatch)
                    titleVisible = nodes.any { it.isVisibleToUser && titleMatch(it) }
                    rawButton = nodes.any(::buttonLabel)
                    visibleButton = nodes.any { it.isVisibleToUser && buttonLabel(it) }
                    if (titleVisible) {
                        val actions = nodes.filter { node ->
                            node.packageName?.toString() == context.packageName &&
                                node.isVisibleToUser && node.isEnabled && node.isClickable && !node.isEditable &&
                                (node.className?.toString() == "android.widget.Button" ||
                                    node.viewIdResourceName == expectedId) &&
                                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } &&
                                labels(node).any { it.equals(en, ignoreCase = true) || it == ar }
                        }
                        actionCount = actions.size
                        if (actionCount == 1) {
                            assertTrue("Shared review button rejected ACTION_CLICK",
                                actions.single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                            return
                        }
                    }
                }
                SystemClock.sleep(100)
            }
            // Read-only redacted probe of the retained owner and actual native
            // dialog. Distinguish a lost pending value, an undisplayed dialog
            // and an unrelated top window without printing draft/UI text.
            var lifecycleProbe = "resumed=false"
            inst.runOnMainSync {
                val current = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
                if (current != null) {
                    val owner = ViewModelProvider(current)[SilentExecSessionViewModel::class.java]
                    val dialog = runCatching {
                        MainActivity::class.java.getDeclaredField("incomingReviewDialog").apply { isAccessible = true }
                            .get(current) as? androidx.appcompat.app.AlertDialog
                    }.getOrNull()
                    val foreground = runCatching {
                        MainActivity::class.java.getDeclaredField("incomingReviewForeground").apply { isAccessible = true }
                            .getBoolean(current)
                    }.getOrNull()
                    val cloudDialog = runCatching {
                        MainActivity::class.java.getDeclaredField("cloudAttachmentConfirmation").apply { isAccessible = true }
                            .get(current) as? androidx.appcompat.app.AlertDialog
                    }.getOrNull()
                    val decor = dialog?.window?.decorView
                    lifecycleProbe = "resumed=true currentOwner=" + (MainActivity.activeInstance === current) +
                        " admitted=" + owner.hasRuntimeAdmission() +
                        " pending=" + (owner.pendingIncomingDraft.review != null) +
                        " foreground=" + foreground +
                        " dialogPresent=" + (dialog != null) +
                        " dialogShowing=" + (dialog?.isShowing == true) +
                        " dialogAttached=" + (decor?.isAttachedToWindow == true) +
                        " dialogFocus=" + (decor?.hasWindowFocus() == true) +
                        " cloudDialogShowing=" + (cloudDialog?.isShowing == true) +
                        " readiness=" + owner.uiState.showPermissionsHub +
                        " engineSheet=" + owner.uiState.showEngineSwitcherSheet
                }
            }
            throw AssertionError("Shared text review action not uniquely visible; " +
                "appWindow=$appWindow nodes=$nodeCount rawTitle=$rawTitle titleVisible=$titleVisible " +
                "rawButton=$rawButton visibleButton=$visibleButton actionCount=$actionCount; $lifecycleProbe")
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
                    vm.chatState.composerText == initial &&
                    vm.pendingIncomingDraft.review?.text == "fixture same task share" &&
                    first.taskId == originalTask && vm.hasRuntimeAdmission()
            }
            clickReview(accept = true)
            await("Explicit acceptance did not merge the original share") {
                vm.chatState.composerText == "$initial\n\nfixture same task share" &&
                    vm.pendingIncomingDraft.review == null && !vm.uiState.isRunning && !vm.chatState.isStreaming
            }
            evidence("same_task_real_intent_reuses_owner")
            inst.runOnMainSync { vm.chatState.composerText = edited }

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
                    vm.chatState.composerText == edited &&
                    vm.pendingIncomingDraft.review?.text == "fixture document share" &&
                    first.taskId == originalTask && vm.hasRuntimeAdmission()
            }
            evidence("document_real_intent_reuses_owner")

            inst.runOnMainSync {
                first.recreate()
            }
            await("Activity recreation did not preserve edited composer") {
                val active = MainActivity.activeInstance
                if (active != null && active !== first && resumed(active) && first.isDestroyed &&
                    ViewModelProvider(active)[SilentExecSessionViewModel::class.java] === vm &&
                    vm.chatState.composerText == edited && vm.pendingIncomingDraft.review?.text == "fixture document share" && vm.hasRuntimeAdmission()) {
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
                assertEquals("fixture document share", state.getString("silentexec.incoming_review"))
                val fresh = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[SilentExecSessionViewModel::class.java]
                fresh.restoreComposerOnce(state.getString("silentexec.composer_draft"))
                fresh.pendingIncomingDraft.restoreReviewOnce(state.getString("silentexec.incoming_review"))
                assertEquals("fixture document share", fresh.pendingIncomingDraft.review?.text)
                fresh.pendingIncomingDraft.offerInitial(state.getBoolean("silentexec.initial_draft_handled")) {
                    error("The original launch payload must not be replayed")
                }
                assertEquals(edited, fresh.chatState.composerText)
                assertNull(fresh.pendingIncomingDraft.take())
                fresh.restoreComposerOnce("stale")
                assertEquals(edited, fresh.chatState.composerText)
                fresh.pendingIncomingDraft.offer(IncomingDraft("fixture fresh share", command = false))
                assertEquals("fixture fresh share", fresh.pendingIncomingDraft.take()?.text)
                store.clear()
            }
            evidence("actual_saved_bundle_fresh_vm_rejects_replay")

            val next = checkNotNull(replacement)
            clickReview(accept = false)
            await("Ignore must discard only the pending share") {
                vm.chatState.composerText == edited && vm.pendingIncomingDraft.review == null &&
                    !vm.uiState.isRunning && !vm.chatState.isStreaming
            }
            inst.runOnMainSync {
                next.startActivity(Intent(next, MainActivity::class.java)
                    .setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "fixture fresh post-restore share"))
            }
            await("Fresh share after recreation was not delivered") {
                MainActivity.activeInstance === next && resumed(next) &&
                    vm.chatState.composerText == edited &&
                    vm.pendingIncomingDraft.review?.text == "fixture fresh post-restore share" &&
                    vm.hasRuntimeAdmission() && !vm.uiState.isRunning &&
                    vm.activeEngine == null && !vm.chatState.isStreaming
            }
            clickReview(accept = true)
            await("Fresh share must be accepted separately") {
                vm.chatState.composerText == "$edited\n\nfixture fresh post-restore share" &&
                    vm.pendingIncomingDraft.review == null && !vm.uiState.isRunning && !vm.chatState.isStreaming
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
            // An idle-looking UI may still have indexed native work draining.
            // A fresh external share cannot switch the editable Chat route then.
            val draining = Job()
            try {
                inst.runOnMainSync {
                    vm.chatState.composerText = ""
                    vm.chatState.isAgentMode = false
                    assertFalse(vm.uiState.isRunning)
                    assertFalse(vm.chatState.isStreaming)
                    assertTrue(vm.agentModelWork.track(draining))
                    assertTrue(vm.agentModelWork.blocksDiagnostic(false))
                    val deliver = MainActivity::class.java.getDeclaredMethod("onNewIntent", Intent::class.java)
                        .apply { isAccessible = true }
                    deliver.invoke(next, Intent(Intent.ACTION_SEND)
                        .putExtra(Intent.EXTRA_TEXT, "fixture waiting for drain"))
                    assertEquals("", vm.chatState.composerText)
                    assertFalse(vm.chatState.isAgentMode)
                    assertEquals("fixture waiting for drain", vm.pendingIncomingDraft.review?.text)
                }
                clickReview(accept = false)
                await("Ignore during tracked drain must preserve the blank Chat draft") {
                    vm.pendingIncomingDraft.review == null && vm.chatState.composerText.isEmpty() &&
                        !vm.chatState.isAgentMode && vm.agentModelWork.blocksDiagnostic(false)
                }
            } finally {
                draining.cancel()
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
