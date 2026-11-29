package dev.sonata.android

import dev.sonata.android.data.BYTES_PER_GB
import dev.sonata.android.data.DEFAULT_STORAGE_LIMIT_GB
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.data.MAX_STORAGE_LIMIT_GB
import dev.sonata.android.data.MIN_STORAGE_LIMIT_GB
import dev.sonata.android.data.SmartOfflineSyncPlanner
import dev.sonata.android.data.SmartSyncCandidate
import dev.sonata.android.data.SmartSyncConfig
import dev.sonata.android.data.SmartSyncStopReason
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.toSmartSyncConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidTrack

class SmartOfflineSyncTest {

    private fun testTrack(
        id: String,
        title: String = "Test Track $id",
        durationSecs: Long? = 210L,
    ) = AndroidTrack(
        id = id,
        title = title,
        artist = "Test Artist",
        album = "Test Album",
        durationSecs = durationSecs?.toULong(),
        thumbnailUrl = null,
        liked = false,
    )

    @Test
    fun preferencesDefaultsClampingAndSecretFreeBackupRoundTrip() {
        val defaults = SonataSettingsState()
        assertFalse(defaults.smartOfflineSyncEnabled)
        assertTrue(defaults.smartSyncPinnedPlaylists)
        assertTrue(defaults.smartSyncLikedSongs)
        assertTrue(defaults.smartSyncWifiOnly)
        assertEquals(DEFAULT_STORAGE_LIMIT_GB, defaults.smartSyncStorageLimitGb)

        val lowClamped = SonataPreferences.sanitize(defaults.copy(smartSyncStorageLimitGb = 0))
        assertEquals(MIN_STORAGE_LIMIT_GB, lowClamped.smartSyncStorageLimitGb)

        val highClamped = SonataPreferences.sanitize(defaults.copy(smartSyncStorageLimitGb = 99))
        assertEquals(MAX_STORAGE_LIMIT_GB, highClamped.smartSyncStorageLimitGb)

        val configured = defaults.copy(
            smartOfflineSyncEnabled = true,
            smartSyncPinnedPlaylists = false,
            smartSyncLikedSongs = true,
            smartSyncWifiOnly = false,
            smartSyncStorageLimitGb = 8,
        )
        val config = configured.toSmartSyncConfig()
        assertTrue(config.enabled)
        assertFalse(config.syncPinnedPlaylists)
        assertTrue(config.syncLikedSongs)
        assertFalse(config.wifiOnly)
        assertEquals(8L * BYTES_PER_GB, config.storageLimitBytes)

        val backupJson = SonataPreferences.formatBackupJson(
            current = configured,
            offsets = emptyMap(),
            exportedAtMs = 1_700_000_000_000L,
        )
        val lowered = backupJson.lowercase()
        for (forbidden in listOf("cookie", "sapisid", "sp_dc", "authorization", "bearer", "password", "secret", "token")) {
            assertFalse("Backup must exclude `$forbidden`", lowered.contains(forbidden))
        }
        assertTrue(backupJson.contains("\"smart_offline_sync_enabled\": true"))
        assertTrue(backupJson.contains("\"smart_sync_pinned_playlists\": false"))
        assertTrue(backupJson.contains("\"smart_sync_liked_songs\": true"))
        assertTrue(backupJson.contains("\"smart_sync_wifi_only\": false"))
        assertTrue(backupJson.contains("\"smart_sync_storage_limit_gb\": 8"))

        val parsed = SonataPreferences.parseBackupJson(backupJson)
        assertNotNull(parsed)
        val restored = parsed!!.first
        assertTrue(restored.smartOfflineSyncEnabled)
        assertFalse(restored.smartSyncPinnedPlaylists)
        assertTrue(restored.smartSyncLikedSongs)
        assertFalse(restored.smartSyncWifiOnly)
        assertEquals(8, restored.smartSyncStorageLimitGb)

        // Mutate backup limit out of bounds and verify import parsing clamps to 1..20 GB.
        val root = JSONObject(backupJson)
        root.getJSONObject("settings").put("smart_sync_storage_limit_gb", 55)
        val clampedRestore = SonataPreferences.parseBackupJson(root.toString())!!.first
        assertEquals(MAX_STORAGE_LIMIT_GB, clampedRestore.smartSyncStorageLimitGb)

        root.getJSONObject("settings").put("smart_sync_storage_limit_gb", -5)
        val minClampedRestore = SonataPreferences.parseBackupJson(root.toString())!!.first
        assertEquals(MIN_STORAGE_LIMIT_GB, minClampedRestore.smartSyncStorageLimitGb)
    }

    @Test
    fun plannerReturnsBlockedPlansForDisabledNoSourcesMeteredAndBudgetExceeded() {
        val baseConfig = SmartSyncConfig(
            enabled = true,
            syncPinnedPlaylists = true,
            syncLikedSongs = true,
            wifiOnly = true,
            storageLimitBytes = 2L * BYTES_PER_GB,
        )
        val candidates = listOf(
            SmartSyncCandidate(track = testTrack("test-track-1"), collectionId = "test-pl-1", priority = 0),
        )

        val disabled = SmartOfflineSyncPlanner.plan(
            config = baseConfig.copy(enabled = false),
            candidates = candidates,
            downloadedIds = emptySet(),
            currentDownloadedBytes = 0L,
            isMeteredNetwork = false,
        )
        assertEquals(SmartSyncStopReason.DISABLED, disabled.blockedReason)
        assertTrue(disabled.pendingTracks.isEmpty())

        val noSources = SmartOfflineSyncPlanner.plan(
            config = baseConfig.copy(syncPinnedPlaylists = false, syncLikedSongs = false),
            candidates = candidates,
            downloadedIds = emptySet(),
            currentDownloadedBytes = 0L,
            isMeteredNetwork = false,
        )
        assertEquals(SmartSyncStopReason.NO_SOURCES, noSources.blockedReason)
        assertTrue(noSources.pendingTracks.isEmpty())

        val meteredBlocked = SmartOfflineSyncPlanner.plan(
            config = baseConfig.copy(wifiOnly = true),
            candidates = candidates,
            downloadedIds = emptySet(),
            currentDownloadedBytes = 0L,
            isMeteredNetwork = true,
        )
        assertEquals(SmartSyncStopReason.METERED_NETWORK, meteredBlocked.blockedReason)
        assertTrue(meteredBlocked.pendingTracks.isEmpty())

        val meteredAllowed = SmartOfflineSyncPlanner.plan(
            config = baseConfig.copy(wifiOnly = false),
            candidates = candidates,
            downloadedIds = emptySet(),
            currentDownloadedBytes = 0L,
            isMeteredNetwork = true,
        )
        assertNull(meteredAllowed.blockedReason)
        assertEquals(1, meteredAllowed.pendingTracks.size)

        val budgetFull = SmartOfflineSyncPlanner.plan(
            config = baseConfig,
            candidates = candidates,
            downloadedIds = emptySet(),
            currentDownloadedBytes = 2L * BYTES_PER_GB,
            isMeteredNetwork = false,
        )
        assertEquals(SmartSyncStopReason.STORAGE_LIMIT_REACHED, budgetFull.blockedReason)
        assertEquals(0L, budgetFull.estimatedRemainingBudgetBytes)
        assertTrue(budgetFull.pendingTracks.isEmpty())
    }

    @Test
    fun plannerDeduplicatesPinnedFirstAndSkipsDownloadedAndLocalTracks() {
        val config = SmartSyncConfig(
            enabled = true,
            syncPinnedPlaylists = true,
            syncLikedSongs = true,
            wifiOnly = true,
            storageLimitBytes = 2L * BYTES_PER_GB,
        )
        val candidates = listOf(
            SmartSyncCandidate(testTrack("local:audio:1"), collectionId = "test-pl-1", priority = 0),
            SmartSyncCandidate(testTrack("  "), collectionId = "test-pl-1", priority = 0),
            SmartSyncCandidate(testTrack("test-track-already"), collectionId = "test-pl-1", priority = 0),
            SmartSyncCandidate(testTrack("test-track-liked-only"), collectionId = "VLLM", priority = 2),
            SmartSyncCandidate(testTrack("test-track-dup"), collectionId = "VLLM", priority = 2),
            SmartSyncCandidate(testTrack("test-track-dup"), collectionId = "test-pl-1", priority = 0),
            SmartSyncCandidate(testTrack("test-track-pinned-2"), collectionId = "test-pl-2", priority = 1),
        )

        val plan = SmartOfflineSyncPlanner.plan(
            config = config,
            candidates = candidates,
            downloadedIds = setOf("test-track-already"),
            currentDownloadedBytes = 512L * 1024L * 1024L,
            isMeteredNetwork = false,
        )

        assertNull(plan.blockedReason)
        assertEquals(2, plan.skippedLocalCount)
        assertEquals(1, plan.alreadyDownloadedCount)
        assertEquals(2L * BYTES_PER_GB - 512L * 1024L * 1024L, plan.estimatedRemainingBudgetBytes)
        assertEquals(
            listOf("test-track-dup", "test-track-pinned-2", "test-track-liked-only"),
            plan.pendingTracks.map { it.track.id },
        )
        // Pinned collection wins over VLLM when deduplicated.
        assertEquals("test-pl-1", plan.pendingTracks.first().collectionId)
    }

    @Test
    fun canContinueDownloadingEnforcesMidBatchLimitsAndMeteredSwitch() {
        val oneGb = SmartOfflineSyncPlanner.storageLimitBytesForGb(1)
        val twoGb = SmartOfflineSyncPlanner.storageLimitBytesForGb(2)
        val trackEstimate = SmartOfflineSyncPlanner.estimateTrackBytes(210L, DownloadQualityTier.HIGH)

        assertNull(
            SmartOfflineSyncPlanner.canContinueDownloading(
                currentDownloadedBytes = oneGb - trackEstimate,
                storageLimitBytes = oneGb,
                nextEstimatedBytes = trackEstimate,
                wifiOnly = true,
                isMeteredNetwork = false,
            ),
        )

        assertEquals(
            SmartSyncStopReason.STORAGE_LIMIT_REACHED,
            SmartOfflineSyncPlanner.canContinueDownloading(
                currentDownloadedBytes = oneGb - trackEstimate + 1L,
                storageLimitBytes = oneGb,
                nextEstimatedBytes = trackEstimate,
                wifiOnly = true,
                isMeteredNetwork = false,
            ),
        )

        assertEquals(
            SmartSyncStopReason.STORAGE_LIMIT_REACHED,
            SmartOfflineSyncPlanner.canContinueDownloading(
                currentDownloadedBytes = twoGb,
                storageLimitBytes = twoGb,
                nextEstimatedBytes = 1L,
                wifiOnly = false,
                isMeteredNetwork = false,
            ),
        )

        assertEquals(
            SmartSyncStopReason.METERED_NETWORK,
            SmartOfflineSyncPlanner.canContinueDownloading(
                currentDownloadedBytes = 0L,
                storageLimitBytes = twoGb,
                nextEstimatedBytes = trackEstimate,
                wifiOnly = true,
                isMeteredNetwork = true,
            ),
        )

        assertNull(
            SmartOfflineSyncPlanner.canContinueDownloading(
                currentDownloadedBytes = 0L,
                storageLimitBytes = twoGb,
                nextEstimatedBytes = trackEstimate,
                wifiOnly = false,
                isMeteredNetwork = true,
            ),
        )
    }

    @Test
    fun estimateTrackBytesOrdersQualityTiersAndClampsDurations() {
        val highest = SmartOfflineSyncPlanner.estimateTrackBytes(210L, DownloadQualityTier.HIGHEST)
        val high = SmartOfflineSyncPlanner.estimateTrackBytes(210L, DownloadQualityTier.HIGH)
        val standard = SmartOfflineSyncPlanner.estimateTrackBytes(210L, DownloadQualityTier.STANDARD)
        val low = SmartOfflineSyncPlanner.estimateTrackBytes(210L, DownloadQualityTier.LOW)

        assertTrue(highest > high)
        assertTrue(high > standard)
        assertTrue(standard > low)

        // Null duration defaults to 210s.
        assertEquals(high, SmartOfflineSyncPlanner.estimateTrackBytes(null, DownloadQualityTier.HIGH))

        // Duration clamps to [30s, 3600s].
        assertEquals(
            30L * 32_000L,
            SmartOfflineSyncPlanner.estimateTrackBytes(5L, DownloadQualityTier.HIGH),
        )
        assertEquals(
            3600L * 32_000L,
            SmartOfflineSyncPlanner.estimateTrackBytes(99_999L, DownloadQualityTier.HIGH),
        )

        // Storage limit GB clamps to 1..20 GB.
        assertEquals(1L * BYTES_PER_GB, SmartOfflineSyncPlanner.storageLimitBytesForGb(0))
        assertEquals(20L * BYTES_PER_GB, SmartOfflineSyncPlanner.storageLimitBytesForGb(42))
    }
}
