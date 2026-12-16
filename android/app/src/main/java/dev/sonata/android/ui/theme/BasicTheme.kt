/*
 * Basic Theme (Clean Monochrome Editorial Overhaul) for Sonata Android.
 *
 * Uses pure monochrome dark/light surfaces:
 * - Dark: #0A0A0D canvas, #121216 elevated surface, #1C1C21 grouped cards, #8E8E93 muted text, #2C2C33 hairlines, #FFFFFF primary
 * - Light: #FFFFFF canvas, #F7F7F9 surface, #F2F2F7 grouped cards, #6E6E73 muted text, #E5E5EA hairlines, #111114 primary
 * - Pure monochrome active accents with soft luminous white/silver glow; muted coral (#E57373) reserved strictly for destructive actions & errors.
 */
package dev.sonata.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.sonata.android.data.DesignTheme

/** Monochrome Basic palette with muted coral reserved strictly for destructive actions & errors. */
object BasicPalette {
    val DestructiveCoral = Color(0xFFE57373)
    val DestructiveCoralLight = Color(0xFFC95B5B)
    val NeutralInk = Color(0xFF111114)

    // Dark scheme
    val DarkBackground = Color(0xFF0A0A0D)
    val DarkSurface = Color(0xFF121216)
    val DarkSurfaceVariant = Color(0xFF1C1C21)
    val DarkOnSurfaceVariant = Color(0xFF8E8E93)
    val DarkOutline = Color(0xFF2C2C33)

    // Light scheme
    val LightBackground = Color(0xFFFFFFFF)
    val LightSurface = Color(0xFFF7F7F9)
    val LightSurfaceVariant = Color(0xFFF2F2F7)
    val LightOnSurfaceVariant = Color(0xFF6E6E73)
    val LightOutline = Color(0xFFE5E5EA)
}

val BasicDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color.White,
    onPrimary = BasicPalette.NeutralInk,
    primaryContainer = BasicPalette.DarkSurfaceVariant,
    onPrimaryContainer = Color.White,
    secondary = BasicPalette.DarkOnSurfaceVariant,
    onSecondary = BasicPalette.NeutralInk,
    secondaryContainer = BasicPalette.DarkSurfaceVariant,
    onSecondaryContainer = Color.White,
    tertiary = Color.White,
    onTertiary = BasicPalette.NeutralInk,
    error = BasicPalette.DestructiveCoral,
    background = BasicPalette.DarkBackground,
    onBackground = Color.White,
    surface = BasicPalette.DarkSurface,
    onSurface = Color.White,
    surfaceVariant = BasicPalette.DarkSurfaceVariant,
    onSurfaceVariant = BasicPalette.DarkOnSurfaceVariant,
    surfaceContainerLowest = BasicPalette.DarkBackground,
    surfaceContainerLow = BasicPalette.DarkSurface,
    surfaceContainer = BasicPalette.DarkSurface,
    surfaceContainerHigh = BasicPalette.DarkSurfaceVariant,
    surfaceContainerHighest = Color(0xFF26262C),
    outline = BasicPalette.DarkOutline,
    outlineVariant = BasicPalette.DarkOutline,
)

val BasicLightColorScheme: ColorScheme = lightColorScheme(
    primary = BasicPalette.NeutralInk,
    onPrimary = Color.White,
    primaryContainer = BasicPalette.LightSurfaceVariant,
    onPrimaryContainer = BasicPalette.NeutralInk,
    secondary = BasicPalette.LightOnSurfaceVariant,
    onSecondary = Color.White,
    secondaryContainer = BasicPalette.LightSurfaceVariant,
    onSecondaryContainer = BasicPalette.NeutralInk,
    tertiary = BasicPalette.NeutralInk,
    onTertiary = Color.White,
    error = BasicPalette.DestructiveCoralLight,
    background = BasicPalette.LightBackground,
    onBackground = BasicPalette.NeutralInk,
    surface = BasicPalette.LightSurface,
    onSurface = BasicPalette.NeutralInk,
    surfaceVariant = BasicPalette.LightSurfaceVariant,
    onSurfaceVariant = BasicPalette.LightOnSurfaceVariant,
    surfaceContainerLowest = BasicPalette.LightBackground,
    surfaceContainerLow = BasicPalette.LightSurface,
    surfaceContainer = BasicPalette.LightSurface,
    surfaceContainerHigh = BasicPalette.LightSurfaceVariant,
    surfaceContainerHighest = Color(0xFFE8E8EE),
    outline = BasicPalette.LightOutline,
    outlineVariant = BasicPalette.LightOutline,
)

val BasicDarkTokens = LunariaThemeTokens(
    designTheme = DesignTheme.BASIC,
    isDark = true,
    isAmoled = true,
    moonGlow = Color.White,
    silverPetal = BasicPalette.DarkOnSurfaceVariant,
    petalLavender = Color.White,
    lunarMist = BasicPalette.DarkOnSurfaceVariant,
    eclipseBase = BasicPalette.DarkBackground,
    eclipseSurface = BasicPalette.DarkSurface,
    eclipseCard = BasicPalette.DarkSurfaceVariant,
    accountGradientTop = BasicPalette.DarkSurfaceVariant,
    accountGradientBottom = BasicPalette.DarkBackground,
    settingsBg = BasicPalette.DarkBackground,
    settingsCard = BasicPalette.DarkSurfaceVariant,
    settingsDivider = BasicPalette.DarkOutline,
    onSurfacePrimary = Color.White,
    onSurfaceSecondary = BasicPalette.DarkOnSurfaceVariant,
    cardStroke = BasicPalette.DarkOutline,
    accentGradient = Brush.linearGradient(listOf(Color.White, Color(0xFFD1D1D6))),
    accountSheetBrush = Brush.verticalGradient(listOf(BasicPalette.DarkSurface, BasicPalette.DarkBackground)),
    pageBackdropBrush = Brush.verticalGradient(listOf(BasicPalette.DarkBackground, BasicPalette.DarkBackground)),
    glassTint = Color(0xFF141414).copy(alpha = 0.44f),
    glassRimTopLeft = Color.White.copy(alpha = 0.24f),
    glassRimBottomRight = Color.White.copy(alpha = 0.08f),
    glassShadowColor = Color(0xFF0A0A0E).copy(alpha = 0.40f),
    pillIndicatorColor = Color.White.copy(alpha = 0.14f),
    pillIndicatorRimColor = Color.White.copy(alpha = 0.24f),
    heroCardScrimColor = Color(0xFF0C0C10),
    destructive = BasicPalette.DestructiveCoral,
    activeGlowColor = Color.White.copy(alpha = 0.34f),
    cardCornerRadius = 12.dp,
    miniPlayerHeight = 56.dp,
    miniPlayerShape = RoundedCornerShape(percent = 50),
    navBarShape = RoundedCornerShape(percent = 50),
    tabPillShape = RoundedCornerShape(percent = 50),
    heroFullBleed = true,
    openLatestReleaseStack = false,
    showTrackDividers = true,
)

val BasicLightTokens = LunariaThemeTokens(
    designTheme = DesignTheme.BASIC,
    isDark = false,
    isAmoled = false,
    moonGlow = BasicPalette.NeutralInk,
    silverPetal = BasicPalette.LightOnSurfaceVariant,
    petalLavender = BasicPalette.NeutralInk,
    lunarMist = BasicPalette.LightOnSurfaceVariant,
    eclipseBase = BasicPalette.LightBackground,
    eclipseSurface = BasicPalette.LightSurface,
    eclipseCard = BasicPalette.LightSurfaceVariant,
    accountGradientTop = BasicPalette.LightSurfaceVariant,
    accountGradientBottom = BasicPalette.LightBackground,
    settingsBg = BasicPalette.LightBackground,
    settingsCard = BasicPalette.LightSurfaceVariant,
    settingsDivider = BasicPalette.LightOutline,
    onSurfacePrimary = BasicPalette.NeutralInk,
    onSurfaceSecondary = BasicPalette.LightOnSurfaceVariant,
    cardStroke = BasicPalette.LightOutline,
    accentGradient = Brush.linearGradient(listOf(BasicPalette.NeutralInk, Color(0xFF3A3A3F))),
    accountSheetBrush = Brush.verticalGradient(listOf(BasicPalette.LightSurface, BasicPalette.LightBackground)),
    pageBackdropBrush = Brush.verticalGradient(listOf(BasicPalette.LightBackground, BasicPalette.LightBackground)),
    glassTint = Color(0xFFFAFAFA).copy(alpha = 0.48f),
    glassRimTopLeft = Color.White.copy(alpha = 0.60f),
    glassRimBottomRight = Color.White.copy(alpha = 0.16f),
    glassShadowColor = BasicPalette.NeutralInk.copy(alpha = 0.14f),
    pillIndicatorColor = Color.White.copy(alpha = 0.50f),
    pillIndicatorRimColor = Color.White.copy(alpha = 0.65f),
    heroCardScrimColor = Color(0xFF1C1C21),
    destructive = BasicPalette.DestructiveCoralLight,
    activeGlowColor = BasicPalette.NeutralInk.copy(alpha = 0.16f),
    cardCornerRadius = 12.dp,
    miniPlayerHeight = 56.dp,
    miniPlayerShape = RoundedCornerShape(percent = 50),
    navBarShape = RoundedCornerShape(percent = 50),
    tabPillShape = RoundedCornerShape(percent = 50),
    heroFullBleed = true,
    openLatestReleaseStack = false,
    showTrackDividers = true,
)
