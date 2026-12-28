package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.silentexec.android.R
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.DiagnosticEvent
import com.silentexec.android.ui.MainActivity
import org.junit.Test

/**
 * Opt-in disposable offline emulator: actual observers against an owned synthetic
 * Android view, not an Agent task or third-party app. No dispatch or model calls.
 */
class ObserverDiagnosticActualTest {
    @Test fun actualObserversReportOnlyEstablishedRedactedOutcomes() {
        org.junit.Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("observerDiagnosticActualFixture") == "true"
        )
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val ownService = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val category = "AGENT_OBSERVATION"
        val safeLabel = "fixture alpha 73"
        val privateMarker = "synthetic only 874"
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("observer_diagnostic_actual", value)
        })
        fun shell(command: String): String = auto.executeShellCommand(command).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input ->
                input.readBytes().toString(Charsets.UTF_8).trim()
            }
        }
        fun assertOfflineNoMic() {
            check(network.activeNetwork == null)
            check(ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        fun enabledComponents(): Set<ComponentName> =
            manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .mapNotNull { info -> info.resolveInfo?.serviceInfo }
                .map { ComponentName(it.packageName, it.name) }.toSet()
        fun await(label: String, timeoutMs: Long = 12_000, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (SystemClock.uptimeMillis() < deadline) {
                assertOfflineNoMic()
                if (predicate()) return
                SystemClock.sleep(100L)
            }
            error(label)
        }
        fun observerEvents(): List<DiagnosticEvent> = CrashDiagnosticStore.getEvents().filter { it.category == category }
        fun expectOne(expected: String, call: () -> ScreenObservation): ScreenObservation {
            val before = observerEvents()
            val result = call()
            val after = observerEvents()
            // No log clearing or arbitrary matching; the single appended event
            // must contain exactly the two fixed enum fields.
            check(after.size == before.size + 1 && after.dropLast(1) == before)
            check(after.last().message == expected)
            assertOfflineNoMic()
            return result
        }
        fun verifyDenied(result: ScreenObservation) {
            check(result.packageName.isEmpty() && result.elements.isEmpty() && result.planningWindow == null)
            check(result.indexedTargets.isNullOrEmpty() && result.clickableTargets.isNullOrEmpty() &&
                result.editableTargets.isNullOrEmpty() && result.exactSearchFieldText == null)
        }
        fun verifyIdentity(result: ScreenObservation) {
            check(result.packageName == ctx.packageName && result.elements.isEmpty() && result.planningWindow == null)
            check(result.indexedTargets.isNullOrEmpty() && result.clickableTargets.isNullOrEmpty() &&
                result.editableTargets.isNullOrEmpty() && result.exactSearchFieldText == null)
        }

        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldEnabled = shell("settings get secure accessibility_enabled")
        check(oldServices in listOf("", "null"))
        check(oldEnabled in listOf("", "null", "0", "1"))
        check(enabledComponents().isEmpty() && SilentExecAccessibilityService.get() == null)
        assertOfflineNoMic()
        val disconnected = expectOne("observer=GENERIC result=SERVICE_DISCONNECTED") {
            AgentOrchestrator.defaultObserver().observe()
        }
        verifyDenied(disconnected)
        mark("GENERIC_DISCONNECTED")

        var activity: MainActivity? = null
        var changed = false
        try {
            AppSettings(ctx).onboardingReadinessShown = true
            val host = inst.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            )) as MainActivity
            activity = host
            inst.runOnMainSync {
                host.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                val layout = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    isFocusableInTouchMode = true
                }
                layout.addView(TextView(host).apply {
                    id = R.id.qa_semantic_search
                    text = safeLabel
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                })
                host.setContentView(layout)
                layout.requestFocus()
            }
            changed = true
            shell("settings put secure enabled_accessibility_services ${ownService.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            check(shell("settings get secure enabled_accessibility_services") == ownService.flattenToString())
            check(shell("settings get secure accessibility_enabled") == "1")
            await("Own isolated service did not bind", 30_000) {
                enabledComponents() == setOf(ownService) && SilentExecAccessibilityService.get() != null
            }
            val svc = checkNotNull(SilentExecAccessibilityService.get())
            mark("OWN_SERVICE_BOUND")

            // Independent fixture evidence only: actual resumed own Activity,
            // exact active application window and a visible known node. No
            // product observer calls while waiting for this precondition.
            fun ownWindow(expectedPassword: Boolean): Int? {
                var result: Int? = null
                inst.runOnMainSync {
                    val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    if (resumed.size != 1 || resumed.singleOrNull() !== host ||
                        host.isDestroyed || !host.hasWindowFocus() || SilentExecAccessibilityService.get() !== svc)
                        return@runOnMainSync
                    val root = svc.rootInActiveWindow ?: return@runOnMainSync
                    val window = root.window ?: return@runOnMainSync
                    if (root.packageName?.toString() != ctx.packageName ||
                        root.windowId != window.id || window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                        !window.isActive || root.childCount == 0) return@runOnMainSync
                    val expectedId = ctx.resources.getResourceName(
                        if (expectedPassword) R.id.qa_semantic_input else R.id.qa_semantic_search
                    )
                    val queue = ArrayDeque<AccessibilityNodeInfo>()
                    queue.add(root)
                    var matches = 0
                    var visiblePasswords = 0
                    var visited = 0
                    while (queue.isNotEmpty()) {
                        if (++visited > 128) return@runOnMainSync
                        val node = queue.removeFirst()
                        if (!node.isVisibleToUser) continue
                        if (node.packageName?.toString() != ctx.packageName || node.windowId != window.id)
                            return@runOnMainSync
                        if (node.isPassword) visiblePasswords++
                        if (node.viewIdResourceName == expectedId && node.isPassword == expectedPassword) {
                            if (expectedPassword || node.text?.toString() == safeLabel) matches++
                        }
                        for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
                    }
                    if (matches == 1 && visiblePasswords == (if (expectedPassword) 1 else 0)) result = window.id
                }
                return result
            }
            fun awaitStable(expectedPassword: Boolean): Int {
                var last: Int? = null
                var consecutive = 0
                await("Owned synthetic active window invariant was not established") {
                    val now = ownWindow(expectedPassword)
                    consecutive = if (now != null && now == last) consecutive + 1 else if (now != null) 1 else 0
                    last = now
                    consecutive >= 2
                }
                return checkNotNull(last)
            }
            val safeWindow = awaitStable(false)
            val launchReady = expectOne("observer=STRICT_LAUNCH result=IDENTITY_READY") {
                check(ownWindow(false) == safeWindow)
                svc.observeFastLaunchForeground()
            }
            verifyIdentity(launchReady)
            check(launchReady.signatureHash == "${ctx.packageName}|$safeWindow")
            check(ownWindow(false) == safeWindow)
            mark("STRICT_LAUNCH_IDENTITY")
            val searchReady = expectOne("observer=STRICT_SEARCH result=IDENTITY_READY") {
                check(ownWindow(false) == safeWindow)
                svc.observeDeterministicSearch()
            }
            verifyIdentity(searchReady)
            var orientation = 0
            inst.runOnMainSync { orientation = host.resources.configuration.orientation }
            check(searchReady.signatureHash == "${ctx.packageName}|$safeWindow|$orientation")
            check(ownWindow(false) == safeWindow)
            mark("STRICT_SEARCH_IDENTITY")

            lateinit var field: EditText
            inst.runOnMainSync {
                val layout = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    isFocusableInTouchMode = true
                }
                field = EditText(host).apply {
                    id = R.id.qa_semantic_input
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    transformationMethod = PasswordTransformationMethod.getInstance()
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    setText(privateMarker)
                }
                layout.addView(field)
                host.setContentView(layout)
                layout.requestFocus()
            }
            val passwordWindow = awaitStable(true)
            val launchDenied = expectOne("observer=STRICT_LAUNCH result=SENSITIVE_OR_PASSWORD") {
                check(ownWindow(true) == passwordWindow)
                svc.observeFastLaunchForeground()
            }
            verifyDenied(launchDenied)
            check(ownWindow(true) == passwordWindow)
            mark("STRICT_LAUNCH_PASSWORD_DENIED")
            val searchDenied = expectOne("observer=STRICT_SEARCH result=SENSITIVE_OR_PASSWORD") {
                check(ownWindow(true) == passwordWindow)
                svc.observeDeterministicSearch()
            }
            verifyDenied(searchDenied)
            check(ownWindow(true) == passwordWindow)
            inst.runOnMainSync { check(field.text.toString() == privateMarker) }
            mark("STRICT_SEARCH_PASSWORD_DENIED")
            val finalEvents = observerEvents().takeLast(5)
            check(finalEvents.map { it.message } == listOf(
                "observer=GENERIC result=SERVICE_DISCONNECTED",
                "observer=STRICT_LAUNCH result=IDENTITY_READY",
                "observer=STRICT_SEARCH result=IDENTITY_READY",
                "observer=STRICT_LAUNCH result=SENSITIVE_OR_PASSWORD",
                "observer=STRICT_SEARCH result=SENSITIVE_OR_PASSWORD"
            ))
            check(finalEvents.none { event ->
                listOf(ctx.packageName, privateMarker, safeLabel).any { value -> event.message.contains(value) }
            })
            assertOfflineNoMic()
            mark("ENUM_EVENTS_REDACTED_NO_DISPATCH")
        } finally {
            // Restore only the isolated emulator's exact reviewed service settings.
            try {
                if (changed) {
                    if (oldServices in listOf("", "null")) shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services $oldServices")
                    if (oldEnabled in listOf("", "null")) shell("settings delete secure accessibility_enabled")
                    else shell("settings put secure accessibility_enabled $oldEnabled")
                    check(shell("settings get secure enabled_accessibility_services") in listOf("", "null"))
                    val restoredEnabled = shell("settings get secure accessibility_enabled")
                    check(if (oldEnabled in listOf("", "null")) restoredEnabled in listOf("", "null")
                        else restoredEnabled == oldEnabled)
                    await("Own service did not restore", 15_000) {
                        enabledComponents().isEmpty() && SilentExecAccessibilityService.get() == null
                    }
                }
            } finally {
                inst.runOnMainSync { activity?.finish() }
            }
        }
        assertOfflineNoMic()
        mark("SERVICE_RESTORED_OFFLINE")
    }
}
