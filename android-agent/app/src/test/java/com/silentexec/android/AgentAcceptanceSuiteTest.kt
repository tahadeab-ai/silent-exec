package com.silentexec.android

import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AgentWorkingMemory
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.PersistedTaskState
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.core.WorkingStepStatus
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.UiActionDriver
import com.silentexec.android.exec.UiClickOutcome
import com.silentexec.android.exec.UiTypeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentAcceptanceSuiteTest {

    private class SimDeviceDriver(
        var pkg: String = "com.android.launcher",
        var sig: String = "home_0",
        var focus: String? = null,
        var elements: List<String> = listOf("[1] b:YouTube", "[2] b:Notes")
    ) : UiActionDriver {
        var clickHandler: (String) -> UiClickOutcome = { target ->
            sig = "sig_${sig.hashCode()}_$target"
            UiClickOutcome.Dispatched("clicked $target", stateToggled = true)
        }
        var typeHandler: (String, String?, Boolean) -> UiTypeOutcome = { text, _, _ ->
            sig = "sig_typed_${text.hashCode()}"
            UiTypeOutcome.Typed(text, "typed $text")
        }

        override fun activePackageName(): String = pkg
        override fun computeScreenSignature(): String = sig
        override fun focusedNodeSummary(): String? = focus
        override fun performUiClickVerified(target: String): UiClickOutcome = clickHandler(target)
        override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean): UiTypeOutcome =
            typeHandler(text, targetField, pressEnter)
        override fun performUiScroll(direction: String): Boolean {
            sig = "scrolled_$direction"
            return true
        }
        override fun performUiBack(): Boolean = true
        override fun performUiHome(): Boolean = true
        override fun awaitSettled(maxWaitMs: Long): Boolean = true
    }

    private fun baseSettings() = AppSettings().apply {
        inferenceSource = InferenceSource.OFFLINE
        executionMode = ExecutionMode.SILENT
        safeModeEnabled = true
    }

    @Before
    fun setup() {
        TaskStateStore.clear(null)
    }

    @Test
    fun scenario01_openSingleAppVerifiedForegroundMatch() {
        val dev = SimDeviceDriver()
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        var turn = 0
        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ ->
                if (cmd.action == ActionType.OPEN_ANDROID_APP) {
                    dev.pkg = "com.google.android.youtube"
                    dev.sig = "yt_home"
                    dev.elements = listOf("[1] b:Search")
                }
                executor.executeVerified(cmd, confirmed = true)
            },
            customDecider = {
                turn++
                if (turn == 1) """{"action":"open_android_app","target":"com.google.android.youtube","platform":"android","confidence":0.98}"""
                else """{"action":"done","target":"Opened YouTube","platform":"android","confidence":1.0}"""
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Open YouTube") { events.add(it) }

        assertEquals("com.google.android.youtube", dev.pkg)
        assertTrue(events.any { it is AgentTraceEvent.Acted && it.result.success })
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun scenario02_openAppAndSearchMultiStepVerifiedClickTypeSubmit() {
        val dev = SimDeviceDriver()
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        var turn = 0
        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ ->
                when (cmd.action) {
                    ActionType.OPEN_ANDROID_APP -> {
                        dev.pkg = "com.google.android.youtube"
                        dev.sig = "yt_home"
                        dev.elements = listOf("[1] b:Search")
                    }
                    ActionType.UI_CLICK -> {
                        dev.sig = "yt_search_focused"
                        dev.elements = listOf("[1] i:Search YouTube")
                    }
                    ActionType.UI_TYPE -> {
                        dev.sig = "yt_results_nlp"
                        dev.elements = listOf("[1] b:NLP Tutorial")
                    }
                    else -> Unit
                }
                executor.executeVerified(cmd, confirmed = true)
            },
            customDecider = {
                turn++
                when (turn) {
                    1 -> """{"action":"open_android_app","target":"com.google.android.youtube","platform":"android","confidence":0.95}"""
                    2 -> """{"action":"ui_click","target":"#1","platform":"android","confidence":0.95}"""
                    3 -> """{"action":"ui_type","target":"NLP tutorials","args":{"enter":true},"platform":"android","confidence":0.95}"""
                    else -> """{"action":"done","target":"Search results ready","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Open YouTube then search NLP tutorials") { events.add(it) }

        val acted = events.filterIsInstance<AgentTraceEvent.Acted>()
        assertEquals(3, acted.size)
        assertTrue(acted.all { it.result.success })
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun scenario03_composeTextAndPauseForUserApprovalBeforeSend() {
        val dev = SimDeviceDriver(pkg = "com.whatsapp", elements = listOf("[1] i:Message", "[2] b:Send"))
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        var turn = 0
        var confirmPromptSeen = false
        val settings = baseSettings().apply { executionMode = ExecutionMode.INTERACTIVE }

        val orchestrator = AgentOrchestrator(
            settings = settings,
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ -> executor.executeVerified(cmd, confirmed = true) },
            customDecider = {
                turn++
                when (turn) {
                    1 -> """{"action":"ui_type","target":"Hello team","platform":"android","confidence":0.95}"""
                    2 -> """{"action":"ui_click","target":"Send","platform":"android","confidence":0.95}"""
                    else -> """{"action":"done","target":"Sent","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Type Hello team and tap Send") { ev ->
            events.add(ev)
            if (ev is AgentTraceEvent.ConfirmRequired) {
                confirmPromptSeen = true
                ev.respond(false) // User denies sensitive Send -> clean pause/cancel
            }
        }

        assertTrue("Safe Mode gate must pause for confirmation before Send", confirmPromptSeen)
        assertTrue(events.any { it is AgentTraceEvent.Cancelled })
    }

    @Test
    fun scenario04_switchBetweenTwoAppsPreservingWorkingMemory() {
        val memory = AgentWorkingMemory(goal = "Copy note to WhatsApp")
        memory.setPlan(listOf("Open Notes", "Read note", "Open WhatsApp", "Paste note"))
        memory.scratchpad["copied_text"] = "Meeting at 10am"

        val dev = SimDeviceDriver()
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        var turn = 0
        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ ->
                if (cmd.target == "Notes") {
                    dev.pkg = "com.example.notes"
                    dev.sig = "notes_1"
                } else if (cmd.target == "WhatsApp") {
                    dev.pkg = "com.whatsapp"
                    dev.sig = "wa_1"
                }
                executor.executeVerified(cmd, confirmed = true)
            },
            customDecider = {
                turn++
                when (turn) {
                    1 -> """{"action":"open_android_app","target":"Notes","platform":"android","confidence":0.95}"""
                    2 -> {
                        memory.markStepStatus(0, WorkingStepStatus.COMPLETED)
                        """{"action":"open_android_app","target":"WhatsApp","platform":"android","confidence":0.95}"""
                    }
                    else -> {
                        memory.markStepStatus(2, WorkingStepStatus.COMPLETED)
                        """{"action":"done","target":"Switched apps","platform":"android","confidence":1.0}"""
                    }
                }
            },
            settleDelayMs = 0L
        )
        orchestrator.run("Switch Notes to WhatsApp") {}

        assertEquals("com.whatsapp", dev.pkg)
        assertEquals("Meeting at 10am", memory.scratchpad["copied_text"])
        assertEquals(WorkingStepStatus.COMPLETED, memory.planSteps[0].status)
        assertEquals(WorkingStepStatus.COMPLETED, memory.planSteps[2].status)
    }

    @Test
    fun scenario05_fiveStepNestedWorkflowWithoutContextOverflow() {
        val dev = SimDeviceDriver(pkg = "com.example.app", elements = (1..18).map { "[$it] b:Btn$it" })
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        val promptLengths = mutableListOf<Int>()
        var turn = 0

        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ -> executor.executeVerified(cmd, confirmed = true) },
            customDecider = { prompt ->
                promptLengths.add(prompt.length)
                turn++
                if (turn <= 5) {
                    """{"action":"ui_click","target":"#$turn","platform":"android","confidence":0.92}"""
                } else {
                    """{"action":"done","target":"5 steps complete","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Step 1, Step 2, Step 3, Step 4, Step 5") { events.add(it) }

        assertEquals(6, promptLengths.size)
        assertTrue("All 6 prompts must stay <= 2400 chars", promptLengths.all { it <= 2400 })
        assertTrue(events.any { it is AgentTraceEvent.Finished })
    }

    @Test
    fun scenario06_missingButtonTargetNotFoundTriggersAutomaticRecovery() {
        val dev = SimDeviceDriver(pkg = "com.example.app")
        dev.clickHandler = { target ->
            if (target == "#9") UiClickOutcome.TargetNotFound("#9")
            else {
                dev.sig = "sig_recovered"
                UiClickOutcome.Dispatched("clicked $target", stateToggled = true)
            }
        }
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        val prompts = mutableListOf<String>()
        var turn = 0

        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ -> executor.executeVerified(cmd, confirmed = true) },
            customDecider = { p ->
                prompts.add(p)
                turn++
                when (turn) {
                    1 -> """{"action":"ui_click","target":"#9","platform":"android","confidence":0.9}"""
                    2 -> """{"action":"ui_click","target":"#1","platform":"android","confidence":0.9}"""
                    else -> """{"action":"done","target":"recovered","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Tap button and continue") { events.add(it) }

        val acted = events.filterIsInstance<AgentTraceEvent.Acted>()
        assertFalse(acted[0].result.success)
        assertTrue(acted[0].result.message.contains("TargetNotFound"))
        assertTrue(prompts[1].contains("TargetNotFound"))
        assertTrue(acted[1].result.success)
    }

    @Test
    fun scenario07_failedTypingVerificationFailedTriggersAutomaticRecovery() {
        val dev = SimDeviceDriver(pkg = "com.example.app")
        var attempt = 0
        dev.typeHandler = { text, _, _ ->
            attempt++
            if (attempt == 1) UiTypeOutcome.Typed(actualText = "", detail = "empty")
            else UiTypeOutcome.Typed(actualText = text, detail = "typed $text")
        }
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        val prompts = mutableListOf<String>()
        var turn = 0

        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ -> executor.executeVerified(cmd, confirmed = true) },
            customDecider = { p ->
                prompts.add(p)
                turn++
                when (turn) {
                    1 -> """{"action":"ui_type","target":"hello","platform":"android","confidence":0.9}"""
                    2 -> """{"action":"ui_type","target":"hello world","platform":"android","confidence":0.9}"""
                    else -> """{"action":"done","target":"typed","platform":"android","confidence":1.0}"""
                }
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Type hello") { events.add(it) }

        val acted = events.filterIsInstance<AgentTraceEvent.Acted>()
        assertFalse(acted[0].result.success)
        assertTrue(prompts[1].contains("VerificationFailed"))
        assertTrue(acted[1].result.success)
    }

    @Test
    fun scenario08_midTaskStopCancellationImmediateCleanHalt() {
        val dev = SimDeviceDriver(pkg = "com.example.app")
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { dev })
        lateinit var orchestrator: AgentOrchestrator
        var turn = 0

        orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver { ScreenObservation(dev.pkg, dev.elements) },
            verifiedPerformer = { cmd, _ -> executor.executeVerified(cmd, confirmed = true) },
            customDecider = {
                turn++
                """{"action":"ui_click","target":"#1","platform":"android","confidence":0.9}"""
            },
            settleDelayMs = 0L
        )
        val events = mutableListOf<AgentTraceEvent>()
        orchestrator.run("Run continuous task") { ev ->
            events.add(ev)
            if (ev is AgentTraceEvent.Acted) {
                orchestrator.cancel()
            }
        }

        assertEquals(1, turn)
        assertTrue(events.any { it is AgentTraceEvent.Cancelled })
    }

    @Test
    fun scenario09_interruptedTaskPersistenceCleanResumeFromTaskStateStore() {
        val memory = AgentWorkingMemory(goal = "Open YouTube and search AI")
        memory.setPlan(listOf("Open YouTube", "Search AI"))
        memory.markStepStatus(0, WorkingStepStatus.COMPLETED)
        val saved = PersistedTaskState(
            goal = "Open YouTube and search AI",
            workingMemory = memory,
            stepHistory = listOf("Step 1: open_android_app(YouTube) -> ok")
        )
        TaskStateStore.save(null, saved)

        val loaded = TaskStateStore.load(null)
        assertNotNull(loaded)
        assertEquals("Open YouTube and search AI", loaded!!.goal)
        assertEquals(WorkingStepStatus.COMPLETED, loaded.workingMemory.planSteps[0].status)
        assertEquals(1, loaded.stepHistory.size)

        assertTrue(TaskStateStore.clearIfCurrent(null, saved))
        assertEquals(null, TaskStateStore.load(null))
    }

    @Test
    fun staleCheckpointCannotClearIdenticalGoalFromNewerRun() {
        val goal = "Synthetic task"
        val first = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = "first")
        val second = first.copy(checkpointId = "second")
        TaskStateStore.save(null, first)
        TaskStateStore.save(null, second)

        assertTrue(!TaskStateStore.clearIfCurrent(null, first))
        assertEquals(second, TaskStateStore.load(null))
        assertTrue(TaskStateStore.clearIfCurrent(null, second))
        assertEquals(null, TaskStateStore.load(null))
    }
    @Test
    fun whatsappCompletionAndStopResolveBeforeTerminalCallback() {
        val goal = "Open WhatsApp"
        for (stopDuringFinalObservation in listOf(false, true)) {
            val saved = PersistedTaskState(goal, AgentWorkingMemory(goal), checkpointId = "resume")
            TaskStateStore.save(null, saved)
            var launched = false
            lateinit var engine: AgentOrchestrator
            engine = AgentOrchestrator(
                settings = baseSettings(),
                observer = ScreenObserver {
                    if (launched && stopDuringFinalObservation) engine.cancel()
                    ScreenObservation(if (launched) "com.whatsapp" else "com.example.fixture", emptyList())
                },
                verifiedPerformer = { _, _ ->
                    launched = true
                    ActionExecutionResult.Success(detail = "Synthetic launch verified", verified = true)
                },
                customDecider = {
                    """{"action":"open_android_app","target":"WhatsApp","platform":"android","confidence":0.98}"""
                },
                settleDelayMs = 0L,
                resumedCheckpoint = saved
            )
            val terminals = mutableListOf<AgentTraceEvent>()
            engine.run(goal) { event ->
                if (event is AgentTraceEvent.Finished || event is AgentTraceEvent.Failed ||
                    event == AgentTraceEvent.Cancelled) {
                    terminals.add(event)
                    assertEquals(
                        if (stopDuringFinalObservation) saved else null,
                        TaskStateStore.load(null)
                    )
                }
            }
            assertTrue(launched)
            val terminal = terminals.single()
            if (stopDuringFinalObservation) assertEquals(AgentTraceEvent.Cancelled, terminal)
            else assertTrue(terminal is AgentTraceEvent.Finished)
        }
    }

}
