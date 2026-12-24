package com.silentexec.android

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.silentexec.android.exec.FastIntent
import com.silentexec.android.exec.FastIntentRouter
import com.silentexec.android.exec.DisplaySettingsEvidence

import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityManager
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.ui.AgentTab
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.*
import org.junit.Test

/** Actual product Display route, on a disposable offline SDK 34 emulator only. */
class DisplaySettingsProductFixtureTest {
    @Test fun bilingualDisplayPanelRouteUsesActualProductAndFreshEvidence() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assertEquals("true", InstrumentationRegistry.getArguments().getString("displayPanelProductFixture"))
        val requestedNotificationTimeout = requireNotNull(InstrumentationRegistry.getArguments()
            .getString("displayPanelNotificationTimeout")).toLong()
        require(requestedNotificationTimeout == 100L || requestedNotificationTimeout == 0L)
        val context = inst.targetContext
        assertEquals("com.silentexec.android.debug", context.packageName)
        val automation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val automationInfo = automation.serviceInfo
        val originalAutomationFlags = automationInfo.flags
        automationInfo.flags = originalAutomationFlags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = automationInfo
        val net = context.getSystemService(ConnectivityManager::class.java)
        assertNull(net.activeNetwork)
        val settings = AppSettings(context)
        val originalSource = settings.inferenceSource
        val originalModel = settings.activeModelFile
        val originalMode = settings.executionMode
        val originalFast = settings.fastRouterEnabled
        val model = "ci-missing-fastpath-" + java.util.UUID.randomUUID() + ".gguf"
        val file = OnDeviceLlamaEngine.resolveCanonicalModelFile(context, model)
        assertFalse(file.exists())
        val serviceComponent = ComponentName(context, SilentExecAccessibilityService::class.java)
        val a11y = requireNotNull(context.getSystemService(AccessibilityManager::class.java))
        fun shell(command: String): String = automation.executeShellCommand(command).let { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        assertTrue("Expected disposable emulator service state", originalServices in listOf("", "null"))
        // UiAutomation itself can set ACCESSIBILITY_ENABLED to 1 even when
        // no persistent accessibility service is enabled. Require the empty
        // service list above, not a false global accessibility flag.
        assertTrue("Unexpected accessibility flag", originalEnabled in listOf("", "null", "0", "1"))
        var serviceModified = false
        var activity: MainActivity? = null
        lateinit var vm: SilentExecSessionViewModel
        var pollDiagnostic: () -> Unit = {}
        var finishDiagnostic: () -> Unit = {}

        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("display_panel_product", value) })
        fun await(label: String, timeout: Long = 20_000, condition: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (condition()) return
                SystemClock.sleep(100)
            }
            throw AssertionError(label)
        }
        fun foreground(): String = automation.rootInActiveWindow?.packageName?.toString().orEmpty()
        fun backToHost() {
            shell("am start -W --activity-reorder-to-front -n ${context.packageName}/com.silentexec.android.ui.MainActivity")
            await("SilentExec not foreground") { foreground() == context.packageName }
            await("Active launch observer could not verify host") {
                var packageName: String? = null
                inst.runOnMainSync {
                    packageName = SilentExecAccessibilityService.get()?.observeFastLaunchForeground()?.packageName
                }
                packageName == context.packageName
            }
        }
        try {
            settings.inferenceSource = InferenceSource.OFFLINE
            settings.activeModelFile = model
            settings.fastRouterEnabled = true
            settings.executionMode = ExecutionMode.INTERACTIVE
            val launched = inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            // am instrument restarts the target process. Enabling the service before that
            // restart races Android's service binding and can leave it disconnected.
            // Enable only now, after UiAutomation requested DONT_SUPPRESS and the app launched.
            fun isOurService(info: AccessibilityServiceInfo): Boolean {
                val service = info.resolveInfo?.serviceInfo ?: return false
                return ComponentName(service.packageName, service.name) == serviceComponent
            }
            assertTrue("Fixture service is not installed", a11y.installedAccessibilityServiceList.any(::isOurService))
            serviceModified = true
            shell("settings put secure enabled_accessibility_services ${serviceComponent.flattenToString()}")
            shell("settings put secure accessibility_enabled 1")
            assertEquals(serviceComponent.flattenToString(), shell("settings get secure enabled_accessibility_services"))
            assertEquals("1", shell("settings get secure accessibility_enabled"))
            await("AccessibilityManager did not enable fixture service") {
                a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any(::isOurService)
            }
            mark("service_enabled_after_instrumentation_start")
            await("Accessibility service not connected in target process", 30_000) {
                var connected = false
                inst.runOnMainSync { connected = SilentExecAccessibilityService.get() != null }
                connected
            }
            mark("service_bound_in_target_process")
            inst.runOnMainSync {
                vm = ViewModelProvider(launched)[SilentExecSessionViewModel::class.java]
                vm.uiState.showPermissionsHub = false
                vm.uiState.activeTab = AgentTab.AGENT
                vm.chatState.isAgentMode = true
            }
            backToHost()

            fun runGoal(goal: String, arabic: Boolean, mode: ExecutionMode, expected: AgentCompletionSource) {
                inst.runOnMainSync {
                    settings.executionMode = mode
                    vm.uiState.isArabic = arabic
                    vm.uiState.traceItems.clear()
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                    CrashDiagnosticStore.clearEvents()
                    assertTrue(launched.tryStartFloatingAgentGoal(goal))
                }
                await("Agent failed to terminate") {
                    var done = false
                    inst.runOnMainSync {
                        done = !vm.uiState.isRunning && !vm.agentModelWork.hasOutstandingWork()
                    }
                    pollDiagnostic()
                    done
                }
                inst.runOnMainSync {
                    val traces = vm.uiState.traceItems.toList()
                    val errors = traces.filterIsInstance<TraceItem.Error>()
                    val summaries = traces.filterIsInstance<TraceItem.Summary>()
                    val actions = traces.filterIsInstance<TraceItem.ActionResult>()
                    assertEquals(1, actions.size)
                    assertTrue("Agent error: ${errors.map { it.message }}", errors.isEmpty())
                    val summary = summaries.single()
                    assertEquals(expected, summary.source)
                    assertEquals(1, summary.stepsTaken)
                    assertTrue(actions.single().success)
                    assertFalse(vm.llamaEngine.isLoaded())
                    assertFalse(vm.liteRtLmRuntime.isLoaded())
                    val forbidden = setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "AGENT_STEP", "LLAMA_INFER", "AGENT_OUTPUT")
                    assertTrue(CrashDiagnosticStore.getEvents().none { it.category in forbidden })
                    assertFalse(file.exists())
                }
            }

            val english = "Open Settings and show display settings"
            val arabic = "افتح الإعدادات واعرض إعدادات الشاشة"
            assertEquals(FastIntent.DISPLAY_SETTINGS, FastIntentRouter.select(english, true, false))
            assertEquals(FastIntent.DISPLAY_SETTINGS, FastIntentRouter.select(arabic, true, false))
            assertNull(FastIntentRouter.select("$english and turn on Bluetooth", true, false))
            assertNull(FastIntentRouter.select("$arabic ثم فعّل البلوتوث", true, false))
            mark("product_router_exact_phrases_only")

            data class Target(val intent: Intent, val activityClasses: Set<String>)
            fun resolve(action: String): Target {
                val intent = Intent(action).setPackage("com.android.settings")
                val info = checkNotNull(context.packageManager.resolveActivity(intent, PackageManager.MATCH_SYSTEM_ONLY)?.activityInfo)
                assertEquals("com.android.settings", info.packageName)
                assertTrue((info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                val classes = setOfNotNull(info.name, info.targetActivity)
                    .map { if (it.startsWith(".")) info.packageName + it else it }.toSet()
                return Target(intent.setComponent(ComponentName(info.packageName, info.name))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), classes)
            }
            val general = resolve(Settings.ACTION_SETTINGS)
            val display = resolve(Settings.ACTION_DISPLAY_SETTINGS)
            assertTrue(general.activityClasses.intersect(display.activityClasses).isEmpty())

            // Test-only observer: bounded metadata, no screen text, no raw package/class
            // names, no screenshot, no changes to product evidence or admission.
            val phase = java.util.concurrent.atomic.AtomicReference("")
            val phaseStart = java.util.concurrent.atomic.AtomicLong(0L)
            val diagnosticRows = mutableListOf<String>()
            var lastSnapshot = ""
            fun appendDiagnostic(row: String) {
                synchronized(diagnosticRows) {
                    val count = diagnosticRows.count { it.startsWith(row.substringBefore(' ') + " ") }
                    if (count < 120) diagnosticRows.add(row)
                }
            }
            fun category(pkg: String, cls: String): String = when {
                pkg == "com.android.settings" && cls in display.activityClasses -> "display"
                pkg == "com.android.settings" && cls in general.activityClasses -> "general"
                pkg == "com.android.settings" && cls.startsWith("com.android.settings.") -> "settings_other_class"
                pkg == "com.android.settings" -> "settings_widget"
                pkg == context.packageName -> "host"
                else -> "other"
            }
            automation.setOnAccessibilityEventListener { e ->
                val label = phase.get()
                if (label.isNotEmpty() && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    val elapsed = e.eventTime - phaseStart.get()
                    appendDiagnostic("$label independent event=$elapsed category=" +
                        category(e.packageName?.toString().orEmpty(), e.className?.toString().orEmpty()) +
                        " window=${e.windowId}")
                }
            }
            // Test-only controlled intervention: remove the configured service delivery
            // batching, not the product proof rules. Restore the original value on all exits.
            val observedService = checkNotNull(SilentExecAccessibilityService.get())
            var originalNotificationTimeout: Long? = null
            val previousFinishDiagnostic = {
                phase.set("")
                automation.setOnAccessibilityEventListener(null)
                val rows = synchronized(diagnosticRows) { diagnosticRows.toList() }
                rows.forEach { row ->
                    inst.sendStatus(2, Bundle().apply { putString("display_panel_diagnostic", row) })
                }
            }
            finishDiagnostic = {
                try {
                    inst.runOnMainSync {
                        observedService.displayPanelDiagnosticObserver = null
                        originalNotificationTimeout?.let { original ->
                            val info = observedService.serviceInfo
                            if (info.notificationTimeout != original) {
                                info.notificationTimeout = original
                                observedService.serviceInfo = info
                            }
                        }
                    }
                    originalNotificationTimeout?.let { original ->
                        await("Original service notification timeout was not restored") {
                            a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                                .any { isOurService(it) && it.notificationTimeout == original }
                        }
                        inst.sendStatus(2, Bundle().apply { putString("display_panel_diagnostic",
                            "restored service_notification_timeout=$original") })
                    }
                } finally { previousFinishDiagnostic() }
            }
            inst.runOnMainSync {
                val config = observedService.serviceInfo
                assertEquals(100L, config.notificationTimeout)
                originalNotificationTimeout = config.notificationTimeout
                observedService.displayPanelDiagnosticObserver = observer@{ pkg, cls, id, time ->
                    val label = phase.get()
                    if (label.isEmpty()) return@observer
                    val candidates = observedService.windows.orEmpty()
                    var kind = "unknown"
                    var exactOwner = false
                    try {
                        val match = candidates.singleOrNull { it.id == id }
                        if (match != null) {
                            kind = when (match.type) {
                                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
                                AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
                                else -> "other"
                            }
                            val root = match.root
                            try {
                                exactOwner = root != null && root.windowId == id && root.packageName?.toString() == pkg
                            } finally { root?.recycle() }
                        }
                    } finally { candidates.forEach { it.recycle() } }
                    appendDiagnostic("$label delivered event=${time - phaseStart.get()} category=" +
                        category(pkg, cls) + " window=$id type=$kind ownerMatch=$exactOwner")
                }
                if (requestedNotificationTimeout != config.notificationTimeout) {
                    config.notificationTimeout = requestedNotificationTimeout
                    observedService.serviceInfo = config
                }
            }
            await("Service notification timeout change not observed") {
                a11y.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                    .any { isOurService(it) && it.notificationTimeout == requestedNotificationTimeout }
            }
            inst.sendStatus(2, Bundle().apply { putString("display_panel_diagnostic",
                "intervention service_notification_timeout=$requestedNotificationTimeout original=100") })

            // Read-only reflection is restricted to the exact test candidate's private
            // evidence fields. Taking its monitor makes the sample internally consistent.
            // This is instrumentation only, never a production introspection API.
            fun field(owner: Any, name: String): Any? =
                owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
            pollDiagnostic = {
                val label = phase.get()
                if (label.isNotEmpty()) {
                    var snapshot = ""
                    inst.runOnMainSync {
                        val service = SilentExecAccessibilityService.get()
                        if (service != null) {
                            val evidence = checkNotNull(field(service, "displaySettingsEvidence"))
                            val start = phaseStart.get()
                            val evidenceState = synchronized(evidence) {
                                val ticket = field(evidence, "active")
                                val dispatch = field(evidence, "dispatchedAt") as? Long
                                val last = field(evidence, "lastEventTime") as Long
                                val proof = field(evidence, "proof")
                                val proofTime = proof?.let { field(it, "eventTime") as Long }
                                val proofWindow = proof?.let { field(it, "windowId") as Int }
                                val proofClass = proof?.let { field(it, "activityClass") as String }
                                "ticket=${ticket != null} dispatched=${dispatch?.minus(start)} " +
                                    "last=${last.takeIf { it > 0 }?.minus(start)} " +
                                    "proof=${proof != null} proofTime=${proofTime?.minus(start)} " +
                                    "proofWindow=$proofWindow proofClassMatch=${proofClass != null && proofClass in display.activityClasses}"
                            }
                            val root = service.rootInActiveWindow
                            val window = root?.window
                            try {
                                val rootPackage = root?.packageName?.toString().orEmpty()
                                val rootCategory = when (rootPackage) {
                                    "com.android.settings" -> "settings"
                                    context.packageName -> "host"
                                    else -> "other"
                                }
                                snapshot = "$evidenceState root=$rootCategory " +
                                    "rootWindow=${root?.windowId} window=${window?.id} " +
                                    "appActive=${window != null && window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive} " +
                                    "nonEmpty=${(root?.childCount ?: 0) > 0}"
                            } finally {
                                window?.recycle()
                                root?.recycle()
                            }
                        } else snapshot = "service=absent"
                    }
                    if (snapshot != lastSnapshot) {
                        appendDiagnostic("$label sample=${SystemClock.uptimeMillis() - phaseStart.get()} $snapshot")
                        lastSnapshot = snapshot
                    }
                }
            }
            fun diagnosed(label: String, block: () -> Unit) {
                lastSnapshot = ""
                phaseStart.set(SystemClock.uptimeMillis())
                phase.set(label)
                try {
                    block()
                } finally {
                    phase.set("")
                }
            }

            // Independent UiAutomation observes actual Activity events. The product
            // accessibility service separately verifies its own request ticket.
            fun verifyActivity(target: Target, dispatch: () -> Unit) {
                val began = SystemClock.uptimeMillis()
                val event = automation.executeAndWaitForEvent(
                    { dispatch() },
                    { it.packageName?.toString() == "com.android.settings" &&
                        it.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        it.className?.toString()?.let { cls -> cls in target.activityClasses } == true &&
                        it.eventTime >= began && it.windowId >= 0 },
                    15_000
                )
                val eventWindowId = event.windowId
                event.recycle()
                await("Independent exact Activity event has no matching active window") {
                    val root = automation.rootInActiveWindow
                    val window = root?.window
                    root != null && window != null && root.packageName?.toString() == "com.android.settings" &&
                        root.windowId == eventWindowId && window.id == eventWindowId &&
                        window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive
                }
            }

            runGoal(english, false, ExecutionMode.DRY_RUN, AgentCompletionSource.LAUNCH_PREVIEW)
            assertEquals(context.packageName, foreground())
            mark("product_preview_no_launch_no_model")

            diagnosed("english") {
                verifyActivity(display) {
                    runGoal(english, false, ExecutionMode.INTERACTIVE, AgentCompletionSource.APP_VISIBLE)
                }
            }
            mark("english_product_display_exact_activity_no_model")

            // A new ticket cannot borrow the previous actual display event,
            // even when the display panel is still active.
            val service = checkNotNull(SilentExecAccessibilityService.get())
            val staleTicket = checkNotNull(service.beginDisplaySettingsLaunch(display.activityClasses))
            try {
                assertFalse(service.verifyDisplaySettingsLaunch(staleTicket))
                mark("current_panel_without_new_event_rejected")
            } finally {
                service.endDisplaySettingsLaunch(staleTicket)
            }
            backToHost()
            val wrongTicket = checkNotNull(service.beginDisplaySettingsLaunch(display.activityClasses))
            try {
                verifyActivity(general) {
                    inst.runOnMainSync {
                        assertTrue(service.markDisplaySettingsDispatch(wrongTicket))
                        launched.startActivity(general.intent)
                    }
                }
                assertTrue("Wrong-panel check must not merely expire the ticket",
                    SystemClock.uptimeMillis() - wrongTicket.armedAt <= DisplaySettingsEvidence.MAX_REQUEST_MS)
                assertFalse(service.verifyDisplaySettingsLaunch(wrongTicket))
                mark("actual_general_panel_rejected_by_product_evidence")
            } finally {
                service.endDisplaySettingsLaunch(wrongTicket)
            }
            backToHost()

            diagnosed("arabic") {
                verifyActivity(display) {
                    runGoal(arabic, true, ExecutionMode.INTERACTIVE, AgentCompletionSource.APP_VISIBLE)
                }
            }
            assertNull(net.activeNetwork)
            mark("arabic_product_display_exact_activity_no_model")
        } finally {
            try {
                try { finishDiagnostic() } finally {
                if (serviceModified) {
                    shell("settings delete secure enabled_accessibility_services")
                    if (originalEnabled in listOf("0", "1")) shell("settings put secure accessibility_enabled $originalEnabled")
                    else shell("settings delete secure accessibility_enabled")
                }
                inst.runOnMainSync { activity?.finish() }
                settings.inferenceSource = originalSource
                settings.activeModelFile = originalModel
                settings.executionMode = originalMode
                settings.fastRouterEnabled = originalFast
                }
            } finally {
                automationInfo.flags = originalAutomationFlags
                automation.serviceInfo = automationInfo
            }
        }
    }
}
