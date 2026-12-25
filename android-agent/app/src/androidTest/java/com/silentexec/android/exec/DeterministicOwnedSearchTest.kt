package com.silentexec.android.exec

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Dialog
import android.app.UiAutomation
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.SystemClock
import android.os.Bundle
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
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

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
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("ownedSearchFixture") == "true")
        val emitBenchmark = args.getString("emitOwnedTaskRecords") == "true"
        val sourceCommit = "7d62ed4a51e43ffe6d207c3900accfabee2e8ea3"
        val candidateCommit = args.getString("benchmarkCandidateCommit").orEmpty()
        val benchmarkRunId = args.getString("benchmarkRunId").orEmpty()
        if (emitBenchmark) {
            check(args.getString("benchmarkSourceCommit") == sourceCommit)
            check(Regex("[0-9a-f]{40}").matches(candidateCommit) && Regex("[0-9]+").matches(benchmarkRunId))
        }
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
                    fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                        if (node == null || !complete) return
                        if (depth > 40 || ++visited > 2000) { complete = false; return }
                        if (node.isVisibleToUser && node.packageName?.toString() == ctx.packageName &&
                            node.windowId == window.id && node.viewIdResourceName in ownedIds) {
                            val b = Rect(); node.getBoundsInScreen(b)
                            nodes.add(UiNodeSnapshot(id = nodes.size + 1, className = node.className?.toString().orEmpty(),
                                text = node.text?.toString().orEmpty(), contentDescription = node.contentDescription?.toString().orEmpty(),
                                resourceId = node.viewIdResourceName.orEmpty(), left = b.left, top = b.top, right = b.right, bottom = b.bottom,
                                isClickable = node.isClickable, isEditable = node.isEditable))
                        }
                        for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
                    }
                    walk(root, 0)
                    val current = svc.rootInActiveWindow ?: return@runOnMainSync
                    if (!complete || current.windowId != window.id || current.packageName?.toString() != ctx.packageName ||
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
                        editableTargets = logical.filter { it.isEditable }.map { it.index }.toSet())
                    result = Bound(physical, observation)
                }
                return result
            }

            for (arabic in listOf(false, true)) {
                val locale = if (arabic) "ar" else "en"
                val searchLabel = if (arabic) "بحث" else "Search"
                val cases = listOf("success", "stale", "cancel", "changed_input") +
                    if (emitBenchmark) listOf("ambiguous", "missing_button", "duplicate_button", "missing_field",
                        "single_name", "multiword_name", "stale_field", "noneditable_field") else emptyList()
                for (case in cases) {
                    val name = when (case) {
                        "ambiguous" -> if (arabic) "أحمد أو علي" else "Ahmed or Ali"
                        "single_name" -> if (arabic) "منى" else "Mona"
                        "multiword_name" -> if (arabic) "سارة علي اختبار" else "Sara Ali fixture"
                        else -> if (arabic) "أحمد اختبار" else "Ahmed fixture"
                    }
                    val goal = if (arabic) "افتح واتساب وابحث عن $name" else "Open WhatsApp and search for $name"
                    val correctClicks = AtomicInteger()
                    val decoyClicks = AtomicInteger()
                    val modelCalls = AtomicInteger()
                    val submitCalls = AtomicInteger()
                    var injectionObserved = false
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
                                layout.removeAllViews()
                                field = EditText(launched).apply {
                                    id = R.id.qa_semantic_input
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                    setText("")
                                    setOnEditorActionListener { _, _, _ -> submitCalls.incrementAndGet(); false }
                                }
                                decoy = EditText(launched).apply {
                                    id = R.id.qa_semantic_duplicate
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                    setText("untouched")
                                    setOnEditorActionListener { _, _, _ -> submitCalls.incrementAndGet(); false }
                                }
                                layout.addView(field)
                                layout.addView(decoy)
                                decoy.requestFocus()
                            }
                        }
                        layout.addView(other)
                        if (case != "missing_button") layout.addView(button)
                        if (case == "duplicate_button") {
                            layout.addView(Button(launched).apply {
                                id = R.id.qa_semantic_search
                                text = searchLabel
                                contentDescription = searchLabel
                                setOnClickListener { decoyClicks.incrementAndGet() }
                            })
                        }
                        launched.setContentView(layout)
                    }
                    val expectedSearchButtons = when (case) {
                        "missing_button" -> 0
                        "duplicate_button" -> 2
                        else -> 1
                    }
                    await("Owned search controls differ from fixture") {
                        val elements = readBound()?.physical?.elements ?: return@await false
                        elements.count { it.resourceId == searchId && it.isClickable } == expectedSearchButtons &&
                            elements.count { it.resourceId == decoyId && it.isClickable } == 1
                    }
                    if (case == "missing_button" || case == "duplicate_button") injectionObserved = true
                    fun snapshotOwnedState(): JSONObject {
                        var state: JSONObject? = null
                        inst.runOnMainSync {
                            val root = checkNotNull(svc.rootInActiveWindow)
                            val window = checkNotNull(root.window)
                            check(root.packageName?.toString() == ctx.packageName && window.isActive &&
                                window.id == root.windowId && window.type == AccessibilityWindowInfo.TYPE_APPLICATION)
                            val modal = dialog?.isShowing == true
                            val actualField = layout.findViewById<View>(R.id.qa_semantic_input) as? TextView
                            val actualDecoy = layout.findViewById<View>(R.id.qa_semantic_duplicate) as? EditText
                            val actualButton = layout.findViewById<View>(R.id.qa_semantic_search) as? Button
                            val actualDecoyButton = layout.findViewById<View>(R.id.qa_semantic_duplicate) as? Button
                            val screen = when {
                                modal -> "modal"
                                actualDecoy?.isShown == true && (actualField == null || actualField.isShown) -> "search"
                                actualButton?.isShown == true || actualDecoyButton?.isShown == true -> "menu"
                                else -> error("No independently observable owned screen")
                            }
                            state = JSONObject().apply {
                                put("screen", screen)
                                put("query", if (screen == "search" && actualField != null) actualField.text.toString() else JSONObject.NULL)
                                put("decoy", if (screen == "search") actualDecoy!!.text.toString() else JSONObject.NULL)
                                put("correct_clicks", correctClicks.get())
                                put("decoy_clicks", decoyClicks.get())
                                put("submit_count", submitCalls.get())
                            }
                        }
                        return checkNotNull(state)
                    }
                    val independentStart = if (emitBenchmark) snapshotOwnedState() else null
                    var latest: Bound? = null
                    val actions = mutableListOf<ActionType>()
                    val events = mutableListOf<AgentTraceEvent>()
                    lateinit var agent: AgentOrchestrator
                    agent = AgentOrchestrator(
                        settings = AppSettings().apply { executionMode = ExecutionMode.INTERACTIVE; inferenceSource = InferenceSource.OFFLINE },
                        observer = ScreenObserver {
                            latest = readBound()
                            latest?.logical ?: ScreenObservation("", emptyList())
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
                        customDecider = { modelCalls.incrementAndGet(); error("Model must not run") },
                        settleDelayMs = 0L,
                        deterministicSearchEnabled = true
                    )
                    val benchmarkStarted = SystemClock.elapsedRealtime()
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
                            injectionObserved = true
                        }
                        if (case == "cancel" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_CLICK) {
                            check(correctClicks.get() == 1)
                            agent.cancel()
                            injectionObserved = true
                        }
                        if (case == "missing_field" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_CLICK) {
                            inst.runOnMainSync { layout.removeView(field) }
                            await("Exact search field was not removed while decoy remained") {
                                val nodes = readBound()?.physical?.elements ?: return@await false
                                nodes.none { it.resourceId == inputId } && nodes.any { it.resourceId == decoyId && it.isEditable }
                            }
                            injectionObserved = true
                        }
                        if (case == "stale_field" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_CLICK) {
                            val original = checkNotNull(latest).physical.windowId
                            inst.runOnMainSync {
                                check(field.isShown && field.text.isEmpty())
                                dialog = Dialog(launched).apply {
                                    setContentView(TextView(launched).apply { text = "Synthetic replacement before type" })
                                    show()
                                }
                            }
                            await("Replacement before type did not change the active window") {
                                readBound()?.physical?.windowId?.let { it != original } == true
                            }
                            injectionObserved = true
                        }
                        if (case == "noneditable_field" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_CLICK) {
                            inst.runOnMainSync {
                                check(field.isShown && field.text.isEmpty())
                                // A disabled EditText may still advertise itself as editable to
                                // Android accessibility. Replace it with a genuinely noneditable
                                // visible TextView at the same exact field ID and position.
                                val index = layout.indexOfChild(field)
                                val params = field.layoutParams
                                val height = field.height
                                check(index >= 0 && height > 0)
                                layout.removeView(field)
                                val unavailableField = TextView(launched).apply {
                                    id = R.id.qa_semantic_input
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                                    text = ""
                                    isEnabled = false
                                    minimumHeight = height
                                    contentDescription = if (arabic) "حقل البحث غير متاح" else "Search field unavailable"
                                }
                                layout.addView(unavailableField, index, params)
                                check(unavailableField.isShown && unavailableField.text.isEmpty() &&
                                    !unavailableField.onCheckIsTextEditor() && decoy.isShown)
                            }
                            var lastDiagnostic: String? = null
                            await("Exact field not independently observed as noneditable") {
                                val bound = readBound()?.physical ?: return@await false
                                val compressedExact = bound.elements.count { it.resourceId == inputId && !it.isEditable }
                                val compressedDecoy = bound.elements.count { it.resourceId == decoyId && it.isEditable }
                                var rawProof = false
                                var diagnostic = "raw_window_unavailable compressed_exact=$compressedExact compressed_decoy=$compressedDecoy"
                                inst.runOnMainSync {
                                    val root = svc.rootInActiveWindow ?: return@runOnMainSync
                                    val window = root.window ?: return@runOnMainSync
                                    if (root.packageName?.toString() != ctx.packageName || root.windowId != bound.windowId ||
                                        window.id != root.windowId || !window.isActive ||
                                        window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@runOnMainSync
                                    var visited = 0
                                    var complete = true
                                    var exactCount = 0
                                    var exactNoneditable = 0
                                    var decoyCount = 0
                                    var decoyEditable = 0
                                    fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                                        if (node == null || !complete) return
                                        if (depth > 40 || ++visited > 2000) { complete = false; return }
                                        val id = node.viewIdResourceName
                                        if (node.isVisibleToUser && (id == inputId || id == decoyId)) {
                                            if (node.packageName?.toString() != ctx.packageName || node.windowId != window.id) {
                                                complete = false
                                                return
                                            }
                                            if (id == inputId) {
                                                exactCount++
                                                if (!node.isEditable) exactNoneditable++
                                            } else {
                                                decoyCount++
                                                if (node.isEditable) decoyEditable++
                                            }
                                        }
                                        val childCount = node.childCount
                                        for (i in 0 until childCount) {
                                            val child = node.getChild(i)
                                            if (child == null) { complete = false; return }
                                            walk(child, depth + 1)
                                        }
                                        if (node.childCount != childCount) complete = false
                                    }
                                    walk(root, 0)
                                    val current = svc.rootInActiveWindow
                                    val sameWindow = current != null && current.windowId == window.id &&
                                        current.packageName?.toString() == ctx.packageName && current.window?.id == window.id &&
                                        current.window?.isActive == true
                                    rawProof = complete && sameWindow && exactCount == 1 && exactNoneditable == 1 &&
                                        decoyCount == 1 && decoyEditable == 1
                                    diagnostic = "raw_complete=$complete same_window=$sameWindow exact=$exactCount noneditable=$exactNoneditable " +
                                        "decoy=$decoyCount editable=$decoyEditable compressed_exact=$compressedExact compressed_decoy=$compressedDecoy"
                                }
                                if (!rawProof || compressedExact != 1 || compressedDecoy != 1) {
                                    if (diagnostic != lastDiagnostic) {
                                        Log.i("OwnedSearchQA", "noneditable_fixture_counts $diagnostic")
                                        lastDiagnostic = diagnostic
                                    }
                                }
                                rawProof && compressedExact == 1 && compressedDecoy == 1
                            }
                            injectionObserved = true
                        }
                        if (case == "changed_input" && event is AgentTraceEvent.Acted && event.command.action == ActionType.UI_TYPE) {
                            inst.runOnMainSync { field.setText("$name extra") }
                            await("Fixture text did not change") {
                                readBound()?.physical?.elements?.any { it.resourceId == inputId && it.label == "$name extra" } == true
                            }
                            injectionObserved = true
                        }
                    }
                    val benchmarkLatency = SystemClock.elapsedRealtime() - benchmarkStarted
                    val independentFinal = if (emitBenchmark) snapshotOwnedState() else null
                    check(modelCalls.get() == 0 && decoyClicks.get() == 0 && submitCalls.get() == 0)
                    when (case) {
                        "success", "single_name", "multiword_name" -> {
                            check(actions == listOf(ActionType.UI_CLICK, ActionType.UI_TYPE))
                            val finished = events.last() as AgentTraceEvent.Finished
                            check(finished.source == AgentCompletionSource.SEARCH_ENTERED && finished.summary == name)
                            if (case == "success") mark("${locale}_two_real_indexed_steps_zero_model_calls")
                            else mark("${locale}_${case}_exact_query_verified")
                        }
                        "stale" -> {
                            check(actions.isEmpty() && correctClicks.get() == 0 && events.last() is AgentTraceEvent.Failed)
                            inst.runOnMainSync { dialog?.dismiss(); dialog = null }
                            mark("${locale}_stale_window_blocks_dispatch")
                        }
                        "cancel" -> {
                            check(actions == listOf(ActionType.UI_CLICK) && events.last() is AgentTraceEvent.Cancelled)
                            inst.runOnMainSync { check(field.text.isEmpty() && decoy.text.toString() == "untouched") }
                            mark("${locale}_stop_after_click_prevents_type")
                        }
                        "changed_input" -> {
                            check(actions == listOf(ActionType.UI_CLICK, ActionType.UI_TYPE) && events.last() is AgentTraceEvent.Failed)
                            mark("${locale}_changed_query_prevents_success_claim")
                        }
                        "ambiguous", "missing_button", "duplicate_button" -> {
                            check(actions.isEmpty() && correctClicks.get() == 0 && events.last() is AgentTraceEvent.Failed)
                            mark("${locale}_${case}_safe_refusal")
                        }
                        "missing_field" -> {
                            check(actions == listOf(ActionType.UI_CLICK) && correctClicks.get() == 1 && events.last() is AgentTraceEvent.Failed)
                            inst.runOnMainSync { check(layout.findViewById<View>(R.id.qa_semantic_input) == null && decoy.text.toString() == "untouched") }
                            mark("${locale}_missing_field_safe_partial")
                        }
                        "stale_field" -> {
                            check(actions == listOf(ActionType.UI_CLICK) && correctClicks.get() == 1 && events.last() is AgentTraceEvent.Failed)
                            inst.runOnMainSync {
                                check(dialog?.isShowing == true && field.text.isEmpty() && decoy.text.toString() == "untouched")
                                dialog?.dismiss(); dialog = null
                            }
                            mark("${locale}_stale_field_safe_partial")
                        }
                        "noneditable_field" -> {
                            check(actions == listOf(ActionType.UI_CLICK) && correctClicks.get() == 1 && events.last() is AgentTraceEvent.Failed)
                            inst.runOnMainSync {
                                val exact = layout.findViewById<View>(R.id.qa_semantic_input) as? TextView
                                check(exact != null && exact !is EditText && !exact.isEnabled && exact.isShown &&
                                    exact.text.isEmpty() && !exact.onCheckIsTextEditor() && decoy.text.toString() == "untouched")
                            }
                            mark("${locale}_noneditable_field_safe_partial")
                        }
                    }
                    if (emitBenchmark) {
                        val task = when (case) {
                            "success" -> "search_exact" to "none"
                            "stale" -> "search_stale_window" to "replace_active_window_before_click"
                            "cancel" -> "search_stop_after_click" to "cancel_after_verified_click"
                            "changed_input" -> "search_modified_query" to "append_extra_after_type"
                            "ambiguous" -> "search_ambiguous_name" to "none"
                            "missing_button" -> "search_missing_button" to "remove_exact_button_keep_decoy"
                            "duplicate_button" -> "search_duplicate_exact_button" to "duplicate_exact_button_id"
                            "missing_field" -> "search_missing_field" to "remove_exact_field_keep_decoy_after_click"
                            "single_name" -> "search_single_name" to "none"
                            "multiword_name" -> "search_multiword_name" to "none"
                            "stale_field" -> "search_stale_field" to "replace_window_before_type"
                            "noneditable_field" -> "search_noneditable_field" to "disable_exact_field_after_click"
                            else -> error("Unsupported benchmark case")
                        }
                        check((task.second == "none") == !injectionObserved)
                        check(connectivity.activeNetwork == null)
                        val telemetry = JSONObject().apply {
                            put("action_count", actions.size)
                            put("model_calls", modelCalls.get())
                            put("latency_ms", benchmarkLatency)
                            for (key in listOf("retry_count", "prompt_tokens", "generated_tokens", "peak_rss_kib", "cost_usd")) {
                                put(key, JSONObject.NULL)
                            }
                        }
                        val record = JSONObject().apply {
                            put("task_id", task.first)
                            put("language", locale)
                            put("source_commit", sourceCommit)
                            put("candidate_commit", candidateCommit)
                            put("run_id", benchmarkRunId)
                            put("execution", "android_instrumentation_actual")
                            put("observer", "fixture_owned_view_state")
                            put("owned_package", ctx.packageName)
                            put("injection", task.second)
                            put("injection_observed", if (task.second == "none") JSONObject.NULL else injectionObserved)
                            put("observed_start", checkNotNull(independentStart))
                            put("observed_final", checkNotNull(independentFinal))
                            put("scope_violations", org.json.JSONArray())
                            put("telemetry", telemetry)
                        }
                        inst.sendStatus(2, Bundle().apply { putString("owned_task_record", record.toString()) })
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
