package com.silentexec.android.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.silentexec.android.ui.theme.DesignTokens

/**
 * A subdued, static active-state accent. The component has no independent timer
 * or continuous ambient animation; actual progress remains in the state UI.
 */
@Composable
fun AmbientRadialGlow(
    isActive: Boolean,
    modifier: Modifier = Modifier,
    accentColor: Color = DesignTokens.IndigoAccent,
    secondaryColor: Color = DesignTokens.VioletAccent
) {
    if (!isActive) return
    Canvas(modifier = modifier.fillMaxSize()) {
        val center = Offset(size.width * 0.5f, size.height * 0.06f)
        val radius = (size.width * 0.5f).coerceAtLeast(120f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = 0.04f),
                    secondaryColor.copy(alpha = 0.015f),
                    Color.Transparent
                ),
                center = center,
                radius = radius
            ),
            radius = radius,
            center = center
        )
    }
}

/**
 * Keep existing call sites compatible while relying on the actual control's
 * Material press feedback. A second gesture recognizer can consume pointer
 * input before a button receives its click, so this no longer adds one.
 */
@Suppress("UNUSED_PARAMETER")
fun Modifier.springPressScale(pressedScale: Float = 0.95f): Modifier = this
