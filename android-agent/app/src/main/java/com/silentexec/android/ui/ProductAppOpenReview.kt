package com.silentexec.android.ui

import android.os.Build
import android.view.WindowInsets
import android.view.WindowManager
import androidx.appcompat.widget.AppCompatButton
import android.graphics.Rect
import android.graphics.Point
import android.text.Layout
import android.view.Gravity
import android.widget.ScrollView
import kotlin.math.ceil
import kotlin.math.floor
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialog
import android.view.Window
import androidx.lifecycle.lifecycleScope
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AndroidExplicitAppLaunchDriver
import com.silentexec.android.exec.SilentExecAccessibilityService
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

/** Read-only exact owned synthetic fixture observation; never grants authority. */
internal class ProductReviewPresentationForTest(
    val exactScroll: Any, val scrollY: Int, val identityReady: Boolean
)

/**
 * Actual first positive review artifact. It authorizes ONLY future app-open
 * and observation in this exact selected scope. This cannot authorize
 * model inference or a control action.
 * Only the exact owned modal below can issue one, after host focus returns.
 */
internal class ProductAppOpenReview private constructor(
    val selection: ProductLauncherDraftSelection,
    val approvedAtMs: Long,
    private val service: SilentExecAccessibilityService
) {
    fun currentFor(current: LocalLauncherConfirmationScope, exactSelection: ProductLauncherDraftSelection?, nowMs: Long): Boolean =
        exactSelection === selection && SilentExecAccessibilityService.get() === service &&
            current.matchesOrigin(selection.origin) &&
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
            deadlineCurrent() && owner === runtimeOwner && service === approval.service && fence.bind(engine, lock, service)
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
        internal fun settleVerifiedUnderLock(engine: Any, lock: Any, service: Any?): Boolean =
            genuine() && deadlineCurrent() && service === approval.service &&
                fence.settleVerified(engine, lock, service)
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

        /**
         * Record which exact layout lines were actually presented by the
         * owned dialog. Position-only scrolling retains evidence; text,
         * viewport or layout changes invalidate it. This does not claim
         * a person understood the text, nor confer approval authority.
         */
        private class RequiredRow(val view: TextView, val expectedText: String) {
            private var identity: Layout? = null
            private var width = -1
            private var height = -1
            private var seen = BooleanArray(0)
            fun reset() { identity = null; width = -1; height = -1; seen = BooleanArray(0) }
            private fun currentLayout(): Layout? {
                val layout = view.layout ?: run { reset(); return null }
                if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0 ||
                    view.text.toString() != expectedText || layout.text.toString() != expectedText ||
                    layout.lineCount !in 1..1024 || view.ellipsize != null ||
                    (0 until layout.lineCount).any { layout.getEllipsisCount(it) != 0 }) {
                    reset()
                    return null
                }
                if (identity !== layout || width != view.width || height != view.height ||
                    seen.size != layout.lineCount) {
                    identity = layout; width = view.width; height = view.height
                    seen = BooleanArray(layout.lineCount)
                }
                return layout
            }
            fun recordPresentedLines(scroll: ScrollView, decor: View) {
                val layout = currentLayout() ?: return
                if (!view.isShown || view.alpha != 1f || view.windowToken !== decor.windowToken) return
                val visible = Rect()
                val viewport = Rect()
                val origin = Point()
                if (view.scrollX != 0 || view.scrollY != 0 ||
                    !view.getGlobalVisibleRect(visible, origin) || !scroll.getGlobalVisibleRect(viewport) ||
                    !visible.intersect(viewport)) return
                // Both rectangles and offset are in the root view's exact
                // coordinate system; do not mix screen and root coordinates.
                val x = origin.x + view.totalPaddingLeft
                val y = origin.y + view.totalPaddingTop
                for (line in seen.indices) {
                    val left = x + floor(layout.getLineLeft(line)).toInt()
                    val right = x + ceil(layout.getLineRight(line)).toInt()
                    val top = y + layout.getLineTop(line)
                    val bottom = y + layout.getLineBottom(line)
                    if (right >= left && bottom > top && left >= visible.left && right <= visible.right &&
                        top >= visible.top && bottom <= visible.bottom) seen[line] = true
                }
            }
            fun allPresented(decor: View): Boolean =
                currentLayout() != null && view.windowToken === decor.windowToken && seen.all { it }
        }

        private class Review(val selection: ProductLauncherDraftSelection,
                             val openedAtMs: Long, val ar: Boolean, val service: SilentExecAccessibilityService) {
            val focus = LocalLauncherReviewFocusFence()
            val live = AtomicReference<LocalLauncherOpenReviewCurrent?>(null)
            lateinit var dialog: AppCompatDialog
            lateinit var status: TextView
            lateinit var scroll: ScrollView
            val requiredRows = mutableListOf<RequiredRow>()
            var presentationWidth = -1
            var presentationHeight = -1
            var drawListener: ViewTreeObserver.OnDrawListener? = null
            var reviewButton: android.widget.Button? = null
            var cancelButton: android.widget.Button? = null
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
                currentSelection() === r.selection && SilentExecAccessibilityService.get() === r.service &&
                it.matchesOrigin(r.selection.origin) }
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

        private fun samePresentationViewport(r: Review): Boolean {
            val width = r.scroll.width
            val height = r.scroll.height
            if (width <= 0 || height <= 0 || !r.scroll.isAttachedToWindow) return false
            if (width != r.presentationWidth || height != r.presentationHeight) {
                r.presentationWidth = width
                r.presentationHeight = height
                r.requiredRows.forEach { it.reset() }
            }
            return true
        }

        private fun fullyVisibleButton(r: Review, button: android.widget.Button): Boolean {
            val localBounds = Rect()
            return button === r.reviewButton && button.isShown && button.hasWindowFocus() &&
                button.windowToken === r.decor?.windowToken &&
                button.width > 0 && button.height > 0 && button.getLocalVisibleRect(localBounds) &&
                localBounds == Rect(0, 0, button.width, button.height)
        }

        /** Exact native label layout must also fit its own full visible button. */
        private fun footerLabelFullyLaidOut(button: android.widget.Button, expected: String): Boolean {
            val layout = button.layout ?: return false
            if (button.text.toString() != expected || layout.text.toString() != expected ||
                button.ellipsize != null || button.scrollX != 0 || button.scrollY != 0 ||
                button.height < dp(48) || layout.lineCount !in 1..64 ||
                layout.width <= 0 || layout.width > button.width - button.totalPaddingLeft - button.totalPaddingRight)
                return false
            for (line in 0 until layout.lineCount) {
                val left = layout.getLineLeft(line)
                val right = layout.getLineRight(line)
                val top = layout.getLineTop(line)
                val bottom = layout.getLineBottom(line)
                if (layout.getEllipsisCount(line) != 0 || !left.isFinite() || !right.isFinite() ||
                    left < 0f || right < left || right > layout.width || bottom <= top ||
                    button.totalPaddingTop + top < 0 ||
                    button.totalPaddingTop + bottom > button.height - button.totalPaddingBottom)
                    return false
            }
            return true
        }

        private fun footerFullyVisible(r: Review): Boolean {
            val approval = r.reviewButton ?: return false
            val cancel = r.cancelButton ?: return false
            val localBounds = Rect()
            return fullyVisibleButton(r, approval) && footerLabelFullyLaidOut(approval, positive(r)) &&
                footerLabelFullyLaidOut(cancel, local(r.ar, "Cancel", "إلغاء")) &&
                cancel.isShown && cancel.isEnabled &&
                cancel.hasWindowFocus() && cancel.windowToken === r.decor?.windowToken &&
                cancel.width > 0 && cancel.height > 0 && cancel.getLocalVisibleRect(localBounds) &&
                localBounds == Rect(0, 0, cancel.width, cancel.height)
        }

        private data class ReviewWindowBounds(val width: Int, val height: Int, val horizontalFooter: Boolean)

        private fun dp(value: Int): Int = (value * host.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        /**
         * This product route is already API30+. Use the host's current
         * window, not full-display guesses. A fixed available dialog shell
         * allows its weighted scroll body to shrink independently of the
         * actual accessible footer. No permission or window overlay.
         */
        private fun availableReviewWindow(): ReviewWindowBounds? {
            if (Build.VERSION.SDK_INT < 30) return null
            return runCatching {
                val metrics = host.windowManager.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val margin = dp(12)
                val width = metrics.bounds.width() - insets.left - insets.right - margin * 2
                val height = metrics.bounds.height() - insets.top - insets.bottom - margin * 2
                if (width !in dp(160)..16_384 || height !in dp(220)..16_384) return null
                val fontScale = host.resources.configuration.fontScale
                if (!fontScale.isFinite() || fontScale <= 0f) return null
                ReviewWindowBounds(width, height, width >= dp(320) && fontScale <= 1.3f)
            }.getOrNull()
        }

        private fun footerButton(id: Int, label: String): android.widget.Button =
            AppCompatButton(host).apply {
                this.id = id
                text = label
                setAllCaps(false)
                gravity = Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                setSingleLine(false)
                setHorizontallyScrolling(false)
                ellipsize = null
                maxLines = Int.MAX_VALUE
                minimumHeight = dp(48)
                setMinHeight(dp(48))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                isFocusable = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }

        private fun allRequiredPresented(r: Review): Boolean {
            val decor = r.decor ?: return false
            return pending === r && r.requiredRows.size == 5 && samePresentationViewport(r) &&
                r.requiredRows.all { it.allPresented(decor) }
        }

        private fun updateApprovalEnabled(r: Review) {
            if (pending !== r) return
            val button = r.reviewButton ?: return
            val enabled = r.phase == Phase.READY && worker?.isCompleted != false &&
                !readWork.hasOutstandingWork() && r.dialog.isShowing &&
                r.decor === r.dialog.window?.decorView && r.decor?.hasWindowFocus() == true &&
                footerFullyVisible(r) && allRequiredPresented(r)
            if (button.isEnabled != enabled) button.isEnabled = enabled
        }

        fun open(selection: ProductLauncherDraftSelection): Boolean {
            mainThread()
            if (Build.VERSION.SDK_INT < 30 || blocksAgent || readWork.hasOutstandingWork() || !host.hasWindowFocus() ||
                currentSelection() !== selection || !eligibleContext() ||
                !currentScope(null).matchesOrigin(selection.origin)) return false
            val dimensions = availableReviewWindow() ?: return false
            val service = SilentExecAccessibilityService.get() ?: return false
            val r = Review(selection, SystemClock.elapsedRealtime(), arabic(), service)
            if (!within(r) || !r.focus.beginOwnDialog()) return false
            val content = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            r.scroll = ScrollView(host).apply {
                isFillViewport = true
                isFocusable = true
                isVerticalScrollBarEnabled = true
                addView(content, android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT))
            }
            val instruction = TextView(host).apply {
                text = local(r.ar, "Scroll to review all details before approving.", "مرّر لمراجعة جميع التفاصيل قبل الموافقة.")
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            }
            content.addView(instruction)
            fun required(value: String) {
                val row = TextView(host).apply {
                    text = value
                    gravity = Gravity.TOP or Gravity.START
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                    setSingleLine(false)
                    setHorizontallyScrolling(false)
                    ellipsize = null
                    maxLines = Int.MAX_VALUE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0,
                        (8 * resources.displayMetrics.density).toInt())
                }
                content.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                r.requiredRows.add(RequiredRow(row, value))
            }
            required(local(r.ar, "Your goal: ", "هدفك: ") + selection.staged.exactGoal)
            required(local(r.ar, "Selected application: ", "التطبيق المختار: ") + selection.stamp.displayedLabel)
            required(local(r.ar, "Package: ", "الحزمة: ") + "\u2066" + selection.stamp.identity.packageName + "\u2069")
            required(local(r.ar, "Component: ", "المكوّن: ") + "\u2066" + selection.stamp.identity.activityName + "\u2069")
            required(local(r.ar,
                "Open and verify this app only. No control will be used, and your task is not completed.",
                "فتح التطبيق والتحقق منه فقط. لن يتم استخدام أي عنصر تحكم، ولن تكتمل مهمتك."))
            r.status = TextView(host).apply { text = local(r.ar, "Checking app identity…", "جارٍ التحقق من هوية التطبيق…") }
            content.addView(r.status)
            // Own the title/body/footer in a plain AppCompatDialog: no
            // hidden AlertDialog button panel or duplicate platform button
            // ids. The body alone consumes the remaining available height.
            val title = local(r.ar, "Review app access", "مراجعة فتح التطبيق")
            val shell = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = if (r.ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                val heading = TextView(host).apply {
                    text = title
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
                    setSingleLine(false)
                    setHorizontallyScrolling(false)
                    ellipsize = null
                    maxLines = Int.MAX_VALUE
                    setPadding(dp(16), dp(12), dp(16), dp(8))
                    androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                addView(heading, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(r.scroll, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            val cancel = footerButton(android.R.id.button2, local(r.ar, "Cancel", "إلغاء"))
            val button = footerButton(android.R.id.button1, positive(r))
            button.isEnabled = false
            r.cancelButton = cancel
            r.reviewButton = button
            val footer = LinearLayout(host).apply {
                orientation = if (dimensions.horizontalFooter) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (dimensions.horizontalFooter) {
                    addView(cancel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(4)
                    })
                    addView(button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(4)
                    })
                } else {
                    addView(cancel, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    addView(button, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    })
                }
            }
            shell.addView(footer, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            val modal = AppCompatDialog(host)
            if (!modal.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)) {
                modal.dismiss()
                return false
            }
            r.dialog = modal.apply {
                setTitle(title)
                setCancelable(true)
                setContentView(shell)
            }
            cancel.setOnClickListener { clicked ->
                if (pending === r && clicked === r.cancelButton) release(r)
            }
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
                val ownedWindow = r.dialog.window ?: run { release(r); return false }
                ownedWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                r.dialog.show()
                // Exact measured window sizing after the dialog has attached.
                // Actual visibility is still required by footerFullyVisible.
                if (r.dialog.window !== ownedWindow) { release(r); return false }
                ownedWindow.setLayout(dimensions.width, dimensions.height)
            } catch (_: Exception) { release(r); return false }
            if (pending !== r) return false
            if (decor.hasWindowFocus()) r.focus.ownDialogFocusChanged(true)
            button.filterTouchesWhenObscured = true
            button.setOnTouchListener { _, event ->
                (event.flags and (android.view.MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                    android.view.MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) != 0
            }
            // Record actual drawn lines only. Posting the state update avoids
            // mutating a view or removing a listener during the draw itself.
            val draw = ViewTreeObserver.OnDrawListener {
                if (pending === r && r.dialog.isShowing && r.decor === decor &&
                    decor.hasWindowFocus() && samePresentationViewport(r)) {
                    r.requiredRows.forEach { it.recordPresentedLines(r.scroll, decor) }
                    decor.post { updateApprovalEnabled(r) }
                }
            }
            if (!decor.viewTreeObserver.isAlive) { release(r); return false }
            r.drawListener = draw
            decor.viewTreeObserver.addOnDrawListener(draw)
            decor.invalidate()
            button.setOnClickListener { clicked ->
                if (pending !== r || r.phase != Phase.READY || !exactDialog(r) ||
                    clicked !== button || !button.isEnabled || !footerFullyVisible(r) ||
                    !allRequiredPresented(r) || button.text.toString() != positive(r)) {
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
                        updateApprovalEnabled(r)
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
                    r.status.text = local(r.ar, "Identity checked. Review all details before approving.", "تم التحقق من الهوية. راجع جميع التفاصيل قبل الموافقة.")
                    updateApprovalEnabled(r)
                } else {
                    // Actual positive already recorded. Fresh second stamp
                    // reproof must match and be consumed while exact modal
                    // remains visible; only then permit host-focus return.
                    if (!allRequiredPresented(r) ||
                        !footerFullyVisible(r) ||
                        !r.selection.lookup.takeOpenReviewCandidate(scope, candidate) ||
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
            if (!refresh(r) || worker?.isCompleted == false || !allRequiredPresented(r) ||
                !footerFullyVisible(r)) { release(r); return }
            val candidate = r.candidate ?: run { release(r); return }
            val first = r.scope ?: run { release(r); return }
            if (!r.selection.lookup.takeOpenReviewCandidate(first, candidate)) { release(r); return }
            first.revoke()
            r.candidate = null
            r.approvedAtMs = SystemClock.elapsedRealtime()
            r.phase = Phase.RECHECKING
            val button = r.reviewButton ?: run { release(r); return }
            button.isEnabled = false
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
                        val approved = ProductAppOpenReview(r.selection, r.approvedAtMs, r.service)
                        release(r, cancelReturn = false)
                        publish(approved)
                        return@launch
                    }
                    delay(50L)
                }
                release(r)
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun presentationForTest(): ProductReviewPresentationForTest? {
            mainThread()
            val r = pending ?: return null
            if (!com.silentexec.android.BuildConfig.DEBUG || host.packageName != "com.silentexec.android.debug" ||
                android.os.Build.VERSION.SDK_INT != 31 || !android.os.Build.SUPPORTED_ABIS.contains("x86_64") ||
                !exactDialog(r) || !r.scroll.isShown) return null
            return ProductReviewPresentationForTest(r.scroll, r.scroll.scrollY, r.phase == Phase.READY)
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
            val draw = r.drawListener
            if (draw != null && observer?.isAlive == true) observer.removeOnDrawListener(draw)
            r.drawListener = null; r.reviewButton = null; r.cancelButton = null
            r.requiredRows.forEach { it.reset() }
            r.focusListener = null; r.decor = null; r.candidate = null
            r.dialog.dismiss()
        }
    }
}
