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
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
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
            val device = UiDevice.getInstance(inst)
            val en = if (accept) "Add to draft" else "Ignore"
            val ar = if (accept) "إضافة إلى المسودة" else "تجاهل"
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < deadline) {
                val button = device.findObject(By.res("android", if (accept) "button1" else "button2"))
                    ?: device.findObject(By.text(en)) ?: device.findObject(By.text(ar))
                val label = button?.text
                if (button != null && (label.equals(en, ignoreCase = true) || label == ar) && button.isEnabled && button.isClickable) {
                    button.click()
                    return
                }
                SystemClock.sleep(100)
            }
            throw AssertionError("Shared text review action not visible")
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
