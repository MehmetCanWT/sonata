package dev.sonata.android

import androidx.media3.common.Player
import dev.sonata.android.playback.MediaPipelineStore
import dev.sonata.android.playback.PlaybackEligibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidTrack

class PlaybackCacheAndOkHttpTest {

    private fun track(id: String) = AndroidTrack(
        id = id,
        title = "Track $id",
        artist = "Artist",
        album = "Album",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun adjacentPrecacheCandidates_ordersNextPrevNext2WithoutDroppingPrev() {
        val queue = (0..5).map { track("t$it") }

        val mid = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = queue,
            currentIndex = 2,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertEquals(listOf("t3", "t1", "t4"), mid.map { it.id })
        assertEquals(listOf("t3", "t1", "t4"), mid.distinctBy { it.id }.take(3).map { it.id })

        val headWrap = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = queue,
            currentIndex = 0,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_ALL,
        )
        assertEquals(listOf("t1", "t5", "t2"), headWrap.map { it.id })

        val tailWrap = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = queue,
            currentIndex = 5,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_ALL,
        )
        assertEquals(listOf("t0", "t4", "t1"), tailWrap.map { it.id })

        val headNoWrap = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = queue,
            currentIndex = 0,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertEquals(listOf("t1", "t2"), headNoWrap.map { it.id })
    }

    @Test
    fun stableStreamCacheKey_isUrlIndependentAndCoversAllPlatforms() {
        val platformIds = listOf(
            "ytm:dQw4w9WgXcQ",
            "deezer:track:123456",
            "tidal:track:789012",
            "qobuz:track:345678",
            "jiosaavn:abcDEF",
            "jellyfin:srv1:item99",
            "subsonic:srv2:song42",
            "webdav:srv3:music/track.flac",
        )

        for (id in platformIds) {
            val lossyKeyA = MediaPipelineStore.stableStreamCacheKey(id, "AAC 256kbps · sig=aaa")
            val lossyKeyB = MediaPipelineStore.stableStreamCacheKey(id, "Opus 160kbps · exp=999")
            assertEquals("$id:lossy", lossyKeyA)
            assertEquals(lossyKeyA, lossyKeyB)

            val losslessKeyA = MediaPipelineStore.stableStreamCacheKey(id, "FLAC 16-bit 44.1kHz")
            val losslessKeyB = MediaPipelineStore.stableStreamCacheKey(id, "Hi-Res 24-bit ALAC")
            assertEquals("$id:lossless", losslessKeyA)
            assertEquals(losslessKeyA, losslessKeyB)

            assertNotEquals(lossyKeyA, losslessKeyA)
        }

        assertEquals("ytm:abc:lossy", MediaPipelineStore.stableStreamCacheKey("  ytm:abc  ", "MP3 320kbps"))
        assertEquals("", MediaPipelineStore.stableStreamCacheKey("   ", "FLAC"))
    }

    @Test
    fun prewarmMaxBytesForBadge_distinguishesLosslessAndLossy() {
        val threeMiB = 3L * 1024L * 1024L
        val twoMiB = 2L * 1024L * 1024L

        assertEquals(threeMiB, MediaPipelineStore.prewarmMaxBytesForBadge("FLAC 16-bit"))
        assertEquals(threeMiB, MediaPipelineStore.prewarmMaxBytesForBadge("ALAC Lossless"))
        assertEquals(threeMiB, MediaPipelineStore.prewarmMaxBytesForBadge("Hi-Res 24-bit 96kHz"))
        assertEquals(threeMiB, MediaPipelineStore.prewarmMaxBytesForBadge("24-bit WAV"))
        assertEquals(threeMiB, MediaPipelineStore.prewarmMaxBytesForBadge("DSD64"))

        assertEquals(twoMiB, MediaPipelineStore.prewarmMaxBytesForBadge("Opus 160kbps"))
        assertEquals(twoMiB, MediaPipelineStore.prewarmMaxBytesForBadge("AAC 256kbps"))
        assertEquals(twoMiB, MediaPipelineStore.prewarmMaxBytesForBadge("MP3 320kbps"))
        assertEquals(twoMiB, MediaPipelineStore.prewarmMaxBytesForBadge(""))

        assertTrue(MediaPipelineStore.PREWARM_SKIP_THRESHOLD_BYTES == 1536L * 1024L)
    }
}
