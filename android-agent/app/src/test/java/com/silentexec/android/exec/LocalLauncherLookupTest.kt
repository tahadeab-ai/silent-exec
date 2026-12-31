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
}
