package com.silentexec.android

import com.silentexec.android.core.ActionCommand
import com.silentexec.android.core.ActionType
import com.silentexec.android.exec.SensitiveScreenGuard
import com.silentexec.android.exec.TreeCompressor
import com.silentexec.android.exec.UiNodeSnapshot
import org.junit.Assert.*
import org.junit.Test

/** Guard the pre-search-cue compression contract; no claim of complete raw-screen safety. */
class TreeCompressorSafetyCompatibilityTest {
    private fun node(id: Int, text: String = "", resourceId: String = "",
        clickable: Boolean = false, editable: Boolean = false) = UiNodeSnapshot(
        id = id, className = if (editable) "EditText" else "Button",
        text = text, resourceId = resourceId,
        left = 100, top = 1150, right = 200, bottom = 1250,
        isClickable = clickable, isEditable = editable
    )

    @Test fun searchResourceDoesNotErasePaymentMarkerWithinOriginalLabelBudget() {
        val original = "x".repeat(24) + "pay now"
        val element = TreeCompressor.compressForAgent(listOf(
            node(1, text = original, resourceId = "fixture:id/search_button", clickable = true)
        )).nodeMap.values.single()
        val row = element.formatUltraCompact()
        assertEquals("1:$original(btn)", row)
        val request = checkNotNull(SensitiveScreenGuard.evaluate(1,
            ActionCommand(ActionType.UI_CLICK, target = "#1"), null, uiStrings = listOf(row)))
        assertTrue(request.reason.contains("Payment screen detected ('pay now')"))
    }

    @Test fun legacyWhatsAppSearchResourceFallbackRetainsExactRow() {
        val element = TreeCompressor.compressForAgent(listOf(
            node(1, resourceId = "com.whatsapp:id/search_button", clickable = true)
        )).nodeMap.values.single()
        assertEquals("1:search_button(btn)", element.formatUltraCompact())
    }

    @Test fun originalRankingDoesNotPromoteSearchAbovePaymentFieldInThisCappedFixture() {
        val rows = TreeCompressor.compress(listOf(
            node(1, text = "pay now", editable = true),
            node(2, resourceId = "fixture:id/search_button", clickable = true)
        ), maxElements = 1)
        assertEquals(1, rows.size)
        assertEquals("1:pay now(input)", rows.single().formatUltraCompact())
        assertNotNull(SensitiveScreenGuard.evaluate(1, null, null,
            uiStrings = rows.map { it.formatUltraCompact() }))
    }
}
