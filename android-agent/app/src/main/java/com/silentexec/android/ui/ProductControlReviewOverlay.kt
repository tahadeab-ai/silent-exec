package com.silentexec.android.ui

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.silentexec.android.exec.ProductCheckablePrompt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Distinct actually visible control review, no executor and no control click.
 * Exact existing strict target reads only; no inactive-window fallback or
 * observer exemption. A touch is merely pending until a fresh post-touch
 * underlying target proof, then actual visible owner recheck and removal.
 */
internal class ProductControlReviewOverlay(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val app = context.applicationContext

    internal sealed interface Result {
        object RejectedByUser : Result
        object NotApproved : Result
        object CleanupUncertain : Result
        class Approved internal constructor(val receipt: Receipt) : Result
    }

    internal class Receipt internal constructor(
        internal val proposal: ProductCheckablePrompt.Proposal,
        private val exactReview: Any
    ) {
        private val used = AtomicBoolean(false)
        internal fun consume(proposal: ProductCheckablePrompt.Proposal, review: Any): Boolean =
            this.proposal === proposal && exactReview === review && used.compareAndSet(false, true)
        override fun toString() = "ProductControlReviewReceipt(redacted)"
    }

    private class SecureButton(context: Context, private val obscured: () -> Unit) : Button(context) {
        init { filterTouchesWhenObscured = true }
        override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
            if ((event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                        MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) != 0) {
                obscured()
                return false
            }
            return super.onFilterTouchEventForSecurity(event)
        }
        // No accessibility or programmatic performClick can approve. The
        // isolated fixture uses exact physical touchscreen DOWN/UP only.
        override fun performClick(): Boolean = false
    }

    private class Gesture(val touch: ProductControlReviewFence.Touch, val button: Button,
                          val downTime: Long, val pointerId: Int, val deviceId: Int)

    private class Review(
        val owner: ProductControlReviewOverlay,
        val proposal: ProductCheckablePrompt.Proposal,
        val appLabel: String,
        val goal: String,
        val current: () -> Boolean
    ) {
        val done = CountDownLatch(1)
        val shown = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val visible = AtomicBoolean(false)
        val result = AtomicReference<Result?>(null)
        val exactToken = Any()
        val fence = ProductControlReviewFence()
        // UI-thread-owned actual views/touch only.
        var root: LinearLayout? = null
        var positive: Button? = null
        var negative: Button? = null
        var requiredRows: List<Pair<TextView, String>> = emptyList()
        var manager: WindowManager? = null
        var addAttempted = false
        val closing = AtomicBoolean(false)
        var gesture: Gesture? = null
    }
    private companion object { val active = AtomicReference<Review?>(null) }

    private fun live(r: Review): Boolean = r.owner === this && active.get() === r &&
        !r.cancelled.get() && runCatching { r.current() }.getOrDefault(false)

    private fun visiblePresentation(r: Review): Boolean {
        val root = r.root ?: return false
        val rootBounds = Rect()
        return live(r) && root.isAttachedToWindow && root.isShown && root.windowToken != null &&
            root.windowVisibility == View.VISIBLE && root.getGlobalVisibleRect(rootBounds) &&
            r.requiredRows.isNotEmpty() && r.requiredRows.all { (view, expected) ->
                val visible = Rect()
                view.isAttachedToWindow && view.isShown && view.windowToken === root.windowToken &&
                    view.text.toString() == expected && view.getGlobalVisibleRect(visible) &&
                    !visible.isEmpty && visible.width() == view.width && visible.height() == view.height &&
                    rootBounds.contains(visible)
            }
    }

    private fun exactVisible(r: Review, clicked: View, positive: Boolean): Boolean {
        val root = r.root ?: return false
        val button = (if (positive) r.positive else r.negative) ?: return false
        val rootBounds = Rect()
        val buttonBounds = Rect()
        return visiblePresentation(r) && clicked === button && button.isAttachedToWindow &&
            button.isShown && button.isEnabled && button.windowToken === root.windowToken &&
            button.text.toString() == (if (positive) "Approve this control" else "Reject control") &&
            root.getGlobalVisibleRect(rootBounds) && button.getGlobalVisibleRect(buttonBounds) &&
            !buttonBounds.isEmpty && rootBounds.contains(buttonBounds) &&
            buttonBounds.width() == button.width && buttonBounds.height() == button.height
    }

    private fun burn(r: Review) {
        r.fence.invalidate()
        r.cancelled.set(true)
        main.post { close(r, null) }
    }

    private fun touch(r: Review, button: Button, positive: Boolean, event: MotionEvent): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (!live(r) || (event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                    MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) != 0 ||
            !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || event.pointerCount != 1 ||
            !exactVisible(r, button, positive) || event.x < 0 || event.y < 0 ||
            event.x >= button.width || event.y >= button.height) {
            burn(r); return true
        }
        val now = SystemClock.elapsedRealtime()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (r.gesture != null) { burn(r); return true }
                val start = r.fence.beginTouch(positive, now) ?: return true
                r.gesture = Gesture(start, button, event.downTime, event.getPointerId(0), event.deviceId)
            }
            MotionEvent.ACTION_MOVE -> {
                val g = r.gesture ?: return true
                if (g.button !== button || g.downTime != event.downTime ||
                    g.pointerId != event.getPointerId(0) || g.deviceId != event.deviceId) burn(r)
            }
            MotionEvent.ACTION_UP -> {
                val g = r.gesture ?: return true
                r.gesture = null
                if (g.button !== button || g.downTime != event.downTime ||
                    g.pointerId != event.getPointerId(0) || g.deviceId != event.deviceId ||
                    event.eventTime < event.downTime || !r.fence.finishTouch(g.touch, now)) burn(r)
            }
            else -> burn(r)
        }
        return true
    }

    private fun show(r: Review) {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (!live(r) || Build.VERSION.SDK_INT < 29 || !Settings.canDrawOverlays(app)) {
            close(r, null); return
        }
        val manager = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: run { close(r, null); return }
        val pad = (16 * app.resources.displayMetrics.density).toInt()
        val root = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = pad.toFloat() }
        }
        fun row(text: String) = TextView(app).apply {
            this.text = text; setTextColor(Color.BLACK); textSize = 16f
        }
        val rows = listOf("Review one proposed control", "Selected application: " + r.appLabel,
            "Your goal: " + r.goal, "Control: " + r.proposal.label,
            "Checked state: " + (if (r.proposal.checkedBefore) "On → Off" else "Off → On"),
            "Review only. No control action runs in this qualification.")
        r.requiredRows = rows.map { text -> row(text).also { root.addView(it) } to text }
        val negative = SecureButton(app) { burn(r) }.apply { text = "Reject control"; isEnabled = false }
        val positive = SecureButton(app) { burn(r) }.apply { text = "Approve this control"; isEnabled = false }
        root.addView(negative); root.addView(positive)
        r.root = root; r.positive = positive; r.negative = negative; r.manager = manager
        negative.setOnTouchListener { _, event -> touch(r, negative, false, event) }
        positive.setOnTouchListener { _, event -> touch(r, positive, true, event) }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!r.closing.get() && visiblePresentation(r)) {
                r.visible.set(true); r.shown.countDown()
            } else if (r.visible.get() && !r.closing.get()) burn(r)
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { if (!r.closing.get()) burn(r) }
        })
        try {
            r.addAttempted = true
            manager.addView(root, WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL })
        } catch (_: Exception) { close(r, null) }
    }

    private fun close(r: Review, verified: ProductControlReviewFence.Touch?) {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (r.owner !== this || active.get() !== r || r.result.get() != null) return
        val button = if (verified?.positive == true) r.positive else r.negative
        val actualTouch = verified != null && button != null && exactVisible(r, button, verified.positive) &&
            r.fence.consumeVerified(verified, SystemClock.elapsedRealtime())
        r.closing.set(true)
        r.visible.set(false)
        r.fence.invalidate()
        var removed = true
        val root = r.root
        if (r.addAttempted && root != null) {
            removed = try {
                requireNotNull(r.manager).removeViewImmediate(root)
                !root.isAttachedToWindow
            } catch (_: Exception) { false }
        }
        val detached = removed && active.compareAndSet(r, null)
        val acknowledged = detached && ProductOverlayAdmissionFence.releaseVerified(r.exactToken)
        val result = if (!acknowledged) {
            ProductOverlayAdmissionFence.markUncertain(r.exactToken)
            r.cancelled.set(true)
            Result.CleanupUncertain
        } else {
            r.root = null; r.positive = null; r.negative = null; r.manager = null; r.requiredRows = emptyList()
            if (actualTouch && !r.cancelled.get() && verified?.positive == true && runCatching { r.current() }.getOrDefault(false))
                Result.Approved(Receipt(r.proposal, r.exactToken))
            else if (actualTouch && !r.cancelled.get() && verified?.positive == false && runCatching { r.current() }.getOrDefault(false))
                Result.RejectedByUser
            else Result.NotApproved
        }
        r.result.compareAndSet(null, result); r.shown.countDown(); r.done.countDown()
    }

    fun cancel() { active.get()?.takeIf { it.owner === this }?.let(::burn) }

    /** Same synchronous counted worker, no engine locks during Binder/gesture wait. */
    fun awaitReview(proposal: ProductCheckablePrompt.Proposal, appLabel: String, goal: String,
                    current: () -> Boolean): Result {
        check(Looper.myLooper() !== Looper.getMainLooper())
        val r = Review(this, proposal, appLabel, goal, current)
        if (!ProductOverlayAdmissionFence.reserve(r.exactToken)) return Result.CleanupUncertain
        if (!active.compareAndSet(null, r)) {
            ProductOverlayAdmissionFence.markUncertain(r.exactToken)
            return Result.CleanupUncertain
        }
        main.post { show(r) }
        val started = SystemClock.elapsedRealtime()
        try {
            if (!r.shown.await(2, TimeUnit.SECONDS) || !r.visible.get()) burn(r)
            while (SystemClock.elapsedRealtime() - started in 0L..29_999L && r.done.count != 0L) {
                // Intentional removal is not a target mismatch. Keep the
                // worker waiting for the exact acknowledged close result;
                // external cancellation still marks cancelled separately.
                if (r.closing.get()) {
                    if (r.done.await(25, TimeUnit.MILLISECONDS)) break
                    continue
                }
                if (!live(r) || !r.visible.get()) { burn(r); break }
                val now = SystemClock.elapsedRealtime()
                when (r.fence.phase()) {
                    ProductControlReviewFence.Phase.CHECKING -> {
                        // Strict underlying active application read, with
                        // full original sensitive scan and exact control.
                        // If the own overlay obscures/steals active root or
                        // any state differs, no fallback: burn this review.
                        if (!proposal.freshCurrent { !live(r) || !r.visible.get() } ||
                            !r.fence.recordActiveProof(SystemClock.elapsedRealtime())) { burn(r); break }
                        main.post {
                            if (live(r) && visiblePresentation(r)) {
                                r.positive?.isEnabled = true; r.negative?.isEnabled = true
                            } else burn(r)
                        }
                    }
                    ProductControlReviewFence.Phase.READY -> r.fence.beginRefresh(now)
                    ProductControlReviewFence.Phase.TOUCHING -> {
                        // No arbitrary inactive-root read during the bounded
                        // single touch. Exact preproof <=500ms; UP triggers
                        // immediate post-touch strict underlying reproof.
                        if (r.fence.expireTouch(now)) { burn(r); break }
                    }
                    ProductControlReviewFence.Phase.VERIFYING -> {
                        val exact = r.fence.pendingTouch()
                        if (exact == null) { burn(r); break }
                        if (!proposal.freshCurrent { !live(r) || !r.visible.get() } ||
                            !r.fence.recordPostTouchProof(exact, SystemClock.elapsedRealtime())) { burn(r); break }
                        main.post { close(r, exact) }
                    }
                    ProductControlReviewFence.Phase.VERIFIED -> Unit
                    ProductControlReviewFence.Phase.TERMINAL -> break
                }
                if (r.done.await(25, TimeUnit.MILLISECONDS)) break
            }
        } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        if (r.done.count != 0L) {
            burn(r)
            try {
                if (!r.done.await(2, TimeUnit.SECONDS)) {
                    ProductOverlayAdmissionFence.markUncertain(r.exactToken)
                    return Result.CleanupUncertain
                }
            } catch (_: InterruptedException) {
                ProductOverlayAdmissionFence.markUncertain(r.exactToken)
                return Result.CleanupUncertain
            }
        }
        val result = r.result.get() ?: return Result.CleanupUncertain
        return if (result is Result.Approved && runCatching { current() }.getOrDefault(false) &&
            result.receipt.consume(proposal, r.exactToken) && proposal.consumeReviewOnce()) result
        else if (result === Result.CleanupUncertain || result === Result.RejectedByUser) result else Result.NotApproved
    }
}
