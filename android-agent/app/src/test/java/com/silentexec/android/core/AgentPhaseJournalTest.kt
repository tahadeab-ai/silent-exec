package com.silentexec.android.core

import org.junit.Assert.*
import org.junit.Test

class AgentPhaseJournalTest {
    private val record = AgentPhaseRecord(AgentPhase.INFERENCE, AgentRuntimeKind.GGUF, 100_000L)

    @Test fun currentMarkerIsNeverAttributedToPreviousExit() {
        val rendered = formatAgentPhaseRecord(record, true, 120_000L, 130_000L)!!
        assertTrue(rendered.contains("INFERENCE / GGUF"))
        assertTrue(rendered.contains("current run"))
        assertFalse(rendered.contains("before previous process exit"))
    }

    @Test fun correlatedPreviousMarkerDoesNotClaimCause() {
        val rendered = formatAgentPhaseRecord(record, false, 120_000L, 130_000L)!!
        assertTrue(rendered.contains("before previous process exit"))
        assertTrue(rendered.contains("not proof of cause"))
    }

    @Test fun missingEarlierOrOldExitDoesNotCorrelateMarker() {
        listOf(null, 99_999L, 2_000_000L).forEach { exit ->
            val rendered = formatAgentPhaseRecord(record, false, exit, 3_000_000L)!!
            assertTrue(rendered.contains("possibly stale"))
        }
    }

    @Test fun invalidTimestampsNeverEnterReport() {
        assertNull(formatAgentPhaseRecord(record.copy(timestampMs = 0L), false, null, 130_000L))
        assertNull(formatAgentPhaseRecord(record.copy(timestampMs = 130_001L), false, null, 130_000L))
    }
}
