package com.silentexec.android.exec

import com.silentexec.android.exec.StrictSingleClickOrder.Finish
import com.silentexec.android.exec.StrictSingleClickOrder.Stage
import org.junit.Assert.*
import org.junit.Test

/** Order gate only; actual Android driver/TaskStateStore/model are not simulated as verified. */
class StrictSingleClickOrderTest {
    @Test fun requiresTheExactEngineLock() {
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        try {
            synchronized(Any()) { state.advanceUnderLock(Stage.NEW, Stage.SAVED) }
            fail("different lock accepted")
        } catch (_: IllegalStateException) { }
        synchronized(lock) {
            assertTrue(state.advanceUnderLock(Stage.NEW, Stage.SAVED))
        }
    }

    @Test fun visibilityDoesNotFinishOrAuthorizeAnotherLaunch() {
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        synchronized(lock) {
            assertFalse(state.advanceUnderLock(Stage.NEW, Stage.LAUNCH_VISIBLE))
            assertTrue(state.advanceUnderLock(Stage.NEW, Stage.SAVED))
            assertTrue(state.advanceUnderLock(Stage.SAVED, Stage.LAUNCH_CLAIMED))
            assertTrue(state.advanceUnderLock(Stage.LAUNCH_CLAIMED, Stage.LAUNCH_VISIBLE))
            assertEquals(Stage.LAUNCH_VISIBLE, state.stageUnderLock())
            assertFalse(state.advanceUnderLock(Stage.LAUNCH_VISIBLE, Stage.LAUNCH_CLAIMED))
            assertTrue(state.advanceUnderLock(Stage.LAUNCH_VISIBLE, Stage.PLANNING))
            assertFalse(state.advanceUnderLock(Stage.PLANNING, Stage.PLANNING))
            assertTrue(state.advanceUnderLock(Stage.PLANNING, Stage.ACTION_CLAIMED))
            assertFalse(state.advanceUnderLock(Stage.ACTION_CLAIMED, Stage.ACTION_CLAIMED))
        }
    }

    @Test fun stopBeforeLaunchFencesEveryFurtherAdvance() {
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        synchronized(lock) {
            assertTrue(state.advanceUnderLock(Stage.NEW, Stage.SAVED))
            assertNull(state.stopOrReadUnderLock())
            assertFalse(state.advanceUnderLock(Stage.SAVED, Stage.LAUNCH_CLAIMED))
            val result = state.commitUnderLock(Finish.CLEAN_NO_DISPATCH)
            assertSame(result, state.stopOrReadUnderLock())
        }
    }

    @Test fun stoppedAfterLaunchClaimCannotTreatVisibilityAsVerified() {
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        synchronized(lock) {
            state.advanceUnderLock(Stage.NEW, Stage.SAVED)
            state.advanceUnderLock(Stage.SAVED, Stage.LAUNCH_CLAIMED)
            assertNull(state.stopOrReadUnderLock())
            assertFalse(state.advanceUnderLock(Stage.LAUNCH_CLAIMED, Stage.LAUNCH_VISIBLE))
            try {
                state.commitUnderLock(Finish.LAUNCH_ONLY)
                fail("uncertain launch accepted as visible")
            } catch (_: IllegalStateException) { }
            assertEquals(Finish.REVIEW_ONLY, state.commitUnderLock(Finish.REVIEW_ONLY).finish)
        }
    }

    @Test fun stopAfterVisibilityAllowsOnlyKnownLaunchEffectWithoutAction() {
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        synchronized(lock) {
            state.advanceUnderLock(Stage.NEW, Stage.SAVED)
            state.advanceUnderLock(Stage.SAVED, Stage.LAUNCH_CLAIMED)
            state.advanceUnderLock(Stage.LAUNCH_CLAIMED, Stage.LAUNCH_VISIBLE)
            state.advanceUnderLock(Stage.LAUNCH_VISIBLE, Stage.PLANNING)
            assertNull(state.stopOrReadUnderLock())
            assertFalse(state.advanceUnderLock(Stage.PLANNING, Stage.ACTION_CLAIMED))
            val terminal = state.commitUnderLock(Finish.LAUNCH_ONLY)
            assertEquals(Finish.LAUNCH_ONLY, terminal.finish)
            assertSame(terminal, state.stopOrReadUnderLock())
        }
    }

    @Test fun stopAfterActionClaimRequiresReviewNotVerifiedOrLaunchOnly() {
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        synchronized(lock) {
            state.advanceUnderLock(Stage.NEW, Stage.SAVED)
            state.advanceUnderLock(Stage.SAVED, Stage.LAUNCH_CLAIMED)
            state.advanceUnderLock(Stage.LAUNCH_CLAIMED, Stage.LAUNCH_VISIBLE)
            state.advanceUnderLock(Stage.LAUNCH_VISIBLE, Stage.PLANNING)
            state.advanceUnderLock(Stage.PLANNING, Stage.ACTION_CLAIMED)
            assertNull(state.stopOrReadUnderLock())
            for (invalid in listOf(Finish.ONE_ACTION_VERIFIED, Finish.CLEAN_NO_DISPATCH, Finish.LAUNCH_ONLY)) {
                try {
                    state.commitUnderLock(invalid)
                    fail("possible action settled as clean")
                } catch (_: IllegalStateException) { }
            }
            val terminal = state.commitUnderLock(Finish.REVIEW_ONLY)
            assertSame(terminal, state.stopOrReadUnderLock())
        }
    }

    @Test fun exactPreviouslyCommittedTypedPartialSurvivesStop() {
        // This only checks state publication identity, not proof authenticity.
        // Real transaction must consume the genuine runner/Android receipt
        // before calling commit with ONE_ACTION_VERIFIED.
        val lock = Any()
        val state = StrictSingleClickOrder(lock)
        synchronized(lock) {
            state.advanceUnderLock(Stage.NEW, Stage.SAVED)
            state.advanceUnderLock(Stage.SAVED, Stage.LAUNCH_CLAIMED)
            state.advanceUnderLock(Stage.LAUNCH_CLAIMED, Stage.LAUNCH_VISIBLE)
            state.advanceUnderLock(Stage.LAUNCH_VISIBLE, Stage.PLANNING)
            state.advanceUnderLock(Stage.PLANNING, Stage.ACTION_CLAIMED)
            val terminal = state.commitUnderLock(Finish.ONE_ACTION_VERIFIED)
            assertSame(terminal, state.stopOrReadUnderLock())
            assertSame(terminal, state.commitUnderLock(Finish.REVIEW_ONLY))
            assertFalse(state.advanceUnderLock(Stage.ACTION_CLAIMED, Stage.TERMINAL))
        }
    }
}
