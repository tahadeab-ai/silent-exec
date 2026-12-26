package com.silentexec.android.core

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Bounded diagnostic metadata, never an input, target, filename, or model output. */
enum class AgentPhase {
    PREPARING, CONTEXT_ADMISSION, OBSERVING, INFERENCE, APPROVAL, DISPATCH, VERIFYING, RESTORING
}

internal enum class AgentRuntimeKind { DETERMINISTIC, GGUF, LITERT, REMOTE }

internal data class AgentPhaseRecord(
    val phase: AgentPhase,
    val runtime: AgentRuntimeKind,
    val timestampMs: Long
)

internal fun formatAgentPhaseRecord(
    record: AgentPhaseRecord,
    active: Boolean,
    previousExitMs: Long?,
    nowMs: Long
): String? {
    // Reject corrupt/future values. A clock change can make the marker uncertain;
    // it must not be reported as proof of the previous exit's cause.
    if (record.timestampMs <= 0 || record.timestampMs > nowMs) return null
    val state = when {
        active -> "current run"
        previousExitMs != null && previousExitMs >= record.timestampMs &&
            previousExitMs - record.timestampMs <= 30 * 60 * 1000L ->
            "before previous process exit; not proof of cause"
        else -> "possibly stale; previous process exit not correlated"
    }
    val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(record.timestampMs))
    return "${record.phase.name} / ${record.runtime.name} at $time ($state)"
}

/**
 * Stores at most one phase and runtime kind plus timestamp in app-private storage.
 * Written on the Agent IO worker, not UI callbacks. A new owner supersedes an
 * interrupted run; an older owner cannot clear or replace the newer marker.
 * A completed or cancelled worker retires its own marker after native cleanup.
 */
internal object AgentPhaseJournal {
    private const val PREFS = "agent_phase_diagnostic"
    private const val PHASE = "phase"
    private const val RUNTIME = "runtime"
    private const val TIME = "timestamp"
    private val lock = Any()
    private var active: Any? = null

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    class Recorder internal constructor(
        private val context: Context,
        private val owner: Any,
        private val runtime: AgentRuntimeKind
    ) {
        private var lastPhase: AgentPhase? = null

        fun mark(phase: AgentPhase) {
            synchronized(lock) {
                if (active !== owner || lastPhase == phase) return
                val stored = runCatching {
                    prefs(context).edit()
                        .putString(PHASE, phase.name)
                        .putString(RUNTIME, runtime.name)
                        .putLong(TIME, System.currentTimeMillis())
                        .commit()
                }.getOrDefault(false)
                if (stored) lastPhase = phase
                else CrashDiagnosticStore.recordEvent("AGENT_PHASE", "Phase marker write unavailable")
            }
        }

        fun retire() {
            synchronized(lock) {
                if (active !== owner) return
                val removed = runCatching {
                    prefs(context).edit().remove(PHASE).remove(RUNTIME).remove(TIME).commit()
                }.getOrDefault(false)
                active = null
                if (!removed) CrashDiagnosticStore.recordEvent("AGENT_PHASE", "Phase marker retirement unavailable")
            }
        }
    }

    fun begin(context: Context, runtime: AgentRuntimeKind): Recorder {
        val owner = Any()
        val recorder = Recorder(context.applicationContext ?: context, owner, runtime)
        synchronized(lock) { active = owner }
        recorder.mark(AgentPhase.PREPARING)
        return recorder
    }

    fun describe(context: Context?, previousExitMs: Long?): String? {
        if (context == null) return null
        return synchronized(lock) {
            // Never copy unexplained preference values into the report.
            runCatching {
                val values = prefs(context)
                val phase = AgentPhase.entries.firstOrNull { it.name == values.getString(PHASE, null) }
                    ?: return@runCatching null
                val runtime = AgentRuntimeKind.entries.firstOrNull { it.name == values.getString(RUNTIME, null) }
                    ?: return@runCatching null
                val record = AgentPhaseRecord(phase, runtime, values.getLong(TIME, 0))
                formatAgentPhaseRecord(record, active != null, previousExitMs, System.currentTimeMillis())
            }.getOrNull()
        }
    }
}
