package com.silentexec.android.exec

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager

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
 * Local lookup only. No model, Intent launch, network, cache or persistence.
 * Ineligible or known typed requests do not touch the platform source.
 * Ambiguous exact labels may yield bounded draft-only package choices.
 */
internal class LocalLauncherLookup(
    private val hostPackage: String,
    private val source: LocalLauncherMetadataSource
) {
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
        val exactRows = current.filter {
            it.packageName == expected.packageName && it.activityName == expected.activityName
        }
        val result = ExplicitAppIdentitySelector.select(
            exactGoal, request.offline, request.interactive, request.fastEnabled,
            request.freshUserSend, hostPackage, snapshotComplete = true, candidates = exactRows
        )
        return (result as? ExplicitAppIdentityResult.Candidate)?.identity == expected
    }

    // Explicit read-only selection, not an executable launch request. No canned routing or fallback.
    fun resolveReadOnlyName(name: String): LocalLauncherIdentity? {
        if (!ExplicitAppIdentitySelector.validReadOnlyName(name)) return null
        val scope = ExplicitAppIdentitySelector.readOnlyPackageScope(name)
        return ExplicitAppIdentitySelector.selectReadOnly(name, hostPackage, rows(scope) ?: return null)
    }

    fun stillEligibleReadOnly(expected: LocalLauncherIdentity): Boolean =
        resolveReadOnlyName(expected.packageName) == expected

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
