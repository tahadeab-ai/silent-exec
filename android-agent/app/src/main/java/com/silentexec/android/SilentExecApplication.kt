package com.silentexec.android

import android.app.Application
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.PerformanceMetrics

class SilentExecApplication : Application() {
    override fun onCreate() {
        PerformanceMetrics.markAppOnCreate()
        super.onCreate()
        CrashDiagnosticStore.installUncaughtExceptionHandler(this)
        CrashDiagnosticStore.recordEvent("APP", "SilentExecApplication started (v${BuildConfig.VERSION_NAME})")
    }
}
