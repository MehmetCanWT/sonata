/*
 * Material 3 Expressive & Material You Dynamic Color Theme for Sonata Android.
 *
 * Supports Android 12+ (minSdk 31) wallpaper Dynamic Color when enabled, with a refined
 * fallback M3 Expressive tonal palette, tabular numeric labels, and tonal Liquid Glass.
 */
package dev.sonata.android.ui.theme

import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.data.DesignTheme

val Material3FallbackDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458),
    onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFEFB8C8),
    onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4),
    background = Color(0xFF141218),
    onBackground = Color(0xFFE6E0E9),
    surface = Color(0xFF141218),
    onSurface = Color(0xFFE6E0E9),
    surfaceVariant = Color(0xFF49454F),
    onSurfaceVariant = Color(0xFFCAC4D0),
    surfaceContainerLowest = Color(0xFF0F0D13),
    surfaceContainerLow = Color(0xFF1D1B20),
    surfaceContainer = Color(0xFF211F26),
    surfaceContainerHigh = Color(0xFF2B2930),
    surfaceContainerHighest = Color(0xFF36343B),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF49454F),
)

val Material3FallbackLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF6750A4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEADDFF),
    onPrimaryContainer = Color(0xFF21005D),
    secondary = Color(0xFF625B71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8DEF8),
    onSecondaryContainer = Color(0xFF1D192B),
    tertiary = Color(0xFF7D5260),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D),
    background = Color(0xFFFEF7FF),
    onBackground = Color(0xFF1D1B20),
    surface = Color(0xFFFEF7FF),
    onSurface = Color(0xFF1D1B20),
    surfaceVariant = Color(0xFFE7E0EC),
    onSurfaceVariant = Color(0xFF49454F),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F2FA),
    surfaceContainer = Color(0xFFF3EDF7),
    surfaceContainerHigh = Color(0xFFECE6F0),
    surfaceContainerHighest = Color(0xFFE6E0E9),
    outline = Color(0xFF79747E),
    outlineVariant = Color(0xFFCAC4D0),
)

/**
 * Resolves either wallpaper-driven Material You dynamic color (Android 12+) or the fallback
 * Sonata Material 3 Expressive tonal palette.
 */
@Composable
fun resolveMaterial3ColorScheme(
    darkTheme: Boolean,
    dynamicColor: Boolean,
): ColorScheme {
    val view = LocalView.current
    if (dynamicColor && !view.isInEditMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        return if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    return if (darkTheme) Material3FallbackDarkColorScheme else Material3FallbackLightColorScheme
}

/** Builds [LunariaThemeTokens] harmonized with the active Material 3 [colorScheme]. */
fun material3Tokens(
    colorScheme: ColorScheme,
    darkTheme: Boolean,
): LunariaThemeTokens = LunariaThemeTokens(
    designTheme = DesignTheme.MATERIAL_3,
    isDark = darkTheme,
    isAmoled = false,
    moonGlow = colorScheme.tertiary,
    silverPetal = colorScheme.onSurfaceVariant,
    petalLavender = colorScheme.primary,
    lunarMist = colorScheme.secondary,
    eclipseBase = colorScheme.background,
    eclipseSurface = colorScheme.surfaceContainer,
    eclipseCard = colorScheme.surfaceContainerHigh,
    accountGradientTop = colorScheme.surfaceContainerHigh,
    accountGradientBottom = colorScheme.background,
    settingsBg = colorScheme.background,
    settingsCard = colorScheme.surfaceContainer,
    settingsDivider = colorScheme.outlineVariant.copy(alpha = 0.55f),
    onSurfacePrimary = colorScheme.onSurface,
    onSurfaceSecondary = colorScheme.onSurfaceVariant,
    cardStroke = colorScheme.outlineVariant.copy(alpha = 0.60f),
    accentGradient = Brush.linearGradient(
        listOf(colorScheme.primary, colorScheme.tertiary),
    ),
    accountSheetBrush = Brush.verticalGradient(
        listOf(colorScheme.surfaceContainerHigh, colorScheme.surfaceContainerLowest),
    ),
    pageBackdropBrush = Brush.verticalGradient(
        listOf(colorScheme.background, colorScheme.background),
    ),
    glassTint = colorScheme.surfaceContainerHigh.copy(alpha = if (darkTheme) 0.58f else 0.66f),
    glassRimTopLeft = colorScheme.primary.copy(alpha = if (darkTheme) 0.28f else 0.22f),
    glassRimBottomRight = colorScheme.outlineVariant.copy(alpha = 0.20f),
    glassShadowColor = Color(0xFF0E0D14).copy(alpha = if (darkTheme) 0.32f else 0.10f),
    pillIndicatorColor = colorScheme.primary.copy(alpha = if (darkTheme) 0.18f else 0.14f),
    pillIndicatorRimColor = colorScheme.primary.copy(alpha = 0.32f),
    heroCardScrimColor = colorScheme.scrim,
    destructive = Color(0xFFE57373),
    activeGlowColor = colorScheme.primary.copy(alpha = if (darkTheme) 0.30f else 0.18f),
    cardCornerRadius = 18.dp,
    miniPlayerHeight = 64.dp,
    miniPlayerShape = RoundedCornerShape(22.dp),
    navBarShape = RoundedCornerShape(28.dp),
    tabPillShape = RoundedCornerShape(percent = 50),
    heroFullBleed = false,
    openLatestReleaseStack = false,
    showTrackDividers = false,
)

/** Expressive Material 3 typography scale with tabular numerals for durations & stats. */
val Material3ExpressiveTypography: Typography = Typography(
    displayLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 36.sp,
        lineHeight = 42.sp,
        letterSpacing = (-0.6).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.4).sp,
    ),
    displaySmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.25).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.35).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.1).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.15).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.05.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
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
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
        fontFeatureSettings = "tnum",
    ),
    labelMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.15.sp,
        fontFeatureSettings = "tnum",
    ),
    labelSmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp,
        fontFeatureSettings = "tnum",
    ),
)

/** Ultra-subtle tonal top wash fading cleanly into the Material 3 surface background. */
fun DrawScope.drawMaterial3AtmosphericBackdrop(
    primaryContainer: Color,
    isDark: Boolean,
) {
    val alpha = if (isDark) 0.14f else 0.18f
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(primaryContainer.copy(alpha = alpha), Color.Transparent),
            center = Offset(size.width * 0.22f, size.height * 0.06f),
            radius = size.maxDimension * 0.55f,
        ),
    )
}
