package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.example.data.prefs.AppThemeMode

@Immutable
data class GallerySemanticColors(
    val ready: Color,
    val readyContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val pendingDot: Color,
    val viewerScrim: Color,
    val excluded: Color,
    val excludedContainer: Color
)

private val LightSemanticColors = GallerySemanticColors(
    ready = ReadyLight,
    readyContainer = ReadyContainerLight,
    warning = WarningLight,
    warningContainer = WarningContainerLight,
    pendingDot = WarningLight,
    viewerScrim = Color(0xFF0A0C0C),
    excluded = DestructiveLight,
    excludedContainer = DestructiveContainerLight
)

private val DarkSemanticColors = GallerySemanticColors(
    ready = ReadyDark,
    readyContainer = ReadyContainerDark,
    warning = WarningDark,
    warningContainer = WarningContainerDark,
    pendingDot = WarningDark,
    viewerScrim = Color(0xFF060808),
    excluded = DestructiveDark,
    excludedContainer = DestructiveContainerDark
)

val LocalGallerySemanticColors = staticCompositionLocalOf { LightSemanticColors }

private val GalleryLightColorScheme = lightColorScheme(
    primary = MutedTealLight,
    onPrimary = OnMutedTealLight,
    primaryContainer = MutedTealContainerLight,
    onPrimaryContainer = OnMutedTealContainerLight,
    secondary = WarmAmberSecondaryLight,
    onSecondary = Color.White,
    secondaryContainer = WarmAmberContainerLight,
    onSecondaryContainer = OnWarmAmberContainerLight,
    tertiary = ReadyLight,
    onTertiary = Color.White,
    tertiaryContainer = ReadyContainerLight,
    onTertiaryContainer = CharcoalInkLight,
    background = WarmCanvasLight,
    onBackground = CharcoalInkLight,
    surface = WarmSurfaceLight,
    onSurface = CharcoalInkLight,
    surfaceVariant = WarmSurfaceContainerLight,
    onSurfaceVariant = MutedInkLight,
    surfaceContainerLowest = WarmSurfaceLight,
    surfaceContainerLow = WarmSurfaceLowLight,
    surfaceContainer = WarmSurfaceContainerLight,
    surfaceContainerHigh = WarmSurfaceHighLight,
    outline = WarmOutlineLight,
    outlineVariant = WarmOutlineSubtleLight,
    error = DestructiveLight,
    onError = Color.White,
    errorContainer = DestructiveContainerLight,
    onErrorContainer = OnDestructiveContainerLight
)

private val GalleryDarkColorScheme = darkColorScheme(
    primary = SoftTealDark,
    onPrimary = OnSoftTealDark,
    primaryContainer = SoftTealContainerDark,
    onPrimaryContainer = OnSoftTealContainerDark,
    secondary = WarmSandSecondaryDark,
    onSecondary = Color(0xFF281F12),
    secondaryContainer = WarmSandContainerDark,
    onSecondaryContainer = OnWarmSandContainerDark,
    tertiary = ReadyDark,
    onTertiary = Color(0xFF073522),
    tertiaryContainer = ReadyContainerDark,
    onTertiaryContainer = SoftInkDark,
    background = DeepCanvasDark,
    onBackground = SoftInkDark,
    surface = DeepSurfaceDark,
    onSurface = SoftInkDark,
    surfaceVariant = DeepSurfaceContainerDark,
    onSurfaceVariant = MutedInkDark,
    surfaceContainerLowest = DeepCanvasDark,
    surfaceContainerLow = DeepSurfaceLowDark,
    surfaceContainer = DeepSurfaceContainerDark,
    surfaceContainerHigh = DeepSurfaceHighDark,
    outline = DeepOutlineDark,
    outlineVariant = DeepOutlineSubtleDark,
    error = DestructiveDark,
    onError = Color(0xFF4F1313),
    errorContainer = DestructiveContainerDark,
    onErrorContainer = OnDestructiveContainerDark
)

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun AiGalleryTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        AppThemeMode.SYSTEM -> systemDark
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }

    val colorScheme = if (useDark) GalleryDarkColorScheme else GalleryLightColorScheme
    val semanticColors = if (useDark) DarkSemanticColors else LightSemanticColors

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !useDark
                    isAppearanceLightNavigationBars = !useDark
                }
            }
        }
    }

    CompositionLocalProvider(LocalGallerySemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
