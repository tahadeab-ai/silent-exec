package com.silentexec.android.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import com.silentexec.android.ui.theme.DesignTokens

/**
 * GPU-light animated ambient radial glow at the top hero & bottom composer.
 * Softly breathes during active Thinking / Listening / Agent Executing states.
 */
@Composable
fun AmbientRadialGlow(
    isActive: Boolean,
    modifier: Modifier = Modifier,
    accentColor: Color = DesignTokens.IndigoAccent,
    secondaryColor: Color = DesignTokens.VioletAccent
) {
    if (!isActive) {
        // Static low-cost glow when idle; pause 60fps infinite animation until generating/listening/running
        Canvas(modifier = modifier.fillMaxSize()) {
            val topCenter = Offset(size.width * 0.5f, size.height * 0.06f)
            val topRadius = (size.width * 0.62f).coerceAtLeast(120f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accentColor.copy(alpha = 0.08f),
                        secondaryColor.copy(alpha = 0.036f),
                        Color.Transparent
                    ),
                    center = topCenter,
                    radius = topRadius
                ),
                radius = topRadius,
                center = topCenter
            )
            val bottomCenter = Offset(size.width * 0.5f, size.height * 0.94f)
            val bottomRadius = (size.width * 0.55f).coerceAtLeast(100f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        secondaryColor.copy(alpha = 0.07f),
                        accentColor.copy(alpha = 0.028f),
                        Color.Transparent
                    ),
                    center = bottomCenter,
                    radius = bottomRadius
                ),
                radius = bottomRadius,
                center = bottomCenter
            )
        }
        return
    }

    val infiniteTransition = rememberInfiniteTransition(label = "ambient_glow")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.10f,
        targetValue = 0.24f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ambient_alpha"
    )
    val radiusScale by infiniteTransition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ambient_radius"
    )

    Canvas(modifier = modifier.fillMaxSize()) {
        val topCenter = Offset(size.width * 0.5f, size.height * 0.06f)
        val topRadius = (size.width * 0.65f * radiusScale).coerceAtLeast(120f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = pulse),
                    secondaryColor.copy(alpha = pulse * 0.45f),
                    Color.Transparent
                ),
                center = topCenter,
                radius = topRadius
            ),
            radius = topRadius,
            center = topCenter
        )

        val bottomCenter = Offset(size.width * 0.5f, size.height * 0.94f)
        val bottomRadius = (size.width * 0.58f * radiusScale).coerceAtLeast(100f)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    secondaryColor.copy(alpha = pulse * 0.85f),
                    accentColor.copy(alpha = pulse * 0.35f),
                    Color.Transparent
                ),
                center = bottomCenter,
                radius = bottomRadius
            ),
            radius = bottomRadius,
            center = bottomCenter
        )
    }
}

/**
 * Spring-physics press feedback modifier using MediumBouncy damping.
 */
fun Modifier.springPressScale(pressedScale: Float = 0.95f): Modifier = composed {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "spring_press"
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .pointerInput(Unit) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    try {
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                    }
                }
            )
        }
}
