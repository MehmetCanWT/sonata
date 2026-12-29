/*
 * Crimson Reliquary Theme (Gothic Velvet, Antique Filigree & Serif Editorial) for Sonata Android.
 *
 * Dark ("Velvet Obsidian"): #090607 canvas, #110B0D surface, #191014 cards, #C42442 crimson primary,
 * #E04865 glow rim, #C8A98E antique rose-champagne trim, #331D24 crimson-tinted hairlines.
 * Light ("Warm Parchment Reliquary"): #FAF5F3 canvas, #F3EAE7 surface, #EBE0DC cards, #8E132B crimson.
 */
package dev.sonata.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.data.DesignTheme

/** Velvet plum-charcoal & gentle rose-wine palette for Crimson Reliquary. */
object CrimsonPalette {
    val CrimsonPrimary = Color(0xFFB8546B)
    val CrimsonDeep = Color(0xFF783042)
    val CrimsonGlow = Color(0xFFD67A8E)
    val AntiqueGold = Color(0xFFD2B8A3)

    // Dark scheme (Airy Velvet Plum-Obsidian)
    val DarkBackground = Color(0xFF130D10)
    val DarkSurface = Color(0xFF1B1216)
    val DarkSurfaceCard = Color(0xFF23181E)
    val DarkSurfaceElevated = Color(0xFF2D1F26)
    val DarkTextPrimary = Color(0xFFF5ECEE)
    val DarkTextSecondary = Color(0xFFB09BA1)
    val DarkHairline = Color(0xFF3E2931)

    // Light scheme (Warm Parchment Reliquary)
    val LightBackground = Color(0xFFFAF5F3)
    val LightSurface = Color(0xFFF3EAE7)
    val LightSurfaceCard = Color(0xFFEBE0DC)
    val LightSurfaceElevated = Color(0xFFE2D3CE)
    val LightCrimsonPrimary = Color(0xFF963D52)
    val LightCrimsonDeep = Color(0xFF6F293B)
    val LightTextPrimary = Color(0xFF1E1115)
    val LightTextSecondary = Color(0xFF6E575E)
    val LightHairline = Color(0xFFD9C5C8)
}

val CrimsonDarkColorScheme: ColorScheme = darkColorScheme(
    primary = CrimsonPalette.CrimsonPrimary,
    onPrimary = Color.White,
    primaryContainer = CrimsonPalette.CrimsonDeep,
    onPrimaryContainer = Color(0xFFFCE8EC),
    secondary = CrimsonPalette.AntiqueGold,
    onSecondary = CrimsonPalette.DarkBackground,
    secondaryContainer = CrimsonPalette.DarkSurfaceElevated,
    onSecondaryContainer = CrimsonPalette.DarkTextPrimary,
    tertiary = CrimsonPalette.CrimsonGlow,
    onTertiary = CrimsonPalette.DarkBackground,
    error = Color(0xFFFF7A8A),
    onError = Color(0xFF3B000C),
    errorContainer = Color(0xFF5C1423),
    onErrorContainer = Color(0xFFFFD9DE),
    inverseSurface = Color(0xFFF5ECEE),
    inverseOnSurface = Color(0xFF1E1115),
    inversePrimary = Color(0xFF963D52),
    background = CrimsonPalette.DarkBackground,
    onBackground = CrimsonPalette.DarkTextPrimary,
    surface = CrimsonPalette.DarkSurface,
    onSurface = CrimsonPalette.DarkTextPrimary,
    surfaceVariant = CrimsonPalette.DarkSurfaceCard,
    onSurfaceVariant = CrimsonPalette.DarkTextSecondary,
    surfaceContainerLowest = CrimsonPalette.DarkBackground,
    surfaceContainerLow = CrimsonPalette.DarkSurface,
    surfaceContainer = CrimsonPalette.DarkSurface,
    surfaceContainerHigh = CrimsonPalette.DarkSurfaceCard,
    surfaceContainerHighest = CrimsonPalette.DarkSurfaceElevated,
    outline = CrimsonPalette.DarkHairline,
    outlineVariant = CrimsonPalette.DarkHairline,
)

val CrimsonLightColorScheme: ColorScheme = lightColorScheme(
    primary = CrimsonPalette.LightCrimsonPrimary,
    onPrimary = Color(0xFFFAF5F3),
    primaryContainer = Color(0xFFF5DADF),
    onPrimaryContainer = CrimsonPalette.LightCrimsonDeep,
    secondary = Color(0xFF7D5A50),
    onSecondary = Color.White,
    secondaryContainer = CrimsonPalette.LightSurfaceElevated,
    onSecondaryContainer = CrimsonPalette.LightTextPrimary,
    tertiary = CrimsonPalette.CrimsonPrimary,
    onTertiary = Color.White,
    error = Color(0xFFB3263E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DADC),
    onErrorContainer = Color(0xFF41000B),
    inverseSurface = Color(0xFF2D1F26),
    inverseOnSurface = Color(0xFFF5ECEE),
    inversePrimary = Color(0xFFE894A6),
    background = CrimsonPalette.LightBackground,
    onBackground = CrimsonPalette.LightTextPrimary,
    surface = CrimsonPalette.LightSurface,
    onSurface = CrimsonPalette.LightTextPrimary,
    surfaceVariant = CrimsonPalette.LightSurfaceCard,
    onSurfaceVariant = CrimsonPalette.LightTextSecondary,
    surfaceContainerLowest = CrimsonPalette.LightBackground,
    surfaceContainerLow = CrimsonPalette.LightSurface,
    surfaceContainer = CrimsonPalette.LightSurface,
    surfaceContainerHigh = CrimsonPalette.LightSurfaceCard,
    surfaceContainerHighest = CrimsonPalette.LightSurfaceElevated,
    outline = CrimsonPalette.LightHairline,
    outlineVariant = CrimsonPalette.LightHairline,
)

val CrimsonDarkTokens = LunariaThemeTokens(
    designTheme = DesignTheme.CRIMSON_RELIQUARY,
    isDark = true,
    isAmoled = false,
    moonGlow = CrimsonPalette.AntiqueGold,
    silverPetal = CrimsonPalette.DarkTextSecondary,
    petalLavender = CrimsonPalette.CrimsonPrimary,
    lunarMist = CrimsonPalette.CrimsonGlow,
    eclipseBase = CrimsonPalette.DarkBackground,
    eclipseSurface = CrimsonPalette.DarkSurface,
    eclipseCard = CrimsonPalette.DarkSurfaceCard,
    accountGradientTop = CrimsonPalette.DarkSurfaceElevated,
    accountGradientBottom = CrimsonPalette.DarkBackground,
    settingsBg = CrimsonPalette.DarkBackground,
    settingsCard = CrimsonPalette.DarkSurfaceCard,
    settingsDivider = CrimsonPalette.DarkHairline,
    onSurfacePrimary = CrimsonPalette.DarkTextPrimary,
    onSurfaceSecondary = CrimsonPalette.DarkTextSecondary,
    cardStroke = CrimsonPalette.DarkHairline,
    accentGradient = Brush.linearGradient(
        listOf(CrimsonPalette.CrimsonGlow, CrimsonPalette.CrimsonDeep),
    ),
    accountSheetBrush = Brush.verticalGradient(
        listOf(CrimsonPalette.DarkSurfaceElevated, CrimsonPalette.DarkBackground),
    ),
    pageBackdropBrush = Brush.verticalGradient(
        listOf(Color(0xFF1C1015), CrimsonPalette.DarkBackground, CrimsonPalette.DarkBackground),
    ),
    glassTint = Color(0xFF22151B).copy(alpha = 0.56f),
    glassRimTopLeft = CrimsonPalette.CrimsonGlow.copy(alpha = 0.30f),
    glassRimBottomRight = CrimsonPalette.CrimsonDeep.copy(alpha = 0.16f),
    glassShadowColor = Color(0xFF13090C).copy(alpha = 0.44f),
    pillIndicatorColor = CrimsonPalette.CrimsonPrimary.copy(alpha = 0.24f),
    pillIndicatorRimColor = CrimsonPalette.CrimsonGlow.copy(alpha = 0.36f),
    heroCardScrimColor = Color(0xFF160D11),
    success = Color(0xFF4DD49A),
    warning = Color(0xFFE8B45A),
    destructive = Color(0xFFFF7A8A),
    activeGlowColor = CrimsonPalette.CrimsonGlow.copy(alpha = 0.32f),
    cardCornerRadius = 14.dp,
    miniPlayerHeight = 58.dp,
    miniPlayerShape = RoundedCornerShape(percent = 50),
    navBarShape = RoundedCornerShape(percent = 50),
    tabPillShape = RoundedCornerShape(percent = 50),
    heroFullBleed = false,
    openLatestReleaseStack = false,
    showTrackDividers = true,
)

val CrimsonLightTokens = LunariaThemeTokens(
    designTheme = DesignTheme.CRIMSON_RELIQUARY,
    isDark = false,
    isAmoled = false,
    moonGlow = CrimsonPalette.LightCrimsonDeep,
    silverPetal = CrimsonPalette.LightTextSecondary,
    petalLavender = CrimsonPalette.LightCrimsonPrimary,
    lunarMist = CrimsonPalette.CrimsonPrimary,
    eclipseBase = CrimsonPalette.LightBackground,
    eclipseSurface = CrimsonPalette.LightSurface,
    eclipseCard = CrimsonPalette.LightSurfaceCard,
    accountGradientTop = CrimsonPalette.LightSurfaceElevated,
    accountGradientBottom = CrimsonPalette.LightBackground,
    settingsBg = CrimsonPalette.LightBackground,
    settingsCard = CrimsonPalette.LightSurfaceCard,
    settingsDivider = CrimsonPalette.LightHairline,
    onSurfacePrimary = CrimsonPalette.LightTextPrimary,
    onSurfaceSecondary = CrimsonPalette.LightTextSecondary,
    cardStroke = CrimsonPalette.LightHairline,
    accentGradient = Brush.linearGradient(
        listOf(CrimsonPalette.LightCrimsonPrimary, CrimsonPalette.LightCrimsonDeep),
    ),
    accountSheetBrush = Brush.verticalGradient(
        listOf(CrimsonPalette.LightSurface, CrimsonPalette.LightBackground),
    ),
    pageBackdropBrush = Brush.verticalGradient(
        listOf(Color(0xFFF6ECE9), CrimsonPalette.LightBackground, CrimsonPalette.LightBackground),
    ),
    glassTint = Color(0xFFFAF2F0).copy(alpha = 0.60f),
    glassRimTopLeft = CrimsonPalette.LightCrimsonPrimary.copy(alpha = 0.22f),
    glassRimBottomRight = CrimsonPalette.LightCrimsonPrimary.copy(alpha = 0.12f),
    glassShadowColor = Color(0xFF3A1219).copy(alpha = 0.14f),
    pillIndicatorColor = CrimsonPalette.LightCrimsonPrimary.copy(alpha = 0.14f),
    pillIndicatorRimColor = CrimsonPalette.LightCrimsonPrimary.copy(alpha = 0.26f),
    heroCardScrimColor = Color(0xFF1B0C10),
    success = Color(0xFF146C43),
    warning = Color(0xFF8F5600),
    destructive = Color(0xFFB3263E),
    activeGlowColor = CrimsonPalette.LightCrimsonPrimary.copy(alpha = 0.20f),
    cardCornerRadius = 14.dp,
    miniPlayerHeight = 58.dp,
    miniPlayerShape = RoundedCornerShape(percent = 50),
    navBarShape = RoundedCornerShape(percent = 50),
    tabPillShape = RoundedCornerShape(percent = 50),
    heroFullBleed = false,
    openLatestReleaseStack = false,
    showTrackDividers = true,
)

/** Editorial Serif display + crisp sans body typography for Crimson Reliquary. */
val CrimsonReliquaryTypography: Typography = Typography(
    displayLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.3).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.2).sp,
    ),
    displaySmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.15).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.2).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.1).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        letterSpacing = 0.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 25.sp,
        letterSpacing = 0.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.05.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.15.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp,
        fontFeatureSettings = "tnum",
    ),
    labelMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.25.sp,
        fontFeatureSettings = "tnum",
    ),
    labelSmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.3.sp,
        fontFeatureSettings = "tnum",
    ),
)

/** Subtle rose-wine radial vignette for Crimson Reliquary pages. */
fun DrawScope.drawCrimsonAtmosphericBackdrop(isDark: Boolean) {
    val glowColor = if (isDark) {
        Color(0xFF521828).copy(alpha = 0.26f)
    } else {
        Color(0xFF963D52).copy(alpha = 0.06f)
    }
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(glowColor, Color.Transparent),
            center = Offset(size.width * 0.5f, size.height * 0.10f),
            radius = size.maxDimension * 0.58f,
        ),
    )
}
