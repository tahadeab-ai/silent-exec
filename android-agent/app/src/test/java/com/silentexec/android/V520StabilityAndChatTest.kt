package com.silentexec.android

import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.CrashDiagnosticStore
import com.silentexec.android.core.InMemorySharedPreferences
import com.silentexec.android.exec.CompoundIntentGuard
import com.silentexec.android.nlp.OnDeviceLlamaEngine
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.ChatTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V520StabilityAndChatTest {

    @Test
    fun compoundIntentGuardSplitsAmpersandAndArabicSteps() {
        val enResult = CompoundIntentGuard.decompose("Open YouTube & search NLP")
        assertTrue(enResult.isCompound)
        assertEquals(2, enResult.steps.size)
        assertEquals("Open YouTube", enResult.steps[0].description)
        assertEquals("search NLP", enResult.steps[1].description)

        val arResult = CompoundIntentGuard.decompose("افتح اليوتيوب و ابحث عن nlp و افتح اول فيديو و اضغط لايك")
        assertTrue(arResult.isCompound)
        assertEquals(4, arResult.steps.size)
        assertEquals("افتح اليوتيوب", arResult.steps[0].description)
        assertEquals("ابحث عن nlp", arResult.steps[1].description)
        assertEquals("افتح اول فيديو", arResult.steps[2].description)
        assertEquals("اضغط لايك", arResult.steps[3].description)
    }

    @Test
    fun crashDiagnosticStoreRingBufferCapsAt100AndFormatsReport() {
        CrashDiagnosticStore.clearEvents()
        for (i in 1..120) {
            CrashDiagnosticStore.recordEvent("TEST", "event_$i")
        }
        val events = CrashDiagnosticStore.getEvents()
        assertEquals(CrashDiagnosticStore.MAX_EVENTS, events.size)
        assertEquals("event_21", events.first().message)
        assertEquals("event_120", events.last().message)

        CrashDiagnosticStore.updateRuntimeSnapshot(activeModel = "qwen3.5-2b.gguf", lastStep = "Step 1: Thinking")
        val report = CrashDiagnosticStore.buildDiagnosticReport(
            context = null,
            appVersion = "5.2.0 (17)",
            activeModel = "qwen3.5-2b.gguf",
            inferenceSource = "OFFLINE"
        )
        assertTrue(report.contains("App Version: 5.2.0 (17)"))
        assertTrue(report.contains("Active Model: configured"))
        assertFalse("Diagnostic exports must omit model filenames", report.contains("qwen3.5-2b.gguf"))
        assertTrue(report.contains("Last Agent Step: Step 1: Thinking"))
        assertTrue(report.contains("Event Ring Buffer (100/100)"))
        assertTrue(report.contains("[TEST] event_120"))
    }

    @Test
    fun nonGbnfDefaultPathAndSettingsToggle() {
        val settings = AppSettings(injectedPrefs = InMemorySharedPreferences())
        assertFalse(settings.strictGbnfGrammar)

        val engine = OnDeviceLlamaEngine()
        assertFalse(engine.strictGbnfGrammar)
        // When strictGbnfGrammar is false, effective grammar must be empty even if caller passes GBNF
        assertEquals("", engine.resolveEffectiveGrammar(PromptFormatter.ACTION_COMMAND_GBNF))
        assertEquals("", engine.resolveEffectiveGrammar(""))

        // When enabled in Settings, GBNF is honored
        settings.strictGbnfGrammar = true
        engine.strictGbnfGrammar = settings.strictGbnfGrammar
        assertEquals(PromptFormatter.ACTION_COMMAND_GBNF, engine.resolveEffectiveGrammar(""))
    }

    @Test
    fun promptFormatterTolerantJsonExtractionWorksWithoutGbnf() {
        val noisyOutput = """
            <think>User wants to open YouTube and search.</think>
            Sure, here is the next action:
            ```json
            {"thought":"Tap search icon","action":"ui_click","target":"#2","platform":"android","confidence":0.92}
            ```
        """.trimIndent()
        val parsed = PromptFormatter.parsePlanOrSingleAction(noisyOutput)
        assertTrue(parsed is com.silentexec.android.nlp.PlanOrAction.Action)
        val cmd = (parsed as com.silentexec.android.nlp.PlanOrAction.Action).actionCommand
        assertEquals("#2", cmd.target)
        assertEquals("ui_click", cmd.action.wireName)
    }

    @Test
    fun chatTelemetryFormatsExpectedBadge() {
        val telemetry = ChatTelemetry(
            tokensPerSec = 14.23,
            ttftSec = 0.84,
            tokenCount = 42,
            freeRamGb = "2.4GB",
            engineLabel = "Local (llama.cpp)"
        )
        assertEquals(
            "⚡ 14.2 tok/s · TTFT 0.8s · 42 tokens · Free RAM: 2.4GB · Engine: Local (llama.cpp)",
            telemetry.formatBadge()
        )
    }
}
