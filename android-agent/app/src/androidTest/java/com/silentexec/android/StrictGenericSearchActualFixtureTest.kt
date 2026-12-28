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
import android.view.InputDevice
import android.view.MotionEvent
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
import com.silentexec.android.exec.StrictGenericSearchEntryMarker
import com.silentexec.android.nlp.CompactAgentUiRecord
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.MainActivity
import com.silentexec.android.ui.SilentExecSessionViewModel
import org.junit.Test

/** Real trusted search-entry/direct driver only in owned test APK; fixture fence is NOT production Stop admission. */
class StrictGenericSearchActualFixtureTest {
    @Test fun actualSearchInputNavigationAndNegativeNoNavigation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("strictGenericSearchFixture") == "true")
        val ctx = inst.targetContext
        val host = ctx.packageName
        val fixture = inst.context.packageName
        check(host == "com.silentexec.android.debug" && fixture == host + ".test")
        check(Application.getProcessName() == host)
        val serviceComponent = ComponentName(host, "com.silentexec.android.exec.SilentExecAccessibilityService")
        val fixtureComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericSearchSyntheticActivity")
        val negativeComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericSearchNoNavigationActivity")
        val replacementComponent = ComponentName(fixture, "com.silentexec.android.StrictGenericSearchReplacementActivity")
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val manager = checkNotNull(ctx.getSystemService(android.view.accessibility.AccessibilityManager::class.java))
        val network = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        val originalFlags = ui.serviceInfo.flags
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            ui.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun mark(value: String) = inst.sendStatus(2, Bundle().apply { putString("strict_generic_search_fixture", value) })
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
        data class StateSample(val windowId: Int, val marker: Rect, val control: Rect)
        val exactPayload = "fixture query"
        fun expectedMarker(clicks: Int, typed: Boolean) = "Fixture search=$clicks text=${if (typed) 1 else 0} submit=0"
        fun sample(root: AccessibilityNodeInfo?, clicks: Int, input: Boolean, typed: Boolean): StateSample? = runCatching {
            root ?: return@runCatching null
            val nodes = fixtureNodes(root)
            val marker = exactNode(root, "strict_search_marker") ?: return@runCatching null
            if (marker.text?.toString() != expectedMarker(clicks, typed)) return@runCatching null
            val searchNodes = nodes.filter { it.viewIdResourceName == fixtureId("search_button") }
            val fieldNodes = nodes.filter { it.viewIdResourceName == fixtureId("search_input") }
            val control = if (input) {
                if (searchNodes.isNotEmpty()) return@runCatching null
                val field = fieldNodes.singleOrNull() ?: return@runCatching null
                if (!field.isVisibleToUser || !field.isEnabled || !field.isEditable ||
                    field.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) return@runCatching null
                if (typed) {
                    if (field.text?.toString() != exactPayload) return@runCatching null
                } else if (!field.text.isNullOrBlank() || !field.hintText.isNullOrBlank() ||
                    !field.contentDescription.isNullOrBlank()) return@runCatching null
                field
            } else {
                if (fieldNodes.isNotEmpty() || typed) return@runCatching null
                val button = searchNodes.singleOrNull() ?: return@runCatching null
                if (!button.isVisibleToUser || !button.isEnabled || !button.isClickable ||
                    button.isEditable || button.isCheckable || button.text?.toString() != "Search") return@runCatching null
                button
            }
            val markerRect = Rect().also(marker::getBoundsInScreen)
            val controlRect = Rect().also(control::getBoundsInScreen)
            if (markerRect.isEmpty || controlRect.isEmpty || markerRect.bottom > controlRect.top)
                return@runCatching null
            StateSample(root.windowId, markerRect, controlRect)
        }.getOrNull()
        fun facts(windows: List<AccessibilityWindowInfo>?, root: AccessibilityNodeInfo?,
                  clicks: Int, input: Boolean, typed: Boolean): String = runCatching {
            val all = windows.orEmpty()
            if (all.size > 64) return@runCatching "boundedWindows=false"
            val active = all.singleOrNull { it.isActive }
            val owned = root?.packageName?.toString() == fixture
            val idMatches = root != null && active != null && root.windowId == active.id
            var facts = "windows=${all.size} activeCount=${all.count { it.isActive }} rootPresent=${root != null}" +
                " rootOwned=$owned activeApp=${active?.type == AccessibilityWindowInfo.TYPE_APPLICATION} idMatches=$idMatches" +
                " activeSystem=${active?.type == AccessibilityWindowInfo.TYPE_SYSTEM}" +
                " activeIme=${active?.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD}" +
                " activeAccessibilityOverlay=${active?.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY}"
            if (root == null || !owned || !idMatches || active?.type != AccessibilityWindowInfo.TYPE_APPLICATION)
                return@runCatching facts
            val activeRoot = active?.root
            val equal = activeRoot == root && activeRoot?.packageName?.toString() == fixture
            facts += " rootEquals=$equal"
            if (!equal) return@runCatching facts
            val nodes = runCatching { fixtureNodes(root) }.getOrNull()
            facts += " boundedFixtureTree=${nodes != null}"
            if (nodes == null) return@runCatching facts
            fun forId(id: String) = nodes.filter { it.viewIdResourceName == fixtureId(id) }
            val markers = forId("strict_search_marker")
            val buttons = forId("search_button")
            val fields = forId("search_input")
            val marker = markers.singleOrNull()
            val button = buttons.singleOrNull()
            val field = fields.singleOrNull()
            fun bounds(node: AccessibilityNodeInfo?) = node?.let { Rect().also(it::getBoundsInScreen).toShortString() } ?: "none"
            facts += " markerCount=${markers.size} markerVisible=${marker?.isVisibleToUser == true}" +
                " markerExpected=${marker?.text?.toString() == expectedMarker(clicks, typed)} markerBounds=${bounds(marker)}" +
                " buttonCount=${buttons.size} buttonVisible=${button?.isVisibleToUser == true}" +
                " buttonEnabled=${button?.isEnabled == true} buttonClickable=${button?.isClickable == true}" +
                " buttonExact=${button?.text?.toString() == "Search"} buttonBounds=${bounds(button)}" +
                " fieldCount=${fields.size} fieldVisible=${field?.isVisibleToUser == true}" +
                " fieldEnabled=${field?.isEnabled == true} fieldEditable=${field?.isEditable == true}" +
                " fieldBlank=${field != null && field.text.isNullOrBlank()}" +
                " fieldExact=${field?.text?.toString() == exactPayload}" +
                " fieldNoHint=${field != null && field.hintText.isNullOrBlank()}" +
                " fieldNoDescription=${field != null && field.contentDescription.isNullOrBlank()}" +
                " fieldSetText=${field?.actionList?.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } == true}" +
                " fieldBounds=${bounds(field)} expectedInput=$input"
            facts
        }.getOrDefault("stateFactsUnavailable=true")
        fun stableState(service: SilentExecAccessibilityService, clicks: Int, input: Boolean, typed: Boolean): Int {
            var prevUi: StateSample? = null
            var prevService: StateSample? = null
            var previousAt = 0L
            var confirmedWindow = -1
            try {
                await("Owned synthetic search state not stable") {
                    val u = sample(uiFixture(), clicks, input, typed)
                    val s = sample(serviceFixture(service), clicks, input, typed)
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
                val u = runCatching { facts(ui.windows, ui.rootInActiveWindow, clicks, input, typed) }.getOrDefault("providerUnavailable=true")
                val s = runCatching { facts(service.windows, service.rootInActiveWindow, clicks, input, typed) }.getOrDefault("providerUnavailable=true")
                inst.sendStatus(2, Bundle().apply {
                    putString("strict_generic_search_state_failure",
                        "expectedClicks=$clicks expectedInput=$input expectedTyped=$typed UIA[$u] Service[$s]")
                })
                throw failure
            }
            return confirmedWindow.also { check(it >= 0) }
        }
        fun freshStore() = check(TaskStateStore.load(ctx) == null &&
            TaskStateStore.cleanupRetry(ctx) == null &&
            TaskStateStore.freshLocalLaunchAdmission(ctx) == com.silentexec.android.core.FreshLocalLaunchAdmission.EMPTY)
        val fence = StrictGenericDirectAttempt.AdmissionFence { commit ->
            commit(StrictGenericDirectAttempt.AdmissionState(true, true, true, false))
        }
        val goal = "fixture open search input"
        var stage = "initial"
        var resultCategory = "not_called"
        var attemptedComponent: ComponentName? = null
        var launchStatusOk = false
        var launchActivityExact = false
        // Only synthetic fixture/process boolean facts; never emit raw system output.
        fun launchFacts() {
            val component = attemptedComponent ?: return
            val processAlive = runCatching {
                shell("pidof " + fixture).matches(Regex("[0-9]+"))
            }.getOrDefault(false)
            val resumed = runCatching {
                val names = listOf(component.flattenToString(), component.flattenToShortString())
                shell("dumpsys activity activities").lineSequence().any { line ->
                    (line.contains("mResumedActivity:") || line.contains("topResumedActivity=") ||
                        line.contains("ResumedActivity:")) && names.any { name ->
                        line.split(Regex("\\s+")).any { token -> token == name }
                    }
                }
            }.getOrDefault(false)
            val mode = when (component) {
                negativeComponent -> "negative"
                replacementComponent -> "replacement"
                else -> "positive"
            }
            val lifecycle = runCatching {
                shell("logcat -d -b main -t 500 -v brief 'StrictSearchFixture:I' '*:S'")
                    .lineSequence().map { it.substringAfter("): ", "") }.toList()
            }.getOrDefault(emptyList())
            val crash = runCatching {
                val raw = shell("logcat -d -b crash -t 100 -v brief 'AndroidRuntime:E' '*:S'")
                val messages = raw.lineSequence().map { it.substringAfter("): ", "") }.toList()
                val ownBlocks = messages.indices.filter { messages[it].startsWith("Process: " + fixture + ", PID:") }
                    .map { index -> messages.drop(index + 1).takeWhile { !it.startsWith("FATAL EXCEPTION:") &&
                        !it.startsWith("Process:") } }
                val content = ownBlocks.flatten()
                "crashOwnedProcess=${ownBlocks.isNotEmpty()}" +
                    " missingFixtureResource=${content.any { it.contains("Missing fixture resource") }}" +
                    " instantiateFailed=${content.any { it.contains("Unable to instantiate activity") }}" +
                    " startFailed=${content.any { it.contains("Unable to start activity") }}" +
                    " illegalState=${content.any { it.contains("java.lang.IllegalStateException") }}" +
                    " resourceNotFound=${content.any { it.contains("Resources\$NotFoundException") }}" +
                    " securityException=${content.any { it.contains("java.lang.SecurityException") }}"
            }.getOrDefault("crashFactsUnavailable=true")
            inst.sendStatus(2, Bundle().apply {
                putString("strict_generic_search_launch_facts",
                    "mode=$mode statusOk=$launchStatusOk reportedExact=$launchActivityExact pidAlive=$processAlive" +
                    " resumedExact=$resumed onCreate=${"$mode create" in lifecycle}" +
                    " contentSet=${"$mode content" in lifecycle} onResume=${"$mode resume" in lifecycle}" +
                    " windowFocus=${"$mode focus_true" in lifecycle} $crash")
            })
        }
        fun strictReady(service: SilentExecAccessibilityService): StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> {
            check(exactServiceBound(service))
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
        fun offeredId(initial: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>, key: String): Int {
            val binding = initial.preDedupBindings.single { it.rawSnapshot.resourceId == fixtureId(key) }
            return initial.offeredSourceIds.entries.single { it.value == binding.sourceId }.key
        }
        fun bindTicket(initial: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>, id: Int,
                       kind: StrictGenericActionGate.Kind, marker: StrictGenericSearchEntryMarker? = null,
                       payload: String? = null): StrictGenericActionGate.Ticket {
            val window = initial.planningWindow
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
            val request = StrictGenericActionGate.Request(kind, StrictGenericActionGate.Target.Id(id),
                expectedClickMarker = marker?.expectedClickMarker, typedPayload = payload)
            return checkNotNull(StrictGenericActionGate.bind(
                StrictGenericPlanningResult.Ready(window), offered, request))
        }
        fun entryAttempt(service: SilentExecAccessibilityService):
            Pair<StrictGenericAndroidDirectDriver, StrictGenericDirectAttempt<StrictGenericAndroidDirectDriver.Binding>> {
            val initial = strictReady(service)
            val id = offeredId(initial, "search_button")
            val marker = checkNotNull(StrictGenericSearchEntryMarker.prepare(
                StrictGenericSearchEntryMarker.SearchScope(fixture), initial, id))
            val ticket = bindTicket(initial, id, StrictGenericActionGate.Kind.CLICK, marker)
            val driver = checkNotNull(StrictGenericAndroidDirectDriver.create(
                service, ticket, initial, goal, searchEntryMarker = marker))
            return driver to StrictGenericDirectAttempt(ticket, driver)
        }
        fun continuationTicket(fresh: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
                               token: StrictGenericAndroidDirectDriver.VerifiedSearchInput): StrictGenericActionGate.Ticket {
            check(offeredId(fresh, "search_input") == token.offeredId)
            return bindTicket(fresh, token.offeredId, StrictGenericActionGate.Kind.TYPE, payload = exactPayload)
        }
        fun replacementEventCount(): Int {
            val pid = shell("pidof " + fixture)
            check(pid.matches(Regex("[0-9]+")))
            return shell("logcat -d -b main --pid=" + pid + " -t 2000 -v brief 'StrictSearchFixture:I' '*:S'")
                .lineSequence().count { it.substringAfter("): ", "") == "replacement field_replaced" }
        }
        fun physicallyReplaceOwnedField(service: SilentExecAccessibilityService, window: Int) {
            val uiRoot = checkNotNull(uiFixture())
            val serviceRoot = checkNotNull(serviceFixture(service))
            check(uiRoot.windowId == window && serviceRoot.windowId == window)
            fun controlBounds(root: AccessibilityNodeInfo): Rect {
                val node = checkNotNull(exactNode(root, "strict_search_replace_input"))
                check(node.isVisibleToUser && node.isEnabled && node.isClickable &&
                    !node.isEditable && !node.isPassword && node.text?.toString() == "Replace input")
                return Rect().also(node::getBoundsInScreen).also { check(!it.isEmpty) }
            }
            val target = controlBounds(uiRoot)
            check(target == controlBounds(serviceRoot))
            val uiBounds = Rect().also(uiRoot::getBoundsInScreen)
            val serviceBounds = Rect().also(serviceRoot::getBoundsInScreen)
            check(target.left >= 0 && target.top >= 0 && uiBounds.contains(target) && serviceBounds.contains(target) &&
                uiFixture()?.windowId == window && serviceFixture(service)?.windowId == window &&
                exactServiceBound(service))
            // One independent physical test-only touch through the SAME
            // nonsuppressing UiAutomation. Never a production fallback.
            val downAt = SystemClock.uptimeMillis()
            fun touch(action: Int) {
                val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action,
                    target.centerX().toFloat(), target.centerY().toFloat(), 0)
                try {
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    check(ui.injectInputEvent(event, true))
                } finally {
                    event.recycle()
                }
            }
            touch(MotionEvent.ACTION_DOWN)
            SystemClock.sleep(45)
            touch(MotionEvent.ACTION_UP)
        }
        fun startFixture(component: ComponentName) {
            check(component in listOf(fixtureComponent, negativeComponent, replacementComponent))
            attemptedComponent = component
            launchStatusOk = false
            launchActivityExact = false
            val launch = shell("am start -W -n " + component.flattenToString())
            launchStatusOk = launch.lineSequence().any { it.trim() == "Status: ok" }
            val reportedActivities = launch.lineSequence().map(String::trim)
                .filter { it.startsWith("Activity: ") }
                .map { ComponentName.unflattenFromString(it.removePrefix("Activity: ")) }.toList()
            launchActivityExact = reportedActivities.singleOrNull() == component
            check(launchStatusOk && launchActivityExact)
        }
        fun requireEffect(result: StrictGenericDirectAttempt.Result, effect: StrictGenericActionGate.Effect): StrictGenericDirectAttempt.Result.Admitted {
            resultCategory = if (result is StrictGenericDirectAttempt.Result.Admitted) "admitted_" + result.effect.name
                else result.javaClass.simpleName
            check(result is StrictGenericDirectAttempt.Result.Admitted && result.effect == effect)
            return result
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
            for (component in listOf(fixtureComponent, negativeComponent, replacementComponent)) {
                val info = inst.context.packageManager.getActivityInfo(component, 0)
                check(info.enabled && info.exported && info.processName == fixture)
            }
            val exactResources = runCatching {
                listOf("strict_search_marker", "search_button", "search_input", "strict_search_replace_input")
                    .map(::fixtureId).distinct().size == 4
            }.getOrDefault(false)
            inst.sendStatus(2, Bundle().apply {
                putString("strict_generic_search_setup_facts", "manifestExact=true resourceIdsDistinct=$exactResources")
            })
            check(exactResources)
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            modifiedService = true
            shell("settings put secure enabled_accessibility_services " + serviceComponent.flattenToString())
            shell("settings put secure accessibility_enabled 1")
            await("Exact production service unavailable") { SilentExecAccessibilityService.get()?.let(::exactServiceBound) == true }
            val service = checkNotNull(SilentExecAccessibilityService.get())
            stage = "negative_no_navigation"
            startFixture(negativeComponent)
            val negativeWindow = stableState(service, clicks = 0, input = false, typed = false)
            val fixturePid = shell("pidof " + fixture)
            check(fixturePid.matches(Regex("[0-9]+")))
            val (negativeDriver, negative) = entryAttempt(service)
            val negativeResult = requireEffect(negative.run(exactPayload = null, cancelled = { false }, fence = fence),
                StrictGenericActionGate.Effect.UNCERTAIN)
            check(negativeDriver.takeVerifiedSearchInput(negative, negativeResult) == null)
            check(stableState(service, clicks = 1, input = false, typed = false) == negativeWindow)
            check(negative.run(exactPayload = null, cancelled = { false }, fence = fence) ==
                StrictGenericDirectAttempt.Result.AlreadyInvoked)
            stableState(service, clicks = 1, input = false, typed = false)
            // No type attempt at all: the actual search field never appeared.
            freshStore()
            mark("actual_negative_search_click_no_input_uncertain_no_type")

            stage = "replacement_search_navigation"
            startFixture(replacementComponent)
            val replacementWindow = stableState(service, clicks = 0, input = false, typed = false)
            check(replacementWindow != negativeWindow && shell("pidof " + fixture) == fixturePid)
            val (replacementDriver, replacementEntry) = entryAttempt(service)
            val clickStarted = System.nanoTime()
            val replacementResult = requireEffect(
                replacementEntry.run(exactPayload = null, cancelled = { false }, fence = fence),
                StrictGenericActionGate.Effect.VERIFIED_PROGRESS)
            val replacementToken = checkNotNull(replacementDriver.takeVerifiedSearchInput(replacementEntry, replacementResult))
            check(replacementDriver.takeVerifiedSearchInput(replacementEntry, replacementResult) == null)
            check(stableState(service, clicks = 1, input = true, typed = false) == replacementWindow)
            val beforeReplacement = strictReady(service)
            check(offeredId(beforeReplacement, "search_input") == replacementToken.offeredId)
            val oldField = beforeReplacement.preDedupBindings.single { it.rawSnapshot.resourceId == fixtureId("search_input") }
            check(replacementEventCount() == 0)

            stage = "replacement_stale_handle"
            physicallyReplaceOwnedField(service, replacementWindow)
            await("Owned field replacement not observed") { replacementEventCount() == 1 }
            check(stableState(service, clicks = 1, input = true, typed = false) == replacementWindow)
            val afterReplacement = strictReady(service)
            val newField = afterReplacement.preDedupBindings.single { it.rawSnapshot.resourceId == fixtureId("search_input") }
            // The only relevant change is actual platform field identity:
            // same window, geometry, text, compressed snapshot, role, path
            // and complete visible inventory. Do not claim this if the
            // provider cannot distinguish the genuinely new native View.
            val samePlan = beforeReplacement.planningWindow == afterReplacement.planningWindow
            val sameOffered = beforeReplacement.offeredSourceIds == afterReplacement.offeredSourceIds
            val sameInventory = beforeReplacement.visibleRecognitionInventory == afterReplacement.visibleRecognitionInventory
            val samePath = oldField.sourceId == newField.sourceId && oldField.childPath == newField.childPath
            val sameRaw = oldField.header == newField.header && oldField.rawSnapshot == newField.rawSnapshot &&
                oldField.candidate == newField.candidate
            val distinctHandle = oldField.handle != newField.handle
            val beforeExpiry = System.nanoTime() - clickStarted in 0L until 10_000_000_000L
            inst.sendStatus(2, Bundle().apply {
                putString("strict_generic_search_replacement_facts",
                    "samePlan=$samePlan sameOffered=$sameOffered sameInventory=$sameInventory" +
                    " samePath=$samePath sameRaw=$sameRaw distinctHandle=$distinctHandle beforeExpiry=$beforeExpiry")
            })
            check(samePlan && sameOffered && sameInventory && samePath && sameRaw)
            check(distinctHandle) { "Platform field identity not distinguishable" }
            val staleTicket = continuationTicket(afterReplacement, replacementToken)
            check(System.nanoTime() - clickStarted in 0L until 10_000_000_000L) { "Replacement proof exceeded continuity lifetime" }
            check(StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
                service, staleTicket, afterReplacement, replacementToken, goal) == null)
            check(System.nanoTime() - clickStarted in 0L until 10_000_000_000L) {
                "Replacement denial exceeded continuity lifetime"
            }
            check(StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
                service, staleTicket, afterReplacement, replacementToken, goal) == null)
            check(replacementEntry.run(exactPayload = null, cancelled = { false }, fence = fence) ==
                StrictGenericDirectAttempt.Result.AlreadyInvoked)
            check(stableState(service, clicks = 1, input = true, typed = false) == replacementWindow &&
                replacementEventCount() == 1 && shell("pidof " + fixture) == fixturePid)
            freshStore()
            mark("actual_search_continuation_replaced_field_denied_no_type")

            stage = "positive_search_navigation"
            startFixture(fixtureComponent)
            val positiveWindow = stableState(service, clicks = 0, input = false, typed = false)
            check(positiveWindow != negativeWindow && positiveWindow != replacementWindow && shell("pidof " + fixture) == fixturePid)
            val (entryDriver, entry) = entryAttempt(service)
            val entryResult = requireEffect(entry.run(exactPayload = null, cancelled = { false }, fence = fence),
                StrictGenericActionGate.Effect.VERIFIED_PROGRESS)
            val verifiedInput = checkNotNull(entryDriver.takeVerifiedSearchInput(entry, entryResult))
            check(entryDriver.takeVerifiedSearchInput(entry, entryResult) == null)
            check(stableState(service, clicks = 1, input = true, typed = false) == positiveWindow)
            freshStore()
            mark("actual_search_entry_click_verified_unique_blank_input")

            stage = "positive_type_no_enter"
            val freshInput = strictReady(service)
            val typeTicket = continuationTicket(freshInput, verifiedInput)
            val typeDriver = checkNotNull(StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
                service, typeTicket, freshInput, verifiedInput, goal))
            check(StrictGenericAndroidDirectDriver.createForVerifiedSearchInput(
                service, typeTicket, freshInput, verifiedInput, goal) == null)
            val type = StrictGenericDirectAttempt(typeTicket, typeDriver)
            requireEffect(type.run(exactPayload = exactPayload, cancelled = { false }, fence = fence),
                StrictGenericActionGate.Effect.VERIFIED_PROGRESS)
            check(stableState(service, clicks = 1, input = true, typed = true) == positiveWindow)
            check(type.run(exactPayload = exactPayload, cancelled = { false }, fence = fence) ==
                StrictGenericDirectAttempt.Result.AlreadyInvoked)
            stableState(service, clicks = 1, input = true, typed = true)
            check(shell("pidof " + fixture) == fixturePid)
            freshStore()
            mark("actual_search_input_exact_type_verified_no_enter")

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
            mark("actual_search_fixture_no_agent_model_or_checkpoint")
        } catch (failure: Throwable) {
            runCatching { launchFacts() }
            inst.sendStatus(2, Bundle().apply {
                putString("strict_generic_search_failure", "stage=$stage result=$resultCategory type=${failure.javaClass.simpleName}")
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
