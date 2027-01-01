package com.silentexec.android.exec

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.UserManager

/** No screen read until a user explicitly approves an exact installed app. */
internal object AndroidStrictForegroundCapture {
    // Public SDK31 accessibility metadata cannot identify a profile's UserHandle.
    // Refuse associated profile multiplicity rather than infer an active profile.
    // This is not attestation against all OEM cloning or concealed profiles.
    fun singleUnlockedProfile(context: Context): Boolean = try {
        val app = context.applicationContext
        val user = app.getSystemService(UserManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && app.applicationInfo.uid == Process.myUid() &&
            user != null && keyguard != null && user.isUserUnlocked && !keyguard.isDeviceLocked &&
            user.userProfiles.singleOrNull() == Process.myUserHandle()
    } catch (_: Exception) { false }

    fun review(context: Context, name: String): LocalLauncherReviewStamp? {
        if (!singleUnlockedProfile(context)) return null
        val identity = LocalLauncherLookup.forApplication(context).resolveReadOnlyName(name) ?: return null
        return AndroidExplicitAppLaunchDriver.captureReadOnlyStamp(context, identity)
            ?.takeIf { singleUnlockedProfile(context) }
    }

    /** The only scoped-read caller in this feature. No action/driver/model calls. */
    fun capture(context: Context, service: SilentExecAccessibilityService,
                stamp: LocalLauncherReviewStamp, permit: StrictForegroundCapturePermit,
                interruption: Long, currentOwner: () -> Boolean): Boolean = try {
        captureChecked(context, service, stamp, permit, interruption, currentOwner)
    } catch (_: Exception) {
        permit.notePlatform(StrictCapturePlatformDiagnostic(StrictCapturePlatformPhase.WRAPPER,
            StrictCapturePlatformReason.EXCEPTION))
        false
    }

    private fun captureChecked(context: Context, service: SilentExecAccessibilityService,
                stamp: LocalLauncherReviewStamp, permit: StrictForegroundCapturePermit,
                interruption: Long, currentOwner: () -> Boolean): Boolean {
        fun current() = permit.canRead() && currentOwner() &&
            SilentExecAccessibilityService.get() === service &&
            service.scopedCaptureInterruptionRevision() == interruption
        fun note(phase: StrictCapturePlatformPhase, reason: StrictCapturePlatformReason) {
            permit.notePlatform(StrictCapturePlatformDiagnostic(phase, reason))
        }
        fun exactStamp(phase: StrictCapturePlatformPhase) =
            current().also { if (!it) note(phase, StrictCapturePlatformReason.OWNER_BEFORE) } &&
                singleUnlockedProfile(context).also { if (!it) note(phase, StrictCapturePlatformReason.PROFILE) } &&
                (AndroidExplicitAppLaunchDriver.captureReadOnlyStamp(context, stamp.identity) == stamp)
                    .also { if (!it) note(phase, StrictCapturePlatformReason.STAMP) } &&
                current().also { if (!it) note(phase, StrictCapturePlatformReason.OWNER_AFTER) }
        if (!exactStamp(StrictCapturePlatformPhase.INITIAL)) return false
        var firstFrame = true
        val scope = StrictGenericExpectedReadScope(stamp.identity.packageName)
        return StrictForegroundCapture(
            permit = permit,
            valid = ::current,
            probe = {
                if (!singleUnlockedProfile(context).also {
                        if (!it) note(StrictCapturePlatformPhase.PROBE, StrictCapturePlatformReason.PROFILE)
                    } || !current().also {
                        if (!it) note(StrictCapturePlatformPhase.PROBE, StrictCapturePlatformReason.OWNER_BEFORE)
                    }) null
                else service.probeScopedForeground(scope, StrictGenericObservationBudget(
                    externalCheck = { check(current()) }))
            },
            epoch = service::scopedCaptureWindowRevision,
            frame = { identity, guard ->
                if (!exactStamp(if (firstFrame) StrictCapturePlatformPhase.FIRST_PRE else StrictCapturePlatformPhase.SECOND_PRE)) {
                    StrictGenericPlanningResult.Unavailable(StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
                } else {
                    val result = service.observeScopedStrictGenericPlanning(
                        StrictGenericExpectedReadScope(stamp.identity.packageName, identity),
                        time = StrictGenericObservationBudget(externalCheck = guard))
                    if (!exactStamp(if (firstFrame) StrictCapturePlatformPhase.FIRST_POST else StrictCapturePlatformPhase.SECOND_POST)) {
                        StrictGenericPlanningResult.Unavailable(StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE)
                    } else {
                        firstFrame = false
                        result
                    }
                }
            },
            pause = { SystemClock.sleep(500L) }
        ).capture()
    }
}
