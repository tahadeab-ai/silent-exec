package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.InferenceSource
import com.silentexec.android.core.TaskStateStore
import com.silentexec.android.exec.ActionExecutionResult
import com.silentexec.android.exec.AgentOrchestrator
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.AndroidActionExecutor
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.ScreenObserver
import com.silentexec.android.exec.UiActionDriver
import com.silentexec.android.exec.UiClickOutcome
import com.silentexec.android.exec.UiTypeOutcome
import com.silentexec.android.net.ModelDownloader
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.exec.PlanStep
import com.silentexec.android.exec.PlanStepStatus
import com.silentexec.android.ui.AgentUiState
import com.silentexec.android.ui.TraceItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class V650Queue1FixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FocusOnlyDriver : UiActionDriver {
        var pkg: String = "com.example.app"
        var sig: String = "sig_static"
        var focus: String? = "node_1"
        var awaitCalls = 0
        var lastAwaitMaxWait = 0L

        override fun activePackageName(): String = pkg
        override fun computeScreenSignature(): String = sig
        override fun focusedNodeSummary(): String? = focus
        override fun performUiClickVerified(target: String): UiClickOutcome {
            focus = "node_2_focused"
            return UiClickOutcome.Dispatched("clicked $target", stateToggled = false)
        }
        override fun performUiTypeVerified(text: String, targetField: String?, pressEnter: Boolean): UiTypeOutcome =
            UiTypeOutcome.Typed(text, "typed")
        override fun performUiScroll(direction: String): Boolean = true
        override fun performUiBack(): Boolean = true
        override fun performUiHome(): Boolean = true
        override fun awaitSettled(maxWaitMs: Long): Boolean {
            awaitCalls++
            lastAwaitMaxWait = maxWaitMs
            return true
        }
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
    fun universalLoopBreaker_uiClickUnchanged_recoversProgrammaticallyWithoutReAskingLlm() {
        var llmCalls = 0
        var scrollCalls = 0
        var backCalls = 0
        var observeCalls = 0
        val events = mutableListOf<AgentTraceEvent>()

        val orchestrator = AgentOrchestrator(
            settings = baseSettings(),
            observer = ScreenObserver {
                observeCalls++
                ScreenObservation("com.example.app", listOf("[1] b:Settings", "[2] b:Search"))
            },
            verifiedPerformer = { cmd, _ ->
                when (cmd.action) {
                    ActionType.UI_SCROLL -> scrollCalls++
                    ActionType.UI_BACK -> backCalls++
                    else -> {}
                }
                ActionExecutionResult.Success("ok", verified = false)
            },
            customDecider = {
                llmCalls++
                """{"action":"ui_click","target":"1"}"""
            },
            maxSteps = 10,
            settleDelayMs = 0L
        )

        orchestrator.run("Open Settings", onEvent = { events.add(it) })

        // Step 1 asks LLM -> UI_CLICK(1).
        // Step 2 asks LLM -> UI_CLICK(1) again (identical fingerprint + unchanged hash) -> Recovery 1 (deeper re-observe).
        // Steps 3, 4, 5 MUST NOT ask LLM again: Recovery 2 (scroll down), Recovery 3 (press back), Recovery 4 (clean stop).
        assertEquals("LLM should only be called twice before programmatic recovery takes over", 2, llmCalls)
        assertTrue("Programmatic recovery should scroll down", scrollCalls >= 1)
        assertTrue("Programmatic recovery should press back", backCalls >= 1)
        assertTrue("Programmatic recovery should do deeper re-observe", observeCalls >= 3)
        assertTrue(events.none { it is AgentTraceEvent.Finished })
        val failure = events.filterIsInstance<AgentTraceEvent.Failed>().single()
        assertTrue(failure.message.contains("screen remained unchanged after programmatic recovery"))
    }

    @Test
    fun strictClickVerification_focusChangeAloneIsNotSuccess() {
        val driver = FocusOnlyDriver()
        val executor = AndroidActionExecutor(context = null, uiDriverProvider = { driver })

        val result = executor.executeVerified(
            ActionCommand(action = ActionType.UI_CLICK, target = "1"),
            confirmed = true
        )

        assertTrue(
            "Focus-only change without screen hash, package, or state toggle must fail verification, got $result",
            result is ActionExecutionResult.VerificationFailed
        )
        assertTrue("Click must wait for settle window", driver.awaitCalls >= 1)
    }

    @Test
    fun adaptiveStepTimeout_scalesBetween90sAnd120s() {
        assertEquals(90_000L, AgentOrchestrator.computeAdaptiveStepTimeoutMs(0L))
        assertEquals(90_000L, AgentOrchestrator.computeAdaptiveStepTimeoutMs(30_000L))
        assertEquals(100_000L, AgentOrchestrator.computeAdaptiveStepTimeoutMs(50_000L))
        assertEquals(120_000L, AgentOrchestrator.computeAdaptiveStepTimeoutMs(80_000L))
    }

    @Test
    fun promptFormatter_includesLast3StepsAndThoughtConfidenceExamples() {
        val prompt = PromptFormatter.buildCompactAgentPrompt(
            userGoal = "Open YouTube and search music",
            foregroundPkg = "com.android.launcher",
            compactScreen = "[1] b:YouTube",
            recentHistory = listOf(
                "Step 1: open_app(YouTube) -> ok",
                "Step 2: ui_click(Search) -> ok",
                "Step 3: ui_type(music) -> ok",
                "Step 4: ui_click(Enter) -> ok"
            )
        )

        assertFalse("Should only keep last 3 steps, not Step 1", prompt.contains("Step 1: open_app"))
        assertTrue(prompt.contains("Step 2: ui_click(Search)"))
        assertTrue(prompt.contains("Step 3: ui_type(music)"))
        assertTrue(prompt.contains("Step 4: ui_click(Enter)"))
        assertTrue("System prompt should include thought example", PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT.contains("\"thought\""))
        assertTrue("System prompt should include confidence example", PromptFormatter.COMPACT_AGENT_SYSTEM_PROMPT.contains("\"confidence\""))
    }

    @Test
    fun unifiedModelsDir_migratesLegacyModelsAndListsLitertlmCaseInsensitive() {
        val internalFilesDir = tempFolder.newFolder("internal_files")
        val externalFilesDir = tempFolder.newFolder("external_files")

        val resolved = ModelDownloader.resolveModelsDir(externalFilesDir, internalFilesDir)
        assertEquals(File(externalFilesDir, "models").absolutePath, resolved.absolutePath)

        val fallback = ModelDownloader.resolveModelsDir(null, internalFilesDir)
        assertEquals(File(internalFilesDir, "models").absolutePath, fallback.absolutePath)

        val legacyDir = File(internalFilesDir, "models").apply { mkdirs() }
        val legacyGguf = File(legacyDir, "LFM3-1.7B-Q4_K_M.gguf").apply { writeText("gguf-data") }
        val legacyLitert = File(legacyDir, "gemma-2b.LITERTLM").apply { writeText("litert-data") }
        val ignoredTxt = File(legacyDir, "notes.txt").apply { writeText("ignore") }

        val migrated = ModelDownloader.migrateLegacyModels(legacyDir, resolved)
        assertEquals(2, migrated.size)
        assertFalse(legacyGguf.exists())
        assertFalse(legacyLitert.exists())
        assertTrue(ignoredTxt.exists())

        val downloader = ModelDownloader(resolved)
        val listed = downloader.listDownloadedModels().map { it.name }.sorted()
        assertEquals(listOf("LFM3-1.7B-Q4_K_M.gguf", "gemma-2b.LITERTLM"), listed)

        val canonical = OnDeviceLlamaEngine.resolveCanonicalModelFile(resolved, "LFM3-1.7B-Q4_K_M.gguf")
        assertEquals(File(resolved, "LFM3-1.7B-Q4_K_M.gguf").absolutePath, canonical.absolutePath)
    }

    @Test
    fun perSessionMissionCard_isolatesTraceItemsAndPlanStepsPerSession() {
        val uiState = AgentUiState()
        uiState.bindSession("session_a")
        uiState.traceItems.add(TraceItem.UserGoal(text = "Open YouTube"))
        uiState.planSteps.add(PlanStep("1", "Open YouTube", PlanStepStatus.DONE))

        // Switch to session_b: session_a's card must NOT leak into session_b
        uiState.switchSession("session_b")
        assertTrue("New session must start with empty traceItems", uiState.traceItems.isEmpty())
        assertTrue("New session must start with empty planSteps", uiState.planSteps.isEmpty())

        // Switch back to session_a: session_a's card is restored
        uiState.switchSession("session_a")
        assertEquals(1, uiState.traceItems.size)
        assertEquals(1, uiState.planSteps.size)
    }
}
