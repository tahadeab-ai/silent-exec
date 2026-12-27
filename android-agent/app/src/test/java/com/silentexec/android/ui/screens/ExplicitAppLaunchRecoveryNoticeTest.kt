package com.silentexec.android.ui.screens

import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskRouteProvenance
import org.junit.Assert.*
import org.junit.Test

class ExplicitAppLaunchRecoveryNoticeTest {
    private fun checkpoint(goal: String, modelFree: Boolean, provenance: TaskRouteProvenance) =
        PersistedTaskState(goal = goal, workingMemory = AgentWorkingMemory(goal = goal, maxSteps = 1),
            modelFree = modelFree, routeProvenance = provenance)

    @Test fun explicitLaunchProvenanceGetsReviewOnlyNoticeInBothLanguages() {
        val opaqueGoal = "Explicit app launch (review only)"
        val state = checkpoint(opaqueGoal, true, TaskRouteProvenance.EXPLICIT_APP_LAUNCH_REVIEW_ONLY)
        assertTrue(state.isExplicitAppLaunchReviewOnly())
        val en = checkNotNull(checkpointReviewOnlyNotice(state, false))
        val ar = checkNotNull(checkpointReviewOnlyNotice(state, true))
        assertTrue(en.contains("may have taken effect"))
        assertTrue(en.contains("neither replays nor undoes"))
        assertTrue(ar.contains("قد يكون"))
        assertTrue(ar.contains("لن يُعاد التنفيذ"))
        assertFalse(en.contains(opaqueGoal))
        assertFalse(ar.contains(opaqueGoal))
    }

    @Test fun legacySearchAndOrdinaryRecoveryNoticeBehaviorIsUnchanged() {
        for (ar in listOf(false, true)) {
            val search = "open YouTube and search for llms and open First video"
            val legacySearch = checkpoint(search, true, TaskRouteProvenance.LEGACY)
            assertEquals(youTubeCheckpointReviewOnlyNotice(search, true, ar),
                checkpointReviewOnlyNotice(legacySearch, ar))
            assertNotNull(checkpointReviewOnlyNotice(legacySearch, ar))
            val ordinary = checkpoint("Inspect an ordinary fixture", false, TaskRouteProvenance.LEGACY)
            assertNull(checkpointReviewOnlyNotice(ordinary, ar))
        }
    }
}
