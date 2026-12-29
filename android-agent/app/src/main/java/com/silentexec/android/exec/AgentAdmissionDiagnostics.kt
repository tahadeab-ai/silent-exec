package com.silentexec.android.exec

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource

/**
 * Redacted Agent admission metadata. Inputs are closed enums and booleans only.
 * Never put a goal, model output, screen content, package, node/window ID,
 * filename, exception, or localized error text into these events.
 */
internal object AgentAdmissionDiagnostics {
    enum class Route {
        GENERIC, EXACT_LAUNCH, DETERMINISTIC_SEARCH, ONE_SHOT_SEARCH, UNAVAILABLE
    }

    enum class Denial {
        FAST_PATH_DISABLED, OFFLINE_REQUIRED, INTERACTIVE_REQUIRED, FRESH_TASK_REQUIRED,
        SAVED_TASK_REVIEW_REQUIRED, SERVICE_DISCONNECTED, PREPARATION_FAILED,
        PREPARATION_TIMED_OUT, OBSERVATION_UNAVAILABLE
    }

    enum class Observer {
        GENERIC, STRICT_LAUNCH, STRICT_SEARCH
    }

    enum class Observation {
        SERVICE_DISCONNECTED, ROOT_UNAVAILABLE, NON_APPLICATION_WINDOW, INACTIVE_WINDOW,
        EMPTY_ROOT, SELF_WINDOW, SENSITIVE_OR_PASSWORD, TREE_LIMIT, WINDOW_CHANGED,
        EMPTY_TREE, INDEXED_READY, FALLBACK_UNINDEXED, IDENTITY_READY, SEARCH_READY,
        OBSERVATION_ERROR, WINDOW_UNAVAILABLE, PACKAGE_IDENTITY_UNAVAILABLE,
        WINDOW_IDENTITY_MISMATCH, NODE_IDENTITY_MISMATCH, SEARCH_TARGET_UNUSABLE,
        SEARCH_TARGET_AMBIGUOUS, NO_ELIGIBLE_OBSERVATION
    }

    /** Generic resolver provenance, not proof of a safe/active execution target. */
    enum class GenericRootSelection {
        NOT_REACHED, ACTIVE_APPLICATION, APPLICATION_WINDOW_FALLBACK,
        ACTIVE_ROOT_FALLBACK, ACTIVE_ROOT_UNAVAILABLE, SELF_ROOT_REJECTED
    }

    enum class GenericPlanningPhase { INITIAL, AFTER_POLL }

    enum class GenericPlanningResult {
        INITIAL_ROOT_UNAVAILABLE, PACKAGE_IDENTITY_UNAVAILABLE, INVALID_WINDOW_ID,
        SELF_PACKAGE, TREE_LIMIT, REVALIDATION_ROOT_UNAVAILABLE, WINDOW_ID_CHANGED,
        PACKAGE_CHANGED, ORIENTATION_CHANGED,
        EMPTY_TREE, OBSERVATION_ERROR, READY
    }

    /** The poll outcome and the returned data are deliberately separate. */
    enum class GenericPollResult { READY, WAIT_LIMIT_REACHED, CANCELLED, INTERRUPTED }

    data class Configuration(
        val source: InferenceSource,
        val mode: ExecutionMode,
        val fastPath: Boolean,
        val serviceConnected: Boolean
    ) {
        internal fun fields(): String =
            "source=${source.name} mode=${mode.name} fast_path=$fastPath service_connected=$serviceConnected"
    }

    /** A current settings snapshot is not evidence of the historical request. */
    fun current(configuration: Configuration): String =
        "Current Agent configuration: ${configuration.fields()}"

    /** Call once for the route actually selected, before any worker starts. */
    fun route(configuration: Configuration, route: Route, resumed: Boolean): String =
        "route=${route.name} resumed=$resumed ${configuration.fields()}"

    /** Called only at the branch which has just refused admission. */
    fun denied(reason: Denial): String = "denial=${reason.name}"

    /**
     * Called at an existing observer result, not by launching a second observation.
     * Identity ready does not mean that a search or task completed.
     */
    fun observed(observer: Observer, result: Observation): String =
        "observer=${observer.name} result=${result.name}"

    /** The generic resolver does not report individual root rejection reasons. */
    fun genericObservation(
        noService: Boolean,
        hasIdentity: Boolean,
        hasElements: Boolean,
        indexed: Boolean
    ): Observation = when {
        noService -> Observation.SERVICE_DISCONNECTED
        !hasIdentity -> Observation.NO_ELIGIBLE_OBSERVATION
        !hasElements -> Observation.EMPTY_TREE
        indexed -> Observation.INDEXED_READY
        else -> Observation.FALLBACK_UNINDEXED
    }

    /** One bounded, closed-token detail at the existing failed planning result, never a new observation. */
    fun genericPlanning(
        phase: GenericPlanningPhase,
        rootSelection: GenericRootSelection,
        revalidationSelection: GenericRootSelection,
        result: GenericPlanningResult
    ): String = "observer=GENERIC phase=${phase.name} root=${rootSelection.name}" +
        " revalidation=${revalidationSelection.name} planning=${result.name}"

    fun genericPoll(result: GenericPollResult, returnedIdentity: Boolean, returnedElements: Boolean): String =
        "observer=GENERIC phase=POLL poll=${result.name} returned_identity=$returnedIdentity returned_elements=$returnedElements"

    fun recordGenericPlanning(
        phase: GenericPlanningPhase,
        rootSelection: GenericRootSelection,
        revalidationSelection: GenericRootSelection,
        result: GenericPlanningResult,
        sink: (String) -> Unit
    ) {
        runCatching { sink(genericPlanning(phase, rootSelection, revalidationSelection, result)) }
    }

    fun recordGenericPoll(
        result: GenericPollResult,
        returnedIdentity: Boolean,
        returnedElements: Boolean,
        sink: (String) -> Unit
    ) {
        runCatching { sink(genericPoll(result, returnedIdentity, returnedElements)) }
    }

    /** Diagnostic delivery is best-effort and must never change observer authority or result. */
    fun recordObserved(observer: Observer, result: Observation, sink: (String) -> Unit) {
        runCatching { sink(observed(observer, result)) }
    }
}
