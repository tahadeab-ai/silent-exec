package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Dialog
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import com.silentexec.android.R
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.ui.MainActivity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The test adapter maps only application-owned synthetic resource identities
 * into the logical search namespace. The actual indexed Android dispatch uses
 * the original package/window/resource identities, never the logical namespace.
 * No third-party package is installed, opened, or controlled.
 */
class DeterministicOwnedSearchTest {
    private data class Bound(val physical: IndexedPlanningWindow, val logical: ScreenObservation)

    @Test fun searchRouteDispatchesRealOwnedIndexedActionsWithoutModel() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.silentexec.android.debug")
        check(InstrumentationRegistry.getArguments().getString("ownedSearchFixture") == "true")
        val exerciseScoped = InstrumentationRegistry.getArguments().getString("scopedSearchFixture") == "true"
        val connectivity = checkNotNull(ctx.getSystemService(ConnectivityManager::class.java))
        check(connectivity.activeNetwork == null)
        val auto = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val component = ComponentName(ctx, SilentExecAccessibilityService::class.java)
        val manager = checkNotNull(ctx.getSystemService(AccessibilityManager::class.java))
        fun shell(cmd: String) = auto.executeShellCommand(cmd).let {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> input.readBytes().toString(Charsets.UTF_8).trim() }
        }
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldEnabled = shell("settings get secure accessibility_enabled")
        check(oldServices in listOf("", "null"))
        check(oldEnabled in listOf("", "null", "0", "1"))
        fun await(label: String, timeout: Long = 15_000, predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + timeout
            while (SystemClock.uptimeMillis() < deadline) {
                if (predicate()) return
                SystemClock.sleep(100)
            }
            error(label)
        }
        fun mark(value: String) = Log.i("OwnedSearchQA", value)
        var activity: MainActivity? = null
        var dialog: Dialog? = null
        var changed = false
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
            mark("service_bound")
            val searchId = ctx.resources.getResourceName(R.id.qa_semantic_search)
            val inputId = ctx.resources.getResourceName(R.id.qa_semantic_input)
            val decoyId = ctx.resources.getResourceName(R.id.qa_semantic_duplicate)
            val ownedIds = setOf(searchId, inputId, decoyId)
            val logicalPackage = "com.whatsapp"
            val refreshAttempts = AtomicInteger()
            val refreshSuccesses = AtomicInteger()

            fun readBound(): Bound? {
                var result: Bound? = null
                inst.runOnMainSync {
                    val root = svc.rootInActiveWindow ?: return@runOnMainSync
                    val window = root.window ?: return@runOnMainSync
                    if (root.packageName?.toString() != ctx.packageName || !window.isActive ||
                        window.type != AccessibilityWindowInfo.TYPE_APPLICATION || window.id != root.windowId)
                        return@runOnMainSync
                    val orientation = launched.resources.configuration.orientation
                    val nodes = mutableListOf<UiNodeSnapshot>()
                    var visited = 0
                    var complete = true
                    var fieldCount = 0
                    var uniqueField: AccessibilityNodeInfo? = null
                    var fieldIndex = -1
                    fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                        if (node == null || !complete) return
                        if (depth > 40 || ++visited > 2000) { complete = false; return }
                        if (node.isVisibleToUser && node.packageName?.toString() == ctx.packageName &&
                            node.windowId == window.id && node.viewIdResourceName in ownedIds) {
                            val b = Rect(); node.getBoundsInScreen(b)
                            if (node.viewIdResourceName == inputId) {
                                fieldCount++
                                uniqueField = node
                                fieldIndex = nodes.size
                            }
                            nodes.add(UiNodeSnapshot(id = nodes.size + 1, className = node.className?.toString().orEmpty(),
                                text = node.text?.toString().orEmpty(), contentDescription = node.contentDescription?.toString().orEmpty(),
                                resourceId = node.viewIdResourceName.orEmpty(), left = b.left, top = b.top, right = b.right, bottom = b.bottom,
                                isClickable = node.isClickable, isEditable = node.isEditable))
                        }
                        for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
                    }
                    walk(root, 0)
                    if (!complete || fieldCount > 1) return@runOnMainSync
                    if (fieldCount == 1) {
                        val field = uniqueField ?: return@runOnMainSync
                        val previous = nodes.getOrNull(fieldIndex) ?: return@runOnMainSync
                        val bounds = Rect(previous.left, previous.top, previous.right, previous.bottom)
                        // Use the same exact production refresh helper on the
                        // independently verified physical owned resource.
                        refreshAttempts.incrementAndGet()
                        if (!previous.isEditable || !refreshExactEditableField(field, ctx.packageName,
                                window.id, previous.resourceId, previous.className, bounds)) return@runOnMainSync
                        refreshSuccesses.incrementAndGet()
                        nodes[fieldIndex] = previous.copy(
                            text = field.text?.toString().orEmpty(),
                            contentDescription = field.contentDescription?.toString().orEmpty(),
                            isClickable = field.isClickable, isEditable = field.isEditable)
                    }
                    val current = svc.rootInActiveWindow ?: return@runOnMainSync
                    val active = current.window ?: return@runOnMainSync
                    if (current.windowId != window.id || current.packageName?.toString() != ctx.packageName ||
                        active.id != window.id || !active.isActive || active.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                        launched.resources.configuration.orientation != orientation) return@runOnMainSync
                    val physicalElements = TreeCompressor.compress(nodes, maxElements = TreeCompressor.MAX_AGENT_ELEMENTS)
                    val physical = IndexedPlanningWindow(ctx.packageName, window.id, orientation, physicalElements, foldChildLabels = false)
                    val logical = physicalElements.map {
                        val id = when (it.resourceId) {
                            searchId -> "$logicalPackage:id/menuitem_search"
                            inputId -> "$logicalPackage:id/search_src_text"
                            decoyId -> if (it.isEditable) "$logicalPackage:id/compose_text" else "$logicalPackage:id/other_control"
                            else -> error("Not an owned resource")
                        }
                        it.copy(resourceId = id)
                    }
                    val observation = ScreenObservation(logicalPackage, logical.map { it.formatUltraCompact() },
                        indexedTargets = logical.map { it.index }.toSet(),
                        clickableTargets = logical.filter { it.isClickable }.map { it.index }.toSet(),
                        planningWindow = IndexedPlanningWindow(logicalPackage, window.id, orientation, logical, foldChildLabels = false),
                        editableTargets = logical.filter { it.isEditable }.map { it.index }.toSet(),
                        // Match the production strict observer: corroborate the
                        // unique raw search field, not its compressed UI label.
                        exactSearchFieldText = nodes.singleOrNull {
                            it.resourceId == inputId && it.isEditable
                        }?.text)
                    result = Bound(physical, observation)
                }
                return result
            }

            for (arabic in listOf(false, true)) {
                val locale = if (arabic) "ar" else "en"
                val searchLabel = if (arabic) "بحث" else "Search"
                val name = if (arabic) "أحمد اختبار" else "Ahmed fixture"
                val goal = if (arabic) "افتح واتساب وابحث عن $name" else "Open WhatsApp and search for $name"
                for (scoped in if (exerciseScoped) listOf(false, true) else listOf(false)) {
                val cases = listOf("success", "stale", "cancel", "changed_input") +
                    (if (scoped) listOf("post_click_stale", "post_settle_stale", "unchanged_click", "stop_wait") else emptyList())
                for (case in cases) {
                    val correctClicks = AtomicInteger()
                    val decoyClicks = AtomicInteger()
                    val modelCalls = AtomicInteger()
                    val scopedOutcomes = mutableListOf<SearchWindowSettling.Outcome>()
                    val scopedArms = AtomicInteger()
                    val scopedAwaitCalls = AtomicInteger()
                    val legacyWaitCalls = AtomicInteger()
                    val stopObservedInWait = AtomicBoolean()
                    val refreshAttemptsBefore = refreshAttempts.get()
                    val refreshSuccessesBefore = refreshSuccesses.get()
                    var clickOutcomeCategory = "not_attempted"
                    var typeOutcomeCategory = "not_attempted"
                    var typeOutcomeExact = false
                    var postSettleReads = 0
                    lateinit var field: EditText
                    lateinit var decoy: EditText
                    lateinit var layout: LinearLayout
                    inst.runOnMainSync {
                        layout = LinearLayout(launched).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                        }
                        val other = Button(launched).apply {
                            id = R.id.qa_semantic_duplicate
                            text = searchLabel
                            contentDescription = searchLabel
                            setOnClickListener { decoyClicks.incrementAndGet() }
                        }
                        val button = Button(launched).apply {
                            id = R.id.qa_semantic_search
                            text = searchLabel
                            contentDescription = searchLabel
                            setOnClickListener {
                                correctClicks.incrementAndGet()
                                if (case == "unchanged_click") return@setOnClickListener
                                layout.removeAllViews()
                                field = EditText(launched).apply {
                                    id = R.id.qa_semantic_input
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                    setText("")
                                }
                                decoy = EditText(launched).apply {
                                    id = R.id.qa_semantic_duplicate
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                    setText("untouched")
                                }
                                layout.addView(field)
                                layout.addView(decoy)
                                decoy.requestFocus()
                                if (scoped) field.sendAccessibilityEvent(
                                    android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                            }
                        }
                        layout.addView(other)
                        layout.addView(button)
                        launched.setContentView(layout)
                    }
                    // The task starts only after the actual synthetic UI is
                    // laid out and the exact accessibility snapshots are stable.
                    // The previous count-only condition could admit its first
                    // partially settling frame. Never reuse these snapshots
                    // inside the agent; each planning/dispatch read is fresh.
                    inst.waitForIdleSync()
                    var previousSetup: Bound? = null
                    var stableSamples = 0
                    var stableSince = 0L
                    var setupSamples = 0
                    var setupEligible = false
                    try {
                        await("Owned search controls did not reach stable preconditions", 6000) {
                            var layoutReady = false
                            inst.runOnMainSync {
                                layoutReady = layout.isAttachedToWindow && layout.isLaidOut &&
                                    layout.isShown && layout.width > 0 && layout.height > 0 && launched.hasWindowFocus()
                            }
                            val snapshot = readBound()
                            val owned = snapshot?.physical?.elements.orEmpty()
                            setupSamples++
                            setupEligible = layoutReady && snapshot != null && owned.size == 2 &&
                                owned.count { it.resourceId == searchId && it.isClickable && !it.isEditable } == 1 &&
                                owned.count { it.resourceId == decoyId && it.isClickable && !it.isEditable } == 1
                            if (!setupEligible || snapshot == null) {
                                stableSamples = 0
                                previousSetup = null
                                false
                            } else {
                                if (snapshot != previousSetup) {
                                    stableSamples = 1
                                    stableSince = SystemClock.uptimeMillis()
                                } else {
                                    stableSamples++
                                }
                                previousSetup = snapshot
                                stableSamples >= 3 && SystemClock.uptimeMillis() - stableSince >= 200L
                            }
                        }
                    } catch (failure: IllegalStateException) {
                        Log.w("OwnedSearchDiag", "locale=$locale scoped=$scoped case=$case setup_unstable " +
                            "samples=$setupSamples eligible=$setupEligible equal_samples=$stableSamples")
                        throw failure
                    }
                    var latest: Bound? = null
                    var previousObservation: ScreenObservation? = null
                    var lastObservation: ScreenObservation? = null
                    val actions = mutableListOf<ActionType>()
                    val events = mutableListOf<AgentTraceEvent>()
                    lateinit var agent: AgentOrchestrator
                    // New opt-in comparison uses the real AndroidActionExecutor
                    // with a test-only owned driver. No package launch, coordinate
                    // fallback or third-party app is permitted.
                    val ownedDriver = object : UiActionDriver {
                        override fun activePackageName(): String =
                            readBound()?.physical?.packageName.orEmpty()
                        override fun computeScreenSignature(): String =
                            checkNotNull(readBound()).logical.signatureHash
                        override fun focusedNodeSummary(): String? = null
                        override fun performNodeClick(target: String): UiClickOutcome {
                            val bound = checkNotNull(latest)
                            val id = target.removePrefix("#").toInt()
                            val selected = bound.physical.elements.single { it.index == id }
                            check(selected.resourceId == searchId)
                            actions.add(ActionType.UI_CLICK)
                            var outcome: UiClickOutcome? = null
                            inst.runOnMainSync {
                                val actual = checkNotNull(svc.rootInActiveWindow)
                                check(actual.packageName?.toString() == ctx.packageName)
                                outcome = IndexedClickTarget.click(actual, bound.physical, id,
                                    { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                            }
                            clickOutcomeCategory = when (outcome) {
                                is UiClickOutcome.Dispatched -> "dispatched"
                                is UiClickOutcome.TargetNotFound -> "target_not_found"
                                is UiClickOutcome.Failed -> "failed"
                                null -> "missing"
                            }
                            if (case == "post_click_stale" && outcome is UiClickOutcome.Dispatched) {
                                val original = bound.physical.windowId
                                inst.runOnMainSync {
                                    dialog = Dialog(launched).apply {
                                        setContentView(TextView(launched).apply { text = "Owned replacement after click" })
                                        show()
                                    }
                                }
                                await("Post-click owned replacement not active") {
                                    readBound()?.physical?.windowId?.let { it != original } == true
                                }
                            }
                            return checkNotNull(outcome)
                        }
                        override fun performUiClickVerified(target: String): UiClickOutcome =
                            error("Owned fixture permits only the exact indexed node click")
                        override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean): UiTypeOutcome {
                            val bound = checkNotNull(latest)
                            val id = checkNotNull(targetField).removePrefix("#").toInt()
                            val selected = bound.physical.elements.single { it.index == id }
                            check(selected.resourceId == inputId && text == name && !pressEnter)
                            actions.add(ActionType.UI_TYPE)
                            var outcome: UiTypeOutcome? = null
                            inst.runOnMainSync {
                                val actual = checkNotNull(svc.rootInActiveWindow)
                                check(actual.packageName?.toString() == ctx.packageName)
                                outcome = IndexedInputTarget.type(actual, bound.physical, id, text, false,
                                    { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                                check(field.text.toString() == name && decoy.text.toString() == "untouched")
                            }
                            typeOutcomeCategory = when (outcome) {
                                is UiTypeOutcome.Typed -> "typed"
                                is UiTypeOutcome.TargetNotFound -> "target_not_found"
                                is UiTypeOutcome.Failed -> "failed"
                                null -> "missing"
                            }
                            typeOutcomeExact = (outcome as? UiTypeOutcome.Typed)?.actualText == name
                            return checkNotNull(outcome)
                        }
                        override fun performUiScroll(direction: String): Boolean = error("No scroll permitted")
                        override fun performUiBack(): Boolean = error("No back permitted")
                        override fun performUiHome(): Boolean = error("No home permitted")
                        override fun awaitSettled(maxWaitMs: Long): Boolean {
                            legacyWaitCalls.incrementAndGet()
                            return IdleWaiter.awaitSettled(maxWaitMs = maxWaitMs)
                        }
                    }
                    val actualDriverReads = AtomicInteger()
                    val actualExecutor = AndroidActionExecutor(ctx) {
                        actualDriverReads.incrementAndGet()
                        ownedDriver
                    }
                    if (exerciseScoped && scoped && case == "success") {
                        val physical = checkNotNull(readBound()).physical
                        val unarmed = checkNotNull(svc.beginScopedSearchSettling())
                        try {
                            val command = com.silentexec.android.core.ActionCommand(ActionType.UI_CLICK, target = "#1",
                                platform = com.silentexec.android.core.Platform.ANDROID, confidence = 1.0)
                            check(actualExecutor.executeScopedSearchClickVerified(command, true, unarmed) { false }
                                .execution is ActionExecutionResult.Blocked)
                            check(unarmed.arm(physical, 1500))
                            val denied = actualExecutor.executeScopedSearchClickVerified(command.copy(confidence = 0.1),
                                false, unarmed) { false }
                            val denial = denied.execution as? ActionExecutionResult.Blocked
                            check(denial != null && denied.settling == null &&
                                denial.reason.contains("Confirmation required"))
                            check(actions.isEmpty() && legacyWaitCalls.get() == 0 && actualDriverReads.get() == 0)
                            mark("scoped_${locale}_policy_unarmed_rejected")

                            // Cross-track boundary: the actual scoped executor
                            // shares native admission even when the exact owned
                            // window has a live lease and confirmation is true.
                            check(unarmed.isArmed())
                            val forged = command.copy(args = JsonObject(mapOf(
                                "intent_type" to JsonPrimitive("open_app"),
                                "app_label" to JsonPrimitive("SilentExec")
                            )))
                            val forgedResult = actualExecutor.executeScopedSearchClickVerified(forged,
                                true, unarmed) { false }
                            val forgedDenial = forgedResult.execution as? ActionExecutionResult.Blocked
                            check(forgedDenial?.reason == "Native capability is incompatible with the requested action or platform" &&
                                forgedResult.settling == null)
                            val extra = command.copy(args = JsonObject(mapOf("direction" to JsonPrimitive("left"))))
                            val extraResult = actualExecutor.executeScopedSearchClickVerified(extra,
                                true, unarmed) { false }
                            val extraDenial = extraResult.execution as? ActionExecutionResult.Blocked
                            check(extraDenial?.reason == "Scoped search requires a plain indexed click" &&
                                extraResult.settling == null)
                            check(unarmed.isArmed() && actions.isEmpty() && actualDriverReads.get() == 0 &&
                                legacyWaitCalls.get() == 0 && scopedAwaitCalls.get() == 0)
                            mark("scoped_${locale}_forged_native_plain_shape_no_dispatch")
                        } finally {
                            unarmed.close()
                        }
                    }
                    agent = AgentOrchestrator(
                        settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE; inferenceSource = InferenceSource.OFFLINE },
                        observer = ScreenObserver {
                            if (case == "post_settle_stale" &&
                                scopedOutcomes.lastOrNull()?.state == SearchWindowSettling.State.SETTLED &&
                                ++postSettleReads == 2) {
                                // First fresh observation after settle was valid;
                                // replace the actual window before the next plan.
                                val original = checkNotNull(latest).physical.windowId
                                inst.runOnMainSync {
                                    dialog = Dialog(launched).apply {
                                        setContentView(TextView(launched).apply { text = "Owned replacement before next plan" })
                                        show()
                                    }
                                }
                                await("Post-settle window replacement not active") {
                                    readBound()?.physical?.windowId?.let { it != original } == true
                                }
                            }
                            latest = readBound()
                            val observed = latest?.logical ?: ScreenObservation("", emptyList())
                            previousObservation = lastObservation
                            lastObservation = observed
                            observed
                        },
                        verifiedPerformer = { command, _ ->
                            val bound = checkNotNull(latest)
                            val indexValue = when (command.action) {
                                ActionType.UI_CLICK -> command.target
                                ActionType.UI_TYPE -> (command.args as JsonObject)["field"]?.jsonPrimitive?.content
                                else -> error("Only owned click and type are permitted")
                            }
                            val index = checkNotNull(indexValue).removePrefix("#").toInt()
                            val target = checkNotNull(bound.physical.elements.singleOrNull { it.index == index })
                            actions.add(command.action)
                            when (command.action) {
                                ActionType.UI_CLICK -> {
                                    check(target.resourceId == searchId)
                                    var outcome: UiClickOutcome? = null
                                    inst.runOnMainSync {
                                        val actual = checkNotNull(svc.rootInActiveWindow)
                                        check(actual.packageName?.toString() == ctx.packageName)
                                        outcome = IndexedClickTarget.click(actual, bound.physical, index,
                                            { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                                    }
                                    check(outcome is UiClickOutcome.Dispatched) { "Owned click failed: $outcome" }
                                    await("Actual click did not open search field") {
                                        readBound()?.physical?.elements?.any { it.resourceId == inputId && it.isEditable } == true
                                    }
                                    check(correctClicks.get() == 1 && decoyClicks.get() == 0)
                                    ActionExecutionResult.Success("Owned click changed to indexed search field", true)
                                }
                                ActionType.UI_TYPE -> {
                                    check(target.resourceId == inputId && command.target == name)
                                    check(!(command.args as JsonObject).containsKey("enter"))
                                    var outcome: UiTypeOutcome? = null
                                    inst.runOnMainSync {
                                        val actual = checkNotNull(svc.rootInActiveWindow)
                                        check(actual.packageName?.toString() == ctx.packageName)
                                        outcome = IndexedInputTarget.type(actual, bound.physical, index, name, false,
                                            { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                                        check(field.text.toString() == name && decoy.text.toString() == "untouched")
                                    }
                                    check((outcome as? UiTypeOutcome.Typed)?.actualText == name) { "Owned type failed: $outcome" }
                                    await("Actual indexed field text missing") {
                                        readBound()?.physical?.elements?.any { it.resourceId == inputId && it.label == name } == true
                                    }
                                    ActionExecutionResult.Success("Owned indexed search text verified", true)
                                }
                                else -> error("Unexpected action")
                            }
                        },
                        approvalAwarePerformer = if (exerciseScoped) {
                            { command, mode, approved ->
                                actualExecutor.executeVerified(command,
                                    confirmed = (mode == ExecutionMode.SILENT && approved))
                            }
                        } else null,
                        customDecider = { modelCalls.incrementAndGet(); error("Model must not run") },
                        settleDelayMs = if (scoped) 1500L else 0L,
                        deterministicSearchEnabled = true,
                        scopedSearchSettlingFactory = if (scoped) {
                            {
                                svc.beginScopedSearchSettling()?.let { actual ->
                                    // Only the test maps its logical WhatsApp planning
                                    // identity to the independently verified owned UI.
                                    object : SearchWindowSettling {
                                        override fun arm(window: IndexedPlanningWindow, maxWaitMs: Long): Boolean {
                                            val bound = checkNotNull(latest)
                                            check(window.packageName == logicalPackage &&
                                                window.windowId == bound.physical.windowId &&
                                                window.orientation == bound.physical.orientation)
                                            scopedArms.incrementAndGet()
                                            return actual.arm(bound.physical, maxWaitMs)
                                        }
                                        override fun isArmed(): Boolean = actual.isArmed()
                                        override fun await(): SearchWindowSettling.Outcome {
                                            scopedAwaitCalls.incrementAndGet()
                                            if (case != "stop_wait") {
                                                return actual.await().also { scopedOutcomes.add(it) }
                                            }
                                            val waitingWorker = Thread.currentThread()
                                            val stopper = Thread {
                                                val deadline = SystemClock.uptimeMillis() + 1000
                                                while (SystemClock.uptimeMillis() < deadline) {
                                                    if (waitingWorker.state == Thread.State.TIMED_WAITING) {
                                                        stopObservedInWait.set(true)
                                                        agent.cancel()
                                                        return@Thread
                                                    }
                                                    SystemClock.sleep(5)
                                                }
                                            }
                                            stopper.start()
                                            return try {
                                                actual.await().also { scopedOutcomes.add(it) }
                                            } finally {
                                                stopper.join(1500)
                                                check(!stopper.isAlive)
                                            }
                                        }
                                        override fun close() = actual.close()
                                    }
                                }
                            }
                        } else null,
                        scopedSearchClickPerformer = if (scoped) {
                            { command, mode, approved, scopedWait, cancelled ->
                                actualExecutor.executeScopedSearchClickVerified(command,
                                    confirmed = (mode == ExecutionMode.SILENT && approved),
                                    scoped = scopedWait, isCancelled = cancelled)
                            }
                        } else null
                    )
                    agent.run(goal) { event ->
                        events.add(event)
                        if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
                        if (case == "stale" && event is AgentTraceEvent.Reasoned && event.command.action == ActionType.UI_CLICK) {
                            val original = checkNotNull(latest).physical.windowId
                            inst.runOnMainSync {
                                dialog = Dialog(launched).apply {
                                    setContentView(TextView(launched).apply { text = "Synthetic replacement window" })
                                    show()
                                }
                            }
                            await("Fixture window did not change") { readBound()?.physical?.windowId?.let { it != original } == true }
                        }
                        if (case == "cancel" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_CLICK) agent.cancel()
                        if (case == "changed_input" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_TYPE) {
                            inst.runOnMainSync { field.setText("$name extra") }
                            await("Fixture text did not change") {
                                readBound()?.physical?.elements?.any { it.resourceId == inputId && it.label == "$name extra" } == true
                            }
                        }
                    }
                    fun redactedFailure() {
                        val terminal = events.lastOrNull()
                        val reason = when (terminal) {
                            is AgentTraceEvent.Finished -> "finished"
                            is AgentTraceEvent.Cancelled -> "cancelled"
                            is AgentTraceEvent.Failed -> when {
                                terminal.message == "Search input or window could not be verified." -> "post_type_observer"
                                terminal.message.startsWith("WhatsApp search action could not be verified") -> "executor_verification"
                                terminal.message.startsWith("Search target changed before dispatch") -> "stale_dispatch"
                                terminal.message.startsWith("Search window changed before the next step") -> "next_step_identity"
                                terminal.message.startsWith("Search field or window could not be verified after settling") -> "post_settle_observer"
                                terminal.message.startsWith("Search window could not be armed") -> "arm_failure"
                                terminal.message.startsWith("WhatsApp search stopped") -> "search_planner"
                                else -> "other_failure"
                            }
                            else -> "other_terminal"
                        }
                        val acted = events.filterIsInstance<AgentTraceEvent.Acted>().joinToString(",") {
                            val category = when {
                                it.result.success -> "verified"
                                it.result.message.startsWith("VerificationFailed:") -> "verification_failed"
                                it.result.message.startsWith("TargetNotFound:") -> "target_not_found"
                                it.result.message.startsWith("Blocked:") -> "blocked"
                                else -> "execution_failed"
                            }
                            "${it.command.action.wireName}:$category"
                        }
                        val observed = latest?.logical
                        val reread = runCatching { readBound()?.logical }.getOrNull()
                        fun hasExactField(value: ScreenObservation?) = value?.exactSearchFieldText == name
                        fun fieldCount(value: ScreenObservation?) = value?.planningWindow?.elements?.count {
                            it.isEditable && WhatsAppSearchPlanner.isSearchFieldId(it.resourceId)
                        } ?: 0
                        val sameObservedWindow = observed?.planningWindow?.let { old ->
                            reread?.planningWindow?.let { fresh ->
                                old.packageName == fresh.packageName && old.windowId == fresh.windowId &&
                                    old.orientation == fresh.orientation
                            }
                        } ?: false
                        val settled = scopedOutcomes.joinToString(",") { "${it.state.name}:${it.acceptedEvents}" }
                        val prior = previousObservation
                        val current = lastObservation
                        val priorPlan = prior?.planningWindow
                        val currentPlan = current?.planningWindow
                        val both = prior != null && current != null && priorPlan != null && currentPlan != null
                        val priorElements = priorPlan?.elements.orEmpty()
                        val currentElements = currentPlan?.elements.orEmpty()
                        val pairIdentity = both && priorPlan?.packageName == currentPlan?.packageName &&
                            priorPlan?.windowId == currentPlan?.windowId && priorPlan?.orientation == currentPlan?.orientation
                        val pairGeometry = both && priorElements.map { it.centerX to it.centerY } ==
                            currentElements.map { it.centerX to it.centerY }
                        val pairRoles = both && priorElements.map {
                            listOf(it.isClickable, it.isEditable, it.isScrollable, it.isCheckable,
                                it.canScrollForward, it.canScrollBackward)
                        } == currentElements.map {
                            listOf(it.isClickable, it.isEditable, it.isScrollable, it.isCheckable,
                                it.canScrollForward, it.canScrollBackward)
                        }
                        val pairIds = both && priorElements.map { it.index to it.resourceId } ==
                            currentElements.map { it.index to it.resourceId }
                        val pairLabels = both && priorElements.map { it.className to it.label } ==
                            currentElements.map { it.className to it.label }
                        val pairSets = both && prior?.indexedTargets == current?.indexedTargets &&
                            prior?.clickableTargets == current?.clickableTargets &&
                            prior?.editableTargets == current?.editableTargets
                        Log.w("OwnedSearchDiag", "pair_present=$both pair_identity=$pairIdentity " +
                            "pair_geometry=$pairGeometry pair_roles=$pairRoles pair_ids=$pairIds pair_labels=$pairLabels " +
                            "pair_sets=$pairSets pair_field_equal=${both && prior?.exactSearchFieldText == current?.exactSearchFieldText} " +
                            "pair_elements_equal=${both && prior?.elements == current?.elements} pair_plan_equal=${both && priorPlan == currentPlan} " +
                            "pair_counts=${priorElements.size}:${currentElements.size} setup_samples=$setupSamples setup_equal=$stableSamples")
                        Log.w("OwnedSearchDiag", "locale=$locale scoped=$scoped case=$case terminal=$reason acted=$acted " +
                            "click=$clickOutcomeCategory type=$typeOutcomeCategory typed_exact=$typeOutcomeExact " +
                            "observed_fields=${fieldCount(observed)} observed_exact=${hasExactField(observed)} " +
                            "reread_fields=${fieldCount(reread)} reread_exact=${hasExactField(reread)} same_window=$sameObservedWindow " +
                            "correct_clicks=${correctClicks.get()} decoy_clicks=${decoyClicks.get()} model_calls=${modelCalls.get()} " +
                            "legacy_waits=${legacyWaitCalls.get()} scope_arms=${scopedArms.get()} scope_waits=${scopedAwaitCalls.get()} settled=$settled " +
                            "field_refresh_attempts=${refreshAttempts.get() - refreshAttemptsBefore} " +
                            "field_refresh_successes=${refreshSuccesses.get() - refreshSuccessesBefore}")
                    }
                    try {
                        check(modelCalls.get() == 0 && decoyClicks.get() == 0)
                        when (case) {
                            "success" -> {
                                check(actions == listOf(ActionType.UI_CLICK, ActionType.UI_TYPE))
                                val finished = events.lastOrNull() as? AgentTraceEvent.Finished
                                    ?: error("Expected verified completion; redacted fixture diagnostics follow")
                                check(finished.source == AgentCompletionSource.SEARCH_ENTERED && finished.summary == name)
                                check(refreshSuccesses.get() > refreshSuccessesBefore)
                                if (scoped) {
                                    val outcome = scopedOutcomes.single()
                                    check(scopedArms.get() == 1 &&
                                        outcome.state == SearchWindowSettling.State.SETTLED &&
                                        outcome.acceptedEvents > 0)
                                    mark("scoped_${locale}_real_service_event_two_steps")
                                } else mark("${locale}_two_real_indexed_steps_zero_model_calls")
                            }
                            "stale" -> {
                                check(actions.isEmpty() && correctClicks.get() == 0 && events.last() is AgentTraceEvent.Failed)
                                inst.runOnMainSync { dialog?.dismiss(); dialog = null }
                                if (scoped) {
                                    check(scopedArms.get() == 0 && scopedOutcomes.isEmpty())
                                    mark("scoped_${locale}_stale_window_blocks_dispatch")
                                } else mark("${locale}_stale_window_blocks_dispatch")
                            }
                            "cancel" -> {
                                check(actions == listOf(ActionType.UI_CLICK) && events.last() is AgentTraceEvent.Cancelled)
                                inst.runOnMainSync { check(field.text.isEmpty() && decoy.text.toString() == "untouched") }
                                if (scoped) {
                                    check(scopedArms.get() == 1 &&
                                        scopedOutcomes.single().state == SearchWindowSettling.State.SETTLED)
                                    mark("scoped_${locale}_stop_releases_before_type")
                                } else mark("${locale}_stop_after_click_prevents_type")
                            }
                            "changed_input" -> {
                                check(actions == listOf(ActionType.UI_CLICK, ActionType.UI_TYPE) && events.last() is AgentTraceEvent.Failed)
                                check(refreshSuccesses.get() > refreshSuccessesBefore)
                                if (scoped) {
                                    check(scopedArms.get() == 1 &&
                                        scopedOutcomes.single().state == SearchWindowSettling.State.SETTLED)
                                    mark("scoped_${locale}_changed_query_prevents_success_claim")
                                } else mark("${locale}_changed_query_prevents_success_claim")
                            }
                            "post_click_stale", "post_settle_stale" -> {
                                check(actions == listOf(ActionType.UI_CLICK) && correctClicks.get() == 1 &&
                                    events.last() is AgentTraceEvent.Failed && scopedArms.get() == 1)
                                if (case == "post_click_stale") {
                                    check(scopedOutcomes.single().state != SearchWindowSettling.State.SETTLED)
                                } else {
                                    check(scopedOutcomes.single().state == SearchWindowSettling.State.SETTLED &&
                                        postSettleReads == 2)
                                }
                                inst.runOnMainSync { dialog?.dismiss(); dialog = null }
                                mark("scoped_${locale}_${case}_replacement_blocks_type")
                            }
                            "unchanged_click" -> {
                                check(actions == listOf(ActionType.UI_CLICK) && correctClicks.get() == 1 &&
                                    events.last() is AgentTraceEvent.Failed && scopedArms.get() == 1 &&
                                    scopedOutcomes.single().state == SearchWindowSettling.State.SETTLED)
                                check(events.filterIsInstance<AgentTraceEvent.Acted>().single().result.success.not())
                                mark("scoped_${locale}_unchanged_signature_rejected")
                            }
                            "stop_wait" -> {
                                check(stopObservedInWait.get() && actions == listOf(ActionType.UI_CLICK) &&
                                    events.last() is AgentTraceEvent.Cancelled && scopedArms.get() == 1 &&
                                    scopedOutcomes.single().state != SearchWindowSettling.State.SETTLED)
                                inst.runOnMainSync { check(field.text.isEmpty() && decoy.text.toString() == "untouched") }
                                mark("scoped_${locale}_stop_during_executor_wait_blocks_type")
                            }
                        }
                        if (exerciseScoped) {
                            if (scoped) {
                                check(legacyWaitCalls.get() == 0)
                                check(scopedAwaitCalls.get() == (if (case == "stale") 0 else 1))
                            } else {
                                check(legacyWaitCalls.get() == (if (case == "stale") 0 else 1))
                                check(scopedAwaitCalls.get() == 0)
                            }
                        }
                        if (scoped) {
                            // The actual service must be available for another
                            // explicitly started owner after every terminal path.
                            checkNotNull(svc.beginScopedSearchSettling()).close()
                        }
                    } catch (failure: IllegalStateException) {
                        redactedFailure()
                        throw failure
                    }
                }
                }

                // A real actionable parent without its own text must retain the
                // child's planning label. A changed child must not replay the old index.
                val foldedClicks = AtomicInteger()
                lateinit var child: TextView
                inst.runOnMainSync {
                    val container = LinearLayout(launched).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutDirection = if (arabic) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    }
                    child = TextView(launched).apply {
                        text = searchLabel
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    }
                    val parent = LinearLayout(launched).apply {
                        id = R.id.qa_semantic_search
                        orientation = LinearLayout.VERTICAL
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                        setOnClickListener { foldedClicks.incrementAndGet() }
                        addView(child, LinearLayout.LayoutParams(-1, 120))
                    }
                    container.addView(parent)
                    launched.setContentView(container)
                }
                fun foldedPlan(expected: String): IndexedPlanningWindow? {
                    var plan: IndexedPlanningWindow? = null
                    inst.runOnMainSync {
                        val root = svc.rootInActiveWindow ?: return@runOnMainSync
                        if (root.packageName?.toString() != ctx.packageName) return@runOnMainSync
                        val parent = root.findAccessibilityNodeInfosByViewId(searchId).singleOrNull() ?: return@runOnMainSync
                        val labelNode = parent.getChild(0) ?: return@runOnMainSync
                        if (labelNode.text?.toString() != expected || !parent.isClickable ||
                            labelNode.isClickable || labelNode.isEditable || labelNode.isCheckable || labelNode.isScrollable)
                            return@runOnMainSync
                        fun snapshot(n: AccessibilityNodeInfo, id: Int, ancestor: Int): UiNodeSnapshot {
                            val bounds = Rect().also { n.getBoundsInScreen(it) }
                            return UiNodeSnapshot(id, ancestor, n.className?.toString().orEmpty(),
                                n.text?.toString().orEmpty(), n.contentDescription?.toString().orEmpty(),
                                n.viewIdResourceName.orEmpty(), bounds.left, bounds.top, bounds.right, bounds.bottom,
                                n.isVisibleToUser, n.isClickable, n.isEditable, n.isScrollable, n.isCheckable)
                        }
                        val compressed = TreeCompressor.compress(listOf(snapshot(parent, 1, -1), snapshot(labelNode, 2, 1)))
                        val element = compressed.singleOrNull { it.resourceId == searchId } ?: return@runOnMainSync
                        if (element.label != expected) return@runOnMainSync
                        val candidate = IndexedPlanningWindow(ctx.packageName, root.windowId,
                            launched.resources.configuration.orientation, listOf(element))
                        // Read the actual node against the shared folding boundary.
                        // This isolates the relative fold rule without relying on the OS's tree shape.
                        check(IndexedDispatchLabel.read(parent, candidate, 39) == expected)
                        check(IndexedDispatchLabel.read(parent, candidate, 40) ==
                            TreeCompressor.ownLabel(parent.text?.toString().orEmpty(),
                                parent.contentDescription?.toString().orEmpty()))
                        plan = candidate
                    }
                    return plan
                }
                await("Folded child was not exposed by the fixture") { foldedPlan(searchLabel) != null }
                val stalePlan = checkNotNull(foldedPlan(searchLabel))
                val changedLabel = if (arabic) "بحث جديد" else "New search"
                inst.runOnMainSync { child.text = changedLabel }
                await("Changed folded label not visible") { foldedPlan(changedLabel) != null }
                inst.runOnMainSync {
                    val root = checkNotNull(svc.rootInActiveWindow)
                    val stale = IndexedClickTarget.click(root, stalePlan, stalePlan.elements.single().index,
                        { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                    check(stale !is UiClickOutcome.Dispatched && foldedClicks.get() == 0)
                }
                val newPlan = checkNotNull(foldedPlan(changedLabel))
                inst.runOnMainSync {
                    val root = checkNotNull(svc.rootInActiveWindow)
                    val fresh = IndexedClickTarget.click(root, newPlan, newPlan.elements.single().index,
                        { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                    check(fresh is UiClickOutcome.Dispatched)
                }
                await("Folded indexed click not dispatched to parent") { foldedClicks.get() == 1 }
                mark("${locale}_folded_parent_revalidated")
                if (!arabic) {
                    val boundaryClicks = AtomicInteger()
                    lateinit var boundaryField: EditText
                    lateinit var boundaryHolder: LinearLayout

                    fun installBoundary(wrappers: Int) {
                        inst.runOnMainSync {
                            val outer = LinearLayout(launched).apply {
                                orientation = LinearLayout.VERTICAL
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            }
                            var holder = outer
                            repeat(wrappers) {
                                val next = LinearLayout(launched).apply {
                                    orientation = LinearLayout.VERTICAL
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                }
                                holder.addView(next, LinearLayout.LayoutParams(-1, -2))
                                holder = next
                            }
                            boundaryHolder = holder
                            holder.addView(Button(launched).apply {
                                id = R.id.qa_semantic_search
                                text = "Boundary action"
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                setOnClickListener { boundaryClicks.incrementAndGet() }
                            })
                            boundaryField = EditText(launched).apply {
                                id = R.id.qa_semantic_input
                                setText("initial")
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            }
                            holder.addView(boundaryField)
                            launched.setContentView(outer)
                        }
                    }

                    fun depthOf(root: AccessibilityNodeInfo, resource: String): Int? {
                        fun walk(node: AccessibilityNodeInfo?, depth: Int): Int? {
                            if (node == null || depth > 60) return null
                            if (node.viewIdResourceName == resource) return depth
                            for (i in 0 until node.childCount) {
                                walk(node.getChild(i), depth + 1)?.let { return it }
                            }
                            return null
                        }
                        return walk(root, 0)
                    }

                    fun boundaryPlan(): IndexedPlanningWindow? {
                        var plan: IndexedPlanningWindow? = null
                        inst.runOnMainSync {
                            val root = svc.rootInActiveWindow ?: return@runOnMainSync
                            if (root.packageName?.toString() != ctx.packageName) return@runOnMainSync
                            val nodes = listOf(searchId, inputId).mapIndexed { index, id ->
                                val n = root.findAccessibilityNodeInfosByViewId(id).singleOrNull()
                                    ?: return@runOnMainSync
                                val b = Rect().also { n.getBoundsInScreen(it) }
                                UiNodeSnapshot(index + 1, className = n.className?.toString().orEmpty(),
                                    text = n.text?.toString().orEmpty(), contentDescription = n.contentDescription?.toString().orEmpty(),
                                    resourceId = id, left = b.left, top = b.top, right = b.right, bottom = b.bottom,
                                    isVisible = n.isVisibleToUser, isClickable = n.isClickable, isEditable = n.isEditable)
                            }
                            if (nodes.any { !it.isVisible || it.width <= 0 || it.height <= 0 }) return@runOnMainSync
                            plan = IndexedPlanningWindow(ctx.packageName, root.windowId,
                                launched.resources.configuration.orientation, TreeCompressor.compress(nodes))
                        }
                        return plan
                    }
                    installBoundary(0)
                    await("Boundary controls not exposed") { boundaryPlan()?.elements?.size == 2 }
                    var initialDepth = -1
                    inst.runOnMainSync {
                        initialDepth = checkNotNull(depthOf(checkNotNull(svc.rootInActiveWindow), searchId))
                    }
                    installBoundary(IndexedTreeLimits.MAX_DEPTH - initialDepth)
                    await("Near-limit controls not exposed") {
                        var valid = false
                        inst.runOnMainSync {
                            val root = svc.rootInActiveWindow
                            valid = root != null && depthOf(root, searchId) == IndexedTreeLimits.MAX_DEPTH &&
                                depthOf(root, inputId) == IndexedTreeLimits.MAX_DEPTH
                        }
                        valid && boundaryPlan()?.elements?.size == 2
                    }
                    val boundary = checkNotNull(boundaryPlan())
                    fun index(id: String) = boundary.elements.single { it.resourceId == id }.index
                    inst.runOnMainSync {
                        // A window that disappears after the fresh scan must not dispatch.
                        val root = checkNotNull(svc.rootInActiveWindow)
                        var clickReads = 0
                        val switchedClick = IndexedClickTarget.click(root, boundary, index(searchId),
                            { if (clickReads++ == 0) svc.rootInActiveWindow else null },
                            { launched.resources.configuration.orientation })
                        check(clickReads >= 2 && switchedClick !is UiClickOutcome.Dispatched)
                        var inputReads = 0
                        val switchedInput = IndexedInputTarget.type(root, boundary, index(inputId), "must not type", false,
                            { if (inputReads++ == 0) svc.rootInActiveWindow else null },
                            { launched.resources.configuration.orientation })
                        check(inputReads >= 2 && switchedInput !is UiTypeOutcome.Typed)
                        check(boundaryClicks.get() == 0 && boundaryField.text.toString() == "initial")
                        mark("window_switch_after_rescan_rejected")
                        // Both targets are valid at the exact absolute limit while the tree is complete.
                        check(IndexedClickTarget.click(root, boundary, index(searchId),
                            { svc.rootInActiveWindow }, { launched.resources.configuration.orientation }) is UiClickOutcome.Dispatched)
                        check(IndexedInputTarget.type(root, boundary, index(inputId), "boundary text", false,
                            { svc.rootInActiveWindow }, { launched.resources.configuration.orientation }) is UiTypeOutcome.Typed)
                        check(boundaryField.text.toString() == "boundary text")
                    }
                    await("Boundary click not dispatched") { boundaryClicks.get() == 1 }
                    inst.runOnMainSync {
                        val extra = LinearLayout(launched).apply {
                            orientation = LinearLayout.VERTICAL
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            addView(TextView(launched).apply {
                                id = R.id.qa_semantic_duplicate
                                text = "Beyond the planning boundary"
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                            })
                        }
                        boundaryHolder.addView(extra)
                    }
                    await("Beyond-limit child not exposed") {
                        var visible = false
                        inst.runOnMainSync {
                            val root = svc.rootInActiveWindow
                            visible = root != null && depthOf(root, decoyId) == IndexedTreeLimits.MAX_DEPTH + 1
                        }
                        visible
                    }
                    val partial = checkNotNull(boundaryPlan())
                    inst.runOnMainSync {
                        val root = checkNotNull(svc.rootInActiveWindow)
                        val click = IndexedClickTarget.click(root, partial, partial.elements.single { it.resourceId == searchId }.index,
                            { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                        val input = IndexedInputTarget.type(root, partial, partial.elements.single { it.resourceId == inputId }.index,
                            "must not type", false, { svc.rootInActiveWindow }, { launched.resources.configuration.orientation })
                        check(click !is UiClickOutcome.Dispatched && input !is UiTypeOutcome.Typed)
                        check(boundaryClicks.get() == 1 && boundaryField.text.toString() == "boundary text")
                    }
                    mark("depth_boundary_click_and_input_verified")
                }
            }
            check(connectivity.activeNetwork == null)
            if (exerciseScoped) mark("actual_executor_single_wait_comparison")
            mark("owned_only_offline_no_model_callback")
        } finally {
            inst.runOnMainSync { dialog?.dismiss(); activity?.finish() }
            if (changed) {
                if (oldServices in listOf("", "null")) shell("settings delete secure enabled_accessibility_services") else shell("settings put secure enabled_accessibility_services $oldServices")
                if (oldEnabled in listOf("", "null")) shell("settings delete secure accessibility_enabled") else shell("settings put secure accessibility_enabled $oldEnabled")
            }
        }
    }
}
