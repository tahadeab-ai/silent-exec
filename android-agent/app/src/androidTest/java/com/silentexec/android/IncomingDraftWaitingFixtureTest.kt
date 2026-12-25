package com.silentexec.android

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import android.view.accessibility.AccessibilityNodeInfo
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SessionProcessRuntime
import com.silentexec.android.ui.SilentExecSessionViewModel
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

/** No native resources: a synthetic owner temporarily holds the real process gate. */
class IncomingDraftWaitingFixtureTest {
    @Test
    fun acceptedSharesAreSavedBeforeAdmission() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("incomingDraftWaitingFixture"))
        val context = inst.targetContext
        // On this disposable fixture, acknowledge the unrelated first-launch
        // readiness sheet so it cannot obscure the consent dialog on recreation.
        // This writes only the existing preference, grants no permission.
        AppSettings(context).onboardingReadinessShown = true
        assertTrue(AppSettings(context).onboardingReadinessShown)
        val application = context.applicationContext as Application
        val gate = SessionProcessRuntime.gate
        val blocker = checkNotNull(gate.tryAcquire()) { "Fixture must start with an empty process gate" }
        var released = false
        var first: MainActivity? = null
        var replacement: MainActivity? = null
        val saved = AtomicReference<Bundle>()
        val store = ViewModelStore()
        val initial = "fixture waiting share A"
        val freshShare = "fixture waiting share C"
        val expected = "$initial\n\n$freshShare"
        fun release() {
            if (!released) {
                assertTrue(gate.beginRetirement(blocker) {
                    assertTrue(gate.finishRetirement(blocker, true))
                })
                released = true
            }
        }
        fun onMain(predicate: () -> Boolean): Boolean {
            var result = false
            inst.runOnMainSync { result = predicate() }
            return result
        }
        fun await(label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (onMain(predicate)) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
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
            inst.sendStatus(0, Bundle().apply { putString("incoming_draft_waiting", stage) })
        }
        val observer = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivityDestroyed(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
                if (activity === first) saved.set(outState)
            }
        }
        application.registerActivityLifecycleCallbacks(observer)
        try {
            val launched = inst.startActivitySync(
                Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND)
                    .putExtra(Intent.EXTRA_TEXT, initial)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ) as MainActivity
            first = launched
            lateinit var vm: SilentExecSessionViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                assertFalse(vm.hasRuntimeAdmission())
                assertTrue(vm.pendingIncomingDraft.initialHandled)
                assertEquals(initial, vm.chatState.composerText)
                assertNull(vm.activeEngine)
                launched.startActivity(Intent(launched, MainActivity::class.java)
                    .setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, freshShare))
            }
            await("Share must reach the editable composer before runtime admission") {
                !vm.hasRuntimeAdmission() && vm.chatState.composerText == initial &&
                    vm.pendingIncomingDraft.review?.text == freshShare &&
                    !vm.uiState.isRunning && !vm.chatState.isStreaming && vm.activeEngine == null
            }
            evidence("fresh_real_share_preserved_before_admission")
            inst.runOnMainSync { launched.recreate() }
            await("Unadmitted Activity did not recreate with the same draft") {
                val active = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().singleOrNull()
                if (active != null && active !== launched && launched.isDestroyed &&
                    ViewModelProvider(active)[SilentExecSessionViewModel::class.java] === vm &&
                    !vm.hasRuntimeAdmission() && vm.chatState.composerText == initial &&
                    vm.pendingIncomingDraft.review?.text == freshShare) {
                    replacement = active
                    true
                } else false
            }
            inst.runOnMainSync {
                val state = checkNotNull(saved.get())
                assertTrue(state.getBoolean("silentexec.initial_draft_handled"))
                assertEquals(initial, state.getString("silentexec.composer_draft"))
                assertEquals(freshShare, state.getString("silentexec.incoming_review"))
                val restored = ViewModelProvider(store, ViewModelProvider.NewInstanceFactory())[SilentExecSessionViewModel::class.java]
                restored.restoreComposerOnce(state.getString("silentexec.composer_draft"))
                restored.pendingIncomingDraft.restoreReviewOnce(state.getString("silentexec.incoming_review"))
                assertEquals(freshShare, restored.pendingIncomingDraft.review?.text)
                restored.pendingIncomingDraft.offerInitial(state.getBoolean("silentexec.initial_draft_handled")) {
                    error("Initial launch payload must not replay after accepted share was saved")
                }
                assertEquals(initial, restored.chatState.composerText)
                assertNull(restored.pendingIncomingDraft.take())
                store.clear()
            }
            evidence("actual_waiting_bundle_restores_both_shares_without_replay")
            clickReview(accept = true)
            await("User can accept before native admission without running") {
                !vm.hasRuntimeAdmission() && vm.pendingIncomingDraft.review == null &&
                    vm.chatState.composerText == expected && !vm.uiState.isRunning && !vm.chatState.isStreaming
            }
            release()
            await("Admission must not append either share again or run the Agent") {
                val active = replacement
                active != null && MainActivity.activeInstance === active && vm.hasRuntimeAdmission() &&
                    vm.chatState.composerText == expected && !vm.uiState.isRunning &&
                    !vm.chatState.isStreaming && vm.activeEngine == null
            }
            evidence("admission_preserves_draft_without_execution")
        } finally {
            application.unregisterActivityLifecycleCallbacks(observer)
            inst.runOnMainSync {
                store.clear()
                (replacement ?: first)?.finish()
            }
            release()
        }
    }
}
