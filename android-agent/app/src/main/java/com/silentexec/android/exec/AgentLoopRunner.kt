package com.silentexec.android.exec

import android.content.Context
import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.SafetyDecision
import com.silentexec.android.core.SafetyGate
import com.silentexec.android.net.LanBridgeClient
import com.silentexec.android.nlp.CloudApiClient
import com.silentexec.android.nlp.ModelRuntimeEngine
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PlanOrAction
import com.silentexec.android.nlp.PromptFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

sealed class AgentStepUpdate {
    data class Understanding(val goal: String) : AgentStepUpdate()
    data class FastRuleMatched(val command: ActionCommand) : AgentStepUpdate()
    data class PlanResolved(val totalSteps: Int, val steps: List<ActionCommand>) : AgentStepUpdate()
    data class StepStarted(val stepIndex: Int, val totalSteps: Int, val command: ActionCommand) : AgentStepUpdate()
    data class AwaitingConfirmation(
        val stepIndex: Int,
        val totalSteps: Int,
        val command: ActionCommand,
        val reason: String
    ) : AgentStepUpdate()
    data class StepCompleted(val stepIndex: Int, val totalSteps: Int, val details: String) : AgentStepUpdate()
    data class StepSkipped(val stepIndex: Int, val totalSteps: Int) : AgentStepUpdate()
    data class StepFailed(val stepIndex: Int, val totalSteps: Int, val error: String) : AgentStepUpdate()
    data class DryRunValidated(
        val stepIndex: Int,
        val totalSteps: Int,
        val command: ActionCommand,
        val note: String
    ) : AgentStepUpdate()
    data class AllCompleted(val totalSteps: Int) : AgentStepUpdate()
    data class Aborted(val reason: String) : AgentStepUpdate()
    data class ModelTip(val message: String) : AgentStepUpdate()
    data class TakeOverRequired(val request: TakeOverRequest) : AgentStepUpdate()
}

enum class StepDecision {
    RUN,
    SKIP,
    STOP
}

/**
 * Legacy compatibility facade that routes all execution through the single unified [AgentOrchestrator].
 * Contains zero duplicate loop logic.
 */
class AgentLoopRunner(
    private val executor: AndroidActionExecutor,
    private val settings: AppSettings,
    private val llamaEngine: OnDeviceLlamaEngine? = null,
    private val bridgeClient: LanBridgeClient? = null,
    private val cloudApiClient: CloudApiClient? = null,
    private val stepDelayMs: Long = 600L,
    private val uiObserver: (() -> List<String>)? = null,
    private val decider: ((prompt: String) -> String)? = null,
    private val appContext: Context? = null,
    private val maxSteps: Int = AgentWorkingMemory.DEFAULT_MAX_STEPS,
    private val runtimeEngine: ModelRuntimeEngine? = null
) {
    @Volatile
    private var isCancelled: Boolean = false

    @Volatile
    private var orchestrator: AgentOrchestrator? = null

    fun cancel() {
        isCancelled = true
        orchestrator?.cancel()
        llamaEngine?.cancel()
    }

    fun isExecutionCancelled(): Boolean = isCancelled

    fun run(
        userGoal: String,
        onUpdate: (AgentStepUpdate) -> Unit,
        onConfirmStep: ((step: ActionCommand, index: Int, total: Int, callback: (StepDecision) -> Unit) -> Unit)? = null,
        resumedState: PersistedTaskState? = null
    ) {
        isCancelled = false
        val cleanGoal = (resumedState?.goal ?: userGoal).trim()
        if (cleanGoal.isEmpty()) return

        onUpdate(AgentStepUpdate.Understanding(cleanGoal))

        if (resumedState == null) {
            val directPlanOrAction = runCatching {
                PromptFormatter.parsePlanOrSingleAction(cleanGoal)
            }.getOrNull()
            if (directPlanOrAction != null) {
                val steps = when (directPlanOrAction) {
                    is PlanOrAction.Plan -> directPlanOrAction.multiStepPlan.steps
                    is PlanOrAction.Action -> listOf(directPlanOrAction.actionCommand)
                }
                executeDirectSteps(steps, onUpdate, onConfirmStep)
                return
            }
        }

        val observer = if (uiObserver != null) {
            ScreenObserver {
                val elements = uiObserver.invoke().take(TreeCompressor.MAX_AGENT_ELEMENTS)
                ScreenObservation(packageName = "", elements = elements)
            }
        } else {
            AgentOrchestrator.defaultObserver()
        }

        val engine = AgentOrchestrator(
            settings = settings,
            observer = observer,
            verifiedPerformer = { cmd, _ ->
                if (settings.executionMode == ExecutionMode.DRY_RUN) {
                    ActionExecutionResult.Success("Dry-run validated: ${cmd.action.wireName}", verified = true)
                } else {
                    executor.executeVerified(cmd, confirmed = true)
                }
            },
            llamaEngine = llamaEngine,
            bridgeClient = bridgeClient,
            cloudApiClient = cloudApiClient,
            customDecider = decider,
            maxSteps = maxSteps,
            settleDelayMs = stepDelayMs,
            runtimeEngine = runtimeEngine
        )
        orchestrator = engine

        var completedCount = 0
        engine.run(cleanGoal) { event ->
            when (event) {
                is AgentTraceEvent.Reasoned -> {
                    if (event.command.action != ActionType.DONE) {
                        onUpdate(AgentStepUpdate.StepStarted(event.step, maxSteps, event.command))
                        if (settings.executionMode == ExecutionMode.DRY_RUN) {
                            onUpdate(
                                AgentStepUpdate.DryRunValidated(
                                    event.step,
                                    maxSteps,
                                    event.command,
                                    "Dry-run validated: ${event.command.action.wireName}"
                                )
                            )
                        }
                    }
                }
                is AgentTraceEvent.ConfirmRequired -> {
                    if (onConfirmStep != null) {
                        onUpdate(
                            AgentStepUpdate.AwaitingConfirmation(
                                event.step,
                                maxSteps,
                                event.command,
                                event.reason
                            )
                        )
                        onConfirmStep(event.command, event.step, maxSteps) { decision ->
                            when (decision) {
                                StepDecision.RUN -> event.respond(true)
                                StepDecision.SKIP -> {
                                    onUpdate(AgentStepUpdate.StepSkipped(event.step, maxSteps))
                                    event.respond(false)
                                }
                                StepDecision.STOP -> {
                                    onUpdate(AgentStepUpdate.Aborted("Stopped by user at step ${event.step}"))
                                    event.respond(false)
                                }
                            }
                        }
                    } else {
                        event.respond(true)
                    }
                }
                is AgentTraceEvent.Acted -> {
                    if (event.result.success) {
                        completedCount++
                        onUpdate(AgentStepUpdate.StepCompleted(event.step, maxSteps, event.result.message))
                    } else {
                        onUpdate(AgentStepUpdate.StepFailed(event.step, maxSteps, event.result.message))
                    }
                }
                is AgentTraceEvent.Finished -> onUpdate(AgentStepUpdate.AllCompleted(completedCount))
                is AgentTraceEvent.Failed -> onUpdate(AgentStepUpdate.Aborted(event.message))
                is AgentTraceEvent.Cancelled -> onUpdate(AgentStepUpdate.Aborted("Cancelled by user"))
                else -> Unit
            }
        }
    }

    private fun executeDirectSteps(
        steps: List<ActionCommand>,
        onUpdate: (AgentStepUpdate) -> Unit,
        onConfirmStep: ((step: ActionCommand, index: Int, total: Int, callback: (StepDecision) -> Unit) -> Unit)?
    ) {
        onUpdate(AgentStepUpdate.PlanResolved(steps.size, steps))
        for ((idx, cmd) in steps.withIndex()) {
            if (isCancelled) {
                onUpdate(AgentStepUpdate.Aborted("Cancelled by user"))
                return
            }
            val stepNum = idx + 1
            when (val decision = SafetyGate.evaluate(cmd)) {
                is SafetyDecision.Block -> {
                    onUpdate(AgentStepUpdate.StepFailed(stepNum, steps.size, "Blocked: ${decision.reason}"))
                    onUpdate(AgentStepUpdate.Aborted(decision.reason))
                    return
                }
                is SafetyDecision.RequireConfirm -> {
                    if (settings.executionMode == ExecutionMode.DRY_RUN) {
                        onUpdate(AgentStepUpdate.DryRunValidated(stepNum, steps.size, cmd, "Dry-run validated (Tier 2: ${decision.reason})"))
                        continue
                    }
                    if (onConfirmStep != null) {
                        val latch = CountDownLatch(1)
                        var dec = StepDecision.STOP
                        onUpdate(AgentStepUpdate.AwaitingConfirmation(stepNum, steps.size, cmd, decision.reason))
                        onConfirmStep(cmd, stepNum, steps.size) { d ->
                            dec = d
                            latch.countDown()
                        }
                        latch.await(120, TimeUnit.SECONDS)
                        when (dec) {
                            StepDecision.RUN -> Unit
                            StepDecision.SKIP -> {
                                onUpdate(AgentStepUpdate.StepSkipped(stepNum, steps.size))
                                continue
                            }
                            StepDecision.STOP -> {
                                onUpdate(AgentStepUpdate.Aborted("Stopped by user at step $stepNum"))
                                return
                            }
                        }
                    }
                }
                is SafetyDecision.AllowSilent -> {
                    if (settings.executionMode == ExecutionMode.DRY_RUN) {
                        onUpdate(AgentStepUpdate.DryRunValidated(stepNum, steps.size, cmd, "Dry-run validated (Tier 1: AllowSilent)"))
                        continue
                    }
                    if (settings.executionMode == ExecutionMode.INTERACTIVE && onConfirmStep != null) {
                        val latch = CountDownLatch(1)
                        var dec = StepDecision.STOP
                        onUpdate(AgentStepUpdate.AwaitingConfirmation(stepNum, steps.size, cmd, "Interactive mode confirmation"))
                        onConfirmStep(cmd, stepNum, steps.size) { d ->
                            dec = d
                            latch.countDown()
                        }
                        latch.await(120, TimeUnit.SECONDS)
                        when (dec) {
                            StepDecision.RUN -> Unit
                            StepDecision.SKIP -> {
                                onUpdate(AgentStepUpdate.StepSkipped(stepNum, steps.size))
                                continue
                            }
                            StepDecision.STOP -> {
                                onUpdate(AgentStepUpdate.Aborted("Stopped by user at step $stepNum"))
                                return
                            }
                        }
                    }
                }
            }
            if (settings.executionMode == ExecutionMode.DRY_RUN) {
                onUpdate(AgentStepUpdate.DryRunValidated(stepNum, steps.size, cmd, "Dry-run validated (Tier 1)"))
                continue
            }
            onUpdate(AgentStepUpdate.StepStarted(stepNum, steps.size, cmd))
            when (val res = executor.executeVerified(cmd, confirmed = true)) {
                is ActionExecutionResult.Success ->
                    onUpdate(AgentStepUpdate.StepCompleted(stepNum, steps.size, res.detail))
                is ActionExecutionResult.TargetNotFound ->
                    onUpdate(AgentStepUpdate.StepFailed(stepNum, steps.size, "TargetNotFound: ${res.target}"))
                is ActionExecutionResult.ExecutionFailed ->
                    onUpdate(AgentStepUpdate.StepFailed(stepNum, steps.size, res.reason))
                is ActionExecutionResult.VerificationFailed ->
                    onUpdate(AgentStepUpdate.StepFailed(stepNum, steps.size, res.reason))
                is ActionExecutionResult.Blocked ->
                    onUpdate(AgentStepUpdate.StepFailed(stepNum, steps.size, "Blocked: ${res.reason}"))
                is ActionExecutionResult.NotImplemented ->
                    onUpdate(AgentStepUpdate.StepFailed(stepNum, steps.size, "NotImplemented: ${res.reason}"))
            }
        }
        onUpdate(AgentStepUpdate.AllCompleted(steps.size))
    }

    companion object {
        fun isSameAppAsForeground(target: String?, foregroundPkg: String): Boolean {
            if (target.isNullOrBlank() || foregroundPkg.isBlank()) return false
            val cmd = ActionCommand(action = ActionType.OPEN_ANDROID_APP, target = target)
            return AgentOrchestrator.packageMatchesTarget(foregroundPkg, cmd)
        }
    }
}
