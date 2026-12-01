package dev.sonata.android

import dev.sonata.android.data.DownloadBatchTracker
import dev.sonata.android.data.DownloadQueueCoordinator
import dev.sonata.android.data.DownloadQueueItem
import dev.sonata.android.data.MANUAL_DOWNLOAD_OWNER
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidTrack

class DownloadQueueCoordinatorTest {

    private fun testTrack(id: String): AndroidTrack = AndroidTrack(
        id = id,
        title = "Test Song $id",
        artist = "Test Artist",
        album = "Test Album",
        albumId = "test-album-1",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
    )

    @Test
    fun `overlapping playlists share queue entry and cancelling one preserves shared tracks`() {
        val coordinator = DownloadQueueCoordinator()
        val trackAOnly = testTrack("test-track-a-only")
        val trackShared = testTrack("test-track-shared")
        val trackBOnly = testTrack("test-track-b-only")

        val resA = coordinator.enqueueTracks(
            tracks = listOf(trackAOnly, trackShared),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        assertEquals(2, resA.newlyQueuedCount)
        assertEquals(0, resA.mergedIntoExistingCount)

        val resB = coordinator.enqueueTracks(
            tracks = listOf(trackShared, trackBOnly),
            owner = "PL_B",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        assertEquals(1, resB.newlyQueuedCount)
        assertEquals(1, resB.mergedIntoExistingCount)
        assertEquals(setOf("PL_A", "PL_B"), coordinator.activeCollectionIds.value)
        assertEquals(
            setOf("test-track-a-only", "test-track-shared", "test-track-b-only"),
            coordinator.queuedTrackIds.value,
        )

        // Poll trackShared as active (poll trackAOnly first, complete it, then poll trackShared)
        val first = coordinator.pollNext()
        assertNotNull(first)
        assertEquals("test-track-a-only", first!!.track.id)
        assertEquals(setOf("PL_A"), coordinator.completeActive("test-track-a-only"))

        val second = coordinator.pollNext()
        assertNotNull(second)
        assertEquals("test-track-shared", second!!.track.id)
        assertEquals(setOf("PL_A", "PL_B"), second.owners)

        // Cancel PL_A while trackShared is active and trackBOnly is pending
        val cancelA = coordinator.cancelOwner("PL_A")
        assertEquals(0, cancelA.removedPendingCount)
        assertTrue(cancelA.trackIdsToCancelActive.isEmpty())
        assertEquals(setOf("PL_B"), coordinator.activeCollectionIds.value)
        assertFalse(coordinator.hasOwner("PL_A"))
        assertTrue(coordinator.hasOwner("PL_B"))

        // Completing active trackShared now returns only PL_B
        assertEquals(setOf("PL_B"), coordinator.completeActive("test-track-shared"))

        // Cancelling PL_A when a pending track is exclusive to PL_A removes that pending track
        val trackAExtra = testTrack("test-track-a-extra")
        coordinator.enqueueTracks(
            tracks = listOf(trackAExtra),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        val cancelA2 = coordinator.cancelOwner("PL_A")
        assertEquals(1, cancelA2.removedPendingCount)
        assertFalse("test-track-a-extra" in coordinator.queuedTrackIds.value)
        assertTrue("test-track-b-only" in coordinator.queuedTrackIds.value)
    }

    @Test
    fun `active track ownership mutation removes unsynced owner before completion`() {
        val coordinator = DownloadQueueCoordinator()
        val track = testTrack("test-track-active")

        coordinator.enqueueTracks(
            tracks = listOf(track),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        val polled = coordinator.pollNext()
        assertNotNull(polled)
        assertEquals(setOf("PL_A"), polled!!.owners)

        // PL_B joins the already active download
        val joined = coordinator.enqueueTracks(
            tracks = listOf(track),
            owner = "PL_B",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        assertEquals(0, joined.newlyQueuedCount)
        assertEquals(1, joined.mergedIntoExistingCount)
        assertEquals(setOf("PL_A", "PL_B"), coordinator.activeCollectionIds.value)

        // PL_A unsyncs before completion
        val cancelA = coordinator.cancelOwner("PL_A")
        assertTrue(cancelA.trackIdsToCancelActive.isEmpty())
        assertEquals(setOf("PL_B"), coordinator.activeCollectionIds.value)

        // Final owner set reflects only PL_B
        assertEquals(setOf("PL_B"), coordinator.completeActive("test-track-active"))
        assertTrue(coordinator.activeCollectionIds.value.isEmpty())
        assertTrue(coordinator.queuedTrackIds.value.isEmpty())
    }

    @Test
    fun `manual download joining playlist-queued track survives playlist unsync`() {
        val coordinator = DownloadQueueCoordinator()
        val track = testTrack("test-track-manual-join")

        coordinator.enqueueTracks(
            tracks = listOf(track),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        coordinator.enqueueTracks(
            tracks = listOf(track),
            owner = MANUAL_DOWNLOAD_OWNER,
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        assertEquals(setOf("PL_A"), coordinator.activeCollectionIds.value)

        val cancelA = coordinator.cancelOwner("PL_A")
        assertEquals(0, cancelA.removedPendingCount)
        assertTrue(cancelA.trackIdsToCancelActive.isEmpty())
        assertTrue("test-track-manual-join" in coordinator.queuedTrackIds.value)
        assertTrue(coordinator.activeCollectionIds.value.isEmpty())

        val polled = coordinator.pollNext()
        assertNotNull(polled)
        assertEquals(setOf(MANUAL_DOWNLOAD_OWNER), polled!!.owners)
        assertEquals(setOf(MANUAL_DOWNLOAD_OWNER), coordinator.completeActive("test-track-manual-join"))
    }

    @Test
    fun `removeOwnerFromTrack cancelTrack and cancelAll return exact pending and active results`() {
        val coordinator = DownloadQueueCoordinator()
        val t1 = testTrack("test-t1")
        val t2 = testTrack("test-t2")
        val t3 = testTrack("test-t3")

        coordinator.enqueueTracks(
            tracks = listOf(t1, t2, t3),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        coordinator.enqueueTracks(
            tracks = listOf(t2),
            owner = "PL_B",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )

        // Start t1 active
        assertEquals("test-t1", coordinator.pollNext()?.track?.id)

        // Remove PL_A from t2 (still owned by PL_B -> stays pending)
        val remT2A = coordinator.removeOwnerFromTrack("test-t2", "PL_A")
        assertFalse(remT2A.removedFromPending)
        assertFalse(remT2A.shouldCancelActive)
        assertTrue("test-t2" in coordinator.queuedTrackIds.value)

        // Remove PL_B from t2 (now empty -> removed from pending)
        val remT2B = coordinator.removeOwnerFromTrack("test-t2", "PL_B")
        assertTrue(remT2B.removedFromPending)
        assertFalse(remT2B.shouldCancelActive)
        assertFalse("test-t2" in coordinator.queuedTrackIds.value)

        // Remove PL_A from active t1 (sole owner -> shouldCancelActive = true)
        val remT1A = coordinator.removeOwnerFromTrack("test-t1", "PL_A")
        assertFalse(remT1A.removedFromPending)
        assertTrue(remT1A.shouldCancelActive)
        assertEquals(emptySet<String>(), coordinator.completeActive("test-t1"))

        // Enqueue t2 again and test cancelTrack on pending vs active
        coordinator.enqueueTracks(
            tracks = listOf(t2),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        assertEquals("test-t3", coordinator.pollNext()?.track?.id)

        val cancelPendingT2 = coordinator.cancelTrack("test-t2")
        assertTrue(cancelPendingT2.removedFromPending)
        assertFalse(cancelPendingT2.shouldCancelActive)

        val cancelActiveT3 = coordinator.cancelTrack("test-t3")
        assertFalse(cancelActiveT3.removedFromPending)
        assertTrue(cancelActiveT3.shouldCancelActive)
        assertEquals(emptySet<String>(), coordinator.completeActive("test-t3"))

        // Test cancelAll with 1 active and 2 pending
        coordinator.enqueueTracks(
            tracks = listOf(t1, t2, t3),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        assertEquals("test-t1", coordinator.pollNext()?.track?.id)
        val allCancelled = coordinator.cancelAll()
        assertEquals(2, allCancelled.removedPendingCount)
        assertEquals(listOf("test-t1"), allCancelled.trackIdsToCancelActive)
        assertTrue(coordinator.activeCollectionIds.value.isEmpty())
        assertEquals(emptySet<String>(), coordinator.completeActive("test-t1"))
        assertNull(coordinator.pollNext())
    }

    @Test
    fun `normalizeCollectionOwnershipId canonicalizes VL prefixes and liked music IDs`() {
        assertEquals("PL123", SonataDownloadManager.normalizeCollectionOwnershipId("VLPL123"))
        assertEquals("PL123", SonataDownloadManager.normalizeCollectionOwnershipId(" PL123 "))
        assertEquals("OLAK5uy_x", SonataDownloadManager.normalizeCollectionOwnershipId("VLOLAK5uy_x"))
        assertEquals("VLLM", SonataDownloadManager.normalizeCollectionOwnershipId("LM"))
        assertEquals("VLLM", SonataDownloadManager.normalizeCollectionOwnershipId("lm"))
        assertEquals("VLLM", SonataDownloadManager.normalizeCollectionOwnershipId("VLLM"))
        assertEquals("personal:1", SonataDownloadManager.normalizeCollectionOwnershipId("personal:1"))
        assertEquals("srv:1:pl", SonataDownloadManager.normalizeCollectionOwnershipId("srv:1:pl"))
        assertEquals("smb:1:dir", SonataDownloadManager.normalizeCollectionOwnershipId("smb:1:dir"))
        assertEquals("VL Playlist Name", SonataDownloadManager.normalizeCollectionOwnershipId("VL Playlist Name"))
        assertEquals("", SonataDownloadManager.normalizeCollectionOwnershipId("   "))
    }

    @Test
    fun `requeueActiveAtFront places track ahead of pending queue and preserves owners`() {
        val persistedSnapshots = mutableListOf<List<DownloadQueueItem>>()
        val coordinator = DownloadQueueCoordinator(onQueueChanged = { persistedSnapshots.add(it) })
        val t1 = testTrack("test-front-1")
        val t2 = testTrack("test-front-2")
        val t3 = testTrack("test-front-3")

        coordinator.enqueueTracks(
            tracks = listOf(t1, t2, t3),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )

        val polled = coordinator.pollNext()
        assertEquals("test-front-1", polled?.track?.id)

        // PL_B also claims test-front-1 while active
        coordinator.enqueueTracks(
            tracks = listOf(t1),
            owner = "PL_B",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )

        assertTrue(coordinator.requeueActiveAtFront("test-front-1"))
        assertEquals(3, coordinator.totalQueuedCount())
        assertEquals(setOf("PL_A", "PL_B"), coordinator.activeCollectionIds.value)

        // Next poll MUST return test-front-1 with both owners, ahead of test-front-2 and test-front-3
        val resumed = coordinator.pollNext()
        assertNotNull(resumed)
        assertEquals("test-front-1", resumed!!.track.id)
        assertEquals(setOf("PL_A", "PL_B"), resumed.owners)

        // If cancelled while active, requeueActiveAtFront returns false and does not re-add it
        coordinator.cancelTrack("test-front-1")
        assertFalse(coordinator.requeueActiveAtFront("test-front-1"))
        assertEquals("test-front-2", coordinator.pollNext()?.track?.id)
        assertTrue(persistedSnapshots.isNotEmpty())
    }

    @Test
    fun `serializeQueue and deserializeQueue round-trip items and restorePersistedItems skips duplicates and local tracks`() {
        val items = listOf(
            DownloadQueueItem(
                track = testTrack("test-ser-1").copy(album = "Test Album", durationSecs = 215uL),
                owners = setOf("PL_A", MANUAL_DOWNLOAD_OWNER),
                needsAudio = true,
                needsCompanionVideo = true,
            ),
            DownloadQueueItem(
                track = testTrack("test-ser-2"),
                owners = setOf("PL_B"),
                needsAudio = false,
                needsCompanionVideo = true,
            ),
        )
        val json = DownloadQueueCoordinator.serializeQueue(items)
        val decoded = DownloadQueueCoordinator.deserializeQueue(json)
        assertEquals(2, decoded.size)
        assertEquals("test-ser-1", decoded[0].track.id)
        assertEquals(setOf("PL_A", MANUAL_DOWNLOAD_OWNER), decoded[0].owners)
        assertTrue(decoded[0].needsAudio)
        assertTrue(decoded[0].needsCompanionVideo)
        assertEquals(215uL, decoded[0].track.durationSecs)
        assertEquals("test-ser-2", decoded[1].track.id)
        assertFalse(decoded[1].needsAudio)
        assertTrue(decoded[1].needsCompanionVideo)

        val coordinator = DownloadQueueCoordinator()
        coordinator.enqueueTracks(
            tracks = listOf(testTrack("test-ser-1")),
            owner = "PL_A",
            needsAudioPredicate = { true },
            needsVideoPredicate = { false },
        )
        val localItem = DownloadQueueItem(
            track = testTrack("local:123"),
            owners = setOf("PL_A"),
            needsAudio = true,
            needsCompanionVideo = false,
        )
        val restoredCount = coordinator.restorePersistedItems(decoded + localItem)
        // test-ser-1 is already queued (skipped), local:123 is skipped, test-ser-2 is restored
        assertEquals(1, restoredCount)
        assertEquals(setOf("test-ser-1", "test-ser-2"), coordinator.queuedTrackIds.value)
    }

    @Test
    fun `downloadBatchTracker syncRemainingTotal initializes restored count without inflating active batch`() {
        val tracker = DownloadBatchTracker()
        val restored = tracker.syncRemainingTotal(7)
        assertEquals(7, restored.totalCount)
        assertEquals(0, restored.completedCount)
        assertEquals(7, restored.remainingCount)
        assertTrue(restored.isActive)

        // Calling syncRemainingTotal while active must not reset or inflate totalCount
        tracker.markCompleted()
        val unchanged = tracker.syncRemainingTotal(99)
        assertEquals(7, unchanged.totalCount)
        assertEquals(1, unchanged.completedCount)
        assertEquals(6, unchanged.remainingCount)
    }

    @Test
    fun `localized download waiting strings exist in en tr ru`() {
        assertTrue(EnglishSonataStrings.downloadNotifWaitingWifi.isNotBlank())
        assertTrue(EnglishSonataStrings.downloadNotifWaitingNetwork.isNotBlank())
        assertTrue(TurkishSonataStrings.downloadNotifWaitingWifi.isNotBlank())
        assertTrue(TurkishSonataStrings.downloadNotifWaitingNetwork.isNotBlank())
        assertTrue(RussianSonataStrings.downloadNotifWaitingWifi.isNotBlank())
        assertTrue(RussianSonataStrings.downloadNotifWaitingNetwork.isNotBlank())
    }
}
