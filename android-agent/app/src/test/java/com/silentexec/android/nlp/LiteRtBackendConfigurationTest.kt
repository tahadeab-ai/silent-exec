package com.silentexec.android.nlp

import org.junit.Assert.*
import org.junit.Test

class LiteRtBackendConfigurationTest {
    @Test fun successfulCpuAndGpuConfigurationsAreNotFallbacks() {
        for (requested in LiteRtBackendConfiguration.entries) {
            val result = initializeLiteRtBackendConfiguration(
                requested, { error("No cleanup gate needed") }, { error("Unexpected fallback") }
            ) { configuration -> configuration.name }
            assertEquals(requested.name, result)
            val observation = LiteRtBackendConfigurationObservation(requested, requested)
            assertEquals(requested, observation.requested)
            assertEquals(requested, observation.initialized)
            assertFalse(observation.fellBack)
        }
    }

    @Test fun failedGpuThenCpuSuccessReportsBothConfigurations() {
        val calls = mutableListOf<LiteRtBackendConfiguration>()
        var fallbackAttempts = 0
        val result = initializeLiteRtBackendConfiguration(
            LiteRtBackendConfiguration.GPU, { true }, { fallbackAttempts++ }
        ) { configuration ->
            calls += configuration
            if (configuration == LiteRtBackendConfiguration.GPU) error("synthetic init failure")
            "cpu engine"
        }
        assertEquals(listOf(LiteRtBackendConfiguration.GPU, LiteRtBackendConfiguration.CPU), calls)
        assertEquals(1, fallbackAttempts)
        assertEquals("cpu engine", result)
        val observation = LiteRtBackendConfigurationObservation(calls.first(), calls.last())
        assertEquals(LiteRtBackendConfiguration.GPU, observation.requested)
        assertEquals(LiteRtBackendConfiguration.CPU, observation.initialized)
        assertTrue(observation.fellBack)
    }

    @Test fun uncertaintyOrCpuFailureDoesNotRetryAndReturnsNoObservation() {
        for (requested in LiteRtBackendConfiguration.entries) {
            var calls = 0
            var fallbackAttempts = 0
            val failure = IllegalStateException("synthetic init failure")
            val result = runCatching {
                initializeLiteRtBackendConfiguration(requested, { false }, { fallbackAttempts++ }) {
                    calls++
                    throw failure
                }
            }
            assertSame(failure, result.exceptionOrNull())
            assertEquals(1, calls)
            assertEquals(0, fallbackAttempts)
        }
    }

    @Test fun failedCpuNeverRetriesEvenWhenFallbackGateWouldAllowIt() {
        var calls = 0
        var gateChecks = 0
        val failure = IllegalStateException("synthetic CPU failure")
        val result = runCatching {
            initializeLiteRtBackendConfiguration(
                LiteRtBackendConfiguration.CPU,
                { gateChecks++; true },
                { error("CPU failure must not retry") }
            ) {
                calls++
                throw failure
            }
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(1, calls)
        assertEquals(0, gateChecks)
    }

    @Test fun failedFallbackReturnsNoSuccessfulObservation() {
        var calls = 0
        val cpuFailure = IllegalStateException("synthetic CPU failure")
        val result = runCatching {
            initializeLiteRtBackendConfiguration(
                LiteRtBackendConfiguration.GPU, { true }, {}
            ) {
                calls++
                if (it == LiteRtBackendConfiguration.CPU) throw cpuFailure
                error("synthetic GPU failure")
            }
        }
        assertSame(cpuFailure, result.exceptionOrNull())
        assertEquals(2, calls)
    }
}
