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
