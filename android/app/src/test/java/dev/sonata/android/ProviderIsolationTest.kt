package dev.sonata.android

import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import dev.sonata.android.data.ActiveUserCounter
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.SmartOfflineSyncScheduler
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.sanitizeSmartSyncIntervalHours
import dev.sonata.android.playback.OutputDeviceKind
import dev.sonata.android.playback.RawOutputDevice
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.classifyActiveOutputDevice
import dev.sonata.android.ui.components.isDeletableUserPlaylist
import dev.sonata.android.ui.components.isEditableUserPlaylist
import dev.sonata.android.viewmodel.PlaylistStorageAndHistory
import dev.sonata.android.viewmodel.belongsToActiveProviderOrPersonal
import dev.sonata.android.viewmodel.isAnyLikedCollectionId
import dev.sonata.android.viewmodel.isDeezerTrackId
import dev.sonata.android.viewmodel.isExtensionTrackId
import dev.sonata.android.viewmodel.isQobuzTrackId
import dev.sonata.android.viewmodel.isTidalTrackId
import dev.sonata.android.viewmodel.isYtmNativeTrackId
import dev.sonata.android.viewmodel.likedCollectionIdForProvider
import dev.sonata.android.viewmodel.shouldSyncLikeToYtm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.nio.file.Files

class ProviderIsolationTest {

    private fun track(id: String, title: String = "Track", artist: String = "Artist") = AndroidTrack(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        durationSecs = 200uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun sourceTagsAndOriginClassifiersIsolateTidalQobuzExtensionAndYtm() {
        assertEquals("TDL", ScrobbleAndStatsTracker.inferSourceTag("tidal:track:123456"))
        assertEquals("QBZ", ScrobbleAndStatsTracker.inferSourceTag("qobuz:track:987654"))
        assertEquals("DZR", ScrobbleAndStatsTracker.inferSourceTag("deezer:track:3135556"))
        assertEquals("EXT", ScrobbleAndStatsTracker.inferSourceTag("ext:tidal-plugin:42"))
        assertEquals("YTM", ScrobbleAndStatsTracker.inferSourceTag("dQw4w9WgXcQ"))
        assertEquals("LOC", ScrobbleAndStatsTracker.inferSourceTag("local:/music/a.flac"))

        assertTrue(isTidalTrackId("tidal:track:123456"))
        assertTrue(isQobuzTrackId("qobuz:track:987654"))
        assertTrue(isDeezerTrackId("deezer:track:3135556"))
        assertTrue(isExtensionTrackId("ext:custom:1"))
        assertTrue(isYtmNativeTrackId("dQw4w9WgXcQ"))

        assertFalse(isYtmNativeTrackId("tidal:track:123456"))
        assertFalse(isYtmNativeTrackId("qobuz:track:987654"))
        assertFalse(isYtmNativeTrackId("deezer:track:3135556"))
        assertFalse(isYtmNativeTrackId("ext:custom:1"))
        assertFalse(isYtmNativeTrackId("local:/a.flac"))
        assertFalse(isYtmNativeTrackId("too_short"))
    }

    @Test
    fun ytmLikeSyncFirewallRejectsTidalQobuzExtensionsAndNonYtmActiveProvider() {
        assertTrue(shouldSyncLikeToYtm("dQw4w9WgXcQ", personalOnlyMode = false, activeProviderKey = "ytm"))
        assertFalse(shouldSyncLikeToYtm("dQw4w9WgXcQ", personalOnlyMode = false, activeProviderKey = "tidal"))
        assertFalse(shouldSyncLikeToYtm("dQw4w9WgXcQ", personalOnlyMode = false, activeProviderKey = "qobuz"))
        assertFalse(shouldSyncLikeToYtm("dQw4w9WgXcQ", personalOnlyMode = false, activeProviderKey = "deezer"))

        assertFalse(shouldSyncLikeToYtm("tidal:track:123456", personalOnlyMode = false, activeProviderKey = "ytm"))
        assertFalse(shouldSyncLikeToYtm("qobuz:track:987654", personalOnlyMode = false, activeProviderKey = "ytm"))
        assertFalse(shouldSyncLikeToYtm("deezer:track:3135556", personalOnlyMode = false, activeProviderKey = "ytm"))
        assertFalse(shouldSyncLikeToYtm("ext:my-ext:99", personalOnlyMode = false, activeProviderKey = "ytm"))
    }

    @Test
    fun homeAndArtistSwrCachePartitionsByActiveProvider() {
        val dir: File = Files.createTempDirectory("sonata_swr_isolation").toFile()
        try {
            val ytmShelf = AndroidHomeShelf("YTM Quick Picks", listOf(track("dQw4w9WgXcQ", "YTM Song")), emptyList())
            val tidalShelf = AndroidHomeShelf("Tidal My Mixes", listOf(track("tidal:track:111", "Tidal Song")), emptyList())
            val qobuzShelf = AndroidHomeShelf("Qobuz Hi-Res", listOf(track("qobuz:track:222", "Qobuz Song")), emptyList())
            val deezerShelf = AndroidHomeShelf("Deezer Flow", listOf(track("deezer:track:333", "Deezer Song")), emptyList())

            HomeFeedSwrCache.saveHomeExploreSwr(dir, true, "en", listOf(ytmShelf), emptyList(), emptyList(), emptyList(), "ytm")
            HomeFeedSwrCache.saveHomeExploreSwr(dir, true, "en", listOf(tidalShelf), emptyList(), emptyList(), emptyList(), "tidal")
            HomeFeedSwrCache.saveHomeExploreSwr(dir, true, "en", listOf(qobuzShelf), emptyList(), emptyList(), emptyList(), "qobuz")
            HomeFeedSwrCache.saveHomeExploreSwr(dir, true, "en", listOf(deezerShelf), emptyList(), emptyList(), emptyList(), "deezer")

            val loadedYtm = HomeFeedSwrCache.loadHomeExploreSwr(dir, true, "en", "ytm")
            val loadedTidal = HomeFeedSwrCache.loadHomeExploreSwr(dir, true, "en", "tidal")
            val loadedQobuz = HomeFeedSwrCache.loadHomeExploreSwr(dir, true, "en", "qobuz")
            val loadedDeezer = HomeFeedSwrCache.loadHomeExploreSwr(dir, true, "en", "deezer")

            assertNotNull(loadedYtm)
            assertNotNull(loadedTidal)
            assertNotNull(loadedQobuz)
            assertNotNull(loadedDeezer)
            assertEquals("YTM Quick Picks", loadedYtm!!.shelves.first().title)
            assertEquals("Tidal My Mixes", loadedTidal!!.shelves.first().title)
            assertEquals("Qobuz Hi-Res", loadedQobuz!!.shelves.first().title)
            assertEquals("Deezer Flow", loadedDeezer!!.shelves.first().title)

            val tidalArtist = AndroidArtistPage(
                id = "tidal:artist:777",
                channelId = "tidal:artist:777",
                isSubscribed = false,
                name = "Daft Punk",
                subtitle = "Tidal Artist",
                description = null,
                subscribers = null,
                monthlyListeners = null,
                thumbnailUrl = null,
                shufflePlaylistId = null,
                radioPlaylistId = "tidal:artist_radio:777",
                latestRelease = null,
                popularTracks = emptyList(),
                releases = emptyList(),
                relatedArtists = emptyList(),
            )
            HomeFeedSwrCache.saveArtistPageSwr(dir, tidalArtist, "Daft Punk", providerKey = "tidal")

            assertNotNull(HomeFeedSwrCache.loadArtistPageSwr(dir, "name:daft punk", providerKey = "tidal"))
            assertNull(HomeFeedSwrCache.loadArtistPageSwr(dir, "name:daft punk", providerKey = "ytm"))
            assertNull(HomeFeedSwrCache.loadArtistPageSwr(dir, "name:daft punk", providerKey = "qobuz"))
            assertNull(HomeFeedSwrCache.loadArtistPageSwr(dir, "name:daft punk", providerKey = "deezer"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun listeningHistoryStoragePartitionsPerProviderWithoutCrossContamination() {
        val prefs = InMemorySharedPrefs()
        val historyPrefs = InMemorySharedPrefs()
        val localPrefs = InMemorySharedPrefs()
        val storage = PlaylistStorageAndHistory(lazyOf(prefs), lazyOf(historyPrefs), lazyOf(localPrefs))

        val ytmTrack = track("dQw4w9WgXcQ", "YTM Track")
        val tidalTrack = track("tidal:track:111", "Tidal Track")
        val qobuzTrack = track("qobuz:track:222", "Qobuz Track")
        val deezerTrack = track("deezer:track:333", "Deezer Track")

        storage.saveLocalLastPlayedHistory(listOf(ytmTrack), signedIn = true, providerKey = "ytm")
        storage.saveLocalLastPlayedHistory(listOf(tidalTrack), signedIn = true, providerKey = "tidal")
        storage.saveLocalLastPlayedHistory(listOf(qobuzTrack), signedIn = true, providerKey = "qobuz")
        storage.saveLocalLastPlayedHistory(listOf(deezerTrack), signedIn = true, providerKey = "deezer")

        assertEquals(listOf("dQw4w9WgXcQ"), storage.loadLocalLastPlayedHistory(true, "ytm").map { it.id })
        assertEquals(listOf("tidal:track:111"), storage.loadLocalLastPlayedHistory(true, "tidal").map { it.id })
        assertEquals(listOf("qobuz:track:222"), storage.loadLocalLastPlayedHistory(true, "qobuz").map { it.id })
        assertEquals(listOf("deezer:track:333"), storage.loadLocalLastPlayedHistory(true, "deezer").map { it.id })

        storage.clearAccountLastPlayedHistory("tidal")
        assertTrue(storage.loadLocalLastPlayedHistory(true, "tidal").isEmpty())
        assertEquals(listOf("dQw4w9WgXcQ"), storage.loadLocalLastPlayedHistory(true, "ytm").map { it.id })
        assertEquals(listOf("qobuz:track:222"), storage.loadLocalLastPlayedHistory(true, "qobuz").map { it.id })
        assertEquals(listOf("deezer:track:333"), storage.loadLocalLastPlayedHistory(true, "deezer").map { it.id })
    }

    @Test
    fun ytmPlaylistsAndPinsAreBlockedWhenDeezerIsActive() {
        assertFalse(belongsToActiveProviderOrPersonal("VLLM", "deezer"))
        assertFalse(belongsToActiveProviderOrPersonal("LM", "deezer"))
        assertFalse(belongsToActiveProviderOrPersonal("VLPL1234567890", "deezer"))
        assertFalse(belongsToActiveProviderOrPersonal("PLabcdef123456", "deezer"))
        assertFalse(belongsToActiveProviderOrPersonal("MPREb_123456", "deezer"))

        assertTrue(belongsToActiveProviderOrPersonal("deezer:liked", "deezer"))
        assertTrue(belongsToActiveProviderOrPersonal("deezer:playlist:98765", "deezer"))
        assertTrue(belongsToActiveProviderOrPersonal("deezer:album:54321", "deezer"))
        assertTrue(belongsToActiveProviderOrPersonal("deezer:artist:1122", "deezer"))

        assertTrue(belongsToActiveProviderOrPersonal(SonataViewModel.DOWNLOADS_PLAYLIST_ID, "deezer"))
        assertTrue(belongsToActiveProviderOrPersonal("personal:my_mix", "deezer"))
        assertTrue(belongsToActiveProviderOrPersonal("local:folder_1", "deezer"))
        assertTrue(belongsToActiveProviderOrPersonal("jellyfin:srv1:pl1", "deezer"))
    }

    @Test
    fun crossProviderIsolationAcrossAllCatalogProviders() {
        assertFalse(belongsToActiveProviderOrPersonal("deezer:playlist:1", "ytm"))
        assertFalse(belongsToActiveProviderOrPersonal("tidal:playlist:1", "deezer"))
        assertFalse(belongsToActiveProviderOrPersonal("qobuz:playlist:1", "tidal"))
        assertTrue(belongsToActiveProviderOrPersonal("VLPL123456", "ytm"))
        assertTrue(belongsToActiveProviderOrPersonal("tidal:liked", "tidal"))
        assertTrue(belongsToActiveProviderOrPersonal("qobuz:liked", "qobuz"))
    }

    @Test
    fun likedCollectionIdsRecognizedForAllProviders() {
        assertEquals("VLLM", likedCollectionIdForProvider("ytm"))
        assertEquals("deezer:liked", likedCollectionIdForProvider("deezer"))
        assertEquals("tidal:liked", likedCollectionIdForProvider("tidal"))
        assertEquals("qobuz:liked", likedCollectionIdForProvider("qobuz"))

        assertTrue(isAnyLikedCollectionId("VLLM"))
        assertTrue(isAnyLikedCollectionId("LM"))
        assertTrue(isAnyLikedCollectionId("deezer:liked"))
        assertTrue(isAnyLikedCollectionId("tidal:liked"))
        assertTrue(isAnyLikedCollectionId("qobuz:liked"))
        assertFalse(isAnyLikedCollectionId("deezer:playlist:123"))
    }

    @Test
    fun audioOutputClassifierReportsPublicTransportAndHardwareProfiles() {
        val a2dp = classifyActiveOutputDevice(
            listOf(
                RawOutputDevice(
                    type = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    productName = "Galaxy Buds3 Pro",
                    sampleRates = intArrayOf(48_000, 96_000),
                    encodings = intArrayOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED),
                ),
            ),
        )
        assertEquals(OutputDeviceKind.BLUETOOTH, a2dp.kind)
        assertEquals("Bluetooth A2DP", a2dp.transportLabel)
        assertEquals("A2DP (System BT Codec) · 24-bit · 96 kHz", a2dp.hardwareProfileLabel)

        val leAudio = classifyActiveOutputDevice(
            listOf(
                RawOutputDevice(
                    type = AudioDeviceInfo.TYPE_BLE_HEADSET,
                    productName = "Galaxy Buds3 Pro",
                    sampleRates = intArrayOf(48_000),
                    encodings = intArrayOf(AudioFormat.ENCODING_PCM_16BIT),
                ),
            ),
        )
        assertEquals("Bluetooth LE Audio (LC3)", leAudio.transportLabel)
        assertEquals("LC3 · 16-bit · 48 kHz", leAudio.hardwareProfileLabel)

        val usbDac = classifyActiveOutputDevice(
            listOf(
                RawOutputDevice(
                    type = AudioDeviceInfo.TYPE_USB_DEVICE,
                    productName = "FiiO KA13",
                    sampleRates = intArrayOf(44_100, 96_000, 192_000),
                    encodings = intArrayOf(AudioFormat.ENCODING_PCM_32BIT),
                ),
            ),
        )
        assertEquals(OutputDeviceKind.USB, usbDac.kind)
        assertEquals("USB Audio / DAC", usbDac.transportLabel)
        assertEquals("32-bit · 192 kHz", usbDac.hardwareProfileLabel)
    }

    @Test
    fun deletableAndEditablePlaylistOwnershipCoversDeezerTidalQobuzYtmPersonalAndLocal() {
        val owned = setOf(
            "deezer:playlist:998877",
            "tidal:playlist:uuid-1234",
            "qobuz:playlist:556677",
            "PLabcdef123456",
        )
        val savedExternal = setOf("deezer:playlist:111111", "PLexternal999")

        assertTrue(isDeletableUserPlaylist("deezer:playlist:998877", signedIn = true, owned, savedExternal))
        assertTrue(isEditableUserPlaylist("deezer:playlist:998877", signedIn = true, owned, savedExternal))
        assertTrue(isDeletableUserPlaylist("tidal:playlist:uuid-1234", signedIn = true, owned, savedExternal))
        assertTrue(isDeletableUserPlaylist("qobuz:playlist:556677", signedIn = true, owned, savedExternal))
        assertTrue(isDeletableUserPlaylist("VLPLabcdef123456", signedIn = true, owned, savedExternal))

        // Personal & local playlists are always deletable even when signed out
        assertTrue(isDeletableUserPlaylist("personal:mix_1", signedIn = false, emptySet(), emptySet()))
        assertTrue(isDeletableUserPlaylist("local:pl_1234", signedIn = false, emptySet(), emptySet()))

        // Liked playlists, albums, downloads, and saved external playlists must NEVER be deletable
        assertFalse(isDeletableUserPlaylist("deezer:liked", signedIn = true, owned, savedExternal))
        assertFalse(isDeletableUserPlaylist("tidal:liked", signedIn = true, owned, savedExternal))
        assertFalse(isDeletableUserPlaylist("qobuz:liked", signedIn = true, owned, savedExternal))
        assertFalse(isDeletableUserPlaylist("VLLM", signedIn = true, owned, savedExternal))
        assertFalse(isDeletableUserPlaylist("deezer:album:12345", signedIn = true, owned, savedExternal))
        assertFalse(isDeletableUserPlaylist("deezer:playlist:111111", signedIn = true, owned, savedExternal))
        assertFalse(isDeletableUserPlaylist(SonataViewModel.DOWNLOADS_PLAYLIST_ID, signedIn = true, owned, savedExternal))
    }

    @Test
    fun activeUserCounterDeduplicatesDeviceHashAndRespectsToggleAndCooldown() {
        val hashA1 = ActiveUserCounter.computeDeviceHash("a1b2c3d4e5f60718", "fallback-1")
        val hashA2 = ActiveUserCounter.computeDeviceHash("A1B2C3D4E5F60718", "fallback-2")
        val hashB = ActiveUserCounter.computeDeviceHash("9988776655443322", "fallback-1")
        assertEquals(64, hashA1.length)
        // Same physical device produces identical hash even if fallback UUID changes (reinstall)
        assertEquals(hashA1, hashA2)
        // Different devices produce distinct hashes
        assertFalse(hashA1 == hashB)
        // Known-bad emulator ANDROID_ID falls back cleanly to persisted UUID
        val badFallback = ActiveUserCounter.computeDeviceHash("9774d56d682e549c", "uuid-abc")
        val nullFallback = ActiveUserCounter.computeDeviceHash(null, "uuid-abc")
        assertEquals(badFallback, nullFallback)

        // Rate limiting & opt-out toggle
        val now = 1_800_000_000_000L
        assertFalse(ActiveUserCounter.shouldSendHeartbeat(enabled = false, lastHeartbeatAtMs = 0L, nowMs = now))
        assertTrue(ActiveUserCounter.shouldSendHeartbeat(enabled = true, lastHeartbeatAtMs = 0L, nowMs = now))
        assertFalse(ActiveUserCounter.shouldSendHeartbeat(enabled = true, lastHeartbeatAtMs = now - 60_000L, nowMs = now))
        assertTrue(
            ActiveUserCounter.shouldSendHeartbeat(
                enabled = true,
                lastHeartbeatAtMs = now - ActiveUserCounter.HEARTBEAT_INTERVAL_MS,
                nowMs = now,
            ),
        )
    }

    @Test
    fun settingsDefaultsEnableFullScreenCoversAnonymousCounterAndSanitizeSyncInterval() {
        val defaults = SonataSettingsState()
        assertTrue(defaults.fullScreenCoverArt)
        assertTrue(defaults.fullScreenDetailCover)
        assertFalse(defaults.autoUpgradeDownloadsToFlac)
        assertTrue(defaults.anonymousUsageStatsEnabled)
        assertEquals(6, defaults.smartSyncIntervalHours)
        assertEquals("lrcred", defaults.lyricsProviderOrder.first())

        assertEquals(1, sanitizeSmartSyncIntervalHours(0))
        assertEquals(3, sanitizeSmartSyncIntervalHours(3))
        assertEquals(12, sanitizeSmartSyncIntervalHours(11))
        assertEquals(24, sanitizeSmartSyncIntervalHours(48))
        assertEquals(12L * 60L * 60L * 1000L, SmartOfflineSyncScheduler.intervalMsForHours(12))
    }

    @Test
    fun saveableExternalCollectionAllowsAllFourProviderAlbumsAndRejectsBuiltIns() {
        assertTrue(dev.sonata.android.ui.components.isSaveableExternalCollection("deezer:album:302127", false))
        assertTrue(dev.sonata.android.ui.components.isSaveableExternalCollection("tidal:album:445566", false))
        assertTrue(dev.sonata.android.ui.components.isSaveableExternalCollection("qobuz:album:0886443927087", false))
        assertTrue(dev.sonata.android.ui.components.isSaveableExternalCollection("MPREb_12345", false))
        assertTrue(dev.sonata.android.ui.components.isSaveableExternalCollection("OLAK5uy_abcde", false))
        assertFalse(dev.sonata.android.ui.components.isSaveableExternalCollection("deezer:liked", false))
        assertFalse(dev.sonata.android.ui.components.isSaveableExternalCollection("deezer:flow", false))
        assertFalse(dev.sonata.android.ui.components.isSaveableExternalCollection("tidal:liked", false))
        assertFalse(dev.sonata.android.ui.components.isSaveableExternalCollection("qobuz:liked", false))
        assertFalse(dev.sonata.android.ui.components.isSaveableExternalCollection("personal:123", false))
    }

    @Test
    fun lyricsProviderPriorityDefaultsToLrcRedAndFallsBackInOrder() {
        val line = uniffi.sonata_android.AndroidLyricLine(
            timeSecs = 1.0,
            text = "Hello",
            words = emptyList(),
            isCounterVoice = false,
        )
        val lrcred = dev.sonata.android.viewmodel.LyricsProviderResult("lrcred", "lrc.red", listOf(line), true, false)
        val lrclib = dev.sonata.android.viewmodel.LyricsProviderResult("lrclib", "LRCLIB", listOf(line), true, false)
        val netease = dev.sonata.android.viewmodel.LyricsProviderResult("netease", "NetEase", listOf(line), true, false)
        val kugou = dev.sonata.android.viewmodel.LyricsProviderResult("kugou", "KuGou", listOf(line), true, false)

        // Default order puts lrc.red first even if NetEase and LRCLIB are also present.
        val pickedDefault = dev.sonata.android.viewmodel.selectLyricsProviderByOrder(
            listOf(lrclib, netease, lrcred, kugou),
            dev.sonata.android.data.SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER,
        )
        assertEquals("lrcred", pickedDefault?.providerId)

        // When lrc.red is unavailable for a track, falls back to the next provider in order (NetEase -> LRCLIB).
        val pickedFallback = dev.sonata.android.viewmodel.selectLyricsProviderByOrder(
            listOf(kugou, lrclib),
            dev.sonata.android.data.SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER,
        )
        assertEquals("lrclib", pickedFallback?.providerId)

        // Reordering KuGou to #1 immediately selects KuGou.
        val pickedReordered = dev.sonata.android.viewmodel.selectLyricsProviderByOrder(
            listOf(lrcred, lrclib, netease, kugou),
            listOf("kugou", "lrcred", "netease", "lrclib"),
        )
        assertEquals("kugou", pickedReordered?.providerId)
    }

    private class InMemorySharedPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }
    }
}
