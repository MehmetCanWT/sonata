package dev.sonata.android

import androidx.compose.ui.graphics.Color
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.player.clampDarkBackdropRgb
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
        val darkInk = Color(0xFF101014)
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
                    val expectedInk = if (darkSurface) Color.White else darkInk
                    val expectedAlpha = if (darkSurface) 0.84f else 0.88f
                    assertEquals(
                        "alpha mismatch theme=$theme isThemeDark=$isThemeDark darkSurface=$darkSurface",
                        expectedAlpha,
                        tint.alpha,
                        0.002f, // Compose packs sRGB Color alpha in 8 bits (224/255 = 0.8784314)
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
}
