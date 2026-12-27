package com.silentexec.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayPresentationGeometryTest {
    @Test
    fun panelWidthIsCompactAndFitsNarrowScreens() {
        assertEquals(840, OverlayPresentation.panelWidthPx(1080, 3f, 280))
        assertEquals(552, OverlayPresentation.panelWidthPx(600, 2f, 300))
        assertEquals(1, OverlayPresentation.panelWidthPx(24, 2f, 300))
    }

    @Test
    fun expandedOverlayCannotBeAnchoredOutOfView() {
        assertEquals(108, OverlayPresentation.clampStartOffset(1000, 720, 600, 12))
        assertEquals(12, OverlayPresentation.clampStartOffset(-50, 720, 600, 12))
        assertEquals(44, OverlayPresentation.clampStartOffset(44, 720, 600, 12))
        assertEquals(2, OverlayPresentation.clampStartOffset(100, 320, 316, 12))
    }

    @Test
    fun rtlUsesStartRelativeDragCoordinates() {
        assertEquals(36, OverlayPresentation.horizontalDelta(36, false))
        assertEquals(-36, OverlayPresentation.horizontalDelta(36, true))
        assertEquals(20, OverlayPresentation.horizontalDelta(-20, true))
    }
}
