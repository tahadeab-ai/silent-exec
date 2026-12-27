package com.silentexec.android.core

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import com.silentexec.android.exec.AgentAdmissionDiagnostics
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiagnosticEvent(
    val timestampMs: Long,
    val category: String,
    val message: String
) {
    fun formatLine(): String {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
        return "[$ts] [$category] $message"
    }
}

/**
 * Thread-safe diagnostic ring buffer (last 100 events) and crash log persistence
 * (`filesDir/last_crash.log`) for zero-ADB on-device troubleshooting.
 */
object CrashDiagnosticStore {

    const val MAX_EVENTS = 100
    const val CRASH_LOG_FILE = "last_crash.log"
    private const val SAFE_CRASH_HEADER = "=== SilentExec Crash Report (metadata only, v2) ==="

    private val lock = Any()
    private val ringBuffer = ArrayDeque<DiagnosticEvent>(MAX_EVENTS)

    @Volatile
    private var snapshotActiveModel: String = "none"

    @Volatile
    private var snapshotLastStep: String = "none"

    @Volatile
    private var handlerInstalled: Boolean = false

    fun updateRuntimeSnapshot(activeModel: String? = null, lastStep: String? = null) {
        if (activeModel != null) {
            snapshotActiveModel = modelState(activeModel)
        }
        if (lastStep != null) {
            snapshotLastStep = lastStep.ifBlank { "none" }
        }
    }

    fun recordEvent(category: String, message: String) {
        val event = DiagnosticEvent(
            timestampMs = System.currentTimeMillis(),
            category = category.trim().ifEmpty { "INFO" },
            message = message.trim()
        )
        synchronized(lock) {
            if (ringBuffer.size >= MAX_EVENTS) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(event)
        }
    }

    fun getEvents(): List<DiagnosticEvent> {
        synchronized(lock) {
            return ringBuffer.toList()
        }
    }

    fun clearEvents() {
        synchronized(lock) {
            ringBuffer.clear()
        }
    }

    fun getDeviceRamInfo(context: Context?): Pair<Long, Long>? {
        if (context == null) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val availMb = info.availMem / (1024L * 1024L)
            val totalMb = info.totalMem / (1024L * 1024L)
            availMb to totalMb
        }.getOrNull()
    }

    fun installUncaughtExceptionHandler(context: Context) {
        if (handlerInstalled) return
        handlerInstalled = true
        val appCtx = context.applicationContext ?: context
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writeCrashLog(appCtx, thread, throwable)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun modelState(value: String): String = if (value.isBlank()) "none" else "configured"

    // Exception messages may contain model responses, paths, and provider errors.
    internal fun formatDiagnosticStack(throwable: Throwable): String = buildString {
        generateSequence(throwable) { it.cause }.take(6).forEachIndexed { index, cause ->
            if (index > 0) append("Caused by: ")
            appendLine(cause.javaClass.name)
            cause.stackTrace.take(30).forEach { frame ->
                appendLine("  at ${frame.className}.${frame.methodName}:${frame.lineNumber}")
            }
        }
    }.trimEnd()

    fun writeCrashLog(context: Context, thread: Thread, throwable: Throwable) {
        val file = File(context.filesDir, CRASH_LOG_FILE)
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
        val ram = getDeviceRamInfo(context)
        val ramStr = if (ram != null) "${ram.first} MB free / ${ram.second} MB total" else "unknown"
        val safeStack = formatDiagnosticStack(throwable)
        val eventsTail = getEvents().takeLast(25).joinToString("\n") { it.formatLine() }

        val content = buildString {
            appendLine(SAFE_CRASH_HEADER)
            appendLine("Timestamp: $ts")
            appendLine("Thread ID: ${thread.id}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("RAM: $ramStr")
            appendLine("Active Model: $snapshotActiveModel")
            appendLine("Last Agent Step: $snapshotLastStep")
            appendLine()
            appendLine("--- Stacktrace ---")
            appendLine(safeStack)
            if (eventsTail.isNotBlank()) {
                appendLine()
                appendLine("--- Recent Diagnostic Events ---")
                appendLine(eventsTail)
            }
        }
        file.writeText(content)
    }

    fun readLastCrashLog(context: Context?): String? {
        if (context == null) return null
        val file = File(context.filesDir, CRASH_LOG_FILE)
        if (!file.exists() || file.length() == 0L) return null
        return runCatching { file.readText() }.getOrNull()
    }

    fun hasCrashLog(context: Context?): Boolean {
        if (context == null) return false
        val file = File(context.filesDir, CRASH_LOG_FILE)
        return file.exists() && file.length() > 0L
    }

    fun clearCrashLog(context: Context?) {
        if (context == null) return
        runCatching {
            val file = File(context.filesDir, CRASH_LOG_FILE)
            if (file.exists()) file.delete()
        }
    }

    /** API 30+ only; once during our main process startup. No task, user, or model data. */
    fun registerProcessVersion(context: Context, versionCode: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || versionCode <= 0) return
        runCatching {
            if (Application.getProcessName() != context.packageName) return@runCatching
            val manager = context.getSystemService(ActivityManager::class.java) ?: return@runCatching
            manager.setProcessStateSummary(ProcessVersionSummary.encode(versionCode))
        }
    }

    // Only our main process and an allowlisted reason. Never read the framework trace,
    // description, process name or memory dump into a user-shareable report.
    private data class PreviousExit(val summary: String, val timestampMs: Long, val versionCode: Int?)

    private fun previousProcessExit(context: Context?): PreviousExit? {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return@runCatching null
            if (Application.getProcessName() != context.packageName) return@runCatching null
            val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8)
                .filter { it.processName == context.packageName && it.timestamp > 0 &&
                    it.packageUid == Process.myUid() && it.realUid == Process.myUid() }
                .maxByOrNull { it.timestamp } ?: return@runCatching null
            val version = runCatching { ProcessVersionSummary.decode(exit.processStateSummary) }.getOrNull()
            PreviousExit(formatPreviousProcessExit(exit.reason, exit.status, exit.timestamp), exit.timestamp, version)
        }.getOrNull()
    }

    internal fun formatPreviousProcessExit(reason: Int, status: Int, timestampMs: Long): String {
        val label = when (reason) {
            ApplicationExitInfo.REASON_CRASH -> "Java exception"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "System reported low memory"
            ApplicationExitInfo.REASON_ANR -> "App not responding"
            ApplicationExitInfo.REASON_SIGNALED -> "Process signal ${status.coerceIn(0, 255)}"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Initialization failure"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "User-requested exit"
            ApplicationExitInfo.REASON_EXIT_SELF -> "App exited"
            else -> "Other or unknown (code $reason)"
        }
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        return "$label at $timestamp (device time)"
    }

    fun buildDiagnosticReport(
        context: Context?,
        appVersion: String,
        activeModel: String,
        inferenceSource: String
    ): String = renderDiagnosticReport(context, appVersion, activeModel, inferenceSource, null)

    internal fun buildDiagnosticReport(
        context: Context?,
        appVersion: String,
        activeModel: String,
        agentConfiguration: AgentAdmissionDiagnostics.Configuration
    ): String = renderDiagnosticReport(context, appVersion, activeModel, agentConfiguration.source.name, agentConfiguration)

    private fun renderDiagnosticReport(
        context: Context?,
        appVersion: String,
        activeModel: String,
        inferenceSource: String,
        agentConfiguration: AgentAdmissionDiagnostics.Configuration?
    ): String {
        val ram = getDeviceRamInfo(context)
        val ramStr = if (ram != null) "${ram.first} MB free / ${ram.second} MB total" else "unknown"
        val crash = readLastCrashLog(context)
        val safeCrash = crash?.takeIf { it.lineSequence().firstOrNull() == SAFE_CRASH_HEADER }
        val events = getEvents()
        return buildString {
            appendLine("=== SilentExec Diagnostic Report ===")
            appendLine("App Version: $appVersion")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("RAM: $ramStr")
            appendLine("Inference Source: $inferenceSource")
            agentConfiguration?.let { appendLine(AgentAdmissionDiagnostics.current(it)) }
            appendLine("Active Model: ${if (activeModel.isBlank()) snapshotActiveModel else modelState(activeModel)}")
            appendLine("Last Agent Step: $snapshotLastStep")
            val previousExit = previousProcessExit(context)
            previousExit?.let {
                appendLine("Previous Android process exit: ${it.summary}")
                it.versionCode?.let { version -> appendLine("Previous Android process versionCode: $version") }
            }
            AgentPhaseJournal.describe(context, previousExit?.timestampMs)?.let {
                appendLine("Last durable Agent phase: $it")
            }
            appendLine()
            appendLine("--- Performance Telemetry ---")
            appendLine(PerformanceMetrics.formatSummary(includeModelName = false))
            appendLine()
            appendLine("--- Event Ring Buffer (${events.size}/$MAX_EVENTS) ---")
            if (events.isEmpty()) {
                appendLine("(no events recorded)")
            } else {
                events.forEach { appendLine(it.formatLine()) }
            }
            if (!safeCrash.isNullOrBlank()) {
                appendLine()
                appendLine("--- Last Crash Log ---")
                appendLine(safeCrash.trim())
            } else if (!crash.isNullOrBlank()) {
                appendLine("An older local crash log was omitted from export.")
            }
        }
    }
}
