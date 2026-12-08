package dev.sonata.android

import dev.sonata.android.playback.CrossfadeBypassReason
import dev.sonata.android.playback.CrossfadeDecision
import dev.sonata.android.playback.CrossfadePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossfadeDualDeckTest {

    private fun evaluate(
        configuredEnabled: Boolean = true,
        configuredSeconds: Int = 6,
        videoModeActive: Boolean = false,
        exclusiveModeActive: Boolean = false,
        repeatModeOne: Boolean = false,
        shuffleEnabled: Boolean = false,
        currentIndex: Int = 0,
        nextIndex: Int = 1,
        currentTrackId: String? = "test-track-1",
        currentAlbum: String? = "Test Album One",
        currentAlbumId: String? = "album-id-1",
        nextTrackId: String? = "test-track-2",
        nextAlbum: String? = "Test Album Two",
        nextAlbumId: String? = "album-id-2",
        durationMs: Long = 180_000L,
    ): CrossfadeDecision = CrossfadePolicy.evaluateCrossfadePolicy(
        configuredEnabled = configuredEnabled,
        configuredSeconds = configuredSeconds,
        videoModeActive = videoModeActive,
        exclusiveModeActive = exclusiveModeActive,
        repeatModeOne = repeatModeOne,
        shuffleEnabled = shuffleEnabled,
        currentIndex = currentIndex,
        nextIndex = nextIndex,
        currentTrackId = currentTrackId,
        currentAlbum = currentAlbum,
        currentAlbumId = currentAlbumId,
        nextTrackId = nextTrackId,
        nextAlbum = nextAlbum,
        nextAlbumId = nextAlbumId,
        durationMs = durationMs,
    )

    @Test
    fun `disabled crossfade returns DISABLED bypass`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.DISABLED),
            evaluate(configuredEnabled = false, configuredSeconds = 6),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.DISABLED),
            evaluate(configuredEnabled = true, configuredSeconds = 0),
        )
    }

    @Test
    fun `video mode returns VIDEO_MODE bypass`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.VIDEO_MODE),
            evaluate(videoModeActive = true),
        )
    }

    @Test
    fun `exclusive mode returns EXCLUSIVE_MODE bypass`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.EXCLUSIVE_MODE),
            evaluate(exclusiveModeActive = true),
        )
    }

    @Test
    fun `repeat one returns REPEAT_ONE bypass`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.REPEAT_ONE),
            evaluate(repeatModeOne = true),
        )
    }

    @Test
    fun `missing next track or negative nextIndex returns NO_NEXT_TRACK bypass`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.NO_NEXT_TRACK),
            evaluate(nextTrackId = null),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.NO_NEXT_TRACK),
            evaluate(nextTrackId = "   "),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.NO_NEXT_TRACK),
            evaluate(nextIndex = -1),
        )
    }

    @Test
    fun `consecutive same album via albumId returns CONSECUTIVE_SAME_ALBUM bypass`() {
        val decision = evaluate(
            currentAlbum = "Edition A",
            currentAlbumId = " album-42 ",
            nextAlbum = "Edition B",
            nextAlbumId = "album-42",
            currentIndex = 2,
            nextIndex = 3,
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.CONSECUTIVE_SAME_ALBUM),
            decision,
        )
    }

    @Test
    fun `consecutive same album via case-insensitive album name returns CONSECUTIVE_SAME_ALBUM bypass`() {
        val decision = evaluate(
            currentAlbum = "  Midnight Signals ",
            currentAlbumId = null,
            nextAlbum = "midnight signals",
            nextAlbumId = "",
            currentIndex = 0,
            nextIndex = 1,
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.CONSECUTIVE_SAME_ALBUM),
            decision,
        )
    }

    @Test
    fun `shuffled same album is NOT bypassed`() {
        val decision = evaluate(
            configuredSeconds = 5,
            shuffleEnabled = true,
            currentAlbum = "Shared Album",
            currentAlbumId = "album-99",
            nextAlbum = "Shared Album",
            nextAlbumId = "album-99",
            currentIndex = 0,
            nextIndex = 1,
        )
        assertEquals(CrossfadeDecision.Apply(durationMs = 5_000L), decision)
    }

    @Test
    fun `non-consecutive same album or identical track id is NOT treated as consecutive same album`() {
        assertFalse(
            CrossfadePolicy.isConsecutiveSameAlbum(
                currentTrackId = "test-track-1",
                currentAlbum = "Album",
                currentAlbumId = "alb-1",
                nextTrackId = "test-track-2",
                nextAlbum = "Album",
                nextAlbumId = "alb-1",
                currentIndex = 0,
                nextIndex = 2,
                shuffleEnabled = false,
            ),
        )
        assertFalse(
            CrossfadePolicy.isConsecutiveSameAlbum(
                currentTrackId = "test-track-1",
                currentAlbum = "Album",
                currentAlbumId = "alb-1",
                nextTrackId = "test-track-1",
                nextAlbum = "Album",
                nextAlbumId = "alb-1",
                currentIndex = 0,
                nextIndex = 1,
                shuffleEnabled = false,
            ),
        )
        assertTrue(
            CrossfadePolicy.isConsecutiveSameAlbum(
                currentTrackId = "test-track-1",
                currentAlbum = "Album",
                currentAlbumId = "alb-1",
                nextTrackId = "test-track-2",
                nextAlbum = "Album",
                nextAlbumId = "alb-1",
                currentIndex = 0,
                nextIndex = 1,
                shuffleEnabled = false,
            ),
        )
    }

    @Test
    fun `track shorter than 4000ms returns TRACK_TOO_SHORT bypass`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.TRACK_TOO_SHORT),
            evaluate(durationMs = 3_999L),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.TRACK_TOO_SHORT),
            evaluate(durationMs = 0L),
        )
    }

    @Test
    fun `strict bypass priority order is respected`() {
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.DISABLED),
            evaluate(
                configuredEnabled = false,
                videoModeActive = true,
                exclusiveModeActive = true,
                repeatModeOne = true,
                nextTrackId = null,
                durationMs = 1_000L,
            ),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.VIDEO_MODE),
            evaluate(
                videoModeActive = true,
                exclusiveModeActive = true,
                repeatModeOne = true,
                nextTrackId = null,
                durationMs = 1_000L,
            ),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.EXCLUSIVE_MODE),
            evaluate(
                exclusiveModeActive = true,
                repeatModeOne = true,
                nextTrackId = null,
                durationMs = 1_000L,
            ),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.REPEAT_ONE),
            evaluate(
                repeatModeOne = true,
                nextTrackId = null,
                durationMs = 1_000L,
            ),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.NO_NEXT_TRACK),
            evaluate(
                nextTrackId = null,
                durationMs = 1_000L,
            ),
        )
        assertEquals(
            CrossfadeDecision.Bypass(CrossfadeBypassReason.CONSECUTIVE_SAME_ALBUM),
            evaluate(
                currentAlbumId = "same-album",
                nextAlbumId = "same-album",
                durationMs = 1_000L,
            ),
        )
    }

    @Test
    fun `short-track overlap clamping caps overlap at 40 percent and enforces 500ms floor`() {
        assertEquals(
            CrossfadeDecision.Apply(durationMs = 4_000L),
            evaluate(configuredSeconds = 8, durationMs = 10_000L),
        )
        assertEquals(
            CrossfadeDecision.Apply(durationMs = 1_600L),
            evaluate(configuredSeconds = 12, durationMs = 4_000L),
        )
        assertEquals(
            CrossfadeDecision.Apply(durationMs = 12_000L),
            evaluate(configuredSeconds = 99, durationMs = 180_000L),
        )
    }

    @Test
    fun `computeEqualPowerPair preserves unit energy identity across entire ramp`() {
        val durationMs = 6_000L
        val (startOut, startIn) = CrossfadePolicy.computeEqualPowerPair(0L, durationMs)
        assertEquals(1.0f, startOut, 0.0001f)
        assertEquals(0.0f, startIn, 0.0001f)

        val (midOut, midIn) = CrossfadePolicy.computeEqualPowerPair(3_000L, durationMs)
        assertEquals(0.7071f, midOut, 0.001f)
        assertEquals(0.7071f, midIn, 0.001f)

        val (endOut, endIn) = CrossfadePolicy.computeEqualPowerPair(6_000L, durationMs)
        assertEquals(0.0f, endOut, 0.0001f)
        assertEquals(1.0f, endIn, 0.0001f)

        for (step in 0..24) {
            val elapsed = (durationMs * step) / 24L
            val (outGain, inGain) = CrossfadePolicy.computeEqualPowerPair(elapsed, durationMs)
            assertTrue(outGain in 0f..1f)
            assertTrue(inGain in 0f..1f)
            val energy = outGain * outGain + inGain * inGain
            assertEquals(1.0f, energy, 0.001f)
        }

        val (zeroDurOut, zeroDurIn) = CrossfadePolicy.computeEqualPowerPair(0L, 0L)
        assertEquals(0.0f, zeroDurOut, 0.0001f)
        assertEquals(1.0f, zeroDurIn, 0.0001f)
    }

    @Test
    fun `computePeakSafeOverlapPair keeps dual-deck sum at or below unity to prevent AudioFlinger clipping`() {
        val durationMs = 8_000L
        val (startOut, startIn) = dev.sonata.android.playback.computePeakSafeOverlapPair(0L, durationMs)
        assertEquals(1.0f, startOut, 0.0001f)
        assertEquals(0.0f, startIn, 0.0001f)

        val (midOut, midIn) = dev.sonata.android.playback.computePeakSafeOverlapPair(4_000L, durationMs)
        assertEquals(0.5f, midOut, 0.001f)
        assertEquals(0.5f, midIn, 0.001f)

        for (step in 0..40) {
            val elapsed = (durationMs * step) / 40L
            val (outGain, inGain) = dev.sonata.android.playback.computePeakSafeOverlapPair(elapsed, durationMs)
            assertTrue(outGain in 0f..1f)
            assertTrue(inGain in 0f..1f)
            assertTrue("Sum must never exceed 1.0f: ${outGain + inGain}", outGain + inGain <= 1.0001f)
        }
    }
}
