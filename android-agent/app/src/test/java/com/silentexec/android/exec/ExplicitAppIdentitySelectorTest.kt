package com.silentexec.android.exec

import org.junit.Assert.*
import org.junit.Test

class ExplicitAppIdentitySelectorTest {
    private fun row(packageName: String = "com.example.notes", label: String = "Notes") =
        LocalLauncherCandidate(packageName, "$packageName.MainActivity", label,
            launcher = true, currentProfile = true, applicationEnabled = true,
            activityEnabled = true, exported = true, suspended = false, requiresPermission = false)

    private fun select(
        goal: String,
        rows: List<LocalLauncherCandidate> = listOf(row()),
        offline: Boolean = true,
        interactive: Boolean = true,
        fastEnabled: Boolean = true,
        freshUserSend: Boolean = true,
        snapshotComplete: Boolean = true,
        hostPackage: String = "com.silentexec.android.debug"
    ): ExplicitAppIdentityResult = ExplicitAppIdentitySelector.select(
        goal, offline, interactive, fastEnabled, freshUserSend, hostPackage, snapshotComplete, rows
    )

    private fun assertCandidate(result: ExplicitAppIdentityResult, expected: LocalLauncherCandidate) {
        assertTrue(result is ExplicitAppIdentityResult.Candidate)
        val identity = (result as ExplicitAppIdentityResult.Candidate).identity
        assertEquals(expected.packageName, identity.packageName)
        assertEquals(expected.activityName, identity.activityName)
    }

    @Test fun uniqueWholeLabelAndExactPackageResolveOnlyOneIdentity() {
        val notes = row()
        val cafe = row("com.example.cafe", "Café  Notes")
        val arabic = row("com.example.tasks", "المهام")
        val rows = listOf(notes, cafe, arabic)
        assertCandidate(select("  Open NOTES!  ", rows), notes)
        assertCandidate(select("launch com.example.notes", rows), notes)
        assertCandidate(select("open Cafe\u0301 Notes", rows), cafe)
        assertCandidate(select("افتح المهام", rows), arabic)
        assertCandidate(select("شغل com.example.tasks؟", rows), arabic)
        assertEquals(ExplicitAppIdentityResult.NoExactMatch, select("open Note", rows))
        assertEquals(ExplicitAppIdentityResult.NoExactMatch, select("open Notes app", rows))
        assertEquals(ExplicitAppIdentityResult.NoExactMatch, select("open com.Example.notes", rows))
    }

    @Test fun noFuzzyPackageLabelFallbackOrKnownTypedRouteSubstitution() {
        val spoof = row("com.example.spoof", "com.example.notes")
        assertEquals(ExplicitAppIdentityResult.NoExactMatch,
            select("open com.example.notes", listOf(spoof)))
        assertCandidate(select("open com.example.notes", listOf(spoof, row())), row())
        val knownSpoof = row("com.example.spoof", "YouTube")
        assertEquals(ExplicitAppIdentityResult.ExistingTypedRoute, select("open YouTube", listOf(knownSpoof)))
        assertEquals(ExplicitAppIdentityResult.ExistingTypedRoute, select("افتح واتساب", listOf(row())))
        assertEquals(ExplicitAppIdentityResult.ExistingTypedRoute, select("open phone settings", listOf(row())))
    }

    @Test fun reviewedLabelOrPackageMustStillMatchTheOriginalWholeRequest() {
        val id = LocalLauncherIdentity("com.example.notes", "com.example.notes.MainActivity")
        assertTrue(ExplicitAppIdentitySelector.matchesReviewedName("open NOTES", id, "Notes"))
        assertFalse(ExplicitAppIdentitySelector.matchesReviewedName("open Notes", id, "Renamed Notes"))
        assertTrue(ExplicitAppIdentitySelector.matchesReviewedName("open com.example.notes", id, "Renamed Notes"))
        assertFalse(ExplicitAppIdentitySelector.matchesReviewedName("open com.example.other", id, "com.example.other"))
        assertFalse(ExplicitAppIdentitySelector.matchesReviewedName("open YouTube", id, "YouTube"))
        assertFalse(ExplicitAppIdentitySelector.matchesReviewedName("open Notes and search", id, "Notes and search"))
    }

    @Test fun malformedDottedTokensCannotFallBackToSpoofLabels() {
        for (label in listOf("com.example-notes", "com.exa\u0301mple.notes", "com.example_notes+app",
            "com..example", "com.example/notes", "com.example:notes")) {
            assertEquals(ExplicitAppIdentityResult.NotExplicitLaunch,
                select("open $label", listOf(row("com.example.spoof", label))))
        }
    }

    @Test fun ambiguityFailsEvenForUnavailableAliasesAndConflictingMetadata() {
        val notes = row()
        val duplicateLabel = row("com.example.other", " NOTES ")
        assertEquals(ExplicitAppIdentityResult.Ambiguous, select("open Notes", listOf(notes, duplicateLabel)))
        assertEquals(ExplicitAppIdentityResult.Ambiguous,
            select("open Notes", listOf(notes, duplicateLabel.copy(activityEnabled = false))))
        val alias = notes.copy(activityName = "com.example.notes.Alias")
        assertEquals(ExplicitAppIdentityResult.Ambiguous, select("open com.example.notes", listOf(notes, alias)))
        val conflicting = notes.copy(exported = false)
        assertEquals(ExplicitAppIdentityResult.Ambiguous, select("open Notes", listOf(notes, conflicting)))
        // Identical repeated platform rows do not represent a different component.
        assertCandidate(select("open Notes", listOf(notes, notes.copy())), notes)
    }

    @Test fun indistinguishableBudgetLabelsYieldDraftChoicesButNeverASelectedIdentity() {
        val first = row("com.fixture.first", "Budget")
        val second = row("com.fixture.second", "Budget")
        val matching = listOf(second, first)
        assertEquals(ExplicitAppIdentityResult.Ambiguous, select("open Budget", matching))
        val choices = ExplicitAppIdentitySelector.ambiguousPackageDraftChoices(
            "open Budget", true, true, true, true, "com.silentexec.android.debug", true, matching)
        assertEquals(listOf(first.packageName, second.packageName), choices)
        assertEquals("open com.fixture.second",
            ExplicitAppIdentitySelector.draftForPackageChoice(second.packageName, choices))
        assertNull(ExplicitAppIdentitySelector.draftForPackageChoice("com.fixture.unoffered", choices))
        assertNull(ExplicitAppIdentitySelector.draftForPackageChoice("com.fixture.second and search", choices))
        assertNull(ExplicitAppIdentitySelector.draftForPackageChoice(first.packageName, choices + first.packageName))
        val mutableChoices = choices.toMutableList()
        val frozen = checkNotNull(ExplicitAppIdentitySelector.freezePackageDraftChoices(
            mutableChoices, "com.silentexec.android.debug"))
        mutableChoices.clear()
        assertEquals(choices, frozen)
        assertTrue(runCatching { (frozen as MutableList<String>).clear() }.isFailure)
        assertNull(ExplicitAppIdentitySelector.freezePackageDraftChoices(emptyList(), "com.silentexec.android.debug"))
        assertNull(ExplicitAppIdentitySelector.freezePackageDraftChoices(choices + first.packageName, "com.silentexec.android.debug"))
        assertNull(ExplicitAppIdentitySelector.freezePackageDraftChoices(choices + "bad/package", "com.silentexec.android.debug"))
        assertNull(ExplicitAppIdentitySelector.freezePackageDraftChoices(choices + "com.fixture.host", "com.fixture.host"))
        assertNull(ExplicitAppIdentitySelector.freezePackageDraftChoices((1..9).map { "com.fixture.app$it" }, "com.silentexec.android.debug"))
        // A real syntactically valid long package is preserved without ellipsis or mutation.
        val longPackage = "com.fixture." + "a".repeat(230)
        assertEquals(listOf(longPackage), ExplicitAppIdentitySelector.freezePackageDraftChoices(
            listOf(longPackage), "com.silentexec.android.debug"))
    }

    @Test fun ambiguityChoicesNeverNarrowAnIncompleteSnapshotOrCompoundGoal() {
        val first = row("com.fixture.first", "Budget")
        val second = row("com.fixture.second", "Budget")
        val alias = second.copy(activityName = "com.fixture.second.Other", label = "Other launcher")
        fun choices(goal: String, rows: List<LocalLauncherCandidate>, complete: Boolean = true,
                    offline: Boolean = true) =
            ExplicitAppIdentitySelector.ambiguousPackageDraftChoices(
                goal, offline, true, true, true, "com.silentexec.android.debug", complete, rows)
        assertEquals(listOf(first.packageName), choices("open Budget", listOf(first, second, alias)))
        assertEquals(listOf(first.packageName), choices("open Budget", listOf(first, second.copy(exported = false))))
        assertTrue(choices("open Budget and search groceries", listOf(first, second)).isEmpty())
        assertTrue(choices("افتح Budget ثم ابحث", listOf(first, second)).isEmpty())
        assertTrue(choices("open Budget", listOf(first, second), complete = false).isEmpty())
        assertTrue(choices("open Budget", listOf(first, second), offline = false).isEmpty())
        assertTrue(choices("open com.fixture.second", listOf(second, alias)).isEmpty())
        assertTrue(choices("open Budget", (1..9).map { row("com.fixture.app$it", "Budget") }).isEmpty())
    }

    @Test fun disallowedOrMalformedComponentsNeverBecomeProposals() {
        val n = row()
        for (blocked in listOf(
            n.copy(launcher = false), n.copy(currentProfile = false),
            n.copy(applicationEnabled = false), n.copy(activityEnabled = false),
            n.copy(exported = false), n.copy(suspended = true), n.copy(requiresPermission = true),
            n.copy(packageName = "com.example..notes"), n.copy(activityName = "bad/class"),
            row("com.silentexec.android", "Notes"), row("com.silentexec.android.debug", "Notes"),
            row("com.custom.host", "Notes")
        )) {
            assertEquals(ExplicitAppIdentityResult.Unavailable,
                select("open Notes", listOf(blocked), hostPackage = "com.custom.host"))
        }
        assertEquals(ExplicitAppIdentityResult.Unavailable, select("open Notes", hostPackage = "invalid"))
        assertEquals(ExplicitAppIdentityResult.Unavailable, select("open Notes", snapshotComplete = false))
        assertEquals(ExplicitAppIdentityResult.Unavailable, select("open Notes", List(2049) { n }))
    }

    @Test fun onlyFreshExplicitOfflineInteractiveSendWithFastPathCanSelect() {
        assertEquals(ExplicitAppIdentityResult.NotEligible, select("open Notes", offline = false))
        assertEquals(ExplicitAppIdentityResult.NotEligible, select("open Notes", interactive = false))
        assertEquals(ExplicitAppIdentityResult.NotEligible, select("open Notes", fastEnabled = false))
        assertEquals(ExplicitAppIdentityResult.NotEligible, select("open Notes", freshUserSend = false))
    }

    @Test fun compoundAmbiguousAndHostileGoalSyntaxIsNotAWholeLaunch() {
        for (goal in listOf(
            "open Notes and search", "open Notes then type", "open Notes or Calendar",
            "open Notes and open Calendar", "open Notes after Calendar",
            "افتح المهام ثم اكتب", "افتح المهام وابحث عن كلمة", "افتح المهام و ابحث",
            "open Notes, Calendar", "open Notes; click", "open https://example.com",
            "open com.example..notes", "open Notes\nlaunch Calendar", "open No\u202Etes",
            "please open Notes", "open", "open " + "x".repeat(256)
        )) assertEquals(goal, ExplicitAppIdentityResult.NotExplicitLaunch, select(goal))
    }

    @Test fun resultAndSnapshotStringRepresentationsDoNotExposeAppInventory() {
        val n = row()
        val result = select("open Notes")
        assertFalse(n.toString().contains(n.packageName))
        assertFalse(n.toString().contains(n.label))
        assertFalse(result.toString().contains(n.packageName))
        assertFalse(result.toString().contains(n.activityName))
    }
}
