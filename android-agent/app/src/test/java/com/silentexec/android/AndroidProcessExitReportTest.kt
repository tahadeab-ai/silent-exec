package com.silentexec.android

import android.app.ApplicationExitInfo
import com.silentexec.android.core.CrashDiagnosticStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidProcessExitReportTest {
    @Test
    fun knownNativeCrashIsDifferentFromSystemReportedLowMemory() {
        val nativeCrash = CrashDiagnosticStore.formatPreviousProcessExit(ApplicationExitInfo.REASON_CRASH_NATIVE, 6, 1L)
        val lowMemory = CrashDiagnosticStore.formatPreviousProcessExit(ApplicationExitInfo.REASON_LOW_MEMORY, 9, 1L)
        assertTrue(nativeCrash.startsWith("Native crash at "))
        assertTrue(lowMemory.startsWith("System reported low memory at "))
    }

    @Test
    fun signalReportDoesNotGuessWhyAndroidEndedTheProcess() {
        val signal = CrashDiagnosticStore.formatPreviousProcessExit(ApplicationExitInfo.REASON_SIGNALED, 9, 1L)
        assertTrue(signal.startsWith("Process signal 9 at "))
        assertFalse(signal.contains("memory", ignoreCase = true))
        assertTrue(signal.endsWith("(device time)"))
    }
}
