/*
 * Clean facade AndroidViewModel wiring domain controllers under dev.sonata.android.viewmodel
 * and exposing focused immutable StateFlow slices for leaf Compose collection.
 */
package dev.sonata.android

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlin.math.roundToInt
import android.view.Display
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import dev.sonata.android.connect.ConnectBeacon
import dev.sonata.android.connect.ConnectCommand
import dev.sonata.android.connect.ConnectUiState
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.ActiveUserCounter
import dev.sonata.android.data.AudioPipelineBus
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.CanvasResolver
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.NativeSonataEngineGateway
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.SmartOfflineSyncCoordinator
import dev.sonata.android.data.SmartOfflineSyncScheduler
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataEngineGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.data.toAndroidAudioQualityTier
import dev.sonata.android.data.toEqualizerState
import dev.sonata.android.data.withEqualizerState
import dev.sonata.android.discord.DiscordRpcStatus
import dev.sonata.android.playback.AutoEqParser
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.resolveSonataStrings
import dev.sonata.android.viewmodel.AppNavigationUiState
import dev.sonata.android.viewmodel.AuthAndEngineController
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.DownloadsController
import dev.sonata.android.viewmodel.EcosystemAndStatsController
import dev.sonata.android.viewmodel.EcosystemStatsUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryAndPlaylistsController
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.PlaybackQueueController
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.PlaylistStorageAndHistory
import dev.sonata.android.viewmodel.SearchAndExploreController
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.ServersAndSourcesController
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.UpdateUiState
import dev.sonata.android.viewmodel.VideoAndRadioController
import dev.sonata.android.viewmodel.VideoModeUiState
import dev.sonata.android.viewmodel.WebViewJsCipherSolver
import dev.sonata.android.ui.components.ExtensionVerificationBrowser
import dev.sonata.android.ui.components.extensionCallbackMatchesChallenge
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import dev.sonata.android.widget.SonataWidgetUpdater
import dev.sonata.android.ui.player.trackLyricOffsetStorageKey
import dev.sonata.android.widget.WidgetLyrics
import dev.sonata.android.widget.WidgetPlaybackSnapshot
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.sonata.android.viewmodel.toKey
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidVideoQualityStream
import uniffi.sonata_android.SonataAndroidEngine
import java.io.File
import java.util.Locale

class SonataViewModel(application: Application) : AndroidViewModel(application) {
    internal data class LocalPlaylistEntry(
        val id: String,
        val name: String,
        val tracks: List<AndroidTrack>,
    )

    private val cipherSolver = WebViewJsCipherSolver(application)
    @Volatile private var attachedSyncEngine: SonataEngineGateway? = null
    fun currentEngineGateway(): SonataEngineGateway? = attachedSyncEngine
    @Volatile private var lastAppliedLanguageCode: String? = null
    @Volatile private var lastAutoEqDeviceId: String? = null

    internal val prefs: SharedPreferences by lazy {
        getApplication<Application>().getSharedPreferences("sonata_prefs", Context.MODE_PRIVATE)
    }
    internal val historyPrefs: SharedPreferences by lazy {
        getApplication<Application>().getSharedPreferences(LAST_PLAYED_PREFS_NAME, Context.MODE_PRIVATE)
    }
    internal val localPlaylistsPrefs: SharedPreferences by lazy {
        getApplication<Application>().getSharedPreferences(LOCAL_PLAYLISTS_PREFS_NAME, Context.MODE_PRIVATE)
    }

    val preferences = SonataPreferences(application)
    val settings: StateFlow<SonataSettingsState> = preferences.state

    private val _navigationState = MutableStateFlow(AppNavigationUiState())
    val navigationState: StateFlow<AppNavigationUiState> = _navigationState.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val storageAndHistory by lazy {
        PlaylistStorageAndHistory(
            prefs = prefs,
            historyPrefs = historyPrefs,
            localPlaylistsPrefs = localPlaylistsPrefs,
        )
    }

    private val scrobbleAndStatsTracker = ScrobbleAndStatsTracker()

    internal val authEngineController: AuthAndEngineController by lazy {
        AuthAndEngineController(
            scope = viewModelScope,
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            onEnsureBootstrap = ::ensureEngineBootstrapIfFailed,
            onSignedInClearedAndReady = { engine, profile ->
                playbackController.handleAuthChangeDropGuestPlayback(isSignOut = false)
                libraryController.clearSessionCachesAndState(isSignOut = false)
                searchExploreController.resetOnAuthChange()
                searchExploreController.refreshHomeAndExploreRateLimited(
                    forceManual = true,
                    showBlockingSpinner = true,
                    forceBypassCooldown = true,
                )
                searchExploreController.refreshRadioRateLimited(forceManual = true)
                libraryController.refreshListeningHistory()
                if (profile == null) {
                    val fetched = runSuspendCatching { engine.getAccountProfile() }.getOrNull()
                    authEngineController.updateProfileIfChanged(signedIn = true, profile = fetched)
                }
            },
            onSignedOutClearedAndReady = {
                playbackController.handleAuthChangeDropGuestPlayback(isSignOut = true)
                libraryController.clearSessionCachesAndState(isSignOut = true)
                searchExploreController.resetOnAuthChange()
                searchExploreController.refreshHomeAndExploreRateLimited(
                    forceManual = true,
                    showBlockingSpinner = false,
                    forceBypassCooldown = true,
                )
                searchExploreController.refreshRadioRateLimited(forceManual = true)
            },
            onDismissLoginSheet = { _navigationState.update { it.copy(showLoginSheet = false) } },
            onActiveProviderChanged = { _, state ->
                val activeKey = state.activeProvider.toKey()
                val activeSignedIn = state.accounts.firstOrNull { it.provider == state.activeProvider }?.signedIn == true
                libraryController.clearSessionCachesAndState(isSignOut = !activeSignedIn)
                val restoredHistory = storageAndHistory.loadLocalLastPlayedHistory(activeSignedIn, activeKey)
                libraryController._lastPlayedTracks.value = restoredHistory
                libraryController._libraryState.update { it.copy(lastPlayedTracks = restoredHistory) }
                searchExploreController.resetOnAuthChange()
                searchExploreController.hydrateFromSwrCacheIfEmpty()
                searchExploreController.refreshHomeAndExploreRateLimited(
                    forceManual = true,
                    showBlockingSpinner = true,
                    forceBypassCooldown = true,
                )
                searchExploreController.refreshRadioRateLimited(forceManual = true)
                if (activeSignedIn && state.capabilities.supportsRemoteHistory) {
                    libraryController.refreshListeningHistory()
                }
            },
        )
    }

    internal val serversController: ServersAndSourcesController by lazy {
        ServersAndSourcesController(
            application = application,
            scope = viewModelScope,
            preferences = preferences,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            onShowServersSheet = { visible -> _navigationState.update { it.copy(showServersSheet = visible) } },
            onClearSelfHostedStreamCaches = { playbackController.clearSelfHostedStreamCaches() },
            onClearServerSpecificCaches = { serverId ->
                libraryController.artistPageCache.clear()
                playbackController.clearServerStreamCaches(serverId)
            },
            onOpenArtist = { id, name -> libraryController.openArtist(id, name) },
            onOpenServerAlbumInDetail = { id, title, artist, cover, year ->
                libraryController.openServerAlbumById(id, title, artist, cover, year)
            },
        )
    }

    internal val downloadsController: DownloadsController by lazy {
        DownloadsController(
            application = application,
            scope = viewModelScope,
            preferences = preferences,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            addToPlaylistStatusEmitter = { msg -> libraryController.setAddToPlaylistStatus(msg) },
            serversProvider = { serversController.serversState.value.servers },
            signedInProvider = { authEngineController.authState.value.signedIn },
            likedTrackIdsProvider = { libraryController.libraryState.value.likedTrackIds },
            getCachedStream = { playbackController.getCachedStream(it) },
            putCachedStream = { id, stream -> playbackController.putCachedStream(id, stream) },
            removeCachedStream = { playbackController.removeCachedStream(it) },
            clearStreamCache = { playbackController.clearStreamCache() },
            activeCacheKeyRemover = { playbackController.removeActiveCacheKey(it) },
            activeTrackBadgeProvider = { id ->
                playbackController.playbackState.value.takeIf { it.activeTrack?.id == id }?.streamBadge
            },
            clearLyricsCacheState = { playbackController.clearLyricsFetchedMarker() },
            getCachedVideoCandidate = { videoRadioController.getCachedVideoCandidate(it) },
            putCachedVideoCandidate = { id, cand -> videoRadioController.putCachedVideoCandidate(id, cand) },
            resolveOrFetchMusicVideo = { videoRadioController.resolveOrFetchMusicVideo(it) },
            onRefreshOpenDownloadsDetail = { libraryController.refreshOpenDownloadsCollectionIfVisible() },
            onPlayTracks = { target, queue -> playbackController.playTrack(target, queue) },
            onExtensionVerificationRequired = { extId, authUrl ->
                offerExtensionVerification(PendingExtensionVerificationUi(extId, authUrl, null))
            },
        )
    }

    internal val ecosystemController: EcosystemAndStatsController by lazy {
        EcosystemAndStatsController(
            application = application,
            scope = viewModelScope,
            preferences = preferences,
            prefs = prefs,
            playbackClock = playbackController.playbackClock,
            playbackStateFlow = playbackController.playbackState,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            likedTrackIdsProvider = { libraryController.libraryState.value.likedTrackIds },
            autoDataProviderProvider = { autoDataProvider },
            fetchTracksForCollectionAction = { eng, id -> libraryController.fetchTracksForCollectionAction(eng, id) },
            putAutoPlaylistTracks = { id, tracks -> libraryController.putAutoPlaylistTracks(id, tracks) },
            onPlayTrack = { target, queue -> playbackController.playTrack(target, queue) },
            onFetchLyrics = { playbackController.fetchLyricsInBackground(it) },
            onPauseLocalPlaybackForConnect = {
                playbackController.pauseLocalPlaybackForConnect()
                videoRadioController.videoSwitchJob?.cancel()
            },
            onShowStatsScreen = { visible -> _navigationState.update { it.copy(showStatsScreen = visible) } },
            onShowConnectSheet = { visible -> _navigationState.update { it.copy(showConnectSheet = visible) } },
            onApplyRemoteMirroredState = { remoteActive, track, queue, idx, playing, badge ->
                playbackController.applyRemoteMirroredState(remoteActive, track, queue, idx, playing, badge)
            },
            onApplyLocalRestoredState = { track, queue, idx, badge ->
                playbackController.applyLocalRestoredState(track, queue, idx, badge)
            },
            localControllerPositionProvider = {
                runCatching { playbackController.controller?.currentPosition?.coerceAtLeast(0L) }.getOrNull()
            },
            localControllerDurationProvider = {
                runCatching { playbackController.controller?.duration?.coerceAtLeast(0L) }.getOrNull()
            },
            onStageCrossfadeNextIfEligible = { playbackController.stageCrossfadeNextIfEligible() },
            onHostCommand = ::handleIncomingConnectHostCommand,
        )
    }

    internal val searchExploreController: SearchAndExploreController by lazy {
        SearchAndExploreController(
            scope = viewModelScope,
            preferences = preferences,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            ensureEngineBootstrapIfFailed = ::ensureEngineBootstrapIfFailed,
            engineInitFailedProvider = { authEngineController.engineInitFailed },
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            serversProvider = { serversController.serversState.value.servers },
            localTracksProvider = { serversController.serversState.value.localMusicLibrary.tracks },
            downloadedTracksProvider = {
                downloadsController.downloads.value.map { downloadsController.downloadedRecordToAndroidTrack(it) }
            },
            dislikedTrackIdsProvider = { libraryController.libraryState.value.dislikedTrackIds },
            lastPlayedProvider = { libraryController.lastPlayedTracks.value },
            onHomeProfileFetched = { profile ->
                authEngineController.updateProfileIfChanged(signedIn = true, profile = profile)
            },
            onHomeLibraryPlaylistsFetched = { playlists ->
                libraryController.applyFetchedRemotePlaylists(playlists)
            },
            onHomeLikedTracksFetched = { likedTracks ->
                val reconciled = libraryController.reconcileRemoteLikedTracks(likedTracks)
                libraryController.updateLatestLikedCover(
                    reconciled.firstNotNullOfOrNull { libraryController.resolveTrackCoverUrl(it) },
                )
            },
            onHomeHistoryFetched = { history ->
                libraryController.mergeYtmListeningHistory(history)
            },
            onHomeSavedAlbumsAndArtistsFetched = { albums, artists ->
                libraryController.applyFetchedSavedAlbumsAndFollowedArtists(albums, artists)
            },
            onHomeDisplayShelvesUpdated = { displayShelves ->
                libraryController.refreshRecentArtistCardsForShelves(displayShelves)
            },
            onPersonalOnlyFeedCleared = {
                authEngineController.setSignedOutPersonalOnly()
                val localOnly = libraryController.mergePlaylistsWithLocal(emptyList())
                libraryController._libraryState.update {
                    it.copy(playlists = localOnly, ownedPlaylistIds = emptySet())
                }
            },
            onEnsureActiveTrackFromHome = { _, firstTracks ->
                playbackController.ensureFallbackActiveTrackFromHome(firstTracks)
            },
            onScheduleWarmupAndPrefetch = { displayShelves ->
                playbackController.scheduleWarmupAndPrefetchFromHome(displayShelves)
            },
            onPrefetchSearchResults = { tracks ->
                playbackController.prefetchStreams(tracks, delayMs = 1_500L)
            },
            onCancelPrefetch = { playbackController.cancelPrefetch() },
            onPrepareSearchNavigation = {
                _navigationState.update { it.copy(activeTab = AndroidTab.Search) }
                libraryController.closeCollection()
                playbackController.hideLyricsOnTabSwitch()
            },
            onPrepareMoodNavigation = {
                libraryController.closeCollection()
                playbackController.hideLyricsOnTabSwitch()
            },
            onScanLocalMusic = { serversController.scanLocalMusic() },
            cacheDirProvider = { getApplication<Application>().cacheDir },
            signedInHintProvider = { prefs.getBoolean("last_ytm_signed_in", false) },
            signedInHintRecorder = { signedIn -> prefs.edit().putBoolean("last_ytm_signed_in", signedIn).apply() },
            languageCodeProvider = { resolveEffectiveLanguageCode(preferences.state.value.appLanguage) },
            activeProviderKeyProvider = { authEngineController.authState.value.activeProvider.toKey() },
            onExtensionVerificationRequired = { extId, authUrl ->
                offerExtensionVerification(PendingExtensionVerificationUi(extId, authUrl, null, retrySearch = true))
            },
        )
    }

    internal val libraryController: LibraryAndPlaylistsController by lazy {
        LibraryAndPlaylistsController(
            scope = viewModelScope,
            preferences = preferences,
            storage = storageAndHistory,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            stringsProvider = ::uiStrings,
            statusMessageFlow = _statusMessage,
            signedInProvider = { authEngineController.authState.value.signedIn },
            accountProfileProvider = { authEngineController.authState.value.accountProfile },
            serversProvider = { serversController.serversState.value.servers },
            serverSourceSnapshotsProvider = { serversController.serversState.value.serverSourceSnapshots },
            localMusicLibraryProvider = { serversController.serversState.value.localMusicLibrary },
            downloadsProvider = { downloadsController.downloads.value },
            downloadedRecordToTrack = { downloadsController.downloadedRecordToAndroidTrack(it) },
            isDownloadedProvider = { downloadsController.downloadManager.isDownloaded(it) },
            shelvesProvider = { searchExploreController.homeExploreState.value.shelves },
            exploreShelvesProvider = { searchExploreController.homeExploreState.value.exploreShelves },
            radioMixShelvesProvider = { searchExploreController.homeExploreState.value.radioMixShelves },
            moodCategoryShelvesProvider = { searchExploreController.homeExploreState.value.moodCategoryShelves },
            searchTracksProvider = { searchExploreController.searchState.value.tracks },
            activeTrackProvider = { playbackController.playbackState.value.activeTrack },
            queueProvider = { playbackController.playbackState.value.queue },
            originalQueueProvider = { playbackController.playbackState.value.originalQueue },
            queueIndexProvider = { playbackController.playbackState.value.queueIndex },
            isPlayingProvider = { playbackController.playbackState.value.isPlaying },
            shuffleEnabledProvider = { playbackController.playbackState.value.shuffleEnabled },
            shuffledPlaylistIdsProvider = { playbackController.playbackState.value.shuffledPlaylistIds },
            activeQueuePlaylistIdProvider = { playbackController.activeQueuePlaylistId },
            onUpdatePlaybackShuffleAndQueue = { shuffle, queue, origQueue, idx, plIds ->
                playbackController.updateShuffleAndQueueFromLibrary(shuffle, queue, origQueue, idx, plIds)
            },
            onPlayTrack = { track, queueList, preserveOrder, explicitIdx, origOverride, startInVideoMode ->
                playbackController.playTrack(track, queueList, preserveOrder, explicitIdx, origOverride, startInVideoMode)
            },
            onToggleGlobalShuffle = { playbackController.toggleShuffle() },
            onStageCrossfadeNextIfEligible = { playbackController.stageCrossfadeNextIfEligible() },
            onSyncRemoteQueueIfConnected = { q, idx, play ->
                ecosystemController.syncRemoteQueueIfConnected(q, idx, play)
            },
            onDownloadTrack = { downloadsController.downloadTrack(it) },
            onDownloadCollection = { tracks, id -> downloadsController.downloadCollection(tracks, id) },
            isCollectionSyncedProvider = { downloadsController.downloadManager.isCollectionSynced(it) },
            onCollectionTracksAdded = { collectionId, tracks ->
                downloadsController.onTracksAddedToCollection(collectionId, tracks)
            },
            onCollectionTrackRemoved = { collectionId, trackId ->
                downloadsController.onTrackRemovedFromCollection(collectionId, trackId)
            },
            onReconcileSyncedCollection = { collectionId, tracks ->
                downloadsController.reconcileSyncedCollection(collectionId, tracks)
            },
            onAutoDownloadLikedTrack = { track ->
                downloadsController.downloadTrack(
                    track,
                    collectionId = dev.sonata.android.data.SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID,
                )
            },
            onDetachLikedAutoDownload = { trackId ->
                downloadsController.detachLikedTrackAndPruneIfOrphaned(trackId)
            },
            onSyncLikedAutoDownloads = { tracks, pruneRemoved ->
                downloadsController.syncLikedMusicAutoDownloads(tracks, pruneRemoved = pruneRemoved)
            },
            onTriggerSmartOfflineSync = { downloadsController.triggerSmartOfflineSync(it) },
            onOpenMoodCategory = { title, id, params -> searchExploreController.openMoodCategory(title, id, params) },
            onClearMoodCategory = { searchExploreController.clearMoodStateForOverlay() },
            onSearchFallback = { q -> searchExploreController.search(q) },
            onPrefetchTracks = { tracks, delayMs -> playbackController.prefetchStreams(tracks, delayMs = delayMs) },
            onCancelPrefetch = { playbackController.cancelPrefetch() },
            onFilterHomeShelvesDisliked = { dislikedIds -> searchExploreController.filterDislikedShelves(dislikedIds) },
            onRateLimitError = { searchExploreController.handleRateLimitIfNeeded(it) },
            cacheDirProvider = { getApplication<Application>().cacheDir },
            activeProviderKeyProvider = { authEngineController.authState.value.activeProvider.toKey() },
        )
    }

    internal val videoRadioController: VideoAndRadioController by lazy {
        VideoAndRadioController(
            scope = viewModelScope,
            preferences = preferences,
            downloadManager = downloadsController.downloadManager,
            playbackGeneration = playbackController.playbackGeneration,
            playbackClock = playbackController.playbackClock,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            playbackStateProvider = { playbackController.playbackState.value },
            controllerProvider = { playbackController.controller },
            downloadsProvider = { downloadsController.downloads.value },
            downloadedRecordToTrack = { downloadsController.downloadedRecordToAndroidTrack(it) },
            localTracksProvider = { serversController.serversState.value.localMusicLibrary.tracks },
            personalPlaylistsProvider = { libraryController.libraryState.value.personalPlaylists },
            serverSnapshotsProvider = { serversController.serversState.value.serverSourceSnapshots },
            dislikedTrackIdsProvider = { libraryController.libraryState.value.dislikedTrackIds },
            likedTrackIdsProvider = { libraryController.libraryState.value.likedTrackIds },
            lastPlayedProvider = { libraryController.lastPlayedTracks.value },
            shelvesProvider = { searchExploreController.homeExploreState.value.shelves },
            exploreShelvesProvider = { searchExploreController.homeExploreState.value.exploreShelves },
            radioMixShelvesProvider = { searchExploreController.homeExploreState.value.radioMixShelves },
            buildPreferredArtists = { playbackController.buildPreferredArtists() },
            selectDistinctArtistIds = { tracks, max -> playbackController.selectDistinctArtistIds(tracks, max) },
            isGenerationActive = { gen, id -> playbackController.isGenerationActive(gen, id) },
            applyAudioSettings = { playbackController.applyAudioSettings(it) },
            stageCrossfadeNextIfEligible = { playbackController.stageCrossfadeNextIfEligible() },
            cancelCrossfadeJobsAndAudio = { playbackController.cancelCrossfadeJobsAndAudio() },
            cancelUpgradeJob = { playbackController.upgradeJob?.cancel() },
            clearUpgradingQualityFlag = { playbackController.clearUpgradingQualityFlag() },
            updateStreamBadge = { playbackController.updateStreamBadge(it) },
            setBaseStreamBadge = { id, badge -> playbackController.setBaseStreamBadge(id, badge) },
            resolveDisplayBadgeForTrack = { id, badge -> playbackController.resolveDisplayBadgeForTrack(id, badge) },
            getCachedStream = { playbackController.getCachedStream(it) },
            putCachedStream = { id, stream -> playbackController.putCachedStream(id, stream) },
            buildMediaItem = { track, stream -> playbackController.buildMediaItem(track, stream) },
            buildOfflineMediaItem = { track, uri -> playbackController.buildOfflineMediaItem(track, uri) },
            resolveReplayGainForOfflineUri = { track, uri, gen ->
                playbackController.resolveReplayGainForOfflineUri(track, uri, gen)
            },
            launchBackgroundQualityUpgrade = { gen, eng, track, stream ->
                playbackController.launchBackgroundQualityUpgrade(gen, eng, track, stream)
            },
            ensureCanvasIfMissing = { track, gen -> playbackController.ensureCanvasIfMissing(track, gen) },
            onPlayTrack = { first, queue -> playbackController.playTrack(first, queue) },
            supportsMusicVideoProvider = { authEngineController.authState.value.capabilities.supportsMusicVideo },
        )
    }

    internal val playbackController: PlaybackQueueController by lazy {
        PlaybackQueueController(
            application = application,
            scope = viewModelScope,
            preferences = preferences,
            prefs = prefs,
            downloadManager = downloadsController.downloadManager,
            scrobbleAndStatsTracker = scrobbleAndStatsTracker,
            engineProvider = { authEngineController.requireEngineOrNull() },
            engineUnavailableMessage = { authEngineController.engineUnavailableMessage() },
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            signedInProvider = { authEngineController.authState.value.signedIn },
            serversProvider = { serversController.serversState.value.servers },
            downloadsProvider = { downloadsController.downloads.value },
            collectionBrowseIdProvider = { libraryController.detailState.value.collectionBrowseId },
            collectionTracksProvider = { libraryController.detailState.value.collectionTracks },
            shelvesProvider = { searchExploreController.homeExploreState.value.shelves },
            likedTrackIdsProvider = { libraryController.libraryState.value.likedTrackIds },
            dislikedTrackIdsProvider = { libraryController.libraryState.value.dislikedTrackIds },
            dislikedTracksProvider = { libraryController.libraryState.value.dislikedTracks },
            lastPlayedProvider = { libraryController.lastPlayedTracks.value },
            trackCollectionContextMap = libraryController.trackCollectionContext,
            resolveLocalContentUri = { serversController.resolveLocalContentUri(it) },
            resolveLocalInitialBadge = { serversController.resolveLocalInitialBadge(it) },
            resolveYtmVideoIdForTrack = { eng, track -> libraryController.resolveYtmVideoIdForTrack(eng, track) },
            onRecordLastPlayed = { libraryController.recordLastPlayed(it) },
            onMergeYtmHistory = { libraryController.mergeYtmListeningHistory(it) },
            onRateLimitError = { searchExploreController.handleRateLimitIfNeeded(it) },
            autoDataProviderProvider = { autoDataProvider },
            onPlayAutoMediaId = { ecosystemController.playAutoMediaId(it) },
            isRemoteConnectActive = { ecosystemController.isRemoteConnectActive() },
            isRemotePlaying = { ecosystemController.connectController.state.value.remoteState?.isPlaying == true },
            remotePeerNameProvider = { ecosystemController.connectController.state.value.activePeer?.deviceName.orEmpty() },
            onRemoteTransferQueue = { queue, idx ->
                ecosystemController.connectController.transferQueue(
                    tracks = queue,
                    startIndex = idx,
                    positionMs = 0L,
                    playWhenReady = true,
                )
            },
            onRemoteNext = { ecosystemController.connectPlaybackRouter.nextTrack {} },
            onRemotePrev = { ecosystemController.connectPlaybackRouter.prevTrack {} },
            onRemoteTogglePlayPause = { cur -> ecosystemController.connectPlaybackRouter.togglePlayPause(cur) {} },
            onRemoteSeekTo = { pos -> ecosystemController.connectPlaybackRouter.seekTo(pos) {} },
            onRemotePause = { ecosystemController.connectPlaybackRouter.pause() },
            onMarkPendingRemoteTransfer = { ecosystemController.markPendingRemoteTransfer(it) },
            onSyncRemoteQueueIfConnected = { q, idx, play -> ecosystemController.syncRemoteQueueIfConnected(q, idx, play) },
            onNotifyDiscordSeek = { ecosystemController.notifyDiscordSeek() },
            onDispatchScrobbleNowPlaying = { ecosystemController.dispatchScrobbleNowPlaying(it) },
            onDispatchScrobbleSubmit = { t, ts -> ecosystemController.dispatchScrobbleSubmit(t, ts) },
            onDispatchRecordListeningStat = { t, src, secs, at ->
                ecosystemController.dispatchRecordListeningStat(t, src, secs, at)
            },
            videoModeEnabledProvider = { videoRadioController.videoState.value.videoModeEnabled },
            videoCandidateNullProvider = { videoRadioController.videoState.value.musicVideoCandidate == null },
            onClearVideoState = { videoRadioController.clearVideoState() },
            onClearVideoCandidateOnPersonalOnly = { videoRadioController.clearVideoCandidateOnPersonalOnly() },
            onProbeMusicVideoForTrack = { track, gen -> videoRadioController.probeMusicVideoForTrack(track, gen) },
            onStartDirectVideoMode = { track, gen, onFallback ->
                videoRadioController.startDirectVideoMode(track, gen, onFallback)
            },
            onToggleLikeTrack = { trackId -> libraryController.toggleStarTrack(trackId) },
            onExtensionVerificationRequired = { extId, authUrl, retryTrack ->
                offerExtensionVerification(PendingExtensionVerificationUi(
                    extId, authUrl,
                    retryTrack.takeIf { playbackController.playbackState.value.activeTrack?.id == it.id },
                    playbackGeneration = playbackController.playbackGeneration.current,
                ))
            },
            onAutoDownloadFlacTrack = { track ->
                downloadsController.downloadTrack(track)
            },
            activeProviderKeyProvider = { authEngineController.authState.value.activeProvider.toKey() },
        )
    }

    data class PendingExtensionVerificationUi(
        val extensionId: String,
        val authUrl: String,
        val retryTrack: AndroidTrack?,
        val retrySearch: Boolean = false,
        val trySilently: Boolean = true,
        val userInitiated: Boolean = false,
        val networkRevision: Long = 0L,
        val playbackGeneration: Long? = null,
    )

    private val _pendingExtensionVerification = MutableStateFlow<PendingExtensionVerificationUi?>(null)
    val pendingExtensionVerification: StateFlow<PendingExtensionVerificationUi?> =
        _pendingExtensionVerification.asStateFlow()

    fun refreshSearchExtensionProviders() = searchExploreController.refreshAvailableExtensionProviders()

    fun selectSearchExtensionProvider(extId: String?) = searchExploreController.selectExtensionProvider(extId)

    @Volatile private var extensionVerificationPausedUntil = 0L
    @Volatile private var extensionGrantExchangeInFlight = false
    private val extensionVerificationLock = Any()
    private val extensionMaintenanceWake = Channel<Unit>(Channel.CONFLATED)

    fun onAppForegrounded() {
        extensionMaintenanceWake.trySend(Unit)
    }

    fun requestExtensionVerification(extensionId: String, authUrl: String) {
        extensionVerificationPausedUntil = 0L
        offerExtensionVerification(
            PendingExtensionVerificationUi(
                extensionId = extensionId,
                authUrl = authUrl,
                retryTrack = null,
                trySilently = false,
                userInitiated = true,
            ),
        )
    }

    fun openInteractiveExtensionVerification() {
        extensionVerificationPausedUntil = 0L
        _pendingExtensionVerification.update { current ->
            current?.copy(trySilently = false, userInitiated = true)
        }
    }

    private fun offerExtensionVerification(request: PendingExtensionVerificationUi) {
        synchronized(extensionVerificationLock) {
            if (!request.userInitiated &&
                (extensionGrantExchangeInFlight || SystemClock.elapsedRealtime() < extensionVerificationPausedUntil)
            ) return
            val current = _pendingExtensionVerification.value
            if (current == null) {
                _pendingExtensionVerification.value = request
            } else if (current.extensionId == request.extensionId) {
                _pendingExtensionVerification.value = current.copy(
                    retryTrack = request.retryTrack ?: current.retryTrack,
                    retrySearch = request.retrySearch || current.retrySearch,
                    trySilently = if (request.userInitiated) false else current.trySilently,
                    userInitiated = request.userInitiated || current.userInitiated,
                    playbackGeneration = request.playbackGeneration ?: current.playbackGeneration,
                )
            }
        }
    }

    fun dismissExtensionVerification() {
        extensionVerificationPausedUntil = SystemClock.elapsedRealtime() + 1_800_000L
        _pendingExtensionVerification.value = null
    }

    private suspend fun acceptBrowserGrant(callback: String) {
        val active = _pendingExtensionVerification.value
        if (active != null) {
            if (extensionCallbackMatchesChallenge(callback, active.authUrl)) {
                completeExtensionVerification(active.extensionId, active.authUrl, callback)
            }
            return
        }
        // On a cold return, match the persisted challenge before opening any WebView.
        val engine = authEngineController.requireEngineOrNull() ?: return
        val installed = org.json.JSONObject(engine.extensionsSnapshotJson()).optJSONArray("installed") ?: return
        for (i in 0 until installed.length()) {
            val ext = installed.optJSONObject(i) ?: continue
            val url = ext.optString("pendingAuthUrl")
            if (!ext.optBoolean("enabled") || !extensionCallbackMatchesChallenge(callback, url)) continue
            val id = ext.getString("id")
            offerExtensionVerification(PendingExtensionVerificationUi(id, url, null))
            completeExtensionVerification(id, url, callback)
            return
        }
    }

    private suspend fun watchExtensionSessions() {
        val connectivity = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wake = Channel<Unit>(Channel.CONFLATED)
        fun onlineNetwork(): Network? = connectivity.activeNetwork?.takeIf {
            connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
        val initial = onlineNetwork()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var validated: Network? = initial

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    if (validated == network) validated = null
                } else if (validated != network) {
                    validated = network
                    wake.trySend(Unit)
                }
            }

            override fun onLost(network: Network) {
                if (validated == network) validated = null
            }
        }
        val registered = runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isSuccess
        try {
            while (currentCoroutineContext().isActive) {
                if (onlineNetwork() != null) runSuspendCatching { maintainExtensionSessions() }
                val networkReconnected = withTimeoutOrNull(60_000L) {
                    kotlinx.coroutines.selects.select<Boolean> {
                        wake.onReceive { true }
                        extensionMaintenanceWake.onReceive { false }
                    }
                }
                if (networkReconnected == true) {
                    runSuspendCatching { reconnectPendingVerification() }
                }
            }
        } finally {
            if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
            wake.close()
        }
    }

    private suspend fun reconnectPendingVerification() {
        val active = _pendingExtensionVerification.value ?: return
        val engine = authEngineController.requireEngineOrNull() ?: return
        // The native coordinator reuses live challenges and replaces expired ones.
        val result = engine.extensionsStartVerificationJson(active.extensionId)
        val url = if (result == "null") null else org.json.JSONObject(result).getString("authUrl")
        _pendingExtensionVerification.update { current ->
            if (current == null || current.extensionId != active.extensionId || current.authUrl != active.authUrl) {
                current
            } else if (url == null) {
                null
            } else {
                current.copy(authUrl = url, networkRevision = current.networkRevision + 1)
            }
        }
    }

    private suspend fun maintainExtensionSessions() {
        val engine = authEngineController.requireEngineOrNull() ?: return
        val snapshot = runSuspendCatching { engine.extensionsSnapshotJson() }.getOrNull() ?: return
        val installed = runCatching { org.json.JSONObject(snapshot).optJSONArray("installed") }.getOrNull() ?: return
        var hasSignedSessionExtension = false
        for (i in 0 until installed.length()) {
            val extension = installed.optJSONObject(i) ?: continue
            if (!extension.optBoolean("enabled") || !extension.optBoolean("requiresSignedSession")) continue
            hasSignedSessionExtension = true
            // Installation and explicit Reset Session require a user-initiated first verification.
            if (!extension.optBoolean("sessionPresent") && !extension.optBoolean("sessionAuthenticated") &&
                extension.optString("pendingAuthUrl").let { it.isBlank() || it == "null" }
            ) continue
            // Refresh authenticated sessions even while a different gateway needs interaction.
            // New challenges are serialized so multiple extensions cannot replace the active callback.
            if (!extension.optBoolean("sessionAuthenticated") &&
                (_pendingExtensionVerification.value != null || extensionGrantExchangeInFlight || SystemClock.elapsedRealtime() < extensionVerificationPausedUntil)
            ) continue
            val id = extension.optString("id")
            val result = runSuspendCatching { engine.extensionsStartVerificationJson(id) }.getOrNull() ?: continue
            val pending = runCatching { org.json.JSONObject(result) }.getOrNull() ?: continue
            val url = pending.optString("authUrl")
            if (url.isNotBlank() && _pendingExtensionVerification.value == null) {
                offerExtensionVerification(PendingExtensionVerificationUi(id, url, null))
            }
        }
        dev.sonata.android.data.ExtensionSessionKeepAliveScheduler.syncSchedule(
            getApplication(),
            enabled = hasSignedSessionExtension,
        )
    }

    fun completeExtensionVerification(extensionId: String, authUrl: String, grantOrUrl: String) {
        val current = synchronized(extensionVerificationLock) {
            val pending = _pendingExtensionVerification.value ?: return
            if (pending.extensionId != extensionId || pending.authUrl != authUrl || extensionGrantExchangeInFlight) return
            extensionGrantExchangeInFlight = true
            _pendingExtensionVerification.value = null
            pending
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val engine = authEngineController.requireEngineOrNull() ?: return@launch
                runSuspendCatching { engine.extensionsCompleteGrantJson(current.extensionId, grantOrUrl) }
                    .onSuccess {
                        extensionVerificationPausedUntil = 0L
                        dev.sonata.android.data.ExtensionSessionKeepAliveScheduler.syncSchedule(
                            getApplication(),
                            enabled = true,
                        )
                        _statusMessage.value = uiStrings().extensionSessionVerified
                        playbackController.clearStreamCache()
                        if (current.retryTrack == null) {
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                playbackController.retryLosslessPlayback(engine)
                            }
                        }
                        downloadsController.retryLosslessRepairs()
                        if (current.retrySearch) {
                            searchExploreController.search()
                        }
                        current.retryTrack?.let { retry ->
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                if (current.playbackGeneration == playbackController.playbackGeneration.current &&
                                    playbackController.playbackState.value.activeTrack?.id == retry.id
                                ) {
                                    val pb = playbackController.playbackState.value
                                    if (pb.isPlaying || playbackController.playbackClock.positionMs > 0L) {
                                        playbackController.retryLosslessPlayback(engine)
                                    } else {
                                        playbackController.playTrack(
                                            retry,
                                            pb.queue.ifEmpty { listOf(retry) },
                                        )
                                    }
                                }
                            }
                        }
                        extensionMaintenanceWake.trySend(Unit)
                    }
                    .onFailure {
                        extensionVerificationPausedUntil = SystemClock.elapsedRealtime() + 300_000L
                        _statusMessage.value = uiStrings().extensionVerificationFailed
                    }
            } finally {
                extensionGrantExchangeInFlight = false
            }
        }
    }

    // Exposed focused StateFlow slices
    val playbackState: StateFlow<PlaybackUiState> get() = playbackController.playbackState
    val lyricsState: StateFlow<LyricsUiState> get() = playbackController.lyricsState
    val videoState: StateFlow<VideoModeUiState> get() = videoRadioController.videoState
    val searchState: StateFlow<SearchUiState> get() = searchExploreController.searchState
    val homeExploreState: StateFlow<HomeExploreUiState> get() = searchExploreController.homeExploreState
    val libraryState: StateFlow<LibraryUiState> get() = libraryController.libraryState
    val collectionDetailState: StateFlow<CollectionDetailUiState> get() = libraryController.detailState
    val serversState: StateFlow<ServersSourcesUiState> get() = serversController.serversState
    val serverBrowserState: StateFlow<ServerBrowserState> get() = serversController.serverBrowserState
    val authState: StateFlow<AuthUiState> get() = authEngineController.authState
    val ecosystemState: StateFlow<EcosystemStatsUiState> get() = ecosystemController.ecosystemState
    val updateState: StateFlow<UpdateUiState> get() = ecosystemController.updateState

    val playbackClock: PlaybackClockState get() = playbackController.playbackClock
    val downloadManager: SonataDownloadManager get() = downloadsController.downloadManager
    val downloads: StateFlow<List<DownloadedTrackRecord>> get() = downloadsController.downloads
    val activeDownloads: StateFlow<Map<String, ActiveDownload>> get() = downloadsController.activeDownloads
    val downloadsTotalBytes: StateFlow<Long> get() = downloadsController.downloadsTotalBytes
    val syncedCollectionIds: StateFlow<Set<String>> get() = downloadsController.syncedCollectionIds
    val queuedTrackIds: StateFlow<Set<String>> get() = downloadsController.queuedTrackIds
    val activeDownloadCollectionIds: StateFlow<Set<String>> get() = downloadsController.activeDownloadCollectionIds
    val smartSyncStatus: StateFlow<SmartSyncStatus> get() = downloadsController.smartSyncStatus
    val losslessUpgradeStatus: StateFlow<dev.sonata.android.data.LosslessUpgradeStatus> get() = downloadsController.losslessUpgradeStatus
    val currentCanvas: StateFlow<CanvasMedia?> get() = playbackController.currentCanvas
    val audioPipelineInfo: StateFlow<AudioPipelineInfo> = AudioPipelineBus.info
    val mixingState: StateFlow<MixingVisualState> = PlaybackAudioBridge.mixingState
    val settingsState: StateFlow<SonataSettingsState> get() = preferences.state
    val sleepTimerRemainingMinutes: StateFlow<Int?> get() = playbackController.sleepTimerRemainingMinutes
    val activeLyricsSource: StateFlow<String> get() = playbackController.activeLyricsSource
    val lastPlayedTracks: StateFlow<List<AndroidTrack>> get() = libraryController.lastPlayedTracks
    val connectState: StateFlow<ConnectUiState> get() = ecosystemController.connectState
    val discordStatus: StateFlow<DiscordRpcStatus> get() = ecosystemController.discordStatus
    val discordConnected: StateFlow<Boolean> get() = ecosystemController.discordConnected

    internal val autoDataProvider: LiveAutoDataProvider by lazy {
        LiveAutoDataProvider(
            likedTracksProvider = {
                libraryController.likedTracksCache.ifEmpty {
                    val likedIds = libraryController.libraryState.value.likedTrackIds
                    (searchExploreController.homeExploreState.value.tracks + libraryController.lastPlayedTracks.value)
                        .filter { it.id in likedIds }
                        .distinctBy { it.id }
                }
            },
            playlistsProvider = { libraryController.libraryState.value.playlists },
            playlistTracksProvider = { playlistId ->
                when {
                    playlistId == DOWNLOADS_PLAYLIST_ID ->
                        downloadsController.downloads.value.map { downloadsController.downloadedRecordToAndroidTrack(it) }
                    playlistId.startsWith(dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX) ->
                        libraryController.personalPlaylistsCache.firstOrNull { it.id == playlistId }?.tracks.orEmpty()
                    playlistId.startsWith(LOCAL_PLAYLIST_PREFIX) -> libraryController.getLocalPlaylistTracks(playlistId)
                    else -> libraryController.getAutoPlaylistTracks(playlistId)
                }
            },
            downloadedTracksProvider = {
                downloadsController.downloads.value.map { downloadsController.downloadedRecordToAndroidTrack(it) }
            },
            localTracksProvider = {
                serversController.serversState.value.localMusicLibrary.tracks.map { it.toAndroidTrack() }
            },
            recentTracksProvider = { libraryController.lastPlayedTracks.value },
            fallbackTracksProvider = {
                searchExploreController.homeExploreState.value.tracks +
                    libraryController.detailState.value.collectionTracks
            },
        )
    }

    private val widgetLyricOffsetRevision = MutableStateFlow(0)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            for (callback in ExtensionVerificationBrowser.callbacks) {
                runSuspendCatching { acceptBrowserGrant(callback) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) { watchExtensionSessions() }
        val displayManager = application.getSystemService(DisplayManager::class.java)
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val supports120Hz = defaultDisplay?.supportedModes?.any { it.refreshRate >= 115f } ?: false
        val initialSettings = preferences.state.value
        val resolvedFps = if (initialSettings.fpsLimit >= 120 && supports120Hz) 120 else 60

        _statusMessage.value = uiStrings().loadingYoutubeMusic
        playbackController.initInitialPlaybackFlags(initialSettings)
        ecosystemController.applyInitialVisualAndStats(
            supports120Hz = supports120Hz,
            fpsLimit = resolvedFps,
            liquidGlassEnabled = initialSettings.liquidGlassEnabled,
            installedVersionName = "1.0.0",
        )
        viewModelScope.launch(Dispatchers.IO) {
            SmbClient.initCacheDir(application.cacheDir)
            val loadedSettings = preferences.ensureLoadedState()
            preferences.hasDiscordToken()
            ecosystemController.ensureConnectDeviceIdInitialized()
            val shouldEnableConnect = loadedSettings.connectEnabled || ecosystemController.hasSavedCompanion()
            if (shouldEnableConnect && !loadedSettings.connectEnabled) {
                ecosystemController.setConnectEnabled(true)
            } else {
                ecosystemController.applyConnectEnabledRuntime(shouldEnableConnect)
            }
        }
        observePreferences(supports120Hz)
        observeOutputDeviceAutoEq()
        observeWidgetPlaybackState()
        playbackController.startObservers()
        ecosystemController.startObservers()
        startColdLaunchBootstrap(application, supports120Hz)
    }

    internal fun uiStrings(): SonataStrings = resolveSonataStrings(preferences.state.value.appLanguage)

    private fun resolveEffectiveLanguageCode(appLanguage: AppLanguage): String = when (appLanguage) {
        AppLanguage.TURKISH -> "tr"
        AppLanguage.RUSSIAN -> "ru"
        AppLanguage.ENGLISH -> "en"
        AppLanguage.SYSTEM -> when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
            "tr" -> "tr"
            "ru" -> "ru"
            else -> "en"
        }
    }

    private fun ensureEngineBootstrapIfFailed() {
        if (authEngineController.shouldRestartBootstrap()) {
            startColdLaunchBootstrap(getApplication(), ecosystemController.ecosystemState.value.supports120Hz)
        }
    }

    private fun observeWidgetPlaybackState() {
        viewModelScope.launch {
            val clock = snapshotFlow {
                Triple(playbackClock.positionMs / 1_000L, playbackClock.durationMs, playbackClock.seekDiscontinuity)
            }
            val likes = libraryState.map { it.likedTrackIds }.distinctUntilChanged()
            combine(playbackState, clock, likes) { state, (seconds, duration, seek), likedIds ->
                val track = state.activeTrack
                val snapshot = WidgetPlaybackSnapshot(
                    trackId = track?.id.orEmpty(),
                    title = track?.title.orEmpty(),
                    artist = track?.artist.orEmpty(),
                    album = track?.album.orEmpty(),
                    artworkUrl = track?.thumbnailUrl,
                    isPlaying = state.isPlaying,
                    hasNext = state.hasNext,
                    hasPrevious = state.hasPreviousInQueue,
                    positionMs = if (state.isRemoteConnectActive) seconds * 1_000L else 0L,
                    durationMs = if (state.isRemoteConnectActive) duration else (track?.durationSecs?.toLong() ?: 0L) * 1_000L,
                    isLiked = track?.id?.let(likedIds::contains) == true,
                    shuffleEnabled = state.shuffleEnabled,
                    repeatMode = state.repeatMode,
                )
                Triple(snapshot, state.isRemoteConnectActive, seek.takeIf { state.isRemoteConnectActive })
            }.distinctUntilChanged().collect { (snapshot, useAppClock, appSeek) ->
                SonataWidgetUpdater.onPlaybackStateChanged(
                    getApplication(),
                    if (useAppClock) snapshot.copy(
                        positionMs = playbackClock.positionMs,
                        sampledAtElapsedMs = SystemClock.elapsedRealtime(),
                    ) else snapshot,
                    useAppClock,
                    appSeek,
                )
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val offsets = preferences.state.map { it.lyricsOffsetMs }.distinctUntilChanged()
            val videoMode = videoState.map { it.videoModeEnabled }.distinctUntilChanged()
            combine(lyricsState, offsets, videoMode, widgetLyricOffsetRevision) { lyrics, offset, video, _ ->
                val trackId = lyrics.trackId ?: return@combine null
                val key = trackLyricOffsetStorageKey(trackId, video)
                WidgetLyrics.from(trackId, lyrics.lyrics, offset + preferences.getTrackLyricOffsetMs(key))
            }.distinctUntilChanged().collect { timeline ->
                if (timeline != null) SonataWidgetUpdater.onLyricsChanged(getApplication(), timeline)
            }
        }
    }

    private fun observeOutputDeviceAutoEq() {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) { preferences.ensureLoadedState() }
            PlaybackAudioBridge.activeOutputDevice.collect { device ->
                applyAutoEqForDeviceIfNeeded(device.id)
            }
        }
    }

    internal fun applyAutoEqForDeviceIfNeeded(deviceId: String, force: Boolean = false) {
        val cleanId = deviceId.trim()
        if (cleanId.isEmpty()) return
        val currentSettings = preferences.state.value
        if (!currentSettings.deviceAutoEqEnabled) return
        if (!force && cleanId == lastAutoEqDeviceId) return
        lastAutoEqDeviceId = cleanId
        val resolved = SonataPreferences.resolveAutoEqForDevice(currentSettings, cleanId) ?: return
        preferences.update { state ->
            val nextEq = state.toEqualizerState()
                .copy(enabled = resolved.eqEnabled)
                .withBandGains(resolved.bandsDb, resolved.presetName)
            PlaybackAudioBridge.applyEqualizer(nextEq)
            state.withEqualizerState(nextEq)
        }
    }

    fun updateEqualizerState(transform: (EqualizerState) -> EqualizerState) {
        preferences.update { state ->
            val nextEq = transform(state.toEqualizerState()).sanitized()
            state.withEqualizerState(nextEq)
        }
    }

    fun applyEqPreset(presetName: String) {
        val bands = SonataPreferences.resolveEqPresetBands(preferences.state.value, presetName) ?: return
        val canonical = SonataPreferences.canonicalEqPresetName(preferences.state.value, presetName) ?: presetName
        updateEqualizerState { current ->
            current.copy(enabled = true).withBandGains(bands, canonical)
        }
    }

    fun importAutoEqProfile(text: String): Boolean {
        val parsed = AutoEqParser.parse(text) ?: return false
        updateEqualizerState { current ->
            current.copy(
                enabled = true,
                bands = parsed.bands,
                preampDb = parsed.preampDb ?: current.preampDb,
                activePresetName = "Custom",
            )
        }
        return true
    }

    fun resetEqualizer() {
        updateEqualizerState { current ->
            EqualizerState(
                enabled = current.enabled,
                autoHeadroom = current.autoHeadroom,
                softLimiter = current.softLimiter,
            )
        }
    }

    fun setEqSpectrumActive(active: Boolean) {
        PlaybackAudioBridge.setEqSpectrumEnabled(active)
    }

    fun readEqSpectrum(outBands: FloatArray) {
        PlaybackAudioBridge.copyEqSpectrum(outBands)
    }

    private fun observePreferences(supports120Hz: Boolean) {
        viewModelScope.launch {
            var prevPrefs: SonataSettingsState? = null
            preferences.state.collect { prefsState ->
                val resolvedFps = if (prefsState.fpsLimit >= 120 && supports120Hz) 120 else 60
                playbackController.syncPreferences(prefsState, prevPrefs)
                ecosystemController.syncPreferenceVisualFlags(prefsState.liquidGlassEnabled, resolvedFps)
                serversController.syncPreferencesFlags(
                    personalOnlyMode = prefsState.personalOnlyMode,
                    localMusicEnabled = prefsState.localMusicEnabled,
                    attributePersonalToYtm = prefsState.attributePersonalToYtm,
                )
                _navigationState.update { nav ->
                    if (nav.personalOnlyMode == prefsState.personalOnlyMode) nav
                    else nav.copy(personalOnlyMode = prefsState.personalOnlyMode)
                }

                val previous = prevPrefs
                if (previous != null && previous.connectEnabled != prefsState.connectEnabled) {
                    ecosystemController.applyConnectEnabledRuntime(prefsState.connectEnabled)
                }
                if (previous != null && previous.connectDeviceName != prefsState.connectDeviceName) {
                    ecosystemController.connectController.updateDeviceName(prefsState.connectDeviceName)
                }
                if (previous != null && (
                        previous.localMusicEnabled != prefsState.localMusicEnabled ||
                            previous.excludeNonMusicAudio != prefsState.excludeNonMusicAudio ||
                            previous.localMusicMinDurationSecs != prefsState.localMusicMinDurationSecs ||
                            previous.localMusicFolders != prefsState.localMusicFolders
                        )
                ) {
                    if (prefsState.localMusicEnabled) serversController.scanLocalMusic()
                    else serversController.clearLocalTrackCaches()
                }
                if (previous != null && previous.personalOnlyMode != prefsState.personalOnlyMode) {
                    onPersonalOnlyModeChanged(prefsState.personalOnlyMode)
                }
                if (previous != null && previous.deviceAutoEqEnabled != prefsState.deviceAutoEqEnabled) {
                    if (prefsState.deviceAutoEqEnabled) {
                        applyAutoEqForDeviceIfNeeded(PlaybackAudioBridge.activeOutputDevice.value.id, force = true)
                    } else {
                        lastAutoEqDeviceId = null
                    }
                }
                if (previous != null && !previous.anonymousUsageStatsEnabled && prefsState.anonymousUsageStatsEnabled) {
                    viewModelScope.launch(Dispatchers.IO) {
                        ActiveUserCounter.pingIfEligible(getApplication(), enabled = true)
                    }
                }
                if (previous != null && (
                        previous.smartOfflineSyncEnabled != prefsState.smartOfflineSyncEnabled ||
                            previous.smartSyncPinnedPlaylists != prefsState.smartSyncPinnedPlaylists ||
                            previous.smartSyncLikedSongs != prefsState.smartSyncLikedSongs ||
                            previous.smartSyncWifiOnly != prefsState.smartSyncWifiOnly ||
                            previous.smartSyncIntervalHours != prefsState.smartSyncIntervalHours
                        )
                ) {
                    SmartOfflineSyncScheduler.syncSchedule(getApplication(), prefsState)
                }
                prevPrefs = prefsState

                val effectiveLang = resolveEffectiveLanguageCode(prefsState.appLanguage)
                val previousLang = lastAppliedLanguageCode
                if (previousLang != null && previousLang != effectiveLang) {
                    lastAppliedLanguageCode = effectiveLang
                    searchExploreController.clearSwrCaches()
                    libraryController.onLanguageChanged()
                    playbackController.clearStreamCache()
                    searchExploreController.lastHomeExploreFetchAtMs = 0L
                    searchExploreController.lastRadioFetchAtMs = 0L
                    viewModelScope.launch(Dispatchers.IO) {
                        val engine = authEngineController.requireEngineOrNull() ?: return@launch
                        runSuspendCatching { engine.setLanguage(effectiveLang) }
                        loadHome(forceRefresh = true)
                    }
                }
            }
        }
    }

    private fun onPersonalOnlyModeChanged(enabled: Boolean) {
        if (enabled) {
            searchExploreController.cancelJobsOnPersonalOnly()
            playbackController.onPersonalOnlyModeActivated()
            val personalHistory = libraryController.lastPlayedTracks.value.filter { isPersonalTrackId(it.id) }
            libraryController.applyPersonalOnlyLibraryClear(personalHistory)
            _statusMessage.value = dev.sonata.android.ui.i18n.sourcesStrings(preferences.state.value.appLanguage).personalOnlyModeBadge
            serversController.scanLocalMusic()
        } else {
            searchExploreController.lastHomeExploreFetchAtMs = 0L
            searchExploreController.lastRadioFetchAtMs = 0L
            libraryController.restoreHistoryOnPersonalOnlyDisabled()
            loadHome(forceRefresh = true)
            refreshRadioRateLimited(forceManual = true)
        }
    }

    @OptIn(UnstableApi::class)
    private fun startColdLaunchBootstrap(application: Application, supports120Hz: Boolean) {
        val activeDeferred = authEngineController.beginBootstrap() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                runCatching { File(application.cacheDir, "sonata/android_home.json").delete() }

                val loadedSettings = preferences.ensureLoadedState()
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    playbackController.syncPreferences(loadedSettings, null)
                }
                val initialPersonalOnly = loadedSettings.personalOnlyMode
                lastAppliedLanguageCode = resolveEffectiveLanguageCode(loadedSettings.appLanguage)
                if (!initialPersonalOnly) {
                    searchExploreController.hydrateFromSwrCacheIfEmpty()
                }
                val savedFps = if (loadedSettings.fpsLimit >= 120 && supports120Hz) 120 else 60
                val restoredSession = playbackController.loadSavedPlaybackSession(initialPersonalOnly)
                val fallbackTrack = if (restoredSession == null) {
                    playbackController.loadSavedActiveTrack(emptyList())?.takeIf {
                        !initialPersonalOnly || isPersonalTrackId(it.id)
                    }
                } else {
                    null
                }
                val restoredTrack = restoredSession?.let { it.queue.getOrNull(it.queueIndex) ?: it.queue.firstOrNull() }
                    ?: fallbackTrack
                val savedBadge = if (restoredTrack != null) prefs.getString("last_track_badge", null).orEmpty() else ""
                libraryController.latestLikedCoverUrl = prefs.getString("last_liked_cover_url", null)?.takeIf { it.isNotBlank() }
                playbackController.restoreSavedSessionIfQueueEmpty(restoredSession, fallbackTrack, savedBadge, initialPersonalOnly)
                ecosystemController.syncPreferenceVisualFlags(loadedSettings.liquidGlassEnabled, savedFps)

                launch(Dispatchers.IO) {
                    runCatching { PlaybackService.getOrCreateCache(application) }
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        playbackController.connectMediaController()
                    }
                }

                val engine: SonataEngineGateway = runCatching {
                    NativeSonataEngineGateway(
                        SonataAndroidEngine(
                            configDir = application.filesDir.absolutePath,
                            cacheDir = application.cacheDir.absolutePath,
                        ).also { eng ->
                            runCatching { eng.setJsCipherSolver(cipherSolver) }
                        },
                    )
                }.getOrElse { err ->
                    authEngineController.markBootstrapFailed(activeDeferred, err)
                    searchExploreController._homeExploreState.update { it.copy(loading = false) }
                    Log.e("SonataEngine", "Failed to initialize SonataAndroidEngine", err)
                    return@launch
                }

                val initialLangCode = resolveEffectiveLanguageCode(loadedSettings.appLanguage)
                lastAppliedLanguageCode = initialLangCode
                runSuspendCatching { engine.setLanguage(initialLangCode) }
                runSuspendCatching {
                    engine.setAudioQuality(preferences.state.value.audioQuality.toAndroidAudioQualityTier())
                }
                CanvasResolver.attachGateway(engine)
                authEngineController.markEngineReady(activeDeferred, engine)
                ecosystemController.refreshAutomixModelsStatus()
                attachedSyncEngine = engine
                SmartOfflineSyncCoordinator.attachRuntime(
                    context = application,
                    preferences = preferences,
                    downloadManager = downloadsController.downloadManager,
                    engine = engine,
                )
                SmartOfflineSyncScheduler.syncSchedule(application, loadedSettings)
                if (loadedSettings.smartOfflineSyncEnabled) {
                    val lastSyncMs = SmartOfflineSyncCoordinator.lastRunAtMs(application)
                    val intervalMs = SmartOfflineSyncScheduler.intervalMsForHours(loadedSettings.smartSyncIntervalHours)
                    if (System.currentTimeMillis() - lastSyncMs > intervalMs) {
                        triggerSmartOfflineSync(manual = false)
                    }
                }
                if (loadedSettings.anonymousUsageStatsEnabled) {
                    viewModelScope.launch(Dispatchers.IO) {
                        ActiveUserCounter.pingIfEligible(application, enabled = true)
                    }
                }

                val installedVer = runCatching {
                    application.packageManager.getPackageInfo(application.packageName, 0).versionName.orEmpty()
                }.getOrDefault("").ifBlank { "1.0.0" }
                val providerState = runCatching { engine.getActiveProviderState() }.getOrNull()
                val activeProviderKey = providerState?.activeProvider?.toKey() ?: "ytm"
                val signedIn = runCatching { engine.isSignedIn() }.getOrDefault(false)
                val cachedProfile = if (signedIn) runSuspendCatching { engine.getCachedAccountProfile() }.getOrNull() else null
                libraryController.initPinnedAndSavedFromPrefs(activeProviderKey)
                libraryController.initDislikedTracksFromPrefs()
                libraryController.initSubscribedArtistsFromPrefs()
                libraryController.initLocalLikedIdsFromPrefs(signedIn = signedIn, personalOnlyMode = loadedSettings.personalOnlyMode)
                val cachedPlaylists = if (signedIn && !loadedSettings.personalOnlyMode) {
                    runSuspendCatching { engine.getCachedLibraryPlaylists() }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val personalList = runSuspendCatching { engine.listPersonalPlaylists() }.getOrDefault(emptyList())
                val savedExternalIds = libraryController.libraryState.value.savedExternalPlaylistIds
                val ownedIds = if (signedIn) libraryController.computeOwnedPlaylistIds(cachedPlaylists, savedExternalIds) else emptySet()
                val mergedCachedPlaylists = libraryController.mergePlaylistsWithLocal(cachedPlaylists, personalList, activeProviderKey)
                val initialServers = runSuspendCatching { engine.listServers() }.getOrDefault(emptyList())
                SmbProfileRegistry.replaceAll(initialServers)
                val initialScrobbleCfg = runSuspendCatching { engine.getScrobbleConfig() }.getOrNull()
                val initialStatsSummary = runSuspendCatching {
                    engine.queryListeningStats(ecosystemController.ecosystemState.value.statsWindow)
                }.getOrNull()
                val savedHistory = storageAndHistory.loadLocalLastPlayedHistory(signedIn, activeProviderKey).let { hist ->
                    if (loadedSettings.personalOnlyMode) hist.filter { isPersonalTrackId(it.id) } else hist
                }

                authEngineController.updateAuthInitialized(
                    signedIn = signedIn,
                    accountProfile = cachedProfile,
                    providerState = providerState,
                )
                libraryController.applyInitialBootstrapLibrary(
                    personalList = personalList,
                    mergedCachedPlaylists = mergedCachedPlaylists,
                    ownedIds = ownedIds,
                    savedHistory = savedHistory,
                    shelves = searchExploreController.homeExploreState.value.shelves,
                )
                serversController.setInitialServers(initialServers)
                serversController.syncPreferencesFlags(
                    personalOnlyMode = loadedSettings.personalOnlyMode,
                    localMusicEnabled = loadedSettings.localMusicEnabled,
                    attributePersonalToYtm = loadedSettings.attributePersonalToYtm,
                )
                ecosystemController.applyInitialVisualAndStats(
                    supports120Hz = supports120Hz,
                    fpsLimit = savedFps,
                    liquidGlassEnabled = loadedSettings.liquidGlassEnabled,
                    installedVersionName = installedVer,
                    scrobbleConfig = initialScrobbleCfg,
                    statsSummary = initialStatsSummary,
                )

                if (loadedSettings.localMusicEnabled) {
                    serversController.scanLocalMusic()
                }
                searchExploreController.refreshHomeAndExploreRateLimited(forceManual = false, showBlockingSpinner = true)
                searchExploreController.refreshRadioRateLimited(forceManual = false)
                playbackController.fetchLyricsIfRestored(restoredTrack)

                launch(Dispatchers.IO) {
                    delay(2_200L)
                    ecosystemController.checkForUpdates(autoPopup = true, isManual = false)
                }
            } finally {
                if (!activeDeferred.isCompleted) {
                    authEngineController.markBootstrapFailed(activeDeferred, IllegalStateException("Bootstrap interrupted"))
                }
                authEngineController.markBootstrapFinished()
            }
        }
    }

    // Navigation & Shell Facade
    fun selectTab(tab: AndroidTab) {
        _navigationState.update { it.copy(activeTab = tab) }
        libraryController.closeCollection()
        searchExploreController.clearMoodStateForOverlay()
        playbackController.hideLyricsOnTabSwitch()
        when (tab) {
            AndroidTab.Home, AndroidTab.Explore -> searchExploreController.refreshHomeAndExploreRateLimited(forceManual = false)
            AndroidTab.Radio -> searchExploreController.refreshRadioRateLimited(forceManual = false)
            else -> Unit
        }
    }

    fun closeCollection() = libraryController.closeCollection()
    fun closeArtist() = libraryController.closeArtist()

    fun openProviderSignInPicker() {
        _navigationState.update { it.copy(showProviderSignInPicker = true, showSettingsSheet = false) }
    }

    fun dismissProviderSignInPicker() {
        _navigationState.update { it.copy(showProviderSignInPicker = false) }
    }

    fun openLoginSheet(provider: AndroidCatalogProvider = authEngineController.authState.value.activeProvider) {
        authEngineController.setLoginSheetProvider(provider)
        _navigationState.update {
            it.copy(
                showLoginSheet = true,
                showProviderSignInPicker = false,
                showSettingsSheet = false,
            )
        }
    }

    fun dismissLoginSheet() {
        _navigationState.update { it.copy(showLoginSheet = false) }
    }

    fun openSettingsSheet() {
        _navigationState.update { it.copy(showSettingsSheet = true) }
    }

    fun dismissSettingsSheet() {
        _navigationState.update { it.copy(showSettingsSheet = false) }
    }

    // Auth & Multi-Provider Switching
    fun completeLogin(cookieHeader: String) = authEngineController.completeLogin(cookieHeader)
    fun signOut() = authEngineController.signOut()
    fun switchActiveProvider(provider: AndroidCatalogProvider) = authEngineController.switchActiveProvider(provider)
    fun signOutProvider(provider: AndroidCatalogProvider) = authEngineController.signOutProvider(provider)
    fun startTidalPkceAuth(
        onReady: (uniffi.sonata_android.AndroidTidalPkceAuthStart) -> Unit,
        onError: (String) -> Unit,
    ) = authEngineController.startTidalPkceAuth(onReady, onError)
    fun completeTidalPkceAuth(redirectUrlOrCode: String, codeVerifier: String, clientUniqueKey: String) =
        authEngineController.completeTidalPkceAuth(redirectUrlOrCode, codeVerifier, clientUniqueKey)
    fun startTidalDeviceAuth(
        onSession: (uniffi.sonata_android.AndroidTidalDeviceAuthSession) -> Unit,
        onError: (String) -> Unit,
    ) = authEngineController.startTidalDeviceAuth(onSession, onError)
    suspend fun pollTidalDeviceAuthOnce(deviceCode: String) =
        authEngineController.pollTidalDeviceAuthOnce(deviceCode)
    fun signInQobuzCredentials(emailOrUsername: String, password: String) =
        authEngineController.signInQobuzCredentials(emailOrUsername, password)
    fun signInQobuzToken(userAuthToken: String) =
        authEngineController.signInQobuzToken(userAuthToken)
    fun signInDeezerArl(arl: String) =
        authEngineController.signInDeezerArl(arl)

    // Servers & Sources
    fun openServersScreen(initialServerId: String? = null) = serversController.openServersScreen(initialServerId)
    fun dismissServersScreen() = serversController.dismissServersScreen()
    fun scanLocalMusic() = serversController.scanLocalMusic()
    fun probeServerHealth(serverId: String) = serversController.probeServerHealth(serverId)
    fun runServerSpeedTest(serverId: String) = serversController.runServerSpeedTest(serverId)
    fun rescanServerSource(serverId: String) = serversController.rescanServerSource(serverId)
    fun loadServerSourceSummary(serverId: String, forceRefresh: Boolean = false) = serversController.loadServerSourceSummary(serverId, forceRefresh)
    fun clearServerTestResult() = serversController.clearServerTestResult()
    fun testServerConnection(profile: AndroidServerProfile) = serversController.testServerConnection(profile)
    fun saveServer(profile: AndroidServerProfile, onComplete: () -> Unit = {}) = serversController.saveServer(profile, onComplete)
    fun deleteServer(serverId: String) = serversController.deleteServer(serverId)
    fun setServerEnabled(serverId: String, enabled: Boolean) = serversController.setServerEnabled(serverId, enabled)
    fun openServerBrowser(server: AndroidServerProfile) = serversController.openServerBrowser(server)
    fun closeServerBrowser() = serversController.closeServerBrowser()
    fun selectServerLibrary(libraryId: String?) = serversController.selectServerLibrary(libraryId)
    fun openServerArtist(artist: AndroidHomeCard) = serversController.openServerArtist(artist)
    fun closeServerArtist() = serversController.closeServerArtist()
    fun openWebDavFolder(folderIdOrPath: String?, label: String) = serversController.openWebDavFolder(folderIdOrPath, label)
    fun navigateWebDavBack(): Boolean = serversController.navigateWebDavBack()
    fun searchInsideServer(query: String) = serversController.searchInsideServer(query)
    fun openServerAlbum(card: AndroidHomeCard) = serversController.openServerAlbum(card)

    // Settings
    fun updateSettings(transform: (SonataSettingsState) -> SonataSettingsState) {
        val oldSettings = preferences.state.value
        preferences.update(transform)
        val newSettings = preferences.state.value
        playbackController.applyAudioSettings(newSettings)
        if (oldSettings.appLanguage != newSettings.appLanguage ||
            oldSettings.themeMode != newSettings.themeMode ||
            oldSettings.widgetTheme != newSettings.widgetTheme
        ) {
            dev.sonata.android.widget.SonataWidgetUpdater.requestUpdateAll(getApplication())
        }
        if (oldSettings.crossfadeEnabled != newSettings.crossfadeEnabled ||
            oldSettings.crossfadeSeconds != newSettings.crossfadeSeconds ||
            oldSettings.automixEnabled != newSettings.automixEnabled
        ) {
            playbackController.stageCrossfadeNextIfEligible()
        }
        if (oldSettings.smartOfflineSyncEnabled != newSettings.smartOfflineSyncEnabled ||
            oldSettings.smartSyncPinnedPlaylists != newSettings.smartSyncPinnedPlaylists ||
            oldSettings.smartSyncLikedSongs != newSettings.smartSyncLikedSongs ||
            oldSettings.smartSyncWifiOnly != newSettings.smartSyncWifiOnly ||
            oldSettings.smartSyncStorageLimitGb != newSettings.smartSyncStorageLimitGb
        ) {
            SmartOfflineSyncScheduler.syncSchedule(getApplication(), newSettings)
            if (!oldSettings.smartOfflineSyncEnabled && newSettings.smartOfflineSyncEnabled) {
                triggerSmartOfflineSync(manual = false)
            }
        }
        if (!oldSettings.autoDownloadLiked && newSettings.autoDownloadLiked) {
            triggerAutoDownloadLikedSync()
        } else if (oldSettings.autoDownloadLiked && !newSettings.autoDownloadLiked) {
            downloadsController.onAutoDownloadLikedDisabled()
        }
    }

    private fun triggerAutoDownloadLikedSync() {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = if (!preferences.state.value.personalOnlyMode) {
                authEngineController.requireEngineOrNull()
            } else {
                null
            }
            val remoteLiked = if (engine != null && runCatching { engine.isSignedIn() }.getOrDefault(false)) {
                runSuspendCatching {
                    engine.fetchCollectionTracks(dev.sonata.android.data.SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)
                }.getOrNull()
            } else {
                null
            }
            if (remoteLiked != null) {
                libraryController.reconcileRemoteLikedTracks(remoteLiked)
            } else {
                val cachedLiked = libraryController.likedTracksCache
                if (cachedLiked.isNotEmpty()) {
                    downloadsController.syncLikedMusicAutoDownloads(cachedLiked, pruneRemoved = false)
                }
            }
        }
    }

    fun setSuppressVideoAudioWarning(suppress: Boolean) = updateSettings { it.copy(suppressVideoAudioQualityWarning = suppress) }

    fun getTrackLyricOffsetMs(videoId: String): Long = preferences.getTrackLyricOffsetMs(videoId)
    fun setTrackLyricOffsetMs(videoId: String, offsetMs: Long) {
        preferences.setTrackLyricOffsetMs(videoId, offsetMs)
        widgetLyricOffsetRevision.update { it + 1 }
    }

    // Downloads & Cache
    fun queryDownloadStorageStats(): SonataDownloadManager.DownloadStorageStats = downloadsController.queryDownloadStorageStats()
    fun downloadTrack(track: AndroidTrack, collectionId: String? = null) = downloadsController.downloadTrack(track, collectionId)
    fun downloadCollection(tracks: List<AndroidTrack>, collectionId: String) = downloadsController.downloadCollection(tracks, collectionId)
    fun toggleCollectionOfflineSync(tracks: List<AndroidTrack>, collectionId: String) = downloadsController.toggleCollectionOfflineSync(tracks, collectionId)
    fun triggerSmartOfflineSync(manual: Boolean = true) = downloadsController.triggerSmartOfflineSync(manual)
    fun cancelSmartOfflineSync() = downloadsController.cancelSmartOfflineSync()
    fun triggerLosslessDownloadsUpgrade() = downloadsController.triggerLosslessDownloadsUpgrade()
    fun cancelDownload(videoId: String) = downloadsController.cancelDownload(videoId)
    fun removeDownload(videoId: String) = downloadsController.removeDownload(videoId)
    fun clearAllDownloads() = downloadsController.clearAllDownloads()
    fun playDownloadedTrack(record: DownloadedTrackRecord) = downloadsController.playDownloadedTrack(record)
    fun removeTrackFromCache(videoId: String) = downloadsController.removeTrackFromCache(videoId)
    fun clearMediaCache() = downloadsController.clearMediaCache()
    fun clearImageCache() = downloadsController.clearImageCache()

    // Search & Explore
    fun onQueryChange(newQuery: String) = searchExploreController.onQueryChange(newQuery)
    fun searchDebounced(newQuery: String) = searchExploreController.searchDebounced(newQuery)
    fun loadHome(forceRefresh: Boolean = false) = searchExploreController.loadHome(forceRefresh)
    fun search(overrideQuery: String? = null) = searchExploreController.search(overrideQuery)
    fun refreshHomeAndExploreRateLimited(forceManual: Boolean = false, showBlockingSpinner: Boolean = false, forceBypassCooldown: Boolean = false) =
        searchExploreController.refreshHomeAndExploreRateLimited(forceManual, showBlockingSpinner, forceBypassCooldown)
    fun refreshRadioRateLimited(forceManual: Boolean = false) = searchExploreController.refreshRadioRateLimited(forceManual)
    fun removeRecentSearch(q: String) = searchExploreController.removeRecentSearch(q)
    fun clearRecentSearches() = searchExploreController.clearRecentSearches()
    fun selectHomeMoodChip(params: String?) = searchExploreController.selectHomeMoodChip(params)
    fun openMoodCategory(title: String, browseId: String = "", params: String = "") = searchExploreController.openMoodCategory(title, browseId, params)
    fun openMood(title: String) = searchExploreController.openMoodCategory(title)
    fun closeMoodCategory() = searchExploreController.closeMoodCategory()

    // Library, Playlists, Collections & History
    fun removeFromLastPlayed(track: AndroidTrack) = libraryController.removeFromLastPlayed(track)
    fun refreshListeningHistory() = libraryController.refreshListeningHistory()
    fun toggleStarTrack(trackId: String) = libraryController.toggleStarTrack(trackId)
    fun toggleDislikeTrack(track: AndroidTrack) = libraryController.toggleDislikeTrack(track)
    fun openDislikedSongsPlaylist() = libraryController.openDislikedSongsPlaylist()
    fun isPlaylistShuffleEnabled(browseId: String?): Boolean = libraryController.isPlaylistShuffleEnabled(browseId)
    fun togglePlaylistShuffle(browseId: String?) = libraryController.togglePlaylistShuffle(browseId)
    fun playCollectionAll(tracks: List<AndroidTrack>, browseId: String?) = libraryController.playCollectionAll(tracks, browseId)
    fun playCollectionTrack(track: AndroidTrack, tracks: List<AndroidTrack>, browseId: String?) = libraryController.playCollectionTrack(track, tracks, browseId)
    fun reorderCollectionTrack(browseId: String, fromIndex: Int, toIndex: Int) = libraryController.reorderCollectionTrack(browseId, fromIndex, toIndex)
    fun canRemoveTrackFromCollection(browseId: String?): Boolean = libraryController.canRemoveTrackFromCollection(browseId)
    fun removeTrackFromCollection(browseId: String, track: AndroidTrack) = libraryController.removeTrackFromCollection(browseId, track)
    fun openAddToPlaylist(tracks: List<AndroidTrack>) = libraryController.openAddToPlaylist(tracks)
    fun dismissAddToPlaylist() = libraryController.dismissAddToPlaylist()
    fun clearAddToPlaylistStatus() = libraryController.clearAddToPlaylistStatus()
    fun addTracksToPlaylists(tracks: List<AndroidTrack>, playlistIds: List<String>, onComplete: (Boolean, String) -> Unit = { _, _ -> }) =
        libraryController.addTracksToPlaylists(tracks, playlistIds, onComplete)
    fun createPlaylistWithTracks(title: String, tracks: List<AndroidTrack>, onComplete: (Boolean, String) -> Unit = { _, _ -> }) =
        libraryController.createPlaylistWithTracks(title, tracks, onComplete, forcePersonal = false)
    fun createPersonalPlaylist(name: String) = libraryController.createPlaylistWithTracks(title = name, tracks = emptyList(), forcePersonal = true)
    fun deletePersonalPlaylist(playlistId: String) = libraryController.deletePersonalPlaylist(playlistId)
    fun deletePlaylist(playlistId: String, title: String = "") = libraryController.deletePlaylist(playlistId, title)
    fun removeTrackFromPersonalPlaylist(playlistId: String, trackId: String) = libraryController.removeTrackFromPersonalPlaylist(playlistId, trackId)
    suspend fun exportPlaylistContent(name: String, tracks: List<AndroidTrack>, format: String): Result<String> =
        libraryController.exportPlaylistContent(name, tracks, format)
    fun importPersonalPlaylistContent(content: String, fallbackName: String) = libraryController.importPersonalPlaylistContent(content, fallbackName)
    fun deduplicatePersonalPlaylist(playlistId: String) = libraryController.deduplicatePersonalPlaylist(playlistId)
    fun reportPlaylistImportError(err: Throwable?) = libraryController.reportPlaylistImportError(err)
    fun reportPlaylistExportWriteError(errorMessage: String?) = libraryController.reportPlaylistExportWriteError(errorMessage)
    fun editPlaylist(playlistId: String, title: String?, description: String?, privacy: String?, coverBytes: ByteArray?, mimeType: String?, onComplete: (Boolean, String) -> Unit = { _, _ -> }) =
        libraryController.editPlaylist(playlistId, title, description, privacy, coverBytes, mimeType, onComplete)
    fun playCollectionShuffled(browseId: String, title: String, subtitle: String = "", coverUrl: String? = null) =
        libraryController.playCollectionShuffled(browseId, title, subtitle, coverUrl)
    fun enqueueCollectionNext(browseId: String) = libraryController.enqueueCollectionNext(browseId)
    fun enqueueCollectionLater(browseId: String) = libraryController.enqueueCollectionLater(browseId)
    fun downloadCollectionById(browseId: String) = libraryController.downloadCollectionById(browseId)
    fun playNext(track: AndroidTrack) = libraryController.playNext(track)
    fun addToQueue(track: AndroidTrack) = libraryController.addToQueue(track)
    fun toggleShuffleAndPlay(tracks: List<AndroidTrack>) = libraryController.toggleShuffleAndPlay(tracks)
    fun isCollectionPinned(browseId: String?): Boolean = libraryController.isCollectionPinned(browseId)
    fun isPlaylistSavedToLibrary(browseId: String?): Boolean = libraryController.isPlaylistSavedToLibrary(browseId)
    fun isOwnedEditablePlaylist(browseId: String?): Boolean = libraryController.isOwnedEditablePlaylist(browseId)
    fun isDeletablePlaylist(browseId: String?): Boolean = libraryController.isDeletablePlaylist(browseId)
    fun togglePinCollection(id: String, title: String, subtitle: String = "", coverUrl: String? = null, kindLabel: String = "", isAlbum: Boolean = false) =
        libraryController.togglePinCollection(id, title, subtitle, coverUrl, kindLabel, isAlbum)
    fun toggleSaveExternalPlaylist(id: String, title: String, subtitle: String = "", coverUrl: String? = null, kindLabel: String = "") =
        libraryController.toggleSaveExternalPlaylist(id, title, subtitle, coverUrl, kindLabel)
    fun openPinnedCollection(entry: PinnedCollectionEntry) = libraryController.openPinnedCollection(entry)
    fun openPlaylist(playlist: AndroidPlaylist) = libraryController.openPlaylist(playlist)
    fun openDownloadsPlaylist() = libraryController.openDownloadsPlaylist()
    fun openAlbumOrPlaylist(id: String, title: String, coverUrl: String? = null, subtitle: String? = null, kindLabel: String? = null, year: String? = null) =
        libraryController.openAlbumOrPlaylist(id, title, coverUrl, subtitle, kindLabel, year)
    fun openAlbum(albumId: String, albumTitle: String, artistName: String = "", coverUrl: String? = null, year: String? = null) =
        libraryController.openAlbum(albumId, albumTitle, artistName, coverUrl, year)
    fun openArtist(browseId: String, name: String = "") = libraryController.openArtist(browseId, name)
    fun toggleArtistSubscription(
        artistId: String,
        channelId: String? = null,
        artistName: String = "",
        thumbnailUrl: String? = null,
        subtitle: String? = null,
    ) = libraryController.toggleArtistSubscription(artistId, channelId, artistName, thumbnailUrl, subtitle)
    fun refreshFollowedArtists() = libraryController.refreshFollowedArtists()
    fun openCard(card: AndroidHomeCard, shelfTracks: List<AndroidTrack> = emptyList()) = libraryController.openCard(card, shelfTracks)

    // Playback, Lyrics, Video & Radio
    fun prefetchStreams(tracks: List<AndroidTrack>, delayMs: Long = 1_500L, cancelPrevious: Boolean = true, expectedGeneration: Long? = null) =
        playbackController.prefetchStreams(tracks, delayMs, cancelPrevious, expectedGeneration)
    fun jumpToQueueIndex(index: Int) = playbackController.jumpToQueueIndex(index)
    fun playTrack(track: AndroidTrack, queueList: List<AndroidTrack>? = null, preserveOrder: Boolean = false, explicitQueueIndex: Int? = null, originalQueueOverride: List<AndroidTrack>? = null, startInVideoMode: Boolean = false) =
        playbackController.playTrack(track, queueList, preserveOrder, explicitQueueIndex, originalQueueOverride, startInVideoMode)
    fun nextTrack() = playbackController.nextTrack()
    fun prevTrack() = playbackController.prevTrack()
    fun toggleRepeatMode() = playbackController.toggleRepeatMode()
    fun toggleShuffle() = playbackController.toggleShuffle()
    fun toggleAutoplay() = playbackController.toggleAutoplay()
    fun togglePlayPause() = playbackController.togglePlayPause()
    fun seekTo(positionMs: Long) = playbackController.seekTo(positionMs)
    fun seekToFraction(fraction: Float) = playbackController.seekToFraction(fraction)
    fun toggleLyrics() = playbackController.toggleLyrics()
    fun selectLyricsProvider(providerId: String) = playbackController.selectLyricsProvider(providerId)
    fun updateLyricsProviderOrder(newOrder: List<String>) = playbackController.updateLyricsProviderOrder(newOrder)
    fun setSleepTimer(minutes: Int?) = playbackController.setSleepTimer(minutes)

    fun startQuickRadio(seedTrack: AndroidTrack? = playbackState.value.activeTrack) = videoRadioController.startQuickRadio(seedTrack)
    fun startPersonalStation() = videoRadioController.startPersonalStation()
    fun startDiscoveryStation() = videoRadioController.startDiscoveryStation()
    fun setVideoFullscreen(fullscreen: Boolean) = videoRadioController.setVideoFullscreen(fullscreen)
    fun enableVideoMode() = videoRadioController.enableVideoMode()
    fun selectVideoQuality(preference: VideoQualityPreference, explicitHeight: Int? = null) = videoRadioController.selectVideoQuality(preference, explicitHeight)
    fun disableVideoMode() = videoRadioController.disableVideoMode()

    // Ecosystem, Stats, Connect, Automix & Updater
    fun saveDiscordToken(token: String) = ecosystemController.saveDiscordToken(token)
    fun signOutDiscord() = ecosystemController.signOutDiscord()
    fun reconnectDiscord() = ecosystemController.reconnectDiscord()
    fun playAutoMediaId(mediaId: String) = ecosystemController.playAutoMediaId(mediaId)
    fun refreshAutomixModelsStatus() = ecosystemController.refreshAutomixModelsStatus()
    fun downloadAutomixModels() = ecosystemController.downloadAutomixModels()
    fun deleteAutomixModels() = ecosystemController.deleteAutomixModels()
    fun checkForUpdates(autoPopup: Boolean = true, isManual: Boolean = true) = ecosystemController.checkForUpdates(autoPopup, isManual)
    fun openUpdateDialog() = ecosystemController.openUpdateDialog()
    fun dismissUpdateDialog() = ecosystemController.dismissUpdateDialog()
    fun cancelUpdateDownload() = ecosystemController.cancelUpdateDownload()
    fun downloadAndInstallUpdate() = ecosystemController.downloadAndInstallUpdate()
    fun openStatsScreen() = ecosystemController.openStatsScreen()
    fun dismissStatsScreen() = ecosystemController.dismissStatsScreen()
    fun selectStatsWindow(window: AndroidStatsWindow) = ecosystemController.selectStatsWindow(window)
    fun refreshListeningStats(window: AndroidStatsWindow = ecosystemController.ecosystemState.value.statsWindow) = ecosystemController.refreshListeningStats(window)
    fun saveScrobbleConfig(config: AndroidScrobbleConfig) = ecosystemController.saveScrobbleConfig(config)
    fun openConnectSheet() = ecosystemController.openConnectSheet()
    fun dismissConnectSheet() = ecosystemController.dismissConnectSheet()
    fun setConnectEnabled(enabled: Boolean) = ecosystemController.setConnectEnabled(enabled)
    fun setConnectDeviceName(name: String) = ecosystemController.setConnectDeviceName(name)
    fun refreshConnectDiscovery() = ecosystemController.refreshConnectDiscovery()
    fun requestPairConnectDevice(beacon: ConnectBeacon) = ecosystemController.requestPairConnectDevice(beacon)
    fun cancelConnectPairing() = ecosystemController.cancelConnectPairing()
    fun clearConnectError() = ecosystemController.clearConnectError()
    fun pairConnectDevice(beacon: ConnectBeacon, pin: String) = ecosystemController.pairConnectDevice(beacon, pin)
    fun connectPairedDevice(beacon: ConnectBeacon) = ecosystemController.connectPairedDevice(beacon)
    fun disconnectConnectDevice() = ecosystemController.disconnectConnectDevice()
    fun forgetConnectDevice(deviceId: String) = ecosystemController.forgetConnectDevice(deviceId)
    fun sendConnectCommand(command: ConnectCommand) = ecosystemController.sendConnectCommand(command)
    fun setConnectRemoteVolume(volume: Float) = ecosystemController.setConnectRemoteVolume(volume)
    fun transferQueueToConnectDevice() = ecosystemController.transferQueueToConnectDevice()

    @Volatile private var lastWearCacheRefreshMs: Long = 0L

    fun getLocalConnectDeviceId(): String = ecosystemController.getLocalConnectDeviceId()

    fun prepareWatchSyncHostPort(): Int = ecosystemController.ensureConnectHostPort()

    fun registerCompanionPeer(
        peerDeviceId: String,
        peerDeviceName: String,
        sharedSecret: String,
        peerHostAddress: String? = null,
        peerConnectPort: Int = 0,
        autoConnectNow: Boolean = false,
    ) = ecosystemController.registerCompanionPeer(
        peerDeviceId = peerDeviceId,
        peerDeviceName = peerDeviceName,
        sharedSecret = sharedSecret,
        peerHostAddress = peerHostAddress,
        peerConnectPort = peerConnectPort,
        autoConnectNow = autoConnectNow,
    )

    fun refreshAllCachesAfterSync(force: Boolean = true) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastWearCacheRefreshMs < WEAR_CACHE_STALE_MS) return
        lastWearCacheRefreshMs = nowMs
        loadHome(forceRefresh = true)
        refreshRadioRateLimited(forceManual = true)
        refreshListeningHistory()
    }

    fun refreshWearCachesIfStale(maxAgeMs: Long = WEAR_CACHE_STALE_MS) {
        if (preferences.state.value.connectEnabled || ecosystemController.hasSavedCompanion()) {
            ecosystemController.connectController.ensureDiscoveryRunning()
        }
        if (!authState.value.signedIn) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastWearCacheRefreshMs < maxAgeMs) return
        refreshAllCachesAfterSync(force = true)
    }

    private fun handleIncomingConnectHostCommand(cmd: ConnectCommand) {
        // Never relay an incoming LAN host command back out through a remote Connect peer.
        if (ecosystemController.isRemoteConnectActive()) {
            ecosystemController.disconnectConnectDevice()
        }
        when (cmd) {
            is ConnectCommand.Play -> {
                if (!playbackController.playbackState.value.isPlaying) {
                    playbackController.togglePlayPause()
                }
            }
            is ConnectCommand.Pause -> {
                if (playbackController.playbackState.value.isPlaying) {
                    playbackController.togglePlayPause()
                }
            }
            is ConnectCommand.Next -> playbackController.nextTrack()
            is ConnectCommand.Prev -> playbackController.prevTrack()
            is ConnectCommand.SeekAbsolute -> playbackController.seekTo(cmd.positionMs)
            is ConnectCommand.SetVolume -> {
                runCatching {
                    val am = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
                    if (am != null && max > 0) {
                        val target = (cmd.volume.coerceIn(0f, 1f) * max).roundToInt().coerceIn(0, max)
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    }
                }
            }
            is ConnectCommand.TransferQueue -> {
                if (cmd.tracks.isEmpty()) return
                val likedIds = libraryController.libraryState.value.likedTrackIds
                val tracks = cmd.tracks.map { snap ->
                    AndroidTrack(
                        id = snap.id,
                        title = snap.title,
                        artist = snap.artist,
                        album = snap.album,
                        durationSecs = snap.durationSecs.takeIf { it > 0L }?.toULong(),
                        thumbnailUrl = snap.thumbnailUrl,
                        liked = snap.id in likedIds,
                        albumId = null,
                        isExplicit = false,
                    )
                }
                val startIdx = cmd.startIndex.coerceIn(0, tracks.lastIndex)
                playbackController.playTrack(
                    track = tracks[startIdx],
                    queueList = tracks,
                    preserveOrder = true,
                    explicitQueueIndex = startIdx,
                )
                if (cmd.positionMs > 0L) {
                    viewModelScope.launch {
                        delay(350L)
                        if (!ecosystemController.isRemoteConnectActive()) {
                            playbackController.seekTo(cmd.positionMs)
                        }
                    }
                }
                if (!cmd.playWhenReady) {
                    viewModelScope.launch {
                        delay(420L)
                        if (!ecosystemController.isRemoteConnectActive() &&
                            playbackController.playbackState.value.isPlaying
                        ) {
                            playbackController.togglePlayPause()
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    override fun onCleared() {
        PlaybackAudioBridge.clearAutoProviders()
        SmartOfflineSyncCoordinator.detachRuntime(
            preferences = preferences,
            downloadManager = downloadsController.downloadManager,
            engine = attachedSyncEngine,
        )
        attachedSyncEngine = null
        CanvasResolver.detachGateway()
        playbackController.onCleared()
        videoRadioController.onCleared()
        searchExploreController.onCleared()
        libraryController.onCleared()
        serversController.clearAllJobs()
        ecosystemController.onCleared()
        cipherSolver.destroy()
        super.onCleared()
    }

    companion object {
        const val DOWNLOADS_PLAYLIST_ID = "local:downloads"
        const val DISLIKED_PLAYLIST_ID = "local:disliked"
        internal const val DISLIKED_TRACKS_PREFS_KEY = "disliked_tracks_v1"
        internal const val LOCAL_LIKED_IDS_PREFS_KEY = "local_liked_track_ids_v1"
        internal const val SUBSCRIBED_ARTISTS_PREFS_KEY = "subscribed_artists_v1"
        internal const val CUSTOM_PLAYLIST_ORDERS_PREFS_KEY = "custom_playlist_orders_v1"
        private const val LOCAL_PLAYLISTS_PREFS_NAME = "sonata_local_playlists"
        internal const val LOCAL_PLAYLISTS_KEY = "playlists_json"
        internal const val LOCAL_PLAYLIST_PREFIX = "local:pl_"
        private const val LAST_PLAYED_PREFS_NAME = "sonata_last_played_history"
        internal const val LAST_PLAYED_KEY = "tracks_json"
        internal const val GUEST_LAST_PLAYED_KEY = "last_played_guest_v1"
        internal const val ACCOUNT_LAST_PLAYED_KEY = "last_played_account_v1"
        internal const val DISMISSED_LAST_PLAYED_KEY = "dismissed_last_played_v1"
        internal const val MAX_LAST_PLAYED_HISTORY = 50
        internal const val MAX_DISMISSED_LAST_PLAYED = 250
        private const val WEAR_CACHE_STALE_MS = 15 * 60 * 1000L
        internal val YEAR_REGEX = Regex("\\b(19|20)\\d{2}\\b")
        private val KBPS_REGEX = Regex("(\\d+)\\s*kbps")
        private val PAREN_FEAT_REGEX = Regex("\\((?:feat|ft|featuring)\\b[^)]*\\)")
        private val BRACKET_TAG_REGEX = Regex("\\[[^\\]]*\\]")
        private val INLINE_FEAT_REGEX = Regex("\\s+(?:feat|ft|featuring)\\.?\\s+.*$")
        private val ARTIST_SPLIT_REGEX = Regex("\\s*(?:,|&|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|•)\\s*")
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]+")

        internal fun extractPrimaryArtistName(rawArtist: String): String {
            val clean = rawArtist
                .replace(PAREN_FEAT_REGEX, " ")
                .replace(BRACKET_TAG_REGEX, " ")
                .replace(INLINE_FEAT_REGEX, " ")
                .trim()
            if (clean.isBlank()) return ""
            val lower = clean.lowercase()
            if (lower.startsWith("tyler, the creator") || lower.startsWith("earth, wind")) {
                return clean
            }
            val first = clean.split(Regex("\\s*,\\s*|\\s+&\\s+"), limit = 2).firstOrNull()?.trim().orEmpty()
            return first.ifBlank { clean }
        }

        internal fun canonicalTrackKey(track: AndroidTrack): String {
            val cleanTitle = track.title
                .lowercase()
                .replace(PAREN_FEAT_REGEX, " ")
                .replace(BRACKET_TAG_REGEX, " ")
                .replace(INLINE_FEAT_REGEX, " ")
                .replace(NON_ALNUM_REGEX, " ")
                .trim()
            val cleanArtist = track.artist
                .lowercase()
                .replace(PAREN_FEAT_REGEX, " ")
                .replace(BRACKET_TAG_REGEX, " ")
                .split(ARTIST_SPLIT_REGEX, limit = 2)
                .firstOrNull()
                .orEmpty()
                .replace(NON_ALNUM_REGEX, " ")
                .trim()
            return if (cleanTitle.isEmpty()) track.id else "$cleanTitle|$cleanArtist"
        }

        internal fun deduplicateTracks(tracks: List<AndroidTrack>): List<AndroidTrack> {
            if (tracks.size <= 1) return tracks.filter { it.id.isNotBlank() }
            val seenIds = HashSet<String>(tracks.size)
            val seenKeys = HashSet<String>(tracks.size)
            val out = ArrayList<AndroidTrack>(tracks.size)
            for (t in tracks) {
                if (t.id.isBlank()) continue
                val key = canonicalTrackKey(t)
                if (seenIds.add(t.id) && seenKeys.add(key)) {
                    out.add(t)
                }
            }
            return out
        }

        internal fun isExcludedShelfTitle(title: String): Boolean {
            val lower = title.trim().lowercase()
            return "forgotten favorite" in lower || "unutulan favori" in lower
        }

        internal fun normalizeAndMergeHomeShelves(rawShelves: List<AndroidHomeShelf>): List<AndroidHomeShelf> {
            val visible = rawShelves
                .filterNot { isExcludedShelfTitle(it.title) }
                .map { shelf ->
                    if (shelf.tracks.size > 1) {
                        val deduped = deduplicateTracks(shelf.tracks)
                        if (deduped.size == shelf.tracks.size) shelf else shelf.copy(tracks = deduped)
                    } else {
                        shelf
                    }
                }
            return mergeNewReleaseShelves(visible)
        }

        internal fun normalizeRadioMixShelves(rawMixes: List<AndroidHomeShelf>): List<AndroidHomeShelf> {
            val seenIds = HashSet<String>()
            val seenKeys = HashSet<String>()
            return rawMixes
                .filterNot { isExcludedShelfTitle(it.title) }
                .mapNotNull { shelf ->
                    val uniqueCards = shelf.cards.filter { card ->
                        val cid = card.id.removePrefix("VL").trim()
                        val key = card.dedupeContentKey()
                        val idFresh = cid.isBlank() || seenIds.add(cid)
                        val keyFresh = key == "|" || seenKeys.add(key)
                        idFresh && keyFresh
                    }
                    if (uniqueCards.isEmpty()) null else shelf.copy(cards = uniqueCards)
                }
        }

        internal fun parseArtistFromCollectionSubtitle(subtitle: String?): String? {
            val raw = subtitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val parts = raw.split('•', '·')
                .map { it.trim() }
                .filter { part ->
                    part.isNotEmpty() &&
                        !part.equals("Album", ignoreCase = true) &&
                        !part.equals("Single", ignoreCase = true) &&
                        !part.equals("EP", ignoreCase = true) &&
                        !part.equals("Playlist", ignoreCase = true) &&
                        !YEAR_REGEX.matches(part)
                }
            return parts.firstOrNull()
        }

        internal fun backfillCollectionTracks(
            rawTracks: List<AndroidTrack>,
            id: String,
            title: String,
            subtitle: String?,
            coverUrl: String?,
        ): List<AndroidTrack> {
            val fallbackArtist = parseArtistFromCollectionSubtitle(subtitle)
            val fallbackCover = coverUrl ?: rawTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            val albumBrowseId = id.takeIf {
                it.startsWith("MPRE") || it.startsWith("OLAK") || it.startsWith("VLOLAK")
            }?.removePrefix("VL")
            return rawTracks.map { track ->
                val resolvedArtist = if (
                    (track.artist.isBlank() || track.artist.equals("Unknown Artist", ignoreCase = true)) &&
                    fallbackArtist != null
                ) {
                    fallbackArtist
                } else {
                    track.artist
                }
                val resolvedThumb = track.thumbnailUrl?.takeIf { it.isNotBlank() } ?: fallbackCover
                val resolvedAlbum = track.album.takeIf { it.isNotBlank() } ?: title
                val resolvedAlbumId = track.albumId ?: albumBrowseId
                if (resolvedArtist == track.artist &&
                    resolvedThumb == track.thumbnailUrl &&
                    resolvedAlbum == track.album &&
                    resolvedAlbumId == track.albumId
                ) {
                    track
                } else {
                    track.copy(
                        artist = resolvedArtist,
                        thumbnailUrl = resolvedThumb,
                        album = resolvedAlbum,
                        albumId = resolvedAlbumId,
                    )
                }
            }
        }

        internal fun stripRangeQueryParam(url: String): String {
            if (!url.contains("range=", ignoreCase = true)) return url
            return url
                .replace(Regex("([?&])range=[^&]*&?"), "$1")
                .trimEnd('&', '?')
        }

        internal fun parseBitrateKbps(badge: String): Int =
            Regex("(\\d{2,4})\\s*kbps", RegexOption.IGNORE_CASE)
                .find(badge)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: 0

        internal fun selectVideoQualityStream(
            qualities: List<AndroidVideoQualityStream>,
            preference: VideoQualityPreference,
            explicitHeight: Int? = null,
        ): AndroidVideoQualityStream? {
            if (qualities.isEmpty()) return null
            val sorted = qualities.sortedWith(
                compareByDescending<AndroidVideoQualityStream> { it.height.toInt() }
                    .thenByDescending { it.fps.toInt() }
                    .thenByDescending { it.bitrateBps },
            )
            if (explicitHeight != null && explicitHeight > 0) {
                return sorted.firstOrNull { it.height.toInt() == explicitHeight }
                    ?: sorted.firstOrNull { it.height.toInt() <= explicitHeight }
                    ?: sorted.lastOrNull()
            }
            val cap = preference.maxHeight ?: return sorted.firstOrNull()
            return sorted.firstOrNull { it.height.toInt() <= cap } ?: sorted.lastOrNull()
        }

        internal fun shouldAttributePersonalPlay(
            personalOnlyMode: Boolean,
            attributePersonalToYtm: Boolean,
            signedIn: Boolean,
            trackId: String,
        ): Boolean =
            !personalOnlyMode &&
                attributePersonalToYtm &&
                signedIn &&
                trackId.isNotBlank() &&
                isPersonalTrackId(trackId)

        internal fun shouldUpgradeStreamBadge(badge: String, signedIn: Boolean): Boolean {
            val lower = badge.lowercase()
            if (lower.contains("extreme") ||
                lower.contains("hi-res") ||
                lower.contains("hifi") ||
                lower.contains("flac") ||
                lower.contains("alac")
            ) {
                return false
            }
            val kbps = KBPS_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (signedIn && (kbps == null || kbps < 240)) {
                return true
            }
            if (lower.contains("opus") || lower.contains("hq")) {
                return false
            }
            if (kbps != null) return kbps < 160
            return lower.contains("standard")
        }
    }
}
