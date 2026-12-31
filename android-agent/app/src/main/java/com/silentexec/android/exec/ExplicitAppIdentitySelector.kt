package com.silentexec.android.exec

import java.text.Normalizer
import java.util.Locale

/**
 * Pure prerequisite for a future user-authorized local app picker. No Android
 * queries, model prompts, persistence, network, logs or dispatch occur here.
 * Caller-supplied rows must be a non-truncated snapshot of authorized current-profile launcher results,
 * independently obtained from ACTION_MAIN/CATEGORY_LAUNCHER and revalidated
 * immediately before any future dispatch. Do not pass these rows to inference.
 */
internal data class LocalLauncherCandidate(
    val packageName: String,
    val activityName: String,
    val label: String,
    val launcher: Boolean,
    val currentProfile: Boolean,
    val applicationEnabled: Boolean,
    val activityEnabled: Boolean,
    val exported: Boolean,
    val suspended: Boolean,
    val requiresPermission: Boolean
) {
    override fun toString(): String = "LocalLauncherCandidate(redacted)"
}

internal data class LocalLauncherIdentity(val packageName: String, val activityName: String) {
    override fun toString(): String = "LocalLauncherIdentity(redacted)"
}

/** Presentation-only choice; not an execution capability or signer stamp. */
internal class LocalLauncherChoice internal constructor(
    internal val row: LocalLauncherCandidate
) {
    val identity: LocalLauncherIdentity get() = LocalLauncherIdentity(row.packageName, row.activityName)
    val displayedLabel: String get() = row.label
    override fun toString() = "LocalLauncherChoice(redacted)"
}

internal sealed interface ExplicitAppIdentityResult {
    data object NotEligible : ExplicitAppIdentityResult
    data object NotExplicitLaunch : ExplicitAppIdentityResult
    data object ExistingTypedRoute : ExplicitAppIdentityResult
    data object NoExactMatch : ExplicitAppIdentityResult
    data object Ambiguous : ExplicitAppIdentityResult
    data object Unavailable : ExplicitAppIdentityResult
    /** Identity proposal only, never a launch authorization or a verified effect. */
    data class Candidate(val identity: LocalLauncherIdentity) : ExplicitAppIdentityResult
}

internal object ExplicitAppIdentitySelector {
    private const val MAX_GOAL_CHARS = 256
    private const val MAX_ROWS = 2048
    private const val MAX_CHOICES = 8
    private val openPhrase = Regex("""(?:open|launch|[اأ]فتح|شغل)\p{Zs}+(.+)""", RegexOption.IGNORE_CASE)
    private val packagePattern = Regex("""[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+""")
    private val classPattern = Regex("""[A-Za-z_][A-Za-z0-9_$]*(?:\.[A-Za-z_][A-Za-z0-9_$]*)+""")
    private val labelPattern = Regex("""[\p{L}\p{M}\p{N}\p{Zs}._'()\-+]+""")
    private val separator = Regex("""\p{Zs}+""")
    // Compound or conditional requests are not whole app-name commands.
    // This conservative finite grammar intentionally rejects some real labels;
    // a future explicit picker can handle unsupported names without guessing.
    private val compound = Regex(
        """(?:^|\p{Zs})(?:and|then|or|after|before|followed\p{Zs}+by|ثم|بعدها|بعدين|أو|او|بعد|قبل|و|و(?:افتح|أفتح|شغل|ابحث|أبحث|بحث|ارسل|أرسل|اضغط|أضغط|شاهد|اقرأ|أقرأ|اكتب|أكتب|شغّل))(?:\p{Zs}|$)""",
        RegexOption.IGNORE_CASE
    )
    private val selfPackages = setOf("com.silentexec.android", "com.silentexec.android.debug")

    private fun safeText(value: String): Boolean = value.none { c ->
        Character.isISOControl(c) || Character.getType(c) == Character.FORMAT.toInt() ||
            Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt()
    }

    private fun normalizeLabel(value: String): String? {
        if (value.isEmpty() || value.length > MAX_GOAL_CHARS || !safeText(value)) return null
        val nfc = Normalizer.normalize(value, Normalizer.Form.NFC).trim()
        if (nfc.isEmpty() || !labelPattern.matches(nfc)) return null
        return nfc.replace(separator, " ").lowercase(Locale.ROOT)
    }

    /** No substring, transliteration, fuzzy matching, app inference or goal decomposition. */
    private fun parseName(goal: String): String? {
        if (goal.isEmpty() || goal.length > MAX_GOAL_CHARS || !safeText(goal)) return null
        val match = openPhrase.matchEntire(goal.trim()) ?: return null
        val raw = match.groupValues[1].trim()
        val name = if (raw.lastOrNull()?.let { it in ".!?؟" } == true) raw.dropLast(1).trimEnd() else raw
        val normalized = normalizeLabel(name) ?: return null
        if (compound.containsMatchIn(normalized)) return null
        // A malformed dot-separated identifier is not a launcher label fallback.
        if (!validPackage(name) && name.contains('.') && name.none { it.isWhitespace() }) return null
        return name
    }

    private fun validPackage(value: String): Boolean =
        value.length <= 255 && packagePattern.matches(value)

    private fun validClass(value: String): Boolean =
        value.length <= 512 && classPattern.matches(value)

    /** Syntactic identity and own-package exclusion only, not component eligibility. */
    fun isAddressableIdentity(identity: LocalLauncherIdentity, hostPackage: String): Boolean =
        validPackage(hostPackage) && validPackage(identity.packageName) && validClass(identity.activityName) &&
            identity.packageName != hostPackage && identity.packageName !in selfPackages

    private fun allowed(row: LocalLauncherCandidate, hostPackage: String): Boolean =
        isAddressableIdentity(LocalLauncherIdentity(row.packageName, row.activityName), hostPackage) &&
            normalizeLabel(row.label) != null &&
            row.launcher && row.currentProfile && row.applicationEnabled &&
            row.activityEnabled && row.exported && !row.suspended && !row.requiresPermission

    /**
     * Shared exact-component selection, with no natural-language parsing or
     * fast-route dispatch. The caller owns authorization, complete
     * launcher snapshot provenance and later signer-stamp checks.
     */
    internal fun exactComponent(
        expected: LocalLauncherIdentity,
        hostPackage: String,
        snapshotComplete: Boolean,
        candidates: List<LocalLauncherCandidate>,
        rejectDuplicateRows: Boolean
    ): LocalLauncherCandidate? {
        if (!snapshotComplete || !isAddressableIdentity(expected, hostPackage) ||
            candidates.size > MAX_ROWS) return null
        if (rejectDuplicateRows && candidates.groupBy {
                LocalLauncherIdentity(it.packageName, it.activityName)
            }.values.any { it.size != 1 }) return null
        val matches = candidates.filter {
            it.packageName == expected.packageName && it.activityName == expected.activityName
        }
        val unique = if (rejectDuplicateRows) matches.singleOrNull() else matches.distinct().singleOrNull()
        return unique?.takeIf { allowed(it, hostPackage) }
    }

    /**
     * Read-only presentation list for a separately authorized local picker.
     * Different components are separate exact choices (including aliases);
     * duplicate/conflicting rows for one exact identity make the snapshot
     * unavailable, never silently choose the first. Ineligible rows are not
     * shown. No parser/known-app route lookup or model input is involved.
     */
    internal fun freezeChooserChoices(
        hostPackage: String,
        snapshotComplete: Boolean,
        candidates: List<LocalLauncherCandidate>
    ): List<LocalLauncherChoice>? {
        if (!snapshotComplete || !validPackage(hostPackage) || candidates.size > MAX_ROWS) return null
        val grouped = candidates.groupBy { LocalLauncherIdentity(it.packageName, it.activityName) }
        if (grouped.values.any { it.size != 1 }) return null
        val choices = candidates.filter { allowed(it, hostPackage) }
            .sortedWith(compareBy<LocalLauncherCandidate> { normalizeLabel(it.label) }
                .thenBy { it.packageName }.thenBy { it.activityName })
            .map(::LocalLauncherChoice)
        return java.util.Collections.unmodifiableList(choices)
    }

    /** Pure package scope for a request that has already passed preflight.
     * A whole label requires an all-launcher lookup; a valid package never does. */
    fun exactPackageScope(goal: String): String? = parseName(goal)?.takeIf(::validPackage)

    /** Recheck the original whole phrase against the actually reviewed local
     * label/package. This verifies name matching, not user consent/eligibility. */
    fun matchesReviewedName(goal: String, identity: LocalLauncherIdentity, displayedLabel: String): Boolean {
        val name = parseName(goal) ?: return false
        if (FastIntentRouter.select(goal, enabled = true, resumed = false) != null) return false
        if (validPackage(name)) return name == identity.packageName
        val expected = normalizeLabel(name) ?: return false
        return normalizeLabel(displayedLabel) == expected
    }

    /** Null means the local shape/policy check permits a later bounded lookup.
     * No app inventory is needed to evaluate this gate. */
    fun preflight(
        goal: String,
        offline: Boolean,
        interactive: Boolean,
        fastEnabled: Boolean,
        freshUserSend: Boolean
    ): ExplicitAppIdentityResult? {
        if (!offline || !interactive || !fastEnabled || !freshUserSend)
            return ExplicitAppIdentityResult.NotEligible
        if (parseName(goal) == null) return ExplicitAppIdentityResult.NotExplicitLaunch
        if (FastIntentRouter.select(goal, enabled = true, resumed = false) != null)
            return ExplicitAppIdentityResult.ExistingTypedRoute
        return null
    }

    /**
     * Ambiguous labels may offer a bounded list of *package-name draft choices*,
     * never an app launch decision. Use the same complete snapshot; do not
     * narrow by guessing or pick the first row. A choice is eligible only if
     * its whole package would independently resolve to one available launcher,
     * with no aliases/conflicting metadata anywhere in the authorized rows.
     *
     * Choosing a package only edits the draft. A fresh Send, package-scoped
     * lookup, reviewed stamp and current one-shot consent remain mandatory.
     */
    fun ambiguousPackageDraftChoices(
        goal: String,
        offline: Boolean,
        interactive: Boolean,
        fastEnabled: Boolean,
        freshUserSend: Boolean,
        hostPackage: String,
        snapshotComplete: Boolean,
        candidates: List<LocalLauncherCandidate>
    ): List<String> {
        if (select(goal, offline, interactive, fastEnabled, freshUserSend,
                hostPackage, snapshotComplete, candidates) != ExplicitAppIdentityResult.Ambiguous)
            return emptyList()
        val name = parseName(goal) ?: return emptyList()
        // A package request already names the package. Multiple launcher
        // components within it cannot be disambiguated by another package draft.
        if (validPackage(name)) return emptyList()
        val expectedLabel = normalizeLabel(name) ?: return emptyList()
        val matchingPackages = candidates.asSequence()
            .filter { normalizeLabel(it.label) == expectedLabel }
            .map { it.packageName }
            .distinct()
            .toList()
        if (matchingPackages.size > MAX_CHOICES) return emptyList()
        return matchingPackages.sorted().filter { pkg ->
            if (!validPackage(pkg) || preflight("open $pkg", true, true, true, true) != null) false
            else {
                val result = select("open $pkg", offline, interactive, fastEnabled, freshUserSend,
                    hostPackage, true, candidates.filter { it.packageName == pkg })
                result is ExplicitAppIdentityResult.Candidate
            }
        }
    }

    private fun validDraftPackages(packages: List<String>): Boolean =
        packages.size in 1..MAX_CHOICES && packages.distinct().size == packages.size &&
            packages.all { validPackage(it) && it !in selfPackages &&
                preflight("open $it", true, true, true, true) == null }

    /** Freeze the complete, bounded review list before opening any dialog. */
    fun freezePackageDraftChoices(offeredPackages: List<String>, hostPackage: String): List<String>? {
        if (!validPackage(hostPackage) || offeredPackages.size !in 1..MAX_CHOICES) return null
        val copy = offeredPackages.toList()
        if (!validDraftPackages(copy) || hostPackage in copy) return null
        return java.util.Collections.unmodifiableList(copy)
    }

    /** Draft-only selection; no consent, launch authorization or implicit Send. */
    fun draftForPackageChoice(packageName: String, offeredPackages: List<String>): String? =
        if (validDraftPackages(offeredPackages) && packageName in offeredPackages)
            "open $packageName"
        else null

    /**
     * Only a fresh, explicitly sent OFFLINE INTERACTIVE request with Fast Path
     * enabled can produce a proposal. No DRY_RUN, remote, or resumed task selects
     * an app here. The caller still owns real service/foreground and final Stop,
     * consent and checkpoint admission; this helper never authorizes dispatch.
     */
    fun select(
        goal: String,
        offline: Boolean,
        interactive: Boolean,
        fastEnabled: Boolean,
        freshUserSend: Boolean,
        hostPackage: String,
        snapshotComplete: Boolean,
        candidates: List<LocalLauncherCandidate>
    ): ExplicitAppIdentityResult {
        preflight(goal, offline, interactive, fastEnabled, freshUserSend)?.let { return it }
        val name = parseName(goal) ?: return ExplicitAppIdentityResult.NotExplicitLaunch
        if (!snapshotComplete || !validPackage(hostPackage) || candidates.size > MAX_ROWS)
            return ExplicitAppIdentityResult.Unavailable

        // A package-looking request is exact case-sensitive identity only. It
        // must never fall back to a launcher label imitating a package name.
        val packageRequest = validPackage(name)
        val label = normalizeLabel(name)
        val matches = candidates.filter { row ->
            if (packageRequest) row.packageName == name
            else label != null && normalizeLabel(row.label) == label
        }.distinct()
        if (matches.isEmpty()) return ExplicitAppIdentityResult.NoExactMatch
        // Conflicting metadata, aliases, duplicate names, and profile variants
        // are ambiguous even if one row looks unavailable. Never pick first.
        val row = matches.singleOrNull() ?: return ExplicitAppIdentityResult.Ambiguous
        if (!allowed(row, hostPackage)) return ExplicitAppIdentityResult.Unavailable
        return ExplicitAppIdentityResult.Candidate(LocalLauncherIdentity(row.packageName, row.activityName))
    }
}
