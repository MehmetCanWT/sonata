@file:kotlin.OptIn(kotlinx.coroutines.FlowPreview::class)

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
import android.util.Log
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import android.view.Display
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.ActiveUserCounter
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.AutoDownloadLikedReaction
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.CanvasResolver
import dev.sonata.android.data.DeviceAutoEqReaction
import dev.sonata.android.data.DownloadStorageLocation
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.ExtensionSessionKeepAliveScheduler
import dev.sonata.android.data.LocalMusicReaction
import dev.sonata.android.data.NativeSonataEngineGateway
import dev.sonata.android.data.PendingDiscoveryRef
import dev.sonata.android.data.SettingsReactions
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.SmartOfflineSyncCoordinator
import dev.sonata.android.data.SmartOfflineSyncScheduler
import dev.sonata.android.data.SmartSyncGateways
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataEngineGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.computeSettingsReactions
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.resolveEffectiveLanguageCode
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.data.toAndroidAudioQualityTier
import dev.sonata.android.data.toEqualizerState
import dev.sonata.android.data.withEqualizerState
import dev.sonata.android.discord.DiscordRpcStatus
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.AutoEqParser
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.resolveSonataStrings
import dev.sonata.android.viewmodel.AndroidExtensionNetworkMonitor
import dev.sonata.android.viewmodel.AppNavigationUiState
import dev.sonata.android.viewmodel.AuthAndEngineController
import dev.sonata.android.viewmodel.AuthUiSnapshot
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.EcosystemTelemetryPort
import dev.sonata.android.viewmodel.CoreControllerEnv
import dev.sonata.android.viewmodel.DownloadsController
import dev.sonata.android.viewmodel.DownloadsPort
import dev.sonata.android.viewmodel.EcosystemAndStatsController
import dev.sonata.android.viewmodel.EcosystemStatsUiState
import dev.sonata.android.viewmodel.ExtensionSessionCoordinator
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LazyEcosystemTelemetryPort
import dev.sonata.android.viewmodel.LazyDownloadsPort
import dev.sonata.android.viewmodel.LazyLibraryActionsPort
import dev.sonata.android.viewmodel.LazyPlaybackActionsPort
import dev.sonata.android.viewmodel.LazySearchExplorePort
import dev.sonata.android.viewmodel.LazySourcesPort
import dev.sonata.android.viewmodel.LazyStreamCachePort
import dev.sonata.android.viewmodel.LazyVideoModePort
import dev.sonata.android.viewmodel.LibraryActionsPort
import dev.sonata.android.viewmodel.LibraryAndPlaylistsController
import dev.sonata.android.viewmodel.addToQueue
import dev.sonata.android.viewmodel.addTracksToPlaylists
import dev.sonata.android.viewmodel.addTracksToQueue
import dev.sonata.android.viewmodel.applyInitialBootstrapLibrary
import dev.sonata.android.viewmodel.canRemoveTrackFromCollection
import dev.sonata.android.viewmodel.clearAddToPlaylistStatus
import dev.sonata.android.viewmodel.closeArtist
import dev.sonata.android.viewmodel.computeOwnedPlaylistIds
import dev.sonata.android.viewmodel.createPlaylistWithTracks
import dev.sonata.android.viewmodel.currentLikedTracksSnapshot
import dev.sonata.android.viewmodel.currentPersonalPlaylistsSnapshot
import dev.sonata.android.viewmodel.deduplicatePersonalPlaylist
import dev.sonata.android.viewmodel.deletePersonalPlaylist
import dev.sonata.android.viewmodel.deletePlaylist
import dev.sonata.android.viewmodel.dismissAddToPlaylist
import dev.sonata.android.viewmodel.downloadCollectionById
import dev.sonata.android.viewmodel.editPlaylist
import dev.sonata.android.viewmodel.enqueueCollectionLater
import dev.sonata.android.viewmodel.enqueueCollectionNext
import dev.sonata.android.viewmodel.exportPlaylistContent
import dev.sonata.android.viewmodel.getAutoPlaylistTracks
import dev.sonata.android.viewmodel.getCachedArtistPage
import dev.sonata.android.viewmodel.getLocalPlaylistTracks
import dev.sonata.android.viewmodel.importPersonalPlaylistContent
import dev.sonata.android.viewmodel.initDislikedTracksFromPrefs
import dev.sonata.android.viewmodel.initLocalLikedIdsFromPrefs
import dev.sonata.android.viewmodel.initPinnedAndSavedFromPrefs
import dev.sonata.android.viewmodel.initSavedLikedCoverUrl
import dev.sonata.android.viewmodel.initSubscribedArtistsFromPrefs
import dev.sonata.android.viewmodel.isCollectionPinned
import dev.sonata.android.viewmodel.isDeletablePlaylist
import dev.sonata.android.viewmodel.isOwnedEditablePlaylist
import dev.sonata.android.viewmodel.isPlaylistSavedToLibrary
import dev.sonata.android.viewmodel.isPlaylistShuffleEnabled
import dev.sonata.android.viewmodel.mergePlaylistsWithLocal
import dev.sonata.android.viewmodel.onCleared
import dev.sonata.android.viewmodel.openAddToPlaylist
import dev.sonata.android.viewmodel.openAlbum
import dev.sonata.android.viewmodel.openAlbumOrPlaylist
import dev.sonata.android.viewmodel.openCard
import dev.sonata.android.viewmodel.openDislikedSongsPlaylist
import dev.sonata.android.viewmodel.openDownloadsPlaylist
import dev.sonata.android.viewmodel.openPinnedCollection
import dev.sonata.android.viewmodel.openPlaylist
import dev.sonata.android.viewmodel.playCollectionAll
import dev.sonata.android.viewmodel.playCollectionShuffled
import dev.sonata.android.viewmodel.playCollectionTrack
import dev.sonata.android.viewmodel.playNext
import dev.sonata.android.viewmodel.putCachedArtistPage
import dev.sonata.android.viewmodel.reconcileRemoteLikedTracks
import dev.sonata.android.viewmodel.refreshFollowedArtists
import dev.sonata.android.viewmodel.removeFromLastPlayed
import dev.sonata.android.viewmodel.removeTrackFromCollection
import dev.sonata.android.viewmodel.removeTrackFromPersonalPlaylist
import dev.sonata.android.viewmodel.reorderCollectionTrack
import dev.sonata.android.viewmodel.reportPlaylistExportWriteError
import dev.sonata.android.viewmodel.reportPlaylistImportError
import dev.sonata.android.viewmodel.saveMixToLibrary
import dev.sonata.android.viewmodel.syncSavedMixPlaylist
import dev.sonata.android.viewmodel.toggleArtistSubscription
import dev.sonata.android.viewmodel.toggleDislikeTrack
import dev.sonata.android.viewmodel.togglePinCollection
import dev.sonata.android.viewmodel.togglePlaylistShuffle
import dev.sonata.android.viewmodel.toggleSaveExternalPlaylist
import dev.sonata.android.viewmodel.toggleShuffleAndPlay
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.NavigationUiPort
import dev.sonata.android.viewmodel.PendingExtensionVerificationUi
import dev.sonata.android.viewmodel.PersonalMixesUiState
import dev.sonata.android.viewmodel.PlaybackActionsPort
import dev.sonata.android.viewmodel.PlaybackQueueController
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.PlaylistStorageAndHistory
import dev.sonata.android.viewmodel.SearchAndExploreController
import dev.sonata.android.viewmodel.SearchExplorePort
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.ServersAndSourcesController
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.SessionCoordinator
import dev.sonata.android.viewmodel.SharedStateSlices
import dev.sonata.android.viewmodel.SourcesPort
import dev.sonata.android.viewmodel.StreamCachePort
import dev.sonata.android.viewmodel.UpdateUiState
import dev.sonata.android.viewmodel.VideoAndRadioController
import dev.sonata.android.viewmodel.VideoModePort
import dev.sonata.android.viewmodel.VideoModeUiState
import dev.sonata.android.viewmodel.WebViewJsCipherSolver
import dev.sonata.android.ui.components.ExtensionVerificationBrowser
import dev.sonata.android.ui.components.ExtensionWebSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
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
    @Volatile private var attachedSyncGateways: SmartSyncGateways? = null
    @Volatile private var lastAutoEqDeviceId: String? = null

    private val sharedPrefs = lazy {
        getApplication<Application>().getSharedPreferences("sonata_prefs", Context.MODE_PRIVATE)
    }
    internal val prefs: SharedPreferences by sharedPrefs
    private val historyPrefs = lazy {
        getApplication<Application>().getSharedPreferences(LAST_PLAYED_PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val localPlaylistsPrefs = lazy {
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
            prefsDelegate = sharedPrefs,
            historyPrefsDelegate = historyPrefs,
            localPlaylistsPrefsDelegate = localPlaylistsPrefs,
        )
    }

    private val scrobbleAndStatsTracker = ScrobbleAndStatsTracker()

    private val navigationPort = object : NavigationUiPort {
        override fun dismissLoginSheet() {
            _navigationState.update { it.copy(showLoginSheet = false) }
        }

        override fun setShowServersSheet(visible: Boolean) {
            _navigationState.update { it.copy(showServersSheet = visible) }
        }

        override fun setShowStatsScreen(visible: Boolean) {
            _navigationState.update { it.copy(showStatsScreen = visible) }
        }

        override fun navigateToSearchTab() {
            _navigationState.update { it.copy(activeTab = AndroidTab.Search) }
        }

        override fun requestExtensionVerification(
            extensionId: String,
            authUrl: String,
            retryTrack: AndroidTrack?,
            retrySearch: Boolean,
            playbackGeneration: Long?,
        ) {
            extensionSessionCoordinator.offerVerification(
                PendingExtensionVerificationUi(
                    extensionId = extensionId,
                    authUrl = authUrl,
                    retryTrack = retryTrack,
                    retrySearch = retrySearch,
                    playbackGeneration = playbackGeneration,
                ),
            )
        }
    }

    internal val authEngineController: AuthAndEngineController by lazy {
        val p = prefs
        val lastProviderKey = p.getString("auth_last_provider", null).orEmpty()
        val lastProvider = when (lastProviderKey) {
            "deezer" -> AndroidCatalogProvider.DEEZER
            "tidal" -> AndroidCatalogProvider.TIDAL
            "qobuz" -> AndroidCatalogProvider.QOBUZ
            else -> AndroidCatalogProvider.YOU_TUBE_MUSIC
        }
        val initialSnapshot = AuthUiSnapshot(
            signedIn = p.getBoolean("auth_last_signed_in", false),
            activeProvider = lastProvider,
            accountName = p.getString("auth_last_account_name", null).orEmpty(),
            accountAvatarUrl = p.getString("auth_last_account_avatar", null).orEmpty(),
        )
        AuthAndEngineController(
            scope = viewModelScope,
            stringsProvider = ::uiStrings,
            statusEmitter = { _statusMessage.value = it },
            onEnsureBootstrap = ::ensureEngineBootstrapIfFailed,
            navigationPort = navigationPort,
            sessionCoordinatorProvider = { sessionCoordinator },
            initialSnapshot = initialSnapshot,
            onPersistSnapshot = { snap ->
                p.edit()
                    .putBoolean("auth_last_signed_in", snap.signedIn)
                    .putString("auth_last_provider", snap.activeProvider.toKey())
                    .putString("auth_last_account_name", snap.accountName)
                    .putString("auth_last_account_avatar", snap.accountAvatarUrl)
                    .apply()
            },
        )
    }

    private val controllerEnv: CoreControllerEnv by lazy {
        CoreControllerEnv(
            scope = viewModelScope,
            preferences = preferences,
            engineAccess = authEngineController,
            stringsProvider = ::uiStrings,
            statusMessage = _statusMessage,
            cacheDirProvider = { getApplication<Application>().cacheDir },
        )
    }

    private val sharedSlices: SharedStateSlices = object : SharedStateSlices {
        override val authState: StateFlow<AuthUiState> get() = authEngineController.authState
        override val playbackState: StateFlow<PlaybackUiState> get() = playbackController.playbackState
        override val libraryState: StateFlow<LibraryUiState> get() = libraryController.libraryState
        override val detailState: StateFlow<CollectionDetailUiState> get() = libraryController.detailState
        override val lastPlayedTracks: StateFlow<List<AndroidTrack>> get() = libraryController.lastPlayedTracks
        override val homeExploreState: StateFlow<HomeExploreUiState> get() = searchExploreController.homeExploreState
        override val searchState: StateFlow<SearchUiState> get() = searchExploreController.searchState
        override val serversState: StateFlow<ServersSourcesUiState> get() = serversController.serversState
        override val videoState: StateFlow<VideoModeUiState> get() = videoRadioController.videoState
        override val downloads: StateFlow<List<DownloadedTrackRecord>> get() = downloadsController.downloads
    }

    internal val sessionCoordinator: SessionCoordinator by lazy {
        SessionCoordinator(
            authProvider = { authEngineController },
            playbackProvider = { playbackController },
            libraryProvider = { libraryController },
            searchExploreProvider = { searchExploreController },
            sourcesProvider = { serversController },
            emitStatus = { _statusMessage.value = it },
        )
    }

    private val lazyStreamCachePort: StreamCachePort = LazyStreamCachePort { playbackController }
    private val lazyDownloadsPort: DownloadsPort = LazyDownloadsPort { downloadsController }
    private val lazyVideoModePort: VideoModePort = LazyVideoModePort { videoRadioController }
    private val lazyEcosystemTelemetryPort: EcosystemTelemetryPort = LazyEcosystemTelemetryPort { ecosystemController }
    private val lazyPlaybackActionsPort: PlaybackActionsPort = LazyPlaybackActionsPort { playbackController }
    private val lazyLibraryActionsPort: LibraryActionsPort = LazyLibraryActionsPort { libraryController }
    private val lazySearchExplorePort: SearchExplorePort = LazySearchExplorePort { searchExploreController }
    private val lazySourcesPort: SourcesPort = LazySourcesPort { serversController }

    internal val serversController: ServersAndSourcesController by lazy {
        ServersAndSourcesController(
            application = application,
            env = controllerEnv,
            navigationPort = navigationPort,
            streamCachePort = lazyStreamCachePort,
            libraryActionsPort = lazyLibraryActionsPort,
        )
    }

    internal val downloadsController: DownloadsController by lazy {
        DownloadsController(
            application = application,
            env = controllerEnv,
            slices = sharedSlices,
            streamCachePort = lazyStreamCachePort,
            videoModePort = lazyVideoModePort,
            libraryActionsPort = lazyLibraryActionsPort,
            playbackActionsPort = lazyPlaybackActionsPort,
            navigationPort = navigationPort,
        )
    }

    internal val ecosystemController: EcosystemAndStatsController by lazy {
        EcosystemAndStatsController(
            application = application,
            env = controllerEnv,
            slices = sharedSlices,
            prefsDelegate = sharedPrefs,
            playbackActionsPort = lazyPlaybackActionsPort,
            libraryActionsPort = lazyLibraryActionsPort,
            navigationPort = navigationPort,
            autoDataProviderProvider = { autoDataProvider },
        )
    }

    internal val searchExploreController: SearchAndExploreController by lazy {
        SearchAndExploreController(
            env = controllerEnv,
            slices = sharedSlices,
            downloadsPort = lazyDownloadsPort,
            libraryActionsPort = lazyLibraryActionsPort,
            playbackActionsPort = lazyPlaybackActionsPort,
            sourcesPort = lazySourcesPort,
            navigationPort = navigationPort,
            sessionCoordinatorProvider = { sessionCoordinator },
            onHomeProfileFetched = { profile ->
                authEngineController.updateProfileIfChanged(signedIn = true, profile = profile)
            },
            signedInHintProvider = { prefs.getBoolean("last_ytm_signed_in", false) },
            signedInHintRecorder = { signedIn -> prefs.edit().putBoolean("last_ytm_signed_in", signedIn).apply() },
            languageCodeProvider = { resolveEffectiveLanguageCode(preferences.state.value.appLanguage) },
        )
    }

    internal val libraryController: LibraryAndPlaylistsController by lazy {
        LibraryAndPlaylistsController(
            env = controllerEnv,
            slices = sharedSlices,
            storage = storageAndHistory,
            downloadsPort = lazyDownloadsPort,
            playbackActionsPort = lazyPlaybackActionsPort,
            searchExplorePort = lazySearchExplorePort,
            ecosystemTelemetryPort = lazyEcosystemTelemetryPort,
        ).also { controller ->
            controller.onLikedTracksLoaded = { likedTracks ->
                onLikedTracksBatchLoaded(likedTracks)
            }
        }
    }

    internal val videoRadioController: VideoAndRadioController by lazy {
        VideoAndRadioController(
            env = controllerEnv,
            slices = sharedSlices,
            downloadsPort = lazyDownloadsPort,
            playbackActionsPort = lazyPlaybackActionsPort,
            streamCachePort = lazyStreamCachePort,
            personalMixesProvider = { _personalMixesState.value.mixes },
        )
    }

    internal val playbackController: PlaybackQueueController by lazy {
        PlaybackQueueController(
            application = application,
            env = controllerEnv,
            slices = sharedSlices,
            prefsDelegate = sharedPrefs,
            downloadsPort = lazyDownloadsPort,
            scrobbleAndStatsTracker = scrobbleAndStatsTracker,
            sourcesPort = lazySourcesPort,
            libraryActionsPort = lazyLibraryActionsPort,
            searchExplorePort = lazySearchExplorePort,
            ecosystemTelemetryPort = lazyEcosystemTelemetryPort,
            videoModePort = lazyVideoModePort,
            navigationPort = navigationPort,
            autoDataProviderProvider = { autoDataProvider },
        ).also { controller ->
            controller.onDispatchPlayOutcome = { track, sourceTag, playedSecs, playedAtUnix, manualSelect ->
                ecosystemController.dispatchRecordPlayOutcome(track, sourceTag, playedSecs, playedAtUnix, manualSelect)
                onFinalizedPlaybackOutcome(track, playedSecs)
            }
            controller.onAnalysisSaved = { _ ->
                scheduleDebouncedModelsStatusRefresh()
                controller.playbackState.value.activeTrack?.let { active ->
                    controller.resolveReplayGainForTrack(active)
                }
            }
        }
    }

    val extensionSessionCoordinator: ExtensionSessionCoordinator by lazy {
        ExtensionSessionCoordinator(
            scope = viewModelScope,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Main,
            extensionsProvider = { authEngineController.requireExtensionsOrNull() },
            networkMonitor = AndroidExtensionNetworkMonitor(application),
            keepAliveScheduler = { enabled ->
                ExtensionSessionKeepAliveScheduler.syncSchedule(application, enabled = enabled)
            },
            clockMs = SystemClock::elapsedRealtime,
            verifiedStatusMessage = { uiStrings().extensionSessionVerified },
            verificationFailedStatusMessage = { uiStrings().extensionVerificationFailed },
            onStatusMessage = { _statusMessage.value = it },
            onClearStreamCache = { playbackController.clearStreamCache() },
            onRetryLosslessPlayback = { playbackController.retryLosslessPlayback() },
            onRetryLosslessRepairs = { downloadsController.retryLosslessRepairs() },
            onRetrySearch = { searchExploreController.search() },
            onRetryTrackPlayback = { current ->
                val retry = current.retryTrack ?: return@ExtensionSessionCoordinator
                if (current.playbackGeneration == playbackController.playbackGeneration.current &&
                    playbackController.playbackState.value.activeTrack?.id == retry.id
                ) {
                    val pb = playbackController.playbackState.value
                    if (pb.isPlaying || playbackController.playbackClock.positionMs > 0L) {
                        playbackController.retryLosslessPlayback()
                    } else {
                        playbackController.playTrack(
                            retry,
                            pb.queue.ifEmpty { listOf(retry) },
                        )
                    }
                }
            },
            onClearWebSession = { id ->
                val pending = pendingExtensionVerification.value
                val authUrl = pending?.takeIf { it.extensionId == id }?.authUrl
                ExtensionWebSession.clear(id, authUrl)
            },
        )
    }

    val pendingExtensionVerification: StateFlow<PendingExtensionVerificationUi?>
        get() = extensionSessionCoordinator.pendingVerification

    fun refreshSearchExtensionProviders() = searchExploreController.refreshAvailableExtensionProviders()

    fun selectSearchExtensionProvider(extId: String?) = searchExploreController.selectExtensionProvider(extId)

    fun onAppForegrounded() = extensionSessionCoordinator.onAppForegrounded()

    fun requestExtensionVerification(extensionId: String, authUrl: String) =
        extensionSessionCoordinator.requestVerification(extensionId, authUrl)

    fun openInteractiveExtensionVerification() =
        extensionSessionCoordinator.openInteractiveVerification()

    fun dismissExtensionVerification() =
        extensionSessionCoordinator.dismissVerification()

    fun completeExtensionVerification(extensionId: String, authUrl: String, grantOrUrl: String) =
        extensionSessionCoordinator.completeVerification(extensionId, authUrl, grantOrUrl)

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
    private val _personalMixesState = MutableStateFlow(PersonalMixesUiState())
    val personalMixesState: StateFlow<PersonalMixesUiState> = _personalMixesState.asStateFlow()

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
    internal val audioCoordinator: AudioPipelineCoordinator = AudioPipelineCoordinator.shared

    val audioPipelineInfo: StateFlow<AudioPipelineInfo> = audioCoordinator.pipelineInfo
    val mixingState: StateFlow<MixingVisualState> = audioCoordinator.mixingState
    val activeOutputDevice: StateFlow<AudioOutputDeviceInfo> = audioCoordinator.activeOutputDevice
    val settingsState: StateFlow<SonataSettingsState> get() = preferences.state
    val preferencesLoaded: StateFlow<Boolean> get() = preferences.isLoaded
    val sleepTimerRemainingMinutes: StateFlow<Int?> get() = playbackController.sleepTimerRemainingMinutes
    val activeLyricsSource: StateFlow<String> get() = playbackController.activeLyricsSource
    val lastPlayedTracks: StateFlow<List<AndroidTrack>> get() = libraryController.lastPlayedTracks
    val discordStatus: StateFlow<DiscordRpcStatus> get() = ecosystemController.discordStatus
    val discordConnected: StateFlow<Boolean> get() = ecosystemController.discordConnected

    internal val autoDataProvider: LiveAutoDataProvider by lazy {
        LiveAutoDataProvider(
            likedTracksProvider = {
                libraryController.currentLikedTracksSnapshot().ifEmpty {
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
                        libraryController.currentPersonalPlaylistsSnapshot().firstOrNull { it.id == playlistId }?.tracks.orEmpty()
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
            homeShelvesProvider = { searchExploreController.homeExploreState.value.shelves },
            personalMixesProvider = { personalMixesState.value.mixes },
            savedAlbumsProvider = { libraryController.libraryState.value.savedAlbums },
            followedArtistsProvider = { libraryController.libraryState.value.followedArtists },
            recentSearchesProvider = { searchExploreController.searchState.value.recentSearches },
            historyPausedProvider = { personalMixesState.value.historyPaused },
            collectionTracksProvider = { collectionId ->
                val detail = libraryController.detailState.value
                if (detail.collectionBrowseId == collectionId && detail.collectionTracks.isNotEmpty()) {
                    detail.collectionTracks
                } else {
                    libraryController.getAutoPlaylistTracks(collectionId)
                }
            },
            artistTracksProvider = { artistId ->
                libraryController.getCachedArtistPage(artistId)?.popularTracks.orEmpty()
            },
            collectionLoader = { id, artist ->
                if (artist) {
                    if (preferences.state.value.personalOnlyMode) {
                        emptyList()
                    } else {
                        val page = authEngineController.requireCatalogAuthOrNull()?.fetchArtistPage(id)
                        if (page != null) libraryController.putCachedArtistPage(page)
                        page?.popularTracks.orEmpty()
                    }
                } else {
                    libraryController.fetchTracksForCollectionAction(id).also { tracks ->
                        if (tracks.isNotEmpty()) libraryController.putAutoPlaylistTracks(id, tracks)
                    }
                }
            },
            catalogSearchProvider = { query ->
                runSuspendCatching {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        kotlinx.coroutines.withTimeoutOrNull(4_500L) {
                            val engine = authEngineController.requireCatalogAuthOrNull()
                                ?: return@withTimeoutOrNull emptyList()
                            listOf(engine.searchCatalog(query))
                        }.orEmpty()
                    }
                }.getOrDefault(emptyList())
            },
            coldBootstrapAwaiter = {
                ensureEngineBootstrapIfFailed()
                val timedOut = kotlinx.coroutines.withTimeoutOrNull(4_500L) {
                    authEngineController.requireCatalogAuthOrNull()
                } == null
                if (timedOut) {
                    // Cold catalog bootstrap timed out; caller proceeds with cached/empty state.
                }
            },
            homeShelvesLoader = {
                val current = searchExploreController.homeExploreState.value.shelves
                if (current.isNotEmpty() || preferences.state.value.personalOnlyMode) {
                    current
                } else {
                    searchExploreController.hydrateFromSwrCacheIfEmpty()
                    if (searchExploreController.homeExploreState.value.shelves.isEmpty()) {
                        searchExploreController.refreshHomeAndExploreRateLimited(
                            forceManual = false,
                            showBlockingSpinner = false,
                        )
                        kotlinx.coroutines.withTimeoutOrNull(3_500L) {
                            searchExploreController.homeExploreState.first { it.shelves.isNotEmpty() }
                        }
                    }
                    searchExploreController.homeExploreState.value.shelves
                }
            },
            personalMixesLoader = {
                val current = personalMixesState.value.mixes
                if (current.isNotEmpty()) {
                    current
                } else {
                    loadPersonalMixes(forceRefresh = false)
                    kotlinx.coroutines.withTimeoutOrNull(3_500L) {
                        personalMixesState.first { it.mixes.isNotEmpty() }
                    }
                    personalMixesState.value.mixes
                }
            },
            playlistsLoader = {
                val current = libraryController.libraryState.value.playlists
                if (current.isNotEmpty()) {
                    current
                } else {
                    kotlinx.coroutines.withTimeoutOrNull(3_000L) {
                        libraryController.libraryState.first { it.playlists.isNotEmpty() }
                    }
                    libraryController.libraryState.value.playlists
                }
            },
        )
    }

    private val widgetLyricOffsetRevision = MutableStateFlow(0)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            for (callback in ExtensionVerificationBrowser.callbacks) {
                runSuspendCatching { extensionSessionCoordinator.acceptBrowserGrant(callback) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) { extensionSessionCoordinator.watchSessions() }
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
        }
        observePreferences(supports120Hz)
        observeOutputDeviceAutoEq()
        observeWidgetPlaybackState()
        observeArtworkFallbackHints()
        playbackController.startObservers()
        wireAndroidAutoEnhancements()
        ecosystemController.startObservers()
        startColdLaunchBootstrap(application, supports120Hz)
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun wireAndroidAutoEnhancements() {
        val coordinator = dev.sonata.android.playback.AudioPipelineCoordinator.shared
        coordinator.autoBrowser.gridEnabledProvider = { preferences.state.value.carGridEnabled }
        coordinator.autoBrowser.rootFoldersCsvProvider = { preferences.state.value.carFoldersCsv }
        coordinator.updateQueueCallbacks { current ->
            current.copy(
                onToggleShuffle = { viewModelScope.launch { playbackController.toggleShuffle() } },
                onCycleRepeat = { viewModelScope.launch { playbackController.toggleRepeatMode() } },
                onStartRadio = {
                    viewModelScope.launch {
                        videoRadioController.startQuickRadio(playbackState.value.activeTrack)
                    }
                },
                onDislikeCurrentTrack = {
                    viewModelScope.launch {
                        val active = playbackState.value.activeTrack ?: return@launch
                        libraryController.toggleDislikeTrack(active)
                        if (playbackState.value.hasNext) {
                            playbackController.nextTrack()
                        }
                    }
                },
                onPlayAutoAction = { mediaId, asDjSet ->
                    viewModelScope.launch {
                        val resolved = coordinator.autoBrowser.resolveActionList(mediaId) ?: return@launch
                        val tracks = resolved.second
                        if (tracks.isEmpty()) return@launch
                        val ordered = if (asDjSet) tracks else tracks.shuffled()
                        preferences.update { it.copy(automixEnabled = asDjSet, shuffleEnabled = !asDjSet) }
                        playbackController.playTrack(
                            ordered.first(), ordered, preserveOrder = true, originalQueueOverride = tracks,
                        )
                    }
                },
                onVoiceSearch = { request, rawQuery ->
                    resolveAutoVoiceSearch(request, rawQuery)
                },
                onToggleCarLyrics = { carEnabled, phoneEnabled ->
                    preferences.update {
                        it.copy(
                            carLyricsEnabled = carEnabled,
                            carLyricsOnPhoneEnabled = phoneEnabled,
                            carLyricsStyle = if ((carEnabled || phoneEnabled) && it.carLyricsStyle == dev.sonata.android.data.CarLyricsStyle.OFF) {
                                dev.sonata.android.data.CarLyricsStyle.TEXT
                            } else {
                                it.carLyricsStyle
                            },
                        )
                    }
                    coordinator.refreshCarLyrics()
                    coordinator.refreshCarSessionButtons()
                },
                onPlaybackResumption = { isForPlayback ->
                    playbackController.resolvePlaybackResumption(isForPlayback)
                },
                carPreferences = preferences,
                activeTrack = { playbackState.value.activeTrack },
                currentLyrics = { id -> lyricsState.value.takeIf { it.trackId == id }?.lyrics.orEmpty() },
                lyricOffsetMs = { id ->
                    val key = trackLyricOffsetStorageKey(id, videoState.value.videoModeEnabled)
                    preferences.state.value.lyricsOffsetMs + preferences.getTrackLyricOffsetMs(key)
                },
            )
        }

        // Notify Android Auto when Library / Albums / Artists / Liked / Mixes / Home finish loading or change.
        viewModelScope.launch {
            kotlinx.coroutines.flow.merge(
                libraryController.libraryState.map { it.playlists }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.LIBRARY_ID
                },
                libraryController.libraryState.map { it.savedAlbums }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.ALBUMS_ID
                },
                libraryController.libraryState.map { it.followedArtists }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.ARTISTS_ID
                },
                libraryController.libraryState.map { it.likedTrackIds }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.LIKED_ID
                },
                personalMixesState.map { it.mixes }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.MADE_FOR_YOU_ID
                },
                searchExploreController.homeExploreState.map { it.shelves }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.HOME_ID
                },
                libraryController.lastPlayedTracks.drop(1).debounce(400L).map {
                    SonataAutoBrowser.RECENT_ID
                },
                downloadsController.downloads.drop(1).debounce(400L).map {
                    SonataAutoBrowser.DOWNLOADS_ID
                },
                serversController.serversState.map { it.localMusicLibrary.tracks }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.LOCAL_ID
                },
                combine(searchExploreController.searchState, personalMixesState) { search, mixes ->
                    if (mixes.historyPaused) emptyList() else search.recentSearches
                }.distinctUntilChanged().drop(1).debounce(400L).map {
                    SonataAutoBrowser.RECENT_SEARCHES_ID
                },
            ).collect { folderId ->
                coordinator.notifyAutoChildrenChanged(folderId)
                when (folderId) {
                    SonataAutoBrowser.ALBUMS_ID,
                    SonataAutoBrowser.ARTISTS_ID,
                    SonataAutoBrowser.LOCAL_ID,
                    SonataAutoBrowser.RECENT_SEARCHES_ID ->
                        coordinator.notifyAutoChildrenChanged(SonataAutoBrowser.LIBRARY_ID)
                }
            }
        }
    }

    private suspend fun resolveAutoVoiceSearch(
        request: dev.sonata.android.playback.VoiceRequest,
        rawQuery: String?,
    ): dev.sonata.android.playback.VoiceSearchOutcome {
        val provider = autoDataProvider
        suspend fun playList(tracks: List<AndroidTrack>, shuffle: Boolean): dev.sonata.android.playback.VoiceSearchOutcome {
            if (tracks.isEmpty()) {
                return dev.sonata.android.playback.VoiceSearchOutcome.NotFound(rawQuery?.ifBlank { request.toString() } ?: request.toString())
            }
            val ordered = if (shuffle && tracks.size > 1) tracks.shuffled() else tracks
            withContext(Dispatchers.Main) {
                preferences.update { it.copy(shuffleEnabled = shuffle && tracks.size > 1) }
                playbackController.playTrack(ordered.first(), ordered, preserveOrder = true, originalQueueOverride = tracks)
            }
            return dev.sonata.android.playback.VoiceSearchOutcome.Found(ordered.size)
        }
        return when (request) {
            dev.sonata.android.playback.VoiceRequest.Resume -> {
                withContext(Dispatchers.Main) { playbackController.togglePlayPause() }
                dev.sonata.android.playback.VoiceSearchOutcome.Resumed
            }
            is dev.sonata.android.playback.VoiceRequest.Liked ->
                playList(provider.getLikedTracks(), request.shuffle)
            is dev.sonata.android.playback.VoiceRequest.Downloads ->
                playList(provider.getDownloadedTracks(), request.shuffle)
            is dev.sonata.android.playback.VoiceRequest.Playlist -> {
                val match = provider.getPlaylists()
                    .map { it to dev.sonata.android.playback.VoiceSearch.names(it.name, request.name) }
                    .filter { (_, score) -> score > 0 }
                    .maxByOrNull { it.second }
                    ?.first
                if (match != null) {
                    val tracks = provider.getPlaylistTracks(match.id)
                    if (tracks.isNotEmpty()) return playList(tracks, request.shuffle)
                }
                val searchMatch = provider.searchTracks(request.name)
                if (searchMatch.isNotEmpty()) return playList(searchMatch, request.shuffle)
                dev.sonata.android.playback.VoiceSearchOutcome.NotFound(request.name)
            }
            is dev.sonata.android.playback.VoiceRequest.Artist -> {
                val local = provider.searchTracks(request.name)
                    .filter { it.artist.contains(request.name, ignoreCase = true) }
                if (local.isNotEmpty()) return playList(local, request.shuffle)
                val engine = authEngineController.requireCatalogAuthOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                val songs = runSuspendCatching { engine.searchSongs(request.name) }.getOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                playList(songs, request.shuffle)
            }
            is dev.sonata.android.playback.VoiceRequest.Album -> {
                val query = listOfNotNull(request.title, request.artist).joinToString(" ")
                val local = provider.searchTracks(request.title)
                if (local.isNotEmpty()) return playList(local, request.shuffle)
                val engine = authEngineController.requireCatalogAuthOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                val songs = runSuspendCatching { engine.searchSongs(query) }.getOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                playList(songs, request.shuffle)
            }
            is dev.sonata.android.playback.VoiceRequest.Song -> {
                val local = provider.searchTracks(request.text)
                if (local.isNotEmpty()) return playList(local, request.shuffle)
                val engine = authEngineController.requireCatalogAuthOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                val songs = runSuspendCatching { engine.searchSongs(request.text) }.getOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                playList(songs, request.shuffle)
            }
            is dev.sonata.android.playback.VoiceRequest.Top -> {
                val ownPlaylist = provider.getPlaylists()
                    .firstOrNull { dev.sonata.android.playback.VoiceSearch.names(it.name, request.text) >= 3 }
                if (ownPlaylist != null) {
                    val tracks = provider.getPlaylistTracks(ownPlaylist.id)
                    if (tracks.isNotEmpty()) return playList(tracks, request.shuffle)
                }
                val local = provider.searchTracks(request.text)
                if (local.isNotEmpty()) return playList(local, request.shuffle)
                val engine = authEngineController.requireCatalogAuthOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                val songs = runSuspendCatching { engine.searchSongs(request.text) }.getOrNull()
                    ?: return dev.sonata.android.playback.VoiceSearchOutcome.Offline
                playList(songs, request.shuffle)
            }
        }
    }

    internal fun uiStrings(): SonataStrings = resolveSonataStrings(preferences.state.value.appLanguage)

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
                    artworkUrl = track?.let { dev.sonata.android.data.SonataThumbnailInterceptor.effectiveCoverUrl(it) },
                    isPlaying = state.isPlaying,
                    hasNext = state.hasNext,
                    hasPrevious = state.hasPreviousInQueue,
                    positionMs = 0L,
                    durationMs = (track?.durationSecs?.toLong() ?: 0L) * 1_000L,
                    isLiked = track?.id?.let(likedIds::contains) == true,
                    shuffleEnabled = state.shuffleEnabled,
                    repeatMode = state.repeatMode,
                )
                Triple(snapshot, false, null as Long?)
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
                audioCoordinator.refreshCarLyrics()
                if (timeline != null) SonataWidgetUpdater.onLyricsChanged(getApplication(), timeline)
            }
        }
    }

    private fun observeArtworkFallbackHints() {
        viewModelScope.launch(Dispatchers.Default) {
            playbackState
                .map { st -> listOfNotNull(st.activeTrack) + st.queue.take(60) }
                .distinctUntilChanged()
                .collect { tracks -> dev.sonata.android.data.SonataThumbnailInterceptor.registerTrackHints(tracks) }
        }
        viewModelScope.launch(Dispatchers.Default) {
            libraryState
                .map { it.lastPlayedTracks }
                .distinctUntilChanged()
                .collect { tracks -> dev.sonata.android.data.SonataThumbnailInterceptor.registerTrackHints(tracks) }
        }
        viewModelScope.launch(Dispatchers.Default) {
            collectionDetailState
                .map { it.collectionTracks }
                .distinctUntilChanged()
                .collect { tracks -> dev.sonata.android.data.SonataThumbnailInterceptor.registerTrackHints(tracks) }
        }
        viewModelScope.launch(Dispatchers.Default) {
            personalMixesState
                .map { it.mixes }
                .distinctUntilChanged()
                .collect { mixes ->
                    mixes.forEach { mix ->
                        dev.sonata.android.data.SonataThumbnailInterceptor.registerTrackHints(
                            mix.tracks.map { it.track },
                        )
                    }
                }
        }
        viewModelScope.launch(Dispatchers.Default) {
            homeExploreState
                .map { st ->
                    val tracks = st.tracks + st.shelves.flatMap { it.tracks } +
                        st.exploreShelves.flatMap { it.tracks } +
                        st.moodCategoryShelves.flatMap { it.tracks } +
                        st.radioMixShelves.flatMap { it.tracks }
                    val cards = st.shelves.flatMap { it.cards } +
                        st.exploreShelves.flatMap { it.cards } +
                        st.moodCategoryShelves.flatMap { it.cards } +
                        st.radioMixShelves.flatMap { it.cards }
                    tracks to cards
                }
                .distinctUntilChanged()
                .collect { (tracks, cards) ->
                    dev.sonata.android.data.SonataThumbnailInterceptor.registerTrackHints(tracks)
                    dev.sonata.android.data.SonataThumbnailInterceptor.registerCardHints(cards)
                }
        }
        viewModelScope.launch(Dispatchers.Default) {
            libraryState
                .map { it.savedAlbums + it.followedArtists + it.recentArtistCards }
                .distinctUntilChanged()
                .collect { cards -> dev.sonata.android.data.SonataThumbnailInterceptor.registerCardHints(cards) }
        }
        viewModelScope.launch(Dispatchers.Default) {
            searchState
                .map { it.tracks to it.catalogCards }
                .distinctUntilChanged()
                .collect { (tracks, cards) ->
                    dev.sonata.android.data.SonataThumbnailInterceptor.registerTrackHints(tracks)
                    dev.sonata.android.data.SonataThumbnailInterceptor.registerCardHints(cards)
                }
        }
    }

    private fun observeOutputDeviceAutoEq() {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(Dispatchers.IO) { preferences.ensureLoadedState() }
            audioCoordinator.activeOutputDevice.collect { device ->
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
            audioCoordinator.applyEqualizer(nextEq)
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
        audioCoordinator.setEqSpectrumEnabled(active)
    }

    fun readEqSpectrum(outBands: FloatArray) {
        audioCoordinator.copyEqSpectrum(outBands)
    }

    private fun observePreferences(supports120Hz: Boolean) {
        dev.sonata.android.data.SonataThumbnailInterceptor.rustFallbackResolver = { hint ->
            val mediaEngine = authEngineController.requireMediaStreamOrNull()
                ?: throw java.io.IOException("Engine not ready")
            val track = uniffi.sonata_android.AndroidTrack(
                id = hint.trackId.ifBlank { "fallback:${hint.artist}:${hint.title}" },
                title = hint.title,
                artist = hint.artist,
                album = hint.album,
                durationSecs = hint.durationSecs?.toULong(),
                thumbnailUrl = null,
                liked = false,
                albumId = null,
                isExplicit = false,
            )
            mediaEngine.resolveFallbackArtworkUrl(track)
        }
        viewModelScope.launch {
            // Wait for initial persisted preferences before establishing the baseline so
            // cold-start disk load is emitted with previous == null instead of triggering
            // transition-only side effects.
            kotlinx.coroutines.withContext(Dispatchers.IO) { preferences.ensureLoadedState() }
            var prevPrefs: SonataSettingsState? = null
            preferences.state.collect { prefsState ->
                dev.sonata.android.data.SonataThumbnailInterceptor.catalogArtworkEnabled = !prefsState.personalOnlyMode
                val reactions = computeSettingsReactions(
                    previous = prevPrefs,
                    current = prefsState,
                    supports120Hz = supports120Hz,
                )
                if (prevPrefs?.carFoldersCsv != prefsState.carFoldersCsv ||
                    prevPrefs?.carGridEnabled != prefsState.carGridEnabled ||
                    prevPrefs?.appLanguage != prefsState.appLanguage
                ) {
                    audioCoordinator.notifyAutoChildrenChanged(SonataAutoBrowser.ROOT_ID)
                }
                if (prevPrefs?.carGridEnabled != prefsState.carGridEnabled) {
                    audioCoordinator.refreshCarSessionExtras()
                }
                dispatchSettingsReactions(prefsState, reactions)
                prevPrefs = prefsState
            }
        }
    }

    private fun dispatchSettingsReactions(
        prefsState: SonataSettingsState,
        reactions: SettingsReactions,
    ) {
        playbackController.syncPreferences(prefsState, reactions)
        val coordinator = dev.sonata.android.playback.AudioPipelineCoordinator.shared
        coordinator.refreshCarLyrics()
        coordinator.refreshCarSessionButtons()
        if (reactions.syncVisualFlags) {
            ecosystemController.syncPreferenceVisualFlags(prefsState.liquidGlassEnabled, reactions.resolvedFps)
        }
        if (reactions.syncServerFlags) {
            serversController.syncPreferencesFlags(
                personalOnlyMode = prefsState.personalOnlyMode,
                localMusicEnabled = prefsState.localMusicEnabled,
                attributePersonalToYtm = prefsState.attributePersonalToYtm,
            )
        }
        if (reactions.syncNavigationPersonalOnly) {
            _navigationState.update { nav ->
                if (nav.personalOnlyMode == prefsState.personalOnlyMode) nav
                else nav.copy(personalOnlyMode = prefsState.personalOnlyMode)
            }
        }
        when (reactions.localMusicAction) {
            LocalMusicReaction.RESCAN -> serversController.scanLocalMusic()
            LocalMusicReaction.CLEAR -> serversController.clearLocalTrackCaches()
            LocalMusicReaction.NONE -> Unit
        }
        if (reactions.personalOnlyModeChanged) {
            onPersonalOnlyModeChanged(prefsState.personalOnlyMode)
        }
        when (reactions.deviceAutoEqAction) {
            DeviceAutoEqReaction.APPLY_FOR_ACTIVE_DEVICE ->
                applyAutoEqForDeviceIfNeeded(audioCoordinator.activeOutputDevice.value.id, force = true)
            DeviceAutoEqReaction.RESET_LAST_DEVICE ->
                lastAutoEqDeviceId = null
            DeviceAutoEqReaction.NONE -> Unit
        }
        if (reactions.pingAnonymousUsageStats) {
            viewModelScope.launch(Dispatchers.IO) {
                ActiveUserCounter.pingIfEligible(getApplication(), enabled = true)
            }
        }
        if (reactions.refreshWidgets) {
            SonataWidgetUpdater.requestUpdateAll(getApplication())
        }
        if (reactions.syncSmartOfflineSchedule) {
            SmartOfflineSyncScheduler.syncSchedule(getApplication(), prefsState)
        }
        if (reactions.cacheBudgetChanged) {
            val budget = dev.sonata.android.data.CacheBudgetManager.allocate(prefsState.cacheLimitGb)
            dev.sonata.android.playback.MediaPipelineStore.configureCacheMaxBytes(budget.exoMediaBytes)
            dev.sonata.android.ui.player.CanvasCache.configureMaxBytes(budget.canvasVideoBytes)
            dev.sonata.android.ui.player.CanvasCache.configureClipMaxBytes(budget.canvasClipsBytes, getApplication())
            dev.sonata.android.data.PageCacheStore.getInstance(getApplication()).configureMaxBytes(budget.pageCacheBytes)
        }
        if (reactions.syncBackgroundAnalysisSchedule) {
            dev.sonata.android.data.BackgroundAnalysisScheduler.syncSchedule(getApplication(), prefsState)
        }
        if (reactions.triggerSmartOfflineSyncNow) {
            triggerSmartOfflineSync(manual = false)
        }
        when (reactions.autoDownloadLikedAction) {
            AutoDownloadLikedReaction.TRIGGER_SYNC -> triggerAutoDownloadLikedSync()
            AutoDownloadLikedReaction.DISABLE -> downloadsController.onAutoDownloadLikedDisabled()
            AutoDownloadLikedReaction.NONE -> Unit
        }
        if (reactions.effectiveLanguageChanged) {
            val effectiveLang = reactions.effectiveLanguageCode
            sessionCoordinator.prepareLanguageChange()
            viewModelScope.launch(Dispatchers.IO) {
                val engine = authEngineController.requireCatalogAuthOrNull() ?: return@launch
                runSuspendCatching { engine.setLanguage(effectiveLang) }
                searchExploreController.refreshHomeAndExploreRateLimited(
                    forceManual = true,
                    showBlockingSpinner = false,
                    forceBypassCooldown = true,
                )
                searchExploreController.refreshRadioRateLimited(forceManual = true)
            }
        }
        if (reactions.clapTurnedOn) {
            playbackController.triggerBackgroundClapAnalysisForActiveTrack()
            loadPersonalMixes(forceRefresh = true)
            startClapWarmUpIfNeeded()
        } else if (!prefsState.clapEnabled) {
            clapWarmUpJob?.cancel()
            clapWarmUpJob = null
        }
        if (reactions.discoveryTurnedOn) {
            scheduleDiscoveryCandidateSync(force = true)
            loadPersonalMixes(forceRefresh = true)
        }
        if (reactions.hfAutoUpdateTurnedOn && isOnWifi()) {
            syncHfModels(force = false)
        }
    }

    private fun onPersonalOnlyModeChanged(enabled: Boolean) {
        sessionCoordinator.onPersonalOnlyModeChanged(
            enabled = enabled,
            personalOnlyBadge = dev.sonata.android.ui.i18n.sourcesStrings(preferences.state.value.appLanguage).personalOnlyModeBadge,
        )
    }

    @OptIn(UnstableApi::class)
    private fun startColdLaunchBootstrap(application: Application, supports120Hz: Boolean) {
        val activeDeferred = authEngineController.beginBootstrap() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                dev.sonata.android.data.runCatchingUnit { File(application.cacheDir, "sonata/android_home.json").delete() }

                val loadedSettings = preferences.ensureLoadedState()
                val initialPersonalOnly = loadedSettings.personalOnlyMode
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
                libraryController.initSavedLikedCoverUrl(prefs.getString("last_liked_cover_url", null))
                playbackController.restoreSavedSessionIfQueueEmpty(restoredSession, fallbackTrack, savedBadge, initialPersonalOnly)
                ecosystemController.syncPreferenceVisualFlags(loadedSettings.liquidGlassEnabled, savedFps)

                launch(Dispatchers.IO) {
                    dev.sonata.android.data.runCatchingUnit { PlaybackService.getOrCreateCache(application) }
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        playbackController.connectMediaController()
                    }
                }

                val engine: SonataEngineGateway = runCatching {
                    val sharedRaw = dev.sonata.android.data.SonataEngineHolder.getOrCreate(application)
                    dev.sonata.android.data.runCatchingUnit { sharedRaw.setJsCipherSolver(cipherSolver) }
                    dev.sonata.android.data.SonataEngineHolder.getOrCreateGateway(application)
                }.getOrElse { err ->
                    authEngineController.markBootstrapFailed(activeDeferred, err)
                    sessionCoordinator.onBootstrapFailed()
                    Log.e("SonataEngine", "Failed to initialize SonataAndroidEngine", err)
                    return@launch
                }

                val initialLangCode = resolveEffectiveLanguageCode(loadedSettings.appLanguage)
                runSuspendCatching { engine.setLanguage(initialLangCode) }
                runSuspendCatching {
                    engine.setAudioQuality(preferences.state.value.audioQuality.toAndroidAudioQualityTier())
                }
                CanvasResolver.attachGateway(engine)
                authEngineController.markEngineReady(activeDeferred, engine)
                viewModelScope.launch(Dispatchers.IO) {
                    val initialStatus = dev.sonata.android.playback.SonataHfModelsManager.refreshStatus(
                        gateway = engine,
                        verifyHashes = false,
                    )
                    _hfModelsStatus.value = initialStatus
                    if (preferences.state.value.hfAutoUpdateModels && isOnWifi()) {
                        val results = dev.sonata.android.playback.SonataHfModelsManager.syncAndUnloadUpdated(
                            gateway = engine,
                            force = false,
                        )
                        if (results.any { it.status == dev.sonata.android.playback.HF_STATUS_UPDATED || it.status == dev.sonata.android.playback.HF_STATUS_INSTALLED }) {
                            _hfModelsStatus.value = dev.sonata.android.playback.SonataHfModelsManager.refreshStatus(
                                gateway = engine,
                                verifyHashes = true,
                            )
                        }
                    }
                    if (preferences.state.value.clapEnabled) {
                        startClapWarmUpIfNeeded()
                    }
                    if (preferences.state.value.discoveryEnabled && isOnWifi()) {
                        scheduleDiscoveryCandidateSync(force = false)
                    }
                }
                val syncGateways = SmartSyncGateways.from(engine)
                attachedSyncGateways = syncGateways
                SmartOfflineSyncCoordinator.attachRuntime(
                    context = application,
                    preferences = preferences,
                    downloadManager = downloadsController.downloadManager,
                    gateways = syncGateways,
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
                var providerState = runCatching { engine.getActiveProviderState() }.getOrNull()
                var activeProviderKey = providerState?.activeProvider?.toKey() ?: "ytm"
                var signedIn = runCatching { engine.isSignedIn() }.getOrDefault(false)
                var cachedProfile = if (signedIn) runSuspendCatching { engine.getCachedAccountProfile() }.getOrNull() else null
                // Silent post-update recovery for Deezer if the native session file was lost/corrupt
                // while the WebView profile still holds a valid `arl` cookie.
                val lastKnownProvider = prefs.getString("auth_last_provider", null)
                if (!signedIn && (lastKnownProvider == "deezer" || providerState?.activeProvider == AndroidCatalogProvider.DEEZER)) {
                    val webArl = dev.sonata.android.ui.screens.readCurrentDeezerArl()
                    if (!webArl.isNullOrBlank()) {
                        val recoveredProfile = runSuspendCatching { engine.signInDeezerArl(webArl) }.getOrNull()
                        if (recoveredProfile != null) {
                            providerState = runCatching { engine.getActiveProviderState() }.getOrNull()
                            activeProviderKey = providerState?.activeProvider?.toKey() ?: "deezer"
                            signedIn = true
                            cachedProfile = recoveredProfile
                        }
                    }
                }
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
            AndroidTab.Radio -> loadPersonalMixes(forceRefresh = false)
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

    suspend fun readLocalTrackMetadata(track: AndroidTrack): uniffi.sonata_android.AndroidLocalTrackTags? {
        val path = resolveWritableLocalFilePath(track) ?: return null
        val media = authEngineController.requireMediaStreamOrNull() ?: return null
        return media.readLocalTrackTags(path)
    }

    suspend fun saveLocalTrackMetadata(
        track: AndroidTrack,
        tags: uniffi.sonata_android.AndroidLocalTrackTags,
        coverBytes: ByteArray?,
        removeCover: Boolean,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val path = resolveWritableLocalFilePath(track)
            ?: return@withContext Result.failure(IllegalStateException(uiStrings().metadataSaveFailed))
        val media = authEngineController.requireMediaStreamOrNull()
            ?: return@withContext Result.failure(IllegalStateException(uiStrings().metadataSaveFailed))
        val res = media.writeLocalTrackTags(path, tags, coverBytes, removeCover)
        if (res.isSuccess) {
            dev.sonata.android.data.runCatchingUnit {
                android.media.MediaScannerConnection.scanFile(
                    getApplication(),
                    arrayOf(path),
                    null,
                    null,
                )
            }
            dev.sonata.android.data.runCatchingUnit {
                coil3.SingletonImageLoader.get(getApplication()).memoryCache?.clear()
            }
            serversController.scanLocalMusic()
            _statusMessage.value = uiStrings().metadataSaveSuccess
        }
        res
    }

    private fun resolveWritableLocalFilePath(track: AndroidTrack): String? {
        val rawUri = serversController.resolveLocalContentUri(track.id) ?: return null
        if (rawUri.startsWith("file://", ignoreCase = true)) {
            val path = android.net.Uri.parse(rawUri).path ?: return null
            return File(path).takeIf { it.isFile && it.canWrite() }?.absolutePath
        }
        if (!rawUri.contains("://")) {
            return File(rawUri).takeIf { it.isFile && it.canWrite() }?.absolutePath
        }
        if (rawUri.startsWith("content://", ignoreCase = true)) {
            val queried = runCatching {
                getApplication<Application>().contentResolver.query(
                    android.net.Uri.parse(rawUri),
                    arrayOf("_data"),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    val col = cursor.getColumnIndex("_data")
                    if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) {
                return File(queried).takeIf { it.isFile && it.canWrite() }?.absolutePath
            }
        }
        return null
    }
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
        preferences.update(transform)
    }

    private fun triggerAutoDownloadLikedSync() {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = if (!preferences.state.value.personalOnlyMode) {
                authEngineController.requireCatalogAuthOrNull()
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
                val cachedLiked = libraryController.currentLikedTracksSnapshot()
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
    fun setDownloadStorageLocationAndMove(location: DownloadStorageLocation) {
        updateSettings {
            it.copy(
                downloadStorageLocation = location,
                exportDownloads = location == DownloadStorageLocation.EXTERNAL,
            )
        }
        val state = preferences.state.value
        val displayPath = if (location == DownloadStorageLocation.INTERNAL) {
            ""
        } else {
            state.downloadFolderRelativePath
        }
        downloadsController.moveDownloadsToSelectedFolder(
            location = location,
            treeUri = if (location == DownloadStorageLocation.EXTERNAL) state.downloadFolderTreeUri else "",
            relativePath = displayPath,
        )
    }

    fun setDownloadFolderAndMove(treeUri: String, displayPath: String) {
        val cleanPath = displayPath.trim().ifBlank { "Music/Sonata" }
        updateSettings {
            it.copy(
                downloadStorageLocation = DownloadStorageLocation.EXTERNAL,
                exportDownloads = true,
                downloadFolderTreeUri = treeUri,
                downloadFolderRelativePath = cleanPath,
            )
        }
        downloadsController.moveDownloadsToSelectedFolder(
            location = DownloadStorageLocation.EXTERNAL,
            treeUri = treeUri,
            relativePath = cleanPath,
        )
    }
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
    fun toggleStarTrack(trackId: String, trackHint: AndroidTrack? = null) {
        val wasLiked = trackId in libraryController.libraryState.value.likedTrackIds
        libraryController.toggleStarTrack(trackId)
        val nowLiked = !wasLiked
        val home = searchExploreController.homeExploreState.value
        val lib = libraryController.libraryState.value
        val track = trackHint?.takeIf { it.id == trackId }
            ?: playbackState.value.activeTrack?.takeIf { it.id == trackId }
            ?: lib.lastPlayedTracks.firstOrNull { it.id == trackId }
            ?: libraryController.currentLikedTracksSnapshot().firstOrNull { it.id == trackId }
            ?: playbackState.value.queue.firstOrNull { it.id == trackId }
            ?: collectionDetailState.value.collectionTracks.firstOrNull { it.id == trackId }
            ?: searchExploreController.searchState.value.tracks.firstOrNull { it.id == trackId }
            ?: home.tracks.firstOrNull { it.id == trackId }
            ?: (home.shelves + home.exploreShelves + home.radioMixShelves + home.moodCategoryShelves)
                .firstNotNullOfOrNull { shelf ->
                    shelf.tracks.firstOrNull { it.id == trackId }
                        ?: shelf.cards.firstNotNullOfOrNull { card -> card.track?.takeIf { it.id == trackId } }
                }
            ?: lib.personalPlaylists.firstNotNullOfOrNull { pl -> pl.tracks.firstOrNull { it.id == trackId } }
            ?: _personalMixesState.value.mixes.firstNotNullOfOrNull { mix ->
                mix.tracks.firstOrNull { it.track.id == trackId }?.track
            }
            ?: lib.dislikedTracks.firstOrNull { it.id == trackId }
            ?: serversController.serversState.value.localMusicLibrary.tracks
                .firstOrNull { it.id == trackId }?.toAndroidTrack()
            ?: downloadsController.downloads.value.firstOrNull { it.videoId == trackId }
                ?.let { downloadsController.downloadedRecordToAndroidTrack(it) }
        if (track != null) {
            val nowDisliked = trackId in libraryController.libraryState.value.dislikedTrackIds
            viewModelScope.launch(Dispatchers.IO) {
                val engine = authEngineController.requirePersonalStatsOrNull()
                if (engine != null) {
                    runSuspendCatching {
                        engine.syncTrackFeedback(track.id, track.title, track.artist, nowLiked, nowDisliked)
                    }
                }
                if (nowLiked) {
                    val automix = authEngineController.requireAutomixOrNull() ?: return@launch
                    if (preferences.state.value.clapEnabled) {
                        runSuspendCatching {
                            automix.updateTasteClusterFromEvent(track.id, "liked", 0uL)
                        }
                    }
                    trackMixClusterIds[track.id]?.let { clusterId ->
                        runSuspendCatching { automix.updateMixBanditReward(clusterId, 1.0f) }
                    }
                }
            }
        }
    }

    fun toggleDislikeTrack(track: AndroidTrack) {
        val wasDisliked = track.id in libraryController.libraryState.value.dislikedTrackIds
        libraryController.toggleDislikeTrack(track)
        val nowDisliked = !wasDisliked
        val nowLiked = if (nowDisliked) false else (track.id in libraryController.libraryState.value.likedTrackIds)
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull()
            if (engine != null) {
                runSuspendCatching {
                    engine.syncTrackFeedback(track.id, track.title, track.artist, nowLiked, nowDisliked)
                }
            }
            if (nowDisliked && preferences.state.value.clapEnabled) {
                val automix = authEngineController.requireAutomixOrNull() ?: return@launch
                runSuspendCatching {
                    automix.updateTasteClusterFromEvent(track.id, "disliked", 0uL)
                }
            }
        }
    }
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

    @Volatile
    private var cachedMixDiscoveryTracks: List<AndroidTrack> = emptyList()
    @Volatile
    private var cachedMixDiscoveryKey: String = ""

    private suspend fun collectPersonalMixCandidatePool(
        refreshRecommendations: Boolean = false,
    ): Pair<List<AndroidTrack>, List<String>> {
        val home = searchExploreController.homeExploreState.value
        val lib = libraryController.libraryState.value
        val liked = libraryController.currentLikedTracksSnapshot()
        val combined = ArrayList<AndroidTrack>()
        combined.addAll(lib.lastPlayedTracks)
        combined.addAll(liked)
        combined.addAll(lib.personalPlaylists.flatMap { it.tracks })
        for (cachedTracks in libraryController.autoPlaylistTracksCache.values) {
            combined.addAll(cachedTracks)
        }
        val serversSnap = serversController.serversState.value
        combined.addAll(serversSnap.localMusicLibrary.tracks.map { it.toAndroidTrack() })
        for (summary in serversSnap.serverSourceSnapshots.values) {
            combined.addAll(summary.tracks)
        }
        combined.addAll(downloadsController.downloads.value.map {
            downloadsController.downloadedRecordToAndroidTrack(it)
        })
        combined.addAll(home.tracks)
        for (shelf in home.shelves + home.exploreShelves + home.radioMixShelves) {
            combined.addAll(shelf.tracks)
            for (card in shelf.cards) {
                card.track?.let { combined.add(it) }
            }
        }

        // Enrich with fresh unheard recommendations from the active streaming platform's
        // radio/related-track engine (cached per session so Mix opens remain instantaneous).
        val provider = authEngineController.authState.value.activeProvider
        val catalogEngine = if (!preferences.state.value.personalOnlyMode) {
            authEngineController.requireCatalogAuthOrNull()
        } else {
            null
        }
        val seedCandidates = (lib.lastPlayedTracks + liked)
            .filter { it.id.isNotBlank() && !isPersonalTrackId(it.id) }
            .distinctBy { it.artist.trim().lowercase(java.util.Locale.ROOT).ifBlank { it.id } }
            .take(4)
        val cacheKey = "${provider.name}:${seedCandidates.joinToString(",") { it.id }}"
        val recommendedTracks = if (catalogEngine != null && seedCandidates.isNotEmpty()) {
            if (!refreshRecommendations && cachedMixDiscoveryKey == cacheKey && cachedMixDiscoveryTracks.isNotEmpty()) {
                cachedMixDiscoveryTracks
            } else {
                val fetched = kotlinx.coroutines.coroutineScope {
                    seedCandidates.map { seed ->
                        async(Dispatchers.IO) {
                            kotlinx.coroutines.withTimeoutOrNull(4_500L) {
                                runSuspendCatching { catalogEngine.fetchRadioQueue(seed.id) }.getOrNull()
                            }.orEmpty()
                        }
                    }.flatMap { it.await() }
                }
                val cleanRecs = fetched
                    .filter { it.id.isNotBlank() && it.title.isNotBlank() }
                    .distinctBy { it.id }
                if (cleanRecs.isNotEmpty()) {
                    cachedMixDiscoveryTracks = cleanRecs
                    cachedMixDiscoveryKey = cacheKey
                }
                cleanRecs.ifEmpty { cachedMixDiscoveryTracks }
            }
        } else {
            emptyList()
        }
        combined.addAll(recommendedTracks)

        val deduped = combined.filter { it.id.isNotBlank() && it.title.isNotBlank() }.distinctBy { it.id }
        val likedIds = (lib.likedTrackIds + liked.map { it.id }).distinct()
        return deduped to likedIds
    }

    private val syncedMixSignatures = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun activeMixScopePrefix(): String {
        val personalOnly = preferences.state.value.personalOnlyMode
        val auth = authEngineController.authState.value
        return if (personalOnly || !auth.signedIn) "personal" else auth.activeProvider.name
    }

    private fun mixSaveStorageKey(mixId: String): String = "${activeMixScopePrefix()}:$mixId"

    private fun resolvedSavedMixIdsForActiveScope(): Set<String> {
        val prefix = "${activeMixScopePrefix()}:"
        return preferences.state.value.savedMixPlaylists
            .asSequence()
            .filter { (k, v) -> k.startsWith(prefix) && v.isNotBlank() }
            .map { (k, _) -> k.removePrefix(prefix) }
            .toSet()
    }

    private fun mixTracksSignature(mix: uniffi.sonata_android.AndroidPersonalMix): String =
        "${mix.seed}:${mix.tracks.joinToString(",") { it.track.id }}"

    private fun syncSavedMixesInBackground(mixes: List<uniffi.sonata_android.AndroidPersonalMix>) {
        if (mixes.isEmpty()) return
        val savedMap = preferences.state.value.savedMixPlaylists
        if (savedMap.isEmpty()) return
        val mixStrings = dev.sonata.android.ui.i18n.mixUiStrings(preferences.state.value.appLanguage)
        viewModelScope.launch(Dispatchers.IO) {
            mixes.forEach { mix ->
                val storageKey = mixSaveStorageKey(mix.id)
                val playlistId = savedMap[storageKey]?.takeIf { it.isNotBlank() } ?: return@forEach
                val sig = mixTracksSignature(mix)
                if (syncedMixSignatures[storageKey] == sig) return@forEach
                val tracks = mix.tracks.map { it.track }
                if (tracks.isEmpty()) return@forEach
                val localizedTitle = dev.sonata.android.ui.i18n.localizePersonalMixTitle(mix, mixStrings)
                val stillExists = libraryController.syncSavedMixPlaylist(
                    playlistId = playlistId,
                    title = localizedTitle,
                    description = mix.subtitle,
                    tracks = tracks,
                )
                if (stillExists) {
                    syncedMixSignatures[storageKey] = sig
                } else {
                    preferences.update { prefs ->
                        prefs.copy(savedMixPlaylists = prefs.savedMixPlaylists - storageKey)
                    }
                    syncedMixSignatures.remove(storageKey)
                    _personalMixesState.update { state ->
                        state.copy(savedMixIds = resolvedSavedMixIdsForActiveScope())
                    }
                }
            }
        }
    }

    fun loadPersonalMixes(forceRefresh: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull() ?: return@launch
            _personalMixesState.update {
                it.copy(
                    loading = it.mixes.isEmpty() || forceRefresh,
                    savedMixIds = resolvedSavedMixIdsForActiveScope(),
                )
            }
            val (candidates, likedIds) = collectPersonalMixCandidatePool(refreshRecommendations = forceRefresh)
            val hour = java.util.Calendar.getInstance()
                .get(java.util.Calendar.HOUR_OF_DAY)
                .coerceIn(0, 23)
                .toUByte()
            val dislikedIds = libraryController.libraryState.value.dislikedTrackIds.toList()
            val scopeKey = "${authEngineController.authState.value.activeProvider.name}:${preferences.state.value.personalOnlyMode}"
            val clapEnabled = preferences.state.value.clapEnabled
            val mixes = runSuspendCatching {
                engine.getPersonalMixes(
                    candidates = candidates,
                    likedTrackIds = likedIds,
                    dislikedTrackIds = dislikedIds,
                    localHour = hour,
                    forceRefresh = forceRefresh,
                    scopeKey = scopeKey,
                    clapEnabled = clapEnabled,
                )
            }.getOrElse { _personalMixesState.value.mixes }
            recordMixExposuresAsync(mixes)
            val exclusions = runSuspendCatching { engine.listMixExclusions() }
                .getOrElse { _personalMixesState.value.exclusions }
            val paused = runSuspendCatching { engine.isMixHistoryPaused() }
                .getOrElse { _personalMixesState.value.historyPaused }
            _personalMixesState.update {
                it.copy(
                    mixes = mixes,
                    loading = false,
                    exclusions = exclusions,
                    historyPaused = paused,
                    savedMixIds = resolvedSavedMixIdsForActiveScope(),
                )
            }
            syncSavedMixesInBackground(mixes)
        }
    }

    fun refreshPersonalMix(mixId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull() ?: return@launch
            _personalMixesState.update { it.copy(refreshingMixId = mixId) }
            val (candidates, likedIds) = collectPersonalMixCandidatePool(
                refreshRecommendations = mixId == "discovery" || cachedMixDiscoveryTracks.isEmpty(),
            )
            val hour = java.util.Calendar.getInstance()
                .get(java.util.Calendar.HOUR_OF_DAY)
                .coerceIn(0, 23)
                .toUByte()
            val dislikedIds = libraryController.libraryState.value.dislikedTrackIds.toList()
            val scopeKey = "${authEngineController.authState.value.activeProvider.name}:${preferences.state.value.personalOnlyMode}"
            val clapEnabled = preferences.state.value.clapEnabled
            val updated = runSuspendCatching {
                engine.refreshPersonalMix(
                    mixId = mixId,
                    candidates = candidates,
                    likedTrackIds = likedIds,
                    dislikedTrackIds = dislikedIds,
                    localHour = hour,
                    scopeKey = scopeKey,
                    clapEnabled = clapEnabled,
                )
            }.getOrNull()
            if (updated != null) {
                recordMixExposuresAsync(listOf(updated))
            }
            _personalMixesState.update { state ->
                val nextMixes = if (updated != null) {
                    state.mixes.map { if (it.id == mixId) updated else it }
                } else {
                    state.mixes
                }
                state.copy(
                    mixes = nextMixes,
                    refreshingMixId = null,
                    savedMixIds = resolvedSavedMixIdsForActiveScope(),
                )
            }
            if (updated != null) {
                syncSavedMixesInBackground(listOf(updated))
            }
        }
    }

    fun excludeFromMixes(scope: String, key: String, displayLabel: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull() ?: return@launch
            runSuspendCatching { engine.excludeFromMixes(scope, key, displayLabel) }
            loadPersonalMixes(forceRefresh = true)
        }
    }

    fun removeMixExclusion(scope: String, key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull() ?: return@launch
            runSuspendCatching { engine.removeMixExclusion(scope, key) }
            loadPersonalMixes(forceRefresh = true)
        }
    }

    fun setMixHistoryPaused(paused: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull() ?: return@launch
            runSuspendCatching { engine.setMixHistoryPaused(paused) }
            _personalMixesState.update { it.copy(historyPaused = paused) }
        }
    }

    fun clearMixHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val engine = authEngineController.requirePersonalStatsOrNull() ?: return@launch
            runSuspendCatching { engine.clearMixHistory() }
            val msg = dev.sonata.android.ui.i18n.mixUiStrings(preferences.state.value.appLanguage).resetHistoryDone
            _statusMessage.value = msg
            loadPersonalMixes(forceRefresh = true)
        }
    }

    fun enqueuePersonalMix(mix: uniffi.sonata_android.AndroidPersonalMix) {
        rememberMixTrackClusters(mix)
        val tracks = mix.tracks.map { it.track }
        if (tracks.isEmpty()) return
        val mixStrings = dev.sonata.android.ui.i18n.mixUiStrings(preferences.state.value.appLanguage)
        val title = dev.sonata.android.ui.i18n.localizePersonalMixTitle(mix, mixStrings)
        libraryController.addTracksToQueue(tracks, mixStrings.queuedMixStatus(title, tracks.size))
    }

    fun playPersonalMixNow(mix: uniffi.sonata_android.AndroidPersonalMix) {
        rememberMixTrackClusters(mix)
        val tracks = mix.tracks.map { it.track }
        if (tracks.isEmpty()) return
        playTrack(tracks.first(), tracks)
    }

    fun savePersonalMixToLibrary(mix: uniffi.sonata_android.AndroidPersonalMix) {
        val tracks = mix.tracks.map { it.track }
        if (tracks.isEmpty()) return
        val currentState = _personalMixesState.value
        val storageKey = mixSaveStorageKey(mix.id)
        val existingPlaylistId = preferences.state.value.savedMixPlaylists[storageKey]?.takeIf { it.isNotBlank() }
        // Prevent double-tap or duplicate playlist creation when already saved/in-flight.
        if (currentState.savingMixId == mix.id || (existingPlaylistId != null && mix.id in currentState.savedMixIds)) {
            if (existingPlaylistId != null) {
                syncSavedMixesInBackground(listOf(mix))
            }
            return
        }
        val mixStrings = dev.sonata.android.ui.i18n.mixUiStrings(preferences.state.value.appLanguage)
        val localizedTitle = dev.sonata.android.ui.i18n.localizePersonalMixTitle(mix, mixStrings)
        _personalMixesState.update { it.copy(savingMixId = mix.id) }
        libraryController.saveMixToLibrary(
            title = localizedTitle,
            description = mix.subtitle,
            tracks = tracks,
            existingPlaylistId = existingPlaylistId,
        ) { ok, _, savedPlaylistId ->
            if (ok && !savedPlaylistId.isNullOrBlank()) {
                preferences.update { prefs ->
                    prefs.copy(savedMixPlaylists = prefs.savedMixPlaylists + (storageKey to savedPlaylistId))
                }
                syncedMixSignatures[storageKey] = mixTracksSignature(mix)
            }
            _personalMixesState.update { state ->
                state.copy(
                    savingMixId = if (state.savingMixId == mix.id) null else state.savingMixId,
                    savedMixIds = if (ok) resolvedSavedMixIdsForActiveScope() + mix.id else resolvedSavedMixIdsForActiveScope(),
                )
            }
        }
    }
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
    fun setScrubbingModeEnabled(enabled: Boolean) = playbackController.setScrubbingModeEnabled(enabled)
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

    // Ecosystem, Stats, Automix & Updater
    fun startDiscordOAuth(context: android.content.Context) = ecosystemController.startDiscordOAuth(context)
    fun handleDiscordOAuthCallback(uri: android.net.Uri?) = ecosystemController.handleDiscordOAuthCallback(uri)
    fun saveDiscordToken(token: String) = ecosystemController.saveDiscordToken(token)
    fun signOutDiscord() = ecosystemController.signOutDiscord()
    fun reconnectDiscord() = ecosystemController.reconnectDiscord()
    fun playAutoMediaId(mediaId: String) = ecosystemController.playAutoMediaId(mediaId)
    private val likedTracksBackfilledThisSession = AtomicBoolean(false)
    private val coldStartMixRefreshDone = AtomicBoolean(false)
    private var modelsRefreshJob: Job? = null
    private var clapWarmUpJob: Job? = null
    private var discoverySyncJob: Job? = null

    private val _hfModelsStatus = kotlinx.coroutines.flow.MutableStateFlow<List<uniffi.sonata_android.AndroidHfModelStatus>>(emptyList())
    val hfModelsStatus: kotlinx.coroutines.flow.StateFlow<List<uniffi.sonata_android.AndroidHfModelStatus>> = _hfModelsStatus

    private val _hfModelsSyncing = kotlinx.coroutines.flow.MutableStateFlow(false)
    val hfModelsSyncing: kotlinx.coroutines.flow.StateFlow<Boolean> = _hfModelsSyncing

    private val _hfModelsMessage = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val hfModelsMessage: kotlinx.coroutines.flow.StateFlow<String?> = _hfModelsMessage

    private fun isOnWifi(): Boolean {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun refreshHfModelsStatus(verifyHashes: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            _hfModelsStatus.value = dev.sonata.android.playback.SonataHfModelsManager.refreshStatus(
                gateway = automix,
                verifyHashes = verifyHashes,
            )
        }
    }

    fun syncHfModels(force: Boolean = true) {
        if (_hfModelsSyncing.value) return
        viewModelScope.launch(Dispatchers.IO) {
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            _hfModelsSyncing.value = true
            _hfModelsMessage.value = null
            try {
                val results = dev.sonata.android.playback.SonataHfModelsManager.syncAndUnloadUpdated(
                    gateway = automix,
                    force = force,
                )
                val updatedCount = results.count {
                    it.status == dev.sonata.android.playback.HF_STATUS_UPDATED ||
                        it.status == dev.sonata.android.playback.HF_STATUS_INSTALLED
                }
                val failed = results.firstOrNull { it.status == dev.sonata.android.playback.HF_STATUS_FAILED }
                _hfModelsStatus.value = dev.sonata.android.playback.SonataHfModelsManager.refreshStatus(
                    gateway = automix,
                    verifyHashes = updatedCount > 0,
                )
                _hfModelsMessage.value = when {
                    failed != null -> failed.message.ifBlank { "Update failed for ${failed.kind}" }
                    updatedCount > 0 -> "Updated $updatedCount model(s)"
                    results.any { it.status == dev.sonata.android.playback.HF_STATUS_SKIPPED_COOLDOWN } -> "Checked recently"
                    else -> "All models up to date"
                }
            } finally {
                _hfModelsSyncing.value = false
            }
        }
    }

    fun downloadOrUpdateHfModel(kind: String, force: Boolean = true) {
        if (_hfModelsSyncing.value) return
        viewModelScope.launch(Dispatchers.IO) {
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            _hfModelsSyncing.value = true
            try {
                val result = dev.sonata.android.playback.SonataHfModelsManager.downloadOrUpdateAndUnload(
                    gateway = automix,
                    kind = kind,
                    force = force,
                )
                _hfModelsStatus.value = dev.sonata.android.playback.SonataHfModelsManager.refreshStatus(
                    gateway = automix,
                    verifyHashes = result != null && result.status != dev.sonata.android.playback.HF_STATUS_FAILED,
                )
                _hfModelsMessage.value = result?.message?.takeIf { it.isNotBlank() }
            } finally {
                _hfModelsSyncing.value = false
            }
        }
    }

    private val trackMixClusterIds = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun rememberMixTrackClusters(mix: uniffi.sonata_android.AndroidPersonalMix) {
        for (entry in mix.tracks) {
            val clusterId = entry.clusterId?.toLong()
            if (clusterId != null && entry.track.id.isNotBlank()) {
                trackMixClusterIds[entry.track.id] = clusterId
            }
        }
    }

    private fun classifyPlaybackOutcome(durationSecs: ULong?, playedSecs: ULong): String? {
        val played = playedSecs.toLong()
        if (played < 3L) return null
        val duration = durationSecs?.toLong()?.takeIf { it > 0L }
        return if (duration != null) {
            val ratio = played.toDouble() / duration.toDouble()
            when {
                ratio >= 0.80 -> "completed"
                played >= 40L || ratio >= 0.45 -> "partial"
                played < 20L || ratio < 0.25 -> "early_skip"
                else -> "partial"
            }
        } else {
            when {
                played >= 120L -> "completed"
                played >= 40L -> "partial"
                played < 20L -> "early_skip"
                else -> "partial"
            }
        }
    }

    private fun onFinalizedPlaybackOutcome(track: AndroidTrack, playedSecs: ULong) {
        val outcome = classifyPlaybackOutcome(track.durationSecs, playedSecs) ?: return
        val clapEnabled = preferences.state.value.clapEnabled
        val clusterId = trackMixClusterIds[track.id]
        val banditReward = when (outcome) {
            "completed" -> 1.0f
            "early_skip" -> -0.8f
            else -> null
        }
        if (!clapEnabled && (clusterId == null || banditReward == null)) return
        viewModelScope.launch(Dispatchers.IO) {
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            if (clapEnabled) {
                runSuspendCatching {
                    automix.updateTasteClusterFromEvent(track.id, outcome, playedSecs)
                }
            }
            if (clusterId != null && banditReward != null) {
                runSuspendCatching {
                    automix.updateMixBanditReward(clusterId, banditReward)
                }
            }
        }
    }

    private fun normalizeDiscoveryMatchText(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(Regex("\\s*[\\[(](official\\s*(music\\s*)?video|official\\s*audio|lyric\\s*video|official\\s*lyric\\s*video)[\\])]"), " ")
            .replace(Regex("[^\\p{L}\\p{N}\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun matchesDiscoveryCandidate(item: PendingDiscoveryRef, track: AndroidTrack): Boolean {
        val expectedTitle = normalizeDiscoveryMatchText(item.title)
        val actualTitle = normalizeDiscoveryMatchText(track.title)
        if (expectedTitle.isEmpty() || actualTitle.isEmpty()) return false
        val titleMatch = actualTitle == expectedTitle ||
            actualTitle.contains(expectedTitle) ||
            expectedTitle.contains(actualTitle)
        if (!titleMatch) return false

        val expectedArtist = normalizeDiscoveryMatchText(
            item.artist.substringBefore(',').substringBefore('&').substringBefore(" feat.").substringBefore(" ft."),
        )
        if (expectedArtist.isEmpty()) return true
        val actualArtist = normalizeDiscoveryMatchText(track.artist)
        return actualArtist == expectedArtist ||
            actualArtist.contains(expectedArtist) ||
            expectedArtist.contains(actualArtist)
    }

    private val recordedMixExposures = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun recordMixExposuresAsync(mixes: List<uniffi.sonata_android.AndroidPersonalMix>) {
        if (mixes.isEmpty()) return
        for (mix in mixes) {
            rememberMixTrackClusters(mix)
        }
        viewModelScope.launch(Dispatchers.IO) {
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            for (mix in mixes) {
                val newEntries = ArrayList<Pair<String, String>>()
                for (entry in mix.tracks) {
                    val track = entry.track
                    if (track.id.isBlank()) continue
                    val sessionKey = "${mix.id}:${track.id}"
                    if (!recordedMixExposures.add(sessionKey)) continue
                    val canonKey = runSuspendCatching {
                        automix.canonicalTrackKey(track.title, track.artist)
                    }.getOrDefault(track.id).ifBlank { track.id }
                    newEntries.add(track.id to canonKey)
                }
                if (newEntries.isNotEmpty()) {
                    runSuspendCatching { automix.recordMixExposureEntries(mix.id, newEntries) }
                        .onFailure {
                            for ((trackId, _) in newEntries) {
                                recordedMixExposures.remove("${mix.id}:$trackId")
                            }
                        }
                }
            }
        }
    }

    private fun scheduleDiscoveryCandidateSync(force: Boolean = false) {
        if (!preferences.state.value.discoveryEnabled || preferences.state.value.personalOnlyMode) return
        if (!force && !isOnWifi()) return
        if (discoverySyncJob?.isActive == true) return
        discoverySyncJob = viewModelScope.launch(Dispatchers.IO) {
            delay(if (force) 500L else 6_000L)
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            val catalog = authEngineController.requireCatalogAuthOrNull() ?: return@launch
            val addedCount = runSuspendCatching {
                automix.syncDiscoveryCandidates(emptyList(), source = "discovery")
            }.onSuccess { count ->
                Log.i("SonataDiscovery", "Synced discovery candidates: added=$count force=$force")
            }.onFailure { err ->
                Log.w("SonataDiscovery", "Discovery candidate sync failed: ${err.message}")
            }.getOrDefault(0u)

            val pending = runSuspendCatching { automix.listPendingDiscoveryItems(limit = 20u) }
                .onFailure { err ->
                    Log.w("SonataDiscovery", "Listing pending discovery candidates failed: ${err.message}")
                }
                .getOrDefault(emptyList())
            var resolvedCount = 0
            for (item in pending) {
                val query = "${item.artist} ${item.title}".trim()
                if (query.isEmpty()) {
                    runSuspendCatching { automix.markDiscoveryCandidateResolved(item.candidateKey, null) }
                    continue
                }
                val searchResult = runSuspendCatching { catalog.searchSongs(query) }
                if (searchResult.isSuccess) {
                    val matchedId = searchResult.getOrNull()
                        ?.firstOrNull { matchesDiscoveryCandidate(item, it) }
                        ?.id
                    runSuspendCatching { automix.markDiscoveryCandidateResolved(item.candidateKey, matchedId) }
                        .onSuccess {
                            if (!matchedId.isNullOrBlank()) resolvedCount += 1
                        }
                }
            }
            if (pending.isNotEmpty()) {
                Log.i("SonataDiscovery", "Resolved discovery candidates: resolved=$resolvedCount/${pending.size}")
            }
            if (addedCount > 0u || resolvedCount > 0) {
                loadPersonalMixes(forceRefresh = false)
            }
        }
    }

    private fun scheduleDebouncedModelsStatusRefresh() {
        modelsRefreshJob?.cancel()
        modelsRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            delay(1_000L)
            refreshHfModelsStatus(verifyHashes = false)
        }
    }

    private fun onLikedTracksBatchLoaded(likedTracks: List<AndroidTrack>) {
        if (likedTracks.isEmpty()) return
        if (likedTracksBackfilledThisSession.compareAndSet(false, true)) {
            viewModelScope.launch(Dispatchers.IO) {
                val automix = authEngineController.requireAutomixOrNull() ?: run {
                    likedTracksBackfilledThisSession.set(false)
                    return@launch
                }
                runSuspendCatching { automix.syncLikedTracksBatch(likedTracks) }
                    .onFailure { likedTracksBackfilledThisSession.set(false) }
            }
        }
        if (coldStartMixRefreshDone.compareAndSet(false, true)) {
            loadPersonalMixes(forceRefresh = false)
        }
        if (preferences.state.value.clapEnabled) {
            startClapWarmUpIfNeeded()
        }
    }

    private fun startClapWarmUpIfNeeded() {
        if (!preferences.state.value.clapEnabled) return
        if (clapWarmUpJob?.isActive == true) return
        clapWarmUpJob = viewModelScope.launch(Dispatchers.Default) {
            delay(4_000L)
            val automix = authEngineController.requireAutomixOrNull() ?: return@launch
            val pb = playbackState.value
            val upcomingQueue = if (pb.isPlaying && pb.queueIndex >= 0 && pb.queue.size > pb.queueIndex + 1) {
                pb.queue.drop(pb.queueIndex + 1).take(2)
            } else {
                emptyList()
            }
            val offlineLikedAndHistory = (libraryController.currentLikedTracksSnapshot() + libraryController.libraryState.value.lastPlayedTracks)
                .distinctBy { it.id }
                .filter { track ->
                    downloadsController.downloadManager.localUriFor(track.id) != null ||
                        serversController.resolveLocalContentUri(track.id) != null
                }
            val candidates = (upcomingQueue + offlineLikedAndHistory)
                .filter { it.id.isNotBlank() }
                .distinctBy { it.id }
            if (candidates.isEmpty()) {
                Log.i("SonataClapWarmUp", "Skipping CLAP warm-up: no local/offline/queued sources")
                return@launch
            }

            val engine = dev.sonata.android.playback.AndroidAutomixEngine(
                gateway = automix,
                onAnalysisSaved = { _ -> scheduleDebouncedModelsStatusRefresh() },
            )
            val serversSnap = serversController.serversState.value.servers
            var resolvedSources = 0
            for (track in candidates) {
                if (!preferences.state.value.clapEnabled) break
                val existing = runSuspendCatching { automix.getClapEmbedding(track.id) }.getOrNull()
                if (existing != null && existing.modelVersion == dev.sonata.android.playback.CLAP_MODEL_VERSION) {
                    continue
                }
                val source = dev.sonata.android.playback.SonataAudioSourceResolver.resolve(
                    context = getApplication(),
                    trackId = track.id,
                    offlineDownloadUri = downloadsController.downloadManager.localUriFor(track.id),
                    localContentUri = serversController.resolveLocalContentUri(track.id),
                    cachedStream = playbackController.getCachedStream(track.id),
                    servers = serversSnap,
                    allowNetworkStreamFallback = false,
                ) ?: continue
                resolvedSources += 1
                source.use { src ->
                    engine.analyzeTrackClapIfNeeded(
                        context = getApplication(),
                        track = track,
                        localUri = src.uri,
                        localPath = src.path,
                        streamUrl = null,
                        headers = src.headers,
                        clapEnabled = preferences.state.value.clapEnabled,
                    )
                }
                delay(750L)
            }
            if (resolvedSources == 0) {
                Log.i("SonataClapWarmUp", "Skipping CLAP warm-up: ${candidates.size} candidate(s) had no local/cached source")
            }
        }
    }

    fun refreshSonataModelsStatus() = refreshHfModelsStatus(verifyHashes = false)
    fun checkpointStatsDb() = ecosystemController.checkpointStatsDb()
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
    fun verifyListenBrainz(token: String, username: String) = ecosystemController.verifyListenBrainz(token, username)
    fun verifyLastFm(apiKey: String, apiSecret: String, sessionKey: String, username: String) = ecosystemController.verifyLastFm(apiKey, apiSecret, sessionKey, username)

    @Volatile private var lastWearCacheRefreshMs: Long = 0L

    fun refreshAllCachesAfterSync(force: Boolean = true) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastWearCacheRefreshMs < WEAR_CACHE_STALE_MS) return
        lastWearCacheRefreshMs = nowMs
        loadHome(forceRefresh = true)
        refreshRadioRateLimited(forceManual = true)
        refreshListeningHistory()
    }

    fun refreshWearCachesIfStale(maxAgeMs: Long = WEAR_CACHE_STALE_MS) {
        if (!authState.value.signedIn) return
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastWearCacheRefreshMs < maxAgeMs) return
        refreshAllCachesAfterSync(force = true)
    }

    override fun onCleared() {
        audioCoordinator.clearAutoProviders()
        SmartOfflineSyncCoordinator.detachRuntime(
            preferences = preferences,
            downloadManager = downloadsController.downloadManager,
            gateways = attachedSyncGateways,
        )
        attachedSyncGateways = null
        modelsRefreshJob?.cancel()
        modelsRefreshJob = null
        clapWarmUpJob?.cancel()
        clapWarmUpJob = null
        discoverySyncJob?.cancel()
        discoverySyncJob = null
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
            return "forgotten favorite" in lower || "unutulan favori" in lower || "забытое любимое" in lower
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
