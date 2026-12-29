/*
 * Sonata Signature ("Atmospheric Obsidian & Luminous Glass") default theme for Sonata Android.
 *
 * Dark ("Sonata Obsidian"): #0A0E17 canvas, #0E1420 surface, #131B2B cards, #1A2438 elevated,
 * #F0F4FC primary ink, #9AA8C2 muted ink, #2A3750 outline, #1B2436 hairlines,
 * hue-shifted luminous ice-cyan (#6CE5FF) → cobalt (#7C9BFF) → aurora-violet (#B68CFF).
 * Light ("Sonata Daylight"): #F4F7FC mist canvas, #EBF0F8 surface, #FFFFFF cards, #0D1320 ink,
 * #4B5872 muted ink, #C5D0E3 outline, #DCE3F0 hairlines, deep marine cyan (#00688C).
 */
package dev.sonata.android.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import dev.sonata.android.data.DesignTheme

/** Sonata Signature Atmospheric Obsidian & Luminous Glass palette. */
object BasicPalette {
    val DestructiveCoral = Color(0xFFFF6B7A)
    val DestructiveCoralLight = Color(0xFFC92A3E)
    val NeutralInk = Color(0xFF0D1320)

    // Hue-shifted luminous accents
    val LuminousCyan = Color(0xFF6CE5FF)
    val OnLuminousCyan = Color(0xFF041520)
    val LuminousCyanContainer = Color(0xFF123348)
    val LuminousCobalt = Color(0xFF7C9BFF)
    val AuroraViolet = Color(0xFFB68CFF)

    val LightCyan = Color(0xFF00688C)
    val LightCyanContainer = Color(0xFFD4F1FC)
    val LightCobalt = Color(0xFF3258D6)
    val LightViolet = Color(0xFF6D3FD6)

    // Semantic status
    val SuccessDark = Color(0xFF3EE69C)
    val SuccessLight = Color(0xFF0F7B4E)
    val WarningDark = Color(0xFFFFC257)
    val WarningLight = Color(0xFFA66200)

    // Dark scheme (Sonata Obsidian)
    val DarkLowest = Color(0xFF060910)
    val DarkBackground = Color(0xFF0A0E17)
    val DarkSurface = Color(0xFF0E1420)
    val DarkSurfaceVariant = Color(0xFF131B2B)
    val DarkSurfaceElevated = Color(0xFF1A2438)
    val DarkSurfaceHighest = Color(0xFF222F47)
    val DarkOnSurface = Color(0xFFF0F4FC)
    val DarkOnSurfaceVariant = Color(0xFF9AA8C2)
    val DarkOutline = Color(0xFF2A3750)
    val DarkHairline = Color(0xFF1B2436)

    // Light scheme (Sonata Daylight)
    val LightBackground = Color(0xFFF4F7FC)
    val LightSurface = Color(0xFFEBF0F8)
    val LightSurfaceVariant = Color(0xFFFFFFFF)
    val LightSurfaceElevated = Color(0xFFE2E9F5)
    val LightSurfaceHighest = Color(0xFFD5DFEE)
    val LightOnSurfaceVariant = Color(0xFF4B5872)
    val LightOutline = Color(0xFFC5D0E3)
    val LightHairline = Color(0xFFDCE3F0)
}

/** Signature Sonata motion tokens matching DESIGN.md (snappy 160ms / standard 220ms / ambient 320ms). */
object SonataMotion {
    const val SnappyMs: Int = 160
    const val StandardMs: Int = 220
    const val AmbientMs: Int = 320
    val SignatureEasing: Easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

    fun <T> snappySpec(reduceMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reduceMotion) snap() else tween(durationMillis = SnappyMs, easing = SignatureEasing)

    fun <T> standardSpec(reduceMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reduceMotion) snap() else tween(durationMillis = StandardMs, easing = SignatureEasing)

    fun <T> ambientSpec(reduceMotion: Boolean = false): FiniteAnimationSpec<T> =
        if (reduceMotion) snap() else tween(durationMillis = AmbientMs, easing = SignatureEasing)
}

val BasicDarkColorScheme: ColorScheme = darkColorScheme(
    primary = BasicPalette.LuminousCyan,
    onPrimary = BasicPalette.OnLuminousCyan,
    primaryContainer = BasicPalette.LuminousCyanContainer,
    onPrimaryContainer = BasicPalette.DarkOnSurface,
    secondary = BasicPalette.LuminousCobalt,
    onSecondary = BasicPalette.OnLuminousCyan,
    secondaryContainer = BasicPalette.DarkSurfaceElevated,
    onSecondaryContainer = BasicPalette.DarkOnSurface,
    tertiary = BasicPalette.AuroraViolet,
    onTertiary = BasicPalette.OnLuminousCyan,
    error = BasicPalette.DestructiveCoral,
    background = BasicPalette.DarkBackground,
    onBackground = BasicPalette.DarkOnSurface,
    surface = BasicPalette.DarkSurface,
    onSurface = BasicPalette.DarkOnSurface,
    surfaceVariant = BasicPalette.DarkSurfaceVariant,
    onSurfaceVariant = BasicPalette.DarkOnSurfaceVariant,
    surfaceContainerLowest = BasicPalette.DarkLowest,
    surfaceContainerLow = BasicPalette.DarkSurface,
    surfaceContainer = BasicPalette.DarkSurfaceVariant,
    surfaceContainerHigh = BasicPalette.DarkSurfaceElevated,
    surfaceContainerHighest = BasicPalette.DarkSurfaceHighest,
    outline = BasicPalette.DarkOutline,
    outlineVariant = BasicPalette.DarkHairline,
)

val BasicLightColorScheme: ColorScheme = lightColorScheme(
    primary = BasicPalette.LightCyan,
    onPrimary = Color.White,
    primaryContainer = BasicPalette.LightCyanContainer,
    onPrimaryContainer = BasicPalette.NeutralInk,
    secondary = BasicPalette.LightCobalt,
    onSecondary = Color.White,
    secondaryContainer = BasicPalette.LightSurfaceElevated,
    onSecondaryContainer = BasicPalette.NeutralInk,
    tertiary = BasicPalette.LightViolet,
    onTertiary = Color.White,
    error = BasicPalette.DestructiveCoralLight,
    background = BasicPalette.LightBackground,
    onBackground = BasicPalette.NeutralInk,
    surface = BasicPalette.LightSurface,
    onSurface = BasicPalette.NeutralInk,
    surfaceVariant = BasicPalette.LightSurfaceVariant,
    onSurfaceVariant = BasicPalette.LightOnSurfaceVariant,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = BasicPalette.LightSurface,
    surfaceContainer = BasicPalette.LightSurfaceVariant,
    surfaceContainerHigh = BasicPalette.LightSurfaceElevated,
    surfaceContainerHighest = BasicPalette.LightSurfaceHighest,
    outline = BasicPalette.LightOutline,
    outlineVariant = BasicPalette.LightHairline,
)

val BasicDarkTokens = LunariaThemeTokens(
    designTheme = DesignTheme.BASIC,
    isDark = true,
    isAmoled = false,
    moonGlow = BasicPalette.LuminousCyan,
    silverPetal = BasicPalette.DarkOnSurfaceVariant,
    petalLavender = BasicPalette.LuminousCyan,
    lunarMist = BasicPalette.LuminousCobalt,
    eclipseBase = BasicPalette.DarkBackground,
    eclipseSurface = BasicPalette.DarkSurface,
    eclipseCard = BasicPalette.DarkSurfaceVariant,
    accountGradientTop = BasicPalette.DarkSurfaceElevated,
    accountGradientBottom = BasicPalette.DarkBackground,
    settingsBg = BasicPalette.DarkBackground,
    settingsCard = BasicPalette.DarkSurfaceVariant,
    settingsDivider = BasicPalette.DarkHairline,
    onSurfacePrimary = BasicPalette.DarkOnSurface,
    onSurfaceSecondary = BasicPalette.DarkOnSurfaceVariant,
    cardStroke = BasicPalette.DarkOutline,
    accentGradient = Brush.linearGradient(
        listOf(BasicPalette.LuminousCyan, BasicPalette.LuminousCobalt, BasicPalette.AuroraViolet),
    ),
    accountSheetBrush = Brush.verticalGradient(listOf(BasicPalette.DarkSurfaceElevated, BasicPalette.DarkBackground)),
    pageBackdropBrush = Brush.verticalGradient(listOf(BasicPalette.DarkSurface, BasicPalette.DarkBackground)),
    glassTint = BasicPalette.DarkSurface.copy(alpha = 0.56f),
    glassRimTopLeft = Color(0xFFDCEEFF).copy(alpha = 0.28f),
    glassRimBottomRight = BasicPalette.LuminousCyan.copy(alpha = 0.12f),
    glassShadowColor = Color(0xFF04070D).copy(alpha = 0.48f),
    pillIndicatorColor = BasicPalette.LuminousCyan.copy(alpha = 0.18f),
    pillIndicatorRimColor = BasicPalette.LuminousCyan.copy(alpha = 0.34f),
    heroCardScrimColor = BasicPalette.DarkBackground,
    destructive = BasicPalette.DestructiveCoral,
    success = BasicPalette.SuccessDark,
    warning = BasicPalette.WarningDark,
    activeGlowColor = BasicPalette.LuminousCyan.copy(alpha = 0.34f),
    cardCornerRadius = 14.dp,
    miniPlayerHeight = 58.dp,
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
    moonGlow = BasicPalette.LightCyan,
    silverPetal = BasicPalette.LightOnSurfaceVariant,
    petalLavender = BasicPalette.LightCyan,
    lunarMist = BasicPalette.LightCobalt,
    eclipseBase = BasicPalette.LightBackground,
    eclipseSurface = BasicPalette.LightSurface,
    eclipseCard = BasicPalette.LightSurfaceVariant,
    accountGradientTop = BasicPalette.LightSurfaceElevated,
    accountGradientBottom = BasicPalette.LightBackground,
    settingsBg = BasicPalette.LightBackground,
    settingsCard = BasicPalette.LightSurfaceVariant,
    settingsDivider = BasicPalette.LightHairline,
    onSurfacePrimary = BasicPalette.NeutralInk,
    onSurfaceSecondary = BasicPalette.LightOnSurfaceVariant,
    cardStroke = BasicPalette.LightOutline,
    accentGradient = Brush.linearGradient(listOf(BasicPalette.LightCyan, BasicPalette.LightCobalt)),
    accountSheetBrush = Brush.verticalGradient(listOf(BasicPalette.LightSurface, BasicPalette.LightBackground)),
    pageBackdropBrush = Brush.verticalGradient(listOf(BasicPalette.LightSurface, BasicPalette.LightBackground)),
    glassTint = Color.White.copy(alpha = 0.64f),
    glassRimTopLeft = Color.White.copy(alpha = 0.78f),
    glassRimBottomRight = BasicPalette.LightCyan.copy(alpha = 0.16f),
    glassShadowColor = BasicPalette.NeutralInk.copy(alpha = 0.12f),
    pillIndicatorColor = BasicPalette.LightCyan.copy(alpha = 0.14f),
    pillIndicatorRimColor = BasicPalette.LightCyan.copy(alpha = 0.28f),
    heroCardScrimColor = BasicPalette.NeutralInk,
    destructive = BasicPalette.DestructiveCoralLight,
    success = BasicPalette.SuccessLight,
    warning = BasicPalette.WarningLight,
    activeGlowColor = BasicPalette.LightCyan.copy(alpha = 0.20f),
    cardCornerRadius = 14.dp,
    miniPlayerHeight = 58.dp,
    miniPlayerShape = RoundedCornerShape(percent = 50),
    navBarShape = RoundedCornerShape(percent = 50),
    tabPillShape = RoundedCornerShape(percent = 50),
    heroFullBleed = true,
    openLatestReleaseStack = false,
    showTrackDividers = true,
)

/** Subtle dual-pool atmospheric radial wash for Sonata Signature (Obsidian Dark & Daylight Light). */
fun DrawScope.drawBasicAtmosphericBackdrop(isDark: Boolean) {
    val leftPool = if (isDark) Color(0xFF16324A).copy(alpha = 0.36f) else Color(0xFFD4F1FC).copy(alpha = 0.55f)
    val rightPool = if (isDark) Color(0xFF1B2148).copy(alpha = 0.28f) else Color(0xFFDDE6FF).copy(alpha = 0.45f)
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(leftPool, Color.Transparent),
            center = Offset(size.width * 0.18f, size.height * 0.08f),
            radius = size.maxDimension * 0.60f,
        ),
    )
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(rightPool, Color.Transparent),
            center = Offset(size.width * 0.86f, size.height * 0.18f),
            radius = size.maxDimension * 0.52f,
        ),
    )
}
