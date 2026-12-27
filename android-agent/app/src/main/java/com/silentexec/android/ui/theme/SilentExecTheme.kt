package com.silentexec.android.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silentexec.android.core.ThemeMode

object SilentExecColors {
    val CanvasDark = Color(0xFF05070B)
    val ElevatedCardDark = Color(0xFF10131C)
    val SubtleBorderDark = Color(0xFF1E2433)
    val SurfacePillDark = Color(0xFF161B28)
    val PrimaryAccent = Color(0xFF6366F1)
    val PrimaryAccentBright = Color(0xFF818CF8)
    val Success = Color(0xFF10B981)
    val Warning = Color(0xFFF59E0B)
    val Error = Color(0xFFEF4444)
    val TextPrimaryDark = Color(0xFFF8FAFC)
    val TextSecondaryDark = Color(0xFF94A3B8)
}

private val DarkColors = darkColorScheme(
    primary = Color(0xFFB1B5FA),
    onPrimary = Color(0xFF12182D),
    primaryContainer = Color(0xFF252746),
    onPrimaryContainer = Color(0xFFE0E7FF),
    secondary = Color(0xFF7DDEDA),
    onSecondary = Color(0xFF12182D),
    secondaryContainer = Color(0xFF161B28),
    onSecondaryContainer = Color(0xFFE0E7FF),
    tertiary = SilentExecColors.Warning,
    onTertiary = Color(0xFF2B1900),
    background = SilentExecColors.CanvasDark,
    onBackground = SilentExecColors.TextPrimaryDark,
    surface = SilentExecColors.ElevatedCardDark,
    onSurface = SilentExecColors.TextPrimaryDark,
    surfaceVariant = SilentExecColors.SurfacePillDark,
    surfaceContainerLow = Color(0xFF10141E),
    surfaceContainer = Color(0xFF151A26),
    surfaceContainerHigh = Color(0xFF1D2330),
    onSurfaceVariant = SilentExecColors.TextSecondaryDark,
    outline = SilentExecColors.SubtleBorderDark,
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF12182D),
    errorContainer = Color(0xFF2B1217),
    onErrorContainer = Color(0xFFFCA5A5)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF4F46BD),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEAE8FA),
    onPrimaryContainer = Color(0xFF29235E),
    secondary = Color(0xFF0F766E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEEF2FF),
    onSecondaryContainer = Color(0xFF312E81),
    tertiary = Color(0xFF92400E),
    onTertiary = Color.White,
    background = Color(0xFFF8F9FC),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFEBEDF3),
    surfaceContainerLow = Color(0xFFF1F3F8),
    surfaceContainer = Color(0xFFEDEFF5),
    surfaceContainerHigh = Color(0xFFE4E7EF),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCCD1DC),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF)
)

private val SilentExecShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

private fun type(size: Int, leading: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = leading.sp
)

// Define every Material role so unrelated screens never inherit oversized
// defaults. System font scaling and Arabic font fallback remain intact.
private val SilentExecTypography = Typography(
    displayLarge = type(32, 40, FontWeight.SemiBold),
    displayMedium = type(28, 36, FontWeight.SemiBold),
    displaySmall = type(26, 34, FontWeight.SemiBold),
    headlineLarge = type(24, 32, FontWeight.SemiBold),
    headlineMedium = type(22, 28, FontWeight.SemiBold),
    headlineSmall = type(20, 28, FontWeight.SemiBold),
    titleLarge = type(20, 28, FontWeight.SemiBold),
    titleMedium = type(16, 24, FontWeight.SemiBold),
    titleSmall = type(14, 20, FontWeight.SemiBold),
    bodyLarge = type(16, 24),
    bodyMedium = type(14, 22),
    bodySmall = type(12, 18),
    labelLarge = type(14, 20, FontWeight.Medium),
    labelMedium = type(12, 18, FontWeight.Medium),
    labelSmall = type(12, 16, FontWeight.Medium)
)

object SilentExecThemeTokens {
    fun darkColorScheme(): ColorScheme = DarkColors
    fun lightColorScheme(): ColorScheme = LightColors
}

@Composable
fun SilentExecTheme(
    themeMode: ThemeMode,
    isArabic: Boolean,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colors = if (darkTheme) DarkColors else LightColors
    val layoutDirection = if (isArabic) LayoutDirection.Rtl else LayoutDirection.Ltr
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
        MaterialTheme(
            colorScheme = colors,
            shapes = SilentExecShapes,
            typography = SilentExecTypography,
            content = content
        )
    }
}
