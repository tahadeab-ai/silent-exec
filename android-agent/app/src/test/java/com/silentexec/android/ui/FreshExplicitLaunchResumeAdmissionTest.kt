package com.silentexec.android.ui

import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskRouteProvenance
import com.silentexec.android.core.explicitAppLaunchReviewCheckpoint
import com.silentexec.android.ui.screens.checkpointReviewOnlyNotice
import org.junit.Assert.*
import org.junit.Test

class FreshExplicitLaunchResumeAdmissionTest {
    private val unknownGoal = "open Notes"

    private fun gate(
        goal: String = unknownGoal,
        source: InferenceSource = InferenceSource.OFFLINE,
        mode: ExecutionMode = ExecutionMode.INTERACTIVE,
        resumed: PersistedTaskState? = null,
        existingTypedRoute: Boolean = false
    ) = shouldUseFreshExplicitLocalLaunchAdmission(goal, source, mode, resumed, existingTypedRoute)

    private fun legacy(goal: String = unknownGoal, modelFree: Boolean = false) =
        PersistedTaskState(goal = goal, workingMemory = AgentWorkingMemory(goal = goal, maxSteps = 3),
            modelFree = modelFree, routeProvenance = TaskRouteProvenance.LEGACY)

    @Test fun ordinaryLegacyExplicitLookingResumeKeepsOriginalGenericAdmission() {
        val checkpoint = legacy()
        assertFalse(checkpoint.modelFree)
        assertNull(checkpointReviewOnlyNotice(checkpoint, false))
        assertNull(checkpointReviewOnlyNotice(checkpoint, true))
        assertTrue("Fresh input of the same shape must use new confirmation", gate())
        assertFalse("Authenticated ordinary Resume must not enter fresh composer-only confirmation",
            gate(resumed = checkpoint))
        assertFalse(gate(mode = ExecutionMode.SILENT, resumed = checkpoint))
    }

    @Test fun reviewOnlyAndUnknownModelFreeResumeCannotEnterFreshLauncherPath() {
        val reviewOnly = explicitAppLaunchReviewCheckpoint()
        assertTrue(reviewOnly.isExplicitAppLaunchReviewOnly())
        assertNotNull(checkpointReviewOnlyNotice(reviewOnly, false))
        assertNotNull(checkpointReviewOnlyNotice(reviewOnly, true))
        assertFalse(gate(goal = reviewOnly.goal, resumed = reviewOnly))
        // The following is still subject to the existing model-free Resume
        // guard in Main and Orchestrator, not a generic inference fallback.
        val oldModelFree = legacy(modelFree = true)
        assertTrue(oldModelFree.modelFree)
        assertFalse(gate(resumed = oldModelFree))
    }

    @Test fun knownRoutesCompoundRemoteAndPreviewAreNotNewLauncherAdmission() {
        assertFalse(gate(goal = "Open Settings"))
        assertFalse(gate(goal = "open YouTube"))
        assertFalse(gate(goal = "open WhatsApp and search for Fixture"))
        assertFalse(gate(goal = "open YouTube and search for llms and open First video"))
        assertFalse(gate(existingTypedRoute = true))
        assertFalse(gate(source = InferenceSource.LAN_BRIDGE))
        assertFalse(gate(source = InferenceSource.OPENAI_COMPAT))
        assertFalse(gate(mode = ExecutionMode.DRY_RUN))
        // Offline SILENT and unapproved fresh non-composer calls are still
        // intercepted rather than falling into generic model routing.
        assertTrue(gate(mode = ExecutionMode.SILENT))
    }
}
