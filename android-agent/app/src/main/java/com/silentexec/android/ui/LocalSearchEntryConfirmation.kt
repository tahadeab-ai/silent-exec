package com.silentexec.android.ui

import com.silentexec.android.exec.ExplicitLocalSearchEntryParser
import com.silentexec.android.exec.LocalLauncherReviewStamp
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Separate ephemeral consent for the exact local search-entry request. Reuses
 * the established Activity owner/draft/revision/focus/stamp boundary; never
 * converts a launch-only approval into search-entry permission. No platform
 * lookup, dispatch, model, store, or automatic continuation occurs here.
 */
internal class LocalSearchEntryConfirmation private constructor(
    private val launcherConsent: LocalLauncherConfirmation,
    private var request: ExplicitLocalSearchEntryParser.Request?,
    private var reviewed: LocalLauncherReviewStamp?
) {
    class ReviewText internal constructor(val title: String, val body: String, val positive: String) {
        override fun toString() = "LocalSearchEntryReviewText(redacted)"
    }

    /** A search-specific result, not a reusable launch or Android capability. */
    class ReviewedEntry internal constructor(
        val request: ExplicitLocalSearchEntryParser.Request,
        val stamp: LocalLauncherReviewStamp,
        origin: LocalLauncherConfirmationScope,
        private val issuedAtMs: Long,
        issuer: Any
    ) {
        private val used = AtomicBoolean(false)
        // Internal constructors alone are not issuance authority.
        private var origin: LocalLauncherConfirmationScope? = origin.takeIf { issuer === REVIEW_ISSUER }

        /** One actual mission start, exact current owner/scope and short monotonic deadline. */
        @Synchronized
        internal fun consumeOnce(currentScope: LocalLauncherConfirmationScope?, nowMs: Long): Boolean {
            if (!used.compareAndSet(false, true)) return false
            val expected = origin.also { origin = null } ?: return false
            return issuedAtMs >= 0L && nowMs >= issuedAtMs &&
                nowMs - issuedAtMs < START_WINDOW_MS && currentScope?.matchesOrigin(expected) == true
        }

        override fun toString() = "ReviewedLocalSearchEntry(redacted)"
    }

    sealed interface AfterDismiss {
        object WaitingForHost : AfterDismiss
        object Rejected : AfterDismiss
        class Consumed internal constructor(val entry: ReviewedEntry) : AfterDismiss {
            override fun toString() = "LocalSearchEntryConfirmation.Consumed(redacted)"
        }
    }

    companion object {
        private val REVIEW_ISSUER = Any()
        private const val START_WINDOW_MS = 2_000L
        /**
         * The scope is sourced from the actual current Activity. A fresh user
         * Send authorized bounded launcher lookup of the derived app name only.
         * Display this search-specific text, then bind the actual positive
         * dialog callback. Do not reuse the launch-only dialog or consent path.
         */
        fun begin(
            scope: LocalLauncherConfirmationScope,
            request: ExplicitLocalSearchEntryParser.Request,
            stamp: LocalLauncherReviewStamp,
            hostPackage: String,
            hostFocused: Boolean,
            nowMs: Long
        ): LocalSearchEntryConfirmation? {
            if (scope.exactDraft != request.exactDraft ||
                !ExplicitLocalSearchEntryParser.matchesReviewedApp(request, stamp, hostPackage)) return null
            val token = LocalLauncherConfirmation.begin(scope, stamp, hostFocused, nowMs) ?: return null
            return LocalSearchEntryConfirmation(token, request, stamp)
        }
    }

    @Synchronized
    fun reviewText(arabic: Boolean): ReviewText? {
        val entry = request ?: return null
        val stamp = reviewed ?: return null
        val component = "\u2066${stamp.identity.packageName}/${stamp.identity.activityName}\u2069"
        return if (arabic) ReviewText(
            "فتح التطبيق وملء البحث فقط",
            "${stamp.displayedLabel}\n$component\nالنص المحدد: \"${entry.literalQuery}\"\n" +
                "سيُملأ حقل البحث فقط إذا أمكن التحقق منه. لن ينفّذ SilentExec أمر إرسال البحث أو فتح النتائج. " +
                "قد يتفاعل التطبيق المحدد مع النص المدخل أو يستخدم شبكته الخاصة.",
            "فتح وملء البحث"
        ) else ReviewText(
            "Open app and fill search only",
            "${stamp.displayedLabel}\n$component\nExact text: \"${entry.literalQuery}\"\n" +
                "Fill only a verified search field. SilentExec will not issue a submit or open-results action. " +
                "The selected app may react to the entered text or use its own network.",
            "Open and fill search"
        )
    }

    @Synchronized
    fun approve(scope: LocalLauncherConfirmationScope, exactSearchDialogFocused: Boolean, nowMs: Long): Boolean {
        if (request == null || !launcherConsent.approve(scope, exactSearchDialogFocused, nowMs)) {
            cancel()
            return false
        }
        return true
    }

    @Synchronized
    fun onDialogDismissed(nowMs: Long): Boolean {
        if (request == null || !launcherConsent.onDialogDismissed(nowMs)) {
            cancel()
            return false
        }
        return true
    }

    /**
     * Current scope and exact re-resolved install stamp, after original
     * dialog dismissal and host focus return. Even Consumed is only a bounded
     * reviewed request: future runtime must still establish uninterrupted
     * exact app/owner/task continuity, permission, fresh strict observations,
     * one-shot checkpoint and receipt admission for each action. If that
     * continuity is lost, require a fresh user-controlled task, never replay.
     */
    @Synchronized
    fun consumeAfterDismiss(
        scope: LocalLauncherConfirmationScope,
        hostFocused: Boolean,
        freshlySelectedStamp: LocalLauncherReviewStamp?,
        nowMs: Long
    ): AfterDismiss {
        val entry = request ?: return AfterDismiss.Rejected
        val stamp = reviewed ?: return AfterDismiss.Rejected
        return when (val result = launcherConsent.consumeAfterDismiss(scope, hostFocused, freshlySelectedStamp, nowMs)) {
            LocalLauncherConfirmation.AfterDismiss.WaitingForHost -> AfterDismiss.WaitingForHost
            LocalLauncherConfirmation.AfterDismiss.Rejected -> {
                cancel()
                AfterDismiss.Rejected
            }
            is LocalLauncherConfirmation.AfterDismiss.Consumed -> {
                cancel()
                if (result.stamp != stamp) AfterDismiss.Rejected
                else AfterDismiss.Consumed(ReviewedEntry(entry, stamp, scope, nowMs, REVIEW_ISSUER))
            }
        }
    }

    @Synchronized
    fun cancel() {
        launcherConsent.cancel()
        request = null
        reviewed = null
    }

    override fun toString() = "LocalSearchEntryConfirmation(redacted)"
}
