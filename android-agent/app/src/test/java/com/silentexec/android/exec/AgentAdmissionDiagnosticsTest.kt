package com.silentexec.android.exec

import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAdmissionDiagnosticsTest {
    private val configuration = AgentAdmissionDiagnostics.Configuration(
        InferenceSource.OFFLINE, ExecutionMode.INTERACTIVE, fastPath = true, serviceConnected = false
    )

    @Test fun currentConfigurationIsExplicitlyNotAHistoricalRun() {
        assertEquals(
            "Current Agent configuration: source=OFFLINE mode=INTERACTIVE fast_path=true service_connected=false",
            AgentAdmissionDiagnostics.current(configuration)
        )
    }

    @Test fun routeKeepsItsOwnImmutableFlagsAfterSettingsChange() {
        val original = AgentAdmissionDiagnostics.route(configuration, AgentAdmissionDiagnostics.Route.GENERIC, resumed = false)
        val changed = AgentAdmissionDiagnostics.current(configuration.copy(
            mode = ExecutionMode.DRY_RUN, fastPath = false, serviceConnected = true
        ))
        assertEquals("route=GENERIC resumed=false source=OFFLINE mode=INTERACTIVE fast_path=true service_connected=false", original)
        assertEquals("Current Agent configuration: source=OFFLINE mode=DRY_RUN fast_path=false service_connected=true", changed)
        assertFalse(original.contains("DRY_RUN"))
    }

    @Test fun allDenialsAndObserverOutcomesUseFixedEnumTokensOnly() {
        val field = Regex("[A-Z_]+")
        for (reason in AgentAdmissionDiagnostics.Denial.entries) {
            assertTrue(field.matches(reason.name))
            assertEquals("denial=${reason.name}", AgentAdmissionDiagnostics.denied(reason))
        }
        for (observer in AgentAdmissionDiagnostics.Observer.entries) {
            for (result in AgentAdmissionDiagnostics.Observation.entries) {
                assertTrue(field.matches(result.name))
                assertEquals("observer=${observer.name} result=${result.name}", AgentAdmissionDiagnostics.observed(observer, result))
            }
        }
        for (route in AgentAdmissionDiagnostics.Route.entries) {
            assertEquals("route=${route.name} resumed=true source=OFFLINE mode=INTERACTIVE fast_path=true service_connected=false",
                AgentAdmissionDiagnostics.route(configuration, route, resumed = true))
        }
    }

    @Test fun identityReadyDoesNotImplySearchOrActionCompletion() {
        assertEquals("observer=STRICT_LAUNCH result=IDENTITY_READY",
            AgentAdmissionDiagnostics.observed(AgentAdmissionDiagnostics.Observer.STRICT_LAUNCH, AgentAdmissionDiagnostics.Observation.IDENTITY_READY))
        assertEquals("observer=GENERIC result=FALLBACK_UNINDEXED",
            AgentAdmissionDiagnostics.observed(AgentAdmissionDiagnostics.Observer.GENERIC, AgentAdmissionDiagnostics.Observation.FALLBACK_UNINDEXED))
    }

    @Test fun genericResultDoesNotGuessWhyAWindowWasUnavailable() {
        val observation = AgentAdmissionDiagnostics.Observation.SERVICE_DISCONNECTED
        assertEquals(observation, AgentAdmissionDiagnostics.genericObservation(true, false, false, false))
        assertEquals(AgentAdmissionDiagnostics.Observation.NO_ELIGIBLE_OBSERVATION,
            AgentAdmissionDiagnostics.genericObservation(false, false, false, false))
        assertEquals(AgentAdmissionDiagnostics.Observation.EMPTY_TREE,
            AgentAdmissionDiagnostics.genericObservation(false, true, false, true))
        assertEquals(AgentAdmissionDiagnostics.Observation.FALLBACK_UNINDEXED,
            AgentAdmissionDiagnostics.genericObservation(false, true, true, false))
        assertEquals(AgentAdmissionDiagnostics.Observation.INDEXED_READY,
            AgentAdmissionDiagnostics.genericObservation(false, true, true, true))
    }

    @Test fun genericPlanningDetailUsesOnlyClosedPhaseAndOutcomeTokens() {
        for (phase in AgentAdmissionDiagnostics.GenericPlanningPhase.entries) {
            for (root in AgentAdmissionDiagnostics.GenericRootSelection.entries) {
                for (revalidation in AgentAdmissionDiagnostics.GenericRootSelection.entries) {
                    for (result in AgentAdmissionDiagnostics.GenericPlanningResult.entries) {
                        assertEquals(
                            "observer=GENERIC phase=${phase.name} root=${root.name} revalidation=${revalidation.name} planning=${result.name}",
                            AgentAdmissionDiagnostics.genericPlanning(phase, root, revalidation, result)
                        )
                    }
                }
            }
        }
    }

    @Test fun fallbackAndWaitDetailsDoNotMisrepresentReturnedDataAsTaskCompletion() {
        assertEquals(
            "observer=GENERIC phase=AFTER_POLL root=APPLICATION_WINDOW_FALLBACK revalidation=NOT_REACHED planning=INVALID_WINDOW_ID",
            AgentAdmissionDiagnostics.genericPlanning(
                AgentAdmissionDiagnostics.GenericPlanningPhase.AFTER_POLL,
                AgentAdmissionDiagnostics.GenericRootSelection.APPLICATION_WINDOW_FALLBACK,
                AgentAdmissionDiagnostics.GenericRootSelection.NOT_REACHED,
                AgentAdmissionDiagnostics.GenericPlanningResult.INVALID_WINDOW_ID
            )
        )
        // The final sample may be nonempty even when the existing wait ran
        // out of budget. Its outcome must not imply a verified action.
        for (result in AgentAdmissionDiagnostics.GenericPollResult.entries) {
            for (identity in listOf(false, true)) {
                for (elements in listOf(false, true)) {
                    assertEquals(
                        "observer=GENERIC phase=POLL poll=${result.name} returned_identity=$identity returned_elements=$elements",
                        AgentAdmissionDiagnostics.genericPoll(result, identity, elements)
                    )
                }
            }
        }
    }

    @Test fun genericDetailSinksAreBestEffortOneEventEach() {
        val events = mutableListOf<String>()
        AgentAdmissionDiagnostics.recordGenericPlanning(
            AgentAdmissionDiagnostics.GenericPlanningPhase.INITIAL,
            AgentAdmissionDiagnostics.GenericRootSelection.SELF_ROOT_REJECTED,
            AgentAdmissionDiagnostics.GenericRootSelection.NOT_REACHED,
            AgentAdmissionDiagnostics.GenericPlanningResult.INITIAL_ROOT_UNAVAILABLE
        ) { events.add(it) }
        assertEquals(listOf(
            "observer=GENERIC phase=INITIAL root=SELF_ROOT_REJECTED revalidation=NOT_REACHED planning=INITIAL_ROOT_UNAVAILABLE"
        ), events)
        var attempts = 0
        AgentAdmissionDiagnostics.recordGenericPoll(
            AgentAdmissionDiagnostics.GenericPollResult.INTERRUPTED, true, false
        ) {
            attempts++
            error("private diagnostic sink failure")
        }
        AgentAdmissionDiagnostics.recordGenericPlanning(
            AgentAdmissionDiagnostics.GenericPlanningPhase.AFTER_POLL,
            AgentAdmissionDiagnostics.GenericRootSelection.NOT_REACHED,
            AgentAdmissionDiagnostics.GenericRootSelection.NOT_REACHED,
            AgentAdmissionDiagnostics.GenericPlanningResult.OBSERVATION_ERROR
        ) {
            attempts++
            error("private diagnostic sink failure")
        }
        assertEquals(2, attempts)
        assertEquals(1, events.size)
    }

    @Test fun observerDiagnosticIsOneEnumOnlyEventAndSinkFailureIsNonfatal() {
        val events = mutableListOf<String>()
        AgentAdmissionDiagnostics.recordObserved(AgentAdmissionDiagnostics.Observer.STRICT_SEARCH,
            AgentAdmissionDiagnostics.Observation.SEARCH_TARGET_AMBIGUOUS) { events.add(it) }
        assertEquals(listOf("observer=STRICT_SEARCH result=SEARCH_TARGET_AMBIGUOUS"), events)
        var attempts = 0
        AgentAdmissionDiagnostics.recordObserved(AgentAdmissionDiagnostics.Observer.STRICT_LAUNCH,
            AgentAdmissionDiagnostics.Observation.ROOT_UNAVAILABLE) {
            attempts++
            error("private diagnostic sink exception")
        }
        assertEquals(1, attempts)
        assertEquals(1, events.size)
    }
}
