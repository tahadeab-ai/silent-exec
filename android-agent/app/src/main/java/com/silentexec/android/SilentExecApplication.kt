package com.silentexec.android

import android.app.Application
import com.silentexec.android.core.CrashDiagnosticStore

class SilentExecApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashDiagnosticStore.installUncaughtExceptionHandler(this)
        CrashDiagnosticStore.recordEvent("APP", "SilentExecApplication started (v${BuildConfig.VERSION_NAME})")
    }
}
