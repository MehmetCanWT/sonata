package dev.sonata.android

import dev.sonata.android.data.MAX_PLAYLIST_IMPORT_BYTES
import dev.sonata.android.data.PlaylistImportTooLargeException
import dev.sonata.android.data.derivePlaylistFallbackName
import dev.sonata.android.data.readUtf8Bounded
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.data.sanitizePlaylistFilename
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.deduplicatePersonalPlaylistInternal
import dev.sonata.android.viewmodel.exportPlaylistContentInternal
import dev.sonata.android.viewmodel.importPersonalPlaylistContentInternal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidDeduplicateResult
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class PlaylistImportExportDedupTest {

    private fun testTrack(
        id: String,
        title: String = "Test Track $id",
        artist: String = "Test Artist",
        album: String = "Test Album",
        durationSecs: ULong? = 185uL,
    ) = AndroidTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationSecs = durationSecs,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    private fun mergeTestPlaylists(
        remote: List<AndroidPlaylist>,
        personal: List<AndroidPersonalPlaylist>,
    ): List<AndroidPlaylist> = personal.map { pl ->
        AndroidPlaylist(
            id = pl.id,
            name = pl.name,
            thumbnailUrl = pl.tracks.firstOrNull()?.thumbnailUrl,
            isOwned = true,
        )
    } + remote

    @Test
    fun `exportPlaylistContentInternal exports valid M3U8 and JSON and updates status`() = runTest {
        val gateway = FakePersonalStatsGateway()
        val libraryState = MutableStateFlow(LibraryUiState())
        val statusMessage = MutableStateFlow("")
        val tracks = listOf(
            testTrack(id = "test-track-1", title = "Test Song One", artist = "Test Artist A"),
            testTrack(id = "local:/music/test-track-2.flac", title = "Test Song Two", artist = "Test Artist B"),
        )
        var recordedM3u8Call: Pair<String, List<AndroidTrack>>? = null
        var recordedJsonCall: Pair<String, List<AndroidTrack>>? = null
        gateway.exportPlaylistM3u8Handler = { name, items ->
            recordedM3u8Call = name to items
            "#EXTM3U\n#PLAYLIST:$name\n#EXT-SONATA-ID:test-track-1\n"
        }
        gateway.exportPlaylistJsonHandler = { name, items ->
            recordedJsonCall = name to items
            """{"version":1,"name":"$name","tracks":[]}"""
        }

        val m3u8Res = exportPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            name = "Test Mix",
            tracks = tracks,
            format = "m3u8",
        )
        assertTrue(m3u8Res.isSuccess)
        assertEquals("Test Mix", recordedM3u8Call?.first)
        assertEquals(tracks, recordedM3u8Call?.second)
        assertTrue(m3u8Res.getOrThrow().startsWith("#EXTM3U"))
        assertEquals(EnglishSonataStrings.playlistExported("Test Mix", "M3U8"), statusMessage.value)
        assertEquals(statusMessage.value, libraryState.value.addToPlaylistStatus)

        val jsonRes = exportPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            name = "Test Mix",
            tracks = tracks,
            format = "json",
        )
        assertTrue(jsonRes.isSuccess)
        assertEquals("Test Mix", recordedJsonCall?.first)
        assertEquals(tracks, recordedJsonCall?.second)
        val parsed = JSONObject(jsonRes.getOrThrow())
        assertEquals(1, parsed.getInt("version"))
        assertEquals("Test Mix", parsed.getString("name"))
        assertEquals(EnglishSonataStrings.playlistExported("Test Mix", "JSON"), statusMessage.value)

        val invalidRes = exportPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            name = "Test Mix",
            tracks = tracks,
            format = "csv",
        )
        assertTrue(invalidRes.isFailure)
        assertEquals(EnglishSonataStrings.playlistExportFailed("csv"), statusMessage.value)
    }

    @Test
    fun `importPersonalPlaylistContentInternal imports M3U8 and JSON and refreshes personal playlists`() = runTest {
        val gateway = FakePersonalStatsGateway()
        val libraryState = MutableStateFlow(LibraryUiState())
        val statusMessage = MutableStateFlow("")
        var personalCache = emptyList<AndroidPersonalPlaylist>()

        val importedAlpha = AndroidPersonalPlaylist(
            id = "personal:pl_alpha",
            name = "Test M3U8 Import",
            tracks = listOf(testTrack(id = "test-track-alpha", title = "Test Track Alpha", artist = "Test Artist")),
            createdAtEpochSecs = 1uL,
            updatedAtEpochSecs = 1uL,
        )
        val importedBeta = AndroidPersonalPlaylist(
            id = "personal:pl_beta",
            name = "test-fallback-name",
            tracks = listOf(testTrack(id = "test-track-beta", title = "Test Track Beta")),
            createdAtEpochSecs = 2uL,
            updatedAtEpochSecs = 2uL,
        )
        gateway.importPersonalPlaylistHandler = { content, _ ->
            val next = if (content.startsWith("#EXTM3U")) importedAlpha else importedBeta
            gateway.personalPlaylists = gateway.personalPlaylists + next
            next
        }

        val m3u8Payload = "#EXTM3U\n#PLAYLIST:Test M3U8 Import\nhttps://music.youtube.com/watch?v=test-track-alpha"
        val m3u8Import = importPersonalPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            content = m3u8Payload,
            fallbackName = "fallback-m3u8",
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(m3u8Import.isSuccess)
        val importedM3u8 = m3u8Import.getOrThrow()
        assertEquals("Test M3U8 Import", importedM3u8.name)
        assertEquals(1, importedM3u8.tracks.size)
        assertEquals("test-track-alpha", importedM3u8.tracks.single().id)
        assertEquals(1, libraryState.value.personalPlaylists.size)
        assertEquals(1, personalCache.size)
        assertTrue(libraryState.value.playlists.any { it.id == importedM3u8.id })
        assertEquals(
            EnglishSonataStrings.playlistImported("Test M3U8 Import", 1),
            libraryState.value.addToPlaylistStatus,
        )

        val jsonImport = importPersonalPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            content = """{"version":1,"name":"","tracks":[]}""",
            fallbackName = "test-fallback-name",
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(jsonImport.isSuccess)
        assertEquals(2, libraryState.value.personalPlaylists.size)
    }

    @Test
    fun `importPersonalPlaylistContentInternal rejects blank and oversized payloads`() = runTest {
        val gateway = FakePersonalStatsGateway()
        val libraryState = MutableStateFlow(LibraryUiState())
        val statusMessage = MutableStateFlow("")
        var personalCache = emptyList<AndroidPersonalPlaylist>()

        val blankRes = importPersonalPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            content = "   \n  ",
            fallbackName = "Empty",
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(blankRes.isFailure)
        assertEquals(EnglishSonataStrings.playlistImportFailed(""), statusMessage.value)

        val oversized = "x".repeat(MAX_PLAYLIST_IMPORT_BYTES + 1)
        val oversizedRes = importPersonalPlaylistContentInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            statusMessage = statusMessage,
            content = oversized,
            fallbackName = "Oversized",
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(oversizedRes.isFailure)
        assertTrue(oversizedRes.exceptionOrNull() is PlaylistImportTooLargeException)
        assertEquals(EnglishSonataStrings.playlistImportTooLarge, statusMessage.value)
    }

    @Test
    fun `deduplicatePersonalPlaylistInternal removes duplicates and refreshes active detail`() = runTest {
        val gateway = FakePersonalStatsGateway()
        val t1 = testTrack(id = "test-track-1", title = "Test Anthem (Official Audio)", artist = "Test Artist")
        val t2SameTitle = testTrack(id = "test-track-2", title = "Test Anthem", artist = "Test Artist")
        val t3Unique = testTrack(id = "test-track-3", title = "Test Ballad", artist = "Test Artist")

        val playlistId = "personal:pl_dedup"
        val populated = AndroidPersonalPlaylist(playlistId, "Test Dedup List", listOf(t1, t1, t2SameTitle, t3Unique), 1uL, 1uL)
        val deduped = populated.copy(tracks = listOf(t1, t3Unique), updatedAtEpochSecs = 2uL)
        gateway.personalPlaylists = listOf(populated)
        var pass = 0
        gateway.deduplicatePersonalPlaylistHandler = { id ->
            assertEquals(playlistId, id)
            pass++
            gateway.personalPlaylists = listOf(deduped)
            if (pass == 1) AndroidDeduplicateResult(deduped, 2u) else AndroidDeduplicateResult(deduped, 0u)
        }

        var personalCache = listOf(populated)
        val libraryState = MutableStateFlow(
            LibraryUiState(
                personalPlaylists = personalCache,
                playlists = mergeTestPlaylists(emptyList(), personalCache),
            ),
        )
        val detailState = MutableStateFlow(
            CollectionDetailUiState(
                collectionBrowseId = playlistId,
                collectionTitle = populated.name,
                collectionTracks = populated.tracks,
            ),
        )
        val statusMessage = MutableStateFlow("")

        val dedupRes = deduplicatePersonalPlaylistInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            detailState = detailState,
            statusMessage = statusMessage,
            playlistId = playlistId,
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(dedupRes.isSuccess)
        val result = dedupRes.getOrThrow()
        assertEquals(2u, result.removedCount)
        assertEquals(listOf(t1, t3Unique), result.playlist.tracks)
        assertEquals(listOf(t1, t3Unique), detailState.value.collectionTracks)
        assertEquals(
            EnglishSonataStrings.offlinePlaylistSongsCount(2),
            detailState.value.collectionSubtitle,
        )
        assertEquals(EnglishSonataStrings.playlistDedupRemoved(2), statusMessage.value)

        val secondPass = deduplicatePersonalPlaylistInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            detailState = detailState,
            statusMessage = statusMessage,
            playlistId = playlistId,
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(secondPass.isSuccess)
        assertEquals(0u, secondPass.getOrThrow().removedCount)
        assertEquals(EnglishSonataStrings.playlistDedupNone, statusMessage.value)

        val nonPersonalRes = deduplicatePersonalPlaylistInternal(
            engine = gateway,
            strings = EnglishSonataStrings,
            libraryState = libraryState,
            detailState = detailState,
            statusMessage = statusMessage,
            playlistId = "PL_remote_1",
            currentPersonalCache = { personalCache },
            updatePersonalCache = { personalCache = it },
            mergePlaylists = ::mergeTestPlaylists,
        )
        assertTrue(nonPersonalRes.isFailure)
        assertEquals(EnglishSonataStrings.playlistDedupPersonalOnly, statusMessage.value)
    }

    @Test
    fun `bounded stream reader and filename helpers enforce limits and sanitize names`() {
        val smallBytes = "#EXTM3U\n".toByteArray(StandardCharsets.UTF_8)
        val okRes = readUtf8Bounded(ByteArrayInputStream(smallBytes), maxBytes = 64)
        assertTrue(okRes.isSuccess)
        assertEquals("#EXTM3U\n", okRes.getOrNull())

        val tooBigBytes = ByteArray(65) { 'a'.code.toByte() }
        val bigRes = readUtf8Bounded(ByteArrayInputStream(tooBigBytes), maxBytes = 64)
        assertTrue(bigRes.isFailure)
        assertTrue(bigRes.exceptionOrNull() is PlaylistImportTooLargeException)

        assertEquals("test_road_trip", sanitizePlaylistFilename("test/road:trip*"))
        assertEquals("playlist", sanitizePlaylistFilename("   ...   "))
        assertEquals("my_mix", derivePlaylistFallbackName("path/to/my_mix.m3u8", "Default"))
        assertEquals("Default", derivePlaylistFallbackName("   ", "Default"))
    }

    @Test
    fun `cancelling playlist IO gateway calls propagates CancellationException and avoids stale writes`() = runTest {
        val gateway = FakePersonalStatsGateway()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<AndroidPersonalPlaylist>()
        gateway.importPersonalPlaylistHandler = { _, _ ->
            started.complete(Unit)
            gate.await()
        }

        val libraryState = MutableStateFlow(LibraryUiState())
        val statusMessage = MutableStateFlow("")
        var personalCache = emptyList<AndroidPersonalPlaylist>()
        val job = launch {
            runSuspendCatching {
                importPersonalPlaylistContentInternal(
                    engine = gateway,
                    strings = EnglishSonataStrings,
                    libraryState = libraryState,
                    statusMessage = statusMessage,
                    content = "#EXTM3U\nhttps://music.youtube.com/watch?v=test-track-1",
                    fallbackName = "Cancelled Mix",
                    currentPersonalCache = { personalCache },
                    updatePersonalCache = { personalCache = it },
                    mergePlaylists = ::mergeTestPlaylists,
                )
            }
        }

        started.await()
        job.cancelAndJoin()
        gate.complete(
            AndroidPersonalPlaylist(
                id = "personal:stale",
                name = "Stale",
                tracks = emptyList(),
                createdAtEpochSecs = 0uL,
                updatedAtEpochSecs = 0uL,
            ),
        )

        assertEquals(1, gateway.cancelledPlaylistIoCount.get())
        assertTrue(libraryState.value.personalPlaylists.isEmpty())
    }

    @Test
    fun `EN, TR, and RU string tables populate all playlist IO strings cleanly`() {
        for (s in listOf(EnglishSonataStrings, TurkishSonataStrings, RussianSonataStrings)) {
            assertTrue(s.importPlaylist.isNotBlank())
            assertTrue(s.exportM3u8.isNotBlank())
            assertTrue(s.exportJson.isNotBlank())
            assertTrue(s.removeDuplicates.isNotBlank())
            assertTrue(s.playlistExported("Test", "M3U8").contains("Test"))
            assertTrue(s.playlistExportFailed("").isNotBlank())
            assertTrue(s.playlistExportFailed("err").contains("err"))
            assertTrue(s.playlistImported("Test", 3).contains("Test"))
            assertTrue(s.playlistImportFailed("").isNotBlank())
            assertTrue(s.playlistImportFailed("bad").contains("bad"))
            assertTrue(s.playlistImportTooLarge.isNotBlank())
            assertTrue(s.playlistDedupRemoved(1).isNotBlank())
            assertTrue(s.playlistDedupRemoved(4).isNotBlank())
            assertTrue(s.playlistDedupNone.isNotBlank())
            assertTrue(s.playlistDedupPersonalOnly.isNotBlank())
            assertTrue(s.importedPlaylistDefaultName.isNotBlank())
            assertFalse(s.importPlaylist.contains("TODO"))
        }
    }
}
