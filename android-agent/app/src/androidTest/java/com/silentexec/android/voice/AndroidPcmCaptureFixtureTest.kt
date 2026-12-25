package com.silentexec.android.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.lifecycle.ViewModelProvider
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
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        try {
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            var foreground = false
            while (!foreground && SystemClock.elapsedRealtime() < deadline) {
                inst.runOnMainSync {
                    foreground = activity.hasWindowFocus() &&
                        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(activity) &&
                        ViewModelProvider(activity)[SilentExecSessionViewModel::class.java].hasRuntimeAdmission()
                }
                if (!foreground) SystemClock.sleep(100)
            }
            check(foreground) { "Actual recorder fixture requires an admitted foreground Activity" }
            repeat(2) { attempt ->
                // A genuine AudioRecord start/read/stop/release, not a synthetic
                // source or ASR. Collect at most 100 ms of virtual input per pass.
                val result = BoundedPcm16Capture(
                    { AndroidPcm16Source.open(context) }, SystemClock::elapsedRealtime,
                    maxSamples = 1600, maxMillis = 2500L
                ).capture()
                check(result is PcmCaptureOutcome.Completed) { "Actual recorder did not yield PCM: ${result.javaClass.simpleName}" }
                try {
                    check(result.samples.size == 1600 && result.end == PcmCaptureEnd.BUFFER_LIMIT)
                    check(network.activeNetwork == null)
                } finally {
                    result.wipe()
                }
                Log.i("AndroidPcmQA", "actual_pcm16_16khz_mono_bounded_and_released_${attempt + 1}")
            }
            Log.i("AndroidPcmQA", "actual_recorder_reopened_offline_no_decoder")
        } finally {
            inst.runOnMainSync { activity.finish() }
        }
    }
}
