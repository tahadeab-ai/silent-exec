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
import com.silentexec.android.exec.StrictGenericActionGate
import com.silentexec.android.exec.StrictGenericAndroidDirectDriver
import com.silentexec.android.exec.StrictGenericDetailedResult
import com.silentexec.android.exec.StrictGenericDirectAttempt
import com.silentexec.android.exec.StrictGenericPlanningResult
import com.silentexec.android.nlp.CompactAgentUiRecord
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Test

/** Real direct driver on owned synthetic test APK only; fixture admission is NOT a production Stop fence. */
class StrictGenericDirectActualFixtureTest {
    @Test fun actualDirectToggleAndTypeWithStaleAndCancelledAdmission() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("strictGenericDirectFixture") == "true")
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        check(host == "com.silentexec.android.debug" && fixture == host + ".test")
        check(Application.getProcessName() == host)
        val serviceComponent = ComponentName(host, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val fixtureComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericDirectSyntheticActivity")
        val alternateComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericDirectAlternateActivity")
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val manager = checkNotNull(ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java))
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val originalFlags = ui.serviceInfo.flags
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("strict_generic_direct_fixture", value) })
        fun await(label: String, predicate: () -> Boolean) {
            val end = SystemClock.uptimeMillis() + 15_000L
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
            val defaults = shell("dumpsys connectivity").lineSequence().map(String::trim)
                .filter { it.startsWith("Active default network:") }.toList()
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
        fun activeRoot(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?, expected: String): AccessibilityNodeInfo? {
            val all = windows.orEmpty()
            if (root == null || all.size > 64 || root.packageName?.toString() != expected) return null
            val active = all.singleOrNull { it.isActive } ?: return null
            if (active.type != AccessibilityWindowInfo.TYPE_APPLICATION || root.windowId != active.id) return null
            val windowRoot = active.root ?: return null
            if (windowRoot != root || windowRoot.packageName?.toString() != expected || windowRoot.windowId != active.id) return null
            return root
        }
        fun uiFixture(): AccessibilityNodeInfo? = activeRoot(ui.windows, ui.rootInActiveWindow, fixture)
        fun serviceFixture(service: SilentExecAccessibilityService): AccessibilityNodeInfo? =
            activeRoot(service.windows, service.rootInActiveWindow, fixture)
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
        data class StateSample(
            val windowId: Int, val marker: Rect, val check: Rect, val field: Rect
        )
        val exactPayload = "fixture query"
        fun sample(root: AccessibilityNodeInfo?, toggled: Boolean, typed: Boolean): StateSample? = runCatching {
            root ?: return@runCatching null
            val marker = exactNode(root, "strict_direct_marker") ?: return@runCatching null
            val check = exactNode(root, "strict_direct_toggle") ?: return@runCatching null
            val field = exactNode(root, "strict_direct_field") ?: return@runCatching null
            val expected = "Fixture toggles=${if (toggled) 1 else 0} text=${if (typed) 1 else 0} submits=0"
            if (marker.text?.toString() != expected || !check.isEnabled || !check.isClickable || !check.isCheckable ||
                check.isChecked != toggled || !field.isEnabled || !field.isEditable) return@runCatching null
            if (typed) {
                if (field.text?.toString() != exactPayload) return@runCatching null
            } else if (!field.text.isNullOrBlank()) return@runCatching null
            val markerRect = Rect().also(marker::getBoundsInScreen)
            val checkRect = Rect().also(check::getBoundsInScreen)
            val fieldRect = Rect().also(field::getBoundsInScreen)
            if (markerRect.isEmpty || checkRect.isEmpty || fieldRect.isEmpty ||
                markerRect.bottom > checkRect.top || checkRect.bottom > fieldRect.top) return@runCatching null
            StateSample(root.windowId, markerRect, checkRect, fieldRect)
        }.getOrNull()
        // One bounded diagnostic sample at state denial. No raw screen text,
        // IDs, package names or inactive-window roots are emitted.
        fun stateFacts(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?,
                       toggled: Boolean, typed: Boolean): String = runCatching {
            val all = windows.orEmpty()
            if (all.size > 64) return@runCatching "boundedWindows=false"
            val active = all.singleOrNull { it.isActive }
            val rootFixture = root?.packageName?.toString() == fixture
            val idMatches = root != null && active != null && root.windowId == active.id
            val activeApp = active?.type == AccessibilityWindowInfo.TYPE_APPLICATION
            var facts = "windows=${all.size} activeCount=${all.count { it.isActive }} rootPresent=${root != null}" +
                " rootFixture=$rootFixture rootVisible=${root?.isVisibleToUser == true} activeApp=$activeApp idMatches=$idMatches"
            if (root == null || !rootFixture || !idMatches || !activeApp) return@runCatching facts
            val windowRoot = active?.root
            val rootEquals = windowRoot == root && windowRoot?.packageName?.toString() == fixture
            facts += " activeRootEquals=$rootEquals"
            if (!rootEquals) return@runCatching facts
            val nodes = runCatching { fixtureNodes(root) }.getOrNull()
            facts += " boundedFixtureTree=${nodes != null}"
            if (nodes == null) return@runCatching facts
            fun allFor(id: String) = nodes.filter { it.viewIdResourceName == fixtureId(id) }
            val markers = allFor("strict_direct_marker")
            val checks = allFor("strict_direct_toggle")
            val fields = allFor("strict_direct_field")
            val marker = markers.singleOrNull()
            val check = checks.singleOrNull()
            val field = fields.singleOrNull()
            val markerRect = marker?.let { Rect().also(it::getBoundsInScreen) }
            val checkRect = check?.let { Rect().also(it::getBoundsInScreen) }
            val fieldRect = field?.let { Rect().also(it::getBoundsInScreen) }
            val expected = "Fixture toggles=${if (toggled) 1 else 0} text=${if (typed) 1 else 0} submits=0"
            facts += " fixtureNodes=${nodes.size} markerCount=${markers.size} markerVisible=${marker?.isVisibleToUser == true}" +
                " markerExpected=${marker?.text?.toString() == expected}" +
                " markerBounds=${markerRect?.toShortString() ?: "none"}" +
                " toggleCount=${checks.size} toggleVisible=${check?.isVisibleToUser == true}" +
                " toggleEnabled=${check?.isEnabled == true} toggleClickable=${check?.isClickable == true}" +
                " toggleCheckable=${check?.isCheckable == true} toggleExpected=${check?.isChecked == toggled}" +
                " toggleLabelExact=${check?.text?.toString() == "Catalog filter"}" +
                " toggleBounds=${checkRect?.toShortString() ?: "none"}" +
                " fieldCount=${fields.size} fieldVisible=${field?.isVisibleToUser == true}" +
                " fieldEnabled=${field?.isEnabled == true} fieldEditable=${field?.isEditable == true}" +
                " fieldTextEmpty=${field != null && field.text.isNullOrBlank()}" +
                " fieldTextExact=${field?.text?.toString() == exactPayload}" +
                " fieldShowsHint=${field?.isShowingHintText == true}" +
                " fieldHintExact=${field?.hintText?.toString() == "Catalog query"}" +
                " fieldLabelExact=${field?.contentDescription?.toString() == "Catalog query"}" +
                " fieldBounds=${fieldRect?.toShortString() ?: "none"}" +
                " nonOverlapping=${markerRect != null && checkRect != null && fieldRect != null &&
                    !markerRect.isEmpty && !checkRect.isEmpty && !fieldRect.isEmpty &&
                    markerRect.bottom <= checkRect.top && checkRect.bottom <= fieldRect.top}"
            facts
        }.getOrDefault("stateFactsUnavailable=true")
        fun stableState(service: SilentExecAccessibilityService, toggled: Boolean, typed: Boolean): Int {
            var prevUi: StateSample? = null
            var prevService: StateSample? = null
            var previousAt = 0L
            var confirmedWindow = -1
            try {
            await("Owned synthetic state not stable") {
                val u = sample(uiFixture(), toggled, typed)
                val s = sample(serviceFixture(service), toggled, typed)
                val now = SystemClock.uptimeMillis()
                if (u == null || s == null || u.windowId != s.windowId) {
                    prevUi = null; prevService = null; previousAt = 0L; false
                } else if (u == prevUi && s == prevService && now - previousAt >= 250L) {
                    confirmedWindow = u.windowId; true
                } else {
                    if (u != prevUi || s != prevService) {
                        prevUi = u; prevService = s; previousAt = now
                    }
                    false
                }
            }
            } catch (failure: Throwable) {
                val uiFacts = runCatching { stateFacts(ui.windows, ui.rootInActiveWindow, toggled, typed) }
                    .getOrDefault("providerUnavailable=true")
                val serviceFacts = runCatching { stateFacts(service.windows, service.rootInActiveWindow, toggled, typed) }
                    .getOrDefault("providerUnavailable=true")
                inst.sendStatus(2, Bundle().apply {
                    putString("strict_generic_direct_state_failure",
                        "expectedToggle=$toggled expectedTyped=$typed previousUiValid=${prevUi != null} previousServiceValid=${prevService != null} samePreviousWindow=${prevUi != null && prevService != null && prevUi?.windowId == prevService?.windowId} UIA[$uiFacts] Service[$serviceFacts]")
                })
                throw failure
            }
            return confirmedWindow.also { check(it >= 0) }
        }
        fun freshStore() = check(TaskStateStore.load(ctx) == null &&
            TaskStateStore.cleanupRetry(ctx) == null &&
            TaskStateStore.freshLocalLaunchAdmission(ctx) == com.silentexec.android.core.FreshLocalLaunchAdmission.EMPTY)
        // Test-only synthetic fence. It supplies flags for this disposable attempt,
        // not the real production Stop/checkpoint/consent synchronization.
        val fence = StrictGenericDirectAttempt.AdmissionFence { commit ->
            commit(StrictGenericDirectAttempt.AdmissionState(true, true, true, false))
        }
        val goal = "fixture catalog direct control"
        var stage = "initial"
        var resultCategory = "not_called"
        fun strictReady(service: SilentExecAccessibilityService): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> {
            val result = service.observeStrictGenericDetailed(goal)
            resultCategory = when (result) {
                is StrictGenericDetailedResult.Ready<*> -> "ready"
                is StrictGenericDetailedResult.Unavailable -> "unavailable_" + result.result.reason.name +
                    "_stage_" + (result.result.stage?.name ?: "none")
            }
            @Suppress("UNCHECKED_CAST")
            return (result as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
                ?: error("Strict owned fixture observation unavailable")).also {
                check(it.planningWindow.packageName == fixture)
            }
        }
        fun bindActual(initial: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
                       key: String, kind: StrictGenericActionGate.Kind, payload: String? = null): StrictGenericActionGate.Ticket {
            val window = initial.planningWindow
            val binding = initial.preDedupBindings.single { it.rawSnapshot.resourceId == fixtureId(key) }
            val id = initial.offeredSourceIds.entries.single { it.value == binding.sourceId }.key
            val elements = window.elements
            val prompt = PromptFormatter.prepareCompactAgentPrompt(
                userGoal = goal, foregroundPkg = window.packageName,
                screenRecords = elements.map { CompactAgentUiRecord.fromObservation(it.formatUltraCompact()) },
                indexedTargets = elements.map { it.index }.toSet(),
                clickableElementIds = elements.filter { it.isClickable }.map { it.index }.toSet(),
                editableElementIds = elements.filter { it.isEditable }.map { it.index }.toSet()
            )
            val offered = checkNotNull(prompt.targetAdmission)
            check(id in offered.visibleIds)
            return checkNotNull(StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(window), offered,
                StrictGenericActionGate.Request(kind, StrictGenericActionGate.Target.Id(id), typedPayload = payload)))
        }
        fun prepared(service: SilentExecAccessibilityService, key: String, kind: StrictGenericActionGate.Kind,
                     payload: String? = null): StrictGenericDirectAttempt<StrictGenericAndroidDirectDriver.Binding> {
            check(exactServiceBound(service))
            val initial = strictReady(service)
            val ticket = bindActual(initial, key, kind, payload)
            val driver = checkNotNull(StrictGenericAndroidDirectDriver.create(service, ticket, initial, goal))
            return StrictGenericDirectAttempt(ticket, driver)
        }
        fun startFixture(component: ComponentName, reorder: Boolean = false) {
            check(component == fixtureComponent || component == alternateComponent)
            val launch = shell("am start -W " + (if (reorder) "--activity-reorder-to-front " else "") + "-n " +
                component.flattenToString())
            check(launch.lineSequence().any { it.trim() == "Status: ok" })
        }
        fun checkAdmitted(result: StrictGenericDirectAttempt.Result) {
            resultCategory = result.javaClass.simpleName
            check(result is StrictGenericDirectAttempt.Result.Admitted &&
                result.effect == StrictGenericActionGate.Effect.VERIFIED_PROGRESS)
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
            for (component in listOf(fixtureComponent, alternateComponent)) {
                val info = inst.context.packageManager.getActivityInfo(component, 0)
                check(info.enabled && info.exported && info.processName == fixture)
            }
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            modifiedService = true
            shell("settings put secure enabled_accessibility_services " + serviceComponent.flattenToString())
            shell("settings put secure accessibility_enabled 1")
            await("Exact production service unavailable") { SilentExecAccessibilityService.get()?.let(::exactServiceBound) == true }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            startFixture(fixtureComponent)
            stage = "cancel_before_claim"
            val originalWindow = stableState(service, toggled = false, typed = false)
            val fixturePid = shell("pidof " + fixture)
            check(fixturePid.matches(Regex("[0-9]+")))
            val cancelled = prepared(service, "strict_direct_toggle", StrictGenericActionGate.Kind.CLICK)
                .run(exactPayload = null, cancelled = { true }, fence = fence)
            resultCategory = cancelled.javaClass.simpleName
            check(cancelled == StrictGenericDirectAttempt.Result.NoDispatch)
            check(stableState(service, toggled = false, typed = false) == originalWindow)
            freshStore()
            mark("cancelled_before_claim_zero_effect")

            stage = "stale_window_before_claim"
            val stale = prepared(service, "strict_direct_toggle", StrictGenericActionGate.Kind.CLICK)
            startFixture(alternateComponent)
            await("Different owned fixture window unavailable") {
                val u = uiFixture(); val s = serviceFixture(service)
                u != null && s != null && u.windowId == s.windowId && u.windowId != originalWindow &&
                    exactNode(u, "strict_direct_alternate")?.text?.toString() == "Alternate fixture window" &&
                    exactNode(s, "strict_direct_alternate")?.text?.toString() == "Alternate fixture window"
            }
            val staleResult = stale.run(exactPayload = null, cancelled = { false }, fence = fence)
            resultCategory = staleResult.javaClass.simpleName
            check(staleResult == StrictGenericDirectAttempt.Result.NoDispatch)
            startFixture(fixtureComponent, reorder = true)
            check(shell("pidof " + fixture) == fixturePid)
            stableState(service, toggled = false, typed = false)
            freshStore()
            mark("changed_owned_window_before_claim_zero_effect")

            stage = "unbegun_direct_call"
            // Separate actual strict binding and legitimate gate claim, deliberately
            // not begun. This exercises the low-level receipt defence without
            // fabricating any production receipt or touching a real target.
            val unbegunInitial = strictReady(service)
            val unbegunTicket = bindActual(unbegunInitial, "strict_direct_toggle", StrictGenericActionGate.Kind.CLICK)
            val unbegunDriver = checkNotNull(StrictGenericAndroidDirectDriver.create(service, unbegunTicket, unbegunInitial, goal))
            val rawPrepared = checkNotNull(unbegunDriver.prepare(unbegunTicket) { false })
            val unbegunReceipt = checkNotNull(StrictGenericActionGate.claim(
                unbegunTicket, rawPrepared.ready, exactPayload = null,
                serviceConnected = true, policyAndApprovalCurrent = true,
                checkpointCurrent = true, cancelled = false))
            check(!unbegunDriver.click(rawPrepared.rawBinding, unbegunReceipt))
            stableState(service, toggled = false, typed = false)
            // A later begun receipt must not resurrect the consumed raw binding.
            check(unbegunReceipt.beginAttempt(cancelled = false))
            check(!unbegunDriver.click(rawPrepared.rawBinding, unbegunReceipt))
            stableState(service, toggled = false, typed = false)
            // A different driver/binding must not resurrect this same receipt.
            // If the factory or prepare rejects the consumed ticket, that is
            // already a safe rejection; never bypass either boundary.
            val replayDriver = StrictGenericAndroidDirectDriver.create(service, unbegunTicket, unbegunInitial, goal)
            val replayPrepared = replayDriver?.prepare(unbegunTicket) { false }
            if (replayDriver != null && replayPrepared != null) {
                check(!replayDriver.click(replayPrepared.rawBinding, unbegunReceipt))
            }
            stableState(service, toggled = false, typed = false)
            freshStore()
            mark("unbegun_direct_call_zero_effect")

            stage = "actual_toggle"
            val click = prepared(service, "strict_direct_toggle", StrictGenericActionGate.Kind.CLICK)
            checkAdmitted(click.run(exactPayload = null, cancelled = { false }, fence = fence))
            stableState(service, toggled = true, typed = false)
            check(click.run(exactPayload = null, cancelled = { false }, fence = fence) ==
                StrictGenericDirectAttempt.Result.AlreadyInvoked)
            stableState(service, toggled = true, typed = false)
            freshStore()
            mark("actual_unique_toggle_verified_once_no_replay")

            stage = "actual_type"
            val type = prepared(service, "strict_direct_field", StrictGenericActionGate.Kind.TYPE, exactPayload)
            checkAdmitted(type.run(exactPayload = exactPayload, cancelled = { false }, fence = fence))
            stableState(service, toggled = true, typed = true)
            check(type.run(exactPayload = exactPayload, cancelled = { false }, fence = fence) ==
                StrictGenericDirectAttempt.Result.AlreadyInvoked)
            stableState(service, toggled = true, typed = true)
            check(shell("pidof " + fixture) == fixturePid)
            freshStore()
            mark("actual_unique_exact_type_verified_once_no_enter")

            stage = "own_host_no_agent"
            val launch = shell("am start -W --activity-reorder-to-front -n " +
                host + "/com.silentexec.android.ui.MainActivity")
            check(launch.lineSequence().any { it.trim() == "Status: ok" })
            await("Own debug host not active") {
                activeRoot(ui.windows, ui.rootInActiveWindow, host) != null && MainActivity.activeInstance != null
            }
            check(exactServiceBound(service))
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
            mark("actual_direct_fixture_no_agent_model_or_checkpoint")
        } catch (failure: Throwable) {
            inst.sendStatus(2, Bundle().apply {
                putString("strict_generic_direct_failure", "stage=$stage result=$resultCategory type=${failure.javaClass.simpleName}")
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
