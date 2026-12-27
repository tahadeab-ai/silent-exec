package com.silentexec.android

import com.silentexec.android.exec.IndexedTreeLimits
import com.silentexec.android.exec.TreeCompressor
import com.silentexec.android.exec.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeCompressorTest {

    @Test
    fun indexedPlanningAndDispatchShareDepthAndNodeLimits() {
        val limits = IndexedTreeLimits
        assertEquals(4, limits.foldDepthAt(0))
        assertEquals(4, limits.foldDepthAt(36))
        assertEquals(3, limits.foldDepthAt(37))
        assertEquals(1, limits.foldDepthAt(39))
        assertEquals(0, limits.foldDepthAt(40))
        val boundary = IndexedTreeLimits.Budget()
        for (depth in 0..limits.MAX_DEPTH) assertTrue(boundary.visit(depth))
        assertFalse(boundary.incomplete)
        assertFalse(boundary.visit(limits.MAX_DEPTH + 1))
        assertTrue(boundary.incomplete)
        assertFalse(boundary.visit(0))
        val wide = IndexedTreeLimits.Budget()
        repeat(limits.MAX_NODES) { assertTrue(wide.visit(1)) }
        assertFalse(wide.incomplete)
        assertFalse(wide.visit(1))
        assertTrue(wide.incomplete)
    }


    @Test
    fun compress_foldsChildTextIntoClickableParentAndFormatsCompactLine() {
        val nodes = listOf(
            UiNodeSnapshot(
                id = 1,
                parentId = -1,
                className = "android.widget.LinearLayout",
                left = 40,
                top = 120,
                right = 1040,
                bottom = 240,
                isVisible = true,
                isClickable = true
            ),
            UiNodeSnapshot(
                id = 2,
                parentId = 1,
                className = "android.widget.TextView",
                text = "Search YouTube",
                left = 80,
                top = 140,
                right = 900,
                bottom = 220,
                isVisible = true,
                isClickable = false
            )
        )

        val compressed = TreeCompressor.compress(nodes, goalKeywords = listOf("YouTube"))
        assertEquals(1, compressed.size)
        val line = compressed[0].formatLine()
        assertTrue("Expected folded label in parent line, got: $line", line.contains("Search YouTube"))
        assertTrue("Expected clickable flag, got: $line", line.contains("clickable"))
        assertTrue("Expected center coordinates (540,180), got: $line", line.contains("(540,180)"))
        assertTrue("Expected 1-based index [1], got: $line", line.startsWith("[1] "))
    }

    @Test
    fun compress_capsOutputAt22NodesAndPrioritizesEditText() {
        val nodes = mutableListOf<UiNodeSnapshot>()
        for (i in 1..40) {
            nodes.add(
                UiNodeSnapshot(
                    id = i,
                    parentId = -1,
                    className = "android.widget.Button",
                    text = "Item $i",
                    left = 10,
                    top = i * 50,
                    right = 500,
                    bottom = i * 50 + 40,
                    isVisible = true,
                    isClickable = true
                )
            )
        }
        nodes.add(
            UiNodeSnapshot(
                id = 99,
                parentId = -1,
                className = "android.widget.EditText",
                contentDescription = "Search box",
                left = 40,
                top = 100,
                right = 1000,
                bottom = 200,
                isVisible = true,
                isClickable = true,
                isEditable = true
            )
        )

        val compressed = TreeCompressor.compress(nodes, goalKeywords = listOf("search"))
        assertEquals(22, compressed.size)
        val firstLine = compressed[0].formatLine()
        assertTrue("EditText should be prioritized first: $firstLine", firstLine.contains("EditText"))
        assertTrue(firstLine.contains("editable"))
    }

    @Test
    fun compress_appendsMoreBelowAndMoreAboveOnScrollableContainers() {
        val nodes = listOf(
            UiNodeSnapshot(
                id = 1,
                parentId = -1,
                className = "androidx.recyclerview.widget.RecyclerView",
                left = 0,
                top = 200,
                right = 1080,
                bottom = 2200,
                isVisible = true,
                isScrollable = true,
                canScrollForward = true,
                canScrollBackward = true
            ),
            UiNodeSnapshot(
                id = 2,
                parentId = -1,
                className = "android.widget.TextView",
                text = "",
                left = 0,
                top = 0,
                right = 0,
                bottom = 0,
                isVisible = false
            )
        )

        val lines = TreeCompressor.compressLines(nodes)
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("scrollable"))
        assertTrue(lines[0].contains("more-below"))
        assertTrue(lines[0].contains("more-above"))
        assertFalse(lines[0].contains("TextView"))
    }

    @Test
    fun structuralSearchControlsOutrankReadOnlyAndClickableResultTitlesWithoutChangingIdentity() {
        val results = (1..30).map { id ->
            UiNodeSnapshot(
                id = id, className = "android.widget.TextView",
                text = "Fixture result title $id (Search)", resourceId = "fixture:id/search_results",
                left = 0, top = 100 + 40 * id, right = 500, bottom = 140 + 40 * id,
                isClickable = id % 2 == 0
            )
        }
        val button = UiNodeSnapshot(
            id = 40, className = "android.widget.ImageButton",
            text = "A very long fixture toolbar label beyond thirty-two characters",
            contentDescription = "Search", resourceId = "fixture:id/toolbar_control",
            left = 800, top = 10, right = 900, bottom = 100, isClickable = true
        )
        val field = UiNodeSnapshot(
            id = 41, className = "android.widget.EditText",
            text = "A very long fixture editable value beyond thirty-two characters",
            resourceId = "fixture:id/searchField",
            left = 10, top = 110, right = 500, bottom = 180, isEditable = true
        )
        val output = TreeCompressor.compress(results + button + field)
        assertEquals(22, output.size)
        assertEquals(field.resourceId, output[0].resourceId)
        assertEquals(button.resourceId, output[1].resourceId)
        assertEquals(field.centerX, output[0].centerX)
        assertEquals(button.centerY, output[1].centerY)
        assertTrue(output[0].isEditable)
        assertTrue(output[0].hasStructuralSearchCue)
        assertTrue(output[1].hasStructuralSearchCue)
        assertFalse(output[0].isClickable)
        assertTrue(output[1].isClickable)
        assertFalse(output[1].isEditable)
        assertTrue(output[0].label.startsWith(field.text))
        assertTrue(output[1].label.endsWith("(Search)"))
        for (element in output.take(2)) {
            val line = element.formatUltraCompact()
            assertTrue(line.substringAfter(':').startsWith("Search: "))
            assertTrue(line.substringAfter(':').substringBeforeLast('(').length <= 32)
        }
        assertTrue(output[0].formatUltraCompact().endsWith("(input)"))
        assertTrue(output[1].formatUltraCompact().endsWith("(btn)"))
        assertEquals((1..22).toList(), output.map { it.index })
        assertFalse(output.drop(2).any { it.hasStructuralSearchCue || it.formatUltraCompact().substringAfter(':').startsWith("Search: ") })
        assertEquals(output, TreeCompressor.compress(results + button + field))
    }

    @Test
    fun arabicFoldedSearchDescriptionSurvivesTruncationWithoutMakingReadOnlyTextActionable() {
        val parent = UiNodeSnapshot(
            id = 1, className = "android.widget.FrameLayout",
            text = "وصف تجريبي طويل للغاية لعنصر شريط الأدوات",
            left = 0, top = 10, right = 100, bottom = 100, isClickable = true
        )
        val child = UiNodeSnapshot(
            id = 2, parentId = 1, contentDescription = "بحث",
            left = 10, top = 20, right = 90, bottom = 90
        )
        val readOnly = UiNodeSnapshot(
            id = 3, text = "بحث", left = 0, top = 200, right = 400, bottom = 250
        )
        val output = TreeCompressor.compress(listOf(parent, child, readOnly))
        assertEquals(2, output.size)
        assertTrue(output[0].label.endsWith(" | بحث"))
        assertTrue(output[0].formatUltraCompact().startsWith("1:Search: "))
        assertTrue(output[0].formatUltraCompact().endsWith("(btn)"))
        assertEquals("2:بحث(txt)", output[1].formatUltraCompact())
        assertFalse(output[1].isClickable)
        assertFalse(output[1].hasStructuralSearchCue)
        assertTrue(output[0].hasStructuralSearchCue)
        assertFalse(TreeCompressor.isStructuralSearch("نتائج البحث", "fixture:id/search_results"))
        assertFalse(TreeCompressor.isStructuralSearch("Research article", "fixture:id/research"))
        assertFalse(TreeCompressor.isStructuralSearch("Search results", "fixture:id/search_result_row"))
        assertFalse(TreeCompressor.isStructuralSearch("Fixture result title (Search)", ""))
        assertFalse(TreeCompressor.isStructuralSearch("Fixture result title | Search", ""))
        assertTrue(TreeCompressor.isStructuralSearch("بحث", ""))
        assertTrue(TreeCompressor.isStructuralSearch("Search", ""))
    }
}
