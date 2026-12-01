package dev.sonata.android

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.sonata.android.connect.ConnectController
import dev.sonata.android.connect.ConnectSecretStore
import dev.sonata.android.connect.SonataConnectClient
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.LocalMusicScanner
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.isLocalTrackId
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.resolveLocalBitrateKbps
import dev.sonata.android.data.resolveYtmFallbackCoverUrl
import dev.sonata.android.ui.components.filterEditablePlaylistsForTargets
import dev.sonata.android.viewmodel.shouldCreatePersonalPlaylist
import dev.sonata.android.viewmodel.shouldSyncLikeToYtm
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import dev.sonata.android.ui.i18n.EnglishSourcesStrings
import dev.sonata.android.ui.i18n.RussianSourcesStrings
import dev.sonata.android.ui.i18n.TurkishSourcesStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSpeedTestReport
import uniffi.sonata_android.AndroidTrack
import java.util.Locale

class PersonalModeAndSourcesTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) removals.add(key) else pending[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) removals.add(key) else pending[key] = values.toSet()
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removals.add(key)
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class FakePreferencesContext : ContextWrapper(null) {
        private val stores = HashMap<String, InMemorySharedPreferences>()

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            stores.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }
    }

    @Test
    fun `personal only mode preserves jioSaavnEnabled and audio settings across ON and OFF toggles`() {
        val context = FakePreferencesContext()
        val prefs = SonataPreferences(context)

        // Default values
        assertFalse(prefs.personalOnlyMode.value)
        assertTrue(prefs.localMusicEnabled.value)
        assertFalse(prefs.attributePersonalToYtm.value)
        assertTrue(SonataPreferences.isStreamingEnabled(personalOnly = false))
        assertFalse(SonataPreferences.isStreamingEnabled(personalOnly = true))
        assertFalse(SonataPreferences.effectiveJioSaavnEnabled(personalOnly = true, jioSaavnEnabled = true))
        assertTrue(SonataPreferences.effectiveJioSaavnEnabled(personalOnly = false, jioSaavnEnabled = true))

        // Configure streaming & audio preferences before enabling Personal Only Mode
        prefs.setDiscordToken("super-secret-discord-token")
        prefs.update {
            it.copy(
                jioSaavnEnabled = true,
                audioQuality = AudioQualityTier.LOSSLESS,
                crossfadeEnabled = true,
                crossfadeSeconds = 7,
                playbackSpeed = 1.25f,
                eqEnabled = true,
                eqPreset = "Studio",
            )
        }
        prefs.setAttributePersonalToYtm(true)

        // Enable Personal Only Mode
        prefs.setPersonalOnlyMode(true)
        assertTrue(prefs.personalOnlyMode.value)
        assertTrue(prefs.state.value.personalOnlyMode)
        assertTrue("jioSaavnEnabled must remain preserved", prefs.state.value.jioSaavnEnabled)
        assertFalse("effective JioSaavn must pause while personalOnlyMode=true", prefs.state.value.effectiveJioSaavnEnabled())
        assertFalse(prefs.state.value.isStreamingEnabled())
        assertEquals(AudioQualityTier.LOSSLESS, prefs.state.value.audioQuality)
        assertTrue(prefs.state.value.crossfadeEnabled)
        assertEquals(7, prefs.state.value.crossfadeSeconds)
        assertEquals(1.25f, prefs.state.value.playbackSpeed, 0.001f)
        assertTrue(prefs.state.value.eqEnabled)
        assertEquals("Studio", prefs.state.value.eqPreset)
        assertTrue(prefs.attributePersonalToYtm.value)

        // Disable Personal Only Mode -> prior streaming & audio settings remain intact
        prefs.setPersonalOnlyMode(false)
        assertFalse(prefs.personalOnlyMode.value)
        assertTrue(prefs.state.value.jioSaavnEnabled)
        assertTrue(prefs.state.value.effectiveJioSaavnEnabled())
        assertTrue(prefs.state.value.isStreamingEnabled())
        assertEquals(AudioQualityTier.LOSSLESS, prefs.state.value.audioQuality)
        assertEquals("Studio", prefs.state.value.eqPreset)
        assertEquals("super-secret-discord-token", prefs.getDiscordToken())

        // Verify backup JSON includes new source preferences while excluding secrets
        prefs.setPersonalOnlyMode(true)
        prefs.setLocalMusicEnabled(false)
        val backup = prefs.exportBackupJson()
        val lowered = backup.lowercase(Locale.ROOT)
        assertTrue(backup.contains("\"personal_only_mode\": true"))
        assertTrue(backup.contains("\"local_music_enabled\": false"))
        assertTrue(backup.contains("\"attribute_personal_to_ytm\": true"))
        assertFalse(lowered.contains("super-secret-discord-token"))
        assertFalse(lowered.contains("cookie"))
        assertFalse(lowered.contains("token"))
        assertFalse(lowered.contains("secret"))

        // Verify importBackupJson restores source preferences cleanly
        val restoredPrefs = SonataPreferences(FakePreferencesContext())
        assertTrue(restoredPrefs.importBackupJson(backup))
        assertTrue(restoredPrefs.personalOnlyMode.value)
        assertFalse(restoredPrefs.localMusicEnabled.value)
        assertTrue(restoredPrefs.attributePersonalToYtm.value)
        assertTrue(restoredPrefs.state.value.jioSaavnEnabled)
    }

    @Test
    fun `isPersonalTrackId classifies local and self-hosted prefixes accurately`() {
        assertTrue(isPersonalTrackId("local:42"))
        assertTrue(isPersonalTrackId("LOCAL:1001"))
        assertTrue(isPersonalTrackId("jellyfin:srv-1:item-99"))
        assertTrue(isPersonalTrackId("subsonic:nav-1:trk-5"))
        assertTrue(isPersonalTrackId("smb:nas:/Music/track.flac"))
        assertTrue(isPersonalTrackId("webdav:cloud:/Audio/song.opus"))
        assertTrue(isPersonalTrackId("  smb:share/song.mp3  "))

        assertFalse(isPersonalTrackId("dQw4w9WgXcQ"))
        assertFalse(isPersonalTrackId("jiosaavn:xyz123"))
        assertFalse(isPersonalTrackId(""))
        assertFalse(isPersonalTrackId("   "))
        assertFalse(isPersonalTrackId("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
    }

    @Test
    fun `sourcesStrings are complete and localized across English, Turkish, and Russian`() {
        val en = sourcesStrings(AppLanguage.ENGLISH)
        val tr = sourcesStrings(AppLanguage.TURKISH)
        val ru = sourcesStrings(AppLanguage.RUSSIAN)

        assertEquals(EnglishSourcesStrings, en)
        assertEquals(TurkishSourcesStrings, tr)
        assertEquals(RussianSourcesStrings, ru)
        assertEquals(tr, sourcesStrings(AppLanguage.SYSTEM, Locale("tr", "TR")))
        assertEquals(ru, sourcesStrings(AppLanguage.SYSTEM, Locale("ru", "RU")))
        assertEquals(en, sourcesStrings(AppLanguage.SYSTEM, Locale.US))

        assertEquals("Sources", en.sourcesTitle)
        assertEquals("Kaynaklar", tr.sourcesTitle)
        assertEquals("Modules", en.modulesTitle)
        assertEquals("Modüller", tr.modulesTitle)
        assertEquals("Personal Only Mode", en.personalOnlyModeTitle)
        assertEquals("Yalnızca Kişisel Mod", tr.personalOnlyModeTitle)
        assertEquals("Speed Test", en.speedTest)
        assertEquals("Hız Testi", tr.speedTest)

        listOf(en, tr, ru).forEach { s ->
            assertTrue(s.sourcesTitle.isNotBlank())
            assertTrue(s.sourcesSubtitle.isNotBlank())
            assertTrue(s.modulesTitle.isNotBlank())
            assertTrue(s.modulesSubtitle.isNotBlank())
            assertTrue(s.jioSaavnModuleTitle.isNotBlank())
            assertTrue(s.jioSaavnModuleDescription.isNotBlank())
            assertTrue(s.jioSaavnPausedByPersonalMode.isNotBlank())
            assertTrue(s.personalOnlyModeTitle.isNotBlank())
            assertTrue(s.personalOnlyModeDescription.isNotBlank())
            assertTrue(s.personalOnlyModeBadge.isNotBlank())
            assertTrue(s.localMusicTitle.isNotBlank())
            assertTrue(s.localMusicDescription.isNotBlank())
            assertTrue(s.localMusicPermissionTitle.isNotBlank())
            assertTrue(s.localMusicPermissionSubtitle.isNotBlank())
            assertTrue(s.grantPermission.isNotBlank())
            assertTrue(s.rescanLocalMusic.isNotBlank())
            assertTrue(s.localTracksTab.isNotBlank())
            assertTrue(s.localAlbumsTab.isNotBlank())
            assertTrue(s.localFoldersTab.isNotBlank())
            assertTrue(s.localTracksCount(5).contains("5"))
            assertTrue(s.emptyLocalMusic.isNotBlank())
            assertTrue(s.selfHostedServersTitle.isNotBlank())
            assertTrue(s.selfHostedServersDescription.isNotBlank())
            assertEquals("Jellyfin", s.protocolJellyfin)
            assertEquals("Subsonic", s.protocolSubsonic)
            assertEquals("SMB", s.protocolSmb)
            assertEquals("WebDAV", s.protocolWebDav)
            assertTrue(s.smbShareLabel.isNotBlank())
            assertTrue(s.smbDomainLabel.isNotBlank())
            assertTrue(s.statusAlive.isNotBlank())
            assertTrue(s.statusOnline.isNotBlank())
            assertTrue(s.statusOffline.isNotBlank())
            assertTrue(s.statusChecking.isNotBlank())
            assertTrue(s.checkHealth.isNotBlank())
            assertTrue(s.speedTest.isNotBlank())
            assertTrue(s.runningSpeedTest.isNotBlank())
            assertTrue(s.latencyMs(42).contains("42"))
            assertTrue(s.throughputMbps(125.4).contains("125.4"))
            assertTrue(s.speedTestResult(18, 92.5).contains("18"))
            assertTrue(s.speedTestResult(18, null).contains("18"))
            assertTrue(s.personalPlaylistsTitle.isNotBlank())
            assertTrue(s.addPersonalPlaylist.isNotBlank())
            assertTrue(s.removePersonalPlaylist.isNotBlank())
            assertTrue(s.addToPersonalPlaylist.isNotBlank())
            assertTrue(s.removeFromPersonalPlaylist.isNotBlank())
            assertTrue(s.personalPlaylistCreated("Mix").contains("Mix"))
            assertTrue(s.personalPlaylistRemoved("Mix").contains("Mix"))
            assertTrue(s.tabAll.isNotBlank())
            assertEquals("YouTube", s.tabYouTube)
            assertTrue(s.tabLocal.isNotBlank())
            assertEquals("Jellyfin", s.tabJellyfin)
            assertEquals("Subsonic", s.tabSubsonic)
            assertEquals("SMB", s.tabSmb)
            assertEquals("WebDAV", s.tabWebDav)
            assertTrue(s.attributePersonalToYtmTitle.isNotBlank())
            assertTrue(s.attributePersonalToYtmDescription.isNotBlank())
        }

        assertFalse(en.sourcesTitle == tr.sourcesTitle)
        assertFalse(en.sourcesTitle == ru.sourcesTitle)
        assertFalse(tr.sourcesTitle == ru.sourcesTitle)
        assertFalse(en.tabLocal == tr.tabLocal)
        assertFalse(en.tabLocal == ru.tabLocal)
    }

    @Test
    fun `local bitrate helper math and scanner grouping behave accurately`() {
        // Prefers positive MediaStore bitrate (bps -> kbps)
        assertEquals(320, resolveLocalBitrateKbps(mediaStoreBitrateBps = 320_000, fileSizeBytes = 10_000_000L, durationMs = 200_000L))
        // Falls back to exact (size * 8) / durationMs when MediaStore omits bitrate (0 or -1)
        assertEquals(880, resolveLocalBitrateKbps(mediaStoreBitrateBps = 0, fileSizeBytes = 44_000_000L, durationMs = 400_000L))
        assertEquals(1411, resolveLocalBitrateKbps(mediaStoreBitrateBps = -1, fileSizeBytes = 35_280_000L, durationMs = 200_000L))
        // Zero/invalid size or duration returns 0 safely
        assertEquals(0, resolveLocalBitrateKbps(mediaStoreBitrateBps = 0, fileSizeBytes = 0L, durationMs = 200_000L))
        assertEquals(0, resolveLocalBitrateKbps(mediaStoreBitrateBps = 0, fileSizeBytes = 10_000_000L, durationMs = 0L))

        // Permission selector by Android SDK level
        assertEquals(Manifest.permission.READ_MEDIA_AUDIO, LocalMusicScanner.requiredReadAudioPermission(33))
        assertEquals(Manifest.permission.READ_MEDIA_AUDIO, LocalMusicScanner.requiredReadAudioPermission(35))
        assertEquals(Manifest.permission.READ_EXTERNAL_STORAGE, LocalMusicScanner.requiredReadAudioPermission(32))
        assertEquals(Manifest.permission.READ_EXTERNAL_STORAGE, LocalMusicScanner.requiredReadAudioPermission(31))

        // URI, folder, and grouping helpers
        assertEquals("local:77", LocalMusicScanner.buildLocalTrackId(77L))
        assertEquals("content://media/external/audio/albumart/99", LocalMusicScanner.buildLocalAlbumArtUri(99L))
        assertNull(LocalMusicScanner.buildLocalAlbumArtUri(0L))
        assertEquals("Lossless", LocalMusicScanner.extractFolderName(null, "Music/Lossless/"))
        assertEquals("Favorites", LocalMusicScanner.extractFolderName("Favorites", "Music/Lossless/"))

        val t1 = LocalAudioTrack(
            mediaId = 10L,
            id = LocalMusicScanner.buildLocalTrackId(10L),
            title = "Second Song",
            artist = "Artist A",
            album = "Album One",
            albumId = 500L,
            contentUri = "content://media/external/audio/media/10",
            albumArtUri = LocalMusicScanner.buildLocalAlbumArtUri(500L),
            durationMs = 180_000L,
            fileSizeBytes = 19_800_000L,
            bitrateKbps = resolveLocalBitrateKbps(0, 19_800_000L, 180_000L),
            folderName = "Lossless",
            relativePath = "Music/Lossless/",
            mimeType = "audio/flac",
            trackNumber = 2,
        )
        val t2 = LocalAudioTrack(
            mediaId = 11L,
            id = LocalMusicScanner.buildLocalTrackId(11L),
            title = "First Song",
            artist = "Artist A",
            album = "Album One",
            albumId = 500L,
            contentUri = "content://media/external/audio/media/11",
            albumArtUri = LocalMusicScanner.buildLocalAlbumArtUri(500L),
            durationMs = 120_000L,
            fileSizeBytes = 13_200_000L,
            bitrateKbps = resolveLocalBitrateKbps(0, 13_200_000L, 120_000L),
            folderName = "Lossless",
            relativePath = "Music/Lossless/",
            mimeType = "audio/flac",
            trackNumber = 1,
        )

        val lib = LocalMusicScanner.groupLocalMusicLibrary(listOf(t1, t2))
        assertEquals(2, lib.tracks.size)
        assertEquals(1, lib.albums.size)
        assertEquals(1, lib.folders.size)
        assertEquals(listOf(11L, 10L), lib.albums.first().tracks.map { it.mediaId })
        assertEquals(300_000L, lib.albums.first().totalDurationMs)
        assertEquals("Lossless", lib.folders.first().folderName)

        val androidTrack = t2.toAndroidTrack()
        assertEquals("local:11", androidTrack.id)
        assertEquals(120uL, androidTrack.durationSecs)
        assertNotNull(androidTrack.thumbnailUrl)
        assertEquals("local:album:500", androidTrack.albumId)

        // Missing permission / fake context scan returns empty cleanly without throwing
        val emptyResult = LocalMusicScanner.scan(FakePreferencesContext())
        assertFalse(emptyResult.permissionGranted)
        assertTrue(emptyResult.tracks.isEmpty())
    }

    @Test
    fun `personal playlists isolate local and server FLAC tracks from YTM playlists`() = runTest {
        val gateway = FakeSonataEngineGateway()
        val created = gateway.createPersonalPlaylist("Lossless Favorites")
        assertTrue(created.id.startsWith("personal:"))
        assertEquals("Lossless Favorites", created.name)

        val localFlac = AndroidTrack(
            id = "local:42",
            title = "Midnight FLAC",
            artist = "Artist One",
            album = "Studio Master",
            durationSecs = 215uL,
            thumbnailUrl = null,
            liked = false,
            albumId = null,
            isExplicit = false,
        )
        val smbTrack = AndroidTrack(
            id = "smb:nas1:/Music/track.flac",
            title = "SMB Track",
            artist = "Artist Two",
            album = "NAS Archive",
            durationSecs = 180uL,
            thumbnailUrl = null,
            liked = false,
            albumId = null,
            isExplicit = false,
        )
        val ytmTrack = AndroidTrack(
            id = "dQw4w9WgXcQ",
            title = "Streaming Track",
            artist = "Artist Three",
            album = "Streaming Album",
            durationSecs = 200uL,
            thumbnailUrl = null,
            liked = false,
            albumId = null,
            isExplicit = false,
        )

        val updated = gateway.addTrackToPersonalPlaylist(created.id, localFlac)
        assertEquals(1, updated.tracks.size)
        val afterSecond = gateway.addTrackToPersonalPlaylist(created.id, smbTrack)
        assertEquals(2, afterSecond.tracks.size)
        val renamed = gateway.renamePersonalPlaylist(created.id, "Personal HiFi")
        assertEquals("Personal HiFi", renamed.name)

        val listed = gateway.listPersonalPlaylists()
        assertEquals(1, listed.size)
        assertEquals("Personal HiFi", listed.first().name)

        // Personal/FLAC/local/server tracks must ONLY see personal: playlists (never YTM PL... playlists)
        val allPlaylists = listOf(
            AndroidPlaylist(id = "PL_ytm_1", name = "YTM Mix", thumbnailUrl = null, isOwned = true),
            AndroidPlaylist(id = created.id, name = "Personal HiFi", thumbnailUrl = null, isOwned = true),
            AndroidPlaylist(id = SonataViewModel.DOWNLOADS_PLAYLIST_ID, name = "Downloads", thumbnailUrl = null, isOwned = true),
        )
        val personalTargetsOnly = filterEditablePlaylistsForTargets(
            playlists = allPlaylists,
            targets = listOf(localFlac, smbTrack),
        )
        assertEquals(listOf(created.id), personalTargetsOnly.map { it.id })

        // Mixed queue containing a personal track also restricts to personal playlists only
        val mixedTargets = filterEditablePlaylistsForTargets(
            playlists = allPlaylists,
            targets = listOf(ytmTrack, smbTrack),
        )
        assertEquals(listOf(created.id), mixedTargets.map { it.id })

        // Pure YTM track can target both YTM and personal playlists
        val ytmOnlyTargets = filterEditablePlaylistsForTargets(
            playlists = allPlaylists,
            targets = listOf(ytmTrack),
        )
        assertEquals(listOf("PL_ytm_1", created.id), ytmOnlyTargets.map { it.id })

        // Verify zero YTM playlist mutations occurred during personal playlist flow
        assertTrue(gateway.ytmPlaylistCreatesLog.isEmpty())
        assertTrue(gateway.ytmPlaylistAddsLog.isEmpty())

        val afterRemove = gateway.removeTrackFromPersonalPlaylist(created.id, localFlac.id)
        assertEquals(listOf(smbTrack.id), afterRemove.tracks.map { it.id })
        gateway.deletePersonalPlaylist(created.id)
        assertTrue(gateway.listPersonalPlaylists().isEmpty())
    }

    @Test
    fun `server health probe, SMB fields, and speed test Mbps report accurately`() = runTest {
        val gateway = FakeSonataEngineGateway()
        val smbProfile = AndroidServerProfile(
            id = "srv-smb-1",
            name = "Home NAS",
            kind = AndroidServerKind.SMB,
            baseUrl = "smb://192.168.1.50",
            enabled = true,
            username = "nasuser",
            password = "secret",
            apiKey = null,
            accessToken = null,
            userId = null,
            bearerToken = null,
            libraryIds = emptyList(),
            share = "music",
            domain = "WORKGROUP",
            localMountPath = null,
        )
        gateway.fakeServers.add(smbProfile)

        gateway.serverHealthHandler = { srvId ->
            assertEquals("srv-smb-1", srvId)
            AndroidServerHealthReport(alive = true, latencyMs = 14uL, message = "Reachable")
        }
        gateway.serverSpeedTestHandler = { srvId ->
            assertEquals("srv-smb-1", srvId)
            AndroidServerSpeedTestReport(
                alive = true,
                latencyMs = 14uL,
                downloadMbps = 184.5,
                bytesTested = 2_097_152uL,
                sampleNote = "FLAC sample",
            )
        }

        val health = gateway.probeServerHealth(smbProfile.id)
        assertTrue(health.alive)
        assertEquals(14uL, health.latencyMs)

        val speed = gateway.runServerSpeedTest(smbProfile.id)
        assertTrue(speed.alive)
        assertEquals(184.5, speed.downloadMbps ?: 0.0, 0.01)
        assertEquals(2_097_152uL, speed.bytesTested)

        assertEquals("Local Music", PlaybackService.resolvePipelineSourceLabel("local:42", "content://media/external/audio/media/42"))
        assertEquals("SMB", PlaybackService.resolvePipelineSourceLabel("smb:srv-smb-1:/a.flac", "https://127.0.0.1:8080/a.flac"))
    }

    @Test
    fun `library source tabs filter tracks and playlists dynamically by personal mode and server kinds`() {
        val servers = listOf(
            AndroidServerProfile(id = "1", name = "JF", kind = AndroidServerKind.JELLYFIN, baseUrl = "https://jf", enabled = true, username = null, password = null, apiKey = null, accessToken = null, userId = null, bearerToken = null, libraryIds = emptyList()),
            AndroidServerProfile(id = "2", name = "Sub", kind = AndroidServerKind.SUBSONIC, baseUrl = "https://sub", enabled = true, username = null, password = null, apiKey = null, accessToken = null, userId = null, bearerToken = null, libraryIds = emptyList()),
            AndroidServerProfile(id = "3", name = "NAS", kind = AndroidServerKind.SMB, baseUrl = "smb://nas", enabled = true, username = null, password = null, apiKey = null, accessToken = null, userId = null, bearerToken = null, libraryIds = emptyList(), share = "audio"),
            AndroidServerProfile(id = "4", name = "DAV", kind = AndroidServerKind.WEB_DAV, baseUrl = "https://dav", enabled = false, username = null, password = null, apiKey = null, accessToken = null, userId = null, bearerToken = null, libraryIds = emptyList()),
        )

        val onlineTabs = buildVisibleLibrarySourceTabs(
            personalOnlyMode = false,
            localMusicEnabled = true,
            servers = servers,
        )
        assertEquals(
            listOf(
                LibrarySourceTab.ALL,
                LibrarySourceTab.YOUTUBE,
                LibrarySourceTab.LOCAL,
                LibrarySourceTab.JELLYFIN,
                LibrarySourceTab.SUBSONIC,
                LibrarySourceTab.SMB,
            ),
            onlineTabs,
        )

        val personalTabs = buildVisibleLibrarySourceTabs(
            personalOnlyMode = true,
            localMusicEnabled = true,
            servers = servers,
        )
        assertFalse(LibrarySourceTab.YOUTUBE in personalTabs)
        assertTrue(LibrarySourceTab.LOCAL in personalTabs)
        assertTrue(LibrarySourceTab.SMB in personalTabs)
        assertFalse(LibrarySourceTab.WEB_DAV in personalTabs)

        val tracks = listOf(
            AndroidTrack("yt123", "YT", "Artist", "", null, null, false, null, false),
            AndroidTrack("local:1", "Loc", "Artist", "", null, null, false, null, false),
            AndroidTrack("jellyfin:s1:t1", "JF", "Artist", "", null, null, false, null, false),
            AndroidTrack("smb:s3:t1", "SMB", "Artist", "", null, null, false, null, false),
        )
        assertEquals(listOf("yt123"), filterTracksForSourceTab(LibrarySourceTab.YOUTUBE, tracks, personalOnlyMode = false).map { it.id })
        assertEquals(listOf("local:1"), filterTracksForSourceTab(LibrarySourceTab.LOCAL, tracks, personalOnlyMode = true).map { it.id })
        assertEquals(listOf("smb:s3:t1"), filterTracksForSourceTab(LibrarySourceTab.SMB, tracks, personalOnlyMode = true).map { it.id })
        assertEquals(
            listOf("local:1", "jellyfin:s1:t1", "smb:s3:t1"),
            filterTracksForSourceTab(LibrarySourceTab.ALL, tracks, personalOnlyMode = true).map { it.id },
        )

        val playlists = listOf(
            AndroidPlaylist("PL_ytm", "YTM", null, true),
            AndroidPlaylist("personal:p1", "Personal", null, true),
            AndroidPlaylist("jellyfin:p2", "JF Pl", null, false),
            AndroidPlaylist(SonataViewModel.DOWNLOADS_PLAYLIST_ID, "Downloads", null, true),
        )
        assertEquals(
            listOf("personal:p1", "jellyfin:p2", SonataViewModel.DOWNLOADS_PLAYLIST_ID),
            filterPlaylistsForSourceTab(LibrarySourceTab.ALL, playlists, personalOnlyMode = true).map { it.id },
        )
        assertEquals(
            listOf("personal:p1", SonataViewModel.DOWNLOADS_PLAYLIST_ID),
            filterPlaylistsForSourceTab(LibrarySourceTab.LOCAL, playlists, personalOnlyMode = false).map { it.id },
        )
    }

    @Test
    fun `optional YTM attribution runs only when signed in, opted in, online, and playing personal tracks`() = runTest {
        assertTrue(
            SonataViewModel.shouldAttributePersonalPlay(
                personalOnlyMode = false,
                attributePersonalToYtm = true,
                signedIn = true,
                trackId = "local:123",
            ),
        )
        assertTrue(
            SonataViewModel.shouldAttributePersonalPlay(
                personalOnlyMode = false,
                attributePersonalToYtm = true,
                signedIn = true,
                trackId = "smb:nas:/song.flac",
            ),
        )
        assertFalse(
            SonataViewModel.shouldAttributePersonalPlay(
                personalOnlyMode = true,
                attributePersonalToYtm = true,
                signedIn = true,
                trackId = "local:123",
            ),
        )
        assertFalse(
            SonataViewModel.shouldAttributePersonalPlay(
                personalOnlyMode = false,
                attributePersonalToYtm = false,
                signedIn = true,
                trackId = "local:123",
            ),
        )
        assertFalse(
            SonataViewModel.shouldAttributePersonalPlay(
                personalOnlyMode = false,
                attributePersonalToYtm = true,
                signedIn = false,
                trackId = "local:123",
            ),
        )
        assertFalse(
            SonataViewModel.shouldAttributePersonalPlay(
                personalOnlyMode = false,
                attributePersonalToYtm = true,
                signedIn = true,
                trackId = "dQw4w9WgXcQ",
            ),
        )

        val gateway = FakeSonataEngineGateway()
        gateway.attributePersonalTrackHandler = { tr -> "matched_${tr.id}" }
        val matchId = gateway.attributePersonalTrackToYtm(
            AndroidTrack("local:123", "Song", "Artist", "Album", 180uL, null, false, null, false),
        )
        assertEquals("matched_local:123", matchId)
        assertEquals(listOf("local:123"), gateway.ytmAttributionLog.map { it.id })
    }

    @Test
    fun `private local, server, and personal IDs never leak to YTM cover URLs or like sync`() {
        val privateBlockedIds = listOf(
            "",
            "   ",
            "local:42",
            "LOCAL:99",
            "local:album:500",
            "jellyfin:srv1:item1",
            "subsonic:srv2:item2",
            "smb:nas:/Music/track.flac",
            "webdav:cloud:/Audio/song.opus",
            "personal:p1",
        )
        privateBlockedIds.forEach { id ->
            assertNull("Expected null fallback cover for '$id'", resolveYtmFallbackCoverUrl(id, personalOnlyMode = false))
            assertFalse("Expected YTM like sync blocked for '$id'", shouldSyncLikeToYtm(id, personalOnlyMode = false))
        }
        // JioSaavn IDs must never build i.ytimg.com/<raw-id> cover URLs, and must block YTM sync under Personal Only Mode.
        assertNull(resolveYtmFallbackCoverUrl("jiosaavn:xyz123", personalOnlyMode = false))
        assertTrue(shouldSyncLikeToYtm("jiosaavn:xyz123", personalOnlyMode = false))
        assertFalse(shouldSyncLikeToYtm("jiosaavn:xyz123", personalOnlyMode = true))

        // Valid YTM video ID works online, but is blocked under Personal Only Mode
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            resolveYtmFallbackCoverUrl("dQw4w9WgXcQ", personalOnlyMode = false),
        )
        assertNull(resolveYtmFallbackCoverUrl("dQw4w9WgXcQ", personalOnlyMode = true))
        assertTrue(shouldSyncLikeToYtm("dQw4w9WgXcQ", personalOnlyMode = false))
        assertFalse(shouldSyncLikeToYtm("dQw4w9WgXcQ", personalOnlyMode = true))

        assertTrue(isLocalTrackId("local:42"))
        assertTrue(isLocalTrackId("LOCAL:album:12"))
        assertFalse(isLocalTrackId("smb:nas:/a.flac"))
        assertFalse(isLocalTrackId("dQw4w9WgXcQ"))

        val dm = SonataDownloadManager(FakePreferencesContext())
        assertNull(dm.resolveCoverUrl("smb:nas:/Music/a.flac", null))
        assertNull(dm.resolveCoverUrl("jellyfin:srv:1", ""))
        assertNull(dm.resolveCoverUrl("local:12", null))
        assertEquals("https://example.com/art.jpg", dm.resolveCoverUrl("smb:nas:/a.flac", "https://example.com/art.jpg"))
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", dm.resolveCoverUrl("dQw4w9WgXcQ", null))
    }

    @Test
    fun `createPersonalPlaylist forces personal playlist creation even when signed in`() {
        assertTrue(shouldCreatePersonalPlaylist(forcePersonal = true, hasPersonalTrack = false, signedIn = true))
        assertTrue(shouldCreatePersonalPlaylist(forcePersonal = false, hasPersonalTrack = true, signedIn = true))
        assertTrue(shouldCreatePersonalPlaylist(forcePersonal = false, hasPersonalTrack = false, signedIn = false))
        assertFalse(shouldCreatePersonalPlaylist(forcePersonal = false, hasPersonalTrack = false, signedIn = true))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `ConnectController defers secret store reads off caller thread during construction`() = runTest {
        var pairedIdsReadCount = 0
        val countingStore = object : ConnectSecretStore {
            override fun getSecret(deviceId: String): String? = null
            override fun saveSecret(deviceId: String, secret: String) = Unit
            override fun removeSecret(deviceId: String) = Unit
            override fun pairedDeviceIds(): Set<String> {
                pairedIdsReadCount++
                return setOf("desktop-1")
            }
        }
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val controller = ConnectController(
                client = SonataConnectClient(localDeviceIdProvider = { "android-1" }),
                secretStore = countingStore,
                scope = controllerScope,
                deviceNameProvider = { "Pixel 9" },
                ioDispatcher = testDispatcher,
            )
            // Constructor must not synchronously read SharedPreferences on caller thread
            assertEquals(0, pairedIdsReadCount)
            assertTrue(controller.state.value.pairedDeviceIds.isEmpty())

            advanceUntilIdle()
            assertEquals(1, pairedIdsReadCount)
            assertEquals(setOf("desktop-1"), controller.state.value.pairedDeviceIds)
            controller.close()
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `chunked download forwards extra headers and fails on 0-byte 2xx EOF instead of looping`() = runTest {
        val seenCustomHeader = AtomicReference<String?>(null)
        val returnEmptyBody = AtomicBoolean(false)
        val payload = "HelloChunkedAudio".toByteArray(StandardCharsets.UTF_8)

        val server = ServerSocket(0)
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    reader.readLine() // request line
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0 && line.substring(0, colon).trim().equals("X-Test-Header", ignoreCase = true)) {
                            seenCustomHeader.set(line.substring(colon + 1).trim())
                        }
                    }
                    val out = s.getOutputStream()
                    if (returnEmptyBody.get()) {
                        out.write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.flush()
                    } else {
                        out.write(
                            (
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Length: ${payload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.write(payload)
                        out.flush()
                    }
                }
            }
        }
        try {
            val dm = SonataDownloadManager(FakePreferencesContext())
            val url = "http://127.0.0.1:${server.localPort}/audio"
            val out = ByteArrayOutputStream()
            val written = dm.streamChunkedHttpRanges(
                streamUrl = url,
                parsedUri = null,
                knownTotal = payload.size.toLong(),
                chunkSize = 1024L,
                output = out,
                headers = mapOf("X-Test-Header" to "sonata-header-ok"),
                cancelFlag = AtomicBoolean(false),
                onProgress = { _, _ -> },
            )
            assertEquals(payload.size.toLong(), written)
            assertEquals("HelloChunkedAudio", out.toString("UTF-8"))
            assertEquals("sonata-header-ok", seenCustomHeader.get())

            returnEmptyBody.set(true)
            var threw = false
            try {
                dm.streamChunkedHttpRanges(
                    streamUrl = url,
                    parsedUri = null,
                    knownTotal = 100L,
                    chunkSize = 50L,
                    output = ByteArrayOutputStream(),
                    headers = emptyMap(),
                    cancelFlag = AtomicBoolean(false),
                    onProgress = { _, _ -> },
                )
            } catch (e: IOException) {
                threw = e.message?.contains("0-byte EOF") == true
            }
            assertTrue("Expected IOException on 0-byte 2xx EOF", threw)
        } finally {
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    @Test
    fun `streamChunkedHttpRanges rejects HTTP 200 and mismatched Content-Range when position is nonzero`() = runTest {
        val part1 = "ABCD".toByteArray(StandardCharsets.UTF_8)
        val part2 = "EFGH".toByteArray(StandardCharsets.UTF_8)
        val server = ServerSocket(0)
        val requestCount = AtomicInteger(0)
        val mismatchMode = AtomicBoolean(false)
        val serverThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    reader.readLine()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val idx = requestCount.getAndIncrement()
                    val out = s.getOutputStream()
                    if (idx == 0) {
                        out.write(
                            (
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes 0-3/8\r\n" +
                                    "Content-Length: ${part1.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.write(part1)
                    } else if (mismatchMode.get()) {
                        out.write(
                            (
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes 0-3/8\r\n" +
                                    "Content-Length: ${part2.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.write(part2)
                    } else {
                        out.write(
                            (
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${part1.size + part2.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray(StandardCharsets.US_ASCII),
                        )
                        out.write(part1 + part2)
                    }
                    out.flush()
                }
            }
        }
        try {
            val dm = SonataDownloadManager(FakePreferencesContext())
            val url = "http://127.0.0.1:${server.localPort}/audio"

            // Chunk 2 returning 200 OK must throw instead of appending full stream onto existing bytes.
            val out200 = ByteArrayOutputStream()
            var threw200 = false
            try {
                dm.streamChunkedHttpRanges(
                    streamUrl = url,
                    parsedUri = null,
                    knownTotal = 8L,
                    chunkSize = 4L,
                    output = out200,
                    headers = emptyMap(),
                    cancelFlag = AtomicBoolean(false),
                    onProgress = { _, _ -> },
                )
            } catch (e: IOException) {
                threw200 = e.message?.contains("Expected HTTP 206") == true
            }
            assertTrue("Expected IOException when non-zero range returns 200 OK", threw200)
            assertEquals("ABCD", out200.toString("UTF-8"))

            // Chunk 2 returning 206 with mismatched Content-Range start must also throw.
            requestCount.set(0)
            mismatchMode.set(true)
            val outMismatch = ByteArrayOutputStream()
            var threwMismatch = false
            try {
                dm.streamChunkedHttpRanges(
                    streamUrl = url,
                    parsedUri = null,
                    knownTotal = 8L,
                    chunkSize = 4L,
                    output = outMismatch,
                    headers = emptyMap(),
                    cancelFlag = AtomicBoolean(false),
                    onProgress = { _, _ -> },
                )
            } catch (e: IOException) {
                threwMismatch = e.message?.contains("Unexpected Content-Range start") == true
            }
            assertTrue("Expected IOException on mismatched Content-Range start", threwMismatch)
        } finally {
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    @Test
    fun `mergeDownloadedTrackRecord preserves companion offline video metadata on audio re-download`() {
        val dm = SonataDownloadManager(FakePreferencesContext())
        val existing = dev.sonata.android.data.DownloadedTrackRecord(
            videoId = "test-track-1",
            title = "Test Song",
            artist = "Test Artist",
            album = "Test Album",
            durationSecs = 180L,
            coverUrl = "https://example.com/c.jpg",
            localUri = "file:///data/old.m4a",
            fileSizeBytes = 1_000L,
            downloadedAtMs = 100L,
            codec = "AAC",
            localVideoUri = "file:///data/video.mp4",
            localVideoAudioUri = "file:///data/video_audio.m4a",
            videoQualityLabel = "720p",
            videoQualityHeight = 720,
            videoFileSizeBytes = 5_000L,
        )
        val incoming = existing.copy(
            localUri = "file:///data/new.opus",
            fileSizeBytes = 2_000L,
            downloadedAtMs = 200L,
            codec = "OPUS",
            localVideoUri = null,
            localVideoAudioUri = null,
            videoQualityLabel = null,
            videoQualityHeight = 0,
            videoFileSizeBytes = 0L,
        )
        val merged = dm.mergeDownloadedTrackRecord(existing, incoming)
        assertEquals("file:///data/new.opus", merged.localUri)
        assertEquals("file:///data/video.mp4", merged.localVideoUri)
        assertEquals("file:///data/video_audio.m4a", merged.localVideoAudioUri)
        assertEquals("720p", merged.videoQualityLabel)
        assertEquals(720, merged.videoQualityHeight)
        assertEquals(5_000L, merged.videoFileSizeBytes)
    }

    @Test
    fun `downloadTrack and downloadCompanionVideo release active slot on failure`() = runTest {
        val dm = SonataDownloadManager(FakePreferencesContext())
        val input = dev.sonata.android.data.DownloadedTrackInput(
            videoId = "test-track-slot-1",
            title = "Test Song",
            artist = "Test Artist",
        )
        val firstAudio = dm.downloadTrack(
            track = input,
            streamUrl = "ftp://invalid.local/test.mp3",
            exportToMusic = false,
        )
        assertTrue(firstAudio.isFailure)
        // Slot must be released so a subsequent attempt is not rejected as "already in progress".
        assertTrue(dm.tryAcquireDownloadSlot("audio:${input.videoId}"))
        dm.releaseDownloadSlot("audio:${input.videoId}")

        val firstVideo = dm.downloadCompanionVideo(
            track = input,
            videoUrl = "ftp://invalid.local/video.mp4",
            videoMimeHint = "video/mp4",
            audioUrl = null,
            qualityLabel = "720p",
            qualityHeight = 720,
        )
        assertTrue(firstVideo.isFailure)
        assertTrue(dm.tryAcquireDownloadSlot("video:${input.videoId}"))
        dm.releaseDownloadSlot("video:${input.videoId}")
    }
}
