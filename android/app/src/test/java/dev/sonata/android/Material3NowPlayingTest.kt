package dev.sonata.android

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.sonata.android.ui.themes.material3.deriveExpressivePlayerColors
import dev.sonata.android.ui.themes.material3.formatShortPlayerQualityTag
import dev.sonata.android.ui.themes.material3.wcagContrastRatio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Material3NowPlayingTest {
    @Test
    fun `formatShortPlayerQualityTag produces crisp short tags`() {
        assertEquals("HI-RES", formatShortPlayerQualityTag("FLAC · 24-bit/192kHz · Deezer"))
        assertEquals("HI-RES", formatShortPlayerQualityTag("FLAC · 96 kHz", "Hi-Res"))
        assertEquals("HIFI", formatShortPlayerQualityTag("FLAC · 16-bit/44.1kHz"))
        assertEquals("HIFI", formatShortPlayerQualityTag("ALAC · Lossless"))
        assertEquals("HIFI", formatShortPlayerQualityTag("Hi-Fi · Tidal"))
        assertEquals("EXTREME", formatShortPlayerQualityTag("OPUS 256kbps · Extreme"))
        assertEquals("HQ", formatShortPlayerQualityTag("AAC · 320 kbps · JioSaavn"))
        assertEquals("OPUS", formatShortPlayerQualityTag("OPUS · 137 kbps"))
        assertEquals("AAC", formatShortPlayerQualityTag("AAC · 128 kbps"))
        assertNull(formatShortPlayerQualityTag(""))
        assertNull(formatShortPlayerQualityTag("   ", null))
    }

    @Test
    fun `deriveExpressivePlayerColors adapts ink and meets WCAG contrast across artwork moods`() {
        // 1. Light pastel artwork (peach/pink) -> light pastel bg + dark ink
        val pastel = deriveExpressivePlayerColors(
            dominantArgb = 0xFFFFB5C2.toInt(),
            vibrantArgb = 0xFFFF7AA2.toInt(),
            avgLightness = 0.72f,
        )
        assertTrue("Pastel artwork must select dark ink", pastel.useDarkInk)
        assertTrue(
            "Pastel contrast must be >= 7.0",
            wcagContrastRatio(pastel.onBackground.toArgb(), pastel.background.toArgb()) >= 7.0,
        )

        // 2. Vivid neon purple artwork -> vibrant chromatic bg + white ink
        val vivid = deriveExpressivePlayerColors(
            dominantArgb = 0xFF8A42E8.toInt(),
            vibrantArgb = 0xFFAA4BFF.toInt(),
            avgLightness = 0.48f,
        )
        assertFalse("Vivid purple artwork must select light ink", vivid.useDarkInk)
        assertEquals(Color.White, vivid.onBackground)
        assertTrue(
            "Vivid contrast must be >= 4.5",
            wcagContrastRatio(vivid.onBackground.toArgb(), vivid.background.toArgb()) >= 4.5,
        )

        // 3. Deep dark moody artwork -> deep plum/charcoal bg + white ink
        val dark = deriveExpressivePlayerColors(
            dominantArgb = 0xFF281022.toInt(),
            vibrantArgb = 0xFF6B1E4A.toInt(),
            avgLightness = 0.18f,
        )
        assertFalse("Dark artwork must select light ink", dark.useDarkInk)
        assertEquals(Color.White, dark.onBackground)
        assertTrue(
            "Dark contrast must be >= 7.0",
            wcagContrastRatio(dark.onBackground.toArgb(), dark.background.toArgb()) >= 7.0,
        )
    }
}
