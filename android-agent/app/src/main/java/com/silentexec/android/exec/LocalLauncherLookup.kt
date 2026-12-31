package com.silentexec.android.exec

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.lang.ref.WeakReference

/** Explicit local lookup authorization is separate from future launch authorization. */
internal data class LocalLauncherLookupRequest(
    val goal: String,
    val offline: Boolean,
    val interactive: Boolean,
    val fastEnabled: Boolean,
    val freshUserSend: Boolean,
    val localLookupApproved: Boolean
) {
    override fun toString(): String = "LocalLauncherLookupRequest(redacted)"
}

/** Synthetic seam for the bounded platform query; never emit these rows in a trace. */
internal data class LocalLauncherMetadata(
    val packageName: String,
    val activityName: String,
    val label: String,
    val sameProfile: Boolean,
    val crossProfileForwarder: Boolean,
    val installed: Boolean,
    val instantApp: Boolean,
    val verifiedLauncherFilter: Boolean,
    val applicationEnabled: Boolean,
    val activityEnabled: Boolean,
    val exported: Boolean,
    val suspended: Boolean,
    val requiresPermission: Boolean
) {
    override fun toString(): String = "LocalLauncherMetadata(redacted)"
}

/**
 * Null represents an unavailable/incomplete result, not an empty installed set.
 * Implementations must restrict to ACTION_MAIN/CATEGORY_LAUNCHER and the
 * authorized current profile; a non-null package restricts to that package.
 */
internal fun interface LocalLauncherMetadataSource {
    fun query(packageName: String?): List<LocalLauncherMetadata>?
}

internal object LocalLauncherMetadataMapper {
    const val MAX_ROWS = 2048

    fun candidates(rows: List<LocalLauncherMetadata>, packageScope: String?): List<LocalLauncherCandidate>? {
        if (rows.size > MAX_ROWS) return null
        val result = ArrayList<LocalLauncherCandidate>(rows.size)
        for (row in rows) {
            if (!row.sameProfile || row.crossProfileForwarder || !row.installed || row.instantApp) continue
            // Unexpected scope or missing launcher proof cannot be silently
            // dropped; either could create a falsely unique match.
            if (!row.verifiedLauncherFilter ||
                (packageScope != null && row.packageName != packageScope) ||
                row.packageName.isBlank() || row.activityName.isBlank() || row.label.isBlank() ||
                row.packageName.length > 255 || row.activityName.length > 512 || row.label.length > 256) return null
            result += LocalLauncherCandidate(
                row.packageName, row.activityName, row.label, launcher = true, currentProfile = true,
                applicationEnabled = row.applicationEnabled, activityEnabled = row.activityEnabled,
                exported = row.exported, suspended = row.suspended, requiresPermission = row.requiresPermission
            )
        }
        return result
    }
}

/** Review-only local result, never a model input, trace or persisted record. */
internal class LocalLauncherReviewResolution(
    val result: ExplicitAppIdentityResult,
    packageDraftChoices: List<String> = emptyList()
) {
    val packageDraftChoices: List<String> =
        java.util.Collections.unmodifiableList(packageDraftChoices.toList())
    override fun toString() = "LocalLauncherReviewResolution(redacted)"
}

/**
 * Read-only chooser prerequisite, never launch/click consent. Future
 * MainActivity issuer must bind [current] to the actual visible/pending
 * chooser owner, current session, draft revision and settings. A model,
 * imported message or background task cannot be an issuer. No such product
 * UI issuer is wired yet; this is an internal dependency only.
 */
internal data class LocalLauncherChooserCurrent(
    val owner: Any,
    val sessionId: String,
    val draftRevision: Long,
    val ownerCurrent: Boolean,
    val chooserVisible: Boolean,
    val offline: Boolean,
    val interactive: Boolean,
    val fastEnabled: Boolean
) {
    override fun toString() = "LocalLauncherChooserCurrent(redacted)"
}

internal class LocalLauncherChooserScope(
    val owner: Any,
    val sessionId: String,
    val draftRevision: Long,
    val openedAtMs: Long,
    val offline: Boolean,
    val interactive: Boolean,
    val fastEnabled: Boolean,
    val userOpenedPicker: Boolean,
    val localLookupApproved: Boolean,
    private val current: () -> LocalLauncherChooserCurrent?
) {
    private val snapshotClaimed = AtomicBoolean(false)

    internal fun valid(nowMs: Long): Boolean {
        if (sessionId.isBlank() || draftRevision < 0 || openedAtMs < 0 ||
            nowMs < openedAtMs || nowMs - openedAtMs >= 120_000L ||
            !offline || !interactive || !fastEnabled || !userOpenedPicker || !localLookupApproved) return false
        val live = runCatching { current() }.getOrNull() ?: return false
        return live.owner === owner && live.sessionId == sessionId &&
            live.draftRevision == draftRevision && live.ownerCurrent && live.chooserVisible &&
            live.offline && live.interactive && live.fastEnabled
    }

    internal fun claimSnapshot(nowMs: Long): Boolean =
        valid(nowMs) && snapshotClaimed.compareAndSet(false, true)
    internal fun hasSnapshotClaim(): Boolean = snapshotClaimed.get()
    override fun toString() = "LocalLauncherChooserScope(redacted)"
}

internal class LocalLauncherChooserSnapshot internal constructor(
    internal val scope: LocalLauncherChooserScope,
    choices: List<LocalLauncherChoice>
) {
    val choices: List<LocalLauncherChoice> =
        java.util.Collections.unmodifiableList(choices.toList())
    override fun toString() = "LocalLauncherChooserSnapshot(redacted)"
}

internal class LocalLauncherGoalDraft internal constructor(
    internal val snapshot: LocalLauncherChooserSnapshot,
    val choice: LocalLauncherChoice,
    val exactGoal: String
) {
    override fun toString() = "LocalLauncherGoalDraft(redacted)"
}

private fun validProductGoal(goal: String): Boolean =
    goal.isNotBlank() && goal.length <= 256 && goal.none { c ->
        Character.isISOControl(c) || Character.getType(c) == Character.FORMAT.toInt() ||
            Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt() || c == '<' || c == '>'
    }

/**
 * Ephemeral typed selection, not an Intent or consent. The originating lookup
 * records the exact issued referent; copied/constructed values cannot reprove.
 * Retains only the selected row, not the inventory or closed chooser scope.
 */
internal class LocalLauncherStagedSelection internal constructor(
    internal val owner: Any,
    internal val sessionId: String,
    internal val draftRevision: Long,
    val exactGoal: String,
    internal val row: LocalLauncherCandidate,
    val stamp: LocalLauncherReviewStamp,
    internal val stagedAtMs: Long
) {
    override fun toString() = "LocalLauncherStagedSelection(redacted)"
}

/** Facts sampled by the actual Activity; never read Compose from IO. */
internal data class LocalLauncherOpenReviewCurrent(
    val stagedSelection: LocalLauncherStagedSelection,
    val owner: Any,
    val sessionId: String,
    val draftRevision: Long,
    val exactGoal: String,
    val ownerCurrent: Boolean,
    val reviewVisible: Boolean,
    val offline: Boolean,
    val interactive: Boolean,
    val fastEnabled: Boolean,
    val historyReady: Boolean,
    val runtimeIdle: Boolean,
    val checkpointEmpty: Boolean,
    val attachmentsEmpty: Boolean,
    val serviceConnected: Boolean
) {
    override fun toString() = "LocalLauncherOpenReviewCurrent(redacted)"
}

/**
 * Distinct first app-open REVIEW scope, not approval. A future actual modal
 * issuer must bind [current] to the exact shown dialog and current staged
 * Activity selection. This scope cannot start an app or click a control.
 */
internal class LocalLauncherOpenReviewScope(
    internal val selection: LocalLauncherStagedSelection,
    internal val openedAtMs: Long,
    private val current: () -> LocalLauncherOpenReviewCurrent?
) {
    private val proofClaim = AtomicBoolean(false)
    private val revoked = AtomicBoolean(false)
    private val lastObserved = AtomicLong(openedAtMs)
    internal fun revoke() { revoked.set(true) }
    private fun reject(): Boolean { revoke(); return false }
    internal fun valid(nowMs: Long): Boolean {
        if (revoked.get()) return false
        if (selection.stagedAtMs < 0 || openedAtMs < selection.stagedAtMs ||
            nowMs < openedAtMs || nowMs - openedAtMs >= 120_000L ||
            nowMs - selection.stagedAtMs >= 120_000L) return reject()
        while (true) {
            val previous = lastObserved.get()
            if (nowMs < previous) return reject()
            if (lastObserved.compareAndSet(previous, nowMs)) break
        }
        val c = runCatching { current() }.getOrNull() ?: return reject()
        val matches = c.stagedSelection === selection && c.owner === selection.owner &&
            c.sessionId == selection.sessionId && c.draftRevision == selection.draftRevision &&
            c.exactGoal == selection.exactGoal && c.ownerCurrent && c.reviewVisible &&
            c.offline && c.interactive && c.fastEnabled && c.historyReady && c.runtimeIdle &&
            c.checkpointEmpty && c.attachmentsEmpty && c.serviceConnected
        return if (matches) !revoked.get() else reject()
    }
    internal fun claimProof(nowMs: Long): Boolean = valid(nowMs) && proofClaim.compareAndSet(false, true)
    override fun toString() = "LocalLauncherOpenReviewScope(redacted)"
}

/** One actual reviewed stamp candidate. Deliberately no approval/dispatch API. */
internal class LocalLauncherOpenReviewCandidate internal constructor(
    internal val scope: LocalLauncherOpenReviewScope,
    val selection: LocalLauncherStagedSelection
) {
    val stamp get() = selection.stamp
    override fun toString() = "LocalLauncherOpenReviewCandidate(redacted)"
}

/**
 * Local lookup only. No model, Intent launch, network, cache or persistence.
 * Ineligible or known typed requests do not touch the platform source.
 * Ambiguous exact labels may yield bounded draft-only package choices.
 */
internal class LocalLauncherLookup(
    private val hostPackage: String,
    private val source: LocalLauncherMetadataSource,
    private val nowMs: () -> Long
) {
    constructor(hostPackage: String, source: LocalLauncherMetadataSource) :
        this(hostPackage, source, SystemClock::elapsedRealtime)

    private fun chooserCurrent(scope: LocalLauncherChooserScope): Boolean =
        runCatching { scope.valid(nowMs()) }.getOrDefault(false)

    // Only this lookup's actual successful source read can register a
    // snapshot. An internal constructor/copy is not issued provenance.
    // One weak reference avoids retaining an abandoned Activity/chooser.
    // No platform query, current-owner callback or UI operation in this lock.
    private val chooserPublicationLock = Any()
    private var chooserAttempt: Any? = null
    private var issuedChooser: WeakReference<LocalLauncherChooserSnapshot>? = null
    private var chooserDraftAttempt: Any? = null
    private var issuedChooserDraft: WeakReference<LocalLauncherGoalDraft>? = null
    private var stagedDraftConsumed = false
    private var issuedStage: WeakReference<LocalLauncherStagedSelection>? = null
    private var openReviewAttempt: Any? = null
    private var issuedOpenReview: WeakReference<LocalLauncherOpenReviewCandidate>? = null

    private fun isIssuedChooser(scope: LocalLauncherChooserScope, snapshot: LocalLauncherChooserSnapshot): Boolean =
        snapshot.scope === scope && scope.hasSnapshotClaim() &&
            synchronized(chooserPublicationLock) { issuedChooser?.get() === snapshot }

    private fun preflight(request: LocalLauncherLookupRequest): ExplicitAppIdentityResult? {
        if (!request.localLookupApproved) return ExplicitAppIdentityResult.NotEligible
        return ExplicitAppIdentitySelector.preflight(
            request.goal, request.offline, request.interactive,
            request.fastEnabled, request.freshUserSend
        )
    }

    private fun rows(packageScope: String?): List<LocalLauncherCandidate>? = try {
        source.query(packageScope)?.let { LocalLauncherMetadataMapper.candidates(it, packageScope) }
    } catch (_: Exception) {
        // No exception details: a platform error may contain a package or label.
        null
    }

    fun resolve(request: LocalLauncherLookupRequest): ExplicitAppIdentityResult =
        resolveForReview(request).result

    fun resolveForReview(request: LocalLauncherLookupRequest): LocalLauncherReviewResolution {
        preflight(request)?.let { return LocalLauncherReviewResolution(it) }
        // The same pure parser determines scope; an exact package request
        // must not enumerate or load unrelated launcher labels.
        val scope = ExplicitAppIdentitySelector.exactPackageScope(request.goal)
        val candidates = rows(scope) ?: return LocalLauncherReviewResolution(ExplicitAppIdentityResult.Unavailable)
        val result = ExplicitAppIdentitySelector.select(
            request.goal, request.offline, request.interactive, request.fastEnabled,
            request.freshUserSend, hostPackage, snapshotComplete = true, candidates = candidates
        )
        val choices = if (result == ExplicitAppIdentityResult.Ambiguous)
            ExplicitAppIdentitySelector.ambiguousPackageDraftChoices(
                request.goal, request.offline, request.interactive, request.fastEnabled,
                request.freshUserSend, hostPackage, snapshotComplete = true, candidates = candidates)
            else emptyList()
        return LocalLauncherReviewResolution(result, choices)
    }

    /**
     * Complete bounded current-profile ACTION_MAIN/CATEGORY_LAUNCHER rows
     * via the EXISTING Android source only after a future explicit chooser
     * issuer. No broad package-manager inventory, launch, or model call.
     * Null is unavailable, not an empty successful list.
     */
    internal fun chooserSnapshot(scope: LocalLauncherChooserScope): LocalLauncherChooserSnapshot? {
        if (!runCatching { scope.claimSnapshot(nowMs()) }.getOrDefault(false) ||
            !chooserCurrent(scope)) return null
        val attempt = Any()
        synchronized(chooserPublicationLock) {
            chooserAttempt = attempt
            issuedChooser = null
            chooserDraftAttempt = null
            issuedChooserDraft = null
            stagedDraftConsumed = false
            issuedStage = null
            openReviewAttempt = null
            issuedOpenReview = null
        }
        val snapshot = rows(null) ?: return null
        val choices = ExplicitAppIdentitySelector.freezeChooserChoices(hostPackage, true, snapshot) ?: return null
        if (!chooserCurrent(scope)) return null
        val result = LocalLauncherChooserSnapshot(scope, choices)
        return synchronized(chooserPublicationLock) {
            if (chooserAttempt !== attempt || !scope.hasSnapshotClaim()) return@synchronized null
            issuedChooser = WeakReference(result)
            result
        }
    }

    /**
     * A selected displayed row and user-entered free goal become a draft
     * only after exact current scoped revalidation. No implicit Send.
     */
    internal fun chooseDraft(scope: LocalLauncherChooserScope,
                             snapshot: LocalLauncherChooserSnapshot,
                             choice: LocalLauncherChoice,
                             userGoal: String): LocalLauncherGoalDraft? {
        if (!chooserCurrent(scope) || !isIssuedChooser(scope, snapshot) ||
            !snapshot.choices.any { it === choice } || !validProductGoal(userGoal)) return null
        val attempt = Any()
        synchronized(chooserPublicationLock) {
            if (issuedChooser?.get() !== snapshot) return null
            chooserDraftAttempt = attempt
            issuedChooserDraft = null
            stagedDraftConsumed = false
            issuedStage = null
            openReviewAttempt = null
            issuedOpenReview = null
        }
        val draft = LocalLauncherGoalDraft(snapshot, choice, userGoal)
        if (!validateChooserDraft(scope, draft)) return null
        return synchronized(chooserPublicationLock) {
            if (issuedChooser?.get() !== snapshot || chooserDraftAttempt !== attempt) return@synchronized null
            issuedChooserDraft = WeakReference(draft)
            draft
        }
    }

    /**
     * Fresh package-scoped revalidation against the exact earlier
     * presentation row. The UI must still own the same chooser scope.
     * A changed label, eligibility, identity, duplicate or expiry fails.
     * Returning a draft grants NO app launch or checked-action consent.
     */
    internal fun revalidateChooserDraft(scope: LocalLauncherChooserScope,
                                        draft: LocalLauncherGoalDraft): LocalLauncherGoalDraft? {
        fun issued(): Boolean = synchronized(chooserPublicationLock) {
            issuedChooser?.get() === draft.snapshot && issuedChooserDraft?.get() === draft
        }
        if (!issued() || !validateChooserDraft(scope, draft)) return null
        return draft.takeIf { issued() }
    }

    private fun validateChooserDraft(scope: LocalLauncherChooserScope, draft: LocalLauncherGoalDraft): Boolean {
        if (!chooserCurrent(scope) || !isIssuedChooser(scope, draft.snapshot) ||
            !draft.snapshot.choices.any { it === draft.choice } || !validProductGoal(draft.exactGoal)) return false
        val expected = draft.choice.identity
        if (!ExplicitAppIdentitySelector.isAddressableIdentity(expected, hostPackage)) return false
        val fresh = rows(expected.packageName) ?: return false
        val selected = ExplicitAppIdentitySelector.exactComponent(expected, hostPackage, true,
            fresh, rejectDuplicateRows = true) ?: return false
        return chooserCurrent(scope) && selected == draft.choice.row && isIssuedChooser(scope, draft.snapshot)
    }

    /**
     * Stage exactly the actual chooser-issued draft after a platform stamp
     * capture. The caller is a draft-only modal; no approval is minted here.
     * A draft may be staged once, and newer actual chooser work revokes it.
     */
    internal fun stageChooserDraft(scope: LocalLauncherChooserScope,
                                   draft: LocalLauncherGoalDraft,
                                   stamp: LocalLauncherReviewStamp): LocalLauncherStagedSelection? {
        if (!stamp.valid() || stamp.identity != draft.choice.identity ||
            stamp.displayedLabel != draft.choice.displayedLabel ||
            revalidateChooserDraft(scope, draft) !== draft) return null
        val now = runCatching { nowMs() }.getOrNull() ?: return null
        if (!scope.valid(now)) return null
        val staged = LocalLauncherStagedSelection(scope.owner, scope.sessionId, scope.draftRevision,
            draft.exactGoal, draft.choice.row, stamp, now)
        return synchronized(chooserPublicationLock) {
            if (issuedChooser?.get() !== draft.snapshot || issuedChooserDraft?.get() !== draft ||
                stagedDraftConsumed) return@synchronized null
            stagedDraftConsumed = true
            issuedStage = WeakReference(staged)
            staged
        }
    }

    private fun stagedCurrent(scope: LocalLauncherOpenReviewScope): Boolean =
        runCatching { scope.valid(nowMs()) }.getOrDefault(false) &&
            synchronized(chooserPublicationLock) { issuedStage?.get() === scope.selection }

    private fun reproveSelectedRow(scope: LocalLauncherOpenReviewScope): Boolean {
        if (!stagedCurrent(scope)) return false
        val selection = scope.selection
        val identity = selection.stamp.identity
        if (!selection.stamp.valid() ||
            !ExplicitAppIdentitySelector.isAddressableIdentity(identity, hostPackage)) return false
        val fresh = rows(identity.packageName) ?: return false
        val selected = ExplicitAppIdentitySelector.exactComponent(identity, hostPackage, true,
            fresh, rejectDuplicateRows = true) ?: return false
        return selected == selection.row && stagedCurrent(scope)
    }

    /**
     * Read-only exact staged component reproof for a separately approved
     * typed app opening. This is NOT consent; the actual issuer/engine must
     * own the stage and its one-use permit. Never parse the free goal.
     */
    internal fun stillEligibleProductStage(selection: LocalLauncherStagedSelection): Boolean {
        fun issued() = synchronized(chooserPublicationLock) { issuedStage?.get() === selection }
        if (!issued() || !selection.stamp.valid() ||
            !ExplicitAppIdentitySelector.isAddressableIdentity(selection.stamp.identity, hostPackage)) return false
        val identity = selection.stamp.identity
        val fresh = rows(identity.packageName) ?: return false
        val exact = ExplicitAppIdentitySelector.exactComponent(identity, hostPackage, true,
            fresh, rejectDuplicateRows = true) ?: return false
        return exact == selection.row && issued()
    }

    /**
     * Obtain fresh current-profile exact component metadata on both sides
     * of the actual install/signer read, for a separate visible review.
     * The original arbitrary goal is never parsed as an app-open command.
     * A candidate is not a human approval. No Intent, model or action here.
     */
    internal fun prepareOpenReview(scope: LocalLauncherOpenReviewScope,
                                   readStamp: (LocalLauncherIdentity) -> LocalLauncherReviewStamp?): LocalLauncherOpenReviewCandidate? {
        if (!stagedCurrent(scope) || !runCatching { scope.claimProof(nowMs()) }.getOrDefault(false)) return null
        val attempt = Any()
        synchronized(chooserPublicationLock) {
            if (issuedStage?.get() !== scope.selection) return null
            openReviewAttempt = attempt
            issuedOpenReview = null
        }
        if (!reproveSelectedRow(scope)) return null
        val stamp = try { readStamp(scope.selection.stamp.identity) } catch (_: Exception) { null }
        if (stamp != scope.selection.stamp || !reproveSelectedRow(scope)) return null
        val candidate = LocalLauncherOpenReviewCandidate(scope, scope.selection)
        return synchronized(chooserPublicationLock) {
            if (issuedStage?.get() !== scope.selection || openReviewAttempt !== attempt) return@synchronized null
            issuedOpenReview = WeakReference(candidate)
            candidate
        }
    }

    /**
     * One-use review-candidate identity handoff only. The future actual
     * modal issuer must separately prove its positive user action. Taking
     * this referent alone grants NO app opening or control action.
     */
    internal fun takeOpenReviewCandidate(scope: LocalLauncherOpenReviewScope,
                                         candidate: LocalLauncherOpenReviewCandidate): Boolean {
        if (candidate.scope !== scope || candidate.selection !== scope.selection || !stagedCurrent(scope)) return false
        return synchronized(chooserPublicationLock) {
            if (issuedStage?.get() !== scope.selection || issuedOpenReview?.get() !== candidate) return@synchronized false
            issuedOpenReview = null
            true
        }
    }

    /**
     * Exact component requery after a future explicit user choice. This is not
     * a proof of consent or continued install identity and cannot itself issue
     * a launch. A changed/unavailable/ambiguous exact row returns false.
     */
    fun stillEligibleSelectedComponent(
        request: LocalLauncherLookupRequest,
        expected: LocalLauncherIdentity
    ): Boolean {
        if (preflight(request) != null) return false
        // Validate the expected identifier before even a package-scoped query.
        val exactGoal = "open ${expected.packageName}"
        if (!ExplicitAppIdentitySelector.isAddressableIdentity(expected, hostPackage)) return false

        val current = rows(expected.packageName) ?: return false
        // Preserve the original legacy exact-goal preflight, including
        // ExistingTypedRoute rejection. Only component matching is shared.
        if (ExplicitAppIdentitySelector.preflight(exactGoal, request.offline, request.interactive,
                request.fastEnabled, request.freshUserSend) != null) return false
        return ExplicitAppIdentitySelector.exactComponent(expected, hostPackage, true,
            current, rejectDuplicateRows = false) != null
    }

    companion object {
        /** Construct only; no platform query happens until a subsequent admitted request. */
        fun forApplication(context: Context): LocalLauncherLookup {
            val app = context.applicationContext
            return LocalLauncherLookup(app.packageName, AndroidLauncherMetadataSource(app))
        }
    }
}

private class AndroidLauncherMetadataSource(private val context: Context) : LocalLauncherMetadataSource {
    private fun enabledSetting(value: Int): Boolean =
        value == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
            value == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    @Suppress("DEPRECATION")
    override fun query(packageName: String?): List<LocalLauncherMetadata>? {
        // Public cross-profile forwarder detection is API 30+, not minSdk 26.
        // Do not guess a forwarding component identity on older releases.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val user = Process.myUserHandle()
        if (context.applicationInfo.uid != Process.myUid() ||
            UserHandle.getUserHandleForUid(context.applicationInfo.uid) != user) return null
        val userManager = context.getSystemService(UserManager::class.java) ?: return null
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return null
        if (!userManager.isUserUnlocked || keyguard.isDeviceLocked) return null
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        if (packageName != null) intent.setPackage(packageName)
        // No MATCH_ALL, disabled-until-used, uninstalled, cross-user or broad
        // getInstalledApplications query. Inspect only returned launcher results.
        val matches = pm.queryIntentActivities(intent, PackageManager.GET_RESOLVED_FILTER)
        if (matches.size > LocalLauncherMetadataMapper.MAX_ROWS) return null
        val rows = ArrayList<LocalLauncherMetadata>(matches.size)
        for (match in matches) {
            if (match.isCrossProfileIntentForwarderActivity()) continue
            // An intent-level instant-app alternative is not a proved foreign
            // row. An incomplete/ambiguous result must not create uniqueness.
            if (match.isInstantAppAvailable) return null
            val info = match.activityInfo ?: return null
            val app = info.applicationInfo ?: return null
            if (app.uid < 0) return null
            if (UserHandle.getUserHandleForUid(app.uid) != user) continue
            if ((app.flags and ApplicationInfo.FLAG_INSTALLED) == 0) continue
            // Do not load any profile-forwarder/foreign-profile label.
            val filter = match.filter ?: return null
            if (!filter.hasAction(Intent.ACTION_MAIN) || !filter.hasCategory(Intent.CATEGORY_LAUNCHER)) return null
            val pkg = info.packageName ?: return null
            val cls = info.name ?: return null
            if (pkg != app.packageName || (packageName != null && pkg != packageName)) return null
            val component = ComponentName(pkg, cls)
            // Re-read exact ActivityInfo; a resolved filter is not proof that
            // the component remains available after the package query.
            val current = pm.getActivityInfo(component, 0)
            val currentApp = current.applicationInfo ?: return null
            if (current.packageName != pkg || current.name != cls ||
                currentApp.packageName != pkg || currentApp.uid != app.uid ||
                UserHandle.getUserHandleForUid(currentApp.uid) != user ||
                (currentApp.flags and ApplicationInfo.FLAG_INSTALLED) == 0) return null
            // ResolveInfo.isInstantAppAvailable describes an intent alternative;
            // check the actual resolved package independently. Never load an
            // instant app label; query failures make the snapshot unavailable.
            if (pm.isInstantApp(pkg)) continue
            val label = current.loadLabel(pm)
            if (label.isBlank() || label.length > 256) return null
            rows += LocalLauncherMetadata(
                pkg, cls, label.toString(), sameProfile = true, crossProfileForwarder = false,
                installed = true, instantApp = false, verifiedLauncherFilter = true,
                applicationEnabled = app.enabled && currentApp.enabled &&
                    enabledSetting(pm.getApplicationEnabledSetting(pkg)),
                activityEnabled = info.enabled && current.enabled &&
                    enabledSetting(pm.getComponentEnabledSetting(component)),
                exported = info.exported && current.exported,
                suspended = (app.flags and ApplicationInfo.FLAG_SUSPENDED) != 0 ||
                    (currentApp.flags and ApplicationInfo.FLAG_SUSPENDED) != 0 || pm.isPackageSuspended(pkg),
                requiresPermission = !info.permission.isNullOrBlank() || !current.permission.isNullOrBlank()
            )
        }
        return rows
    }
}
