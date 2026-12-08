package org.chicago.cookjailrelease.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import org.chicago.cookjailrelease.model.ThemePreference

data class StatusPalette(
    val imminentBg: Color,
    val imminentFg: Color,
    val activeBg: Color,
    val activeFg: Color,
    val noGoBg: Color,
    val noGoFg: Color,
    val dischargedBg: Color,
    val dischargedFg: Color,
    val clearBannerBg: Color,
    val clearBannerFg: Color
)

private val NightShiftStatusPalette = StatusPalette(
    imminentBg = Color(0xFF0E3A2A),
    imminentFg = Color(0xFF4ADE80),
    activeBg = Color(0xFF132C47),
    activeFg = Color(0xFF7DD3FC),
    noGoBg = Color(0xFF43161B),
    noGoFg = Color(0xFFFCA5A5),
    dischargedBg = Color(0xFF16353A),
    dischargedFg = Color(0xFF5EEAD4),
    clearBannerBg = Color(0xFF1C2530),
    clearBannerFg = Color(0xFFE2E8F0)
)

private val DaylightStatusPalette = StatusPalette(
    imminentBg = Color(0xFFD1FAE5),
    imminentFg = Color(0xFF065F46),
    activeBg = Color(0xFFE0F2FE),
    activeFg = Color(0xFF075985),
    noGoBg = Color(0xFFFEE2E2),
    noGoFg = Color(0xFF991B1B),
    dischargedBg = Color(0xFFCCFBF1),
    dischargedFg = Color(0xFF115E59),
    clearBannerBg = Color(0xFFE2E8F0),
    clearBannerFg = Color(0xFF0F172A)
)

val LocalStatusPalette = staticCompositionLocalOf { NightShiftStatusPalette }

private val NightShiftColorScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF062033),
    primaryContainer = Color(0xFF0F2D4A),
    onPrimaryContainer = Color(0xFFBAE6FD),
    secondary = Color(0xFF2DD4BF),
    onSecondary = Color(0xFF042F2E),
    secondaryContainer = Color(0xFF133A3B),
    onSecondaryContainer = Color(0xFF99F6E4),
    tertiary = Color(0xFFF59E0B),
    onTertiary = Color(0xFF2E1A00),
    background = Color(0xFF0B1118),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF111923),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF1A2533),
    onSurfaceVariant = Color(0xFFA9B7C6),
    outline = Color(0xFF324254),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF451217),
    onErrorContainer = Color(0xFFFECACA)
)

private val DaylightColorScheme = lightColorScheme(
    primary = Color(0xFF0369A1),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF082F49),
    secondary = Color(0xFF0F766E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF134E4A),
    tertiary = Color(0xFFB45309),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFF4F7FA),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE6EEF6),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFB91C1C),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D)
)

@Composable
fun CookJailReleaseTheme(
    themePreference: ThemePreference,
    content: @Composable () -> Unit
) {
    val useDark = when (themePreference) {
        ThemePreference.NIGHT_SHIFT -> true
        ThemePreference.DAYLIGHT -> false
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
    }

    val colorScheme = if (useDark) NightShiftColorScheme else DaylightColorScheme
    val statusPalette = if (useDark) NightShiftStatusPalette else DaylightStatusPalette

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !useDark
            insetsController.isAppearanceLightNavigationBars = !useDark
        }
    }

    CompositionLocalProvider(LocalStatusPalette provides statusPalette) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content
        )
    }
}
