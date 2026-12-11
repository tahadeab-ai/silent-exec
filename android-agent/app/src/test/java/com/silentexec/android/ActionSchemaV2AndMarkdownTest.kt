package com.silentexec.android

import androidx.compose.ui.graphics.Color
import com.silentexec.android.ui.components.formatRichInline
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.AppSettings
import com.silentexec.android.core.ExecutionMode
import com.silentexec.android.core.Platform
import com.silentexec.android.exec.AccessibilityAgentEngine
import com.silentexec.android.exec.AgentActionResult
import com.silentexec.android.exec.AgentTraceEvent
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.nlp.PlanOrAction
import com.silentexec.android.nlp.PromptFormatter
import com.silentexec.android.ui.components.MarkdownParser
import com.silentexec.android.ui.components.MdSegment
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionSchemaV2AndMarkdownTest {

    @Test
    fun flatActionSchemaV2ParsesTapTypeAndSynonymsWithoutOptionalFields() {
        val tapCmd = ActionJson.fromLlmJson("""{"action":"tap","id":4}""")
        assertEquals(ActionType.UI_CLICK, tapCmd.action)
        assertEquals("#4", tapCmd.target)
        assertEquals(Platform.ANDROID, tapCmd.platform)
        assertEquals(0.85, tapCmd.confidence, 0.001)

        val typeCmd = ActionJson.fromLlmJson("""{"action":"type","id":2,"text":"NLP","enter":true}""")
        assertEquals(ActionType.UI_TYPE, typeCmd.action)
        assertEquals("NLP", typeCmd.target)
        val argsObj = typeCmd.args as JsonObject
        assertEquals("#2", argsObj["field"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, argsObj["enter"]?.jsonPrimitive?.booleanOrNull)

        assertEquals(ActionType.UI_CLICK, ActionJson.fromLlmJson("""{"action":"click","target":"[7]"}""").action)
        assertEquals("#7", ActionJson.fromLlmJson("""{"action":"click","target":"[7]"}""").target)
        assertEquals(ActionType.UI_TYPE, ActionJson.fromLlmJson("""{"action":"input","node_id":3,"text":"hello"}""").action)
        assertEquals(ActionType.OPEN_ANDROID_APP, ActionJson.fromLlmJson("""{"action":"open","target":"YouTube"}""").action)
        assertEquals(ActionType.UI_SCROLL, ActionJson.fromLlmJson("""{"action":"scroll_down"}""").action)
        assertEquals("down", ActionJson.fromLlmJson("""{"action":"scroll_down"}""").target)
        assertEquals(ActionType.WAIT, ActionJson.fromLlmJson("""{"action":"wait"}""").action)
        val doneCmd = ActionJson.fromLlmJson("""{"action":"finish","msg":"All good"}""")
        assertEquals(ActionType.DONE, doneCmd.action)
        assertEquals("All good", doneCmd.target)

        val parsed = PromptFormatter.parsePlanOrSingleAction("""{"action":"tap","id":5}""")
        assertTrue(parsed is PlanOrAction.Action)
        assertEquals("#5", (parsed as PlanOrAction.Action).actionCommand.target)
    }

    @Test
    fun modelMarkdownImagesUseLocalizedTextWithoutLinkAnnotations() {
        val body = "Before ![Map preview](https://example.invalid/map.png) after"
        val en = formatRichInline(body, Color.Blue, isArabic = false)
        assertEquals("Before Image not loaded: Map preview after", en.text)
        assertTrue(en.getLinkAnnotations(0, en.length).isEmpty())

        val ar = formatRichInline("![](content://fixture/hidden)", Color.Blue, isArabic = true)
        assertEquals("لم تُحمّل الصورة", ar.text)
        assertTrue(ar.getLinkAnnotations(0, ar.length).isEmpty())

        val link = formatRichInline("[Help](https://example.invalid/help)", Color.Blue, isArabic = false)
        assertEquals(1, link.getLinkAnnotations(0, link.length).size)
    }

    @Test
    fun markdownParserExtractsTablesHorizontalRulesAndCodeBlocks() {
        val md = """
            Here is the **Missing `batch_size` in matmul:** summary:
            ---
            | Layer | Shape |
            | --- | --- |
            | QKV | [B, 8, 64] |
            | Out | [B, 512] |
            
            ```python
            def forward(x):
                return x * 2
            ```
        """.trimIndent()

        val segments = MarkdownParser.splitMarkdownBlocks(md)
        assertTrue(segments.any { it is MdSegment.TextBlock && it.text.contains("Missing `batch_size` in matmul:") })
        assertTrue(segments.any { it is MdSegment.HorizontalRule })

        val table = segments.filterIsInstance<MdSegment.TableBlock>().firstOrNull()
        assertTrue(table != null)
        assertEquals(listOf("Layer", "Shape"), table!!.headers)
        assertEquals(2, table.rows.size)
        assertEquals(listOf("QKV", "[B, 8, 64]"), table.rows[0])

        val code = segments.filterIsInstance<MdSegment.CodeBlock>().firstOrNull()
        assertTrue(code != null)
        assertEquals("python", code!!.language)
        assertTrue(code.code.contains("def forward(x):"))
    }

    @Test
    fun accessibilityAgentEngine_step1AdvancesAndEmitsRawOutputOnParseFailure() {
        val settings = AppSettings().apply {
            executionMode = ExecutionMode.SILENT
            fastRouterEnabled = false
        }
        val events = mutableListOf<AgentTraceEvent>()
        val engine = AccessibilityAgentEngine(
            settings = settings,
            observer = {
                ScreenObservation(
                    packageName = "com.google.android.youtube",
                    elements = listOf("[1] ImageView \"Search\" clickable (950,150)")
                )
            },
            performer = { _, _ -> AgentActionResult(true, "ok") },
            customDecider = {
                // Invalid output to verify Failed carries step=1 and rawOutput
                "not valid json at all"
            },
            settleDelayMs = 0L
        )
        engine.run("Open YouTube & search NLP") { events.add(it) }

        val failed = events.filterIsInstance<AgentTraceEvent.Failed>().firstOrNull()
        assertTrue(failed != null)
        assertEquals(1, failed!!.step)
        assertEquals("not valid json at all", failed.rawOutput)
    }
}
