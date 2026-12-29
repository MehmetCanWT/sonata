/*
 * Material 3 Expressive & Material You Dynamic Color Theme for Sonata Android.
 *
 * Supports Android 12+ (minSdk 31) wallpaper Dynamic Color when enabled, with a refined
 * fallback M3 Expressive tonal palette, tabular numeric labels, opaque tonal M3 surfaces,
 * and optional toggleable Liquid Glass floating chrome.
 */
package dev.sonata.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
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
import dev.sonata.android.data.CustomMaterialPalette
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.MaterialPaletteStyle
import kotlin.math.abs
import kotlin.math.pow

/** Material 3 Expressive shape scale wired into [androidx.compose.material3.MaterialTheme.shapes]. */
val Material3ExpressiveShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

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
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF8C1D18),
    onErrorContainer = Color(0xFFF9DEDC),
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
    inverseSurface = Color(0xFFE6E0E9),
    inverseOnSurface = Color(0xFF322F35),
    inversePrimary = Color(0xFF6750A4),
    surfaceTint = Color(0xFFD0BCFF),
    scrim = Color(0xFF000000),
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
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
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
    inverseSurface = Color(0xFF322F35),
    inverseOnSurface = Color(0xFFF5EFF7),
    inversePrimary = Color(0xFFD0BCFF),
    surfaceTint = Color(0xFF6750A4),
    scrim = Color(0xFF000000),
    outline = Color(0xFF79747E),
    outlineVariant = Color(0xFFCAC4D0),
)

/** Curated Material 3 Expressive preset palettes ready for one-tap selection. */
val Material3PresetPalettes: List<CustomMaterialPalette> = listOf(
    CustomMaterialPalette("preset_violet", "Sonata Violet", 0xFF6750A4L, style = MaterialPaletteStyle.TONAL_SPOT),
    CustomMaterialPalette("preset_crimson", "Velvet Rose", 0xFFB83358L, style = MaterialPaletteStyle.VIBRANT),
    CustomMaterialPalette("preset_ocean", "Ocean Teal", 0xFF006D77L, style = MaterialPaletteStyle.TONAL_SPOT),
    CustomMaterialPalette("preset_emerald", "Emerald Grove", 0xFF1B7F4CL, style = MaterialPaletteStyle.TONAL_SPOT),
    CustomMaterialPalette("preset_amber", "Sunset Amber", 0xFFC76B16L, style = MaterialPaletteStyle.VIBRANT),
    CustomMaterialPalette("preset_indigo", "Midnight Indigo", 0xFF3949ABL, style = MaterialPaletteStyle.EXPRESSIVE),
    CustomMaterialPalette("preset_coral", "Coral Bloom", 0xFFD94F4FL, style = MaterialPaletteStyle.EXPRESSIVE),
    CustomMaterialPalette("preset_cyan", "Electric Cyan", 0xFF00839AL, style = MaterialPaletteStyle.VIBRANT),
    CustomMaterialPalette("preset_sakura", "Sakura Pink", 0xFFC24683L, style = MaterialPaletteStyle.TONAL_SPOT),
    CustomMaterialPalette("preset_mono", "Graphite Mono", 0xFF5A5C66L, style = MaterialPaletteStyle.MONOCHROME),
)

private fun seedArgbToHsl(argb: Long): FloatArray {
    val c = argb.toInt()
    val r = ((c ushr 16) and 0xFF) / 255f
    val g = ((c ushr 8) and 0xFF) / 255f
    val b = (c and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val l = (max + min) / 2f
    val s = if (delta == 0f) 0f else delta / (1f - abs(2f * l - 1f))
    val h = when {
        delta == 0f -> 0f
        max == r -> ((g - b) / delta) % 6f
        max == g -> ((b - r) / delta) + 2f
        else -> ((r - g) / delta) + 4f
    } * 60f
    return floatArrayOf(if (h < 0f) h + 360f else h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun tonalColor(hue: Float, sat: Float, tone: Float): Color {
    val h = ((hue % 360f) + 360f) % 360f
    val s = sat.coerceIn(0f, 1f)
    val l = (tone / 100f).coerceIn(0f, 1f)
    val c = (1f - abs(2f * l - 1f)) * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = l - c / 2f
    val (r1, g1, b1) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = 1f,
    )
}

private fun relativeLuminance(color: Color): Double {
    fun lin(v: Float): Double = if (v <= 0.03928f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    return 0.2126 * lin(color.red) + 0.7152 * lin(color.green) + 0.0722 * lin(color.blue)
}

private fun contrastRatio(first: Color, second: Color): Double {
    val l1 = relativeLuminance(first)
    val l2 = relativeLuminance(second)
    return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
}

private fun bestOnColor(bg: Color, preferredLight: Color, preferredDark: Color): Color {
    val bestPreferred = if (contrastRatio(bg, preferredLight) >= contrastRatio(bg, preferredDark)) {
        preferredLight
    } else {
        preferredDark
    }
    if (contrastRatio(bg, bestPreferred) >= 4.5) return bestPreferred
    val nearBlack = Color(0xFF0D0D12)
    return if (contrastRatio(bg, Color.White) >= contrastRatio(bg, nearBlack)) Color.White else nearBlack
}

private fun tonalColorWithContrast(
    hue: Float,
    sat: Float,
    initialTone: Float,
    against: Color,
    darken: Boolean,
    minContrast: Double = 4.6,
): Color {
    var tone = initialTone
    val step = if (darken) -3f else 3f
    repeat(30) {
        val candidate = tonalColor(hue, sat, tone)
        if (contrastRatio(candidate, against) >= minContrast) return candidate
        tone = (tone + step).coerceIn(2f, 98f)
    }
    return tonalColor(hue, sat, if (darken) 4f else 96f)
}

/**
 * Generates a complete WCAG-verified Material 3 Expressive [ColorScheme] from user-chosen
 * primary seed color, optional secondary/tertiary accent overrides, and [MaterialPaletteStyle].
 */
fun generateMaterial3ColorScheme(
    seedArgb: Long,
    darkTheme: Boolean,
    secondaryArgb: Long = 0L,
    tertiaryArgb: Long = 0L,
    style: MaterialPaletteStyle = MaterialPaletteStyle.TONAL_SPOT,
): ColorScheme {
    val primaryHsl = seedArgbToHsl(seedArgb)
    val baseHue = primaryHsl[0]
    val baseSat = primaryHsl[1].coerceAtLeast(if (style == MaterialPaletteStyle.MONOCHROME) 0f else 0.24f)

    val pSat = when (style) {
        MaterialPaletteStyle.TONAL_SPOT -> (baseSat * 0.85f).coerceIn(0.32f, 0.78f)
        MaterialPaletteStyle.VIBRANT -> (baseSat * 1.12f).coerceIn(0.54f, 0.94f)
        MaterialPaletteStyle.EXPRESSIVE -> (baseSat * 1.05f).coerceIn(0.48f, 0.90f)
        MaterialPaletteStyle.NEUTRAL -> (baseSat * 0.34f).coerceIn(0.10f, 0.28f)
        MaterialPaletteStyle.MONOCHROME -> 0.03f
    }

    val (sHue, sSat) = if (secondaryArgb != 0L) {
        val sh = seedArgbToHsl(secondaryArgb)
        sh[0] to if (style == MaterialPaletteStyle.MONOCHROME) 0.03f else sh[1].coerceIn(0.20f, 0.82f)
    } else {
        when (style) {
            MaterialPaletteStyle.TONAL_SPOT -> baseHue to (pSat * 0.36f).coerceIn(0.12f, 0.32f)
            MaterialPaletteStyle.VIBRANT -> (baseHue + 18f) to (pSat * 0.56f).coerceIn(0.24f, 0.52f)
            MaterialPaletteStyle.EXPRESSIVE -> (baseHue + 52f) to (pSat * 0.58f).coerceIn(0.28f, 0.58f)
            MaterialPaletteStyle.NEUTRAL -> baseHue to 0.10f
            MaterialPaletteStyle.MONOCHROME -> baseHue to 0.02f
        }
    }

    val (tHue, tSat) = if (tertiaryArgb != 0L) {
        val th = seedArgbToHsl(tertiaryArgb)
        th[0] to if (style == MaterialPaletteStyle.MONOCHROME) 0.04f else th[1].coerceIn(0.24f, 0.88f)
    } else {
        when (style) {
            MaterialPaletteStyle.TONAL_SPOT -> (baseHue + 60f) to (pSat * 0.58f).coerceIn(0.26f, 0.56f)
            MaterialPaletteStyle.VIBRANT -> (baseHue + 42f) to (pSat * 0.78f).coerceIn(0.42f, 0.76f)
            MaterialPaletteStyle.EXPRESSIVE -> (baseHue + 135f) to (pSat * 0.76f).coerceIn(0.42f, 0.78f)
            MaterialPaletteStyle.NEUTRAL -> (baseHue + 35f) to 0.18f
            MaterialPaletteStyle.MONOCHROME -> baseHue to 0.04f
        }
    }

    val neutralSat = when (style) {
        MaterialPaletteStyle.TONAL_SPOT -> 0.08f
        MaterialPaletteStyle.VIBRANT -> 0.12f
        MaterialPaletteStyle.EXPRESSIVE -> 0.14f
        MaterialPaletteStyle.NEUTRAL -> 0.05f
        MaterialPaletteStyle.MONOCHROME -> 0.01f
    }
    val neutralVarSat = (neutralSat * 1.65f).coerceAtMost(0.22f)

    return if (darkTheme) {
        val bg = tonalColor(baseHue, neutralSat, 7.5f)
        val primary = tonalColorWithContrast(baseHue, pSat, 78f, bg, darken = false)
        val primaryContainer = tonalColor(baseHue, (pSat * 0.90f).coerceAtMost(0.85f), 26f)
        val secondary = tonalColorWithContrast(sHue, sSat, 76f, bg, darken = false)
        val secondaryContainer = tonalColor(sHue, sSat, 25f)
        val tertiary = tonalColorWithContrast(tHue, tSat, 78f, bg, darken = false)
        val tertiaryContainer = tonalColor(tHue, tSat, 26f)
        val onSurface = tonalColor(baseHue, neutralSat * 0.6f, 91f)
        val surfaceContainerHighest = tonalColor(baseHue, neutralSat, 21.5f)
        val onSurfaceVariant = tonalColorWithContrast(
            baseHue,
            neutralVarSat * 0.8f,
            78f,
            surfaceContainerHighest,
            darken = false,
        )
        val inverseSurface = onSurface
        val inverseOnSurface = tonalColorWithContrast(
            baseHue,
            neutralSat,
            18f,
            inverseSurface,
            darken = true,
        )
        val inversePrimary = tonalColorWithContrast(
            baseHue,
            pSat,
            40f,
            inverseSurface,
            darken = true,
        )
        darkColorScheme(
            primary = primary,
            onPrimary = bestOnColor(primary, Color.White, tonalColor(baseHue, pSat, 14f)),
            primaryContainer = primaryContainer,
            onPrimaryContainer = bestOnColor(primaryContainer, tonalColor(baseHue, pSat, 94f), Color(0xFF101014)),
            secondary = secondary,
            onSecondary = bestOnColor(secondary, Color.White, tonalColor(sHue, sSat, 14f)),
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = bestOnColor(secondaryContainer, tonalColor(sHue, sSat, 94f), Color(0xFF101014)),
            tertiary = tertiary,
            onTertiary = bestOnColor(tertiary, Color.White, tonalColor(tHue, tSat, 14f)),
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = bestOnColor(tertiaryContainer, tonalColor(tHue, tSat, 94f), Color(0xFF101014)),
            error = Color(0xFFF2B8B5),
            onError = Color(0xFF601410),
            errorContainer = Color(0xFF8C1D18),
            onErrorContainer = Color(0xFFF9DEDC),
            background = bg,
            onBackground = onSurface,
            surface = bg,
            onSurface = onSurface,
            surfaceVariant = tonalColor(baseHue, neutralVarSat, 26f),
            onSurfaceVariant = onSurfaceVariant,
            surfaceContainerLowest = tonalColor(baseHue, neutralSat, 5f),
            surfaceContainerLow = tonalColor(baseHue, neutralSat, 11f),
            surfaceContainer = tonalColor(baseHue, neutralSat, 13.5f),
            surfaceContainerHigh = tonalColor(baseHue, neutralSat, 17f),
            surfaceContainerHighest = surfaceContainerHighest,
            inverseSurface = inverseSurface,
            inverseOnSurface = inverseOnSurface,
            inversePrimary = inversePrimary,
            surfaceTint = primary,
            scrim = Color(0xFF000000),
            outline = tonalColor(baseHue, neutralVarSat * 0.8f, 56f),
            outlineVariant = tonalColor(baseHue, neutralVarSat, 28f),
        )
    } else {
        val bg = tonalColor(baseHue, neutralSat, 98.5f)
        val primary = tonalColorWithContrast(baseHue, pSat, 40f, bg, darken = true)
        val primaryContainer = tonalColor(baseHue, (pSat * 0.92f).coerceAtMost(0.85f), 90f)
        val secondary = tonalColorWithContrast(sHue, sSat, 42f, bg, darken = true)
        val secondaryContainer = tonalColor(sHue, sSat, 90f)
        val tertiary = tonalColorWithContrast(tHue, tSat, 42f, bg, darken = true)
        val tertiaryContainer = tonalColor(tHue, tSat, 90f)
        val onSurface = tonalColor(baseHue, neutralSat, 12f)
        val surfaceContainerHighest = tonalColor(baseHue, neutralSat, 89.5f)
        val onSurfaceVariant = tonalColorWithContrast(
            baseHue,
            neutralVarSat,
            32f,
            surfaceContainerHighest,
            darken = true,
        )
        val inverseSurface = tonalColor(baseHue, neutralSat, 19f)
        val inverseOnSurface = tonalColorWithContrast(
            baseHue,
            neutralSat * 0.6f,
            94f,
            inverseSurface,
            darken = false,
        )
        val inversePrimary = tonalColorWithContrast(
            baseHue,
            pSat,
            78f,
            inverseSurface,
            darken = false,
        )
        lightColorScheme(
            primary = primary,
            onPrimary = bestOnColor(primary, Color.White, Color(0xFF101014)),
            primaryContainer = primaryContainer,
            onPrimaryContainer = bestOnColor(primaryContainer, Color.White, tonalColor(baseHue, pSat, 14f)),
            secondary = secondary,
            onSecondary = bestOnColor(secondary, Color.White, Color(0xFF101014)),
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = bestOnColor(secondaryContainer, Color.White, tonalColor(sHue, sSat, 14f)),
            tertiary = tertiary,
            onTertiary = bestOnColor(tertiary, Color.White, Color(0xFF101014)),
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = bestOnColor(tertiaryContainer, Color.White, tonalColor(tHue, tSat, 14f)),
            error = Color(0xFFB3261E),
            onError = Color(0xFFFFFFFF),
            errorContainer = Color(0xFFF9DEDC),
            onErrorContainer = Color(0xFF410E0B),
            background = bg,
            onBackground = onSurface,
            surface = bg,
            onSurface = onSurface,
            surfaceVariant = tonalColor(baseHue, neutralVarSat, 90f),
            onSurfaceVariant = onSurfaceVariant,
            surfaceContainerLowest = Color.White,
            surfaceContainerLow = tonalColor(baseHue, neutralSat, 96.5f),
            surfaceContainer = tonalColor(baseHue, neutralSat, 94.5f),
            surfaceContainerHigh = tonalColor(baseHue, neutralSat, 92f),
            surfaceContainerHighest = surfaceContainerHighest,
            inverseSurface = inverseSurface,
            inverseOnSurface = inverseOnSurface,
            inversePrimary = inversePrimary,
            surfaceTint = primary,
            scrim = Color(0xFF000000),
            outline = tonalColor(baseHue, neutralVarSat, 48f),
            outlineVariant = tonalColor(baseHue, neutralVarSat, 79f),
        )
    }
}

/**
 * Resolves either wallpaper-driven Material You dynamic color (Android 12+), a user-selected
 * custom Material 3 palette, or the fallback Sonata Material 3 Expressive tonal palette.
 */
@Composable
fun resolveMaterial3ColorScheme(
    darkTheme: Boolean,
    dynamicColor: Boolean,
    customSeedArgb: Long = 0L,
    customSecondaryArgb: Long = 0L,
    customTertiaryArgb: Long = 0L,
    paletteStyle: MaterialPaletteStyle = MaterialPaletteStyle.TONAL_SPOT,
): ColorScheme {
    val view = LocalView.current
    if (dynamicColor && !view.isInEditMode) {
        val context = LocalContext.current
        return if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    if (customSeedArgb != 0L) {
        return generateMaterial3ColorScheme(
            seedArgb = customSeedArgb,
            darkTheme = darkTheme,
            secondaryArgb = customSecondaryArgb,
            tertiaryArgb = customTertiaryArgb,
            style = paletteStyle,
        )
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
    glassShadowColor = colorScheme.scrim.copy(alpha = if (darkTheme) 0.32f else 0.10f),
    pillIndicatorColor = colorScheme.primary.copy(alpha = if (darkTheme) 0.18f else 0.14f),
    pillIndicatorRimColor = colorScheme.primary.copy(alpha = 0.32f),
    heroCardScrimColor = colorScheme.scrim,
    destructive = colorScheme.error,
    success = if (darkTheme) Color(0xFF6DD58C) else Color(0xFF146C2E),
    warning = if (darkTheme) Color(0xFFFFCA62) else Color(0xFF8C5000),
    activeGlowColor = colorScheme.primary.copy(alpha = if (darkTheme) 0.30f else 0.18f),
    cardCornerRadius = 16.dp,
    miniPlayerHeight = 58.dp,
    miniPlayerShape = RoundedCornerShape(percent = 50),
    navBarShape = RoundedCornerShape(percent = 50),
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
