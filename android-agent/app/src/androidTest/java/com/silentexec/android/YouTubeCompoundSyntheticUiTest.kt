package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Instrumentation
import android.content.ComponentName
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.exec.YouTubeFirstVideoPlanner
import org.junit.Assert.*
import org.junit.Test

/** Real synthetic native UI + Accessibility tree/semantic click in disposable emulator.
 * This uses UiAutomation, not a production YouTube profile or real account/service.
 */
class YouTubeCompoundSyntheticUiTest {
    @Test
    fun actualSyntheticResultsAndFirstVideoSemanticEvidence() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val pkg = inst.context.packageName
        check(ctx.packageName == "com.silentexec.android.debug")
        check(pkg == "com.silentexec.android.debug.test")
        val connection = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        assertNull(connection.activeNetwork)
        val ui = inst.uiAutomation
        val originalFlags = ui.serviceInfo.flags
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val component = ComponentName(pkg, "com.silentexec.android.YouTubeCompoundSyntheticActivity")
        val info = inst.context.packageManager.getActivityInfo(component, 0)
        check(info.enabled && info.exported && info.processName == pkg)
        val adapter = FixtureObserver(inst, pkg) { command -> shell(inst, command) }
        try {
            val launch = shell(inst, "am start -W -n ${component.flattenToString()}")
            assertTrue(launch.lineSequence().any { it.trim() == "Status: ok" })
            adapter.awaitForeground()
            adapter.awaitNode("search")
            assertTrue(YouTubeFirstVideoPlanner.plan("llms", adapter.observe(), adapter.profile) is YouTubeFirstVideoPlanner.Decision.Stop)
            adapter.submit("llms")
            val results = adapter.awaitResults("llms")
            val planned = YouTubeFirstVideoPlanner.plan("llms", results, adapter.profile) as YouTubeFirstVideoPlanner.Decision.Click
            assertEquals("Synthetic first video", planned.row.text)
            assertEquals(1, planned.row.semanticIndex)
            // Missing permission is a negative contract input, not a claim
            // that UiAutomation tested the production Accessibility permission.
            assertTrue(YouTubeFirstVideoPlanner.plan("llms", results.copy(screenControlAvailable = false),
                adapter.profile) is YouTubeFirstVideoPlanner.Decision.Stop)
            // Actual field change after planning: stale action must be rejected.
            adapter.typeQuery("changed")
            val stale = adapter.awaitResults("changed")
            assertFalse(YouTubeFirstVideoPlanner.stillCurrent("llms", planned, stale, adapter.profile))
            adapter.typeQuery("llms")
            val restored = adapter.awaitResults("llms")
            val fresh = YouTubeFirstVideoPlanner.plan("llms", restored, adapter.profile) as YouTubeFirstVideoPlanner.Decision.Click
            assertTrue(adapter.clickVerified("llms", fresh))
            val playback = adapter.awaitPlayback()
            assertTrue(YouTubeFirstVideoPlanner.playbackVerified(fresh, playback, adapter.profile))

            adapter.clickNamed("home")
            adapter.awaitNode("search")
            adapter.submit("none")
            val none = adapter.awaitResults("none")
            assertTrue("The visible, verified result container must have zero rows",
                checkNotNull(none.results).orderedRows.isEmpty())
            val emptyDecision = YouTubeFirstVideoPlanner.plan("none", none, adapter.profile)
            assertEquals(YouTubeFirstVideoPlanner.Decision.Stop("No verified eligible video"), emptyDecision)
            adapter.clickNamed("home")
            adapter.awaitNode("search")
            adapter.submit("ambiguous")
            assertTrue(YouTubeFirstVideoPlanner.plan("ambiguous", adapter.awaitResults("ambiguous"), adapter.profile)
                is YouTubeFirstVideoPlanner.Decision.Stop)

            adapter.clickNamed("home")
            adapter.awaitNode("search")
            adapter.submit("adplay")
            val adResult = adapter.awaitResults("adplay")
            val adPlan = YouTubeFirstVideoPlanner.plan("adplay", adResult, adapter.profile) as YouTubeFirstVideoPlanner.Decision.Click
            assertTrue(adapter.clickVerified("adplay", adPlan))
            assertFalse(YouTubeFirstVideoPlanner.playbackVerified(adPlan, adapter.awaitPlayback(), adapter.profile))
            assertNull(connection.activeNetwork)
            inst.sendStatus(2, Bundle().apply { putString("youtube_compound_ui", "synthetic_semantic_results_playback_and_fail_closed_verified") })
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
        }
    }

    private fun shell(inst: Instrumentation, command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private class FixtureObserver(
        private val inst: Instrumentation,
        private val pkg: String,
        private val shellRead: (String) -> String
    ) {
        private fun id(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier("yt_fixture_$key", "id", pkg).also { check(it != 0) })
        val profile = YouTubeFirstVideoPlanner.Profile(
            pkg, id("query"), id("results"), id("top"), id("video"), "android.widget.Button",
            id("ad"), "android.widget.TextView", setOf("Sponsored"), id("player"), id("title")
        )
        private var previous: YouTubeFirstVideoPlanner.Snapshot? = null
        private var revision = 0L

        private fun root(): AccessibilityNodeInfo? {
            val ui = inst.uiAutomation
            val root = ui.rootInActiveWindow ?: return null
            if (root.packageName?.toString() != pkg) return null
            // Explicit active application window identity, cross-checked with
            // rootInActiveWindow. AccessibilityNodeInfo.window is not always
            // populated on UiAutomation even when getWindows() is available.
            val active = ui.windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val window = active.singleOrNull() ?: return null
            val windowRoot = window.root ?: return null
            if (window.id != root.windowId || windowRoot.windowId != window.id ||
                windowRoot.packageName?.toString() != pkg) return null
            return root
        }

        private fun isFixtureForeground(): Boolean = shellRead("dumpsys activity activities")
            .lineSequence().any { line ->
                (line.contains("topResumedActivity") || line.contains("mResumedActivity")) &&
                    line.contains("$pkg/com.silentexec.android.YouTubeCompoundSyntheticActivity")
            }

        fun awaitForeground() {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                if (isFixtureForeground()) {
                    inst.sendStatus(2, Bundle().apply { putString("youtube_fixture_launch", "fixture_activity_resumed") })
                    return
                }
                SystemClock.sleep(150)
            }
            structuralDiagnostic("search")
            error("Synthetic fixture Activity did not become foreground")
        }

        /** Failure-only, bounded structural counters. Never print root text,
         * content descriptions, resource names, shell output, or stack data. */
        private fun structuralDiagnostic(key: String) {
            val ui = inst.uiAutomation
            val root = runCatching { ui.rootInActiveWindow }.getOrNull()
            val windows = runCatching { ui.windows.toList() }.getOrDefault(emptyList())
            val apps = windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val windowMatches = root != null && apps.any { w ->
                w.id == root.windowId && w.root?.packageName?.toString() == pkg
            }
            var visited = 0
            var exactId = 0
            var visibleId = 0
            var clickableId = 0
            var buttonRoleId = 0
            if (root != null && root.packageName?.toString() == pkg) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                while (queue.isNotEmpty() && visited < 256) {
                    val n = queue.removeFirst()
                    visited++
                    if (n.viewIdResourceName == id(key)) {
                        exactId++
                        if (n.isVisibleToUser && n.isEnabled) visibleId++
                        if (n.isClickable && !n.isEditable) clickableId++
                        if (n.className?.toString() == "android.widget.Button") buttonRoleId++
                    }
                    for (i in 0 until minOf(n.childCount, 256 - visited)) {
                        if (queue.size >= 256) break
                        n.getChild(i)?.let(queue::add)
                    }
                }
            }
            val resumed = runCatching { isFixtureForeground() }.getOrDefault(false)
            val process = runCatching { shellRead("pidof $pkg").trim().matches(Regex("[0-9]+")) }.getOrDefault(false)
            val flags = ui.serviceInfo.flags
            val reportsIds = (flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0
            val interactiveWindows = (flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) != 0
            inst.sendStatus(2, Bundle().apply {
                putString("youtube_fixture_structure", "control=$key resumed=$resumed process=$process root=${root != null} " +
                    "root_pkg=${root?.packageName?.toString() == pkg} active_apps=${apps.size} window_match=$windowMatches " +
                    "reports_ids=$reportsIds interactive_windows=$interactiveWindows visited=$visited exact_id=$exactId visible_id=$visibleId clickable_id=$clickableId button_role_id=$buttonRoleId")
            })
        }

        private fun nodes(root: AccessibilityNodeInfo, key: String): List<AccessibilityNodeInfo> {
            val wanted = id(key)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val match = mutableListOf<AccessibilityNodeInfo>()
            var visited = 0
            while (queue.isNotEmpty()) {
                check(++visited <= 256)
                val node = queue.removeFirst()
                check(node.packageName?.toString() == pkg && node.windowId == root.windowId && !node.isPassword)
                if (node.viewIdResourceName == wanted && node.isVisibleToUser && node.isEnabled) match.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return match
        }

        private fun node(key: String): AccessibilityNodeInfo? = root()?.let { nodes(it, key).singleOrNull() }

        fun awaitNode(key: String): AccessibilityNodeInfo {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                node(key)?.let { return it }
                SystemClock.sleep(100)
            }
            structuralDiagnostic(key)
            error("Synthetic fixture node unavailable: $key")
        }
        fun clickNamed(key: String) {
            val n = awaitNode(key)
            assertTrue(n.isClickable && !n.isEditable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun typeQuery(text: String) {
            val n = awaitNode("query")
            assertTrue(n.isEditable)
            assertTrue(n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }))
        }
        fun submit(text: String) {
            clickNamed("search")
            typeQuery(text)
            clickNamed("submit")
        }

        fun observe(): YouTubeFirstVideoPlanner.Snapshot {
            val r = root() ?: return YouTubeFirstVideoPlanner.Snapshot(
                YouTubeFirstVideoPlanner.Window("", -1, 0, -1, false), false)
            val query = nodes(r, "query").singleOrNull()?.takeIf { it.isEditable }
            val container = nodes(r, "results").singleOrNull()
            val top = nodes(r, "top").singleOrNull()
            val rows = container?.let {
                check(it.childCount <= 64)
                (0 until it.childCount).map { i ->
                    val n = checkNotNull(it.getChild(i))
                    check(n.packageName?.toString() == pkg && n.windowId == r.windowId && !n.isPassword)
                    YouTubeFirstVideoPlanner.Row(i, n.viewIdResourceName, n.className?.toString(),
                        n.text?.toString(), n.isClickable, n.isEnabled && n.isVisibleToUser, n.isEditable)
                }
            }
            val results = if (query != null && container != null && rows != null)
                YouTubeFirstVideoPlanner.Results(checkNotNull(query.viewIdResourceName), query.text?.toString().orEmpty(),
                    checkNotNull(container.viewIdResourceName), top?.viewIdResourceName, rows)
                else null
            val player = nodes(r, "player").singleOrNull()
            val title = nodes(r, "title").singleOrNull()
            val playback = if (player != null && title != null)
                YouTubeFirstVideoPlanner.Playback(checkNotNull(player.viewIdResourceName), checkNotNull(title.viewIdResourceName),
                    title.text?.toString().orEmpty(), nodes(r, "player_ad").isNotEmpty())
                else null
            val current = root()
            val safe = current != null && current.windowId == r.windowId
            // Fixture-only stable semantic revision; production must use its
            // independently reviewed window/event identity and safe observer.
            val sample = YouTubeFirstVideoPlanner.Snapshot(
                YouTubeFirstVideoPlanner.Window(pkg, r.windowId, inst.context.resources.configuration.orientation, 0, safe),
                true, results, playback)
            if (sample != previous) revision++
            previous = sample
            return sample.copy(window = sample.window.copy(revision = revision))
        }

        fun awaitResults(query: String): YouTubeFirstVideoPlanner.Snapshot {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                val next = observe()
                val results = next.results
                if (results != null && results.exactQuery == query && results.topMarkerId == profile.resultsTopId) return next
                SystemClock.sleep(100)
            }
            structuralDiagnostic("results")
            error("Synthetic results not available")
        }
        fun awaitPlayback(): YouTubeFirstVideoPlanner.Snapshot {
            val end = SystemClock.uptimeMillis() + 10_000
            while (SystemClock.uptimeMillis() < end) {
                val next = observe()
                if (next.playback != null) return next
                SystemClock.sleep(100)
            }
            structuralDiagnostic("player")
            error("Synthetic playback not available")
        }
        fun clickVerified(query: String, decision: YouTubeFirstVideoPlanner.Decision.Click): Boolean {
            if (!YouTubeFirstVideoPlanner.stillCurrent(query, decision, observe(), profile)) return false
            val n = node("results")?.getChild(decision.row.semanticIndex) ?: return false
            if (n.viewIdResourceName != decision.row.resourceId || n.className?.toString() != decision.row.role ||
                n.text?.toString() != decision.row.text || n.packageName?.toString() != pkg ||
                n.windowId != decision.snapshot.window.windowId || !n.isClickable || !n.isEnabled ||
                !n.isVisibleToUser || n.isEditable) return false
            return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }
}
