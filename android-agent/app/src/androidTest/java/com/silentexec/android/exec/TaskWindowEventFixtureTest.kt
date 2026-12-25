package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Dialog
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.ui.MainActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.Test

/**
 * Real Android events through UiAutomation's accessibility-service listener.
 * The actual app service is bound concurrently; its existing global timestamp
 * is observed only as corroboration, not as per-event identity evidence.
 * No production listener or agent dispatch is changed.
 */
class TaskWindowEventFixtureTest {
    private data class OwnedEvent(
        val window: TaskWindowSettler.WindowKey,
        val kind: TaskWindowSettler.EventKind,
        val originalUptimeMs: Long,
        val receiptUptimeMs: Long
    )

    @Test
    fun realOwnedWindowEventsRespectTaskAndWindowLeases() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        check(InstrumentationRegistry.getArguments().getString("taskWindowEventFixture") == "true")
        val connectivity = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        check(connectivity.activeNetwork == null)
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        fun shell(cmd: String) = auto.executeShellCommand(cmd).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
                input.readBytes().toString(Charsets.UTF_8).trim()
            }
        }
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldEnabled = shell("settings get secure accessibility_enabled")
        check(oldServices in listOf("", "null"))
        check(oldEnabled in listOf("", "null", "0", "1"))
        fun await(label: String, timeoutMs: Long = 10_000, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(20)
            }
            error(label)
        }
        fun mark(value: String) = Log.i("TaskWindowEventQA", value)

        // Test adapter routes only metadata, never event source, text, class,
        // content description, screenshot, or an external package identity.
        val waiterEntered = CountDownLatch(1)
        val waiterRef = AtomicReference<Thread>()
        val router = TaskWindowSettler {
            if (Thread.currentThread() === waiterRef.get()) waiterEntered.countDown()
            SystemClock.uptimeMillis()
        }
        val adapterLock = Any()
        val expected = AtomicReference<TaskWindowSettler.WindowKey?>()
        val lastAccepted = AtomicReference<OwnedEvent?>()
        val lastOffTarget = AtomicReference<OwnedEvent?>()
        val lastWithoutLease = AtomicReference<OwnedEvent?>()
        val rejectedWindowState = AtomicReference<OwnedEvent?>()
        val contentReceiptCount = AtomicLong()
        val badAccepted = AtomicLong()
        val acceptedCount = AtomicLong()
        val badTimestamp = AtomicLong()
        var activity: MainActivity? = null
        var dialog: Dialog? = null
        var changed = false
        var worker: Thread? = null

        try {
            val launched = inst.startActivitySync(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            lateinit var baseView: TextView
            inst.runOnMainSync {
                baseView = TextView(launched).apply {
                    text = "Owned synthetic fixture"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                launched.setContentView(baseView)
            }
            changed = true
            shell("settings put secure enabled_accessibility_services ${component.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            await("Owned accessibility service unavailable", 30_000) {
                manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
                    val s = it.resolveInfo?.serviceInfo
                    s != null && ComponentName(s.packageName, s.name) == component
                } && SilentExecAccessibilityService.get() != null
            }
            val svc = checkNotNull(SilentExecAccessibilityService.get())
            mark("actual_app_service_bound_offline")

            // Independently verify the active application window; no text/node
            // traversal and no fallback to a previously active window.
            fun currentWindow(): TaskWindowSettler.WindowKey? {
                var result: TaskWindowSettler.WindowKey? = null
                inst.runOnMainSync {
                    val root = svc.rootInActiveWindow ?: return@runOnMainSync
                    val window = root.window ?: return@runOnMainSync
                    if (root.packageName?.toString() != ctx.packageName || !window.isActive ||
                        window.type != AccessibilityWindowInfo.TYPE_APPLICATION || window.id != root.windowId ||
                        window.id < 0) return@runOnMainSync
                    result = TaskWindowSettler.WindowKey(ctx.packageName, window.id,
                        launched.resources.configuration.orientation)
                }
                return result
            }
            await("Owned active base window unavailable") { currentWindow() != null }
            val base = checkNotNull(currentWindow())

            auto.setOnAccessibilityEventListener { event ->
                // Filter package before capturing anything beyond the event kind.
                if (event.packageName?.toString() != ctx.packageName || event.windowId < 0)
                    return@setOnAccessibilityEventListener
                val kind = when (event.eventType) {
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> TaskWindowSettler.EventKind.WINDOW_STATE
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> TaskWindowSettler.EventKind.WINDOW_CONTENT
                    else -> return@setOnAccessibilityEventListener
                }
                val metadata = OwnedEvent(TaskWindowSettler.WindowKey(ctx.packageName, event.windowId,
                    ctx.resources.configuration.orientation), kind, event.eventTime, SystemClock.uptimeMillis())
                if (metadata.originalUptimeMs < 0 || metadata.originalUptimeMs > metadata.receiptUptimeMs) {
                    badTimestamp.incrementAndGet()
                    return@setOnAccessibilityEventListener
                }
                if (kind == TaskWindowSettler.EventKind.WINDOW_CONTENT) contentReceiptCount.incrementAndGet()
                synchronized(adapterLock) {
                    val lease = router.activeStep()
                    if (lease == null) {
                        if (kind == TaskWindowSettler.EventKind.WINDOW_CONTENT) lastWithoutLease.set(metadata)
                        return@setOnAccessibilityEventListener
                    }
                    val target = expected.get()
                    if (router.offer(lease, metadata.window, metadata.kind, metadata.originalUptimeMs)) {
                        if (metadata.window != target) badAccepted.incrementAndGet()
                        acceptedCount.incrementAndGet()
                        if (kind == TaskWindowSettler.EventKind.WINDOW_CONTENT) lastAccepted.set(metadata)
                    } else if (target != null && metadata.window != target) {
                        if (kind == TaskWindowSettler.EventKind.WINDOW_CONTENT) lastOffTarget.set(metadata)
                        if (kind == TaskWindowSettler.EventKind.WINDOW_STATE) rejectedWindowState.set(metadata)
                    }
                }
            }

            // Use a real framework-dispatched event from an owned synthetic view.
            fun emit(view: TextView, label: String): Long {
                SystemClock.sleep(30) // disambiguate same-ms arm and event generation
                val at = SystemClock.uptimeMillis()
                inst.runOnMainSync {
                    view.text = label
                    view.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                }
                return at
            }

            val owner = checkNotNull(router.beginTask())
            expected.set(base)
            val first = checkNotNull(router.arm(owner, base, quietMs = 250, maxWaitMs = 1500))
            val priorWall = SilentExecAccessibilityService.lastAccessibilityEventAtMs.get()
            val firstEmitted = emit(baseView, "Owned update one")
            await("No actual owned content event accepted", 1200) {
                lastAccepted.get()?.let {
                    it.window == base && it.kind == TaskWindowSettler.EventKind.WINDOW_CONTENT &&
                        it.originalUptimeMs >= firstEmitted
                } == true
            }
            val captured = checkNotNull(lastAccepted.get())
            check(captured.originalUptimeMs <= captured.receiptUptimeMs)
            check(router.await(first) == TaskWindowSettler.Result.SETTLED)
            check(currentWindow() == base)
            await("App service's existing event timestamp did not advance") {
                SilentExecAccessibilityService.lastAccessibilityEventAtMs.get() > priorWall
            }
            mark("real_owned_content_event_original_uptime_settled")

            // Replay only the captured real metadata (not an Android event object)
            // after a fresh lease. This proves stale timestamp and lease rejection,
            // not that Android deliberately delayed the original event.
            val second = checkNotNull(router.arm(owner, base, quietMs = 1000, maxWaitMs = 1500))
            check(!router.offer(first, captured.window, captured.kind, captured.originalUptimeMs))
            check(!router.offer(second, captured.window, captured.kind, captured.originalUptimeMs))
            check(router.inspect(first) == TaskWindowSettler.Result.INVALIDATED)
            check(router.invalidate(second))
            mark("real_metadata_replay_stale_lease_and_timestamp_rejected")

            // Arm only after the original active window was verified. A real
            // app-owned replacement dialog then generates a different window ID.
            check(currentWindow() == base)
            val offTarget = checkNotNull(router.arm(owner, base, quietMs = 1400, maxWaitMs = 1500))
            lastOffTarget.set(null)
            rejectedWindowState.set(null)
            lateinit var dialogView: TextView
            inst.runOnMainSync {
                dialogView = TextView(launched).apply {
                    text = "Owned replacement fixture"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                dialog = Dialog(launched).apply {
                    setContentView(dialogView)
                    show()
                }
            }
            await("Owned replacement window not active", 1000) {
                currentWindow()?.let { it.windowId != base.windowId } == true
            }
            val replacement = checkNotNull(currentWindow())
            check(replacement.packageName == base.packageName && replacement.windowId != base.windowId)
            val replacementEmitted = emit(dialogView, "Owned replacement update")
            await("No real replacement content event rejected", 1000) {
                lastOffTarget.get()?.let {
                    it.window == replacement && it.kind == TaskWindowSettler.EventKind.WINDOW_CONTENT &&
                        it.originalUptimeMs >= replacementEmitted
                } == true
            }
            // Demonstrate rejection wasn't merely due to timing out. A genuine
            // new active identity must invalidate the obsolete step.
            check(router.inspect(offTarget) == TaskWindowSettler.Result.PENDING)
            check(router.invalidate(offTarget))
            check(router.inspect(offTarget) == TaskWindowSettler.Result.INVALIDATED)
            val realState = rejectedWindowState.get()
            check(realState != null && realState.window == replacement)
            check(badAccepted.get() == 0L)
            mark("real_owned_window_state_and_off_target_content_rejected")
            inst.runOnMainSync { dialog?.dismiss(); dialog = null }
            await("Original owned window did not return") { currentWindow() == base }

            // Stop invalidates the task and wakes the blocked worker. A real
            // later framework event must not enter a task that no longer exists.
            expected.set(base)
            val stopStep = checkNotNull(router.arm(owner, base, quietMs = 1400, maxWaitMs = 1500))
            val outcome = AtomicReference<TaskWindowSettler.Result>()
            val thread = Thread { outcome.set(router.await(stopStep)) }
            worker = thread
            waiterRef.set(thread)
            thread.start()
            check(waiterEntered.await(1, TimeUnit.SECONDS))
            val acceptedBeforeStop = synchronized(adapterLock) {
                check(router.endTask(owner))
                acceptedCount.get()
            }
            thread.join(1000)
            check(!thread.isAlive && outcome.get() == TaskWindowSettler.Result.INVALIDATED)
            worker = null
            lastWithoutLease.set(null)
            val emittedAfterStop = emit(baseView, "Owned update after stop")
            await("No real owned content event observed after stop") {
                lastWithoutLease.get()?.let {
                    it.window == base && it.kind == TaskWindowSettler.EventKind.WINDOW_CONTENT &&
                        it.originalUptimeMs >= emittedAfterStop
                } == true
            }
            check(router.activeStep() == null && acceptedCount.get() == acceptedBeforeStop)
            check(router.inspect(stopStep) == TaskWindowSettler.Result.INVALIDATED)
            check(badAccepted.get() == 0L && badTimestamp.get() == 0L)
            check(contentReceiptCount.get() >= 3L)
            check(connectivity.activeNetwork == null)
            mark("stop_wakes_worker_real_post_stop_event_not_routed")
        } finally {
            auto.setOnAccessibilityEventListener(null)
            worker?.interrupt()
            worker?.join(2000)
            inst.runOnMainSync { dialog?.dismiss(); activity?.finish() }
            if (changed) {
                if (oldServices in listOf("", "null")) shell("settings delete secure enabled_accessibility_services")
                else shell("settings put secure enabled_accessibility_services $oldServices")
                if (oldEnabled in listOf("", "null")) shell("settings delete secure accessibility_enabled")
                else shell("settings put secure accessibility_enabled $oldEnabled")
            }
        }
    }
}
