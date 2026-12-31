package com.silentexec.android.exec

import android.app.Activity
import android.content.DialogInterface
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit target and free-form single checkable action, qualification only. */
internal data class StrictMainActionCommand(val targetPackage: String, val actionGoal: String) {
    val launchGoal: String get() = "Open " + targetPackage
    companion object {
        const val PREFIX = "One checkable action in "
        private val SHAPE = Regex("""\AOne checkable action in ([A-Za-z0-9_.]+):\n([^\r\n]{1,256})\z""")
        fun parse(exactDraft: String): StrictMainActionCommand? {
            val match = SHAPE.matchEntire(exactDraft) ?: return null
            val pkg = match.groupValues[1]
            val goal = match.groupValues[2]
            if (goal.isBlank() || goal.any { Character.isISOControl(it) ||
                    Character.getType(it) == Character.FORMAT.toInt() || it == '<' || it == '>' } ||
                !StrictClickFixtureProfile.allowedIdentity(LocalLauncherIdentity(pkg, pkg + ".ToggleActivity"))) return null
            return StrictMainActionCommand(pkg, goal)
        }
    }
    override fun toString() = "StrictMainActionCommand(redacted)"
}

/**
 * MainActivity's actual positive modal action issues a separate one-use
 * action review only from the live focused button; a launch token cannot.
 */
internal fun strictMainActionLifetimeCurrent(approvedAtMs: Long, nowMs: Long): Boolean =
    approvedAtMs >= 0L && nowMs >= approvedAtMs && nowMs - approvedAtMs < 300_000L

internal class StrictMainActionDialogApproval private constructor(
    private val origin: StrictActionReviewScope,
    private val approvedAt: Long
) {
    private val consumed = AtomicBoolean(false)
    internal fun lifetimeCurrent(): Boolean = strictMainActionLifetimeCurrent(approvedAt, SystemClock.elapsedRealtime())
    internal fun revoke() { consumed.set(true) }

    internal fun consume(host: Activity, current: () -> StrictActionReviewScope?): StrictActionReviewScope? {
        if (!consumed.compareAndSet(false, true)) return null
        val elapsed = SystemClock.elapsedRealtime() - approvedAt
        if (origin.owner !== host || host.isFinishing || host.isDestroyed || !host.hasWindowFocus() ||
            elapsed < 0L || elapsed >= 2_000L || !lifetimeCurrent() || !StrictClickFixtureProfile.allowedStamp(host, origin.stamp) ||
            current()?.matches(origin) != true) return null
        return origin
    }

    override fun toString() = "StrictMainActionDialogApproval(redacted)"

    companion object {
        private const val MAIN = "com.silentexec.android.ui.MainActivity"

        fun message(origin: StrictActionReviewScope, ar: Boolean): String {
            val packageLine = "\u2066" + origin.stamp.identity.packageName + "\u2069"
            val componentLine = "\u2066" + origin.stamp.identity.activityName + "\u2069"
            val target = origin.stamp.displayedLabel
            val action = origin.actionGoal
            return if (ar)
                "$target\n\nالحزمة: $packageLine\nالمكوّن: $componentLine\n\nالمطلوب: $action\n\nسيتم فتح التطبيق المحدد وتنفيذ نقرة واحدة فقط على عنصر اختيار مرئي إذا اختاره النموذج. لا يُعد ذلك إكمالاً لمهمة أكبر."
            else "$target\n\nPackage: $packageLine\nComponent: $componentLine\n\nRequested action: $action\n\nOpen this app and allow at most one model-selected checkable click. This does not complete a larger mission."
        }

        internal fun issue(host: Activity, dialog: AlertDialog, clicked: View,
                           origin: StrictActionReviewScope, current: StrictActionReviewScope?,
                           ar: Boolean): StrictMainActionDialogApproval? {
            val command = StrictMainActionCommand.parse(origin.exactDraft) ?: return null
            if (host.javaClass.name != MAIN || origin.owner !== host || !origin.valid() ||
                host.isDestroyed || host.isFinishing || !dialog.isShowing ||
                dialog.window?.decorView?.hasWindowFocus() != true ||
                clicked !== dialog.getButton(DialogInterface.BUTTON_POSITIVE) ||
                !clicked.isShown || !clicked.isEnabled || !clicked.hasWindowFocus() ||
                dialog.findViewById<TextView>(android.R.id.message)?.text?.toString() != message(origin, ar) ||
                command.targetPackage != origin.stamp.identity.packageName ||
                command.actionGoal != origin.actionGoal || command.launchGoal != origin.launchGoal ||
                !StrictClickFixtureProfile.allowedStamp(host, origin.stamp) ||
                current?.matches(origin) != true) return null
            return StrictMainActionDialogApproval(origin, SystemClock.elapsedRealtime())
        }
    }
}
