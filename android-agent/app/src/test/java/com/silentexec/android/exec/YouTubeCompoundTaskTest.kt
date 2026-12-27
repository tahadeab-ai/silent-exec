package com.silentexec.android.exec

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.AgentPhase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class YouTubeCompoundTaskTest {
    private val goal = "open YouTube and search for llms and open First video"
    private val arabic = "افتح يوتيوب وابحث عن llms وافتح أول فيديو"

    @Test fun explicitCompoundIsDistinctFromSearchOnlyAndNeverReplayable() {
        for (g in listOf(goal, arabic, "open YouTube and search for llms and open the first video",
            "افتح يوتيوب وابحث عن llms ثم افتح اول مقطع فيديو")) {
            assertNull(YouTubeSearchHarness.parse(g, true, false))
            assertEquals(YouTubeSearchHarness.LocalRequest("llms", true),
                YouTubeSearchHarness.parseTask(g, true, false))
            assertNull(YouTubeSearchHarness.parseTask(g, false, false))
            assertNull(YouTubeSearchHarness.parseTask(g, true, true))
            assertTrue(YouTubeSearchHarness.isNonReplayableCheckpoint(g, true))
        }
        assertEquals(YouTubeSearchHarness.LocalRequest("llms", false),
            YouTubeSearchHarness.parseTask("open youtube and search for llms", true, false))
        for (g in listOf("$goal and subscribe", "open youtube and search for llms or cats and open first video",
            "open youtube and search for llms and open second video",
            "افتح يوتيوب وابحث عن llms وافتح أول فيديو واشترك")) {
            assertNull(YouTubeSearchHarness.parseTask(g, true, false))
        }
    }

    private fun settings() = AppSettings().apply {
        language = "en"
        fastRouterEnabled = true
        inferenceSource = InferenceSource.OFFLINE
        executionMode = ExecutionMode.INTERACTIVE
    }

    @Test fun compoundDispatchesSearchOnceWithoutModelOrUnverifiedPlaybackClaim() {
        for (g in listOf(goal, arabic)) {
            var modelCalls = 0
            var dispatchCalls = 0
            val phases = mutableListOf<AgentPhase>()
            val events = mutableListOf<AgentTraceEvent>()
            val agent = AgentOrchestrator(settings = settings(),
                observer = ScreenObserver { ScreenObservation("fixture.host", emptyList(), "fixture-window") },
                customDecider = { modelCalls++; error("No model may run") },
                fastLaunchForeground = { YouTubeSearchHarness.PACKAGE },
                phaseObserver = { phases.add(it) },
                youtubeSearchIntent = { cmd, _, admit ->
                    assertTrue(admit())
                    dispatchCalls++
                    assertEquals(YouTubeSearchHarness.PACKAGE, cmd.target)
                    assertEquals("llms", ((cmd.args as JsonObject)["query"] as JsonPrimitive).content)
                    true
                })
            agent.run(g) { event ->
                events.add(event)
                if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
            }
            assertEquals(0, modelCalls)
            assertEquals(1, dispatchCalls)
            assertTrue(AgentPhase.INFERENCE !in phases)
            assertTrue(events.none { it is AgentTraceEvent.Finished })
            assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("first video could not be verified"))
        }
    }

    @Test fun compoundWithoutEligibleAdapterNeverFallsIntoGenericModelLoop() {
        var modelCalls = 0
        val events = mutableListOf<AgentTraceEvent>()
        val agent = AgentOrchestrator(settings = settings(),
            observer = ScreenObserver { error("No observation without admitted route") },
            customDecider = { modelCalls++; error("No model may run") })
        agent.run(goal) { events.add(it) }
        assertEquals(0, modelCalls)
        assertTrue(events.last() is AgentTraceEvent.Failed)
        assertTrue((events.last() as AgentTraceEvent.Failed).message.contains("No action was dispatched"))
    }

    private val pkg = "fixture.synthetic"
    private fun id(name: String) = "$pkg:id/$name"
    private val profile = YouTubeFirstVideoPlanner.Profile(pkg, id("query"), id("results"), id("top"),
        id("video"), "android.widget.Button", id("ad"), "android.widget.TextView",
        setOf("Sponsored"), id("player"), id("title"))
    private val window = YouTubeFirstVideoPlanner.Window(pkg, 1, 1, 10, true)
    private fun row(index: Int, title: String) = YouTubeFirstVideoPlanner.Row(index,
        id("video"), "android.widget.Button", title, true, true, false)
    private val ad = YouTubeFirstVideoPlanner.Row(0, id("ad"), "android.widget.TextView", "Sponsored", false, true, false)
    private fun snapshot(vararg rows: YouTubeFirstVideoPlanner.Row) = YouTubeFirstVideoPlanner.Snapshot(window, true,
        YouTubeFirstVideoPlanner.Results(id("query"), "llms", id("results"), id("top"), rows.toList()))

    @Test fun semanticFirstVideoSkipsOnlyVerifiedAdAndRequiresVerifiedPlayerIdentity() {
        val initial = snapshot(ad, row(1, "Synthetic first video"), row(2, "Synthetic second video"))
        val selected = YouTubeFirstVideoPlanner.plan("llms", initial, profile) as YouTubeFirstVideoPlanner.Decision.Click
        assertEquals(1, selected.row.semanticIndex)
        assertTrue(YouTubeFirstVideoPlanner.stillCurrent("llms", selected, initial, profile))
        assertFalse(YouTubeFirstVideoPlanner.stillCurrent("llms", selected,
            initial.copy(window = window.copy(revision = 11)), profile))
        assertFalse(YouTubeFirstVideoPlanner.stillCurrent("llms", selected,
            initial.copy(results = initial.results!!.copy(exactQuery = "other")), profile))
        val playerIdentity = YouTubeFirstVideoPlanner.Snapshot(window.copy(revision = 11), true,
            playback = YouTubeFirstVideoPlanner.Playback(id("player"), id("title"), "Synthetic first video", false))
        assertTrue(YouTubeFirstVideoPlanner.playerIdentityVerified(selected, playerIdentity, profile))
        assertFalse(YouTubeFirstVideoPlanner.playerIdentityVerified(selected,
            playerIdentity.copy(playback = playerIdentity.playback!!.copy(adOrAmbiguous = true)), profile))
        assertFalse(YouTubeFirstVideoPlanner.playerIdentityVerified(selected, initial, profile))
    }

    @Test fun noProfilePermissionResultsIdentityOrderOrUnambiguousVideoStops() {
        val good = snapshot(ad, row(1, "Synthetic first video"))
        assertTrue(YouTubeFirstVideoPlanner.plan("llms", good, null) is YouTubeFirstVideoPlanner.Decision.Stop)
        val invalid = listOf(good.copy(screenControlAvailable = false),
            good.copy(window = window.copy(packageName = "fixture.other")),
            good.copy(results = null), snapshot(),
            good.copy(results = good.results!!.copy(topMarkerId = null)),
            good.copy(results = good.results!!.copy(exactQuery = "wrong")),
            snapshot(ad.copy(text = "Ambiguous"), row(1, "Synthetic first video")),
            snapshot(ad, row(1, "Synthetic first video"), row(2, "Synthetic first video")),
            snapshot(row(1, "Synthetic first video")))
        for (s in invalid) assertTrue(YouTubeFirstVideoPlanner.plan("llms", s, profile) is YouTubeFirstVideoPlanner.Decision.Stop)
    }
}
