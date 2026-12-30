/* Derived from GoBal (79a256a615255cad87abc3f708f11bc2c51c0327); only immutable run/plan DTOs; storage not imported. Original MIT license retained in docs/third-party/gobal-LICENSE.md. */
package com.danielealbano.androidremotecontrolmcp.services.agent

import kotlinx.serialization.Serializable

/** How a phone task stands. */
@Serializable
enum class RunStatus {
    RUNNING,

    /** Waiting for the user to allow working in an app. */
    WAITING_APPROVAL,
    DONE,
    FAILED,

    /** The user stopped it. */
    STOPPED,

    /** A person has to continue: login, captcha, payment, or the user took over. */
    HANDED_OVER,
    ;

    val finished: Boolean get() = this != RUNNING && this != WAITING_APPROVAL
}

/** One thing the agent did. */
@Serializable
data class AgentStep(
    /** "点「搜索」" */
    val label: String,
    val ok: Boolean = true,
)

/** How a step of the task's plan stands. */
@Serializable
enum class PlanState { TODO, NOW, DONE }

/** A step of the task's plan as its record shows it; [outcome] is what it achieved once done. */
@Serializable
data class PlanItem(
    val text: String,
    val state: PlanState = PlanState.TODO,
    val outcome: String = "",
    /** Finished under a plan that was changed afterwards. */
    val earlier: Boolean = false,
)

/** A place of the task's map as its record shows it: how deep it sits, how it stands, what was noted there. */
@Serializable
data class TreeLine(
    val depth: Int,
    val name: String,
    val mark: String = "",
    val facts: List<String> = emptyList(),
)

