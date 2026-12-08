package dev.sonata.android

import androidx.media3.common.Player
import dev.sonata.android.data.DownloadBatchTracker
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.applyCustomTrackOrder
import dev.sonata.android.viewmodel.canonicalArtistSubscriptionKey
import dev.sonata.android.viewmodel.filterDislikedFromShelves
import dev.sonata.android.viewmodel.moveTrackInList
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidTrack
import kotlin.random.Random

class QueueShuffleReorderAndDownloadNotifTest {

    private fun testTrack(index: Int): AndroidTrack = AndroidTrack(
        id = "test-track-$index",
        title = "Test Song $index",
        artist = "Test Artist $index",
        album = "Test Album",
        albumId = "test-album-1",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
    )

    @Test
    fun singleShufflePlaysLinearNextAndExactPrevious() {
        val original = (1..6).map(::testTrack)
        val shuffled = PlaybackQueueShuffler.shuffleForPlay(
            tracks = original,
            startIndex = null,
            random = Random(42),
        )

        assertTrue(shuffled.shuffleEnabled)
        assertEquals(original, shuffled.originalQueue)
        assertEquals(original.size, shuffled.queue.size)
        assertEquals(original.map { it.id }.toSet(), shuffled.queue.map { it.id }.toSet())
        assertEquals(0, shuffled.queueIndex)
        assertNotEquals(original.map { it.id }, shuffled.queue.map { it.id })

        // Stepping forward and then backward MUST return to the exact previous track.
        val idx0 = shuffled.queueIndex
        val idx1 = PlaybackEligibility.resolveNextIndex(shuffled.queue.size, idx0, Player.REPEAT_MODE_OFF, true)
        assertEquals(1, idx1)
        val idx2 = PlaybackEligibility.resolveNextIndex(shuffled.queue.size, idx1!!, Player.REPEAT_MODE_OFF, true)
        assertEquals(2, idx2)

        val backTo1 = PlaybackEligibility.resolvePreviousIndex(
            queueSize = shuffled.queue.size,
            queueIndex = idx2!!,
            repeatMode = Player.REPEAT_MODE_OFF,
            currentPositionMs = 500L,
        )
        assertEquals(1, backTo1)
        assertEquals(shuffled.queue[1].id, shuffled.queue[backTo1!!].id)

        val backTo0 = PlaybackEligibility.resolvePreviousIndex(
            queueSize = shuffled.queue.size,
            queueIndex = backTo1,
            repeatMode = Player.REPEAT_MODE_OFF,
            currentPositionMs = 500L,
        )
        assertEquals(0, backTo0)
        assertEquals(shuffled.queue[0].id, shuffled.queue[backTo0!!].id)
    }

    @Test
    fun disableShuffleRestoresOriginalOrderAndKeepsInsertedTracks() {
        val original = (1..5).map(::testTrack)
        val shuffled = PlaybackQueueShuffler.enableShuffle(
            queue = original,
            originalQueue = original,
            queueIndex = 2,
            random = Random(7),
        )
        assertEquals("test-track-3", shuffled.queue[0].id)

        val extra = testTrack(99)
        val withExtra = PlaybackQueueShuffler.insertPlayNext(
            queue = shuffled.queue,
            originalQueue = shuffled.originalQueue,
            queueIndex = shuffled.queueIndex,
            track = extra,
            shuffleEnabled = true,
        )
        assertEquals("test-track-99", withExtra.queue[1].id)

        val restored = PlaybackQueueShuffler.disableShuffle(
            currentQueue = withExtra.queue,
            originalQueue = withExtra.originalQueue,
            queueIndex = withExtra.queueIndex,
        )
        assertFalse(restored.shuffleEnabled)
        assertEquals("test-track-3", restored.queue[restored.queueIndex].id)
        assertTrue(restored.queue.any { it.id == "test-track-99" })
    }

    @Test
    fun addToQueueInsertPlayNextIsLifoAndImmediateNext() {
        val base = (1..4).map(::testTrack)
        val queuedFirst = testTrack(10)
        val queuedSecond = testTrack(20)

        // Playing index 0 (test-track-1)
        val afterFirst = PlaybackQueueShuffler.insertPlayNext(
            queue = base,
            originalQueue = base,
            queueIndex = 0,
            track = queuedFirst,
            shuffleEnabled = false,
        )
        assertEquals(
            listOf("test-track-1", "test-track-10", "test-track-2", "test-track-3", "test-track-4"),
            afterFirst.queue.map { it.id },
        )
        assertEquals(0, afterFirst.queueIndex)

        // Adding a second track puts it immediately next (LIFO) so it plays first
        val afterSecond = PlaybackQueueShuffler.insertPlayNext(
            queue = afterFirst.queue,
            originalQueue = afterFirst.originalQueue,
            queueIndex = afterFirst.queueIndex,
            track = queuedSecond,
            shuffleEnabled = false,
        )
        assertEquals(
            listOf("test-track-1", "test-track-20", "test-track-10", "test-track-2", "test-track-3", "test-track-4"),
            afterSecond.queue.map { it.id },
        )
        assertEquals(0, afterSecond.queueIndex)
    }

    @Test
    fun moveTrackAndCustomOrderPreserveReorderingAndAppendNewTracks() {
        val base = (1..4).map(::testTrack)
        val moved = moveTrackInList(base, fromIndex = 3, toIndex = 1)
        assertEquals(
            listOf("test-track-1", "test-track-4", "test-track-2", "test-track-3"),
            moved.map { it.id },
        )

        // Out-of-bounds move is a safe no-op
        assertEquals(base, moveTrackInList(base, fromIndex = -1, toIndex = 2))
        assertEquals(base, moveTrackInList(base, fromIndex = 1, toIndex = 99))

        // Reloading playlist with a newly added 5th track keeps saved order and appends track 5
        val refreshed = (1..5).map(::testTrack)
        val applied = applyCustomTrackOrder(refreshed, moved.map { it.id })
        assertEquals(
            listOf("test-track-1", "test-track-4", "test-track-2", "test-track-3", "test-track-5"),
            applied.map { it.id },
        )
    }

    @Test
    fun downloadBatchTrackerCountsTotalCompletedRemainingAndReset() {
        val tracker = DownloadBatchTracker()
        val initial = tracker.enqueue(3)
        assertEquals(3, initial.totalCount)
        assertEquals(0, initial.completedCount)
        assertEquals(3, initial.remainingCount)
        assertTrue(initial.isActive)
        assertFalse(initial.isFinished)

        val step1 = tracker.markCompleted()
        assertEquals(1, step1.completedCount)
        assertEquals(2, step1.remainingCount)
        assertTrue(step1.isActive)

        // Enqueueing 2 more while active accumulates into the current batch
        val step2 = tracker.enqueue(2)
        assertEquals(5, step2.totalCount)
        assertEquals(1, step2.completedCount)
        assertEquals(4, step2.remainingCount)

        val step3 = tracker.markFailed()
        assertEquals(1, step3.failedCount)
        assertEquals(3, step3.remainingCount)

        tracker.markCompleted()
        tracker.markCompleted()
        val done = tracker.markCompleted()
        assertEquals(5, done.totalCount)
        assertEquals(4, done.completedCount)
        assertEquals(1, done.failedCount)
        assertEquals(0, done.remainingCount)
        assertFalse(done.isActive)
        assertTrue(done.isFinished)

        // Starting a new download after completion resets counters for the new batch
        val fresh = tracker.enqueue(1)
        assertEquals(1, fresh.totalCount)
        assertEquals(0, fresh.completedCount)
        assertEquals(0, fresh.failedCount)
        assertEquals(1, fresh.remainingCount)
        assertTrue(fresh.isActive)

        // Cancelling remaining ends the batch cleanly
        val cancelled = tracker.cancelRemaining(1)
        assertEquals(0, cancelled.totalCount)
        assertEquals(0, cancelled.remainingCount)
        assertFalse(cancelled.isActive)
    }

    @Test
    fun shuffledPlaylistIdsRoundTripInPreferencesBackupJson() {
        val state = SonataSettingsState(
            shuffledPlaylistIds = setOf("pl-test-1", "personal:test-2"),
        )
        val json = SonataPreferences.formatBackupJson(state, emptyMap(), exportedAtMs = 1_700_000_000_000L)
        assertTrue(json.contains("pl-test-1"))
        assertTrue(json.contains("personal:test-2"))
    }

    @Test
    fun uiStateHasNextIsLinearEvenWhenShuffleIsEnabled() {
        val tracks = (1..3).map(::testTrack)
        val atEnd = PlaybackUiState(
            queue = tracks,
            queueIndex = 2,
            activeTrack = tracks[2],
            shuffleEnabled = true,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertFalse(atEnd.hasNext)
        assertNull(
            PlaybackEligibility.resolveNextIndex(
                queueSize = tracks.size,
                queueIndex = 2,
                repeatMode = Player.REPEAT_MODE_OFF,
                shuffleEnabled = true,
            ),
        )

        val atMiddle = atEnd.copy(queueIndex = 1, activeTrack = tracks[1])
        assertTrue(atMiddle.hasNext)
    }

    @Test
    fun canonicalArtistSubscriptionKeyNormalizesChannelAndMplaIds() {
        assertEquals("UCtestchannel1", canonicalArtistSubscriptionKey("MPLAUCtestchannel1"))
        assertEquals("UCtestchannel1", canonicalArtistSubscriptionKey("UCtestchannel1"))
        assertEquals(
            "UCtestchannel2",
            canonicalArtistSubscriptionKey("MPLAUCold", channelId = "UCtestchannel2"),
        )
        assertEquals(
            "UCtestchannel3",
            canonicalArtistSubscriptionKey("personal:artist:Test", channelId = "MPLAUCtestchannel3"),
        )
    }

    @Test
    fun filterDislikedFromShelvesHidesDislikedTracksAndCardTracks() {
        val t1 = testTrack(1)
        val t2 = testTrack(2)
        val shelf = AndroidHomeShelf(
            title = "Test Shelf",
            tracks = listOf(t1, t2),
            cards = listOf(
                AndroidHomeCard(
                    kind = AndroidHomeCardKind.SONG,
                    id = t1.id,
                    title = t1.title,
                    subtitle = t1.artist,
                    thumbnailUrl = null,
                    track = t1,
                ),
                AndroidHomeCard(
                    kind = AndroidHomeCardKind.SONG,
                    id = t2.id,
                    title = t2.title,
                    subtitle = t2.artist,
                    thumbnailUrl = null,
                    track = t2,
                ),
            ),
        )
        val filtered = filterDislikedFromShelves(listOf(shelf), setOf("test-track-1"))
        assertEquals(listOf("test-track-2"), filtered.single().tracks.map { it.id })
        assertEquals(listOf("test-track-2"), filtered.single().cards.map { it.id })

        // Removing the dislike restores full shelf visibility
        val restored = filterDislikedFromShelves(listOf(shelf), emptySet())
        assertEquals(listOf("test-track-1", "test-track-2"), restored.single().tracks.map { it.id })
    }

    @Test
    fun singleItemEngineRepeatModeKeepsRepeatAllAtOffAndHonorsSleepTimer() {
        assertEquals(
            Player.REPEAT_MODE_OFF,
            dev.sonata.android.playback.resolveSingleItemEngineRepeatMode(Player.REPEAT_MODE_OFF),
        )
        assertEquals(
            Player.REPEAT_MODE_OFF,
            dev.sonata.android.playback.resolveSingleItemEngineRepeatMode(Player.REPEAT_MODE_ALL),
        )
        assertEquals(
            Player.REPEAT_MODE_ONE,
            dev.sonata.android.playback.resolveSingleItemEngineRepeatMode(Player.REPEAT_MODE_ONE),
        )
        assertEquals(
            Player.REPEAT_MODE_OFF,
            dev.sonata.android.playback.resolveSingleItemEngineRepeatMode(
                Player.REPEAT_MODE_ONE,
                sleepAtEndOfTrack = true,
            ),
        )
    }

    @Test
    fun repeatAllLoopsPlaylistAndPrecachesHeadWhileRepeatOneAdvancesOnManualNext() {
        val tracks = (1..3).map(::testTrack)

        assertEquals(
            1,
            PlaybackQueueShuffler.nextIndex(3, 0, Player.REPEAT_MODE_ALL, isAutoAdvance = true),
        )
        assertEquals(
            0,
            PlaybackQueueShuffler.nextIndex(3, 2, Player.REPEAT_MODE_ALL, isAutoAdvance = true),
        )
        assertEquals(
            0,
            PlaybackQueueShuffler.nextIndex(3, 2, Player.REPEAT_MODE_ALL, isAutoAdvance = false),
        )

        assertEquals(
            0,
            PlaybackQueueShuffler.nextIndex(3, 0, Player.REPEAT_MODE_ONE, isAutoAdvance = true),
        )
        assertEquals(
            1,
            PlaybackQueueShuffler.nextIndex(3, 0, Player.REPEAT_MODE_ONE, isAutoAdvance = false),
        )
        assertNull(
            PlaybackQueueShuffler.nextIndex(3, 2, Player.REPEAT_MODE_ONE, isAutoAdvance = false),
        )

        val precacheWrap = PlaybackEligibility.selectUpcomingPrecacheCandidates(
            queue = tracks,
            currentIndex = 2,
            lookaheadCount = 2,
            repeatMode = Player.REPEAT_MODE_ALL,
        )
        assertEquals(listOf("test-track-1", "test-track-2"), precacheWrap.map { it.id })

        val precacheNoWrap = PlaybackEligibility.selectUpcomingPrecacheCandidates(
            queue = tracks,
            currentIndex = 2,
            lookaheadCount = 2,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertTrue(precacheNoWrap.isEmpty())
    }

    @Test
    fun smartShuffleSpreadsArtistsAndReshuffleForRepeatCycleCreatesFreshBoundarySafeOrder() {
        val tracks = listOf(
            AndroidTrack("t1", "Song 1", "Artist A", "Album", null, null, false),
            AndroidTrack("t2", "Song 2", "Artist A", "Album", null, null, false),
            AndroidTrack("t3", "Song 3", "Artist A", "Album", null, null, false),
            AndroidTrack("t4", "Song 4", "Artist B", "Album", null, null, false),
            AndroidTrack("t5", "Song 5", "Artist B", "Album", null, null, false),
            AndroidTrack("t6", "Song 6", "Artist C", "Album", null, null, false),
        )
        val firstCycle = PlaybackQueueShuffler.smartShuffle(tracks, random = kotlin.random.Random(7))
        assertEquals(tracks.map { it.id }.toSet(), firstCycle.map { it.id }.toSet())
        val adjacentSameArtist = (1 until firstCycle.size).count {
            firstCycle[it].artist == firstCycle[it - 1].artist
        }
        assertEquals(0, adjacentSameArtist)

        val secondCycle = PlaybackQueueShuffler.reshuffleForRepeatCycle(
            queue = firstCycle,
            lastTrack = firstCycle.last(),
            random = kotlin.random.Random(19),
        )
        assertEquals(tracks.map { it.id }.toSet(), secondCycle.map { it.id }.toSet())
        assertTrue(secondCycle.first().id != firstCycle.last().id)
        assertTrue(secondCycle.map { it.id } != firstCycle.map { it.id })
    }

    @Test
    fun adjacentPrecacheCandidatesPrioritizeNextThenPreviousAndWrapUnderRepeatAll() {
        val tracks = (1..4).map(::testTrack)
        val mid = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = tracks,
            currentIndex = 1,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertEquals(listOf("test-track-3", "test-track-1", "test-track-4"), mid.map { it.id })

        val headWrap = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = tracks,
            currentIndex = 0,
            lookaheadCount = 1,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_ALL,
        )
        assertEquals(listOf("test-track-2", "test-track-4"), headWrap.map { it.id })

        val headNoWrap = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = tracks,
            currentIndex = 0,
            lookaheadCount = 1,
            includePrevious = true,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertEquals(listOf("test-track-2"), headNoWrap.map { it.id })
    }
}
