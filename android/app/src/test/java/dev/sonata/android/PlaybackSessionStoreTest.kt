package dev.sonata.android

import androidx.media3.common.Player
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.PlaybackSessionStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.nio.file.Files

class PlaybackSessionStoreTest {

    private fun track(id: String, durationSecs: ULong? = 200uL) = AndroidTrack(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        album = "Album $id",
        durationSecs = durationSecs,
        thumbnailUrl = "https://img.example/$id.jpg",
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    private fun withTempSessionFile(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("sonata-playback-session-test").toFile()
        try {
            block(PlaybackSessionStore.sessionFile(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun roundTripPreservesShuffledQueuePlaylistAndPosition() {
        val t1 = track("ytm_1", 180uL)
        val t2 = track("ytm_2", 240uL)
        val t3 = track("ytm_3", 210uL)
        val rawJson = PlaybackSessionStore.encodeToJson(
            queue = listOf(t3, t1, t2),
            originalQueue = listOf(t1, t2, t3),
            queueIndex = 1,
            positionMs = 64_500L,
            activeQueuePlaylistId = "PL_TEST_SHUFFLE",
            playedTrackIds = setOf("ytm_3", "ytm_1"),
            streamBadge = "OPUS 160",
            shuffleEnabled = true,
        )

        val restored = PlaybackSessionStore.decodeFromJson(rawJson)
        assertNotNull(restored)
        restored!!
        assertEquals(listOf("ytm_3", "ytm_1", "ytm_2"), restored.queue.map { it.id })
        assertEquals(listOf("ytm_1", "ytm_2", "ytm_3"), restored.originalQueue.map { it.id })
        assertEquals(1, restored.queueIndex)
        assertEquals(64_500L, restored.positionMs)
        assertEquals("PL_TEST_SHUFFLE", restored.activeQueuePlaylistId)
        assertEquals(setOf("ytm_3", "ytm_1"), restored.playedTrackIds)
        assertEquals("OPUS 160", restored.streamBadge)
        assertTrue(restored.shuffleEnabled)
    }

    @Test
    fun unshuffledSessionOmitsOriginalQueueAndDefaultsToQueue() {
        val queue = listOf(track("a"), track("b"), track("c"))
        val rawJson = PlaybackSessionStore.encodeToJson(
            queue = queue,
            originalQueue = queue,
            queueIndex = 0,
            positionMs = 15_000L,
            activeQueuePlaylistId = null,
            playedTrackIds = emptySet(),
            streamBadge = "",
            shuffleEnabled = false,
        )

        val jsonObj = JSONObject(rawJson)
        assertFalse(jsonObj.has("originalQueue"))

        val restored = PlaybackSessionStore.decodeFromJson(rawJson)!!
        assertEquals(queue.map { it.id }, restored.queue.map { it.id })
        assertEquals(queue.map { it.id }, restored.originalQueue.map { it.id })
        assertFalse(restored.shuffleEnabled)
        assertNull(restored.activeQueuePlaylistId)
    }

    @Test
    fun windowsQueuesExceedingCapAroundActiveIndex() {
        val largeQueue = (0 until 720).map { idx -> track("t$idx") }
        val rawJson = PlaybackSessionStore.encodeToJson(
            queue = largeQueue,
            originalQueue = largeQueue,
            queueIndex = 410,
            positionMs = 42_000L,
            activeQueuePlaylistId = null,
            playedTrackIds = setOf("t0", "t409", "t410"),
            streamBadge = "AAC",
            shuffleEnabled = false,
        )

        val restored = PlaybackSessionStore.decodeFromJson(rawJson)!!
        assertEquals(PlaybackSessionStore.MAX_PERSISTED_QUEUE_TRACKS, restored.queue.size)
        assertEquals("t410", restored.queue[restored.queueIndex].id)
        assertEquals(setOf("t409", "t410"), restored.playedTrackIds)
    }

    @Test
    fun sanitizeResumePositionHandlesNegativeNearEndAndUnknownDuration() {
        assertEquals(0L, PlaybackSessionStore.sanitizeResumePositionMs(-500L, 180_000L))
        assertEquals(0L, PlaybackSessionStore.sanitizeResumePositionMs(177_000L, 180_000L))
        assertEquals(0L, PlaybackSessionStore.sanitizeResumePositionMs(185_000L, 180_000L))
        assertEquals(95_000L, PlaybackSessionStore.sanitizeResumePositionMs(95_000L, 180_000L))
        assertEquals(33_000L, PlaybackSessionStore.sanitizeResumePositionMs(33_000L, 0L))
    }

    @Test
    fun personalOnlyFilteringRemapsOrDropsNonPersonalTracks() {
        val mixedQueue = listOf(
            track("ytm_1", 180uL),
            track("local:trackA.flac", 220uL),
            track("smb:nas:trackB.flac", 240uL),
        )
        val rawActiveSurvives = PlaybackSessionStore.encodeToJson(
            queue = mixedQueue,
            originalQueue = mixedQueue,
            queueIndex = 2,
            positionMs = 50_000L,
            activeQueuePlaylistId = null,
            playedTrackIds = setOf("ytm_1", "smb:nas:trackB.flac"),
            streamBadge = "FLAC",
            shuffleEnabled = false,
        )
        val surviving = PlaybackSessionStore.decodeFromJson(rawActiveSurvives, personalOnly = true)!!
        assertEquals(listOf("local:trackA.flac", "smb:nas:trackB.flac"), surviving.queue.map { it.id })
        assertEquals(1, surviving.queueIndex)
        assertEquals(50_000L, surviving.positionMs)

        val rawActiveDropped = PlaybackSessionStore.encodeToJson(
            queue = mixedQueue,
            originalQueue = mixedQueue,
            queueIndex = 0,
            positionMs = 50_000L,
            activeQueuePlaylistId = null,
            playedTrackIds = emptySet(),
            streamBadge = "OPUS",
            shuffleEnabled = false,
        )
        val dropped = PlaybackSessionStore.decodeFromJson(rawActiveDropped, personalOnly = true)!!
        assertEquals(0, dropped.queueIndex)
        assertEquals(0L, dropped.positionMs)

        val remoteOnlyJson = PlaybackSessionStore.encodeToJson(
            queue = listOf(track("ytm_a"), track("ytm_b")),
            originalQueue = listOf(track("ytm_a"), track("ytm_b")),
            queueIndex = 0,
            positionMs = 10_000L,
            activeQueuePlaylistId = null,
            playedTrackIds = emptySet(),
            streamBadge = "",
            shuffleEnabled = false,
        )
        assertNull(PlaybackSessionStore.decodeFromJson(remoteOnlyJson, personalOnly = true))
    }

    @Test
    fun corruptAndUnsupportedSchemaReturnNull() {
        assertNull(PlaybackSessionStore.decodeFromJson(""))
        assertNull(PlaybackSessionStore.decodeFromJson("{not-valid-json"))
        assertNull(PlaybackSessionStore.decodeFromJson("""{"version":999,"queue":[]}"""))
        assertNull(PlaybackSessionStore.decodeFromJson("""{"version":1,"queue":[]}"""))
    }

    @Test
    fun atomicSaveLoadUpdatePositionAndClearWorkOnDisk() {
        withTempSessionFile { file ->
            val q = listOf(track("s1", 200uL), track("s2", 220uL))
            PlaybackSessionStore.save(
                file = file,
                queue = q,
                originalQueue = q,
                queueIndex = 0,
                positionMs = 30_000L,
                activeQueuePlaylistId = "PL_DISK",
                playedTrackIds = setOf("s1"),
                streamBadge = "FLAC",
                shuffleEnabled = false,
            )

            assertEquals(30_000L, PlaybackSessionStore.load(file)!!.positionMs)

            // Updating for a different track ID leaves stored state untouched.
            PlaybackSessionStore.updateSavedPosition(file, "other", 99_000L)
            assertEquals(30_000L, PlaybackSessionStore.load(file)!!.positionMs)

            // Updating for active track updates position safely.
            PlaybackSessionStore.updateSavedPosition(file, "s1", 88_000L)
            assertEquals(88_000L, PlaybackSessionStore.load(file)!!.positionMs)

            PlaybackSessionStore.clear(file)
            assertNull(PlaybackSessionStore.load(file))
        }
    }

    @Test
    fun restoredMultiTrackShuffledQueueAdvancesAndTransitionsToEndlessAutoplay() {
        val rawJson = PlaybackSessionStore.encodeToJson(
            queue = listOf(track("s3"), track("s1"), track("s2")),
            originalQueue = listOf(track("s1"), track("s2"), track("s3")),
            queueIndex = 0,
            positionMs = 45_000L,
            activeQueuePlaylistId = "PL_ADV",
            playedTrackIds = setOf("s3"),
            streamBadge = "OPUS",
            shuffleEnabled = true,
        )
        val restored = PlaybackSessionStore.decodeFromJson(rawJson)!!

        // Under Repeat All, advancing from index 0 progresses through index 1 -> 2 -> wraps to 0
        // rather than repeating track 0 forever.
        val next1 = PlaybackEligibility.resolveNextIndex(
            queueSize = restored.queue.size,
            queueIndex = restored.queueIndex,
            repeatMode = Player.REPEAT_MODE_ALL,
            shuffleEnabled = restored.shuffleEnabled,
            isAutoAdvance = true,
        )
        assertEquals(1, next1)
        val next2 = PlaybackEligibility.resolveNextIndex(
            queueSize = restored.queue.size,
            queueIndex = next1!!,
            repeatMode = Player.REPEAT_MODE_ALL,
            shuffleEnabled = restored.shuffleEnabled,
            isAutoAdvance = true,
        )
        assertEquals(2, next2)
        val wrapped = PlaybackEligibility.resolveNextIndex(
            queueSize = restored.queue.size,
            queueIndex = next2!!,
            repeatMode = Player.REPEAT_MODE_ALL,
            shuffleEnabled = restored.shuffleEnabled,
            isAutoAdvance = true,
        )
        assertEquals(0, wrapped)

        // Under Repeat Off + Endless autoplay enabled, reaching the end transitions into Endless.
        val endNext = PlaybackEligibility.resolveNextIndex(
            queueSize = restored.queue.size,
            queueIndex = restored.queue.lastIndex,
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = restored.shuffleEnabled,
            isAutoAdvance = true,
        )
        assertNull(endNext)
        assertTrue(
            PlaybackEligibility.shouldAutoAdvanceOnEnd(
                hasNext = false,
                repeatMode = Player.REPEAT_MODE_OFF,
                autoplayEnabled = true,
                hasActiveTrack = true,
                sleepAtEndOfTrack = false,
            ),
        )
    }
}
