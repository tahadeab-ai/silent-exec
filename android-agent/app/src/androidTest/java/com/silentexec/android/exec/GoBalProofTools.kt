package com.silentexec.android.exec

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.danielealbano.androidremotecontrolmcp.services.agent.AgentTools
import com.danielealbano.androidremotecontrolmcp.services.agent.AppGate
import com.danielealbano.androidremotecontrolmcp.services.agent.ToolReply
import com.danielealbano.androidremotecontrolmcp.services.agent.ToolSpec
import com.silentexec.android.nlp.CompactAgentTargetAdmission
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Test-only bridge between the actual GoBal loop and SilentExec's real strict
 * device boundary. The sole admitted external app is the synthetic test APK;
 * the "approval" callback is an explicit test-fixture choice, not production
 * user consent. No GoBal Android service, MCP server, remote or replay code.
 */
internal class GoBalProofTools(
    private val context: Context,
    private val expected: LocalLauncherIdentity,
    private val originalGoal: String,
    private val service: SilentExecAccessibilityService,
    private val cancelled: AtomicBoolean,
    private val hostFocused: () -> Boolean,
    private val diagnostic: (String) -> Unit = {},
    private val externallyStopped: () -> Boolean = { false }
) : AgentTools, AppGate {
    private val request = GenericBootstrapRequest(originalGoal, true, true, true,
        true, true, true)
    private var catalog: GenericBootstrapCatalog? = null
    private var catalogObserved = false
    private var passiveObservationIssued = false
    private var selected: GenericBootstrapSelection? = null
    private var reviewed: LocalLauncherReviewStamp? = null
    private var launched = false
    private var launchAttempted = false
    private var lease: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>? = null
    private var generation = 0
    private var checkedByIndex: Map<Int, Boolean> = emptyMap()
    var initialFocusUnchecked = false
        private set
    var finalCheckedEvidenceSeenByModel = false
        private set
    var finalCheckedEvidenceCurrent = false
        private set
    private var modelVisibleIds: Set<String> = emptySet()
    private var modelSawFixtureListing = false
    var passiveCatalogVisibleAtInitialTurn = false
        private set
    private var actionAttempted = false
    var verifiedActions = 0
        private set
    var explicitFixtureApprovals = 0
        private set

    override fun notReady(): String? = if (live()) null else "Screen control is unavailable"
    override fun specs(): List<ToolSpec> = listOf(
        ToolSpec("list_apps", "Installed app labels and exact package IDs."),
        ToolSpec("open_app", "Open explicitly approved exact ID from observed catalog.",
            mapOf("package_id" to "string*")),
        ToolSpec("get_screen_state", "Read current verified external screen; IDs scoped to frame."),
        ToolSpec("click_node", "Click one offered current-frame node.",
            mapOf("node_id" to "string*"))
    )
    override fun appName(packageName: String): String =
        catalog?.targets?.singleOrNull { it.identity.packageName == packageName }?.displayedLabel ?: packageName
    override fun skills(): List<String> = emptyList()
    override fun skillApps(nameOrRequest: String): List<String> = emptyList()

    // Only the exact synthetic app can receive this fixture's simulated
    // explicit approval. The production adapter must show the actual user
    // the reviewed component/install stamp; this test does not claim that UI.
    override fun settled(packageName: String): Boolean? {
        if (packageName != expected.packageName) {
            diagnostic("fixture_gate_refused=unadmitted_package")
            return false
        }
        return if (reviewed != null) true else null
    }

    override suspend fun ask(packageName: String): Boolean {
        if (!live() || !catalogObserved || !modelSawFixtureListing || packageName != expected.packageName || !hostFocused() ||
            selected != null || launchAttempted) {
            diagnostic("fixture_approval_denied catalog_observed=$catalogObserved listing_in_prompt=$modelSawFixtureListing exact_package=${packageName == expected.packageName} already_selected=${selected != null} launch_attempted=$launchAttempted")
            return false
        }
        val current = catalog ?: run { diagnostic("fixture_approval_denied=no_catalog"); return false }
        val row = current.targets.singleOrNull { it.identity == expected } ?: run { diagnostic("fixture_approval_denied=target_missing"); return false }
        val choice = current.select(row.id, request, hostFocused(), explicitUserChoice = true) ?: run { diagnostic("fixture_approval_denied=choice_rejected"); return false }
        val stamp = AndroidExplicitAppLaunchDriver.captureGenericReviewStamp(context, choice) ?: run { diagnostic("fixture_approval_denied=stamp_unavailable"); return false }
        selected = choice
        reviewed = stamp
        explicitFixtureApprovals++
        diagnostic("fixture_approval_verified")
        return true
    }

    private fun stopped() = cancelled.get() || externallyStopped()
    private fun live() = !stopped() && SilentExecAccessibilityService.get() === service
    // All fail() call sites in this test-only adapter use fixed, synthetic reason strings.
    private fun fail(message: String): ToolReply {
        diagnostic("fixture_denial=$message")
        return ToolReply(message, isError = true)
    }
    private fun JsonObject.exactString(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    private fun safeCell(text: String): String = text
        .replace(Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]"), " ")
        .replace("<|", "< ").replace("|>", " >")

    /**
     * Same bounded local launcher query as list_apps, without selecting a
     * row, approving, or launching anything. Only the two intended fixture
     * packages can be shown to the offline model. The exact target and
     * duplicate package ambiguity are checked before returning any row.
     */
    private fun readCatalog(): ToolReply {
        if (!live() || launched || launchAttempted || !hostFocused())
            return fail("Local app lookup unavailable")
        val current = catalog ?: LocalLauncherLookup.forApplication(context).genericCatalog(request)
            ?.also { catalog = it } ?: return fail("No complete local launcher catalog")
        val rows = current.targets.filter {
            it.identity == expected || it.identity.packageName == "com.android.settings"
        }
        if (rows.none { it.identity == expected } || rows.size !in 1..2 ||
            rows.map { it.identity.packageName }.toSet().size != rows.size ||
            current.targets.count { it.identity.packageName == expected.packageName } != 1)
            return fail("Fixture launcher identity ambiguous or unavailable")
        val text = rows.joinToString("\n") { "${safeCell(it.displayedLabel)} | package_id=${it.identity.packageName}" }
        if (text.length > 640 || text.isBlank()) return fail("Fixture launcher catalog budget exceeded")
        catalogObserved = true
        return ToolReply(text)
    }

    fun initialReadOnlyCatalog(): String {
        check(!passiveObservationIssued && !catalogObserved && selected == null && reviewed == null &&
            explicitFixtureApprovals == 0 && !launchAttempted)
        val result = readCatalog()
        check(!result.isError && catalogObserved && live() && hostFocused() &&
            selected == null && reviewed == null && explicitFixtureApprovals == 0 && !launchAttempted)
        passiveObservationIssued = true
        diagnostic("passive_catalog_observed rows=${result.text.lineSequence().count()} approved=false launched=false")
        return result.text
    }

    override suspend fun call(tool: String, args: JsonObject): ToolReply {
        val category = if (tool in setOf("task_begin", "task_status", "task_end", "list_apps", "open_app", "get_screen_state", "click_node")) tool else "other"
        diagnostic("fixture_tool=$category")
        if (!live()) return fail("Stopped or screen service disconnected")
        return when (tool) {
            // Pure in-memory lifecycle acknowledgements. No recording,
            // skills, disk, network or task replay.
            "task_begin" -> ToolReply("Fixture task started")
            "task_status" -> ToolReply("steps: $verifiedActions")
            "task_end" -> ToolReply("Fixture task ended; no archive")
            "list_apps" -> {
                if (args.isNotEmpty()) return fail("Local app lookup unavailable")
                readCatalog()
            }
            "open_app" -> {
                val pkg = args.exactString("package_id")
                if (pkg != expected.packageName || args.keys.any { it !in setOf("package_id", "fresh") } ||
                    launchAttempted || !hostFocused()) return fail("Exact fixture launch not admitted")
                val choice = selected ?: return fail("No explicit fixture approval")
                val stamp = reviewed ?: return fail("Unreviewed fixture target")
                launchAttempted = true
                val driver = AndroidExplicitAppLaunchDriver.forGenericApplication(context, choice, stamp,
                    hostOwnedAndFocused = hostFocused, cancelled = ::stopped)
                var admitted = false
                val result = GenericAgentBootstrap(choice, stamp, context.packageName).run(driver,
                    claimAdmission = { exact, goal ->
                        val allowed = !admitted && live() && exact == stamp && goal == originalGoal
                        if (allowed) admitted = true
                        allowed
                    }, cancelled = ::stopped, observeStrict = {
                        val detail = service.observeStrictGenericDetailed(originalGoal)
                        val ready = detail as? StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
                        if (ready != null) StrictGenericPlanningResult.Ready(ready.planningWindow)
                        else (detail as StrictGenericDetailedResult.Unavailable).result
                    })
                if (result !is GenericAgentBootstrap.Result.ReadyForPlanning)
                    return fail("App effect is unverified; review required")
                launched = true
                ToolReply("Exact approved app foreground verified.")
            }
            "get_screen_state" -> {
                if (args.isNotEmpty()) return fail("No paginated or arbitrary screen read")
                if (!launched) return ToolReply("No eligible external screen. Use observed catalog or list_apps before open_app.")
                observe()
            }
            "click_node" -> click(args)
            else -> fail("Tool is not admitted in this proof")
        }
    }

    private fun observe(): ToolReply {
        val detail = service.observeStrictGenericDetailed(originalGoal) as?
            StrictGenericDetailedResult.Ready<AccessibilityNodeInfo> ?: run {
                lease = null
                return fail("Strict active observation unavailable; stop")
            }
        val window = detail.planningWindow
        if (window.packageName != expected.packageName || !window.foldChildLabels) {
            lease = null
            return fail("Another screen became active")
        }
        val checked = readVerifiedToggleStates(detail) ?: run {
            lease = null
            checkedByIndex = emptyMap()
            return fail("Strict toggle state unavailable")
        }
        val focus = window.elements.singleOrNull { it.label == "Focus mode" && it.isCheckable }
            ?: return fail("Fixture toggle identity unavailable")
        if (verifiedActions == 0 && checked[focus.index] != false) return fail("Fixture did not start unchecked")
        if (verifiedActions == 0) initialFocusUnchecked = true

        val old = lease
        if (old == null || !sameRawFrame(old, detail) || checked != checkedByIndex) {
            if (generation == Int.MAX_VALUE) return fail("Frame generation exhausted")
            generation++
        }
        lease = detail
        checkedByIndex = checked
        val tsv = buildString {
            appendLine("--- window:${window.windowId} type:APPLICATION pkg:${window.packageName} title:fixture layer:0 focused:true ---")
            appendLine("node_id\tclass\ttext\tdesc\tres_id\tbounds\tflags")
            for (el in window.elements) appendLine(row(el))
        }.trimEnd()
        // Reject oversized frame rather than silently truncate safety cues or
        // offer a control the model could not actually see.
        if (tsv.length > 1400) {
            lease = null
            return fail("Fixture screen budget exceeded")
        }
        return ToolReply(tsv)
    }

    private fun readVerifiedToggleStates(
        frame: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>
    ): Map<Int, Boolean>? = runCatching {
        val result = LinkedHashMap<Int, Boolean>()
        val time = StrictGenericObservationBudget(externalCheck = { check(live()) })
        for (element in frame.planningWindow.elements.filter { it.isCheckable }) {
            // UiNodeSnapshot records the role but not checked state. Read only
            // the exact strict offered raw binding and reprove actual node
            // identity/action/foreground under the same bounded observation.
            val source = frame.offeredSourceIds[element.index] ?: return@runCatching null
            val raw = frame.preDedupBindings.singleOrNull { it.sourceId == source }
                ?: return@runCatching null
            val verified = service.revalidateStrictGenericNode(frame, raw,
                AccessibilityNodeInfo.ACTION_CLICK, time, originalGoal) ?: return@runCatching null
            if (verified != raw.handle || !time.call { verified.isCheckable }) return@runCatching null
            val first = time.call { verified.isChecked }
            val again = service.revalidateStrictGenericNode(frame, raw,
                AccessibilityNodeInfo.ACTION_CLICK, time, originalGoal) ?: return@runCatching null
            if (again != verified || time.call { again.isChecked } != first) return@runCatching null
            result[element.index] = first
        }
        time.check()
        result
    }.getOrNull()

    private fun row(el: CompressedUiElement): String {
        val flags = listOfNotNull(if (el.isClickable) "clickable" else null,
            if (el.isCheckable) "checkable" else null, if (el.isEditable) "editable" else null,
            checkedByIndex[el.index]?.let { if (it) "checked" else "unchecked" })
            .joinToString(",")
        return "${id(el.index)}\tcontrol\t${safeCell(el.label)}\t-\t-\t-\t$flags"
    }

    /**
     * Called for the exact serialized prompt immediately before native
     * inference. A control dropped by history/context trimming is not
     * offered; a fresh guard-read cannot make a guessed ID actable.
     */
    fun recordModelVisibleRows(prompt: String, latestUser: String, initial: Boolean = false) {
        // All older frames remain in the append-only prefix, but only rows
        // from the latest actual GoBal message can admit an effect or done.
        val lines = prompt.lineSequence().map { it.removeSuffix("<|im_end|>") }.toSet()
        val latestLines = latestUser.lineSequence().toSet()
        val visible = lease?.planningWindow?.elements.orEmpty().filter {
            row(it) in lines && row(it) in latestLines
        }
        modelVisibleIds = visible.map { id(it.index) }.toSet()
        finalCheckedEvidenceCurrent = verifiedActions == 1 &&
            visible.any { it.label == "Focus mode" && checkedByIndex[it.index] == true }
        if (finalCheckedEvidenceCurrent) finalCheckedEvidenceSeenByModel = true
        val selectedRow = catalog?.targets?.singleOrNull { it.identity == expected }
        val listing = selectedRow?.let { "${safeCell(it.displayedLabel)} | package_id=${it.identity.packageName}" }
        modelSawFixtureListing = listing != null && catalogObserved && lines.any {
            it == listing || it == "Result of list_apps: $listing"
        }
        if (initial) {
            passiveCatalogVisibleAtInitialTurn = passiveObservationIssued && modelSawFixtureListing &&
                listing != null && listing in latestLines
            check(passiveCatalogVisibleAtInitialTurn && explicitFixtureApprovals == 0 && !launchAttempted)
            diagnostic("passive_catalog_visible_initial=true")
        }
        diagnostic("fixture_prompt visible_ids=${modelVisibleIds.size} listing_in_prompt=$modelSawFixtureListing final_evidence=$finalCheckedEvidenceSeenByModel current_final_evidence=$finalCheckedEvidenceCurrent")
    }

    private fun sameRawFrame(a: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>,
                             b: StrictGenericDetailedResult.Ready<AccessibilityNodeInfo>): Boolean {
        if (a.planningWindow != b.planningWindow || a.offeredSourceIds != b.offeredSourceIds ||
            a.preDedupBindings.size != b.preDedupBindings.size ||
            a.visibleRecognitionInventory != b.visibleRecognitionInventory) return false
        return a.preDedupBindings.zip(b.preDedupBindings).all { (x, y) ->
            x.sourceId == y.sourceId && x.childPath == y.childPath &&
                x.header == y.header && x.rawSnapshot == y.rawSnapshot &&
                x.candidate == y.candidate && x.handle == y.handle
        }
    }

    private fun id(index: Int): String = "g${generation}n$index"

    private fun click(args: JsonObject): ToolReply {
        if (args.keys != setOf("node_id") || actionAttempted) return fail("No repeat/alternate action")
        val node = args.exactString("node_id") ?: return fail("Invalid node ID")
        if (node !in modelVisibleIds) return fail("Node was not present in the actual model prompt")
        modelVisibleIds = emptySet()
        val before = lease ?: return fail("No current action lease")
        lease = null // single-use lease; never rebind the same ID to a new screen.
        val window = before.planningWindow
        val target = window.elements.singleOrNull { node == id(it.index) }
            ?: return fail("Stale or unoffered node ID")
        // This test authorizes just the harmless goal toggle. A wrong model
        // selection cannot touch the decoy or any other app/element.
        if (target.label != "Focus mode" || !target.isCheckable || checkedByIndex[target.index] != false)
            return fail("Wrong fixture target")
        val offered = CompactAgentTargetAdmission(
            window.elements.map { it.index }.toSet(),
            window.elements.filter { it.isClickable }.map { it.index }.toSet(),
            window.elements.filter { it.isEditable }.map { it.index }.toSet())
        val ticket = StrictGenericActionGate.bind(StrictGenericPlanningResult.Ready(window), offered,
            StrictGenericActionGate.Request(StrictGenericActionGate.Kind.CLICK,
                StrictGenericActionGate.Target.Id(target.index))) ?: return fail("Strict ticket denied")
        val driver = StrictGenericAndroidDirectDriver.create(service, ticket, before, originalGoal)
            ?: return fail("Exact full-tree binding denied")
        val attempt = StrictGenericDirectAttempt(ticket, driver)
        val result = attempt.run(cancelled = ::stopped, fence = StrictGenericDirectAttempt.AdmissionFence { claim ->
            if (actionAttempted || !live()) null else {
                actionAttempted = true
                claim(StrictGenericDirectAttempt.AdmissionState(live(),
                    policyAndApprovalCurrent = true, checkpointCurrent = launched, cancelled = stopped()))
            }
        })
        if (result !is StrictGenericDirectAttempt.Result.Admitted ||
            result.effect != StrictGenericActionGate.Effect.VERIFIED_PROGRESS) {
            // A begun attempt may have had an effect. No retry or replan through
            // stale state; only an independently verified successful action advances.
            cancelled.set(true)
            return fail("Action effect uncertain; stopped for review")
        }
        verifiedActions++
        return ToolReply("Selected toggle state change verified.")
    }
}
