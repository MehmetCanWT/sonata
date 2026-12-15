package dev.sonata.android

import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.ui.i18n.EnglishWidgetStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.widget.WidgetAppearanceMode
import dev.sonata.android.widget.WidgetFace
import dev.sonata.android.widget.WidgetLyricCue
import dev.sonata.android.widget.WidgetLyrics
import dev.sonata.android.widget.WidgetPlaybackSnapshot
import dev.sonata.android.widget.WidgetRect
import dev.sonata.android.widget.WidgetSizeClass
import dev.sonata.android.widget.WidgetStyle
import dev.sonata.android.widget.parseWidgetAppearanceMode
import dev.sonata.android.widget.parseWidgetTheme
import dev.sonata.android.widget.resolveWidgetIsDark
import dev.sonata.android.widget.resolveWidgetSizeClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SonataWidgetTest {

    @Test
    fun widgetSizeClassSelectsCompactForSingleRowHeights() {
        assertEquals(WidgetSizeClass.COMPACT, resolveWidgetSizeClass(minWidthDp = 250, minHeightDp = 56))
        assertEquals(WidgetSizeClass.COMPACT, resolveWidgetSizeClass(minWidthDp = 320, minHeightDp = 109))
        assertEquals(WidgetSizeClass.STANDARD, resolveWidgetSizeClass(minWidthDp = 250, minHeightDp = 110))
        assertEquals(WidgetSizeClass.STANDARD, resolveWidgetSizeClass(minWidthDp = 250, minHeightDp = 160))
        assertEquals(WidgetSizeClass.STANDARD, resolveWidgetSizeClass(minWidthDp = 0, minHeightDp = 0))
    }

    @Test
    fun widgetThemeAndAppearanceParsingAndDarkResolution() {
        assertEquals(WidgetTheme.ONE_UI, parseWidgetTheme("ONE_UI", WidgetTheme.LIQUID_GLASS))
        assertEquals(WidgetTheme.LIQUID_GLASS, parseWidgetTheme(" liquid_glass ", WidgetTheme.ONE_UI))
        assertEquals(WidgetTheme.ONE_UI, parseWidgetTheme("invalid", WidgetTheme.ONE_UI))
        assertEquals(WidgetTheme.LIQUID_GLASS, parseWidgetTheme(null, WidgetTheme.LIQUID_GLASS))

        assertEquals(
            WidgetAppearanceMode.LIGHT,
            parseWidgetAppearanceMode("light", WidgetAppearanceMode.SYSTEM),
        )
        assertEquals(
            WidgetAppearanceMode.DARK,
            parseWidgetAppearanceMode("DARK", WidgetAppearanceMode.SYSTEM),
        )
        assertEquals(
            WidgetAppearanceMode.SYSTEM,
            parseWidgetAppearanceMode("bad", WidgetAppearanceMode.SYSTEM),
        )

        assertTrue(resolveWidgetIsDark(WidgetAppearanceMode.SYSTEM, systemDark = true))
        assertFalse(resolveWidgetIsDark(WidgetAppearanceMode.SYSTEM, systemDark = false))
        assertFalse(resolveWidgetIsDark(WidgetAppearanceMode.LIGHT, systemDark = true))
        assertTrue(resolveWidgetIsDark(WidgetAppearanceMode.DARK, systemDark = false))
    }

    @Test
    fun widgetPlaybackSnapshotEmptyAndEqualitySemantics() {
        val empty = WidgetPlaybackSnapshot()
        assertTrue(empty.isEmpty)

        val populated = WidgetPlaybackSnapshot(
            trackId = "test-track-1",
            title = "Test Track",
            artist = "Test Artist",
            album = "Test Album",
            artworkUrl = "https://example.invalid/cover.jpg",
            isPlaying = true,
            hasNext = true,
            hasPrevious = false,
        )
        assertFalse(populated.isEmpty)
        assertEquals(populated, populated.copy())
    }

    @Test
    fun widgetProgressFollowsPlaybackSpeedAndStopsAtTrackDuration() {
        val playing = WidgetPlaybackSnapshot(
            positionMs = 20_000L, durationMs = 30_000L, sampledAtElapsedMs = 1_000L, speed = 1.5f,
            isPlaying = true,
        )
        assertEquals(23_000L, playing.atTime(3_000L).positionMs)
        assertEquals(30_000L, playing.atTime(10_000L).positionMs)
        assertEquals(20_000L, playing.copy(isPlaying = false).atTime(3_000L).positionMs)
        assertEquals(20_000L, playing.atTime(0L).positionMs)
    }

    @Test
    fun widgetClockHoldsDuringCorrectionsAndResetsForRealSeeks() {
        val previous = WidgetPlaybackSnapshot(
            trackId = "track", positionMs = 2_200L, sampledAtElapsedMs = 1_000L, isPlaying = true,
        )
        val corrected = previous.copy(positionMs = 2_600L, sampledAtElapsedMs = 1_700L)
        val held = corrected.reconcileClock(previous, reset = false)
        assertEquals(2_900L, held.atTime(1_700L).positionMs)
        assertEquals(2_900L, held.atTime(1_999L).positionMs)
        assertEquals(3_000L, held.atTime(2_100L).positionMs)
        assertEquals(2_600L, corrected.reconcileClock(previous, reset = true).positionMs)
        assertEquals(2_600L, corrected.copy(trackId = "new").reconcileClock(previous, reset = false).positionMs)

        val paused = corrected.copy(isPlaying = false).reconcileClock(previous, reset = false)
        assertEquals(2_900L, paused.atTime(4_000L).positionMs)

        val bigBackwardSeek = previous.copy(positionMs = 500L, sampledAtElapsedMs = 1_700L)
        assertEquals(500L, bigBackwardSeek.reconcileClock(previous, reset = false).positionMs)
    }

    @Test
    fun widgetLayoutsFillHostWithoutOverlappingTargets() {
        val hostSizes = listOf(
            406.19f to 217.6f,
            320f to 217.6f,
            406.19f to 100f,
            235.52f to 336.64f,
            235.52f to 217.6f,
            188f to 530f,
            406.19f to 336.64f,
        )
        for (style in WidgetStyle.entries) {
            val face = WidgetFace.forStyle(style)
            val sizes = listOf(face.width.toFloat() to face.height.toFloat()) + hostSizes
            for ((hostW, hostH) in sizes) {
                val layout = face.layout(hostW, hostH)
                assertTrue(
                    "Width mismatch for $style at ${hostW}x${hostH}",
                    abs(layout.width * layout.scale - hostW) < 0.01f,
                )
                assertTrue(
                    "Height mismatch for $style at ${hostW}x${hostH}",
                    abs(layout.height * layout.scale - hostH) < 0.01f,
                )
                val fullBounds = WidgetRect(0f, 0f, layout.width, layout.height)
                val hitRects = layout.centers.map { (control, center) ->
                    val hit = layout.hitBounds(control)
                    assertTrue(
                        "$control center $center outside hit $hit for $style at ${hostW}x${hostH}",
                        hit.contains(center.first, center.second),
                    )
                    assertTrue(
                        "$control hit $hit outside host $fullBounds for $style at ${hostW}x${hostH}",
                        hit.left >= fullBounds.left - 0.001f &&
                            hit.top >= fullBounds.top - 0.001f &&
                            hit.right <= fullBounds.right + 0.001f &&
                            hit.bottom <= fullBounds.bottom + 0.001f,
                    )
                    assertFalse(
                        "$control hit $hit intersects cover ${layout.coverBounds} for $style at ${hostW}x${hostH}",
                        hit.intersects(layout.coverBounds),
                    )
                    control to hit
                }
                for (i in hitRects.indices) {
                    for (j in i + 1 until hitRects.size) {
                        assertFalse(
                            "${hitRects[i].first} intersects ${hitRects[j].first} for $style at ${hostW}x${hostH}",
                            hitRects[i].second.intersects(hitRects[j].second),
                        )
                    }
                }
                if (style == WidgetStyle.APPLE_CONTROL) {
                    assertTrue(layout.lyricsBounds.left >= 70f)
                    assertTrue(layout.lyricsBounds.right <= layout.coverBounds.left)
                    assertTrue(layout.lyricsBounds.bottom < layout.height - 29f)
                    assertTrue(layout.lyricsBounds.width > 0f && layout.lyricsBounds.height > 0f)
                }
            }
        }
    }

    @Test
    fun widgetLyricsSelectLinesWithinASecondAndFollowPlaybackSpeed() {
        val lyrics = WidgetLyrics(
            "track",
            listOf(WidgetLyricCue(2_200L, "First"), WidgetLyricCue(2_800L, "Second")),
        )
        assertEquals("", lyrics.frame(2_199L).current)
        assertEquals("First", lyrics.frame(2_199L).next)
        assertEquals("First", lyrics.frame(2_200L).current)
        assertEquals(300L, lyrics.delayUntilNextLine(2_200L, 2f))
        assertEquals("Second", lyrics.frame(2_800L).current)
        assertEquals("First", lyrics.frame(2_800L).previous)
        assertEquals(null, lyrics.delayUntilNextLine(2_800L, 1f))
    }

    @Test
    fun widgetStringsArePopulatedAcrossEnglishTurkishAndRussian() {
        val catalogs = listOf(
            EnglishSonataStrings.widget,
            TurkishSonataStrings.widget,
            RussianSonataStrings.widget,
        )
        assertEquals(EnglishWidgetStrings, EnglishSonataStrings.widget)
        for (cat in catalogs) {
            assertTrue(cat.sectionHomeWidget.isNotBlank())
            assertTrue(cat.widgetStyle.isNotBlank())
            assertTrue(cat.widgetThemeOneUi.isNotBlank())
            assertTrue(cat.widgetThemeOneUiDesc.isNotBlank())
            assertTrue(cat.widgetThemeLiquidGlass.isNotBlank())
            assertTrue(cat.widgetThemeLiquidGlassDesc.isNotBlank())
            assertTrue(cat.widgetColorMode.isNotBlank())
            assertTrue(cat.widgetArtworkTint.isNotBlank())
            assertTrue(cat.widgetArtworkTintDesc.isNotBlank())
            assertTrue(cat.widgetAddToHome.isNotBlank())
            assertTrue(cat.widgetAddToHomeDesc.isNotBlank())
            assertTrue(cat.widgetPinUnsupported.isNotBlank())
            assertTrue(cat.widgetPinRequested.isNotBlank())
            assertTrue(cat.widgetConfigTitle.isNotBlank())
            assertTrue(cat.widgetApply.isNotBlank())
            assertTrue(cat.widgetEmptyTitle.isNotBlank())
            assertTrue(cat.widgetEmptySubtitle.isNotBlank())
            assertTrue(cat.widgetPreviewTitle.isNotBlank())
            assertTrue(cat.widgetPreviewSubtitle.isNotBlank())
            assertTrue(cat.widgetCdPlay.isNotBlank())
            assertTrue(cat.widgetCdPause.isNotBlank())
            assertTrue(cat.widgetCdNext.isNotBlank())
            assertTrue(cat.widgetCdPrevious.isNotBlank())
            assertTrue(cat.widgetCdArtwork.isNotBlank())
        }
    }

    @Test
    fun playbackQueueBridgeTogglePlayPauseLifecycle() {
        val coordinator = AudioPipelineCoordinator()
        assertFalse(coordinator.hasActiveQueueCallbacks())

        var toggled = false
        coordinator.setQueueCallbacks(QueueCallbacks(onTogglePlayPause = { toggled = true }))
        assertTrue(coordinator.hasActiveQueueCallbacks())

        coordinator.queueCallbacks.onTogglePlayPause()
        assertTrue(toggled)

        coordinator.clearQueueCallbacks()
        assertFalse(coordinator.hasActiveQueueCallbacks())
    }
}
