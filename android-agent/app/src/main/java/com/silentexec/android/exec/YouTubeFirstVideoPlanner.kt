package com.silentexec.android.exec

/**
 * Pure, profile-bound first-video verification contract. No Android action,
 * model, coordinate, text heuristic, or production YouTube profile is supplied.
 * A reviewed app-version-specific observer must establish ordered results from
 * the actual active window before this contract can authorize a click.
 */
internal object YouTubeFirstVideoPlanner {
    data class Profile(
        val packageName: String,
        val queryFieldId: String,
        val resultsContainerId: String,
        val resultsTopId: String,
        val videoRowId: String,
        val videoRole: String,
        val adRowId: String,
        val adRole: String,
        val adLabels: Set<String>,
        val playerRootId: String,
        val playerTitleId: String
    ) {
        init {
            require(packageName.matches(Regex("[A-Za-z0-9_.]+")))
            val ids = listOf(queryFieldId, resultsContainerId, resultsTopId,
                videoRowId, adRowId, playerRootId, playerTitleId)
            require(ids.toSet().size == ids.size && ids.all {
                it.startsWith("$packageName:id/") && it.substringAfterLast('/').matches(Regex("[A-Za-z0-9_]+"))
            })
            require(videoRole.isNotBlank() && adRole.isNotBlank() && adLabels.isNotEmpty())
        }
    }

    data class Window(
        val packageName: String,
        val windowId: Int,
        val orientation: Int,
        val revision: Long,
        val activeAndSafe: Boolean
    )
    /** Ordered direct accessibility children of the verified results container,
     * including unknown/ambiguous rows (never silently filtered). */
    data class Row(
        val semanticIndex: Int,
        val resourceId: String?,
        val role: String?,
        val text: String?,
        val clickable: Boolean,
        val enabledAndVisible: Boolean,
        val editable: Boolean
    )
    data class Results(
        val queryFieldId: String,
        val exactQuery: String,
        val containerId: String,
        val topMarkerId: String?,
        val orderedRows: List<Row>
    )
    /** Player-surface identity only; no playing, paused, buffering or progress state. */
    data class Playback(
        val rootId: String,
        val titleId: String,
        val exactTitle: String,
        val adOrAmbiguous: Boolean
    )
    data class Snapshot(
        val window: Window,
        val screenControlAvailable: Boolean,
        val results: Results? = null,
        val playback: Playback? = null
    )
    sealed interface Decision {
        data class Click(val snapshot: Snapshot, val row: Row) : Decision
        data class Stop(val reason: String) : Decision
    }

    private fun safe(snapshot: Snapshot, profile: Profile): Boolean =
        snapshot.screenControlAvailable && snapshot.window.activeAndSafe &&
            snapshot.window.windowId >= 0 && snapshot.window.revision >= 0 &&
            snapshot.window.packageName == profile.packageName

    fun plan(query: String, snapshot: Snapshot, profile: Profile?): Decision {
        if (profile == null) return Decision.Stop("No verified results profile")
        if (!safe(snapshot, profile)) return Decision.Stop("Screen control or active window unavailable")
        if (YouTubeSearchHarness.parse("open YouTube and search for $query", true, false) != query)
            return Decision.Stop("Unsupported literal query")
        val results = snapshot.results ?: return Decision.Stop("Search results not verified")
        if (snapshot.playback != null || results.exactQuery != query ||
            results.queryFieldId != profile.queryFieldId ||
            results.containerId != profile.resultsContainerId ||
            results.topMarkerId != profile.resultsTopId ||
            results.orderedRows.size > 64 ||
            results.orderedRows.map { it.semanticIndex }.distinct().size != results.orderedRows.size ||
            results.orderedRows.map { it.semanticIndex } != results.orderedRows.indices.toList())
            return Decision.Stop("Query or top-of-results order unverified")
        for (row in results.orderedRows) {
            val explicitAd = row.resourceId == profile.adRowId && row.role == profile.adRole &&
                row.text != null && row.text in profile.adLabels && row.enabledAndVisible && !row.editable
            if (explicitAd) continue
            if (row.resourceId != profile.videoRowId || row.role != profile.videoRole ||
                !row.clickable || !row.enabledAndVisible || row.editable ||
                row.text == null || row.text.isBlank() || row.text.length > 256)
                return Decision.Stop("First eligible video is ambiguous")
            if (results.orderedRows.count { it.resourceId == profile.videoRowId && it.text == row.text } != 1)
                return Decision.Stop("First video title identity is ambiguous")
            return Decision.Click(snapshot, row)
        }
        return Decision.Stop("No verified eligible video")
    }

    /** Re-observe before dispatch. No numeric index alone grants authority. */
    fun stillCurrent(query: String, decision: Decision.Click, fresh: Snapshot, profile: Profile?): Boolean =
        plan(query, fresh, profile) == decision

    /** Verify the exact selected title in the reviewed player, not merely app visibility.
     * This establishes player identity only. It cannot prove playback started,
     * is currently playing, or completed; a separate reviewed playback-state
     * observation would be required before claiming any of those outcomes. */
    fun playerIdentityVerified(decision: Decision.Click, after: Snapshot, profile: Profile?): Boolean {
        if (profile == null || !safe(after, profile) || !safe(decision.snapshot, profile)) return false
        if (after.results != null || after.window.orientation != decision.snapshot.window.orientation ||
            after.window.revision <= decision.snapshot.window.revision) return false
        val playback = after.playback ?: return false
        return playback.rootId == profile.playerRootId && playback.titleId == profile.playerTitleId &&
            !playback.adOrAmbiguous && playback.exactTitle == decision.row.text
    }
}
