package com.silentexec.android.core

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.FastIntent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import kotlinx.serialization.decodeFromString

/** Actual app-private prefs and read-only platform Settings on a disposable offline emulator. */
class SettingsLaunchCheckpointFixtureTest {
    @Test fun durableAdmissionAndResumeNeverReplayUncertainSettings() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("settingsCheckpointFixture"))
        assertEquals("com.silentexec.android.debug", context.packageName)
        val connectivity = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val offlineDeadline = SystemClock.uptimeMillis() + 20_000
        while (connectivity.activeNetwork != null && SystemClock.uptimeMillis() < offlineDeadline) SystemClock.sleep(100)
        check(connectivity.activeNetwork == null) { "Offline emulator required" }
        val auto = inst.uiAutomation
        val goal = "Open Settings"
        val systemPackage = "com.android.settings"
        val pm = context.packageManager
        val resolved = checkNotNull(pm.resolveActivity(Intent(Settings.ACTION_SETTINGS).setPackage(systemPackage),
            PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
        assertEquals(systemPackage, resolved.packageName)
        assertTrue(resolved.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0)
        val exactComponent = ComponentName(resolved.packageName, resolved.name)
        fun foreground(): String = auto.rootInActiveWindow?.packageName?.toString().orEmpty()
        fun awaitForeground(pkg: String) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (foreground() == pkg) return
                SystemClock.sleep(100)
            }
            error("Expected foreground unavailable")
        }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("settings_checkpoint", value) })
        fun settings(lang: String = "en") = AppSettings().apply {
            language = lang
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.INTERACTIVE
        }
        fun newPrepared() = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = UUID.randomUUID().toString(),
            modelFree = true, settingsLaunchPhase = SettingsLaunchPhase.PREPARED)
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val failurePrefs = context.getSharedPreferences("settings-checkpoint-fixture-failed", Context.MODE_PRIVATE)
        var launches = 0
        try {
            awaitForeground(context.packageName)
            assertNull(TaskStateStore.load(context))
            lateinit var first: AgentOrchestrator
            val observed = mutableListOf<AgentTraceEvent>()
            first = AgentOrchestrator(
                settings = settings(),
                observer = ScreenObserver { ScreenObservation(foreground(), emptyList()) },
                verifiedPerformer = { cmd, _ ->
                    assertEquals(ActionType.OPEN_ANDROID_APP, cmd.action)
                    assertEquals(systemPackage, cmd.target)
                    assertNull(cmd.args)
                    val saved = checkNotNull(TaskStateStore.load(context))
                    assertEquals(goal, saved.goal)
                    assertTrue(saved.modelFree)
                    assertNotNull(saved.checkpointId)
                    assertEquals(SettingsLaunchPhase.UNCERTAIN, saved.settingsLaunchPhase)
                    launches++
                    val intent = Intent(Settings.ACTION_SETTINGS).setPackage(systemPackage)
                        .setComponent(exactComponent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    awaitForeground(systemPackage)
                    ActionExecutionResult.Success("Actual exact system Settings visible", true)
                },
                fastIntent = FastIntent.ANDROID_SETTINGS,
                fastLaunchForeground = { error("Stop must precede verification") },
                customDecider = { error("No model allowed") },
                context = context,
                settleDelayMs = 0L
            )
            first.run(goal) { event ->
                observed += event
                // The effect occurred, but the orchestrator has not verified
                // its postcondition. This is a real Stop boundary, not a
                // claim of killing the Android process.
                if (event is AgentTraceEvent.Acted) first.cancel()
            }
            assertEquals(1, launches)
            assertTrue(observed.last() is AgentTraceEvent.Cancelled)
            val interrupted = checkNotNull(TaskStateStore.load(context))
            assertEquals(SettingsLaunchPhase.UNCERTAIN, interrupted.settingsLaunchPhase)
            assertEquals(systemPackage, foreground())
            mark("actual_dispatch_preceded_by_uncertain_and_stop_retains_checkpoint")

            fun resume(state: PersistedTaskState, lang: String = "en", allowObserve: Boolean = true): List<AgentTraceEvent> {
                val events = mutableListOf<AgentTraceEvent>()
                AgentOrchestrator(
                    settings = settings(lang),
                    observer = ScreenObserver {
                        check(allowObserve) { "Stale phase must fail before observing" }
                        ScreenObservation(foreground(), emptyList())
                    },
                    verifiedPerformer = { _, _ ->
                        launches++
                        error("An uncertain resumed task may not dispatch")
                    },
                    customDecider = { error("No model allowed") },
                    fastIntent = FastIntent.ANDROID_SETTINGS,
                    fastLaunchForeground = { foreground() },
                    resumedCheckpoint = state,
                    context = context,
                    settleDelayMs = 0L
                ).run(goal) { events += it }
                return events
            }
            val reconciled = resume(interrupted).last() as AgentTraceEvent.Finished
            assertEquals(AgentCompletionSource.APP_VISIBLE, reconciled.source)
            assertEquals(0, reconciled.stepsTaken)
            assertEquals(1, launches)
            assertNull(TaskStateStore.load(context))
            mark("visible_independent_proof_reconciles_without_dispatch")

            assertTrue(auto.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            awaitForeground(context.packageName)
            val prepared = newPrepared()
            val uncertain = prepared.copy(settingsLaunchPhase = SettingsLaunchPhase.UNCERTAIN)
            assertTrue(TaskStateStore.saveSettingsLaunch(context, prepared))
            assertTrue(TaskStateStore.saveSettingsLaunch(context, uncertain, prepared))
            assertFalse(TaskStateStore.clearIfCurrent(context, prepared))
            val retained = checkNotNull(TaskStateStore.load(context))
            assertTrue(uncertain.isSameCheckpoint(retained))
            assertFalse(TaskStateStore.retireIfCurrent(context, prepared))
            val stale = resume(prepared, allowObserve = false)
            assertTrue(stale.last() is AgentTraceEvent.Failed)
            assertTrue(stale.none { it is AgentTraceEvent.Acted })
            assertEquals(retained, TaskStateStore.load(context))
            assertTrue(TaskStateStore.clearIfCurrent(context, retained))
            mark("stale_phase_resume_and_retirement_preserve_current_checkpoint")

            // Seed real app-private persisted snapshots, including older
            // model-free checkpoints whose phase was not yet recorded.
            // All interrupted states must refuse to launch when absent.
            for (lang in listOf("en", "ar")) {
                for (phase in listOf(null, SettingsLaunchPhase.PREPARED,
                        SettingsLaunchPhase.UNCERTAIN, SettingsLaunchPhase.VERIFIED)) {
                    val candidate = newPrepared().copy(
                        checkpointId = if (phase == null) null else UUID.randomUUID().toString(),
                        settingsLaunchPhase = phase
                    )
                    assertTrue(TaskStateStore.save(context, candidate))
                    val saved = checkNotNull(TaskStateStore.load(context))
                    val absent = resume(saved, lang)
                    val message = (absent.last() as AgentTraceEvent.Failed).message
                    if (lang == "en") assertTrue(message.contains("No launch dispatched."))
                    else assertTrue(message.contains("لم يُنفّذ الفتح."))
                    assertTrue(absent.none { it is AgentTraceEvent.Acted })
                    assertEquals(1, launches)
                    assertEquals(saved, TaskStateStore.load(context))
                    assertEquals(context.packageName, foreground())
                    assertTrue(TaskStateStore.clearIfCurrent(context, saved))
                }
            }
            mark("all_interrupted_phases_absent_no_replay_bilingual")

            // Inject a failed acknowledgment in a real isolated pref editor,
            // even though its process map and disk were updated. The executor
            // must never be reached. This is not a physical disk-failure test.
            var commits = 0
            var firstAcknowledged: PersistedTaskState? = null
            val rejecting = object : SharedPreferences by failurePrefs {
                override fun edit(): SharedPreferences.Editor {
                    val delegate = failurePrefs.edit()
                    return object : SharedPreferences.Editor by delegate {
                        override fun commit(): Boolean {
                            commits++
                            if (commits == 2) {
                                // At this point PREPARED was acknowledged by the first
                                // transaction, but UNCERTAIN's fence is already active.
                                // Reconstruct the exact prior owner from its stored raw
                                // JSON without admitting a Resume read.
                                val raw = failurePrefs.all.values.single() as String
                                firstAcknowledged = kotlinx.serialization.json.Json {
                                    ignoreUnknownKeys = true
                                }.decodeFromString<PersistedTaskState>(raw)
                            }
                            val actual = delegate.commit()
                            // PREPARED succeeds; fail only the dispatch-admission acknowledgment.
                            return actual && commits == 1
                        }
                    }
                }
            }
            val failedContext = object : ContextWrapper(context) {
                override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = rejecting
            }
            val failed = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = settings(),
                observer = ScreenObserver { ScreenObservation(foreground(), emptyList()) },
                verifiedPerformer = { _, _ ->
                    launches++
                    error("Failed durable admission may not dispatch")
                },
                customDecider = { error("No model allowed") },
                fastIntent = FastIntent.ANDROID_SETTINGS,
                context = failedContext,
                settleDelayMs = 0L
            ).run(goal) { failed += it }
            assertTrue(failed.last() is AgentTraceEvent.Failed)
            assertTrue(failed.none { it is AgentTraceEvent.Acted })
            assertEquals(1, launches)
            assertEquals(context.packageName, foreground())
            assertNull(TaskStateStore.loadFromPreferences(failurePrefs))
            assertEquals(2, commits)
            assertTrue(failurePrefs.all.isNotEmpty())
            val earlier = checkNotNull(firstAcknowledged)
            assertEquals(SettingsLaunchPhase.PREPARED, earlier.settingsLaunchPhase)
            val rawAfterFailure = failurePrefs.all
            assertFalse(TaskStateStore.retireFromPreferences(failurePrefs, earlier))
            assertEquals(rawAfterFailure, failurePrefs.all)
            check(connectivity.activeNetwork == null)
            mark("failed_commit_acknowledgment_blocks_dispatch_and_fences_map")
        } finally {
            failurePrefs.edit().clear().commit()
            TaskStateStore.clear(context)
            inst.runOnMainSync { activity.finish() }
        }
    }
}
