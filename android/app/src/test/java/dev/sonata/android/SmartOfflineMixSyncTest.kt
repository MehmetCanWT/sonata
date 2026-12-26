package dev.sonata.android

import dev.sonata.android.data.SmartOfflineSyncPlanner
import dev.sonata.android.data.SmartSyncConfig
import dev.sonata.android.data.SmartSyncStopReason
import org.junit.Assert.assertEquals
import org.junit.Test

class SmartOfflineMixSyncTest {
    @Test
    fun allowsPersonalMixesAsSoleSource() {
        val cfg = SmartSyncConfig(
            enabled = true,
            syncPinnedPlaylists = false,
            syncLikedSongs = false,
            syncPersonalMixes = true,
            wifiOnly = false,
            requireCharging = true,
            storageLimitBytes = 2L * 1024L * 1024L * 1024L,
        )
        val plan = SmartOfflineSyncPlanner.plan(
            config = cfg,
            candidates = emptyList(),
            downloadedIds = emptySet(),
            currentDownloadedBytes = 0L,
            isMeteredNetwork = false,
        )
        assertEquals(null, plan.blockedReason)

        val disabledSources = cfg.copy(syncPersonalMixes = false)
        assertEquals(
            SmartSyncStopReason.NO_SOURCES,
            SmartOfflineSyncPlanner.plan(
                config = disabledSources,
                candidates = emptyList(),
                downloadedIds = emptySet(),
                currentDownloadedBytes = 0L,
                isMeteredNetwork = false,
            ).blockedReason,
        )
    }

    @Test
    fun prunesOnlyUnprotectedRotatedMixTracks() {
        val prune = SmartOfflineSyncPlanner.computeRotatedMixIdsToPrune(
            previouslyManagedMixTrackIds = setOf("old-1", "keep-1", "pinned-1"),
            currentMixTrackIds = setOf("keep-1", "new-1"),
            protectedTrackIds = setOf("pinned-1"),
        )
        assertEquals(setOf("old-1"), prune)
    }
}
