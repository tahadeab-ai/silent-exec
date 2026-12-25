package com.silentexec.android

import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.CompressedUiElement
import com.silentexec.android.exec.IndexedPlanningWindow
import com.silentexec.android.exec.ScreenObservation
import com.silentexec.android.exec.WhatsAppSearchPlanner as Planner
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class WhatsAppSearchPlannerTest {
    private val pkg = "com.whatsapp"
    private fun node(id: Int, resource: String, label: String = "Search", clickable: Boolean = true, editable: Boolean = false) =
        CompressedUiElement(id, "View", label, id * 10, 20, clickable, editable, false,
            false, false, false, resource)
    private fun obs(nodes: List<CompressedUiElement>, packageName: String = pkg,
                    clickable: Set<Int> = nodes.mapIndexedNotNull { i,n -> (i+1).takeIf { n.isClickable } }.toSet(),
                    editable: Set<Int> = nodes.mapIndexedNotNull { i,n -> (i+1).takeIf { n.isEditable } }.toSet()) =
        ScreenObservation(packageName, emptyList(), planningWindow = IndexedPlanningWindow(packageName, 9, 1, nodes),
            clickableTargets = clickable, editableTargets = editable)
    private fun advance(d: Planner.Decision) = d as Planner.Decision.Advance
    @Test fun parseOnlyFreshExactBilingualSearch() {
        assertEquals("أحمد علي", Planner.parse("افتح واتساب وابحث عن أحمد علي", true, false))
        assertEquals("Ahmad Ali", Planner.parse("Open WhatsApp and search for Ahmad Ali.", true, false))
        for (g in listOf("Don't open WhatsApp and search for Ahmad", "open whatsapp and search for Ahmad then send",
            "افتح واتساب وابحث عن أحمد و أرسل", "Open WhatsApp Business and search for Ahmad",
            "Open WhatsApp", "Open WhatsApp and search for احمد 123")) {
            assertNull(g, Planner.parse(g,true,false))
        }
        assertNull(Planner.parse("Open WhatsApp and search for Ahmad",false,false))
        assertNull(Planner.parse("Open WhatsApp and search for Ahmad",true,true))
    }
    @Test fun explicitAlternativesFallThroughAndCannotBypassParsing() {
        val field = node(8, "com.whatsapp:id/search_src_text", editable = true)
        val alternatives = listOf(
            "Nora or Mina", "Nora OR Mina", "either Nora Mina", "Nora versus Mina",
            "نور أو سلمى", "نور او سلمى", "نور أَوْ سلمى", "نور ا\u0654و سلمى"
        )
        for (name in alternatives) {
            assertNull(name, Planner.parse("Open WhatsApp and search for $name", true, false))
            assertNull(name, Planner.parse("افتح واتساب وابحث عن $name", true, false))
            assertTrue(name, Planner.plan(name, Planner.Phase.ENTER_QUERY, obs(listOf(field))) is Planner.Decision.Stop)
        }
    }

    @Test fun conjunctionPrefixedCommandsCannotBecomeLiteralNames() {
        val field = node(8, "com.whatsapp:id/search_src_text", editable = true)
        for (verb in listOf("وافتح", "وأفتح", "واضغط", "وإضغط", "واتصل", "وأرسل", "وإرسل", "واحذف", "وابحث", "وَأَفْتَح", "وَاضْغَط", "و ارسل", "then call")) {
            val name = "أحمد $verb"
            for (prefix in listOf("Open WhatsApp and search for", "افتح واتساب وابحث عن")) {
                assertNull(name, Planner.parse("$prefix $name", true, false))
            }
            assertTrue(name, Planner.plan(name, Planner.Phase.ENTER_QUERY, obs(listOf(field))) is Planner.Decision.Stop)
        }
    }

    @Test fun validMultiwordNamesPreserveSpellingMarksAndSpacing() {
        val field = node(8, "com.whatsapp:id/search_src_text", editable = true)
        for (name in listOf("Nora Mina", "Nora  Mina", "No\u0301ra Mina", "نُور سلمى", "نُور  سلمى", "وليد", "وِسام", "وائل علي", "وسام وليد")) {
            assertEquals(name, Planner.parse("Open WhatsApp and search for $name", true, false))
            assertEquals(name, Planner.parse("افتح واتساب وابحث عن $name", true, false))
            val type = advance(Planner.plan(name, Planner.Phase.ENTER_QUERY, obs(listOf(field))))
            assertEquals(ActionType.UI_TYPE, type.action.action)
            assertEquals(name, type.action.target)
        }
    }

    @Test fun exactPackageThenUniqueSearchControlThenVerifiedField() {
        for (name in listOf("Ahmad Ali", "أحمد علي")) {
            val launch=advance(Planner.plan(name,Planner.Phase.ENTER_APP,ScreenObservation("fixture", emptyList())))
            assertEquals(ActionType.OPEN_ANDROID_APP,launch.action.action)
            assertEquals(pkg,launch.action.target)
            assertEquals(Planner.Phase.OPEN_SEARCH,launch.nextPhase)
            val click=advance(Planner.plan(name,Planner.Phase.OPEN_SEARCH,obs(listOf(
                node(13,"com.whatsapp:id/other","Search"), node(17,"com.whatsapp:id/menuitem_search","بحث")))))
            assertEquals(ActionType.UI_CLICK,click.action.action)
            assertEquals("#2",click.action.target)
            assertEquals(Planner.Phase.ENTER_QUERY,click.nextPhase)
            val type=advance(Planner.plan(name,Planner.Phase.ENTER_QUERY,obs(listOf(
                node(19,"com.whatsapp:id/compose_text",editable=true), node(21,"com.whatsapp:id/search_src_text",editable=true)))))
            assertEquals(ActionType.UI_TYPE,type.action.action)
            assertEquals(name,type.action.target)
            assertEquals("#2",(type.action.args as JsonObject)["field"]?.jsonPrimitive?.content)
            assertNull(type.nextPhase)
        }
    }
    @Test fun rejectsUntrustedLabelsMismatchedPackagesAndAmbiguousControls() {
        val button=node(4,"com.whatsapp:id/menuitem_search")
        for (o in listOf(
            ScreenObservation(pkg,emptyList()),
            obs(listOf(node(2,"com.whatsapp:id/message","Search"))),
            obs(listOf(node(2,"other:id/menuitem_search"))),
            obs(listOf(button,button.copy(index=5))),
            obs(listOf(button),clickable=emptySet()),
            obs(listOf(button),packageName="fixture"),
            obs(listOf(button)).copy(planningWindow=IndexedPlanningWindow("other",9,1,listOf(button))))) {
            assertTrue(Planner.plan("Ahmad",Planner.Phase.OPEN_SEARCH,o) is Planner.Decision.Stop)
        }
    }
    @Test fun noTypeInMessageComposerOrMissingOrAmbiguousSearchField() {
        val field=node(8,"com.whatsapp:id/search_src_text",editable=true)
        for (o in listOf(obs(listOf(node(7,"com.whatsapp:id/compose_text",editable=true))),
            obs(listOf(field.copy(isEditable=false))),obs(listOf(field,field.copy(index=9))),
            obs(listOf(field),editable=emptySet()),ScreenObservation("",emptyList()))) {
            assertTrue(Planner.plan("أحمد",Planner.Phase.ENTER_QUERY,o) is Planner.Decision.Stop)
        }
        assertTrue(Planner.plan("Ahmad then send",Planner.Phase.ENTER_QUERY,obs(listOf(field))) is Planner.Decision.Stop)
    }

    @Test fun alreadyOpenSearchUsesUniqueFieldWithoutClickAndRejectsDuplicates() {
        val field = node(8, "com.whatsapp:id/search_src_text", editable = true)
        for (phase in listOf(Planner.Phase.ENTER_APP, Planner.Phase.OPEN_SEARCH)) {
            val result = advance(Planner.plan("أحمد", phase, obs(listOf(field))))
            assertEquals(ActionType.UI_TYPE, result.action.action)
            assertEquals("أحمد", result.action.target)
            assertNull(result.nextPhase)
            assertTrue(Planner.plan("أحمد", phase, obs(listOf(field, field.copy(index = 9)))) is Planner.Decision.Stop)
            assertTrue(Planner.plan("أحمد", phase, obs(listOf(field), editable = emptySet())) is Planner.Decision.Stop)
        }
    }
}
