package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionJson
import com.silentexec.android.core.ActionType
import com.silentexec.android.core.Platform
import com.silentexec.android.exec.NoProgressGuard
import com.silentexec.android.exec.ScreenObservation
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NoProgressEffectiveActionKeyTest {
    private fun guard() = NoProgressGuard().apply {
        observe(ScreenObservation("com.example.fixture", listOf("19:First(input)", "20:Second(input)"),
            indexedTargets = setOf(19, 20), editableTargets = setOf(19, 20)))
    }

    @Test fun equivalentParsedUiTypeDefaultsAndAliasesCannotBypassRepeatKey() {
        val g = guard()
        val first = ActionJson.fromLlmJson("""{"action":"type","id":19,"text":"fixture"}""")
        val aliases = listOf(
            """{"action":"ui_type","target":"fixture","args":{"field":"[019]","enter":false},"platform":"any"}""",
            """{"action":"type","text":"fixture","args":{"id":"19","enter":null,"unused":"ignored"},"platform":"android"}""",
            """{"action":"type","id":19,"text":"fixture","enter":false,"platform":"pc"}"""
        ).map(ActionJson::fromLlmJson)
        assertEquals(ActionType.UI_TYPE, first.action)
        g.recordRejected(first)
        for (alias in aliases) assertTrue(g.hasRejected(alias))
    }

    @Test fun actualTextFieldAndSubmissionChangesRemainDifferent() {
        val g = guard()
        val original = ActionJson.fromLlmJson("""{"action":"type","id":19,"text":"fixture"}""")
        g.recordRejected(original)
        for (json in listOf(
            """{"action":"type","id":19,"text":"fixture","enter":true}""",
            """{"action":"type","id":20,"text":"fixture"}""",
            """{"action":"type","id":19,"text":"fixture "}""",
            """{"action":"type","id":19,"text":"Fixture"}""",
            """{"action":"type","text":"fixture","args":{"field":"whatsapp:search-only"}}""",
            """{"action":"type","text":"fixture","args":{"field":"","id":"#19"}}"""
        )) assertFalse(g.hasRejected(ActionJson.fromLlmJson(json)))
    }

    @Test fun focusDefaultAndTextPrecedenceMatchActualExecutorWithoutCollapsingSpecialField() {
        val g = guard()
        val typed = ActionCommand(ActionType.UI_TYPE, target = "literal", args = JsonObject(mapOf(
            "text" to JsonPrimitive("ignored"),
            "field" to JsonPrimitive(""), "id" to JsonPrimitive("#19")
        )))
        g.recordRejected(typed)
        assertTrue(g.hasRejected(ActionCommand(ActionType.UI_TYPE, target = "literal",
            args = JsonObject(mapOf("field" to JsonNull, "enter" to JsonPrimitive(false))))))
        assertTrue(g.hasRejected(ActionCommand(ActionType.UI_TYPE, target = " ",
            args = JsonObject(mapOf("text" to JsonPrimitive("literal"))))))
        assertFalse(g.hasRejected(ActionCommand(ActionType.UI_TYPE, target = "literal",
            args = JsonObject(mapOf("id" to JsonPrimitive("#19"))))))
        val special = ActionCommand(ActionType.UI_TYPE, target = "name", args =
            JsonObject(mapOf("field" to JsonPrimitive("whatsapp:search-only"))))
        g.recordRejected(special)
        assertFalse(g.hasRejected(special.copy(args =
            JsonObject(mapOf("field" to JsonPrimitive(" whatsapp:search-only "))))))
    }

    @Test fun malformedConsumedArgumentRetainsRawKeyAndCannotEqualValidDefault() {
        val g = guard()
        val valid = ActionCommand(ActionType.UI_TYPE, target = "fixture")
        val malformed = valid.copy(args = JsonObject(mapOf("enter" to JsonObject(emptyMap()))))
        g.recordRejected(valid)
        assertFalse(g.hasRejected(malformed))
        g.recordRejected(malformed)
        assertTrue(g.hasRejected(malformed.copy(platform = Platform.ANY)))
        val malformedField = valid.copy(args = JsonObject(mapOf("field" to JsonObject(emptyMap()))))
        assertFalse(g.hasRejected(malformedField))
    }

    @Test fun platformMetadataDoesNotCreateNewAndroidRetryButTargetsAndNewWindowStillDo() {
        val g = guard()
        val tap = ActionCommand(ActionType.UI_CLICK, target = "#19", platform = Platform.ANDROID)
        g.recordRejected(tap)
        assertTrue(g.hasRejected(tap.copy(platform = Platform.ANY)))
        assertTrue(g.hasRejected(tap.copy(platform = Platform.PC)))
        assertFalse(g.hasRejected(tap.copy(target = "#20", platform = Platform.ANY)))
        g.observe(ScreenObservation("com.example.other", listOf("19:First(input)"),
            indexedTargets = setOf(19), editableTargets = setOf(19)))
        assertFalse(g.hasRejected(tap))
    }
}
