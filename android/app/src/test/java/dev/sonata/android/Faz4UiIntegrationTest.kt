package dev.sonata.android

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.ui.i18n.EnglishEcosystemStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.viewmodel.CoreControllerEnv
import dev.sonata.android.viewmodel.EcosystemAndStatsController
import dev.sonata.android.viewmodel.EngineAccess
import dev.sonata.android.viewmodel.LibraryActionsPort
import dev.sonata.android.viewmodel.NavigationUiPort
import dev.sonata.android.viewmodel.PlaybackActionsPort
import dev.sonata.android.viewmodel.SharedStateSlices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidSourceStat
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTrack
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.concurrent.thread

class Faz4UiIntegrationTest {

    private fun track(
        id: String,
        title: String,
        artist: String = "Artist",
        album: String = "Album",
        durationSecs: ULong? = 210uL,
    ) = AndroidTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationSecs = durationSecs,
        thumbnailUrl = "https://example.com/$id.jpg",
        liked = id.startsWith("liked"),
        albumId = "alb_$id",
        isExplicit = false,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `EcosystemAndStatsController queries stats windows and records plays via narrow PersonalStatsGateway`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
        val statsGateway = FakePersonalStatsGateway()
        val weekSummary = AndroidStatsSummary(
            totalPlays = 1uL,
            totalMinutes = 4uL,
            uniqueTracks = 1uL,
            uniqueArtists = 1uL,
            streakDays = 1uL,
            topArtists = emptyList(),
            topTracks = emptyList(),
            topAlbums = emptyList(),
            sourceBreakdown = listOf(AndroidSourceStat("YTM", 1uL, 4uL)),
        )
        val yearSummary = weekSummary.copy(
            totalPlays = 3uL,
            totalMinutes = 12uL,
            sourceBreakdown = listOf(AndroidSourceStat("JFN", 1uL, 5uL)),
        )
        statsGateway.queryListeningStatsHandler = { window ->
            when (window) {
                AndroidStatsWindow.WEEK -> weekSummary
                AndroidStatsWindow.YEAR -> yearSummary
                else -> weekSummary
            }
        }

        val prefsMap = HashMap<String, Any?>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                    (args?.getOrNull(0) as? String)?.let { prefsMap[it] = args[1] }
                    proxy
                }
                "putStringSet" -> {
                    (args?.getOrNull(0) as? String)?.let { prefsMap[it] = (args[1] as? Set<*>)?.toSet() }
                    proxy
                }
                "commit" -> true
                else -> proxy
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAll" -> HashMap(prefsMap)
                "getString" -> prefsMap[args?.getOrNull(0)] as? String ?: args?.getOrNull(1)
                "getStringSet" -> (prefsMap[args?.getOrNull(0)] as? Set<*>)?.toMutableSet() ?: args?.getOrNull(1)
                "getInt" -> prefsMap[args?.getOrNull(0)] as? Int ?: (args?.getOrNull(1) ?: 0)
                "getLong" -> prefsMap[args?.getOrNull(0)] as? Long ?: (args?.getOrNull(1) ?: 0L)
                "getFloat" -> prefsMap[args?.getOrNull(0)] as? Float ?: (args?.getOrNull(1) ?: 0f)
                "getBoolean" -> prefsMap[args?.getOrNull(0)] as? Boolean ?: (args?.getOrNull(1) ?: false)
                "contains" -> prefsMap.containsKey(args?.getOrNull(0))
                "edit" -> editor
                else -> Unit
            }
        } as SharedPreferences
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        val env = CoreControllerEnv(
            scope = controllerScope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            preferences = SonataPreferences(ctx),
            engineAccess = object : EngineAccess {
                override val engineInitFailed: Boolean = false
                override suspend fun requireCatalogAuthOrNull(): CatalogAuthGateway? = null
                override suspend fun requireMediaStreamOrNull(): MediaStreamGateway? = null
                override suspend fun requireServersOrNull(): ServersGateway? = null
                override suspend fun requirePersonalStatsOrNull(): PersonalStatsGateway = statsGateway
                override suspend fun requireAutomixOrNull(): AutomixGateway? = null
                override suspend fun requireExtensionsOrNull(): ExtensionsGateway? = null
                override fun engineUnavailableMessage(): String = "unavailable"
                override fun ensureBootstrapIfNeeded() = Unit
            },
            stringsProvider = { EnglishSonataStrings },
            statusMessage = MutableStateFlow(""),
        )
        fun <T : Any> noopProxy(clazz: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return Proxy.newProxyInstance(clazz.classLoader, arrayOf(clazz)) { _, _, _ -> Unit } as T
        }
        val controller = EcosystemAndStatsController(
            application = Application(),
            env = env,
            slices = noopProxy(SharedStateSlices::class.java),
            prefsDelegate = lazyOf(prefs),
            playbackActionsPort = noopProxy(PlaybackActionsPort::class.java),
            libraryActionsPort = noopProxy(LibraryActionsPort::class.java),
            navigationPort = noopProxy(NavigationUiPort::class.java),
            autoDataProviderProvider = { error("unused in unit test") },
        )

        controller.selectStatsWindow(AndroidStatsWindow.YEAR)
        advanceUntilIdle()
        assertEquals(AndroidStatsWindow.YEAR, controller.ecosystemState.value.statsWindow)
        assertEquals(
            "queried=${statsGateway.queriedWindows} loading=${controller.ecosystemState.value.statsLoading}",
            yearSummary,
            controller.ecosystemState.value.statsSummary,
        )

        val playedTrack = track("yt_1", "Song Week", "Artist A", "Album 1", 240uL)
        controller.dispatchRecordListeningStat(playedTrack, "YTM", 240uL, 1_700_500_000uL)
        advanceUntilIdle()
        assertEquals(1, statsGateway.recordedStats.size)
        assertEquals("yt_1", statsGateway.recordedStats.single().trackId)
        assertEquals(AndroidStatsWindow.YEAR, statsGateway.queriedWindows.last())
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `scrobble threshold tracker enforces 40s and 50 percent rule without duplicate triggers`() {
        val tracker = ScrobbleAndStatsTracker()

        // Long track (240s): 40s triggers before 50% (120s)
        val longTrack = track("yt_long", "Long Song", durationSecs = 240uL)
        tracker.onTrackStarted(generation = 1L, track = longTrack, sourceTag = "YTM", startedAtUnixSecs = 1_700_000_000L)
        assertEquals(longTrack, tracker.consumeNowPlaying(1L))
        assertNull("Now playing must only fire once", tracker.consumeNowPlaying(1L))

        val beforeThreshold = tracker.advance(1L, 39_000L)
        assertNull(beforeThreshold.scrobbleTriggerTimestampUnix)
        assertNull(beforeThreshold.statsPlayedSecs)
        assertFalse(tracker.isThresholdTriggered(1L))

        val atThreshold = tracker.advance(1L, 1_500L)
        assertEquals(1_700_000_000L, atThreshold.scrobbleTriggerTimestampUnix)
        assertEquals(240L, atThreshold.statsPlayedSecs)
        assertEquals("YTM", atThreshold.sourceTag)
        assertTrue(tracker.isThresholdTriggered(1L))

        val afterThreshold = tracker.advance(1L, 60_000L)
        assertNull("Must not double-scrobble", afterThreshold.scrobbleTriggerTimestampUnix)
        assertNull("Must not double-record stats", afterThreshold.statsPlayedSecs)

        // Short track (50s): 50% (25s) triggers before 40s
        val shortTrack = track("local:short", "Short Track", durationSecs = 50uL)
        tracker.onTrackStarted(generation = 2L, track = shortTrack, sourceTag = "LOC", startedAtUnixSecs = 1_700_001_000L)
        assertNull(tracker.advance(2L, 24_000L).scrobbleTriggerTimestampUnix)
        val shortHit = tracker.advance(2L, 1_000L)
        assertEquals(1_700_001_000L, shortHit.scrobbleTriggerTimestampUnix)
        assertEquals(50L, shortHit.statsPlayedSecs)
        assertEquals("LOC", shortHit.sourceTag)

        // Unknown duration requires full 40s
        val unknownDur = track("yt_unknown", "Unknown", durationSecs = null)
        tracker.onTrackStarted(generation = 3L, track = unknownDur, sourceTag = "YTM", startedAtUnixSecs = 1_700_002_000L)
        assertNull(tracker.advance(3L, 39_000L).scrobbleTriggerTimestampUnix)
        val unknownHit = tracker.advance(3L, 1_000L)
        assertEquals(1_700_002_000L, unknownHit.scrobbleTriggerTimestampUnix)
        assertEquals(40L, unknownHit.statsPlayedSecs)
    }

    @Test
    fun `auto browser provider exposes live categories and dispatches QueueCallbacks onPlayMediaId`() {
        val coordinator = AudioPipelineCoordinator()
        val liked = listOf(track("liked_1", "Liked Track"))
        val personal = listOf(AndroidPlaylist("personal:p1", "Lossless Vault", null, isOwned = true))
        val ytmPlaylists = listOf(AndroidPlaylist("PL_road", "Roadtrip", null, isOwned = false))
        val personalTracks = listOf(track("local:10", "FLAC Track"))
        val ytmTracks = listOf(track("yt_road_1", "Road Song"))
        val downloads = listOf(track("dl_1", "Offline Track"))
        val local = listOf(track("local:10", "FLAC Track"))
        val recent = listOf(track("rec_1", "Recent Track"))

        val provider = LiveAutoDataProvider(
            likedTracksProvider = { liked },
            playlistsProvider = { ytmPlaylists + personal },
            playlistTracksProvider = { id ->
                when (id) {
                    "personal:p1" -> personalTracks
                    "PL_road" -> ytmTracks
                    else -> emptyList()
                }
            },
            downloadedTracksProvider = { downloads },
            localTracksProvider = { local },
            recentTracksProvider = { recent },
        )

        val browser = SonataAutoBrowser(
            dataProvider = provider,
            stringsProvider = { EnglishEcosystemStrings },
        )

        fun selectedId(item: androidx.media3.common.MediaItem): String {
            val selection = requireNotNull(browser.resolveSelection(item.mediaId))
            return selection.tracks[selection.index].id
        }
        assertEquals(listOf("liked_1"), browser.getChildren(SonataAutoBrowser.LIKED_ID)?.map(::selectedId))
        assertEquals(
            listOf("sonata:playlist:PL_road", "sonata:playlist:personal:p1"),
            browser.getChildren(SonataAutoBrowser.PLAYLISTS_ID)?.map { it.mediaId },
        )
        assertEquals(listOf("local:10"), browser.getChildren("sonata:playlist:personal:p1")?.map(::selectedId))
        assertEquals(listOf("dl_1"), browser.getChildren(SonataAutoBrowser.DOWNLOADS_ID)?.map(::selectedId))
        assertEquals(listOf("local:10"), browser.getChildren(SonataAutoBrowser.LOCAL_ID)?.map(::selectedId))
        assertEquals(listOf("rec_1"), browser.getChildren(SonataAutoBrowser.RECENT_ID)?.map(::selectedId))

        var playedPair: Pair<AndroidTrack, List<AndroidTrack>>? = null
        coordinator.setQueueCallbacks(
            QueueCallbacks(
                onPlayMediaId = { mediaId ->
                    playedPair = provider.resolvePlaybackTarget(mediaId)
                },
            ),
        )

        coordinator.queueCallbacks.onPlayMediaId("dl_1")
        assertNotNull(playedPair)
        assertEquals("dl_1", playedPair!!.first.id)
        assertEquals(listOf("dl_1"), playedPair!!.second.map { it.id })

        coordinator.queueCallbacks.onPlayMediaId("sonata:playlist:PL_road")
        assertNotNull(playedPair)
        assertEquals("yt_road_1", playedPair!!.first.id)
        assertEquals(listOf("yt_road_1"), playedPair!!.second.map { it.id })

        coordinator.clearQueueCallbacks()
    }
}
