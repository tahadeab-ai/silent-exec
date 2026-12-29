package com.silentexec.android

import com.silentexec.android.core.SkillRegistry
import com.silentexec.android.core.SkillManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRegistryTest {

    @Test
    fun init_loadsAllElevenAutoInstalledSkillsAndToggles() {
        SkillRegistry.init(null)
        val skills = SkillRegistry.listSkills()
        assertEquals(11, skills.size)

        val expectedIds = setOf(
            "ui_navigator",
            "web_search",
            "doc_analyst",
            "vision_ocr",
            "device_control",
            "math_evaluator",
            "memory_notes",
            "task_planner",
            "text_stats",
            "csv_shape",
            "unit_convert"
        )
        assertEquals(expectedIds, skills.map { it.id }.toSet())
        assertTrue(skills.all { it.enabled })

        assertTrue(SkillRegistry.toggleSkill("web_search", false))
        assertFalse(SkillRegistry.listSkills().first { it.id == "web_search" }.enabled)
        assertTrue(SkillRegistry.toggleSkill("web_search", true))
    }

    @Test
    fun evalMath_computesExactArithmeticAndRejectsDivisionByZero() {
        assertEquals(30.0, SkillRegistry.evalMath("(15 + 5) * 3 / 2").getOrThrow(), 1e-6)
        assertEquals(20.0, SkillRegistry.evalMath("sqrt(144) + 2^3").getOrThrow(), 1e-6)
        assertTrue(SkillRegistry.evalMath("10 / 0").isFailure)
        assertEquals("42", SkillRegistry.executeSkillTool("eval_math", "6 * 7").getOrThrow())
    }

    @Test
    fun localCommandsAreTypedAndNoPhantomToolsAreAdvertised() {
        SkillRegistry.init(null)
        val command = SkillRegistry.resolveLocalChatTool("/skill text_stats مرحبا world", ar = true)!!
        assertTrue(command.succeeded)
        assertEquals("text_stats", command.toolName)
        assertTrue(command.text.contains("الكلمات: 2"))
        assertTrue(SkillRegistry.resolveLocalChatTool("/skill text_stats  a ")!!.text.contains("code points: 3"))
        assertEquals("5000 m", SkillRegistry.resolveLocalChatTool("/skill unit_convert 5 km to m")!!.text)
        assertEquals("5000 m", SkillRegistry.resolveLocalChatTool("convert 5 km to m")!!.text)
        assertEquals("5000 m", SkillRegistry.resolveLocalChatTool("حوّل ٥ km إلى m")!!.text)
        assertNull(SkillRegistry.resolveLocalChatTool("convert 5 pdf to doc"))
        assertNull(SkillRegistry.resolveLocalChatTool("convert 5 km to m then send it"))
        assertFalse(SkillRegistry.resolveLocalChatTool("/skill analyze_document any.pdf")!!.succeeded)
        assertFalse(SkillRegistry.resolveLocalChatTool("/skill device_control settings")!!.succeeded)
        assertFalse(SkillRegistry.resolveLocalChatTool("/skill web_search query")!!.succeeded)
        assertFalse(SkillRegistry.resolveLocalChatTool("/skill unknown_tool")!!.succeeded)
        assertNull(SkillRegistry.resolveLocalChatTool("Explain /skill text_stats"))
        assertNull(SkillRegistry.resolveLocalChatTool("2026-12-29"))
        assertTrue(SkillRegistry.isExplicitNoteCommand("/skill save_note explicit note"))
        assertNull(SkillRegistry.resolveLocalChatTool("/skill save_note explicit note"))
        assertEquals("42", SkillRegistry.resolveLocalChatTool("=6 * 7")!!.text)
        val summary = SkillRegistry.formatEnabledSkillsPromptSummary()
        assertFalse(summary.contains("analyze_document"))
        assertFalse(summary.contains("device_control"))
        assertFalse(summary.contains("web_search"))
    }

    @Test
    fun togglesAreEnforcedAndEmptyOcrDoesNotReportRead() {
        SkillRegistry.init(null)
        try {
            assertTrue(SkillRegistry.toggleSkill("text_stats", false))
            assertFalse(SkillRegistry.resolveLocalChatTool("/skill text_stats sample")!!.succeeded)
            assertTrue(SkillRegistry.executeSkillTool("text_stats", "sample").isFailure)
            assertNull(SkillRegistry.detectAndRunChatSkill("read image", hasImageAttachment = true))
            assertTrue(SkillRegistry.detectAndRunChatSkill(
                "read image", hasImageAttachment = true, imageExtractedChars = 12
            )!!.first.contains("12"))
            assertTrue(SkillRegistry.toggleSkill("vision_ocr", false))
            assertNull(SkillRegistry.detectAndRunChatSkill(
                "read image", hasImageAttachment = true, imageExtractedChars = 12
            ))
            assertTrue(SkillRegistry.toggleSkill("doc_analyst", false))
            assertNull(SkillRegistry.formatDocAnalystBadge(20))
        } finally {
            SkillRegistry.toggleSkill("text_stats", true)
            SkillRegistry.toggleSkill("vision_ocr", true)
            SkillRegistry.toggleSkill("doc_analyst", true)
        }
    }

    @Test
    fun rejectsRecursiveAndNonFiniteMath() {
        assertTrue(SkillRegistry.evalMath("-".repeat(100) + "1").isFailure)
        assertTrue(SkillRegistry.evalMath("sqrt(-1)").isFailure)
        assertTrue(SkillRegistry.evalMath("2^10000").isFailure)
        assertTrue(SkillRegistry.evalMath("1".repeat(513)).isFailure)
    }

    @Test
    fun upgradesValidEightSkillFileWithoutReEnablingOrOverwritingCustomSkills() {
        val current = SkillRegistry.DEFAULT_BUILTINS
        val oldBuiltins = current.take(8).map {
            if (it.id == "web_search") it.copy(enabled = false, description = "stale metadata") else it
        }
        val custom = SkillManifest(id = "custom_12345678", name = "Custom", description = "Kept",
            toolName = "custom_12345678", enabled = false, instructions = "user preferences")
        val collision = SkillManifest(id = "text_stats", name = "Impersonator", description = "Not a built-in",
            toolName = "arbitrary_action", enabled = false)
        // Use the actual serialized legacy shape, not only an in-memory list.
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val oldSaved = json.decodeFromString<List<SkillManifest>>(json.encodeToString(oldBuiltins + custom + collision))
        val migrated = SkillRegistry.mergeInstalledSkills(current, oldSaved)
        assertEquals(12, migrated.size)
        assertEquals(12, migrated.map { it.id }.distinct().size)
        val web = migrated.first { it.id == "web_search" }
        assertFalse(web.enabled)
        assertEquals(current.first { it.id == web.id }.description, web.description)
        val stats = migrated.first { it.id == "text_stats" }
        assertTrue(stats.enabled && stats.isBuiltIn)
        assertEquals("text_stats", stats.toolName)
        assertEquals(custom, migrated.first { it.id == custom.id })
        // Restart after persistence preserves all flags, metadata and custom fields.
        val reloaded = json.decodeFromString<List<SkillManifest>>(json.encodeToString(migrated))
        assertEquals(migrated, SkillRegistry.mergeInstalledSkills(current, reloaded))
        val duplicate = oldSaved + web.copy(enabled = true)
        assertFalse(SkillRegistry.mergeInstalledSkills(current, duplicate).first { it.id == "web_search" }.enabled)
    }
}
