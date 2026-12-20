/*
 * Neutral Crystal-Clear Liquid Glass Surface System for Sonata Android.
 *
 * Uses Android 12+ RenderEffect backdrop blur, vibrancy, and Android 13+ AGSL lens refraction
 * with neutral light/dark glass tinting (no theme-colored pink or purple tint), directional
 * highlight rim, and clean flat fallback when Liquid Glass or dynamic blur is disabled.
 */
package dev.sonata.android

import android.os.Build
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.sonata.android.backdrop.Backdrop
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.drawBackdrop
import dev.sonata.android.backdrop.effects.blur
import dev.sonata.android.backdrop.effects.colorControls
import dev.sonata.android.backdrop.effects.lens
import dev.sonata.android.backdrop.highlight.Highlight
import dev.sonata.android.backdrop.highlight.HighlightElement
import dev.sonata.android.backdrop.internal.ShapeProvider
import dev.sonata.android.backdrop.shadow.Shadow
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.sonataSpecularRim

/** Whether the Liquid Glass navigation bar and floating controls are turned on. */
val LocalLiquidGlassEnabled = staticCompositionLocalOf { false }

/** Whether Liquid Glass uses frosted-only performance mode (no AGSL lens refraction). */
val LocalGlassPerformance = staticCompositionLocalOf { false }

/** Whether dynamic backdrop blur is replaced with solid surfaces. */
val LocalReduceDynamicBlur = staticCompositionLocalOf { false }

/** Whether tab bar and pill spring animations are snapped immediately. */
val LocalReduceAnimation = staticCompositionLocalOf { false }

/** Whether animated cover artwork / station / experience loops are enabled. */
val LocalAnimatedArtwork = staticCompositionLocalOf { true }

/** The backdrop content (app UI) that a Liquid Glass surface samples from. */
val LocalAppBackdrop = staticCompositionLocalOf<Backdrop> { error("No AppBackdrop provided") }

/**
 * Records the rendered bar glass surface so the travelling selection pill can refract
 * the glass surface directly above it.
 */
internal val LocalGlassExport = compositionLocalOf<LayerBackdrop?> { null }

/**
 * Optional override forcing dark-surface Liquid Glass ink/tint inside dark-canvas screens
 * (such as Now Playing) even when the app theme is Light Mode.
 */
internal val LocalGlassDarkSurface = compositionLocalOf<Boolean?> { null }

/** Resolves whether a glass menu or control sits on a dark glass surface. */
@Composable
fun isGlassDarkSurface(forceDark: Boolean = false): Boolean =
    forceDark || (LocalGlassDarkSurface.current ?: LocalLunariaColors.current.isDark)

/**
 * Pure, JVM-testable resolver for [glassMenuSurfaceTint].
 *
 * Guarantees the glass menu surface polarity matches [darkSurface] even when it differs from
 * the surrounding app theme (e.g. bright pastel Now Playing cover in Dark Mode, or dark Now
 * Playing backdrop in Light Mode), preventing black-on-dark or white-on-light text collapse.
 */
internal fun resolveGlassMenuSurfaceTint(
    darkSurface: Boolean,
    isThemeDark: Boolean,
    designTheme: dev.sonata.android.data.DesignTheme,
    schemeDarkSurface: Color,
    schemeLightSurface: Color,
): Color = if (darkSurface) {
    val base = if (isThemeDark && relativeLuminance(schemeDarkSurface) < 0.12) {
        schemeDarkSurface
    } else {
        when (designTheme) {
            dev.sonata.android.data.DesignTheme.CRIMSON_RELIQUARY -> Color(0xFF1A0D12)
            dev.sonata.android.data.DesignTheme.MATERIAL_3 -> Color(0xFF141118)
            dev.sonata.android.data.DesignTheme.BASIC -> Color(0xFF0C0C10)
        }
    }
    base.copy(alpha = 0.84f)
} else {
    val base = if (!isThemeDark && relativeLuminance(schemeLightSurface) > 0.78) {
        schemeLightSurface
    } else {
        when (designTheme) {
            dev.sonata.android.data.DesignTheme.CRIMSON_RELIQUARY -> Color(0xFFFAF2F0)
            dev.sonata.android.data.DesignTheme.MATERIAL_3 -> Color(0xFFF6F2F8)
            dev.sonata.android.data.DesignTheme.BASIC -> Color(0xFFF6F6FA)
        }
    }
    base.copy(alpha = 0.88f)
}

/**
 * Pure Kotlin WCAG 2.1 relative luminance (0.0 .. 1.0) using sRGB transfer math.
 * Safe in plain JVM unit tests without Android framework stubs.
 */
internal fun relativeLuminance(color: Color): Double {
    fun linearize(channel: Float): Double {
        val c = channel.coerceIn(0f, 1f).toDouble()
        return if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * linearize(color.red) +
        0.7152 * linearize(color.green) +
        0.0722 * linearize(color.blue)
}

/**
 * Pure Kotlin WCAG 2.1 contrast ratio (1.0 .. 21.0) between two opaque colors.
 */
internal fun wcagContrast(fg: Color, bg: Color): Double {
    val l1 = relativeLuminance(fg)
    val l2 = relativeLuminance(bg)
    val lighter = maxOf(l1, l2)
    val darker = minOf(l1, l2)
    return (lighter + 0.05) / (darker + 0.05)
}

/**
 * Pure Kotlin HSL-based ink contrast guard for accents rendered on Liquid Glass menus.
 *
 * Clamps lightness to `<= 0.38f` on light surfaces and `>= 0.68f` on dark surfaces, then
 * nudges lightness further if needed (e.g. high-luminance yellows on light glass) so the
 * returned ink achieves at least WCAG AA 4.5:1 contrast while preserving hue and saturation.
 */
internal fun ensureContrastInk(accent: Color, onDarkSurface: Boolean): Color {
    val r = accent.red.coerceIn(0f, 1f)
    val g = accent.green.coerceIn(0f, 1f)
    val b = accent.blue.coerceIn(0f, 1f)
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min

    var h = 0f
    var l = (max + min) * 0.5f
    val s = if (delta == 0f) {
        0f
    } else {
        h = when (max) {
            r -> ((g - b) / delta + if (g < b) 6f else 0f) * 60f
            g -> ((b - r) / delta + 2f) * 60f
            else -> ((r - g) / delta + 4f) * 60f
        }
        if (l > 0.5f) delta / (2f - max - min) else delta / (max + min)
    }

    l = if (onDarkSurface) l.coerceAtLeast(0.68f) else l.coerceAtMost(0.38f)
    val refBg = if (onDarkSurface) Color(0xFF141118) else Color(0xFFF6F2F8)
    var candidate = hslToComposeColor(h, s, l, accent.alpha)
    var guard = 0
    while (wcagContrast(candidate, refBg) < 4.5 && guard < 50) {
        l = if (onDarkSurface) (l + 0.02f).coerceAtMost(1f) else (l - 0.02f).coerceAtLeast(0f)
        candidate = hslToComposeColor(h, s, l, accent.alpha)
        if (l <= 0f || l >= 1f) break
        guard++
    }
    return candidate
}

private fun hslToComposeColor(h: Float, s: Float, l: Float, alpha: Float): Color {
    val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
    val hp = ((h % 360f) + 360f) % 360f / 60f
    val x = c * (1f - kotlin.math.abs(hp % 2f - 1f))
    val (r1, g1, b1) = when {
        hp < 1f -> Triple(c, x, 0f)
        hp < 2f -> Triple(x, c, 0f)
        hp < 3f -> Triple(0f, c, x)
        hp < 4f -> Triple(0f, x, c)
        hp < 5f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val m = l - c * 0.5f
    return Color(
        red = (r1 + m).coerceIn(0f, 1f),
        green = (g1 + m).coerceIn(0f, 1f),
        blue = (b1 + m).coerceIn(0f, 1f),
        alpha = alpha.coerceIn(0f, 1f),
    )
}

/**
 * Adaptive high-contrast surface tint for Liquid Glass floating menus/sheets.
 * Preserves the exact refractive lens + vibrancy pipeline of the Home bottom bar while
 * guaranteeing WCAG-legible text even over pure white or pure black artwork behind the glass.
 */
@Composable
fun glassMenuSurfaceTint(forceDark: Boolean = false): Color {
    val tokens = LocalLunariaColors.current
    val dark = isGlassDarkSurface(forceDark)
    return resolveGlassMenuSurfaceTint(
        darkSurface = dark,
        isThemeDark = tokens.isDark,
        designTheme = tokens.designTheme,
        schemeDarkSurface = MaterialTheme.colorScheme.surfaceContainerLowest,
        schemeLightSurface = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}

/** Crisp primary ink color for text and icons rendered on Liquid Glass menus/sheets. */
@Composable
fun glassMenuPrimaryInk(forceDark: Boolean = false): Color =
    if (isGlassDarkSurface(forceDark)) Color.White else Color(0xFF101014)

/** High-contrast secondary/subtitle ink color for Liquid Glass menus/sheets (never washes out). */
@Composable
fun glassMenuSecondaryInk(forceDark: Boolean = false): Color =
    if (isGlassDarkSurface(forceDark)) Color.White.copy(alpha = 0.78f) else Color(0xFF101014).copy(alpha = 0.72f)

/** Subtle crisp hairline divider color inside Liquid Glass menus/sheets. */
@Composable
fun glassMenuDividerColor(forceDark: Boolean = false): Color =
    if (isGlassDarkSurface(forceDark)) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.10f)

/** Standard spring used by glass navigation transitions. */
internal val GlassSpring = spring<Float>(dampingRatio = 0.72f, stiffness = 320f)

/** Backdrop blur pipeline requires RenderEffect on RenderNode (Android 12 / API 31+). */
fun isGlassSupported(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt >= Build.VERSION_CODES.S

// Crystal-clear neutral Liquid Glass optical constants
private const val VIBRANCY = 1f
private const val BLUR_RADIUS_DP = 5f
private const val LENS_HEIGHT = 0.5f
private const val LENS_AMOUNT = 0.5f
private const val LENS_MAX_DP = 48f
private const val GLASS_RESOLUTION_SCALE = 0.5f
private const val FROST_BLUR_RADIUS_DP = 16f
private const val FROST_RESOLUTION_SCALE = 0.25f

/** Subtle neutral hairline along a bar's edge when Liquid Glass is off or lightweight. */
internal val GLASS_EDGE_WIDTH = 0.5.dp
internal val GLASS_EDGE_COLOR = Color.White.copy(alpha = 0.10f)

/** Neutral icon and label color for content sitting on a glass surface. */
@Composable
fun glassContentColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) Color.Black else Color.White

/** Theme-aware selected-tab indicator color for a glass surface (pure white lift in Basic). */
@Composable
fun glassIndicatorColor(): Color {
    val tokens = LocalLunariaColors.current
    if (!tokens.isBasic) {
        return tokens.pillIndicatorColor
    }
    return if (MaterialTheme.colorScheme.surface.luminance() > 0.5f) {
        Color.White.copy(alpha = 0.5f)
    } else {
        Color.White.copy(alpha = DARK_INDICATOR_OPACITY)
    }
}

private const val DARK_INDICATOR_OPACITY = 0.14f

private val DefaultGlassHighlight: () -> Highlight? = { Highlight.Default }
private val DefaultGlassShadow: () -> Shadow? = { Shadow.Default }

/**
 * Lightweight visual match for theme-adapted Liquid Glass over a stable background without
 * backdrop capture, blur, or lens refraction. Falls back to [fallbackColor] when disabled.
 */
@Composable
fun Modifier.lightweightLiquidGlass(
    shape: CornerBasedShape,
    fallbackColor: Color,
): Modifier {
    val tokens = LocalLunariaColors.current
    val useGlass = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    val shapeBlock: () -> Shape = remember(shape) { { shape } }
    val shapeProvider = remember(shapeBlock) { ShapeProvider(shapeBlock) }

    return clip(shape)
        .background(
            color = if (useGlass) tokens.glassTint else fallbackColor,
            shape = shape,
        )
        .then(
            if (useGlass) {
                HighlightElement(
                    shapeProvider = shapeProvider,
                    highlight = DefaultGlassHighlight,
                )
            } else {
                Modifier
            },
        )
        .border(GLASS_EDGE_WIDTH, if (useGlass) GLASS_EDGE_COLOR else tokens.cardStroke, shape)
}

/**
 * Renders this composable as a crystal-clear neutral Liquid Glass surface sampling
 * [LocalAppBackdrop]: vibrancy, blur, Android 13+ lens refraction with chromatic aberration,
 * directional highlight, contact shadow, and neutral light/dark surface tint.
 *
 * When Liquid Glass is turned off, unsupported, or dynamic blur is reduced, renders a crisp
 * solid surface with a subtle hairline edge.
 */
@Composable
fun Modifier.liquidGlass(
    shape: CornerBasedShape,
    /** Drawn over the glass in place of the neutral default tint when explicitly requested. */
    surfaceTint: Color? = null,
    chromaticAberration: Boolean = false,
): Modifier {
    val tokens = LocalLunariaColors.current
    val darkSurface = isGlassDarkSurface()
    val polarityMismatch = darkSurface != tokens.isDark
    if (!LocalLiquidGlassEnabled.current || !isGlassSupported()) {
        val fallbackBg = if (polarityMismatch) {
            if (darkSurface) Color(0xFF141418) else Color(0xFFF6F2F8)
        } else {
            tokens.eclipseSurface
        }
        val fallbackBorder = if (polarityMismatch) {
            if (darkSurface) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.12f)
        } else {
            tokens.cardStroke
        }
        return clip(shape)
            .background(fallbackBg, shape)
            .border(GLASS_EDGE_WIDTH, fallbackBorder, shape)
    }
    if (LocalReduceDynamicBlur.current) {
        val reducedBg = if (polarityMismatch) {
            if (darkSurface) Color(0xFF141418) else Color(0xFFF6F2F8)
        } else {
            MaterialTheme.colorScheme.surface
        }
        val reducedBorder = if (polarityMismatch) {
            if (darkSurface) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.12f)
        } else {
            GLASS_EDGE_COLOR
        }
        return clip(shape)
            .background(reducedBg, shape)
            .border(GLASS_EDGE_WIDTH, reducedBorder, shape)
    }
    val glassPerformance = LocalGlassPerformance.current
    val backdrop = LocalAppBackdrop.current
    val exportedBackdrop = LocalGlassExport.current
    val density = LocalDensity.current
    val resolutionScale = if (glassPerformance) FROST_RESOLUTION_SCALE else GLASS_RESOLUTION_SCALE
    val blurRadiusDp = if (glassPerformance) FROST_BLUR_RADIUS_DP else BLUR_RADIUS_DP
    val blurPx = with(density) { blurRadiusDp.dp.toPx() } * resolutionScale
    val lensHeightPx = with(density) { (LENS_HEIGHT * LENS_MAX_DP).dp.toPx() } * resolutionScale
    val lensAmountPx = with(density) { (LENS_AMOUNT * LENS_MAX_DP).dp.toPx() } * resolutionScale
    // Keep floating controls translucent and polarity-matched even when the theme uses a denser tint for menus.
    val surfaceTintColor = surfaceTint ?: if (polarityMismatch) {
        if (darkSurface) Color(0xFF121216).copy(alpha = 0.34f) else Color(0xFFF6F2F8).copy(alpha = 0.44f)
    } else {
        tokens.glassTint.copy(alpha = if (darkSurface) 0.28f else 0.34f)
    }

    val shapeBlock: () -> Shape = remember(shape) { { shape } }
    val effectsBlock: dev.sonata.android.backdrop.BackdropEffectScope.() -> Unit = remember(
        glassPerformance,
        blurPx,
        lensHeightPx,
        lensAmountPx,
        chromaticAberration,
    ) {
        {
            colorControls(saturation = 1f + 0.5f * VIBRANCY)
            blur(blurPx)
            if (!glassPerformance && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                lens(
                    refractionHeight = lensHeightPx,
                    refractionAmount = lensAmountPx,
                    depthEffect = true,
                    chromaticAberration = chromaticAberration,
                )
            }
        }
    }
    val onDrawSurfaceBlock: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = remember(surfaceTintColor) {
        {
            drawRect(color = surfaceTintColor, size = size)
        }
    }

    return drawBackdrop(
        backdrop = backdrop,
        shape = shapeBlock,
        effects = effectsBlock,
        highlight = DefaultGlassHighlight,
        shadow = DefaultGlassShadow,
        onDrawSurface = onDrawSurfaceBlock,
        exportedBackdrop = exportedBackdrop,
        backdropScale = resolutionScale,
    )
}

/**
 * Reusable Liquid Glass button/bar modifier using neutral crystal-clear glass when enabled
 * and falling back to a crisp flat solid surface when Liquid Glass is turned off.
 */
@Composable
fun Modifier.sonataThemeGlassButton(
    shape: CornerBasedShape,
    surfaceTint: Color? = null,
    fallbackColor: Color = LocalLunariaColors.current.eclipseSurface,
    chromaticAberration: Boolean = false,
    shadowElevation: Dp = 6.dp,
): Modifier {
    val tokens = LocalLunariaColors.current
    val glassOn = LocalLiquidGlassEnabled.current && isGlassSupported() && !LocalReduceDynamicBlur.current
    if (glassOn) {
        val baseGlass = this.liquidGlass(
            shape = shape,
            surfaceTint = surfaceTint,
            chromaticAberration = chromaticAberration,
        )
        return if (tokens.isBasic) {
            baseGlass
        } else {
            baseGlass.sonataSpecularRim(shape = shape, strokeWidth = 0.75.dp)
        }
    }
    return this
        .shadow(
            elevation = (shadowElevation * 0.5f).coerceAtMost(4.dp),
            shape = shape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = if (tokens.isDark) 0.28f else 0.10f),
            spotColor = Color.Black.copy(alpha = if (tokens.isDark) 0.28f else 0.10f),
        )
        .clip(shape)
        .background(fallbackColor, shape)
        .border(GLASS_EDGE_WIDTH, tokens.cardStroke, shape)
}

/**
 * Hardware-fast-path pill shape for Liquid Glass capsules.
 *
 * Returns [Outline.Rounded] with a 50% corner radius so Android HWUI uses
 * fast rounded-rect clipping instead of an expensive Path mask.
 */
class SquirclePillShape(val exponent: Float = SQUIRCLE_PILL_EXPONENT) :
    CornerBasedShape(CornerSize(50), CornerSize(50), CornerSize(50), CornerSize(50)) {

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize,
    ): CornerBasedShape = SquirclePillShape(exponent)

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection,
    ): Outline {
        val r = size.minDimension / 2f
        if (r <= 0f) return Outline.Rectangle(size.toRect())
        return Outline.Rounded(RoundRect(size.toRect(), CornerRadius(r, r)))
    }

    override fun equals(other: Any?): Boolean = other is SquirclePillShape && other.exponent == exponent

    override fun hashCode(): Int = exponent.hashCode()

    override fun toString(): String = "SquirclePillShape(exponent = $exponent)"
}

/** Superellipse exponent identifier for liquid glass pills. */
const val SQUIRCLE_PILL_EXPONENT = 2.1f
