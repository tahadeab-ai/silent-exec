package com.silentexec.android.exec

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.InMemorySharedPreferences
import org.junit.Assert.*
import org.junit.Test

class YouTubeCompoundPreflightTest {
    private val english = "open YouTube and search for llms and open First video"
    private val arabic = "افتح يوتيوب وابحث عن llms وافتح أول فيديو"

    private fun admission(goal: String, settings: AppSettings, resumed: Boolean = false) =
        checkNotNull(YouTubeSearchHarness.compoundAdmission(goal, settings.inferenceSource,
            settings.executionMode, settings.fastRouterEnabled, resumed))

    @Test fun explicitPersistedFastPathOptOutBlocksCompoundAndDoesNotMutatePrefs() {
        val prefs = InMemorySharedPreferences()
        val first = AppSettings(injectedPrefs = prefs).apply {
            inferenceSource = InferenceSource.OFFLINE
            executionMode = ExecutionMode.INTERACTIVE
            fastRouterEnabled = false
        }
        val readback = AppSettings(injectedPrefs = prefs)
        assertFalse(readback.fastRouterEnabled)
        for (goal in listOf(english, arabic)) {
            val blocked = admission(goal, readback)
            assertNull(blocked.admitted)
            assertEquals(listOf(YouTubeSearchHarness.CompoundBlocker.FAST_PATH_DISABLED), blocked.blockers)
            assertTrue(blocked.notice(false)!!.contains("Enable Fast Path in Settings"))
            assertTrue(blocked.notice(false)!!.contains("No action was dispatched"))
            assertTrue(blocked.notice(false)!!.contains("send this draft manually"))
            assertTrue(blocked.notice(true)!!.contains("فعّل المسار السريع من الإعدادات"))
            assertFalse(first.fastRouterEnabled)
            assertFalse(AppSettings(injectedPrefs = prefs).fastRouterEnabled)
        }
        // Only an explicit settings write enables the typed route. Merely
        // evaluating the pure admission cannot execute or re-send a task.
        first.fastRouterEnabled = true
        val enabled = AppSettings(injectedPrefs = prefs)
        assertTrue(enabled.fastRouterEnabled)
        for (goal in listOf(english, arabic)) {
            val accepted = admission(goal, enabled)
            assertEquals(YouTubeSearchHarness.LocalRequest("llms", openFirstVideo = true), accepted.admitted)
            assertTrue(accepted.blockers.isEmpty())
            assertNull(accepted.notice(false))
            assertNull(accepted.notice(true))
        }
    }

    @Test fun incompatibleModesAndRecoveryRemainFailClosedWithSpecificReasons() {
        val settings = AppSettings().apply { fastRouterEnabled = true }
        for (source in InferenceSource.entries) {
            for (mode in ExecutionMode.entries) {
                for (resumed in listOf(false, true)) {
                    settings.inferenceSource = source
                    settings.executionMode = mode
                    val result = admission(english, settings, resumed)
                    val expected = buildList {
                        if (resumed) add(YouTubeSearchHarness.CompoundBlocker.REVIEW_ONLY_RESUME)
                        if (source != InferenceSource.OFFLINE) add(YouTubeSearchHarness.CompoundBlocker.OFFLINE_REQUIRED)
                        if (mode != ExecutionMode.INTERACTIVE) add(YouTubeSearchHarness.CompoundBlocker.INTERACTIVE_REQUIRED)
                    }
                    assertEquals(expected, result.blockers)
                    assertEquals(expected.isEmpty(), result.admitted != null)
                    if (resumed) {
                        assertTrue(result.notice(false)!!.contains("review-only"))
                        assertFalse(result.notice(false)!!.contains("send this draft"))
                        assertTrue(result.notice(true)!!.contains("للمراجعة فقط"))
                    } else if (expected.isNotEmpty()) {
                        if (source != InferenceSource.OFFLINE)
                            assertTrue(result.notice(false)!!.contains("Local/Offline"))
                        if (mode != ExecutionMode.INTERACTIVE)
                            assertTrue(result.notice(false)!!.contains("Interactive execution"))
                    }
                }
            }
        }
    }

    @Test fun nonCompoundAndUnsupportedInstructionsRemainOutsideThisTypedGate() {
        for (goal in listOf("open YouTube", "open YouTube and search for llms",
            "$english and subscribe", "open YouTube and search for llms and open second video")) {
            assertNull(YouTubeSearchHarness.compoundAdmission(goal, InferenceSource.OFFLINE,
                ExecutionMode.INTERACTIVE, true, false))
        }
    }
}
