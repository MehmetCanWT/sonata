package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.OfflineVideoMedia
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.PlaybackGenerationCounter
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.viewmodel.AuthAndEngineController
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.CoreControllerEnv
import dev.sonata.android.viewmodel.DownloadsPort
import dev.sonata.android.viewmodel.EngineAccess
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryActionsPort
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.NavigationUiPort
import dev.sonata.android.viewmodel.PlaybackActionsPort
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.SearchAndExploreController
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.SessionAuthTarget
import dev.sonata.android.viewmodel.SessionCoordinator
import dev.sonata.android.viewmodel.SessionLibraryTarget
import dev.sonata.android.viewmodel.SessionPlaybackTarget
import dev.sonata.android.viewmodel.SessionSearchExploreTarget
import dev.sonata.android.viewmodel.SessionSourcesTarget
import dev.sonata.android.viewmodel.SharedStateSlices
import dev.sonata.android.viewmodel.SourcesPort
import dev.sonata.android.viewmodel.TimedBoundedCache
import dev.sonata.android.viewmodel.VideoModeUiState
import dev.sonata.android.viewmodel.putBounded
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelSliceIsolationAndCacheTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) {
                    if (values == null) removals.add(key) else pending[key] = values.toSet()
                }
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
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
    fun `putBounded caps ConcurrentHashMap size and updates existing keys in place`() {
        val map = ConcurrentHashMap<String, Int>()
        for (i in 1..200) {
            putBounded(map, "test-key-$i", i, maxSize = 64)
            assertTrue("Map exceeded bound: ${map.size}", map.size <= 64)
        }
        assertTrue(map.size <= 64)

        val survivingKey = map.keys.first()
        val sizeBeforeUpdate = map.size
        putBounded(map, survivingKey, 9_999, maxSize = 64)
        assertEquals(9_999, map[survivingKey])
        assertEquals(sizeBeforeUpdate, map.size)

        val zeroBound = ConcurrentHashMap<String, Int>()
        assertNull(putBounded(zeroBound, "k", 1, maxSize = 0))
        assertTrue(zeroBound.isEmpty())
    }

    @Test
    fun `TimedBoundedCache expires TTL entries and evicts oldest accessed on overflow`() {
        val clock = AtomicLong(1_000L)
        val cache = TimedBoundedCache<String, String>(
            maxEntries = 3,
            ttlMs = 500L,
            clockMs = { clock.get() },
        )

        cache.put("test-k1", "v1")
        clock.set(1_010L)
        cache.put("test-k2", "v2")
        clock.set(1_020L)
        cache.put("test-k3", "v3")
        assertEquals(3, cache.size)

        // Touch test-k1 so test-k2 becomes the oldest-accessed entry.
        clock.set(1_050L)
        assertEquals("v1", cache.get("test-k1"))

        clock.set(1_060L)
        cache.put("test-k4", "v4")
        assertEquals(3, cache.size)
        assertEquals("v1", cache.get("test-k1"))
        assertNull(cache.get("test-k2"))
        assertEquals("v3", cache.get("test-k3"))
        assertEquals("v4", cache.get("test-k4"))

        // Advance past TTL relative to test-k1 (cachedAt=1_000L, ttl=500L -> expired at 1_500L).
        clock.set(1_510L)
        assertNull(cache.get("test-k1"))
        assertEquals("v4", cache.get("test-k4"))

        cache.updateValuesInPlace { k, v -> if (k == "test-k4") "$v-updated" else v }
        assertEquals("v4-updated", cache.get("test-k4"))

        cache.removeKeysIf { it == "test-k4" }
        assertNull(cache.get("test-k4"))
    }

    private fun dummySlices(): SharedStateSlices = object : SharedStateSlices {
        override val authState: StateFlow<AuthUiState> = MutableStateFlow(AuthUiState())
        override val playbackState: StateFlow<PlaybackUiState> = MutableStateFlow(PlaybackUiState())
        override val libraryState: StateFlow<LibraryUiState> = MutableStateFlow(LibraryUiState())
        override val detailState: StateFlow<CollectionDetailUiState> = MutableStateFlow(CollectionDetailUiState())
        override val lastPlayedTracks: StateFlow<List<AndroidTrack>> = MutableStateFlow(emptyList())
        override val homeExploreState: StateFlow<HomeExploreUiState> = MutableStateFlow(HomeExploreUiState())
        override val searchState: StateFlow<SearchUiState> = MutableStateFlow(SearchUiState())
        override val serversState: StateFlow<ServersSourcesUiState> = MutableStateFlow(ServersSourcesUiState())
        override val videoState: StateFlow<VideoModeUiState> = MutableStateFlow(VideoModeUiState())
        override val downloads: StateFlow<List<DownloadedTrackRecord>> = MutableStateFlow(emptyList())
    }

    private val noOpNavPort = object : NavigationUiPort {
        override fun dismissLoginSheet() = Unit
        override fun setShowServersSheet(visible: Boolean) = Unit
        override fun setShowStatsScreen(visible: Boolean) = Unit
        override fun setShowConnectSheet(visible: Boolean) = Unit
        override fun navigateToSearchTab() = Unit
        override fun requestExtensionVerification(
            extensionId: String,
            authUrl: String,
            retryTrack: AndroidTrack?,
            retrySearch: Boolean,
            playbackGeneration: Long?,
        ) = Unit
    }

    private val noOpDownloadsPort = object : DownloadsPort {
        override fun isDownloaded(videoId: String): Boolean = false
        override fun isCollectionSynced(collectionId: String): Boolean = false
        override fun localUriFor(videoId: String): String? = null
        override fun localVideoFor(videoId: String): OfflineVideoMedia? = null
        override fun isLegacyAmazonAudio(record: DownloadedTrackRecord, uri: Uri): Boolean = false
        override fun downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack =
            testTrack(record.videoId, record.title)
        override fun downloadTrack(track: AndroidTrack, collectionId: String?) = Unit
        override fun downloadCollection(tracks: List<AndroidTrack>, collectionId: String) = Unit
        override fun onTracksAddedToCollection(collectionId: String, tracks: List<AndroidTrack>) = Unit
        override fun onTrackRemovedFromCollection(collectionId: String, trackId: String) = Unit
        override fun reconcileSyncedCollection(collectionId: String, currentTracks: List<AndroidTrack>) = Unit
        override fun detachLikedTrackAndPruneIfOrphaned(trackId: String) = Unit
        override fun syncLikedMusicAutoDownloads(likedTracks: List<AndroidTrack>, pruneRemoved: Boolean) = Unit
        override fun triggerSmartOfflineSync(manual: Boolean) = Unit
    }

    private val noOpLibraryPort = object : LibraryActionsPort {
        override fun setAddToPlaylistStatus(msg: String?) = Unit
        override fun closeCollection() = Unit
        override fun openArtist(browseId: String, name: String) = Unit
        override fun openServerAlbumById(
            albumId: String,
            albumTitle: String,
            artistName: String,
            coverUrl: String?,
            year: String?,
        ) = Unit
        override fun refreshOpenDownloadsCollectionIfVisible() = Unit
        override fun recordLastPlayed(track: AndroidTrack) = Unit
        override fun mergeYtmListeningHistory(ytmHistory: List<AndroidTrack>) = Unit
        override suspend fun resolveYtmVideoIdForTrack(catalogAuth: CatalogAuthGateway, track: AndroidTrack): String? = null
        override fun toggleStarTrack(trackId: String) = Unit
        override fun resolveTrackCollectionContext(trackId: String): String? = null
        override fun clearTrackCollectionContext(trackId: String) = Unit
        override suspend fun fetchTracksForCollectionAction(
            browseId: String,
        ): List<AndroidTrack> = emptyList()
        override fun putAutoPlaylistTracks(playlistId: String, tracks: List<AndroidTrack>) = Unit
        override fun applyFetchedRemotePlaylists(remotePlaylists: List<uniffi.sonata_android.AndroidPlaylist>?) = Unit
        override fun reconcileAndApplyHomeLikedTracks(likedTracks: List<AndroidTrack>) = Unit
        override fun applyFetchedSavedAlbumsAndFollowedArtists(
            albums: List<AndroidHomeCard>,
            artists: List<AndroidHomeCard>,
        ) = Unit
        override fun refreshRecentArtistCardsForShelves(shelves: List<AndroidHomeShelf>) = Unit
        override fun resetRemotePlaylistsToLocalOnly() = Unit
        override fun clearArtistPageCache() = Unit
    }

    private val noOpPlaybackPort = object : PlaybackActionsPort {
        override val playbackGeneration = PlaybackGenerationCounter()
        override val playbackClock = PlaybackClockState()
        override val activeQueuePlaylistId: String? = null
        override fun mediaController(): MediaController? = null
        override fun playTrack(
            track: AndroidTrack,
            queueList: List<AndroidTrack>?,
            preserveOrder: Boolean,
            explicitQueueIndex: Int?,
            originalQueueOverride: List<AndroidTrack>?,
            startInVideoMode: Boolean,
        ) = Unit
        override fun toggleShuffle() = Unit
        override fun updateShuffleAndQueueFromLibrary(
            shuffleEnabled: Boolean,
            queue: List<AndroidTrack>?,
            originalQueue: List<AndroidTrack>?,
            queueIndex: Int?,
            shuffledPlaylistIds: Set<String>?,
        ) = Unit
        override fun stageCrossfadeNextIfEligible() = Unit
        override fun cancelCrossfadeJobsAndAudio() = Unit
        override fun cancelQualityUpgrade() = Unit
        override fun clearUpgradingQualityFlag() = Unit
        override fun updateStreamBadge(badge: String) = Unit
        override fun setBaseStreamBadge(trackId: String, badge: String) = Unit
        override fun resolveDisplayBadgeForTrack(trackId: String, initialBadge: String): String = initialBadge
        override fun buildMediaItem(
            track: AndroidTrack,
            stream: uniffi.sonata_android.AndroidResolvedStream,
        ): MediaItem = MediaItem.EMPTY
        override fun buildOfflineMediaItem(track: AndroidTrack, localUri: String): MediaItem = MediaItem.EMPTY
        override fun resolveReplayGainForOfflineUri(track: AndroidTrack, uriString: String, generation: Long) = Unit
        override fun launchBackgroundQualityUpgrade(
            generation: Long,
            effectiveTrack: AndroidTrack,
            currentStream: uniffi.sonata_android.AndroidResolvedStream,
        ) = Unit
        override fun ensureCanvasIfMissing(track: AndroidTrack, generation: Long) = Unit
        override fun isGenerationActive(generation: Long, trackId: String?): Boolean = true
        override fun applyAudioSettings(state: SonataSettingsState) = Unit
        override fun buildPreferredArtists(): List<String> = emptyList()
        override fun selectDistinctArtistIds(tracks: List<AndroidTrack>, maxCount: Int): List<String> = emptyList()
        override fun prefetchStreams(tracks: List<AndroidTrack>, delayMs: Long) = Unit
        override fun cancelPrefetch() = Unit
        override fun hideLyricsOnTabSwitch() = Unit
        override fun ensureFallbackActiveTrackFromHome(firstTracks: List<AndroidTrack>) = Unit
        override fun scheduleWarmupAndPrefetchFromHome(displayShelves: List<AndroidHomeShelf>) = Unit
        override fun fetchLyricsInBackground(track: AndroidTrack) = Unit
        override fun pauseLocalPlaybackForConnect() = Unit
        override fun applyRemoteMirroredState(
            isRemoteConnectActive: Boolean,
            activeTrack: AndroidTrack?,
            queue: List<AndroidTrack>,
            queueIndex: Int,
            isPlaying: Boolean,
            streamBadge: String,
        ) = Unit
        override fun applyLocalRestoredState(
            activeTrack: AndroidTrack?,
            queue: List<AndroidTrack>,
            queueIndex: Int,
            streamBadge: String,
        ) = Unit
    }

    private val noOpSourcesPort = object : SourcesPort {
        override fun scanLocalMusic() = Unit
        override fun resolveLocalContentUri(trackId: String): String? = null
        override fun resolveLocalInitialBadge(trackId: String): String = "Local"
    }

    private fun noOpCoordinator(): SessionCoordinator = SessionCoordinator(
        authProvider = {
            object : SessionAuthTarget {
                override fun updateProfileIfChanged(
                    signedIn: Boolean,
                    profile: uniffi.sonata_android.AndroidAccountProfile?,
                ) = Unit
                override fun setSignedOutPersonalOnly() = Unit
            }
        },
        playbackProvider = {
            object : SessionPlaybackTarget {
                override fun handleAuthChangeDropGuestPlayback(isSignOut: Boolean) = Unit
                override fun onPersonalOnlyModeActivated() = Unit
                override fun clearStreamCache() = Unit
            }
        },
        libraryProvider = {
            object : SessionLibraryTarget {
                override fun clearSessionCachesAndState(isSignOut: Boolean) = Unit
                override fun restoreLocalLastPlayedHistory(signedIn: Boolean, providerKey: String) = Unit
                override fun refreshListeningHistory() = Unit
                override fun applyPersonalOnlyLibraryClear() = Unit
                override fun restoreHistoryOnPersonalOnlyDisabled() = Unit
                override fun onLanguageChanged() = Unit
                override fun resetRemotePlaylistsToLocalOnly() = Unit
            }
        },
        searchExploreProvider = {
            object : SessionSearchExploreTarget {
                override fun resetOnAuthChange() = Unit
                override fun hydrateFromSwrCacheIfEmpty() = Unit
                override fun refreshHomeAndExploreRateLimited(
                    forceManual: Boolean,
                    showBlockingSpinner: Boolean,
                    forceBypassCooldown: Boolean,
                ) = Unit
                override fun refreshRadioRateLimited(forceManual: Boolean) = Unit
                override fun cancelJobsOnPersonalOnly() = Unit
                override fun invalidateFeedCooldowns() = Unit
                override fun clearSwrCaches() = Unit
                override fun loadHome(forceRefresh: Boolean) = Unit
                override fun markHomeLoadingStopped() = Unit
            }
        },
        sourcesProvider = {
            object : SessionSourcesTarget {
                override fun scanLocalMusic() = Unit
            }
        },
        emitStatus = {},
    )

    @Test
    fun `SearchAndExploreController mutates searchState without invalidating homeExploreState`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val prefs = SonataPreferences(FakePreferencesContext())
        val env = CoreControllerEnv(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            preferences = prefs,
            engineAccess = object : EngineAccess {
                override val engineInitFailed: Boolean = false
                override suspend fun requireCatalogAuthOrNull(): CatalogAuthGateway = gateway.catalogAuth
                override suspend fun requireMediaStreamOrNull(): MediaStreamGateway = gateway.media
                override suspend fun requireServersOrNull(): ServersGateway = gateway.servers
                override suspend fun requirePersonalStatsOrNull(): PersonalStatsGateway = gateway.personalStats
                override suspend fun requireAutomixOrNull(): AutomixGateway = gateway.automix
                override suspend fun requireExtensionsOrNull(): ExtensionsGateway = gateway.extensions
                override fun engineUnavailableMessage(): String = "unavailable"
                override fun ensureBootstrapIfNeeded() = Unit
            },
            stringsProvider = { EnglishSonataStrings },
            statusMessage = MutableStateFlow(""),
        )
        val controller = SearchAndExploreController(
            env = env,
            slices = dummySlices(),
            downloadsPort = noOpDownloadsPort,
            libraryActionsPort = noOpLibraryPort,
            playbackActionsPort = noOpPlaybackPort,
            sourcesPort = noOpSourcesPort,
            navigationPort = noOpNavPort,
            sessionCoordinatorProvider = ::noOpCoordinator,
        )

        val initialHomeSnapshot = controller.homeExploreState.value
        val searchEmissions = ArrayList<SearchUiState>()
        val homeEmissions = ArrayList<HomeExploreUiState>()

        val searchCollectJob = launch(dispatcher) { controller.searchState.toList(searchEmissions) }
        val homeCollectJob = launch(dispatcher) { controller.homeExploreState.toList(homeEmissions) }
        advanceUntilIdle()

        assertEquals(1, searchEmissions.size)
        assertEquals(1, homeEmissions.size)

        val artist = AndroidHomeCard(AndroidHomeCardKind.ARTIST, "deezer:artist:42", "Test", "", null, null)
        val playlist = AndroidHomeCard(AndroidHomeCardKind.PLAYLIST, "deezer:playlist:17", "Test mix", "", null, null)
        gateway.catalogAuth.searchCatalogHandler = { query ->
            AndroidHomeShelf(query, emptyList(), listOf(artist, playlist))
        }
        controller.searchDebounced("test query")
        advanceTimeBy(321)
        runCurrent()
        assertEquals(listOf(artist, playlist), controller.searchState.value.catalogCards)
        assertFalse(controller.searchState.value.loading)
        controller.searchDebounced("t")
        runCurrent()
        assertTrue(controller.searchState.value.catalogCards.isEmpty())
        assertTrue(controller.searchState.value.tracks.isEmpty())

        assertTrue(searchEmissions.any { it.query == "test query" })
        assertSame(initialHomeSnapshot, controller.homeExploreState.value)
        assertEquals(1, homeEmissions.size)

        // Now mutate homeExploreState via filterDislikedShelves and verify searchState is untouched.
        val trackKept = testTrack("test-kept")
        val trackDisliked = testTrack("test-disliked")
        controller.setHomeExploreStateForTesting(
            HomeExploreUiState(
                shelves = listOf(
                    AndroidHomeShelf(
                        title = "Test Shelf",
                        cards = listOf(
                            AndroidHomeCard(
                                kind = AndroidHomeCardKind.SONG,
                                id = trackKept.id,
                                title = trackKept.title,
                                subtitle = trackKept.artist,
                                thumbnailUrl = null,
                                track = trackKept,
                            ),
                        ),
                        tracks = listOf(trackKept, trackDisliked),
                    ),
                ),
            ),
        )
        advanceUntilIdle()
        val searchCountBeforeHomeMutation = searchEmissions.size

        controller.filterDislikedShelves(setOf("test-disliked"))
        advanceUntilIdle()

        assertEquals(listOf(trackKept), controller.homeExploreState.value.shelves.single().tracks)
        assertEquals(searchCountBeforeHomeMutation, searchEmissions.size)

        searchCollectJob.cancel()
        homeCollectJob.cancel()
    }

    @Test
    fun `AuthAndEngineController failure updates only authState and status emitter`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val statuses = ArrayList<String>()
        val controller = AuthAndEngineController(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            stringsProvider = { EnglishSonataStrings },
            statusEmitter = { statuses.add(it) },
            onEnsureBootstrap = {},
            navigationPort = noOpNavPort,
            sessionCoordinatorProvider = ::noOpCoordinator,
        )

        val authEmissions = ArrayList<AuthUiState>()
        val collectJob = launch(dispatcher) { controller.authState.toList(authEmissions) }
        advanceUntilIdle()

        val deferred = controller.beginBootstrap()!!
        controller.markBootstrapFailed(deferred, IllegalStateException("test init failure"))
        advanceUntilIdle()

        assertTrue(controller.engineInitFailed)
        assertTrue(controller.authState.value.authInitialized)
        assertFalse(controller.authState.value.signedIn)
        assertFalse(controller.authState.value.loginSubmitting)
        assertTrue(statuses.isNotEmpty())
        assertTrue(authEmissions.size >= 2)
        collectJob.cancel()
    }

    @Test
    fun `PlaybackUiState queue navigation guards respect repeat mode and remote connect`() {
        val t1 = testTrack("test-track-1")
        val t2 = testTrack("test-track-2")

        val singleAtStart = PlaybackUiState(
            queue = listOf(t1),
            queueIndex = 0,
            activeTrack = t1,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertFalse(singleAtStart.hasNext)
        assertFalse(singleAtStart.hasPreviousInQueue)
        assertFalse(singleAtStart.hasPrevious(1_500L))
        assertTrue(singleAtStart.hasPrevious(4_000L))

        val singleRepeatAll = singleAtStart.copy(repeatMode = Player.REPEAT_MODE_ALL)
        assertTrue(singleRepeatAll.hasNext)
        assertTrue(singleRepeatAll.hasPreviousInQueue)

        val twoTracksSecond = PlaybackUiState(
            queue = listOf(t1, t2),
            queueIndex = 1,
            activeTrack = t2,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertFalse(twoTracksSecond.hasNext)
        assertTrue(twoTracksSecond.hasPreviousInQueue)

        val remoteConnect = PlaybackUiState(isRemoteConnectActive = true)
        assertTrue(remoteConnect.hasNext)
        assertTrue(remoteConnect.hasPrevious(0L))
    }
}
