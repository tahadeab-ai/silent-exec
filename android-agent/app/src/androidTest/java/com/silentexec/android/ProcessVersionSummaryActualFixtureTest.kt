package com.silentexec.android

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ProcessVersionSummary
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The workflow launches the actual app, waits for ordinary first-launch
 * readiness, and terminates that disposable process before instrumentation.
 * This test never writes a process summary, opens a trace, or fakes an exit.
 */
class ProcessVersionSummaryActualFixtureTest {
    @Test
    fun actualPriorProcessVersionWasRecorded() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val context = inst.targetContext
        check(context.packageName == "com.silentexec.android.debug")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        check(Build.FINGERPRINT.contains("generic", ignoreCase = true) ||
            Build.MODEL.contains("sdk_gphone", ignoreCase = true))
        check(Application.getProcessName() == context.packageName)
        val previousPid = checkNotNull(args.getString("previousPid")?.toIntOrNull())
        val minimumExitTimestampMs = checkNotNull(args.getString("minimumExitTimestampMs")?.toLongOrNull())
        check(previousPid > 0 && previousPid != Process.myPid() && minimumExitTimestampMs > 0)
        assertEquals(37, BuildConfig.VERSION_CODE)
        assertTrue("Ordinary previous launch must have completed initial readiness",
            AppSettings(context).onboardingReadinessShown)
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertNull("Disposable fixture must remain offline", connectivity.activeNetwork)
        val manager = checkNotNull(context.getSystemService(ActivityManager::class.java))
        val deadline = SystemClock.uptimeMillis() + 12_000
        var record: ApplicationExitInfo? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val newestOwnMain = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .filter {
                    it.processName == context.packageName && it.timestamp > 0 &&
                        it.packageUid == Process.myUid() && it.realUid == Process.myUid()
                }
                .maxByOrNull { it.timestamp }
            if (newestOwnMain != null && newestOwnMain.timestamp >= minimumExitTimestampMs) {
                // If a newer/unexpected process exited, do not silently select an older
                // matching record. Production reports the newest own main process too.
                check(newestOwnMain.pid == previousPid) { "Unexpected newer process exit" }
                record = newestOwnMain
                break
            }
            SystemClock.sleep(100)
        }
        val previous = checkNotNull(record) { "No actual prior process exit captured by Android" }
        assertEquals(previousPid, previous.pid)
        assertTrue(previous.timestamp in minimumExitTimestampMs..System.currentTimeMillis() + 5_000)
        assertEquals(context.packageName, previous.processName)
        assertEquals(Process.myUid(), previous.packageUid)
        assertEquals(Process.myUid(), previous.realUid)
        val actualSummary = checkNotNull(previous.processStateSummary) { "OS summary unavailable" }
        assertArrayEquals(ProcessVersionSummary.encode(BuildConfig.VERSION_CODE), actualSummary)
        assertEquals(BuildConfig.VERSION_CODE, ProcessVersionSummary.decode(actualSummary))
        // Verify the actual report path without logging it (not a new/fake summary).
        val lines = CrashDiagnosticStore.buildDiagnosticReport(
            context = context, appVersion = "fixture", activeModel = "", inferenceSource = "OFFLINE"
        ).lineSequence().toList()
        val previousReason = CrashDiagnosticStore.formatPreviousProcessExit(previous.reason, previous.status, previous.timestamp)
        assertEquals(1, lines.count { it == "Previous Android process exit: $previousReason" })
        assertEquals(1, lines.count { it == "Previous Android process versionCode: ${BuildConfig.VERSION_CODE}" })
        assertEquals(1, lines.count { it.startsWith("Previous Android process versionCode: ") })
        assertNull(connectivity.activeNetwork)
        inst.sendStatus(2, Bundle().apply {
            putString("process_version_fixture", "real_previous_exit_summary_verified")
        })
    }
}
