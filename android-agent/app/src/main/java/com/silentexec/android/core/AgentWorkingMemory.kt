package com.silentexec.android.core

import kotlinx.serialization.Serializable

@Serializable
enum class WorkingStepStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    FAILED
}

@Serializable
data class WorkingPlanStep(
    val id: String,
    val description: String,
    val status: WorkingStepStatus = WorkingStepStatus.PENDING
)

/**
 * Persistent structured working memory (`todo` + `scratchpad`) for long-horizon
 * multi-step tasks up to 25 steps without overflowing context.
 */
@Serializable
data class AgentWorkingMemory(
    val goal: String,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val planSteps: MutableList<WorkingPlanStep> = mutableListOf(),
    val scratchpad: MutableMap<String, String> = linkedMapOf()
) {
    companion object {
        const val DEFAULT_MAX_STEPS = 25
    }

    fun setPlan(descriptions: List<String>) {
        planSteps.clear()
        descriptions.forEachIndexed { idx, desc ->
            planSteps.add(
                WorkingPlanStep(
                    id = "step_${idx + 1}",
                    description = desc.trim(),
                    status = WorkingStepStatus.PENDING
                )
            )
        }
    }

    fun markStepStatus(indexZeroBased: Int, status: WorkingStepStatus) {
        if (indexZeroBased in planSteps.indices) {
            planSteps[indexZeroBased] = planSteps[indexZeroBased].copy(status = status)
        }
    }

    fun markNextPendingInProgress(): Int? {
        val idx = planSteps.indexOfFirst { it.status == WorkingStepStatus.PENDING }
        if (idx >= 0) {
            planSteps[idx] = planSteps[idx].copy(status = WorkingStepStatus.IN_PROGRESS)
            return idx
        }
        return null
    }

    fun markActiveCompleted() {
        val activeIdx = planSteps.indexOfFirst { it.status == WorkingStepStatus.IN_PROGRESS }
        if (activeIdx >= 0) {
            planSteps[activeIdx] = planSteps[activeIdx].copy(status = WorkingStepStatus.COMPLETED)
        } else {
            val pendingIdx = planSteps.indexOfFirst { it.status == WorkingStepStatus.PENDING }
            if (pendingIdx >= 0) {
                planSteps[pendingIdx] = planSteps[pendingIdx].copy(status = WorkingStepStatus.COMPLETED)
            }
        }
    }

    fun completedCount(): Int = planSteps.count { it.status == WorkingStepStatus.COMPLETED }

    fun isAllCompleted(): Boolean =
        planSteps.isNotEmpty() && planSteps.all { it.status == WorkingStepStatus.COMPLETED }

    fun putFact(key: String, value: String) {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isNotEmpty() && cleanVal.isNotEmpty()) {
            scratchpad[cleanKey] = cleanVal.take(160)
            while (scratchpad.size > 12) {
                val oldestKey = scratchpad.keys.firstOrNull() ?: break
                scratchpad.remove(oldestKey)
            }
        }
    }

    fun formatForPrompt(): String = buildString {
        if (planSteps.isNotEmpty()) {
            append("Working Plan (${completedCount()}/${planSteps.size} done):\n")
            planSteps.forEachIndexed { idx, step ->
                val marker = when (step.status) {
                    WorkingStepStatus.COMPLETED -> "[x]"
                    WorkingStepStatus.IN_PROGRESS -> "[>]"
                    WorkingStepStatus.FAILED -> "[!]"
                    WorkingStepStatus.PENDING -> "[ ]"
                }
                append("$marker ${idx + 1}. ${step.description}\n")
            }
        }
        if (scratchpad.isNotEmpty()) {
            append("Scratchpad:\n")
            scratchpad.forEach { (k, v) ->
                append("- $k: $v\n")
            }
        }
    }.trim()
}
