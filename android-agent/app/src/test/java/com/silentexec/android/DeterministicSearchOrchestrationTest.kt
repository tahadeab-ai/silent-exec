package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.Platform
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentCompletionSource
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.CompressedUiElement
import com.silentexec.android.exec.IndexedPlanningWindow
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Pure orchestration fixture: actual Android dispatch and handset latency are separate gates. */
class DeterministicSearchOrchestrationTest {
    private val pkg = "com.whatsapp"
    private fun node(index: Int, resource: String, label: String, editable: Boolean = false) =
        CompressedUiElement(index, "View", label, index * 10, 20, !editable, editable,
            false, false, false, false, "$pkg:id/$resource")

    private fun state(nodes: List<CompressedUiElement>, windowId: Int = 9, orientation: Int = 1) =
        ScreenObservation(pkg, nodes.map { it.formatUltraCompact() },
            indexedTargets = nodes.map { it.index }.toSet(),
            clickableTargets = nodes.filter { it.isClickable }.map { it.index }.toSet(),
            planningWindow = IndexedPlanningWindow(pkg, windowId, orientation, nodes),
            editableTargets = nodes.filter { it.isEditable }.map { it.index }.toSet())

    private fun buttonState() = state(listOf(node(1, "other", "Search"), node(2, "menuitem_search", "بحث")))
    private fun inputState(value: String = "", windowId: Int = 9) =
        state(listOf(node(1, "compose_text", "Message", true), node(2, "search_src_text", value, true)), windowId)

    private fun fixture(
        goal: String,
        name: String,
        mode: ExecutionMode = ExecutionMode.INTERACTIVE,
        stale: Boolean = false,
        staleLaunch: Boolean = false,
        wrongQuery: Boolean = false,
        changedWindow: Boolean = false,
        unverified: Boolean = false,
        cancelAfterLaunch: Boolean = false,
        alreadyOpen: Boolean = false
    ): Pair<List<ActionCommand>, List<AgentTraceEvent>> {
        val actions = mutableListOf<ActionCommand>()
        val events = mutableListOf<AgentTraceEvent>()
        var stage = if (alreadyOpen) 1 else 0
        var buttonReads = 0
        var launchReads = 0
        lateinit var agent: AgentOrchestrator
        agent = AgentOrchestrator(
            settings = AppSettings().apply { executionMode = mode; inferenceSource = InferenceSource.OFFLINE },
            observer = ScreenObserver {
                when (stage) {
                    0 -> ScreenObservation("fixture", emptyList(),
                        signatureHash = if (staleLaunch && ++launchReads > 1) "fixture|replacement" else "fixture|original")
                    1 -> if (stale && ++buttonReads > 1) state(listOf(node(1, "other", "Search"), node(2, "send", "بحث"))) else buttonState()
                    2 -> inputState()
                    else -> inputState(if (wrongQuery) "$name extra" else name, if (changedWindow) 10 else 9)
                }
            },
            verifiedPerformer = { command, actualMode ->
                actions.add(command)
                if (command.action == ActionType.UI_TYPE) {
                    assertEquals(name, command.target)
                    val args = command.args as JsonObject
                    assertEquals("#2", args["field"]?.jsonPrimitive?.content)
                    assertFalse(args.containsKey("enter"))
                }
                if (command.action == ActionType.UI_CLICK) assertEquals("#2", command.target)
                if (command.action == ActionType.OPEN_ANDROID_APP) {
                    assertEquals(pkg, command.target)
                    if (cancelAfterLaunch) agent.cancel()
                }
                if (actualMode == ExecutionMode.DRY_RUN) ActionExecutionResult.Success("DRY_RUN synthetic", true)
                else {
                    stage++
                    ActionExecutionResult.Success("Synthetic fixture dispatch", !unverified)
                }
            },
            customDecider = { error("Deterministic search must not invoke the model") },
            settleDelayMs = 0L,
            deterministicSearchEnabled = true
        )
        agent.run(goal) { event ->
            events.add(event)
            if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
        }
        return actions to events
    }

    @Test fun verifiedArabicAndEnglishSearchUseOnlyThreeScopedActions() {
        for ((goal, name) in listOf("Open WhatsApp and search for Ahmad Ali." to "Ahmad Ali",
            "افتح واتساب وابحث عن أحمد علي" to "أحمد علي")) {
            val (actions, events) = fixture(goal, name)
            assertEquals(listOf(ActionType.OPEN_ANDROID_APP, ActionType.UI_CLICK, ActionType.UI_TYPE), actions.map { it.action })
            val finished = events.last() as AgentTraceEvent.Finished
            assertEquals(AgentCompletionSource.SEARCH_ENTERED, finished.source)
            assertEquals(name, finished.summary)
        }
    }

    @Test fun alreadyOpenDoesNotLaunchAgain() {
        val (actions, events) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", alreadyOpen = true)
        assertEquals(listOf(ActionType.UI_CLICK, ActionType.UI_TYPE), actions.map { it.action })
        assertEquals(AgentCompletionSource.SEARCH_ENTERED, (events.last() as AgentTraceEvent.Finished).source)
    }

    @Test fun changedForegroundBeforeLaunchCannotDispatch() {
        val (actions, events) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", staleLaunch = true)
        assertTrue(actions.isEmpty())
        assertTrue(events.last() is AgentTraceEvent.Failed)
    }

    @Test fun staleControlCannotDispatchEvenIfIndexStillExists() {
        val (actions, events) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", stale = true)
        assertEquals(listOf(ActionType.OPEN_ANDROID_APP), actions.map { it.action })
        assertTrue(events.last() is AgentTraceEvent.Failed)
    }

    @Test fun unverifiedInputOrChangedWindowCannotComplete() {
        for (wrong in listOf(true, false)) {
            val (actions, events) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", wrongQuery = wrong, changedWindow = !wrong)
            assertEquals(3, actions.size)
            assertTrue(events.last() is AgentTraceEvent.Failed)
        }
    }

    @Test fun unverifiedLaunchStopsBeforeClickAndCancellationStopsBeforeNextObservation() {
        val (failedActions, failed) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", unverified = true)
        assertEquals(1, failedActions.size)
        assertTrue(failed.last() is AgentTraceEvent.Failed)
        val (cancelledActions, cancelled) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", cancelAfterLaunch = true)
        assertEquals(1, cancelledActions.size)
        assertTrue(cancelled.last() is AgentTraceEvent.Cancelled)
    }

    @Test fun dryRunIsExplicitPreviewNotACompletedSearch() {
        val (actions, events) = fixture("Open WhatsApp and search for Ahmad", "Ahmad", mode = ExecutionMode.DRY_RUN)
        assertEquals(1, actions.size)
        assertEquals(AgentCompletionSource.LAUNCH_PREVIEW, (events.last() as AgentTraceEvent.Finished).source)
    }

    @Test fun legacySearchCannotForceAnAmbiguousLiteralSlot() {
        for ((locale, goal) in listOf(
            "en" to "Open WhatsApp and search for Nora or Mina",
            "en" to "Open WhatsApp and search for Nora versus Mina.",
            "ar" to "افتح واتساب وابحث عن نور أَوْ سلمى",
            "ar" to "افتح واتساب وابحث عن نور او سلمى؟"
        )) {
            for (fastEnabled in listOf(false, true)) {
                var observations = 0
                var modelCalls = 0
                var actions = 0
                val events = mutableListOf<AgentTraceEvent>()
                AgentOrchestrator(
                    settings = AppSettings().apply {
                        executionMode = ExecutionMode.INTERACTIVE
                        inferenceSource = InferenceSource.OFFLINE
                        language = locale
                    },
                    observer = ScreenObserver { observations++; inputState() },
                    verifiedPerformer = { _, _ ->
                        actions++
                        ActionExecutionResult.Success("Unexpected synthetic dispatch", true)
                    },
                    customDecider = {
                        modelCalls++
                        ActionJson.toJson(ActionCommand(ActionType.UI_TYPE, target = "Nora",
                            platform = Platform.ANDROID, confidence = 1.0))
                    },
                    settleDelayMs = 0L,
                    deterministicSearchEnabled = fastEnabled
                ).run(goal) { events.add(it) }
                assertEquals(goal, 0, observations)
                assertEquals(goal, 0, modelCalls)
                assertEquals(goal, 0, actions)
                val failed = events.last() as AgentTraceEvent.Failed
                assertEquals(goal, if (locale == "en") "Specify one exact contact name to search in WhatsApp."
                    else "حدّد اسمًا واحدًا واضحًا للبحث عنه في واتساب.", failed.message)
                assertTrue(events.none { it is AgentTraceEvent.Finished })
            }
        }
    }

    @Test fun modelAssistedLiteralSearchStillBindsExactValidatedName() {
        for ((goal, name) in listOf(
            "Open WhatsApp and search for Nora  Mina." to "Nora  Mina",
            "افتح واتساب وابحث عن نُور سلمى؟" to "نُور سلمى"
        )) {
            val actions = mutableListOf<ActionCommand>()
            val events = mutableListOf<AgentTraceEvent>()
            AgentOrchestrator(
                settings = AppSettings().apply {
                    executionMode = ExecutionMode.INTERACTIVE
                    inferenceSource = InferenceSource.OFFLINE
                },
                observer = ScreenObserver { inputState(name) },
                verifiedPerformer = { command, _ ->
                    actions.add(command)
                    ActionExecutionResult.Success("Synthetic verified search field", true)
                },
                customDecider = {
                    ActionJson.toJson(ActionCommand(ActionType.UI_TYPE, target = "wrong model name",
                        platform = Platform.ANDROID, confidence = 1.0))
                },
                settleDelayMs = 0L,
                deterministicSearchEnabled = false
            ).run(goal) { event ->
                events.add(event)
                if (event is AgentTraceEvent.ConfirmRequired) event.respond(true)
            }
            val command = actions.single()
            assertEquals(ActionType.UI_TYPE, command.action)
            assertEquals(name, command.target)
            assertEquals("whatsapp:search-only", (command.args as JsonObject)["field"]?.jsonPrimitive?.content)
            assertEquals(AgentCompletionSource.SEARCH_ENTERED, (events.last() as AgentTraceEvent.Finished).source)
        }
    }

}
