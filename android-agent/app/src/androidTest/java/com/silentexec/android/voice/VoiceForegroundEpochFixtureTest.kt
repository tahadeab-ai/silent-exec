package com.silentexec.android.voice

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.nlp.ExclusiveVoicePreparation
import com.silentexec.android.nlp.ExclusiveVoiceRuntimeTransition
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SessionProcessRuntime
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Assert.*
import org.junit.Test

/** Real Activity lifecycle and runtime admission; no model, microphone, ASR or network. */
class VoiceForegroundEpochFixtureTest {
    @Test fun actualDelayedAdmissionAndRecreationRevokeVoiceEpoch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("voiceForegroundEpochFixture"))
        val gate = SessionProcessRuntime.gate
        val blocker = checkNotNull(gate.tryAcquire())
        var released = false
        var first: MainActivity? = null
        var replacement: MainActivity? = null
        lateinit var oldEpoch: VoiceForegroundEpochGate.Epoch
        lateinit var replacementEpoch: VoiceForegroundEpochGate.Epoch
        lateinit var transition: ExclusiveVoiceRuntimeTransition
        lateinit var vm: SilentExecSessionViewModel
        fun release() {
            if (!released) {
                assertTrue(gate.beginRetirement(blocker) { assertTrue(gate.finishRetirement(blocker, true)) })
                released = true
            }
        }
        fun await(label: String, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                var passed = false
                inst.runOnMainSync { passed = predicate() }
                if (passed) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun marker(value: String) = inst.sendStatus(0, Bundle().apply { putString("voice_foreground_epoch", value) })
        try {
            val activity = inst.startActivitySync(Intent(inst.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            first = activity
            inst.runOnMainSync {
                vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                assertFalse(vm.hasRuntimeAdmission())
                assertNull(activity.currentVoiceForegroundEpoch())
            }
            marker("actual_resumed_waiting_owner_no_voice_epoch")
            release()
            await("Admitted post-resumed Activity must acquire its own epoch") {
                vm.hasRuntimeAdmission() && activity.currentVoiceForegroundEpoch() != null
            }
            inst.runOnMainSync {
                oldEpoch = checkNotNull(activity.currentVoiceForegroundEpoch())
                assertTrue(vm.ownsVoiceForegroundEpoch(oldEpoch))
                assertNull(vm.reserveExclusiveVoiceRuntime(oldEpoch, explicitOptIn = false))
                transition = checkNotNull(vm.reserveExclusiveVoiceRuntime(oldEpoch, explicitOptIn = true))
                assertFalse(transition.isCancelled())
                activity.recreate()
            }
            marker("actual_delayed_owner_epoch_explicit_reservation")
            await("Recreated Activity must revoke previous epoch before new admission") {
                val active = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull()
                if (active != null && active !== activity && activity.isDestroyed &&
                    ViewModelProvider(active)[SilentExecSessionViewModel::class.java] === vm &&
                    active.currentVoiceForegroundEpoch() != null &&
                    !oldEpoch.isActive() && transition.isCancelled()) {
                    replacement = active
                    true
                } else false
            }
            assertEquals(ExclusiveVoicePreparation.CANCELLED, transition.prepareOnWorker())
            marker("actual_recreation_cancels_unstarted_exclusive_without_native_work")
            inst.runOnMainSync {
                val active = checkNotNull(replacement)
                val epoch = checkNotNull(active.currentVoiceForegroundEpoch())
                replacementEpoch = epoch
                assertNotSame(oldEpoch, epoch)
                vm.endVoiceForegroundEpoch(oldEpoch) // simulate a stale teardown callback
                assertTrue(vm.ownsVoiceForegroundEpoch(epoch))
                assertNull(vm.reserveExclusiveVoiceRuntime(oldEpoch, explicitOptIn = true))
                val next = checkNotNull(vm.reserveExclusiveVoiceRuntime(epoch, explicitOptIn = true))
                next.cancel() // no worker dispatched, no native context
                assertTrue(next.isCancelled())
                active.finish()
            }
            await("Final Activity destruction must revoke the new epoch") {
                checkNotNull(replacement).isDestroyed && replacement?.currentVoiceForegroundEpoch() == null && !replacementEpoch.isActive()
            }
            marker("actual_stale_epoch_refused_new_owner_cancelled_on_finish")
        } finally {
            release()
            inst.runOnMainSync {
                replacement?.takeUnless { it.isFinishing || it.isDestroyed }?.finish()
                first?.takeUnless { it.isFinishing || it.isDestroyed }?.finish()
            }
        }
    }
}
