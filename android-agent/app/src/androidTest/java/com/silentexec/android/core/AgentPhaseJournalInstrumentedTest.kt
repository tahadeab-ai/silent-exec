package com.silentexec.android.core

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

/** Uses only the application-owned preference file in a disposable CI emulator. */
class AgentPhaseJournalInstrumentedTest {
    @Test fun markerPersistedAndOnlyCurrentOwnerCanRetireIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storage = context.getSharedPreferences("agent_phase_diagnostic", Context.MODE_PRIVATE)
        val first = AgentPhaseJournal.begin(context, AgentRuntimeKind.GGUF)
        var second: AgentPhaseJournal.Recorder? = null
        try {
            first.mark(AgentPhase.INFERENCE)
            assertEquals(setOf("phase", "runtime", "timestamp"), storage.all.keys)
            assertEquals("INFERENCE", storage.getString("phase", null))
            assertEquals("GGUF", storage.getString("runtime", null))
            val timestamp = storage.getLong("timestamp", 0L)
            assertTrue(timestamp > 0)
            first.mark(AgentPhase.INFERENCE)
            assertEquals(timestamp, storage.getLong("timestamp", 0L))
            assertTrue(AgentPhaseJournal.describe(context, null)!!.contains("current run"))
            second = AgentPhaseJournal.begin(context, AgentRuntimeKind.DETERMINISTIC)
            second.mark(AgentPhase.DISPATCH)
            first.mark(AgentPhase.VERIFYING)
            first.retire()
            assertEquals("DISPATCH", storage.getString("phase", null))
            assertEquals("DETERMINISTIC", storage.getString("runtime", null))
            second.retire()
            assertTrue(storage.all.isEmpty())
            assertNull(AgentPhaseJournal.describe(context, null))
        } finally {
            first.retire()
            second?.retire()
        }
    }
}
