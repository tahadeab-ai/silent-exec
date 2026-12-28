package com.silentexec.android.exec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeCompressorOriginsTest {
    private fun node(id: Int, parent: Int = -1, label: String = "", left: Int = 0, top: Int = 0,
                     clickable: Boolean = false, editable: Boolean = false, visible: Boolean = true,
                     clazz: String = "android.widget.TextView", resource: String = "") =
        UiNodeSnapshot(id = id, parentId = parent, className = clazz, text = label,
            resourceId = resource, left = left, top = top, right = left + 100, bottom = top + 40,
            isVisible = visible, isClickable = clickable, isEditable = editable)

    private fun element(index: Int, clazz: String, label: String, x: Int, y: Int,
                        clickable: Boolean, editable: Boolean, resource: String = "") =
        CompressedUiElement(index, clazz, label, x, y, clickable, editable, false, false,
            false, false, resource)

    @Test fun legacyGoldenOutputRetainsFoldingScoringDedupAndStableOrder() {
        val tree = listOf(
            node(1),
            node(2, 1, "Catalog", 10, 100, clickable = true, clazz = "android.widget.Button", resource = "fixture:id/c"),
            node(3, 2, "Detail", 10, 100),
            node(4, 1, "Catalog | Detail", 11, 101, clickable = true, clazz = "android.widget.Button", resource = "fixture:id/duplicate"),
            node(5, 1, "Search", 100, 300, editable = true, clazz = "android.widget.EditText"),
            node(6, 1, "Hidden", 0, 0, clickable = true, visible = false),
            node(7, 1, "Exit", 20, 100, clickable = true, clazz = "android.widget.Button")
        )
        val expected = listOf(
            element(1, "EditText", "Search", 150, 320, false, true),
            element(2, "Button", "Catalog | Detail", 60, 120, true, false, "fixture:id/c"),
            element(3, "Button", "Exit", 70, 120, true, false)
        )
        val plain = TreeCompressor.compress(tree, viewportHeight = 800)
        val detail = TreeCompressor.compressWithOrigins(tree, viewportHeight = 800)
        assertEquals(expected, plain)
        assertEquals(plain, detail.offered.map { it.element })
        assertEquals(listOf(5, 2, 7), detail.offered.map { it.sourceId })
        assertEquals(listOf(2, 4, 5, 7), detail.preDedup.map { it.sourceId })
        assertEquals("Catalog | Detail", detail.preDedup.single { it.sourceId == 2 }.element.label)
        assertTrue(detail.preDedup.all { it.element.index == 0 })
        assertFalse(detail.toString().contains("Catalog"))
        assertTrue(runCatching { (detail.preDedup as MutableList<OriginAwareCandidate>).clear() }.isFailure)
    }

    @Test fun capAndKeywordsChangeOfferedButDoNotHidePreDedupCandidates() {
        val tree = listOf(node(1, label = "One", left = 10, top = 100, clickable = true),
            node(2, label = "Two", left = 10, top = 100, clickable = true))
        val detail = TreeCompressor.compressWithOrigins(tree, goalKeywords = listOf("Two"), viewportHeight = 800, maxElements = 1)
        assertEquals(listOf(2), detail.offered.map { it.sourceId })
        assertEquals(listOf(1, 2), detail.preDedup.map { it.sourceId })
        assertEquals(TreeCompressor.compress(tree, listOf("Two"), 800, 1), detail.offered.map { it.element })
        assertEquals(TreeCompressor.compress(tree, maxElements = 0),
            TreeCompressor.compressWithOrigins(tree, maxElements = 0).offered.map { it.element })
        assertTrue(TreeCompressor.compressWithOrigins(emptyList()).preDedup.isEmpty())
        assertTrue(TreeCompressor.compressWithOrigins(emptyList()).offered.isEmpty())
    }
}
