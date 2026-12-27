package com.silentexec.android.ui

import com.silentexec.android.core.AgentPhase
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.ui.components.missionPhaseLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionPhaseLabelTest {
    @Test
    fun allActualPhasesHaveDistinctBilingualLabels() {
        for (arabic in listOf(false, true)) {
            val labels = AgentPhase.entries.map {
                missionPhaseLabel(it, false, ExecutionMode.INTERACTIVE, arabic)
            }
            assertTrue(labels.all { it.isNotBlank() })
            assertEquals(AgentPhase.entries.size, labels.distinct().size)
        }
        assertEquals("Working", missionPhaseLabel(null, false, ExecutionMode.INTERACTIVE, false))
        assertEquals("جارٍ العمل", missionPhaseLabel(null, false, ExecutionMode.INTERACTIVE, true))
    }

    @Test
    fun permissionCheckIsNotMisrepresentedAsAUserPrompt() {
        assertEquals("Checking permissions", missionPhaseLabel(AgentPhase.APPROVAL, false, ExecutionMode.INTERACTIVE, false))
        assertEquals("Waiting for your decision", missionPhaseLabel(AgentPhase.APPROVAL, true, ExecutionMode.INTERACTIVE, false))
        assertEquals("بانتظار قرارك", missionPhaseLabel(AgentPhase.APPROVAL, true, ExecutionMode.INTERACTIVE, true))
    }

    @Test
    fun previewNeverClaimsRealActionDispatch() {
        assertEquals("Previewing action", missionPhaseLabel(AgentPhase.DISPATCH, false, ExecutionMode.DRY_RUN, false))
        assertEquals("التحقق من المعاينة", missionPhaseLabel(AgentPhase.VERIFYING, false, ExecutionMode.DRY_RUN, true))
        assertEquals("Dispatching action", missionPhaseLabel(AgentPhase.DISPATCH, false, ExecutionMode.INTERACTIVE, false))
    }
}
