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
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.silentexec.android.R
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
            check((checkNotNull(svc.serviceInfo).flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0) {
                "Bound service does not report resource IDs"
            }
            mark("actual_app_service_bound_offline")

            // Match the already-passing app-owned indexed fixture: bind the
            // accessibility service first, then install a focusable, identified
            // synthetic child in an application-owned layout.
            lateinit var baseView: TextView
            inst.runOnMainSync {
                baseView = Button(launched).apply {
                    id = R.id.qa_semantic_search
                    text = "Owned synthetic fixture"
                    contentDescription = "Owned synthetic fixture"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    isFocusable = true
                    isFocusableInTouchMode = true
                    setOnClickListener { /* no action; this is only an owned visibility marker */ }
                }
                val layout = LinearLayout(launched).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(baseView)
                }
                launched.setContentView(layout)
                baseView.requestFocus()
            }
            inst.waitForIdleSync()
            inst.runOnMainSync {
                // Notify the framework about the owned view replacement; do
                // not route this setup event through a task (none is armed).
                baseView.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            }
            val lastWindowDiagnostic = AtomicReference("not_observed")

            // Independently verify the active application window; no raw UI
            // content and no fallback to a previously active window.
            val syntheticId = ctx.resources.getResourceName(R.id.qa_semantic_search)
            fun currentWindow(requireBase: Boolean = false): TaskWindowSettler.WindowKey? {
                var result: TaskWindowSettler.WindowKey? = null
                inst.runOnMainSync {
                    val orientation = launched.resources.configuration.orientation
                    val focus = launched.hasWindowFocus()
                    val attached = baseView.isAttachedToWindow
                    val root = svc.rootInActiveWindow
                    if (root == null) {
                        lastWindowDiagnostic.set("root_null focus=$focus attached=$attached")
                        return@runOnMainSync
                    }
                    val owned = root.packageName?.toString() == ctx.packageName
                    val window = root.window
                    if (window == null) {
                        lastWindowDiagnostic.set("window_null owned=$owned focus=$focus attached=$attached root_id_valid=${root.windowId >= 0}")
                        return@runOnMainSync
                    }
                    val matchingId = window.id == root.windowId
                    lastWindowDiagnostic.set("root_present owned=$owned active=${window.isActive} application=${window.type == AccessibilityWindowInfo.TYPE_APPLICATION} id_match=$matchingId id_valid=${window.id >= 0} focus=$focus attached=$attached")
                    if (!owned || !window.isActive || window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                        !matchingId || window.id < 0) return@runOnMainSync
                    if (requireBase) {
                        // Identical direct resource-name predicate and traversal
                        // bounds to the passing DeterministicOwnedSearchTest.
                        // No text, description, class, bounds, or node contents
                        // are inspected; only redacted counts are diagnostic.
                        var visited = 0
                        var complete = true
                        var exactIds = 0
                        var visibleExact = 0
                        var suffixOnly = 0
                        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                            if (node == null || !complete) return
                            if (depth > 40 || ++visited > 2000) { complete = false; return }
                            val name = node.viewIdResourceName
                            if (name == syntheticId) {
                                exactIds++
                                if (node.isVisibleToUser && node.packageName?.toString() == ctx.packageName &&
                                    node.windowId == window.id) visibleExact++
                            } else if (name?.substringAfterLast('/') == "qa_semantic_search") {
                                suffixOnly++ // diagnostic only; never accept a suffix match
                            }
                            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
                        }
                        walk(root, 0)
                        val current = svc.rootInActiveWindow
                        val sameRoot = current != null && current.windowId == window.id &&
                            current.packageName?.toString() == ctx.packageName &&
                            launched.resources.configuration.orientation == orientation &&
                            current.window?.let { it.id == window.id && it.isActive &&
                                it.type == AccessibilityWindowInfo.TYPE_APPLICATION } == true
                        val visible = focus && attached && complete && exactIds == 1 && visibleExact == 1 && sameRoot
                        lastWindowDiagnostic.set("${lastWindowDiagnostic.get()} synthetic_visible=$visible visited=$visited traversal_complete=$complete exact_id_count=$exactIds visible_owned_exact_count=$visibleExact suffix_only_count=$suffixOnly same_root=$sameRoot")
                        if (!visible) return@runOnMainSync
                    }
                    result = TaskWindowSettler.WindowKey(ctx.packageName, window.id, orientation)
                }
                return result
            }
            // Require actual service-visible synthetic resource identity and
            // active owned window in the same main-thread observation.
            try {
                await("Owned active base window unavailable") { currentWindow(requireBase = true) != null }
            } catch (failure: IllegalStateException) {
                // No package names, UI content, node details or window IDs in logs.
                Log.w("TaskWindowEventDiag", "base_identity_unavailable ${lastWindowDiagnostic.get()}")
                throw failure
            }
            val base = checkNotNull(currentWindow(requireBase = true))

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
            check(currentWindow(requireBase = true) == base)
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
            check(currentWindow(requireBase = true) == base)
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
            await("Original owned window did not return") { currentWindow(requireBase = true) == base }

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
