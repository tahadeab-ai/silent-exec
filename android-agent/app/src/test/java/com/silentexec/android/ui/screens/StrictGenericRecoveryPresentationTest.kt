package com.silentexec.android.ui.screens

import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskRouteProvenance
import com.silentexec.android.core.STRICT_GENERIC_REVIEW_GOAL
import com.silentexec.android.core.explicitAppLaunchReviewCheckpoint
import com.silentexec.android.core.strictGenericReviewCheckpoint
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrictGenericRecoveryPresentationTest {
    @Test fun strictReviewCardIsBilingualDismissOnlyAndNeverDisplaysSentinel() {
        val marker = strictGenericReviewCheckpoint()
        for (arabic in listOf(false, true)) {
            val card = checkpointRecoveryPresentation(marker, arabic)
            assertTrue(card.reviewOnly)
            assertEquals(if (arabic) "راجع مهمة الشاشة السابقة" else "Review interrupted screen task", card.title)
            assertEquals(strictGenericCheckpointReviewNotice(arabic), card.notice)
            assertNull(card.goal)
            assertFalse(card.title.contains(STRICT_GENERIC_REVIEW_GOAL))
            assertFalse(card.notice.orEmpty().contains(STRICT_GENERIC_REVIEW_GOAL))
            assertFalse(card.toString().contains(STRICT_GENERIC_REVIEW_GOAL))
        }
    }

    @Test fun explicitAndLegacyRecoveryPresentationRetainExistingPolicies() {
        val ordinary = PersistedTaskState("Inspect catalog", AgentWorkingMemory("Inspect catalog"))
        val local = ordinary.copy(modelFree = true)
        val explicit = explicitAppLaunchReviewCheckpoint()
        val oldYouTube = PersistedTaskState("open YouTube and search for llms and open First video",
            AgentWorkingMemory("open YouTube and search for llms and open First video"))
        for (arabic in listOf(false, true)) {
            val ordinaryCard = checkpointRecoveryPresentation(ordinary, arabic)
            assertEquals(ordinary.goal, ordinaryCard.goal)
            assertFalse(ordinaryCard.reviewOnly)
            assertNull(ordinaryCard.notice)
            val localCard = checkpointRecoveryPresentation(local, arabic)
            assertEquals(local.goal, localCard.goal)
            assertFalse(localCard.reviewOnly)
            assertEquals(modelFreeResumeNotice(true, arabic), localCard.notice)
            val explicitCard = checkpointRecoveryPresentation(explicit, arabic)
            assertTrue(explicitCard.reviewOnly)
            assertNull(explicitCard.goal)
            assertEquals(checkpointReviewOnlyNotice(explicit, arabic), explicitCard.notice)
            val oldCard = checkpointRecoveryPresentation(oldYouTube, arabic)
            assertTrue(oldCard.reviewOnly)
            assertEquals(oldYouTube.goal, oldCard.goal)
            assertEquals(youTubeCheckpointReviewOnlyNotice(oldYouTube.goal, false, arabic), oldCard.notice)
        }
    }

    @Test fun ordinaryReservedGoalIsHonestlyDismissOnlyButMemoryOnlyCollisionCanResume() {
        val exact = PersistedTaskState(STRICT_GENERIC_REVIEW_GOAL, AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL))
        val memoryOnly = PersistedTaskState("Inspect catalog", AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL))
        for (arabic in listOf(false, true)) {
            for (legacy in listOf(exact, exact.copy(goal = " $STRICT_GENERIC_REVIEW_GOAL "))) {
                assertFalse(legacy.isStrictGenericReviewOnly())
                val card = checkpointRecoveryPresentation(legacy, arabic)
                assertTrue(card.reviewOnly)
                assertEquals(if (arabic) "راجع المهمة المحفوظة" else "Review saved task", card.title)
                assertEquals(legacy.goal, card.goal)
                assertEquals(checkpointReviewOnlyNotice(legacy, arabic), card.notice)
                assertTrue(card.notice.orEmpty().contains(if (arabic) "لا يمكن استئنافها" else "cannot be resumed"))
                assertFalse(card.notice == strictGenericCheckpointReviewNotice(arabic))
            }
            val ordinary = checkpointRecoveryPresentation(memoryOnly, arabic)
            assertFalse(ordinary.reviewOnly)
            assertEquals(memoryOnly.goal, ordinary.goal)
            assertNull(ordinary.notice)
        }
    }

    @Test fun reservedGoalAndStaleStrictResumeCannotReachObservationModelOrAction() {
        val marker = strictGenericReviewCheckpoint()
        for ((goal, resumed) in listOf(
            STRICT_GENERIC_REVIEW_GOAL to null,
            STRICT_GENERIC_REVIEW_GOAL to PersistedTaskState(STRICT_GENERIC_REVIEW_GOAL, AgentWorkingMemory(STRICT_GENERIC_REVIEW_GOAL)),
            "Inspect catalog" to marker,
            "Inspect catalog" to marker.copy(routeProvenance = TaskRouteProvenance.LEGACY)
        )) {
            val events = mutableListOf<AgentTraceEvent>()
            var touched = 0
            AgentOrchestrator(
                settings = AppSettings(),
                observer = ScreenObserver { touched++; error("No observation") },
                customDecider = { touched++; error("No inference") },
                verifiedPerformer = { _, _ -> touched++; error("No action") },
                phaseObserver = { touched++; error("No phase") },
                resumedCheckpoint = resumed
            ).run(goal) { events.add(it) }
            assertEquals(0, touched)
            assertEquals(1, events.size)
            assertTrue(events.single() is AgentTraceEvent.Failed)
            assertFalse((events.single() as AgentTraceEvent.Failed).message.contains(STRICT_GENERIC_REVIEW_GOAL))
        }
    }
}
