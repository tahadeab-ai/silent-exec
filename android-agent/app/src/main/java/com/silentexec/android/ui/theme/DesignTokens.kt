package com.silentexec.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Shared Android visual rhythm. Visual glyphs and fills can be compact;
 * interactive hit regions must remain at least [MinimumTouchTarget].
 */
object DesignTokens {
    val SpacingXs = 4.dp
    val SpacingSm = 8.dp
    val SpacingMd = 12.dp
    val SpacingLg = 16.dp
    val MinimumTouchTarget = 48.dp
    val IconSize = 20.dp
    val NavigationIconSize = 22.dp
    val ControlVisualSize = 36.dp

    val HeaderButtonSize = MinimumTouchTarget
    val HeaderIconSize = IconSize
    val PrimaryButtonHeight = MinimumTouchTarget
    val PrimaryButtonShape = RoundedCornerShape(12.dp)
    val CompactButtonHeight = MinimumTouchTarget
    val CompactButtonShape = RoundedCornerShape(10.dp)
    val InnerControlShape = RoundedCornerShape(10.dp)
    val CardShape = RoundedCornerShape(12.dp)
    val ComposerShape = RoundedCornerShape(16.dp)
    val HairlineBorder = 1.dp
    // Minimum content height; system navigation insets are added separately.
    val BottomNavHeight = 56.dp
    val ScreenHorizontalPadding = SpacingLg
    val CardSpacing = SpacingSm

    val OledObsidian = Color(0xFF05070B)
    val GlassCard = Color(0xFF10131C)
    val GlassBorder = Color(0xFF1E2433)
    val IndigoAccent = Color(0xFF6366F1)
    val VioletAccent = Color(0xFF818CF8)
}
