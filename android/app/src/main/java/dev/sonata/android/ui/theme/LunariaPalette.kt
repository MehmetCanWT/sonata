/*
 * Shared Theme Contract, Neutral Monochrome Color Constants, & App Typography for Sonata Android.
 *
 * Theme implementation lives in BasicTheme.kt (Light & Dark Basic monochrome tokens).
 */
package dev.sonata.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.R
import dev.sonata.android.data.DesignTheme

/**
 * Resolved palette & structural design tokens for Basic Light / Dark mode.
 */
@Immutable
data class LunariaThemeTokens(
    val designTheme: DesignTheme = DesignTheme.BASIC,
    val isDark: Boolean,
    val isAmoled: Boolean,
    val moonGlow: Color,
    val silverPetal: Color,
    val petalLavender: Color,
    val lunarMist: Color,
    val eclipseBase: Color,
    val eclipseSurface: Color,
    val eclipseCard: Color,
    val accountGradientTop: Color,
    val accountGradientBottom: Color,
    val settingsBg: Color,
    val settingsCard: Color,
    val settingsDivider: Color,
    val onSurfacePrimary: Color,
    val onSurfaceSecondary: Color,
    val cardStroke: Color,
    val accentGradient: Brush,
    val accountSheetBrush: Brush,
    val pageBackdropBrush: Brush = Brush.verticalGradient(
        colors = listOf(eclipseSurface, eclipseBase),
    ),
    val glassTint: Color = if (isDark) {
        BasicPalette.DarkSurface.copy(alpha = 0.40f)
    } else {
        Color(0xFFFAFAFA).copy(alpha = 0.40f)
    },
    val glassRimTopLeft: Color = Color.White.copy(alpha = if (isDark) 0.22f else 0.72f),
    val glassRimBottomRight: Color = Color.White.copy(alpha = if (isDark) 0.08f else 0.24f),
    val glassShadowColor: Color = Color(0xFF0A0A0E).copy(alpha = if (isDark) 0.40f else 0.14f),
    val pillIndicatorColor: Color = Color.White.copy(alpha = if (isDark) 0.14f else 0.50f),
    val pillIndicatorRimColor: Color = Color.White.copy(alpha = if (isDark) 0.20f else 0.65f),
    val heroCardScrimColor: Color = Color(0xFF0C0C10),
    val destructive: Color = Color(0xFFE57373),
    val success: Color = if (isDark) BasicPalette.SuccessDark else BasicPalette.SuccessLight,
    val warning: Color = if (isDark) BasicPalette.WarningDark else BasicPalette.WarningLight,
    val activeGlowColor: Color = Color.White.copy(alpha = if (isDark) 0.34f else 0.16f),
    val cardCornerRadius: Dp = 12.dp,
    val miniPlayerHeight: Dp = 56.dp,
    val miniPlayerShape: RoundedCornerShape = RoundedCornerShape(percent = 50),
    val navBarShape: RoundedCornerShape = RoundedCornerShape(percent = 50),
    val tabPillShape: RoundedCornerShape = RoundedCornerShape(percent = 50),
    val heroFullBleed: Boolean = true,
    val openLatestReleaseStack: Boolean = false,
    val showTrackDividers: Boolean = true,
) {
    val isBasic: Boolean get() = designTheme == DesignTheme.BASIC
    val isCrimsonReliquary: Boolean get() = designTheme == DesignTheme.CRIMSON_RELIQUARY
    val isMaterial3: Boolean get() = designTheme == DesignTheme.MATERIAL_3
    val cardShape: Shape get() = RoundedCornerShape(cardCornerRadius)
}

/** CompositionLocal supplying the active [LunariaThemeTokens]. */
val LocalLunariaColors = staticCompositionLocalOf { BasicDarkTokens }

/** Draws theme-specific subtle atmospheric backdrop washes. */
fun DrawScope.drawThemeAtmosphericBackdrop(
    designTheme: DesignTheme,
    isDark: Boolean,
    accent: Color,
    @Suppress("UNUSED_PARAMETER") mist: Color,
) {
    when (designTheme) {
        DesignTheme.BASIC -> drawBasicAtmosphericBackdrop(isDark = isDark)
        DesignTheme.CRIMSON_RELIQUARY -> drawCrimsonAtmosphericBackdrop(isDark = isDark)
        DesignTheme.MATERIAL_3 -> drawMaterial3AtmosphericBackdrop(primaryContainer = accent, isDark = isDark)
    }
}

/** Returns the Material 3 [ColorScheme] for the requested design theme and light/dark mode. */
fun lunariaColorScheme(
    darkTheme: Boolean,
    amoled: Boolean = false,
    designTheme: DesignTheme = DesignTheme.BASIC,
): ColorScheme {
    val effectiveDark = darkTheme || amoled
    return when (designTheme) {
        DesignTheme.BASIC -> if (effectiveDark) BasicDarkColorScheme else BasicLightColorScheme
        DesignTheme.CRIMSON_RELIQUARY -> if (effectiveDark) CrimsonDarkColorScheme else CrimsonLightColorScheme
        DesignTheme.MATERIAL_3 -> if (effectiveDark) Material3FallbackDarkColorScheme else Material3FallbackLightColorScheme
    }
}

/** Returns the [LunariaThemeTokens] for the requested design theme and light/dark mode. */
fun lunariaTokens(
    darkTheme: Boolean,
    amoled: Boolean = false,
    designTheme: DesignTheme = DesignTheme.BASIC,
): LunariaThemeTokens {
    val effectiveDark = darkTheme || amoled
    return when (designTheme) {
        DesignTheme.BASIC -> if (effectiveDark) BasicDarkTokens else BasicLightTokens
        DesignTheme.CRIMSON_RELIQUARY -> if (effectiveDark) CrimsonDarkTokens else CrimsonLightTokens
        DesignTheme.MATERIAL_3 -> material3Tokens(
            colorScheme = if (effectiveDark) Material3FallbackDarkColorScheme else Material3FallbackLightColorScheme,
            darkTheme = effectiveDark,
        )
    }
}

// =============================================================================
// App-Wide Open-Source Font Family (Plus Jakarta Sans, SIL OFL 1.1)
// =============================================================================

val SonataAppFontFamily: FontFamily = FontFamily(
    Font(R.font.sonata_sans_regular, FontWeight.Normal),
    Font(R.font.sonata_sans_medium, FontWeight.Medium),
    Font(R.font.sonata_sans_semibold, FontWeight.SemiBold),
    Font(R.font.sonata_sans_bold, FontWeight.Bold),
    Font(R.font.sonata_sans_bold, FontWeight.ExtraBold),
)

val SonataTypography: Typography = Typography(
    displayLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 34.sp,
        lineHeight = 39.sp,
        letterSpacing = (-0.95).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 33.sp,
        letterSpacing = (-0.65).sp,
    ),
    displaySmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 29.sp,
        letterSpacing = (-0.45).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 30.sp,
        lineHeight = 35.sp,
        letterSpacing = (-0.75).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.25).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.25).sp,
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
        letterSpacing = 0.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = SonataAppFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.05.sp,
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
