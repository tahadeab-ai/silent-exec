package com.silentexec.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Unified Design Tokens & Proportions for SilentExec v5.9.0 across all 3 tabs
 * (Chat, Models, Settings).
 */
object DesignTokens {
    val HeaderButtonSize = 38.dp
    val HeaderIconSize = 20.dp
    val PrimaryButtonHeight = 44.dp
    val PrimaryButtonShape = RoundedCornerShape(12.dp)
    val CompactButtonHeight = 36.dp
    val CompactButtonShape = RoundedCornerShape(10.dp)
    val CardShape = RoundedCornerShape(16.dp)
    val ComposerShape = RoundedCornerShape(24.dp)
    val HairlineBorder = 0.75.dp
    val BottomNavHeight = 68.dp
    val ScreenHorizontalPadding = 16.dp
    val CardSpacing = 12.dp

    val OledObsidian = Color(0xFF05070B)
    val GlassCard = Color(0xFF10131C)
    val GlassBorder = Color(0xFF1E2433)
    val IndigoAccent = Color(0xFF6366F1)
    val VioletAccent = Color(0xFF818CF8)
}
