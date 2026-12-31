package com.silentexec.android.exec

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Locally captured material for future human review. Equality includes the
 * exact display label and all observed install fields, not just the package.
 * This is not a cryptographic assurance against all OS/package races.
 */
internal data class LocalLauncherReviewStamp(
    val identity: LocalLauncherIdentity,
    val displayedLabel: String,
    val uid: Int,
    val versionCode: Long,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val currentSignerSha256Set: String
) {
    override fun toString(): String = "LocalLauncherReviewStamp(redacted)"

    fun valid(): Boolean {
        if (currentSignerSha256Set.length > 8 * 64 + 7) return false
        val signers = currentSignerSha256Set.split(',')
        return displayedLabel.isNotBlank() && displayedLabel.length <= 256 &&
            displayedLabel.none { c ->
                Character.isISOControl(c) || Character.getType(c) == Character.FORMAT.toInt() ||
                    Character.getType(c) == Character.LINE_SEPARATOR.toInt() ||
                    Character.getType(c) == Character.PARAGRAPH_SEPARATOR.toInt()
            } &&
            uid >= 0 && versionCode >= 0 && firstInstallTime > 0 && lastUpdateTime >= firstInstallTime &&
            signers.size in 1..8 && signers == signers.distinct().sorted() &&
            signers.all { it.matches(Regex("[0-9a-f]{64}")) }
    }
}

internal data class ExplicitLaunchHostWindow(
    val packageName: String,
    val windowId: Int,
    val orientation: Int
) {
    override fun toString(): String = "ExplicitLaunchHostWindow(redacted)"
}

/** Pure platform seam. Preparing the invocation does not issue the start. */
internal interface ExplicitAppLaunchPlatform {
    fun stillEligible(identity: LocalLauncherIdentity): Boolean
    fun readReviewStamp(identity: LocalLauncherIdentity): LocalLauncherReviewStamp?
    fun safeHostWindow(): ExplicitLaunchHostWindow?
    fun prepareExactStart(identity: LocalLauncherIdentity): (() -> Unit)?
    fun strictActivePackage(): String?
}

/**
 * No production caller yet. Binds an exact reviewed component/stamp and a
 * caller-owned foreground/Stop predicate. The caller owns human consent,
 * session/draft binding, checkpoint and final admission. No Android call is
 * made inside that admission callback or its ownership lock by this class.
 */
internal class AndroidExplicitAppLaunchDriver(
    private val reviewed: LocalLauncherReviewStamp,
    private val hostPackage: String,
    private val platform: ExplicitAppLaunchPlatform,
    private val cancelled: () -> Boolean,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) }
) : ExplicitAppLaunchDispatch.Driver {
    private val used = AtomicBoolean(false)
    private val startReturned = AtomicBoolean(false)

    private fun stopped(): Boolean = Thread.currentThread().isInterrupted ||
        try { cancelled() } catch (_: Exception) { true }

    private fun exact(identity: LocalLauncherIdentity): Boolean =
        identity == reviewed.identity && reviewed.valid() &&
            ExplicitAppIdentitySelector.isAddressableIdentity(identity, hostPackage)

    override fun stillEligible(identity: LocalLauncherIdentity): Boolean =
        exact(identity) && !stopped() && platform.stillEligible(identity) &&
            platform.readReviewStamp(identity) == reviewed && !stopped()

    override fun dispatchExact(identity: LocalLauncherIdentity, admit: () -> Boolean): Boolean {
        if (!used.compareAndSet(false, true) || !exact(identity) || stopped()) return false
        val before = platform.safeHostWindow() ?: return false
        if (before.packageName != hostPackage || before.windowId < 0 || stopped()) return false
        // Requery the exact component and reviewed material, not the original
        // label lookup. A changed candidate must get a new user review.
        if (!stillEligible(identity)) return false
        val start = platform.prepareExactStart(identity) ?: return false
        val after = platform.safeHostWindow() ?: return false
        if (after != before || stopped()) return false

        // The synchronous callback is the final admission. It releases any
        // caller ownership lock before returning; after true invoke only the
        // prepared exact platform start, once. A throw is uncertain to core.
        if (!admit()) return false
        start()
        startReturned.set(true)
        return true
    }

    override fun observeForeground(): String? {
        if (!startReturned.get() || stopped()) return null
        val started = elapsedMs()
        repeat(21) {
            if (stopped()) return null
            val remaining = 2_000L - (elapsedMs() - started).coerceAtLeast(0L)
            if (remaining <= 0L) return null
            if (platform.strictActivePackage() == reviewed.identity.packageName &&
                !stopped() && (elapsedMs() - started).coerceAtLeast(0L) < 2_000L)
                return reviewed.identity.packageName
            if (stopped()) return null
            val wait = minOf(100L, 2_000L - (elapsedMs() - started).coerceAtLeast(0L))
            if (wait <= 0L) return null
            try { sleepMs(wait) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return null
    }

    companion object {
        /** Captures a proposal for local human review; never sends or launches. */
        fun captureReviewStamp(
            context: Context,
            request: LocalLauncherLookupRequest,
            identity: LocalLauncherIdentity
        ): LocalLauncherReviewStamp? = try {
            val app = context.applicationContext
            val lookup = LocalLauncherLookup.forApplication(app)
            if (!lookup.stillEligibleSelectedComponent(request, identity)) null
            else AndroidExplicitLaunchPlatform.readStamp(app, identity)?.takeIf {
                ExplicitAppIdentitySelector.matchesReviewedName(request.goal, it.identity, it.displayedLabel)
            }
        } catch (_: Exception) { null }

        /**
         * Draft-only typed chooser stamp. Requery the actual issued draft
         * through its owning lookup both sides of the install/signer read.
         * This does not mint launch/action consent or prepare an Intent.
         */
        internal fun captureChooserDraftReviewStamp(
            context: Context,
            lookup: LocalLauncherLookup,
            scope: LocalLauncherChooserScope,
            draft: LocalLauncherGoalDraft
        ): LocalLauncherReviewStamp? = try {
            val app = context.applicationContext
            if (lookup.revalidateChooserDraft(scope, draft) !== draft) null
            else AndroidExplicitLaunchPlatform.readStamp(app, draft.choice.identity)?.takeIf {
                it.valid() && it.identity == draft.choice.identity &&
                    it.displayedLabel == draft.choice.displayedLabel &&
                    lookup.revalidateChooserDraft(scope, draft) === draft
            }
        } catch (_: Exception) { null }

        /** Actual typed chooser stamp, staged without retaining the inventory. */
        internal fun captureStagedChooserSelection(
            context: Context,
            lookup: LocalLauncherLookup,
            scope: LocalLauncherChooserScope,
            draft: LocalLauncherGoalDraft
        ): LocalLauncherStagedSelection? = try {
            val stamp = captureChooserDraftReviewStamp(context, lookup, scope, draft)
            if (stamp == null) null else lookup.stageChooserDraft(scope, draft, stamp)
        } catch (_: Exception) { null }

        /** Fresh actual platform stamp for a distinct app-open review; no approval. */
        internal fun captureOpenReviewCandidate(
            context: Context,
            lookup: LocalLauncherLookup,
            scope: LocalLauncherOpenReviewScope
        ): LocalLauncherOpenReviewCandidate? = try {
            val app = context.applicationContext
            lookup.prepareOpenReview(scope) { identity -> AndroidExplicitLaunchPlatform.readStamp(app, identity) }
        } catch (_: Exception) { null }

        /**
         * Typed selected-component driver for a separately issued app-open
         * permit. No lexical request, no control action. The originating
         * engine still owns actual admission and Stop.
         */
        internal fun forProductStagedSelection(
            context: Context,
            lookup: LocalLauncherLookup,
            selected: LocalLauncherStagedSelection,
            exactService: SilentExecAccessibilityService,
            hostOwnedAndFocused: () -> Boolean,
            cancelled: () -> Boolean
        ): AndroidExplicitAppLaunchDriver {
            val app = context.applicationContext
            val p = AndroidExplicitLaunchPlatform(app, null, hostOwnedAndFocused, lookup to selected, exactService)
            return AndroidExplicitAppLaunchDriver(selected.stamp, app.packageName, p, cancelled)
        }

        /**
         * Construct only after the caller has independently bound the reviewed
         * stamp to human approval and the current unmodified task. This method
         * does not itself verify approval or dispatch anything.
         */
        fun forApplication(
            context: Context,
            request: LocalLauncherLookupRequest,
            reviewed: LocalLauncherReviewStamp,
            hostOwnedAndFocused: () -> Boolean,
            cancelled: () -> Boolean
        ): AndroidExplicitAppLaunchDriver {
            val app = context.applicationContext
            val p = AndroidExplicitLaunchPlatform(app, request, hostOwnedAndFocused)
            return AndroidExplicitAppLaunchDriver(reviewed, app.packageName, p, cancelled)
        }
    }
}

private class AndroidExplicitLaunchPlatform(
    private val app: Context,
    private val request: LocalLauncherLookupRequest?,
    private val hostOwnedAndFocused: () -> Boolean,
    private val typedSelection: Pair<LocalLauncherLookup, LocalLauncherStagedSelection>? = null,
    private val exactService: SilentExecAccessibilityService? = null
) : ExplicitAppLaunchPlatform {
    init {
        require((request != null) != (typedSelection != null))
        require((typedSelection != null) == (exactService != null))
    }
    private val lookup = LocalLauncherLookup.forApplication(app)

    override fun stillEligible(identity: LocalLauncherIdentity): Boolean =
        typedSelection?.let { (source, selected) ->
            identity == selected.stamp.identity && source.stillEligibleProductStage(selected)
        } ?: request?.let { lookup.stillEligibleSelectedComponent(it, identity) } ?: false

    override fun readReviewStamp(identity: LocalLauncherIdentity): LocalLauncherReviewStamp? =
        readStamp(app, identity)?.takeIf { stamp ->
            typedSelection?.let { (_, selected) -> stamp == selected.stamp }
                ?: request?.let { original -> ExplicitAppIdentitySelector.matchesReviewedName(original.goal, stamp.identity, stamp.displayedLabel) }
                ?: false
        }

    private fun activeHostRoot(
        service: SilentExecAccessibilityService
    ): Pair<ExplicitLaunchHostWindow, AccessibilityNodeInfo>? {
        if (!hostOwnedAndFocused() || SilentExecAccessibilityService.get() !== service ||
            service.applicationContext.packageName != app.packageName) return null
        val root = service.rootInActiveWindow ?: return null
        val window = root.window ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (pkg != app.packageName || root.windowId < 0 || window.id != root.windowId ||
            window.type != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isActive ||
            !root.isVisibleToUser || (typedSelection == null && root.childCount == 0)) return null
        val active = service.windows.orEmpty().filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
        }.singleOrNull() ?: return null
        val activeRoot = active.root ?: return null
        if (active.id != window.id || activeRoot.windowId != active.id ||
            activeRoot.packageName?.toString() != pkg ||
            (typedSelection != null && (activeRoot != root || root.childCount == 0 ||
                SilentExecAccessibilityService.get() !== service))) return null
        val orientation = service.resources.configuration.orientation
        if (orientation != android.content.res.Configuration.ORIENTATION_PORTRAIT &&
            orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE) return null
        return ExplicitLaunchHostWindow(pkg, window.id, orientation) to root
    }

    private fun currentService(): SilentExecAccessibilityService? =
        SilentExecAccessibilityService.get()?.takeIf { exactService == null || it === exactService }

    override fun safeHostWindow(): ExplicitLaunchHostWindow? {
        val service = currentService() ?: return null
        val (identity, root) = activeHostRoot(service) ?: return null
        // Structural-only traversal: any partial/foreign node or stale window
        // is unavailable. The existing strict launch observer then performs
        // its independent sensitive-content scan without exporting any text.
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visits = 0
        while (queue.isNotEmpty()) {
            if (++visits > 256) return null
            val node = queue.removeFirst()
            if (node.windowId != identity.windowId || node.packageName?.toString() != identity.packageName)
                return null
            if (typedSelection != null && (!node.refresh() || node.windowId != identity.windowId ||
                    node.packageName?.toString() != identity.packageName)) return null
            if (!node.isVisibleToUser) continue
            if (node.isPassword) return null
            val children = node.childCount
            if (typedSelection != null && (children !in 0..256 || queue.size + visits + children > 256)) return null
            for (i in 0 until children) {
                val child = node.getChild(i) ?: return null
                if (typedSelection != null && (child.windowId != identity.windowId ||
                        child.packageName?.toString() != identity.packageName)) return null
                queue.add(child)
            }
        }
        val observed = if (typedSelection != null) service.observeFastLaunchForeground(expectedPackage = app.packageName)
            else service.observeFastLaunchForeground()
        if (observed.packageName != identity.packageName || observed.elements.isNotEmpty() ||
            observed.signatureHash != "${identity.packageName}|${identity.windowId}") return null
        return identity.takeIf { activeHostRoot(service)?.first == identity }
    }

    override fun prepareExactStart(identity: LocalLauncherIdentity): (() -> Unit)? {
        if (!ExplicitAppIdentitySelector.isAddressableIdentity(identity, app.packageName)) return null
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(identity.packageName, identity.activityName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // No chooser, data, extras, search or generic app executor fallback.
        return { app.startActivity(intent) }
    }

    override fun strictActivePackage(): String? {
        val service = currentService() ?: return null
        val pkg = if (typedSelection != null)
            service.verifyFastLaunchActivePackage(expectedPackage = typedSelection.second.stamp.identity.packageName)
            else service.verifyFastLaunchActivePackage()
        return pkg.takeIf { it.isNotBlank() && SilentExecAccessibilityService.get() === service }
    }

    companion object {
        @Suppress("DEPRECATION")
        fun readStamp(app: Context, identity: LocalLauncherIdentity): LocalLauncherReviewStamp? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                app.applicationInfo.uid != Process.myUid() ||
                !ExplicitAppIdentitySelector.isAddressableIdentity(identity, app.packageName)) return null
            val user = Process.myUserHandle()
            val pm = app.packageManager
            val pkg = identity.packageName
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val pkgApp = info.applicationInfo ?: return null
            val activity = pm.getActivityInfo(ComponentName(pkg, identity.activityName), 0)
            val activityApp = activity.applicationInfo ?: return null
            if (info.packageName != pkg || pkgApp.packageName != pkg || activity.packageName != pkg ||
                activity.name != identity.activityName || activityApp.packageName != pkg ||
                pkgApp.uid < 0 || activityApp.uid != pkgApp.uid ||
                UserHandle.getUserHandleForUid(pkgApp.uid) != user ||
                (pkgApp.flags and ApplicationInfo.FLAG_INSTALLED) == 0 ||
                (activityApp.flags and ApplicationInfo.FLAG_INSTALLED) == 0 ||
                (pkgApp.flags and ApplicationInfo.FLAG_SUSPENDED) != 0 ||
                (activityApp.flags and ApplicationInfo.FLAG_SUSPENDED) != 0 ||
                !pkgApp.enabled || !activityApp.enabled || !activity.enabled || !activity.exported ||
                !activity.permission.isNullOrBlank() || pm.isInstantApp(pkg) ||
                pm.isPackageSuspended(pkg)) return null
            val signers = info.signingInfo?.apkContentsSigners ?: return null
            if (signers.size !in 1..8) return null
            val digests = signers.map { signature ->
                val bytes = signature.toByteArray()
                if (bytes.isEmpty() || bytes.size > 64 * 1024) return null
                MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
            }.sorted()
            if (digests.distinct().size != digests.size) return null
            val label = activity.loadLabel(pm)
            if (label.length > 256) return null
            return LocalLauncherReviewStamp(identity, label.toString(), pkgApp.uid, info.longVersionCode,
                info.firstInstallTime, info.lastUpdateTime, digests.joinToString(",")).takeIf { it.valid() }
        }
    }
}
