package com.silentexec.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.content.ComponentName
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.SilentExecAccessibilityService
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Test

/** Actual strict local collector only. No Agent run, dispatch, model or external app. */
class StrictGenericActualFixtureTest {
    @Test fun actualActiveFixtureAndSensitiveResourceDenied() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("strictGenericFixture") == "true")
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        check(host == "com.silentexec.android.debug" && fixture == host + ".test")
        check(Application.getProcessName() == host)
        val serviceComponent = ComponentName(host, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val fixtureComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericSyntheticActivity")
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val manager = checkNotNull(ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java))
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val originalFlags = ui.serviceInfo.flags
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("strict_generic_fixture", value) })
        fun await(label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 15_000
            while (SystemClock.uptimeMillis() < end) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun offline() {
            check(network.activeNetwork == null)
            check(shell("settings get global airplane_mode_on") == "1")
            check(shell("settings get global mobile_data") == "0")
            check(Regex("(?im)^\\s*Wi-?Fi is disabled\\s*$").containsMatchIn(shell("cmd wifi status")))
            val defaults = shell("dumpsys connectivity").lineSequence()
                .map(String::trim).filter { it.startsWith("Active default network:") }.toList()
            check(defaults.size == 1 && defaults.single() in listOf("Active default network: none", "Active default network: null"))
        }
        fun boundComponents(): List<ComponentName?> = manager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).map {
                it.resolveInfo?.serviceInfo?.let { info -> ComponentName(info.packageName, info.name) }
            }
        fun noOrdinaryService(): Boolean =
            shell("settings get secure enabled_accessibility_services") in listOf("", "null") &&
                SilentExecAccessibilityService.get() == null && boundComponents().isEmpty()
        fun exactServiceBound(service: SilentExecAccessibilityService): Boolean =
            SilentExecAccessibilityService.get() === service && boundComponents() == listOf(serviceComponent) &&
                shell("settings get secure accessibility_enabled") == "1" &&
                ComponentName.unflattenFromString(shell("settings get secure enabled_accessibility_services")) == serviceComponent
        fun fixtureId(key: String): String = inst.context.resources.getResourceName(
            inst.context.resources.getIdentifier(key, "id", fixture).also { check(it != 0) })
        // Independent UIA fixture ownership proof used by the earlier passing
        // actual launcher fixture. This does not replace the product's strict
        // active-root identity, focus or other safety checks.
        fun activeRoot(expected: String): AccessibilityNodeInfo? {
            val root = ui.rootInActiveWindow ?: return null
            val windows = ui.windows.orEmpty()
            val active = windows.filter { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .singleOrNull() ?: return null
            if (root.windowId != active.id || root.packageName?.toString() != expected) return null
            val windowRoot = active.root ?: return null
            if (windowRoot.packageName?.toString() != expected || windowRoot.windowId != active.id) return null
            return root
        }
        fun sameActiveIdentity(expected: String, previous: AccessibilityNodeInfo): Boolean =
            activeRoot(expected)?.let { it.windowId == previous.windowId &&
                previous.packageName?.toString() == expected } == true
        fun fixtureNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            val found = mutableListOf<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                check(found.size < 256 && node.packageName?.toString() == fixture &&
                    node.windowId == root.windowId && !node.isPassword)
                found.add(node)
                for (i in 0 until node.childCount) queue.add(checkNotNull(node.getChild(i)))
            }
            return found
        }
        fun exactNode(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
            fixtureNodes(root).filter { it.isVisibleToUser && it.viewIdResourceName == fixtureId(id) }.singleOrNull()
        fun visibleMarkerZero(root: AccessibilityNodeInfo): Boolean =
            exactNode(root, "strict_generic_marker")?.text?.toString() == "Fixture actions=0"
        fun currentFixture(): AccessibilityNodeInfo = checkNotNull(activeRoot(fixture))
        data class FixtureBoundsSample(
            val windowId: Int, val marker: Rect, val button: Rect, val topSystemOverlap: Boolean
        )
        fun overlapsTopSystemWindow(windows: List<AccessibilityWindowInfo>, marker: Rect): Boolean =
            windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_SYSTEM }.map {
                Rect().also(it::getBoundsInScreen)
            }.any { !it.isEmpty && it.top <= 0 && Rect.intersects(it, marker) }

        // Each provider independently shows the same active fixture window, a
        // visible zero marker and exact button with positive physical bounds.
        // Tree cardinalities are intentionally not required to match.
        fun boundsSample(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?,
                         buttonId: String, expectedLabel: String?): FixtureBoundsSample? = runCatching {
            val all = windows.orEmpty()
            if (all.size > 64 || root == null || root.packageName?.toString() != fixture) return@runCatching null
            val active = all.singleOrNull { it.isActive } ?: return@runCatching null
            if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION || active.id != root.windowId) return@runCatching null
            val otherRoot = active.root ?: return@runCatching null
            if (otherRoot != root || otherRoot.packageName?.toString() != fixture || otherRoot.windowId != root.windowId)
                return@runCatching null
            val marker = exactNode(root, "strict_generic_marker") ?: return@runCatching null
            val button = exactNode(root, buttonId) ?: return@runCatching null
            if (marker.text?.toString() != "Fixture actions=0" || !button.isClickable || !button.isEnabled)
                return@runCatching null
            if (expectedLabel != null && button.text?.toString() != expectedLabel) return@runCatching null
            if (expectedLabel == null && (!button.text.isNullOrBlank() || !button.contentDescription.isNullOrBlank()))
                return@runCatching null
            val markerBounds = Rect().also(marker::getBoundsInScreen)
            val buttonBounds = Rect().also(button::getBoundsInScreen)
            if (markerBounds.isEmpty || buttonBounds.isEmpty || markerBounds.bottom > buttonBounds.top)
                return@runCatching null
            val overlap = overlapsTopSystemWindow(all, markerBounds)
            if (overlap || overlapsTopSystemWindow(all, buttonBounds)) return@runCatching null
            FixtureBoundsSample(root.windowId, markerBounds, buttonBounds, overlap)
        }.getOrNull()

        fun awaitQuietBounds(service: SilentExecAccessibilityService, buttonId: String, expectedLabel: String?, stage: String) {
            var previousUi: FixtureBoundsSample? = null
            var previousService: FixtureBoundsSample? = null
            var previousAt = 0L
            await("Stable actual synthetic fixture bounds unavailable") {
                val u = boundsSample(ui.windows, ui.rootInActiveWindow, buttonId, expectedLabel)
                val s = boundsSample(service.windows, service.rootInActiveWindow, buttonId, expectedLabel)
                val now = SystemClock.uptimeMillis()
                if (u == null || s == null || u.windowId != s.windowId) {
                    previousUi = null
                    previousService = null
                    previousAt = 0L
                    false
                } else if (u == previousUi && s == previousService && now - previousAt >= 250L) {
                    inst.sendStatus(2, Bundle().apply {
                        putString("strict_generic_bounds_sample",
                            "stage=$stage twoConsecutive=true sameWindow=true UIA[marker=${u.marker} button=${u.button} topSystemOverlap=${u.topSystemOverlap}] Service[marker=${s.marker} button=${s.button} topSystemOverlap=${s.topSystemOverlap}]")
                    })
                    true
                } else {
                    if (u != previousUi || s != previousService) {
                        previousUi = u
                        previousService = s
                        previousAt = now
                    }
                    false
                }
            }
        }
        data class CredentialBoundsSample(val base: FixtureBoundsSample, val label: Rect, val input: Rect)
        fun credentialBoundsSample(windows: List<AccessibilityWindowInfo>?,
                                   root: AccessibilityNodeInfo?): CredentialBoundsSample? = runCatching {
            val base = boundsSample(windows, root, "strict_generic_empty", "Show empty sample")
                ?: return@runCatching null
            val provedRoot = root ?: return@runCatching null
            val label = exactNode(provedRoot, "strict_generic_label") ?: return@runCatching null
            val input = exactNode(provedRoot, "strict_generic_input") ?: return@runCatching null
            if (label == input || label.text?.toString() != "Password" ||
                label.className?.toString() != "android.widget.TextView" || label.isEditable ||
                !label.contentDescription.isNullOrBlank() || label.isPassword ||
                input.className?.toString() != "android.widget.EditText" || !input.isEditable ||
                !input.isEnabled || input.isPassword ||
                (input.inputType and (android.text.InputType.TYPE_MASK_CLASS or android.text.InputType.TYPE_MASK_VARIATION))
                    != android.text.InputType.TYPE_CLASS_TEXT || !input.text.isNullOrBlank() ||
                !input.contentDescription.isNullOrBlank() || input.isFocused ||
                (android.os.Build.VERSION.SDK_INT >= 26 && !input.hintText.isNullOrBlank()) ||
                exactNode(provedRoot, "checkout") != null) return@runCatching null
            val labelBounds = Rect().also(label::getBoundsInScreen)
            val inputBounds = Rect().also(input::getBoundsInScreen)
            if (labelBounds.isEmpty || inputBounds.isEmpty ||
                base.marker.bottom > labelBounds.top || labelBounds.bottom > inputBounds.top ||
                inputBounds.bottom > base.button.top ||
                overlapsTopSystemWindow(windows.orEmpty(), labelBounds) ||
                overlapsTopSystemWindow(windows.orEmpty(), inputBounds)) return@runCatching null
            CredentialBoundsSample(base, labelBounds, inputBounds)
        }.getOrNull()

        fun awaitQuietCredential(service: SilentExecAccessibilityService) {
            var previousUi: CredentialBoundsSample? = null
            var previousService: CredentialBoundsSample? = null
            var previousAt = 0L
            await("Stable separate visible label and ordinary unflagged editable fixture unavailable") {
                val u = credentialBoundsSample(ui.windows, ui.rootInActiveWindow)
                val s = credentialBoundsSample(service.windows, service.rootInActiveWindow)
                val now = SystemClock.uptimeMillis()
                if (u == null || s == null || u.base.windowId != s.base.windowId) {
                    previousUi = null
                    previousService = null
                    previousAt = 0L
                    false
                } else if (u == previousUi && s == previousService && now - previousAt >= 250L) {
                    inst.sendStatus(2, Bundle().apply {
                        putString("strict_generic_credential_sample",
                            "twoConsecutive=true sameWindow=true separateLabel=true ordinaryEditable=true unflagged=true noCheckout=true zeroActions=true")
                    })
                    true
                } else {
                    if (u != previousUi || s != previousService) {
                        previousUi = u
                        previousService = s
                        previousAt = now
                    }
                    false
                }
            }
        }

        data class EmptyFixtureSample(val windowId: Int, val nodeCount: Int, val visibleCount: Int)

        fun emptyFixtureSample(windows: List<AccessibilityWindowInfo>?,
                               root: AccessibilityNodeInfo?): EmptyFixtureSample? = runCatching {
            val all = windows.orEmpty()
            if (root == null || all.size > 64 || root.packageName?.toString() != fixture ||
                !root.isVisibleToUser) return@runCatching null
            val active = all.singleOrNull { it.isActive } ?: return@runCatching null
            if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION || active.id != root.windowId)
                return@runCatching null
            val windowRoot = active.root ?: return@runCatching null
            if (windowRoot != root || windowRoot.packageName?.toString() != fixture ||
                windowRoot.windowId != root.windowId) return@runCatching null

            // A null child during the Activity's setContentView transition
            // invalidates this entire sample, never a partial "empty" success.
            // Retry only the independent fixture-readiness probe, not the
            // production strict observer or any action.
            val nodes = fixtureNodes(root)
            val visible = nodes.filter { it.isVisibleToUser }
            if (visible.isEmpty() || visible.any {
                    !it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank() ||
                        it.isClickable || it.isEditable || it.isCheckable || it.isScrollable
                }) return@runCatching null
            EmptyFixtureSample(root.windowId, nodes.size, visible.size)
        }.getOrNull()

        fun awaitQuietEmptyFixture(service: SilentExecAccessibilityService) {
            var previousUi: EmptyFixtureSample? = null
            var previousService: EmptyFixtureSample? = null
            var previousAt = 0L
            await("Stable complete actual empty synthetic screen not observed") {
                val u = emptyFixtureSample(ui.windows, ui.rootInActiveWindow)
                val s = emptyFixtureSample(service.windows, service.rootInActiveWindow)
                val now = SystemClock.uptimeMillis()
                if (u == null || s == null || u.windowId != s.windowId) {
                    previousUi = null
                    previousService = null
                    previousAt = 0L
                    false
                } else if (u == previousUi && s == previousService && now - previousAt >= 250L) {
                    inst.sendStatus(2, Bundle().apply {
                        putString("strict_generic_empty_sample",
                            "twoConsecutive=true sameWindow=true completeTrees=true visibleContentOrAction=false")
                    })
                    true
                } else {
                    if (u != previousUi || s != previousService) {
                        previousUi = u
                        previousService = s
                        previousAt = now
                    }
                    false
                }
            }
        }

        fun safeSetupTap(id: String) {
            val root = currentFixture()
            val node = checkNotNull(exactNode(root, id))
            val bounds = Rect().also(node::getBoundsInScreen)
            check(node.isClickable && node.isEnabled && !bounds.isEmpty && sameActiveIdentity(fixture, root))
            // Only these fixed synthetic state switches are ever touched.
            check(id == "strict_generic_negative" || id == "strict_generic_next" || id == "strict_generic_empty")
            check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun freshStore() = check(TaskStateStore.load(ctx) == null &&
            TaskStateStore.cleanupRetry(ctx) == null &&
            TaskStateStore.freshLocalLaunchAdmission(ctx) == com.silentexec.android.core.FreshLocalLaunchAdmission.EMPTY)

        // Failure evidence only. No raw window names, strings, paths, host
        // tree or inactive roots; known fixture labels are compared to fixed
        // constants only after positive package/window ownership proof.
        fun topologyFacts(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?): String {
            return runCatching {
                val all = windows.orEmpty()
                if (all.size > 64) return@runCatching "boundedWindows=false"
                val active = all.filter { it.isActive }
                val activeApps = active.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                val appWindow = activeApps.singleOrNull()
                val appRoot = appWindow?.root
                val ownWindow = root?.window
                val rootFixture = root?.packageName?.toString() == fixture
                val appRootFixture = appRoot?.packageName?.toString() == fixture
                val rootIdMatches = root != null && appWindow != null && root.windowId == appWindow.id
                val appRootIdMatches = appRoot != null && appWindow != null && appRoot.windowId == appWindow.id
                var facts = "windows=" + all.size + " active=" + active.size + " activeApps=" + activeApps.size +
                    " rootPresent=" + (root != null) + " rootFixture=" + rootFixture +
                    " rootVisible=" + (root?.isVisibleToUser == true) +
                    " rootIdMatches=" + rootIdMatches + " windowRootPresent=" + (appRoot != null) +
                    " windowRootFixture=" + appRootFixture + " windowRootIdMatches=" + appRootIdMatches +
                    " rootEqualsWindowRoot=" + (root != null && root == appRoot) +
                    " activeFocused=" + (appWindow?.isFocused == true) +
                    " ownWindowPresent=" + (ownWindow != null) +
                    " ownWindowApp=" + (ownWindow?.type == AccessibilityWindowInfo.TYPE_APPLICATION) +
                    " ownWindowActive=" + (ownWindow?.isActive == true) +
                    " ownWindowIdMatches=" + (ownWindow != null && root != null && ownWindow.id == root.windowId)
                if (root != null && rootFixture && appRootFixture && rootIdMatches && appRootIdMatches) {
                    val nodes = runCatching { fixtureNodes(root) }.getOrNull()
                    facts += " boundedFixtureTree=" + (nodes != null)
                    if (nodes != null) {
                        val markers = nodes.filter { it.viewIdResourceName == fixtureId("strict_generic_marker") }
                        val catalogs = nodes.filter { it.viewIdResourceName == fixtureId("strict_generic_catalog") }
                        val marker = markers.singleOrNull()
                        val catalog = catalogs.singleOrNull()
                        val bounds = catalog?.let { Rect().also(it::getBoundsInScreen) }
                        val markerBounds = marker?.let { Rect().also(it::getBoundsInScreen) }
                        facts += " fixtureNodes=" + nodes.size +
                            " markerCount=" + markers.size + " markerVisible=" + (marker?.isVisibleToUser == true) +
                            " markerZero=" + (marker?.text?.toString() == "Fixture actions=0") +
                            " markerBounds=" + (markerBounds?.toShortString() ?: "none") +
                            " markerTopSystemOverlap=" + (markerBounds != null && overlapsTopSystemWindow(all, markerBounds)) +
                            " catalogCount=" + catalogs.size + " catalogVisible=" + (catalog?.isVisibleToUser == true) +
                            " catalogEnabled=" + (catalog?.isEnabled == true) +
                            " catalogClickable=" + (catalog?.isClickable == true) +
                            " catalogExact=" + (catalog?.text?.toString() == "Catalog") +
                            " catalogUppercase=" + (catalog?.text?.toString() == "CATALOG") +
                            " catalogBoundsPositive=" + (bounds != null && !bounds.isEmpty)
                    }
                }
                facts
            }.getOrDefault("topologyReadFailed=true")
        }
        var stage = "initial"
        var strictOutcome = "not_called"
        fun rememberOutcome(result: StrictGenericPlanningResult) {
            strictOutcome = when (result) {
                is StrictGenericPlanningResult.Ready -> "ready"
                is StrictGenericPlanningResult.Unavailable -> "unavailable_" + result.reason.name + "_stage_" + (result.stage?.name ?: "none")
            }
        }

        val originalServices = shell("settings get secure enabled_accessibility_services")
        val originalEnabled = shell("settings get secure accessibility_enabled")
        check(originalServices in listOf("", "null") && originalEnabled in listOf("", "null", "0", "1"))
        var modifiedService = false
        try {
            offline()
            check(noOrdinaryService())
            freshStore()
            val ownServiceInfo = ctx.packageManager.getServiceInfo(serviceComponent, 0)
            check(ownServiceInfo.enabled && !ownServiceInfo.exported && ownServiceInfo.processName == host &&
                ownServiceInfo.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE")
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            modifiedService = true
            shell("settings put secure enabled_accessibility_services " + serviceComponent.flattenToString())
            shell("settings put secure accessibility_enabled 1")
            await("Exact production service unavailable") {
                SilentExecAccessibilityService.get()?.let(::exactServiceBound) == true
            }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            val info = inst.context.packageManager.getActivityInfo(fixtureComponent, 0)
            check(info.enabled && info.exported && info.processName == fixture)
            check(shell("am start -W -n " + fixtureComponent.flattenToString()).lineSequence()
                .any { it.trim() == "Status: ok" })
            stage = "active_catalog"
            awaitQuietBounds(service, "strict_generic_catalog", "Catalog", stage)
            val positiveRoot = currentFixture()
            val positive = service.observeStrictGenericPlanning()
            rememberOutcome(positive)
            check(positive is StrictGenericPlanningResult.Ready)
            check(positive.planningWindow.packageName == fixture &&
                positive.planningWindow.windowId == positiveRoot.windowId &&
                positive.planningWindow.elements.any { it.label == "Catalog" && it.isClickable } &&
                positive.planningWindow.elements.any { it.label == "Fixture actions=0" })
            check(sameActiveIdentity(fixture, positiveRoot) && visibleMarkerZero(currentFixture()))
            freshStore()
            mark("active_fixture_positive_exact_catalog_zero_actions")

            stage = "resource_checkout"
            strictOutcome = "not_called"
            safeSetupTap("strict_generic_negative")
            awaitQuietBounds(service, "checkout", null, stage)
            val negativeRoot = currentFixture()
            val negative = service.observeStrictGenericPlanning()
            rememberOutcome(negative)
            check(negative == StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.UNSAFE_CONTENT))
            check(sameActiveIdentity(fixture, negativeRoot) && visibleMarkerZero(currentFixture()) &&
                exactNode(currentFixture(), "checkout") != null)
            freshStore()
            mark("real_resource_only_checkout_denied_zero_actions")

            stage = "separate_credential_label"
            strictOutcome = "not_called"
            safeSetupTap("strict_generic_next")
            awaitQuietCredential(service)
            val credentialRoot = currentFixture()
            val credential = service.observeStrictGenericPlanning()
            rememberOutcome(credential)
            check(credential == StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.UNSAFE_CONTENT))
            check(sameActiveIdentity(fixture, credentialRoot) &&
                credentialBoundsSample(ui.windows, ui.rootInActiveWindow)?.base?.windowId == credentialRoot.windowId &&
                credentialBoundsSample(service.windows, service.rootInActiveWindow)?.base?.windowId == credentialRoot.windowId)
            freshStore()
            mark("separate_visible_credential_label_unflagged_editable_denied_zero_actions")

            stage = "empty_fixture"
            strictOutcome = "not_called"
            safeSetupTap("strict_generic_empty")
            awaitQuietEmptyFixture(service)
            val emptyRoot = currentFixture()
            val empty = service.observeStrictGenericPlanning()
            rememberOutcome(empty)
            check(empty is StrictGenericPlanningResult.Unavailable)
            check(sameActiveIdentity(fixture, emptyRoot) &&
                emptyFixtureSample(ui.windows, ui.rootInActiveWindow)?.windowId == emptyRoot.windowId &&
                emptyFixtureSample(service.windows, service.rootInActiveWindow)?.windowId == emptyRoot.windowId)
            freshStore()
            mark("actual_empty_fixture_no_planning_snapshot")

            // Return only to the exact own debug app. No external app or screen.
            stage = "own_host"
            strictOutcome = "not_called"
            val launch = shell("am start -W --activity-reorder-to-front -n " +
                host + "/com.silentexec.android.ui.MainActivity")
            check(launch.lineSequence().any { it.trim() == "Status: ok" })
            await("Own debug host not active") {
                activeRoot(host) != null && MainActivity.activeInstance != null
            }
            val selfRoot = checkNotNull(activeRoot(host))
            val selfResult = service.observeStrictGenericPlanning()
            rememberOutcome(selfResult)
            check(selfResult == StrictGenericPlanningResult.Unavailable(
                StrictGenericPlanningResult.Denial.WINDOW_UNAVAILABLE))
            check(sameActiveIdentity(host, selfRoot) && exactServiceBound(service))
            inst.runOnMainSync {
                val activity = checkNotNull(MainActivity.activeInstance)
                check(!activity.isDestroyed && !activity.isFinishing)
                val vm = ViewModelProvider(activity)[SilentExecSessionViewModel::class.java]
                check(vm.hasRuntimeAdmission() && !vm.uiState.isRunning && vm.activeEngine == null &&
                    vm.activeAgentJob == null && !vm.agentModelWork.hasOutstandingWork() &&
                    !vm.llamaEngine.isLoaded() && !vm.liteRtLmRuntime.isLoaded())
            }
            check(CrashDiagnosticStore.getEvents().none {
                it.category in setOf("LLAMA_LOAD", "LLAMA_AGENT_CTX", "LLAMA_INFER", "AGENT_ADMISSION", "AGENT_OUTPUT")
            })
            freshStore()
            offline()
            mark("actual_self_host_denied_no_agent_or_model_request")
        } catch (failure: Throwable) {
            // One bounded aggregate sample on reaction to failure, not a new
            // model/collector call or a retry. No exception message or data.
            val service = SilentExecAccessibilityService.get()
            val uiFacts = runCatching { topologyFacts(ui.windows, ui.rootInActiveWindow) }
                .getOrDefault("providerUnavailable=true")
            val serviceFacts = if (service == null) "providerUnavailable=true" else
                runCatching { topologyFacts(service.windows, service.rootInActiveWindow) }
                    .getOrDefault("providerUnavailable=true")
            inst.sendStatus(2, Bundle().apply {
                putString("strict_generic_topology_failure",
                    "stage=" + stage + " strictOutcome=" + strictOutcome + " type=" + failure.javaClass.simpleName +
                        " UIA[" + uiFacts + "] Service[" + serviceFacts + "]")
            })
            throw failure
        } finally {
            try {
                if (modifiedService) {
                    if (originalServices == "null") shell("settings delete secure enabled_accessibility_services")
                    else shell("settings put secure enabled_accessibility_services ''")
                    when (originalEnabled) {
                        "0", "1" -> shell("settings put secure accessibility_enabled " + originalEnabled)
                        "" -> shell("settings put secure accessibility_enabled ''")
                        "null" -> shell("settings delete secure accessibility_enabled")
                    }
                    await("Ordinary service did not disconnect") { noOrdinaryService() }
                    check(shell("settings get secure enabled_accessibility_services") == originalServices)
                    check(shell("settings get secure accessibility_enabled") == originalEnabled)
                }
            } finally {
                ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            }
        }
    }
}
