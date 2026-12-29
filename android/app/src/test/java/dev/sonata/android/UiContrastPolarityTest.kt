package dev.sonata.android

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.MaterialPaletteStyle
import dev.sonata.android.ui.player.clampDarkBackdropRgb
import dev.sonata.android.ui.theme.BasicDarkColorScheme
import dev.sonata.android.ui.theme.BasicDarkTokens
import dev.sonata.android.ui.theme.BasicLightColorScheme
import dev.sonata.android.ui.theme.BasicLightTokens
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.CrimsonDarkColorScheme
import dev.sonata.android.ui.theme.CrimsonDarkTokens
import dev.sonata.android.ui.theme.CrimsonLightColorScheme
import dev.sonata.android.ui.theme.CrimsonLightTokens
import dev.sonata.android.ui.theme.LunariaThemeTokens
import dev.sonata.android.ui.theme.Material3ExpressiveShapes
import dev.sonata.android.ui.theme.Material3FallbackDarkColorScheme
import dev.sonata.android.ui.theme.Material3FallbackLightColorScheme
import dev.sonata.android.ui.theme.Material3PresetPalettes
import dev.sonata.android.ui.theme.generateMaterial3ColorScheme
import dev.sonata.android.ui.theme.material3Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiContrastPolarityTest {

    private fun compositeOver(fg: Color, bg: Color): Color {
        val a = fg.alpha.coerceIn(0f, 1f)
        val inv = 1f - a
        return Color(
            red = fg.red * a + bg.red * inv,
            green = fg.green * a + bg.green * inv,
            blue = fg.blue * a + bg.blue * inv,
            alpha = 1f,
        )
    }

    private fun unpackArgb(argb: Int): Color = Color(
        red = ((argb ushr 16) and 0xFF) / 255f,
        green = ((argb ushr 8) and 0xFF) / 255f,
        blue = (argb and 0xFF) / 255f,
        alpha = ((argb ushr 24) and 0xFF) / 255f,
    )

    @Test
    fun glassMenuSurfaceTint_maintainsWcagContrastAcrossAllThemesAndPolarities() {
        val backgrounds = listOf(
            "pureWhite" to Color.White,
            "pureBlack" to Color.Black,
        )
        val typicalDarkSchemeLowest = Color(0xFF0E0C11)
        val typicalLightSchemeHigh = Color(0xFFECE6F0)

        for (theme in DesignTheme.entries) {
            for (isThemeDark in listOf(true, false)) {
                for (darkSurface in listOf(true, false)) {
                    // Simulate MaterialTheme returning dark containers in dark mode and light in light mode.
                    val schemeDarkSurface = if (isThemeDark) typicalDarkSchemeLowest else Color.White
                    val schemeLightSurface = if (isThemeDark) Color(0xFF2A232D) else typicalLightSchemeHigh
                    val tint = resolveGlassMenuSurfaceTint(
                        darkSurface = darkSurface,
                        isThemeDark = isThemeDark,
                        designTheme = theme,
                        schemeDarkSurface = schemeDarkSurface,
                        schemeLightSurface = schemeLightSurface,
                    )
                    val expectedInk = if (darkSurface) Color(0xFFF0F4FC) else Color(0xFF0D1320)
                    val expectedAlpha = if (darkSurface) 0.86f else 0.90f
                    assertEquals(
                        "alpha mismatch theme=$theme isThemeDark=$isThemeDark darkSurface=$darkSurface",
                        expectedAlpha,
                        tint.alpha,
                        0.004f, // Compose packs sRGB Color alpha in 8 bits
                    )
                    for ((bgName, bg) in backgrounds) {
                        val composited = compositeOver(tint, bg)
                        val ratio = wcagContrast(expectedInk, composited)
                        assertTrue(
                            "Expected >= 4.5:1 contrast for theme=$theme isThemeDark=$isThemeDark " +
                                "darkSurface=$darkSurface over $bgName, got $ratio (composited=$composited)",
                            ratio >= 4.5,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun glassMenuSurfaceTint_rejectsOutOfBoundsSchemeSurfaces() {
        val darkFallback = resolveGlassMenuSurfaceTint(
            darkSurface = true,
            isThemeDark = true,
            designTheme = DesignTheme.MATERIAL_3,
            schemeDarkSurface = Color(0xFF666666),
            schemeLightSurface = Color(0xFFECE6F0),
        )
        assertTrue(
            "Expected dark fallback when schemeDarkSurface luminance >= 0.12",
            relativeLuminance(darkFallback) < 0.02,
        )

        val lightFallback = resolveGlassMenuSurfaceTint(
            darkSurface = false,
            isThemeDark = false,
            designTheme = DesignTheme.MATERIAL_3,
            schemeDarkSurface = Color(0xFF0E0C11),
            schemeLightSurface = Color(0xFF999999),
        )
        assertTrue(
            "Expected bright frosted fallback when schemeLightSurface luminance <= 0.78",
            relativeLuminance(lightFallback) > 0.82,
        )
    }

    @Test
    fun ensureContrastInk_guaranteesAaContrastOnLightAndDarkGlass() {
        val lightGlassBg = Color(0xFFF6F2F8)
        val darkGlassBg = Color(0xFF141118)
        val accents = listOf(
            "pastelPink" to Color(0xFFF4B8E4),
            "brightYellow" to Color(0xFFFFF59D),
            "darkPlum" to Color(0xFF3B1E4A),
            "pureBlack" to Color(0xFF000000),
        )

        for ((name, accent) in accents) {
            val onLight = ensureContrastInk(accent, onDarkSurface = false)
            val lightRatio = wcagContrast(onLight, lightGlassBg)
            assertTrue(
                "Expected >= 4.5:1 for $name on light glass, got $lightRatio (ink=$onLight)",
                lightRatio >= 4.5,
            )

            val onDark = ensureContrastInk(accent, onDarkSurface = true)
            val darkRatio = wcagContrast(onDark, darkGlassBg)
            assertTrue(
                "Expected >= 4.5:1 for $name on dark glass, got $darkRatio (ink=$onDark)",
                darkRatio >= 4.5,
            )
        }
    }

    @Test
    fun clampDarkBackdropRgb_capsBrightAndPastelCovers() {
        val brightInputs = listOf(
            "pureWhite" to Triple(255f, 255f, 255f),
            "brightYellow" to Triple(255f, 255f, 0f),
            "pastelPink" to Triple(245f, 232f, 241f),
        )
        for ((name, rgb) in brightInputs) {
            val packed = clampDarkBackdropRgb(rgb.first, rgb.second, rgb.third)
            assertEquals("Alpha must be opaque for $name", 0xFF, packed ushr 24)
            val lum = relativeLuminance(unpackArgb(packed))
            assertTrue(
                "Expected relative luminance <= 0.17 for $name, got $lum",
                lum <= 0.17,
            )
        }

        val darkPacked = clampDarkBackdropRgb(20f, 30f, 50f)
        val r = (darkPacked ushr 16) and 0xFF
        val g = (darkPacked ushr 8) and 0xFF
        val b = darkPacked and 0xFF
        assertTrue("Expected hue ordering b > g > r to be preserved, got ($r, $g, $b)", b > g && g > r)
        assertTrue("Expected dark input to stay dark, got lum=${relativeLuminance(unpackArgb(darkPacked))}", relativeLuminance(unpackArgb(darkPacked)) < 0.05)
    }

    @Test
    fun basicDarkAndLightTokens_meetWcagAaContrastForTextPrimaryAndSemanticStatus() {
        assertEquals(BasicPalette.SuccessDark, BasicDarkTokens.success)
        assertEquals(BasicPalette.WarningDark, BasicDarkTokens.warning)
        assertEquals(BasicPalette.SuccessLight, BasicLightTokens.success)
        assertEquals(BasicPalette.WarningLight, BasicLightTokens.warning)

        val cases = listOf(
            Triple("BasicDark", BasicDarkTokens, BasicDarkColorScheme),
            Triple("BasicLight", BasicLightTokens, BasicLightColorScheme),
        )

        for ((label, tokens, scheme) in cases) {
            val surfaces = listOf(
                "eclipseBase" to tokens.eclipseBase,
                "eclipseSurface" to tokens.eclipseSurface,
                "eclipseCard" to tokens.eclipseCard,
            )

            // Primary / onPrimary pair must meet WCAG AA normal text (>= 4.5:1)
            val primaryOnPrimary = wcagContrast(scheme.primary, scheme.onPrimary)
            assertTrue(
                "Expected $label primary/onPrimary >= 4.5:1, got $primaryOnPrimary",
                primaryOnPrimary >= 4.5,
            )

            for ((surfaceName, surface) in surfaces) {
                val primaryText = wcagContrast(tokens.onSurfacePrimary, surface)
                assertTrue(
                    "Expected $label onSurfacePrimary on $surfaceName >= 4.5:1, got $primaryText",
                    primaryText >= 4.5,
                )

                val secondaryText = wcagContrast(tokens.onSurfaceSecondary, surface)
                assertTrue(
                    "Expected $label onSurfaceSecondary on $surfaceName >= 4.5:1, got $secondaryText",
                    secondaryText >= 4.5,
                )

                val primaryAccent = wcagContrast(scheme.primary, surface)
                assertTrue(
                    "Expected $label primary on $surfaceName >= 4.5:1, got $primaryAccent",
                    primaryAccent >= 4.5,
                )

                val successRatio = wcagContrast(tokens.success, surface)
                assertTrue(
                    "Expected $label success on $surfaceName >= 3.0:1, got $successRatio",
                    successRatio >= 3.0,
                )

                val warningRatio = wcagContrast(tokens.warning, surface)
                assertTrue(
                    "Expected $label warning on $surfaceName >= 3.0:1, got $warningRatio",
                    warningRatio >= 3.0,
                )
            }

            assertSchemeAndSemanticContrast(label, scheme, tokens)
        }
    }

    private fun assertSchemeAndSemanticContrast(
        label: String,
        scheme: ColorScheme,
        tokens: LunariaThemeTokens,
        checkInverseAndErrorContainer: Boolean = false,
    ) {
        val textPairs = buildList {
            add("onSurface/surface" to (scheme.onSurface to scheme.surface))
            add("onSurface/background" to (scheme.onSurface to scheme.background))
            add("onSurface/surfaceContainer" to (scheme.onSurface to scheme.surfaceContainer))
            add("onSurface/surfaceContainerHigh" to (scheme.onSurface to scheme.surfaceContainerHigh))
            add("onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface))
            add("onSurfaceVariant/background" to (scheme.onSurfaceVariant to scheme.background))
            add("onSurfaceVariant/surfaceContainer" to (scheme.onSurfaceVariant to scheme.surfaceContainer))
            add("onSurfaceVariant/surfaceContainerHigh" to (scheme.onSurfaceVariant to scheme.surfaceContainerHigh))
            add("primary/onPrimary" to (scheme.primary to scheme.onPrimary))
            add("primaryContainer/onPrimaryContainer" to (scheme.primaryContainer to scheme.onPrimaryContainer))
            add("secondaryContainer/onSecondaryContainer" to (scheme.secondaryContainer to scheme.onSecondaryContainer))
            add("error/onError" to (scheme.error to scheme.onError))
            if (checkInverseAndErrorContainer) {
                add("errorContainer/onErrorContainer" to (scheme.errorContainer to scheme.onErrorContainer))
                add("inverseSurface/inverseOnSurface" to (scheme.inverseSurface to scheme.inverseOnSurface))
            }
        }
        for ((pairName, colors) in textPairs) {
            val ratio = wcagContrast(colors.first, colors.second)
            assertTrue(
                "Expected $label $pairName >= 4.5:1, got $ratio",
                ratio >= 4.5,
            )
        }

        val surfaces = listOf(
            "eclipseBase" to tokens.eclipseBase,
            "eclipseSurface" to tokens.eclipseSurface,
            "eclipseCard" to tokens.eclipseCard,
        )
        for ((surfaceName, surface) in surfaces) {
            val primaryText = wcagContrast(tokens.onSurfacePrimary, surface)
            assertTrue(
                "Expected $label tokens.onSurfacePrimary on $surfaceName >= 4.5:1, got $primaryText",
                primaryText >= 4.5,
            )
            val secondaryText = wcagContrast(tokens.onSurfaceSecondary, surface)
            assertTrue(
                "Expected $label tokens.onSurfaceSecondary on $surfaceName >= 4.5:1, got $secondaryText",
                secondaryText >= 4.5,
            )
            val successRatio = wcagContrast(tokens.success, surface)
            assertTrue(
                "Expected $label tokens.success on $surfaceName >= 3.0:1, got $successRatio",
                successRatio >= 3.0,
            )
            val warningRatio = wcagContrast(tokens.warning, surface)
            assertTrue(
                "Expected $label tokens.warning on $surfaceName >= 3.0:1, got $warningRatio",
                warningRatio >= 3.0,
            )
            val destructiveRatio = wcagContrast(tokens.destructive, surface)
            assertTrue(
                "Expected $label tokens.destructive on $surfaceName >= 3.0:1, got $destructiveRatio",
                destructiveRatio >= 3.0,
            )
        }
    }

    @Test
    fun material3FallbackDarkAndLight_meetWcagAaContrast() {
        assertTrue(
            "Material3ExpressiveShapes should be distinct from zero-radius default",
            Material3ExpressiveShapes.large != Material3ExpressiveShapes.extraSmall,
        )
        val cases = listOf(
            Triple("Material3FallbackDark", Material3FallbackDarkColorScheme, true),
            Triple("Material3FallbackLight", Material3FallbackLightColorScheme, false),
        )
        for ((label, scheme, darkTheme) in cases) {
            val tokens = material3Tokens(scheme, darkTheme = darkTheme)
            assertSchemeAndSemanticContrast(
                label = label,
                scheme = scheme,
                tokens = tokens,
                checkInverseAndErrorContainer = true,
            )
        }
    }

    @Test
    fun material3GeneratedColorSchemes_meetWcagAaContrastAcrossAllStylesAndPolarities() {
        val sampleSeeds = listOf(
            "violet" to 0xFF6750A4L,
            "red" to 0xFFD93025L,
            "yellow" to 0xFFE6B800L,
            "green" to 0xFF1B8A4CL,
            "cyan" to 0xFF00A8C6L,
            "blue" to 0xFF2962FFL,
            "magenta" to 0xFFD81B60L,
            "grey" to 0xFF60646CL,
        ) + Material3PresetPalettes.map { it.id to it.seedArgb }

        for (style in MaterialPaletteStyle.entries) {
            for (darkTheme in listOf(true, false)) {
                val polarity = if (darkTheme) "Dark" else "Light"
                for ((seedName, seedArgb) in sampleSeeds) {
                    val scheme = generateMaterial3ColorScheme(
                        seedArgb = seedArgb,
                        darkTheme = darkTheme,
                        style = style,
                    )
                    val tokens = material3Tokens(scheme, darkTheme = darkTheme)
                    assertSchemeAndSemanticContrast(
                        label = "Material3Generated($style/$polarity/$seedName)",
                        scheme = scheme,
                        tokens = tokens,
                        checkInverseAndErrorContainer = true,
                    )
                }
            }
        }
    }

    @Test
    fun crimsonReliquaryDarkAndLight_meetWcagAaContrast() {
        val cases = listOf(
            Triple("CrimsonDark", CrimsonDarkColorScheme, CrimsonDarkTokens),
            Triple("CrimsonLight", CrimsonLightColorScheme, CrimsonLightTokens),
        )
        for ((label, scheme, tokens) in cases) {
            assertSchemeAndSemanticContrast(
                label = label,
                scheme = scheme,
                tokens = tokens,
                checkInverseAndErrorContainer = true,
            )
        }
    }
}
