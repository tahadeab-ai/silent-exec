package com.silentexec.android.ui

import android.content.DialogInterface
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.LocalLauncherOpenReviewCandidate
import com.silentexec.android.exec.LocalLauncherOpenReviewCurrent
import com.silentexec.android.exec.LocalLauncherOpenReviewScope
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.snapshotFlow

/**
 * Actual first positive review artifact. It authorizes ONLY future app-open,
 * observation, and model proposal in this exact selected scope. This slice
 * has no execution/transfer API and cannot authorize a control action.
 * Only the exact owned modal below can issue one, after host focus returns.
 */
internal class ProductAppOpenReview private constructor(
    val selection: ProductLauncherDraftSelection,
    val approvedAtMs: Long
) {
    fun currentFor(current: LocalLauncherConfirmationScope, exactSelection: ProductLauncherDraftSelection?, nowMs: Long): Boolean =
        exactSelection === selection && current.matchesOrigin(selection.origin) &&
            approvedAtMs >= selection.staged.stagedAtMs && nowMs >= approvedAtMs &&
            nowMs - selection.staged.stagedAtMs < 120_000L

    private val issuedPermit = AtomicReference<Permit?>(null)

    /** The actual owned workspace may consume this review only once. */
    internal fun issueOpenPermit(current: LocalLauncherConfirmationScope,
                                 exactSelection: ProductLauncherDraftSelection?,
                                 host: MainActivity, runtimeOwner: Any, nowMs: Long): Permit? {
        if (Looper.myLooper() !== Looper.getMainLooper() || host !== selection.origin.owner ||
            MainActivity.activeInstance !== host || host.isDestroyed || host.isFinishing || !host.hasWindowFocus() ||
            host.lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED ||
            !currentFor(current, exactSelection, nowMs)) return null
        val permit = Permit(this, runtimeOwner)
        return permit.takeIf { issuedPermit.compareAndSet(null, permit) }
    }

    /** Actual review-owned one-use launch/observe only. No model or action authority. */
    internal class Permit internal constructor(private val approval: ProductAppOpenReview,
                                                private val runtimeOwner: Any) {
        val selection get() = approval.selection
        private val fence = ProductOpenPermitFence()
        private fun genuine() = approval.issuedPermit.get() === this
        private fun deadlineCurrent(): Boolean = SystemClock.elapsedRealtime().let { now ->
            now >= approval.approvedAtMs && now - selection.staged.stagedAtMs < 120_000L
        }
        internal fun current(): Boolean = genuine() && deadlineCurrent() && fence.current()
        internal fun bindEngine(engine: Any, owner: Any, lock: Any, service: Any): Boolean = genuine() &&
            deadlineCurrent() && owner === runtimeOwner && fence.bind(engine, lock, service)
        internal fun hostFocused(): Boolean = genuine() && deadlineCurrent() && fence.hostFocused()
        internal fun focusChanged(hasFocus: Boolean) = fence.focusChanged(hasFocus)
        internal fun claimedLaunch(): Boolean = fence.claimedLaunch()
        internal fun serviceCurrent(service: Any?): Boolean = fence.serviceCurrent(service)
        internal fun claimUnderLock(engine: Any, lock: Any, service: Any?): Boolean {
            if (!genuine() || !deadlineCurrent()) return false
            val snapshot = fence.captureClaim(engine, lock, service) ?: return false
            if (!deadlineCurrent()) { fence.revoke(); return false }
            return fence.commitClaim(engine, lock, service, snapshot)
        }
        internal fun revoke() = fence.revoke()
        internal fun finish() = fence.finish()
        override fun toString() = "ProductAppOpenReview.Permit(redacted)"
    }

    override fun toString() = "ProductAppOpenReview(redacted)"

    internal class Controller(
        private val host: MainActivity,
        private val currentScope: (AgentModelWork.ChooserReadToken?) -> LocalLauncherConfirmationScope,
        private val readWork: AgentModelWork,
        private val currentSelection: () -> ProductLauncherDraftSelection?,
        private val eligibleContext: () -> Boolean,
        private val arabic: () -> Boolean,
        private val publish: (ProductAppOpenReview) -> Unit
    ) {
        private enum class Phase { CHECKING, READY, RECHECKING, RETURNING }
        private class Review(val selection: ProductLauncherDraftSelection,
                             val openedAtMs: Long, val ar: Boolean) {
            val focus = LocalLauncherReviewFocusFence()
            val live = AtomicReference<LocalLauncherOpenReviewCurrent?>(null)
            lateinit var dialog: AlertDialog
            lateinit var status: TextView
            var decor: View? = null
            var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
            var phase = Phase.CHECKING
            var candidate: LocalLauncherOpenReviewCandidate? = null
            var scope: LocalLauncherOpenReviewScope? = null
            var approvedAtMs = -1L
            var watch: Job? = null
            var expiry: Job? = null
            var returnWork: Job? = null
        }

        private var pending: Review? = null
        private var worker: Job? = null
        private var workerToken: AgentModelWork.ChooserReadToken? = null
        val blocksAgent: Boolean get() = pending != null || worker?.isCompleted == false
        private fun mainThread() = check(Looper.myLooper() === Looper.getMainLooper())
        private fun local(ar: Boolean, en: String, translated: String) = if (ar) translated else en
        private fun positive(r: Review) = local(r.ar, "Approve app access", "الموافقة على فتح التطبيق")
        private fun within(r: Review): Boolean {
            val now = SystemClock.elapsedRealtime()
            return now >= r.openedAtMs && now - r.openedAtMs < 120_000L &&
                now >= r.selection.staged.stagedAtMs &&
                now - r.selection.staged.stagedAtMs < 120_000L
        }

        private fun owned(r: Review): LocalLauncherConfirmationScope? {
            mainThread()
            val scope = currentScope(workerToken)
            return scope.takeIf { pending === r && within(r) && eligibleContext() &&
                currentSelection() === r.selection && it.matchesOrigin(r.selection.origin) }
        }

        private fun exactDialog(r: Review): Boolean =
            owned(r) != null && r.dialog.isShowing &&
                r.decor === r.dialog.window?.decorView && r.decor?.hasWindowFocus() == true

        private fun refresh(r: Review): Boolean {
            val scope = owned(r)
            if (scope == null || !exactDialog(r) || r.phase == Phase.RETURNING) {
                r.live.set(null); return false
            }
            r.live.set(LocalLauncherOpenReviewCurrent(r.selection.staged, scope.owner, scope.sessionId,
                scope.mutationRevision, scope.exactDraft, scope.currentOwner, reviewVisible = true,
                offline = scope.source == InferenceSource.OFFLINE,
                interactive = scope.mode == ExecutionMode.INTERACTIVE, fastEnabled = scope.fastPathEnabled,
                historyReady = scope.historyReady, runtimeIdle = scope.runtimeIdle,
                checkpointEmpty = scope.checkpoint == LocalLauncherConfirmationScope.Checkpoint.EMPTY,
                attachmentsEmpty = scope.attachmentsEmpty, serviceConnected = scope.serviceConnected))
            return true
        }

        fun open(selection: ProductLauncherDraftSelection): Boolean {
            mainThread()
            if (blocksAgent || readWork.hasOutstandingWork() || !host.hasWindowFocus() ||
                currentSelection() !== selection || !eligibleContext() ||
                !currentScope(null).matchesOrigin(selection.origin)) return false
            val r = Review(selection, SystemClock.elapsedRealtime(), arabic())
            if (!within(r) || !r.focus.beginOwnDialog()) return false
            val content = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            content.addView(TextView(host).apply {
                text = local(r.ar, "Your goal: ", "هدفك: ") + selection.staged.exactGoal
            })
            content.addView(TextView(host).apply {
                text = local(r.ar, "Selected application: ", "التطبيق المختار: ") +
                    selection.stamp.displayedLabel + "\n\u2066" + selection.stamp.identity.packageName +
                    "\u2069\n\u2066" + selection.stamp.identity.activityName + "\u2069"
            })
            content.addView(TextView(host).apply {
                text = local(r.ar,
                    "This approval is only for opening this app, observing its screen, and proposing one action. No control may be clicked without a separate confirmation.",
                    "هذه الموافقة لفتح التطبيق ومراقبة شاشته واقتراح إجراء واحد فقط. لن يُضغط أي عنصر دون موافقة منفصلة.")
            })
            r.status = TextView(host).apply { text = local(r.ar, "Checking app identity…", "جارٍ التحقق من هوية التطبيق…") }
            content.addView(r.status)
            r.dialog = AlertDialog.Builder(host)
                .setTitle(local(r.ar, "Review app access", "مراجعة فتح التطبيق"))
                .setView(content)
                .setNegativeButton(local(r.ar, "Cancel", "إلغاء"), null)
                .setPositiveButton(positive(r), null).create()
            pending = r
            r.dialog.setOnDismissListener { dismissed(r) }
            val decor = r.dialog.window?.decorView ?: run { release(r); return false }
            r.decor = decor
            val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                if (pending === r && !r.focus.ownDialogFocusChanged(focused)) release(r)
            }
            r.focusListener = listener
            try {
                if (!decor.viewTreeObserver.isAlive) { release(r); return false }
                decor.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                r.dialog.show()
            } catch (_: Exception) { release(r); return false }
            if (pending !== r) return false
            if (decor.hasWindowFocus()) r.focus.ownDialogFocusChanged(true)
            val button = r.dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            button.isEnabled = false
            button.setOnClickListener { clicked ->
                if (pending !== r || r.phase != Phase.READY || !exactDialog(r) ||
                    clicked !== button || !clicked.isShown || !clicked.isEnabled ||
                    !clicked.hasWindowFocus() || button.text.toString() != positive(r)) {
                    release(r)
                } else confirm(r)
            }
            r.watch = host.lifecycleScope.launch {
                snapshotFlow { currentScope(workerToken) to eligibleContext() }.collect { (scope, eligible) ->
                    if (pending === r && (!eligible || !scope.matchesOrigin(selection.origin) ||
                            currentSelection() !== selection)) release(r)
                }
            }
            r.expiry = host.lifecycleScope.launch {
                delay(120_000L)
                if (pending === r) release(r)
            }
            // Bounded real focus acquisition before any package lookup.
            host.lifecycleScope.launch {
                val start = SystemClock.elapsedRealtime()
                while (pending === r && within(r) &&
                    SystemClock.elapsedRealtime() - start in 0L..1_999L) {
                    if (refresh(r)) { prepare(r, false); return@launch }
                    delay(50L)
                }
                release(r)
            }
            return true
        }

        private fun track(r: Review, block: suspend () -> Unit) {
            if (worker?.isCompleted == false) { release(r); return }
            val job = host.lifecycleScope.launch(start = CoroutineStart.LAZY) { block() }
            val token = readWork.trackChooserRead(host, job)
            if (token == null) { job.cancel(); release(r); return }
            worker = job
            workerToken = token
            job.invokeOnCompletion {
                host.runOnUiThread {
                    if (worker === job && workerToken === token) {
                        worker = null; workerToken = null
                    }
                }
            }
            if (!job.start()) release(r)
        }

        private fun prepare(r: Review, afterPositive: Boolean) {
            if (!refresh(r)) { release(r); return }
            val scope = LocalLauncherOpenReviewScope(r.selection.staged, r.openedAtMs, r.live::get)
            r.scope = scope
            val app = host.applicationContext
            track(r) {
                val candidate = withTimeoutOrNull(8_000L) {
                    withContext(Dispatchers.IO) {
                        AndroidExplicitAppLaunchDriver.captureOpenReviewCandidate(app, r.selection.lookup, scope)
                    }
                }
                if (pending !== r) return@track
                if (!refresh(r) || candidate == null || candidate.selection !== r.selection.staged) {
                    release(r); return@track
                }
                if (!afterPositive) {
                    r.candidate = candidate
                    r.phase = Phase.READY
                    r.status.text = local(r.ar, "Identity checked. Review before approving.", "تم التحقق من الهوية. راجع قبل الموافقة.")
                    r.dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = true
                } else {
                    // Actual positive already recorded. Fresh second stamp
                    // reproof must match and be consumed while exact modal
                    // remains visible; only then permit host-focus return.
                    if (!r.selection.lookup.takeOpenReviewCandidate(scope, candidate) ||
                        !r.focus.approveOwnDialog(exactDialog(r))) {
                        release(r); return@track
                    }
                    r.phase = Phase.RETURNING
                    r.live.set(null); scope.revoke()
                    r.dialog.dismiss()
                }
            }
        }

        private fun confirm(r: Review) {
            if (!refresh(r) || worker?.isCompleted == false) { release(r); return }
            val candidate = r.candidate ?: run { release(r); return }
            val first = r.scope ?: run { release(r); return }
            if (!r.selection.lookup.takeOpenReviewCandidate(first, candidate)) { release(r); return }
            first.revoke()
            r.candidate = null
            r.approvedAtMs = SystemClock.elapsedRealtime()
            r.phase = Phase.RECHECKING
            r.dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false
            r.status.text = local(r.ar, "Rechecking app identity…", "جارٍ إعادة التحقق من هوية التطبيق…")
            prepare(r, true)
        }

        private fun dismissed(r: Review) {
            if (pending !== r) return
            if (r.phase != Phase.RETURNING || r.approvedAtMs < r.openedAtMs) { release(r); return }
            val start = SystemClock.elapsedRealtime()
            r.returnWork = host.lifecycleScope.launch {
                while (pending === r && within(r) && SystemClock.elapsedRealtime() - start in 0L..1_999L) {
                    if (owned(r) == null) break
                    if (host.hasWindowFocus() && r.focus.hostFocusChanged(true) &&
                        r.focus.isHostRegained() && worker?.isCompleted != false && !readWork.hasOutstandingWork()) {
                        val approved = ProductAppOpenReview(r.selection, r.approvedAtMs)
                        release(r, cancelReturn = false)
                        publish(approved)
                        return@launch
                    }
                    delay(50L)
                }
                release(r)
            }
        }

        fun hostFocusChanged(focused: Boolean) {
            mainThread()
            pending?.let { if (!it.focus.hostFocusChanged(focused)) release(it) }
        }

        fun cancel() {
            mainThread()
            pending?.let { release(it) }
        }

        private fun release(r: Review, cancelReturn: Boolean = true) {
            mainThread()
            if (pending !== r) return
            pending = null
            r.live.set(null)
            r.scope?.revoke()
            r.focus.invalidate()
            r.watch?.cancel(); r.expiry?.cancel()
            if (cancelReturn) r.returnWork?.cancel()
            worker?.cancel()
            val observer = r.decor?.viewTreeObserver
            val listener = r.focusListener
            if (listener != null && observer?.isAlive == true) observer.removeOnWindowFocusChangeListener(listener)
            r.focusListener = null; r.decor = null; r.candidate = null
            r.dialog.dismiss()
        }
    }
}
