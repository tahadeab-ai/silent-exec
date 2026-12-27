package com.silentexec.android.exec

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import org.junit.Test

/** Actual Android checkpoint persistence with synthetic, non-dispatched UI actions only. */
class NoProgressCheckpointFixtureTest {
    private fun fixtureContext(): Context {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst.targetContext.packageName == "com.silentexec.android.debug")
        check(InstrumentationRegistry.getArguments().getString("noProgressFixture") == "true")
        val ctx = inst.targetContext
        check(checkNotNull(ctx.getSystemService(ConnectivityManager::class.java)).activeNetwork == null)
        check(TaskStateStore.load(ctx) == null)
        check(TaskStateStore.cleanupRetry(ctx) == null)
        check(TaskStateStore.unreadableRecovery(ctx) == null)
        return ctx
    }

    private fun screen(clickable: Set<Int>) = ScreenObservation("com.example.syntheticfixture",
        listOf("19:Label(txt)", "20:Button(btn)"), indexedTargets = setOf(19, 20),
        clickableTargets = clickable)

    private fun settings() = AppSettings().apply {
        executionMode = ExecutionMode.INTERACTIVE
        language = "en"
    }

    @Test fun verifiedPartialHistoryRetiresExactCheckpointOnCleanTerminalRepeat() {
        val ctx = fixtureContext()
        var proposals = 0
        var dispatched = 0
        val events = mutableListOf<AgentTraceEvent>()
        try {
            AgentOrchestrator(settings = settings(), context = ctx,
                observer = ScreenObserver { screen(setOf(20)) },
                customDecider = {
                    if (++proposals == 1) """{"action":"ui_click","target":"#20"}"""
                    else """{"action":"ui_click","target":"#19"}"""
                },
                verifiedPerformer = { _, _ ->
                    dispatched++
                    check(TaskStateStore.load(ctx) != null)
                    ActionExecutionResult.Success("Synthetic admitted step", verified = true)
                },
                settleDelayMs = 0L
            ).run("Synthetic checkpoint fixture") { events.add(it) }
            check(proposals == 3 && dispatched == 1)
            check(events.filterIsInstance<AgentTraceEvent.Acted>().single().result.success)
            check(events.last() is AgentTraceEvent.Failed && events.none { it is AgentTraceEvent.Finished })
            check(TaskStateStore.load(ctx) == null && TaskStateStore.cleanupRetry(ctx) == null)
            Log.i("NoProgressQA", "NO_PROGRESS_CLEAN_PARTIAL_TERMINAL_RETIRED")
        } finally {
            // Only this disposable test owns a synthetic checkpoint; clean it if
            // an assertion failed, never clear arbitrary unreadable/user state.
            TaskStateStore.load(ctx)?.takeIf { it.goal == "Synthetic checkpoint fixture" }?.let {
                check(TaskStateStore.retireIfCurrent(ctx, it))
            }
        }
    }

    @Test fun uncertainDispatchPreservesExactOwnedCheckpointWithoutReplay() {
        val ctx = fixtureContext()
        val goal = "Synthetic uncertain checkpoint fixture"
        var proposals = 0
        var dispatched = 0
        var owned: PersistedTaskState? = null
        val events = mutableListOf<AgentTraceEvent>()
        try {
            AgentOrchestrator(settings = settings(), context = ctx,
                observer = ScreenObserver { screen(setOf(19)) },
                customDecider = { proposals++; """{"action":"ui_click","target":"#19"}""" },
                verifiedPerformer = { _, _ ->
                    dispatched++
                    owned = checkNotNull(TaskStateStore.load(ctx))
                    ActionExecutionResult.VerificationFailed("Synthetic uncertain dispatch")
                },
                settleDelayMs = 0L
            ).run(goal) { events.add(it) }
            check(proposals == 2 && dispatched == 1)
            check(events.none { it is AgentTraceEvent.Finished })
            check((events.last() as AgentTraceEvent.Failed).message.contains("Review the phone and saved task"))
            check(checkNotNull(owned).isSameCheckpoint(TaskStateStore.load(ctx)))
            Log.i("NoProgressQA", "NO_PROGRESS_AMBIGUOUS_DISPATCH_RETAINED")
        } finally {
            owned?.let { check(TaskStateStore.retireIfCurrent(ctx, it)) }
        }
    }

    @Test fun resumedAmbiguousOriginalCheckpointNeverReplacedByRejectedTargetLoop() {
        val ctx = fixtureContext()
        val goal = "Synthetic resumed checkpoint fixture"
        val prior = PersistedTaskState(goal, AgentWorkingMemory(goal = goal, maxSteps = 12),
            checkpointId = java.util.UUID.randomUUID().toString())
        check(TaskStateStore.save(ctx, prior))
        var proposals = 0
        val events = mutableListOf<AgentTraceEvent>()
        try {
            AgentOrchestrator(settings = settings(), context = ctx, resumedCheckpoint = prior,
                observer = ScreenObserver { screen(setOf(20)) },
                customDecider = { proposals++; """{"action":"ui_click","target":"#19"}""" },
                verifiedPerformer = { _, _ -> error("Rejected target must not dispatch") },
                settleDelayMs = 0L
            ).run(goal) { events.add(it) }
            check(proposals == 2 && events.none { it is AgentTraceEvent.Acted || it is AgentTraceEvent.Finished })
            check((events.last() as AgentTraceEvent.Failed).message.contains("Review the phone and saved task"))
            check(prior.isSameCheckpoint(TaskStateStore.load(ctx)))
            Log.i("NoProgressQA", "NO_PROGRESS_RESUMED_ORIGINAL_RETAINED")
        } finally {
            check(TaskStateStore.retireIfCurrent(ctx, prior))
        }
    }
}
