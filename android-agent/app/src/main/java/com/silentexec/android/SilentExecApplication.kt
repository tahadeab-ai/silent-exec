package com.silentexec.android

import android.app.Application
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.PerformanceMetrics
import com.silentexec.android.core.SkillRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

class SilentExecApplication : Application() {
    override fun onCreate() {
        PerformanceMetrics.markAppOnCreate()
        super.onCreate()
        CrashDiagnosticStore.installUncaughtExceptionHandler(this)
        runCatching { PDFBoxResourceLoader.init(applicationContext) }
        runCatching { SkillRegistry.init(applicationContext) }
        CrashDiagnosticStore.recordEvent("APP", "SilentExecApplication started (v${BuildConfig.VERSION_NAME})")
    }
}
