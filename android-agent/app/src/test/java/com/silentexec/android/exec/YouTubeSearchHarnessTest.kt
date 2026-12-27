package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class YouTubeSearchHarnessTest {
    // Synthetic fixture only: these resource IDs are NOT claimed as real YouTube IDs.
    private val prefix = YouTubeSearchHarness.PACKAGE + ":id/"
    private val profile = YouTubeSearchHarness.Profile(setOf(prefix + "fixture_button"), setOf(prefix + "fixture_field"))
    private val window = YouTubeSearchHarness.Window(YouTubeSearchHarness.PACKAGE, 42, 1, 10, true)
    private val button = YouTubeSearchHarness.Target(1, prefix + "fixture_button", true, false, true)
    private val field = YouTubeSearchHarness.Target(2, prefix + "fixture_field", false, true, true)
    private fun snapshot(vararg targets: YouTubeSearchHarness.Target) =
        YouTubeSearchHarness.Snapshot(window, targets.toList())

    @Test fun bilingualLiteralAndAmbiguousGoals() {
        assertEquals("llms", YouTubeSearchHarness.parse("open YouTube and search for llms", true, false))
        assertEquals("تعلم الذكاء الاصطناعي", YouTubeSearchHarness.parse("افتح يوتيوب وابحث عن تعلم الذكاء الاصطناعي", true, false))
        listOf("open youtube and search for llms then play", "open youtube and search for llms or cats",
            "افتح يوتيوب وابحث عن llms ثم اشترك", "open youtube and search for llms; click", "open youtube and search for https://example.org")
            .forEach { assertNull(YouTubeSearchHarness.parse(it, true, false)) }
        assertNull(YouTubeSearchHarness.parse("open youtube and search for llms", false, false))
        assertNull(YouTubeSearchHarness.parse("open youtube and search for llms", true, true))
    }

    @Test fun rejectsUnknownProfileAndUnverifiedWindows() {
        assertTrue(YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.OPEN_SEARCH, snapshot(button), null) is YouTubeSearchHarness.Decision.Stop)
        val unsafe = snapshot(button).copy(window = window.copy(activeAndSafe = false))
        assertTrue(YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.OPEN_SEARCH, unsafe, profile) is YouTubeSearchHarness.Decision.Stop)
        val other = snapshot(button).copy(window = window.copy(packageName = "fixture.other"))
        assertEquals(YouTubeSearchHarness.Decision.LaunchExactPackage,
            YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.ENTER_APP, other, profile))
        assertTrue(YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.OPEN_SEARCH, other, profile) is YouTubeSearchHarness.Decision.Stop)
    }

    @Test fun exactTargetAndFreshness() {
        val click = YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.OPEN_SEARCH, snapshot(button), profile)
        assertTrue(click is YouTubeSearchHarness.Decision.Click)
        assertTrue(YouTubeSearchHarness.stillCurrent(click, snapshot(button), profile))
        assertFalse(YouTubeSearchHarness.stillCurrent(click, snapshot(button).copy(window = window.copy(revision = 11)), profile))
        assertFalse(YouTubeSearchHarness.stillCurrent(click, snapshot(button.copy(index = 7)), profile))
        assertTrue(YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.OPEN_SEARCH, snapshot(button, button.copy(index = 3)), profile) is YouTubeSearchHarness.Decision.Stop)
    }

    @Test fun queryEntryIsCorroboratedNotSearchCompletion() {
        val type = YouTubeSearchHarness.plan("llms", YouTubeSearchHarness.Phase.ENTER_QUERY, snapshot(field), profile) as YouTubeSearchHarness.Decision.Type
        assertTrue(YouTubeSearchHarness.stillCurrent(type, snapshot(field), profile))
        val after = snapshot(field.copy(index = 5)).copy(window = window.copy(revision = 11), exactFieldText = "llms")
        assertTrue(YouTubeSearchHarness.queryEntered(type, after, profile))
        assertFalse(YouTubeSearchHarness.queryEntered(type, after.copy(exactFieldText = "other"), profile))
        assertFalse(YouTubeSearchHarness.queryEntered(type, after.copy(window = window.copy(revision = 11, windowId = 43)), profile))
        assertFalse(YouTubeSearchHarness.queryEntered(type, after.copy(window = window), profile))
        assertFalse(YouTubeSearchHarness.queryEntered(type, after.copy(targets = listOf(field, field.copy(index = 6))), profile))
    }
    @Test fun onlyModelFreeExactOneShotCheckpointsAreReviewOnly() {
        assertTrue(YouTubeSearchHarness.isNonReplayableCheckpoint("open YouTube and search for llms", true))
        assertTrue(YouTubeSearchHarness.isNonReplayableCheckpoint("افتح يوتيوب وابحث عن تعلم الذكاء الاصطناعي", true))
        assertFalse(YouTubeSearchHarness.isNonReplayableCheckpoint("open YouTube and search for llms", false))
        assertFalse(YouTubeSearchHarness.isNonReplayableCheckpoint("open YouTube", true))
        assertFalse(YouTubeSearchHarness.isNonReplayableCheckpoint("open WhatsApp and search for Ahmad", true))
    }
}
