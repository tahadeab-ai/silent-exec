package com.silentexec.android.voice

import android.Manifest
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.lifecycle.ViewModelProvider
import com.silentexec.android.core.AppSettings
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.MainActivity
import org.junit.Test

/**
 * This runs only in a disposable offline hosted x86 emulator. No audio content,
 * amplitude, transcript, model or microphone-derived file is exposed.
 */
class AndroidPcmCaptureFixtureTest {
    @Test
    fun permissionAndRealRecorderBoundary() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.SUPPORTED_ABIS.contains("x86_64"))
        check(Build.HARDWARE.contains("ranchu") || Build.HARDWARE.contains("goldfish"))
        val network = context.getSystemService(ConnectivityManager::class.java)
        check(network.activeNetwork == null)
        val granted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val mode = InstrumentationRegistry.getArguments().getString("pcmMode")
        if (mode == "denied") {
            check(!granted)
            val result = BoundedPcm16Capture(
                { AndroidPcm16Source.open(context) }, SystemClock::elapsedRealtime
            ).capture()
            check(result == PcmCaptureOutcome.Failed(PcmCaptureFailure.SOURCE))
            Log.i("AndroidPcmQA", "permission_denied_before_recorder_creation")
            return
        }
        check(mode == "granted" && granted)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        var observedActivity: MainActivity? = null
        var selectedActivity: MainActivity? = null
        var dismissedReadiness = false
        var foregroundDiagnostic = "no current Activity"
        // A singleTask start can resume/recreate an Activity. Resolve the
        // actual admitted lifecycle owner rather than hold a possibly stale launch result.
        context.startActivity(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        fun ready(candidate: MainActivity): Boolean {
            if (MainActivity.activeInstance !== candidate || candidate.isDestroyed || candidate.isFinishing) {
                foregroundDiagnostic = "current=false alive=false"
                return false
            }
            val vm = ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java]
            val resumed = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).contains(candidate)
            val admitted = vm.hasRuntimeAdmission()
            val focus = candidate.hasWindowFocus()
            val grant = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val appMicReady = vm.uiState.microphoneEnabled
            val unlocked = !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
            val interactive = power.isInteractive
            foregroundDiagnostic = "current=true resumed=$resumed admitted=$admitted focus=$focus " +
                "readiness=${vm.uiState.showPermissionsHub} granted=$grant appMicReady=$appMicReady unlocked=$unlocked interactive=$interactive"
            return resumed && admitted && focus && !vm.uiState.showPermissionsHub && grant && appMicReady && unlocked && interactive
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            while (selectedActivity == null && SystemClock.elapsedRealtime() < deadline) {
                inst.runOnMainSync {
                    val candidate = MainActivity.activeInstance
                    if (candidate != null && !candidate.isDestroyed && !candidate.isFinishing) {
                        observedActivity = candidate
                        val vm = ViewModelProvider(candidate)[SilentExecSessionViewModel::class.java]
                        val resumed = ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(Stage.RESUMED).contains(candidate)
                        // First launch presents the app's focusable PermissionsHubSheet.
                        // This is exactly its product onDismiss state callback, not a
                        // permission grant or a dismissal of any OS-controlled window.
                        if (resumed && vm.hasRuntimeAdmission() && vm.uiState.showPermissionsHub &&
                            AppSettings(context).onboardingReadinessShown
                        ) {
                            vm.uiState.showPermissionsHub = false
                            dismissedReadiness = true
                        }
                        if (ready(candidate)) selectedActivity = candidate
                    }
                }
                if (selectedActivity == null) SystemClock.sleep(100)
            }
            val activity = checkNotNull(selectedActivity) {
                "Actual recorder fixture requires an admitted foreground Activity; $foregroundDiagnostic"
            }
            fun checkCurrentForeground() {
                inst.runOnMainSync {
                    check(ready(activity)) { "Recorder owner no longer foreground; $foregroundDiagnostic" }
                }
                check(network.activeNetwork == null)
            }
            checkCurrentForeground()
            Log.i("AndroidPcmFixture", "app_readiness_dismissed=$dismissedReadiness")
            Log.i("AndroidPcmQA", "actual_activity_focused_resumed_admitted_unlocked_after_readiness")
            repeat(2) { attempt ->
                checkCurrentForeground()
                // A genuine AudioRecord start/read/stop/release, not a synthetic
                // source or ASR. Collect at most 100 ms of virtual input per pass.
                val result = BoundedPcm16Capture(
                    {
                        val source = AndroidPcm16Source.open(context)
                        object : Pcm16Source {
                            override fun start() {
                                source.start()
                                // Actual recorder is already recording. A second
                                // candidate must fail at our token gate, not at
                                // an OEM-specific later AudioRecord failure.
                                try {
                                    AndroidPcm16Source.open(context).use { }
                                    error("Overlapping recorder was admitted")
                                } catch (failure: PcmRecorderAdmissionException) {
                                    check(failure.reason == PcmRecorderAdmissionFailure.BUSY)
                                }
                                Log.i("AndroidPcmQA", "actual_active_recorder_second_open_rejected_${attempt + 1}")
                            }
                            override fun read(destination: ShortArray, count: Int) =
                                source.read(destination, count)
                            override fun close() = source.close()
                        }
                    }, SystemClock::elapsedRealtime,
                    maxSamples = 1600, maxMillis = 2500L
                ).capture()
                check(result is PcmCaptureOutcome.Completed) { "Actual recorder did not yield PCM: ${result.javaClass.simpleName}" }
                try {
                    check(result.samples.size == 1600 && result.end == PcmCaptureEnd.BUFFER_LIMIT)
                    checkCurrentForeground()
                } finally {
                    result.wipe()
                }
                Log.i("AndroidPcmQA", "actual_pcm16_16khz_mono_bounded_and_released_${attempt + 1}")
            }
            Log.i("AndroidPcmQA", "actual_recorder_reopened_offline_no_decoder")
        } finally {
            inst.runOnMainSync {
                val observed = observedActivity
                if (observed != null && MainActivity.activeInstance === observed && !observed.isDestroyed) {
                    observed.finish()
                }
            }
        }
    }
}
