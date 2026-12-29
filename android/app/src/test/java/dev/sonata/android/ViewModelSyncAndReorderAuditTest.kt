package dev.sonata.android

import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.components.buildStableOccurrenceKeys
import dev.sonata.android.viewmodel.PENDING_SYNC_OVERRIDE_TTL_MS
import dev.sonata.android.viewmodel.PlaylistReorderOp
import dev.sonata.android.viewmodel.moveTrackInList
import dev.sonata.android.viewmodel.reconcileLikedTracksState
import dev.sonata.android.viewmodel.reconcileRemotePlaylistsWithOverrides
import dev.sonata.android.viewmodel.resolveArtistSubscriptionState
import dev.sonata.android.viewmodel.startFifoReorderLoop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import java.util.concurrent.atomic.AtomicLong

class ViewModelSyncAndReorderAuditTest {

    private fun testTrack(id: String, title: String = "Test Track $id") = AndroidTrack(
        id = id,
        title = title,
        artist = "Test Artist",
        album = "Test Album",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun failedEngineDeferredReturnsNullUnderRunSuspendCatchingAndPropagatesCancellation() = runTest {
        val failedDeferred = CompletableDeferred<String>()
        failedDeferred.completeExceptionally(IllegalStateException("Engine initialization failed"))

        val result = runSuspendCatching { failedDeferred.await() }.getOrNull()
        assertNull("Failed engine bootstrap must return null instead of crashing callers", result)

        val neverCompleting = CompletableDeferred<String>()
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        val job = launch {
            try {
                started.complete(Unit)
                assertNull(runSuspendCatching { neverCompleting.await() }.getOrNull())
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue("CancellationException must propagate through runSuspendCatching", cancelled)
    }

    @Test
    fun fifoReorderLoopAppliesNonCommutativeSwapsInExactOrderAndSkipsStaleSnapshots() = runBlocking {
        val initial = (1..5).map { testTrack("test-track-$it") }
        val channel = Channel<PlaylistReorderOp>(Channel.UNLIMITED)
        val genCounter = AtomicLong(0L)
        val persistedList = initial.toMutableList()
        val executedGenerations = mutableListOf<Long>()
        val writtenSnapshotGenerations = mutableListOf<Long>()

        val worker = startFifoReorderLoop(
            scope = this,
            channel = channel,
            dispatcher = Dispatchers.Default,
        ) { op ->
            // Alternate artificial delays to verify sequential FIFO draining even on a multi-thread dispatcher.
            if (op.generation % 2L == 1L) delay(15L) else delay(2L)
            executedGenerations.add(op.generation)
            val next = moveTrackInList(persistedList, op.fromIndex, op.toIndex)
            persistedList.clear()
            persistedList.addAll(next)
            if (genCounter.get() == op.generation) {
                writtenSnapshotGenerations.add(op.generation)
            }
        }

        // Simulate rapid continuous drag moving test-track-1 from index 0 -> 1 -> 2 -> 3 -> 4
        var uiTracks = initial
        val steps = listOf(0 to 1, 1 to 2, 2 to 3, 3 to 4)
        for ((from, to) in steps) {
            val gen = genCounter.incrementAndGet()
            uiTracks = moveTrackInList(uiTracks, from, to)
            channel.trySend(
                PlaylistReorderOp(
                    browseId = "personal:test-pl-1",
                    fromIndex = from,
                    toIndex = to,
                    snapshot = uiTracks,
                    generation = gen,
                ),
            )
        }
        channel.close()
        worker.join()

        assertEquals(listOf(1L, 2L, 3L, 4L), executedGenerations)
        assertEquals(
            listOf("test-track-2", "test-track-3", "test-track-4", "test-track-5", "test-track-1"),
            persistedList.map { it.id },
        )
        assertEquals(uiTracks.map { it.id }, persistedList.map { it.id })
        assertEquals(listOf(4L), writtenSnapshotGenerations)
    }

    @Test
    fun reconcileLikedTracksRetainsPendingSnapshotsAndPreservesJioSaavnAndLocalLikes() {
        val now = 1_000_000L
        val remoteExisting = testTrack("test-ytm-1")
        val remoteStaleUnliked = testTrack("test-ytm-unliked")
        val pendingLikedSnap = testTrack("test-ytm-new")
        val jioMappedYtm = testTrack("test-ytm-jio-match")

        val pendingOverrides = mutableMapOf(
            "test-ytm-new" to (true to now - 5_000L),
            "test-ytm-unliked" to (false to now - 5_000L),
        )
        val pendingSnapshots = mutableMapOf(
            "test-ytm-new" to pendingLikedSnap,
        )
        val jioToYtm = mapOf(
            "jiosaavn:test-jio-1" to "test-ytm-jio-match",
            "jiosaavn:test-jio-unliked" to "test-ytm-remote-removed",
        )

        val reconciled = reconcileLikedTracksState(
            rawLikedTracks = listOf(remoteExisting, remoteStaleUnliked, jioMappedYtm),
            currentLikedIds = setOf(
                "test-ytm-1",
                "test-ytm-new",
                "local:test-local-1",
                "jiosaavn:test-jio-1",
                "jiosaavn:test-jio-local-only",
                "jiosaavn:test-jio-unliked",
            ),
            existingLikedTracksCache = emptyList(),
            pendingOverrides = pendingOverrides,
            pendingSnapshots = pendingSnapshots,
            jioToYtmIdMap = jioToYtm,
            personalOnlyMode = false,
            nowMs = now,
        )

        assertEquals(
            listOf("test-ytm-new", "test-ytm-1", "test-ytm-jio-match"),
            reconciled.tracks.map { it.id },
        )
        assertTrue("Pending liked ID must stay liked", "test-ytm-new" in reconciled.likedTrackIds)
        assertFalse("Pending unliked ID must not revert", "test-ytm-unliked" in reconciled.likedTrackIds)
        assertTrue("Local track like must persist", "local:test-local-1" in reconciled.likedTrackIds)
        assertTrue(
            "Mapped JioSaavn ID must survive TTL expiry when YTM counterpart is liked",
            "jiosaavn:test-jio-1" in reconciled.likedTrackIds,
        )
        assertTrue(
            "Unmapped JioSaavn ID must persist locally",
            "jiosaavn:test-jio-local-only" in reconciled.likedTrackIds,
        )
        assertFalse(
            "Mapped JioSaavn ID whose YTM counterpart was unliked remotely should drop",
            "jiosaavn:test-jio-unliked" in reconciled.likedTrackIds,
        )
    }

    @Test
    fun artistSubscriptionAndSavedPlaylistPendingOverridesPreventStaleRevertsUntilTtlExpires() {
        val now = 2_000_000L
        val artistOverrides = mutableMapOf(
            "UCtestArtist1" to (false to now - 10_000L),
            "UCtestArtist2" to (true to now - 10_000L),
        )

        // Within TTL, pending overrides take precedence over stale remote flags.
        assertFalse(
            resolveArtistSubscriptionState(
                canonicalKey = "UCtestArtist1",
                remoteIsSubscribed = true,
                signedIn = true,
                localSubscribedIds = emptySet(),
                pendingOverrides = artistOverrides,
                nowMs = now,
            ),
        )
        assertTrue(
            resolveArtistSubscriptionState(
                canonicalKey = "UCtestArtist2",
                remoteIsSubscribed = false,
                signedIn = true,
                localSubscribedIds = setOf("UCtestArtist2"),
                pendingOverrides = artistOverrides,
                nowMs = now,
            ),
        )

        // Past TTL, remote authority takes over again.
        val afterTtl = now + PENDING_SYNC_OVERRIDE_TTL_MS + 1_000L
        assertTrue(
            resolveArtistSubscriptionState(
                canonicalKey = "UCtestArtist1",
                remoteIsSubscribed = true,
                signedIn = true,
                localSubscribedIds = emptySet(),
                pendingOverrides = artistOverrides,
                nowMs = afterTtl,
            ),
        )

        // Saved external playlists pending-unsaved overrides suppress stale remote VLPL entries.
        val playlistOverrides = mutableMapOf(
            "PLtestPlaylist1" to (false to now - 5_000L),
        )
        val remotePlaylists = listOf(
            AndroidPlaylist(id = "VLPLtestPlaylist1", name = "Test Unsaved Playlist", thumbnailUrl = null, isOwned = false),
            AndroidPlaylist(id = "VLPLtestPlaylist2", name = "Test Kept Playlist", thumbnailUrl = null, isOwned = false),
        )
        val filteredDuringTtl = reconcileRemotePlaylistsWithOverrides(
            remotePlaylists = remotePlaylists,
            pendingOverrides = playlistOverrides,
            nowMs = now,
        )
        assertEquals(listOf("VLPLtestPlaylist2"), filteredDuringTtl.map { it.id })

        val filteredAfterTtl = reconcileRemotePlaylistsWithOverrides(
            remotePlaylists = remotePlaylists,
            pendingOverrides = playlistOverrides,
            nowMs = afterTtl,
        )
        assertEquals(listOf("VLPLtestPlaylist1", "VLPLtestPlaylist2"), filteredAfterTtl.map { it.id })
    }

    @Test
    fun `buildStableOccurrenceKeys preserves identity across swaps and duplicates`() {
        val original = listOf("trkA", "trkB", "trkA", "trkC")
        val keysBefore = buildStableOccurrenceKeys(original, prefix = "m3d_")
        assertEquals(listOf("m3d_trkA", "m3d_trkB", "m3d_trkA#1", "m3d_trkC"), keysBefore)

        // Swapping index 0 ("trkA") past "trkB" must keep the exact same keys for both tracks
        // (no positional index embedded in the key that would cancel pointer tracking after 1 swap).
        val swapped = listOf("trkB", "trkA", "trkA", "trkC")
        val keysAfter = buildStableOccurrenceKeys(swapped, prefix = "m3d_")
        assertEquals(listOf("m3d_trkB", "m3d_trkA", "m3d_trkA#1", "m3d_trkC"), keysAfter)
        assertEquals(keysBefore.toSet(), keysAfter.toSet())
    }
}
