package com.silentexec.android

import com.silentexec.android.core.SkillRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRegistryTest {

    @Test
    fun init_loadsAllEightAutoInstalledSkillsAndToggles() {
        SkillRegistry.init(null)
        val skills = SkillRegistry.listSkills()
        assertEquals(8, skills.size)

        val expectedIds = setOf(
            "ui_navigator",
            "web_search",
            "doc_analyst",
            "vision_ocr",
            "device_control",
            "math_evaluator",
            "memory_notes",
            "task_planner"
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
}
