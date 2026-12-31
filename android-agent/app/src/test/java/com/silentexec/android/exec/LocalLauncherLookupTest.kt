package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class LocalLauncherLookupTest {
    private val host = "com.silentexec.android.debug"
    private val req = LocalLauncherLookupRequest("open Notes", offline = true, interactive = true,
        fastEnabled = true, freshUserSend = true, localLookupApproved = true)
    private val row = LocalLauncherMetadata(
        "com.example.notes", "com.example.notes.MainActivity", "Notes",
        sameProfile = true, crossProfileForwarder = false, installed = true, instantApp = false,
        verifiedLauncherFilter = true, applicationEnabled = true, activityEnabled = true,
        exported = true, suspended = false, requiresPermission = false
    )
    private val identity = LocalLauncherIdentity(row.packageName, row.activityName)

    @Test fun noQueryForNonExplicitOrUnapprovedRequest() {
        var calls = 0
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { scope ->
            calls++
            error("Unexpected launcher query")
        })
        for (request in listOf(req.copy(localLookupApproved = false), req.copy(fastEnabled = false),
            req.copy(offline = false), req.copy(interactive = false), req.copy(freshUserSend = false))) {
            assertEquals(ExplicitAppIdentityResult.NotEligible, lookup.resolve(request))
        }
        for (goal in listOf("open Notes and search", "open com.example-notes",
            "open com.exa\u0301mple.notes", "inspect a fixture")) {
            assertEquals(ExplicitAppIdentityResult.NotExplicitLaunch, lookup.resolve(req.copy(goal = goal)))
        }
        assertEquals(ExplicitAppIdentityResult.ExistingTypedRoute, lookup.resolve(req.copy(goal = "open YouTube")))
        assertFalse(lookup.stillEligibleSelectedComponent(req.copy(localLookupApproved = false), identity))
        assertFalse(lookup.stillEligibleSelectedComponent(req, identity.copy(activityName = "bad/class")))
        assertFalse(lookup.stillEligibleSelectedComponent(req, LocalLauncherIdentity(host, "$host.Main")))
        assertEquals(0, calls)
    }

    @Test fun mappingRejectsOtherProfilesAndForwardersButKeepsIneligibleLocalEvidence() {
        val foreign = row.copy(packageName = "com.example.foreign", sameProfile = false)
        val forwarder = row.copy(packageName = "android", crossProfileForwarder = true)
        val instant = row.copy(packageName = "com.example.instant", instantApp = true)
        val missing = row.copy(packageName = "com.example.missing", installed = false)
        val mapped = checkNotNull(LocalLauncherMetadataMapper.candidates(
            listOf(foreign, forwarder, instant, missing, row), packageScope = null))
        assertEquals(1, mapped.size)
        assertEquals(identity.packageName, mapped.single().packageName)
        assertTrue(mapped.single().currentProfile && mapped.single().launcher)
        // A known instant package is not an eligible installed launcher, even
        // when it is the only label match. The platform source supplies this
        // exclusion from the actual package check before label loading.
        assertEquals(ExplicitAppIdentityResult.NoExactMatch,
            LocalLauncherLookup(host, LocalLauncherMetadataSource { listOf(row.copy(instantApp = true)) }).resolve(req))
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { listOf(row.copy(exported = false)) })
        assertEquals(ExplicitAppIdentityResult.Unavailable, lookup.resolve(req))
        // A returned local unavailable duplicate cannot turn a label into a false unique match.
        val duplicate = row.copy(packageName = "com.example.other",
            activityName = "com.example.other.MainActivity", activityEnabled = false)
        assertEquals(ExplicitAppIdentityResult.Ambiguous,
            LocalLauncherLookup(host, LocalLauncherMetadataSource { listOf(row, duplicate) }).resolve(req))
    }

    @Test fun incompleteFilterScopeOversizeOrPlatformErrorNeverProducesProposal() {
        assertNull(LocalLauncherMetadataMapper.candidates(listOf(row.copy(verifiedLauncherFilter = false)), null))
        assertNull(LocalLauncherMetadataMapper.candidates(listOf(row), "com.example.other"))
        assertNull(LocalLauncherMetadataMapper.candidates(List(2049) { row }, null))
        assertNull(LocalLauncherMetadataMapper.candidates(listOf(row.copy(label = "x".repeat(257))), null))
        assertEquals(ExplicitAppIdentityResult.Unavailable,
            LocalLauncherLookup(host, LocalLauncherMetadataSource { null }).resolve(req))
        assertEquals(ExplicitAppIdentityResult.Unavailable,
            LocalLauncherLookup(host, LocalLauncherMetadataSource { throw SecurityException("private fixture") }).resolve(req))
    }

    @Test fun ambiguousReviewChoicesUseOneSnapshotAndFreshPackageLookupStillRevalidates() {
        val other = row.copy(packageName = "com.example.other",
            activityName = "com.example.other.MainActivity")
        val scopes = mutableListOf<String?>()
        var current = listOf(row, other)
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { scope ->
            scopes.add(scope)
            if (scope == null) current else current.filter { it.packageName == scope }
        })
        val review = lookup.resolveForReview(req)
        assertEquals(ExplicitAppIdentityResult.Ambiguous, review.result)
        assertEquals(listOf(row.packageName, other.packageName).sorted(), review.packageDraftChoices)
        assertEquals(listOf<String?>(null), scopes)
        val draft = checkNotNull(ExplicitAppIdentitySelector.draftForPackageChoice(other.packageName, review.packageDraftChoices))
        // Merely choosing the draft made no extra query, and no driver exists.
        assertEquals(listOf<String?>(null), scopes)
        current = listOf(row) // app disappeared after the user had reviewed the ambiguity
        assertEquals(ExplicitAppIdentityResult.NoExactMatch, lookup.resolve(req.copy(goal = draft)))
        assertEquals(listOf(null, other.packageName), scopes)
    }

    @Test fun exactPackageInitialLookupIsScopedAndNeverFallsBackToAllLaunchers() {
        val scopes = mutableListOf<String?>()
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { scope ->
            scopes.add(scope)
            if (scope == identity.packageName) listOf(row) else emptyList()
        })
        assertEquals(ExplicitAppIdentityResult.Candidate(identity),
            lookup.resolve(req.copy(goal = "open ${identity.packageName}")))
        assertEquals(listOf(identity.packageName), scopes)
        assertEquals(ExplicitAppIdentityResult.NoExactMatch,
            lookup.resolve(req.copy(goal = "open com.Example.notes")))
        assertEquals(listOf(identity.packageName, "com.Example.notes"), scopes)
        val unexpected = LocalLauncherLookup(host, LocalLauncherMetadataSource { listOf(row) })
        assertEquals(ExplicitAppIdentityResult.Unavailable,
            unexpected.resolve(req.copy(goal = "open com.example.other")))
    }

    @Test fun exactComponentRequeryIsPackageScopedAndRequiresCurrentEligibility() {
        val scopes = mutableListOf<String?>()
        var current = listOf(row)
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { scope ->
            scopes.add(scope)
            current
        })
        assertEquals(ExplicitAppIdentityResult.Candidate(identity), lookup.resolve(req))
        assertEquals(listOf<String?>(null), scopes)
        assertTrue(lookup.stillEligibleSelectedComponent(req, identity))
        assertEquals(listOf(null, identity.packageName), scopes)
        val alias = row.copy(activityName = "com.example.notes.OtherLauncher")
        for (blocked in listOf(
            emptyList(), listOf(alias), listOf(row.copy(activityEnabled = false)),
            listOf(row.copy(applicationEnabled = false)), listOf(row.copy(exported = false)),
            listOf(row.copy(suspended = true)), listOf(row.copy(requiresPermission = true)),
            listOf(row.copy(sameProfile = false)), listOf(row.copy(crossProfileForwarder = true)),
            listOf(row.copy(verifiedLauncherFilter = false)),
            listOf(row.copy(packageName = "com.example.other")),
            listOf(row, row.copy(label = "Different"))
        )) {
            current = blocked
            assertFalse(lookup.stillEligibleSelectedComponent(req, identity))
            assertEquals(identity.packageName, scopes.last())
        }
        // A manually selected exact activity can be revalidated; the caller
        // must still bind prior explicit selection and consent. No first-match fallback.
        current = listOf(row, alias)
        assertTrue(lookup.stillEligibleSelectedComponent(req, identity))
        assertFalse(lookup.stillEligibleSelectedComponent(req, identity.copy(activityName = "com.example.notes.Missing")))
    }

    @Test fun metadataAndRequestStringRepresentationsRedactInventoryAndGoal() {
        assertFalse(row.toString().contains(row.packageName))
        assertFalse(row.toString().contains(row.label))
        assertFalse(req.toString().contains(req.goal))
    }

    private fun chooserScope(owner: Any, current: () -> LocalLauncherChooserCurrent?,
                             approved: Boolean = true, opened: Boolean = true,
                             offline: Boolean = true, interactive: Boolean = true,
                             fast: Boolean = true) =
        LocalLauncherChooserScope(owner, "session", 7, 100L,
            offline, interactive, fast, opened, approved, current)

    private fun liveChooser(owner: Any) = LocalLauncherChooserCurrent(owner, "session", 7,
        ownerCurrent = true, chooserVisible = true, offline = true, interactive = true, fastEnabled = true)

    @Test fun typedChooserRequiresCurrentExplicitOwnerAndDoesNotQueryOnDenial() {
        val owner = Any()
        var live: LocalLauncherChooserCurrent? = liveChooser(owner)
        var now = 100L
        var queries = 0
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource {
            queries++; listOf(row)
        }) { now }
        val current = { live }
        for (scope in listOf(chooserScope(owner, current, approved = false),
            chooserScope(owner, current, opened = false), chooserScope(owner, current, offline = false),
            chooserScope(owner, current, interactive = false), chooserScope(owner, current, fast = false))) {
            assertNull(lookup.chooserSnapshot(scope))
        }
        val original = liveChooser(owner)
        for (candidate in listOf(null, original.copy(owner = Any()), original.copy(sessionId = "other"),
            original.copy(draftRevision = 8), original.copy(ownerCurrent = false),
            original.copy(chooserVisible = false), original.copy(offline = false),
            original.copy(interactive = false), original.copy(fastEnabled = false))) {
            live = candidate
            assertNull(lookup.chooserSnapshot(chooserScope(owner, current)))
        }
        live = original
        now = 120_100L
        assertNull(lookup.chooserSnapshot(chooserScope(owner, current)))
        now = 99L
        assertNull(lookup.chooserSnapshot(chooserScope(owner, current)))
        assertEquals(0, queries)
        now = 120_099L
        val scope = chooserScope(owner, current)
        assertNotNull(lookup.chooserSnapshot(scope))
        assertNull("Same scope may not query another chooser snapshot", lookup.chooserSnapshot(scope))
        assertEquals(1, queries)
    }

    @Test fun typedChooserUsesExistingLauncherSourceAndExactComponentNotGoalParser() {
        val owner = Any()
        val live = liveChooser(owner)
        val scope = chooserScope(owner, { live })
        val arabic = row.copy(label = "ملاحظات")
        val alias = arabic.copy(activityName = row.packageName + ".Other", label = "ملاحظات")
        val foreign = row.copy(packageName = "com.example.foreign", sameProfile = false)
        val suspended = row.copy(packageName = "com.example.suspended", suspended = true)
        val own = row.copy(packageName = host, activityName = host + ".Main")
        val queries = mutableListOf<String?>()
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { pkg ->
            queries += pkg
            if (pkg == null) listOf(arabic, alias, foreign, suspended, own)
            else if (pkg == row.packageName) listOf(arabic, alias) else error("Unexpected package")
        }) { 101L }
        val snapshot = requireNotNull(lookup.chooserSnapshot(scope))
        assertEquals(2, snapshot.choices.size)
        assertEquals(listOf(row.packageName + ".MainActivity", row.packageName + ".Other"),
            snapshot.choices.map { it.identity.activityName })
        assertEquals(listOf(null), queries)
        try {
            (snapshot.choices as MutableList<LocalLauncherChoice>).clear()
            fail("Chooser list must be immutable")
        } catch (_: UnsupportedOperationException) {}
        assertEquals(2, snapshot.choices.size)
        val chosen = snapshot.choices.last()
        val goal = "فعّل وضع التركيز إن كان متاحاً"
        val draft = requireNotNull(lookup.chooseDraft(scope, snapshot, chosen, goal))
        assertSame(chosen, draft.choice)
        assertEquals(goal, draft.exactGoal)
        assertEquals(alias.activityName, draft.choice.identity.activityName)
        assertEquals(listOf(null, row.packageName), queries)
        // A lookalike choice not actually shown is not selectable.
        val lookalike = LocalLauncherChoice(chosen.row)
        assertNull(lookup.chooseDraft(scope, snapshot, lookalike, goal))
        for (bad in listOf("", " ", "abc\u0000", "\u202Eabc", "a\nb", "<fake>", "x".repeat(257))) {
            assertNull(lookup.chooseDraft(scope, snapshot, chosen, bad))
        }
        assertEquals(listOf(null, row.packageName), queries)
        assertFalse(draft.toString().contains(goal))
        assertFalse(chosen.toString().contains(alias.packageName))
    }

    @Test fun typedChooserRejectsDuplicateUnavailableAndIncompleteSnapshots() {
        val owner = Any()
        val live = liveChooser(owner)
        fun snapshot(rows: List<LocalLauncherMetadata>?): LocalLauncherChooserSnapshot? =
            LocalLauncherLookup(host, LocalLauncherMetadataSource { rows }) { 101L }
                .chooserSnapshot(chooserScope(owner, { live }))
        assertNull(snapshot(null))
        assertNull(snapshot(listOf(row, row)))
        assertNull(snapshot(listOf(row, row.copy(applicationEnabled = false))))
        assertNull(snapshot(listOf(row.copy(verifiedLauncherFilter = false))))
        assertEquals(0, requireNotNull(snapshot(emptyList())).choices.size)
        assertEquals(0, requireNotNull(snapshot(listOf(row.copy(exported = false),
            row.copy(packageName = "com.example.noauth", requiresPermission = true)))).choices.size)
        assertNull(snapshot(List(2049) { row }))
    }

    @Test fun typedDraftRejectsStaleOwnerRevisionExpiryAndChangedComponentMetadata() {
        val owner = Any()
        var live = liveChooser(owner)
        var now = 101L
        var rows = listOf(row)
        val queries = mutableListOf<String?>()
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { pkg ->
            queries += pkg
            rows
        }) { now }
        val scope = chooserScope(owner, { live })
        val snapshot = requireNotNull(lookup.chooserSnapshot(scope))
        val choice = snapshot.choices.single()
        val draft = requireNotNull(lookup.chooseDraft(scope, snapshot, choice, "Enable focus mode"))
        assertEquals(listOf(null, row.packageName), queries)
        for (changed in listOf(emptyList(), listOf(row.copy(label = "Renamed")),
            listOf(row.copy(activityEnabled = false)), listOf(row.copy(activityName = row.packageName + ".New")),
            listOf(row, row), listOf(row, row.copy(label = "Other")),
            listOf(row, row.copy(activityName = row.packageName + ".Alias"),
                row.copy(activityName = row.packageName + ".Alias", label = "Ambiguous alias")),
            listOf(row.copy(packageName = "com.example.wrong")))) {
            rows = changed
            assertNull(lookup.revalidateChooserDraft(scope, draft))
        }
        rows = listOf(row)
        val original = live
        val before = queries.size
        val newScope = chooserScope(owner, { live })
        assertNull(lookup.revalidateChooserDraft(newScope, draft))
        assertNull(lookup.chooseDraft(newScope, snapshot, choice, draft.exactGoal))
        live = original.copy(draftRevision = 8)
        assertNull(lookup.revalidateChooserDraft(scope, draft))
        live = original.copy(chooserVisible = false)
        assertNull(lookup.revalidateChooserDraft(scope, draft))
        live = original
        now = 120_100L
        assertNull(lookup.revalidateChooserDraft(scope, draft))
        assertEquals(before, queries.size)
        now = 102L
        assertSame(draft, lookup.revalidateChooserDraft(scope, draft))
    }

    @Test fun chooserRechecksOwnerAfterActualSnapshotAndRequery() {
        val owner = Any()
        var live = liveChooser(owner)
        var invalidate = true
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource {
            if (invalidate) live = live.copy(ownerCurrent = false)
            listOf(row)
        }) { 101L }
        assertNull(lookup.chooserSnapshot(chooserScope(owner, { live })))
        live = liveChooser(owner)
        invalidate = false
        val scope = chooserScope(owner, { live })
        val snapshot = requireNotNull(lookup.chooserSnapshot(scope))
        invalidate = true
        assertNull(lookup.chooseDraft(scope, snapshot, snapshot.choices.single(), "Toggle focus"))
    }

    @Test fun legacyExactComponentReproofStillCollapsesIdenticalRowsButRejectsConflicts() {
        val duplicate = LocalLauncherLookup(host, LocalLauncherMetadataSource { listOf(row, row) })
        assertTrue(duplicate.stillEligibleSelectedComponent(req, identity))
        val conflict = LocalLauncherLookup(host, LocalLauncherMetadataSource { listOf(row, row.copy(label = "Other")) })
        assertFalse(conflict.stillEligibleSelectedComponent(req, identity))
    }

    @Test fun forgedMatchingSnapshotAndChoiceCannotBecomeDraftBeforeOrAfterActualIssuance() {
        val owner = Any()
        val live = liveChooser(owner)
        val scope = chooserScope(owner, { live })
        val queries = mutableListOf<String?>()
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { pkg ->
            queries += pkg
            listOf(row)
        }) { 101L }
        val fakeRow = requireNotNull(LocalLauncherMetadataMapper.candidates(listOf(row), null)).single()
        val fakeChoice = LocalLauncherChoice(fakeRow)
        val fakeSnapshot = LocalLauncherChooserSnapshot(scope, listOf(fakeChoice))
        val fakeDraft = LocalLauncherGoalDraft(fakeSnapshot, fakeChoice, "Enable focus")
        assertNull(lookup.chooseDraft(scope, fakeSnapshot, fakeChoice, fakeDraft.exactGoal))
        assertNull(lookup.revalidateChooserDraft(scope, fakeDraft))
        assertTrue(queries.isEmpty())

        val genuine = requireNotNull(lookup.chooserSnapshot(scope))
        val genuineChoice = genuine.choices.single()
        assertEquals(fakeChoice.identity, genuineChoice.identity)
        assertEquals(fakeChoice.displayedLabel, genuineChoice.displayedLabel)
        val copiedSnapshot = LocalLauncherChooserSnapshot(scope, listOf(genuineChoice))
        assertNull(lookup.chooseDraft(scope, fakeSnapshot, fakeChoice, fakeDraft.exactGoal))
        assertNull(lookup.revalidateChooserDraft(scope, fakeDraft))
        assertNull(lookup.chooseDraft(scope, copiedSnapshot, genuineChoice, fakeDraft.exactGoal))
        assertNull(lookup.revalidateChooserDraft(scope,
            LocalLauncherGoalDraft(copiedSnapshot, genuineChoice, fakeDraft.exactGoal)))
        assertNull(lookup.chooseDraft(scope, genuine, fakeChoice, fakeDraft.exactGoal))
        assertEquals(listOf(null), queries)

        val draft = requireNotNull(lookup.chooseDraft(scope, genuine, genuineChoice, fakeDraft.exactGoal))
        assertEquals(listOf(null, row.packageName), queries)
        val forgedDraftWithRealRow = LocalLauncherGoalDraft(genuine, genuineChoice, draft.exactGoal)
        assertNull(lookup.revalidateChooserDraft(scope, forgedDraftWithRealRow))
        assertEquals(listOf(null, row.packageName), queries)
        var foreignQueries = 0
        val otherLookup = LocalLauncherLookup(host, LocalLauncherMetadataSource {
            foreignQueries++; listOf(row)
        }) { 101L }
        assertNull(otherLookup.chooseDraft(scope, genuine, genuineChoice, draft.exactGoal))
        assertNull(otherLookup.revalidateChooserDraft(scope, draft))
        assertEquals(0, foreignQueries)
        val claimedButUnissued = chooserScope(owner, { live })
        assertTrue(claimedButUnissued.claimSnapshot(101L))
        val unissued = LocalLauncherChooserSnapshot(claimedButUnissued, listOf(genuineChoice))
        assertNull(lookup.chooseDraft(claimedButUnissued, unissued, genuineChoice, draft.exactGoal))
        assertEquals(listOf(null, row.packageName), queries)
        val later = requireNotNull(lookup.chooserSnapshot(chooserScope(owner, { live })))
        assertNotSame(genuine, later)
        assertNull(lookup.revalidateChooserDraft(scope, draft))
        assertEquals(listOf(null, row.packageName, null), queries)
    }

    @Test fun laterActualChooserIssuanceWinsOverEarlierSourceRead() {
        val owner = Any()
        val live = liveChooser(owner)
        val laterScope = chooserScope(owner, { live })
        var later: LocalLauncherChooserSnapshot? = null
        lateinit var lookup: LocalLauncherLookup
        var first = true
        lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { pkg ->
            if (pkg == null && first) {
                first = false
                // Reentrant source response simulates a later actual query
                // completing first. There must be no lookup lock over source IO.
                later = lookup.chooserSnapshot(laterScope)
            }
            listOf(row)
        }) { 101L }
        assertNull(lookup.chooserSnapshot(chooserScope(owner, { live })))
        val issued = requireNotNull(later)
        assertNotNull(lookup.chooseDraft(laterScope, issued, issued.choices.single(), "Enable focus"))
    }

    @Test fun laterDraftChoiceCannotBeOverwrittenByEarlierRequery() {
        val owner = Any()
        val live = liveChooser(owner)
        val scope = chooserScope(owner, { live })
        lateinit var lookup: LocalLauncherLookup
        lateinit var issued: LocalLauncherChooserSnapshot
        var later: LocalLauncherGoalDraft? = null
        var firstPackageRead = true
        var packageReads = 0
        lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { pkg ->
            if (pkg != null) {
                packageReads++
                if (firstPackageRead) {
                    firstPackageRead = false
                    later = lookup.chooseDraft(scope, issued, issued.choices.single(), "Latest goal")
                }
            }
            listOf(row)
        }) { 101L }
        issued = requireNotNull(lookup.chooserSnapshot(scope))
        assertNull(lookup.chooseDraft(scope, issued, issued.choices.single(), "Earlier goal"))
        val latest = requireNotNull(later)
        assertEquals("Latest goal", latest.exactGoal)
        assertEquals(2, packageReads)
        assertSame(latest, lookup.revalidateChooserDraft(scope, latest))
        assertEquals(3, packageReads)
    }

    private inner class StagedFixture {
        val owner = Any()
        var now = 101L
        var chooserLive: LocalLauncherChooserCurrent? = liveChooser(owner)
        val queries = mutableListOf<String?>()
        var returnedRows: List<LocalLauncherMetadata>? = listOf(row)
        val lookup = LocalLauncherLookup(host, LocalLauncherMetadataSource { pkg ->
            queries += pkg
            returnedRows
        }) { now }
        val chooser = chooserScope(owner, { chooserLive })
        val snapshot = requireNotNull(lookup.chooserSnapshot(chooser))
        val goal = "فعّل وضع التركيز إذا كان متاحاً"
        val draft = requireNotNull(lookup.chooseDraft(chooser, snapshot, snapshot.choices.single(), goal))
        val stamp = LocalLauncherReviewStamp(identity, row.label, 10001, 2, 10, 11, "a".repeat(64))
        val selection = requireNotNull(lookup.stageChooserDraft(chooser, draft, stamp))
        var current: LocalLauncherOpenReviewCurrent? = LocalLauncherOpenReviewCurrent(
            selection, owner, "session", 7, goal, ownerCurrent = true,
            reviewVisible = true, offline = true, interactive = true, fastEnabled = true,
            historyReady = true, runtimeIdle = true, checkpointEmpty = true,
            attachmentsEmpty = true, serviceConnected = true)
        var reads = 0
        fun closeChooser() {
            chooserLive = null
            queries.clear()
        }
        fun review() = LocalLauncherOpenReviewScope(selection, now) { current }
        fun read(id: LocalLauncherIdentity): LocalLauncherReviewStamp {
            assertEquals(identity, id)
            reads++
            return stamp
        }
    }

    @Test fun actualIssuedStageIsDraftOnlyAndDistinctReviewRequeriesAfterChooserCloses() {
        val f = StagedFixture()
        assertNull("Same issued chooser draft cannot stage twice",
            f.lookup.stageChooserDraft(f.chooser, f.draft, f.stamp))
        f.closeChooser()
        assertNull(f.lookup.revalidateChooserDraft(f.chooser, f.draft))
        val scope = f.review()
        val candidate = requireNotNull(f.lookup.prepareOpenReview(scope, f::read))
        assertSame(f.selection, candidate.selection)
        assertEquals(f.goal, candidate.selection.exactGoal)
        assertEquals(f.stamp, candidate.stamp)
        assertEquals(listOf(identity.packageName, identity.packageName), f.queries)
        assertEquals(1, f.reads)
        assertNull(f.lookup.prepareOpenReview(scope, f::read))
        val forged = LocalLauncherOpenReviewCandidate(scope, f.selection)
        assertFalse(f.lookup.takeOpenReviewCandidate(scope, forged))
        assertTrue(f.lookup.takeOpenReviewCandidate(scope, candidate))
        assertFalse(f.lookup.takeOpenReviewCandidate(scope, candidate))
        assertFalse(candidate.toString().contains(f.goal))
        assertFalse(f.selection.toString().contains(identity.packageName))
    }

    @Test fun forgedStagedSelectionCannotReproveEvenWithMatchingAllValues() {
        val f = StagedFixture()
        f.closeChooser()
        val actual = f.selection
        val fake = LocalLauncherStagedSelection(actual.owner, actual.sessionId, actual.draftRevision,
            actual.exactGoal, actual.row, actual.stamp, actual.stagedAtMs)
        f.current = requireNotNull(f.current).copy(stagedSelection = fake)
        val forgedScope = LocalLauncherOpenReviewScope(fake, f.now) { f.current }
        assertNull(f.lookup.prepareOpenReview(forgedScope, f::read))
        assertEquals(0, f.reads)
        assertTrue(f.queries.isEmpty())
    }

    @Test fun reviewRejectsAllStaleFactsAndDoesNotReviveAfterObservedInvalidity() {
        val f = StagedFixture()
        f.closeChooser()
        val live = requireNotNull(f.current)
        val invalid = listOf(null, live.copy(owner = Any()), live.copy(sessionId = "other"),
            live.copy(draftRevision = 8), live.copy(exactGoal = "changed"), live.copy(ownerCurrent = false),
            live.copy(reviewVisible = false), live.copy(offline = false), live.copy(interactive = false),
            live.copy(fastEnabled = false), live.copy(historyReady = false), live.copy(runtimeIdle = false),
            live.copy(checkpointEmpty = false), live.copy(attachmentsEmpty = false),
            live.copy(serviceConnected = false))
        for (value in invalid) {
            val scope = f.review()
            f.current = value
            assertNull(f.lookup.prepareOpenReview(scope, f::read))
            f.current = live
            assertNull("Observed invalidity permanently revokes this exact scope",
                f.lookup.prepareOpenReview(scope, f::read))
        }
        assertEquals(0, f.reads)
        assertTrue(f.queries.isEmpty())
        val clock = f.review()
        assertTrue(clock.valid(f.now + 1))
        assertFalse(clock.valid(f.now))
        assertFalse(clock.valid(f.now + 2))
        f.now = f.selection.stagedAtMs + 120_000L
        assertNull(f.lookup.prepareOpenReview(f.review(), f::read))
        assertEquals(0, f.reads)
        assertTrue(f.queries.isEmpty())
    }

    @Test fun openReviewReprovesExactCurrentMetadataAndFullStampBeforeAndAfter() {
        val f = StagedFixture()
        f.closeChooser()
        for (bad in listOf(null, emptyList(), listOf(row, row),
            listOf(row.copy(label = "Changed")), listOf(row.copy(suspended = true)),
            listOf(row.copy(sameProfile = false)), listOf(row.copy(activityName = row.packageName + ".Other")),
            listOf(row.copy(requiresPermission = true)))) {
            f.returnedRows = bad
            assertNull(f.lookup.prepareOpenReview(f.review(), f::read))
        }
        assertEquals(0, f.reads)
        f.returnedRows = listOf(row)
        for (changed in listOf(f.stamp.copy(uid = 10002), f.stamp.copy(versionCode = 3),
            f.stamp.copy(lastUpdateTime = 12), f.stamp.copy(currentSignerSha256Set = "b".repeat(64)))) {
            assertNull(f.lookup.prepareOpenReview(f.review()) { changed })
        }
        assertNull(f.lookup.prepareOpenReview(f.review()) {
            f.returnedRows = listOf(row.copy(exported = false))
            f.stamp
        })
        f.returnedRows = listOf(row)
        val live = requireNotNull(f.current)
        assertNull(f.lookup.prepareOpenReview(f.review()) {
            f.current = live.copy(reviewVisible = false)
            f.stamp
        })
        f.current = live
        assertTrue(f.queries.all { it == identity.packageName })
        val scope = f.review()
        val candidate = requireNotNull(f.lookup.prepareOpenReview(scope, f::read))
        scope.revoke()
        assertFalse(f.lookup.takeOpenReviewCandidate(scope, candidate))
    }

    @Test fun newerReviewOrNewChooserRevokesPriorCandidateAndNoLatePublication() {
        val f = StagedFixture()
        f.closeChooser()
        val firstScope = f.review()
        val first = requireNotNull(f.lookup.prepareOpenReview(firstScope, f::read))
        val secondScope = f.review()
        val second = requireNotNull(f.lookup.prepareOpenReview(secondScope, f::read))
        assertFalse(f.lookup.takeOpenReviewCandidate(firstScope, first))
        assertTrue(f.lookup.takeOpenReviewCandidate(secondScope, second))
        val oldScope = f.review()
        var newer: LocalLauncherOpenReviewCandidate? = null
        val latestScope = f.review()
        assertNull(f.lookup.prepareOpenReview(oldScope) {
            newer = f.lookup.prepareOpenReview(latestScope, f::read)
            f.stamp
        })
        assertTrue(f.lookup.takeOpenReviewCandidate(latestScope, requireNotNull(newer)))
        val finalScope = f.review()
        val last = requireNotNull(f.lookup.prepareOpenReview(finalScope, f::read))
        f.chooserLive = liveChooser(f.owner)
        requireNotNull(f.lookup.chooserSnapshot(chooserScope(f.owner, { f.chooserLive })))
        assertFalse(f.lookup.takeOpenReviewCandidate(finalScope, last))
    }

    @Test fun typedProductLaunchReproofUsesExactIssuedStageAndPackageOnly() {
        val f = StagedFixture()
        f.closeChooser()
        assertTrue(f.lookup.stillEligibleProductStage(f.selection))
        assertEquals(listOf(identity.packageName), f.queries)
        val actual = f.selection
        val forged = LocalLauncherStagedSelection(actual.owner, actual.sessionId, actual.draftRevision,
            actual.exactGoal, actual.row, actual.stamp, actual.stagedAtMs)
        assertFalse(f.lookup.stillEligibleProductStage(forged))
        assertEquals(1, f.queries.size)
        for (rows in listOf(null, emptyList(), listOf(row, row), listOf(row.copy(label = "Changed")),
            listOf(row.copy(sameProfile = false)), listOf(row.copy(suspended = true)),
            listOf(row.copy(activityName = row.packageName + ".Other")))) {
            f.returnedRows = rows
            assertFalse(f.lookup.stillEligibleProductStage(actual))
        }
        assertTrue(f.queries.all { it == identity.packageName })
        f.returnedRows = listOf(row)
        f.chooserLive = liveChooser(f.owner)
        requireNotNull(f.lookup.chooserSnapshot(chooserScope(f.owner, { f.chooserLive })))
        assertFalse(f.lookup.stillEligibleProductStage(actual))
    }
}
