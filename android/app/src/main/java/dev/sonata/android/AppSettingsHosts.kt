@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import java.util.Locale
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.path
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.player.stepTrackLyricOffsetMs
import dev.sonata.android.ui.player.trackLyricOffsetStorageKey
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.components.AddToPlaylistSheet
import dev.sonata.android.ui.components.SonataShareTarget
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.screens.ArtistReleaseItem
import dev.sonata.android.ui.screens.ArtistScreenData
import dev.sonata.android.ui.screens.ArtistSimilarItem
import dev.sonata.android.ui.screens.ArtistTrackItem
import dev.sonata.android.ui.screens.ServersScreen
import dev.sonata.android.ui.screens.SettingsAppearanceBundle
import dev.sonata.android.ui.screens.SettingsDownloadsBundle
import dev.sonata.android.ui.screens.SettingsEcosystemBundle
import dev.sonata.android.ui.screens.SettingsPlaybackBundle
import dev.sonata.android.ui.screens.SettingsSourcesBundle
import dev.sonata.android.ui.screens.SonataSettingsScreen
import dev.sonata.android.ui.screens.StatsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCardKind


@Composable
internal fun SettingsSheetHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    onRequestLocalPermission: () -> Unit,
    onAddLocalMusicFolder: () -> Unit,
    onPickDownloadFolder: () -> Unit,
    onOpenEqualizerStudio: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onOpenWatchSync: () -> Unit,
) {
    BackHandler { vm.dismissSettingsSheet() }
    val authState by vm.authState.collectAsStateWithLifecycle()
    val ecosystemState by vm.ecosystemState.collectAsStateWithLifecycle()
    val hfModelsStatus by vm.hfModelsStatus.collectAsStateWithLifecycle()
    val hfModelsSyncing by vm.hfModelsSyncing.collectAsStateWithLifecycle()
    val hfModelsMessage by vm.hfModelsMessage.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val statusMessage by vm.statusMessage.collectAsStateWithLifecycle()
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    val lyricsTrackId by vm.lyricsState.collectSliceAsStateWithLifecycle { it.trackId }
    val lyricsLines by vm.lyricsState.collectSliceAsStateWithLifecycle { it.lyrics }
    val settingsDownloadsCount by vm.downloads.collectSliceAsStateWithLifecycle { it.size }
    val settingsDownloadBytes by vm.downloadsTotalBytes.collectAsStateWithLifecycle()
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val storageLabel = if (settings.downloadStorageLocation == dev.sonata.android.data.DownloadStorageLocation.EXTERNAL) {
        strings.storageExternalLabel
    } else {
        strings.storageInternalLabel
    }
    val initialStorageStats = remember(
        settings.downloadStorageLocation,
        settingsDownloadsCount,
        settingsDownloadBytes,
        storageLabel,
    ) {
        dev.sonata.android.data.SonataDownloadManager.DownloadStorageStats(
            trackCount = settingsDownloadsCount,
            downloadedBytes = settingsDownloadBytes,
            availableBytes = 0L,
            totalBytes = 0L,
            locationLabel = storageLabel,
        )
    }
    val downloadStorageStats by androidx.compose.runtime.produceState(
        initialValue = initialStorageStats,
        key1 = settings.downloadStorageLocation,
        key2 = settingsDownloadsCount,
        key3 = settingsDownloadBytes,
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            vm.queryDownloadStorageStats()
        }
    }
    val discordConnected by vm.discordConnected.collectAsStateWithLifecycle()
    val discordStatus by vm.discordStatus.collectAsStateWithLifecycle()
    val activeOutputDevice by vm.activeOutputDevice.collectAsStateWithLifecycle()
    val smartSyncStatus by vm.smartSyncStatus.collectAsStateWithLifecycle()
    val losslessUpgradeStatus by vm.losslessUpgradeStatus.collectAsStateWithLifecycle()
    val toggleLocalMusicFolder = remember(vm) {
        { folder: String ->
            val normalizedTarget = dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(folder)
            val targetKey = normalizedTarget.lowercase(Locale.ROOT)
            vm.updateSettings { current ->
                val existing = current.localMusicFolders
                val updated = if (existing.any {
                        dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(it).lowercase(Locale.ROOT) == targetKey
                    }
                ) {
                    existing.filterNot {
                        dev.sonata.android.data.LocalMusicScanner.normalizeFolderPath(it).lowercase(Locale.ROOT) == targetKey
                    }.toSet()
                } else {
                    existing + normalizedTarget
                }
                current.copy(localMusicFolders = updated)
            }
        }
    }
    val appearanceBundle = remember(ecosystemState.supports120Hz) {
        SettingsAppearanceBundle(supports120Hz = ecosystemState.supports120Hz)
    }
    val playbackBundle = remember(
        activeOutputDevice,
        onOpenEqualizerStudio,
        onOpenAudioPipeline,
        hfModelsStatus,
        ecosystemState.hfModelsStatus,
        ecosystemState.modelAnalysisCounts,
        hfModelsSyncing,
        hfModelsMessage,
    ) {
        val effectiveStatus = hfModelsStatus.ifEmpty { ecosystemState.hfModelsStatus }
        SettingsPlaybackBundle(
            activeOutputDevice = activeOutputDevice,
            onOpenEqualizerStudio = onOpenEqualizerStudio,
            onOpenAudioPipeline = onOpenAudioPipeline,
            hfModelsStatus = effectiveStatus,
            modelAnalysisCounts = ecosystemState.modelAnalysisCounts,
            hfModelsSyncing = hfModelsSyncing,
            hfModelsMessage = hfModelsMessage,
            onSyncHfModels = { force -> vm.syncHfModels(force = force) },
            onDownloadHfModel = { kind -> vm.downloadOrUpdateHfModel(kind = kind, force = true) },
        )
    }
    val sourcesBundle = remember(
        authState.signedIn,
        authState.accountProfile,
        authState.activeProvider,
        authState.providerAccounts,
        serversState.servers,
        serversState.serverDiagnostics,
        serversState.localMusicLibrary,
        onRequestLocalPermission,
        onAddLocalMusicFolder,
        toggleLocalMusicFolder,
        vm,
    ) {
        SettingsSourcesBundle(
            signedIn = authState.signedIn,
            accountProfile = authState.accountProfile,
            activeProvider = authState.activeProvider,
            providerAccounts = authState.providerAccounts,
            onSignIn = { vm.openProviderSignInPicker() },
            onSignOut = vm::signOut,
            onSelectProvider = vm::switchActiveProvider,
            onSignInProvider = { provider -> vm.openLoginSheet(provider) },
            onSignOutProvider = vm::signOutProvider,
            servers = serversState.servers,
            serverDiagnostics = serversState.serverDiagnostics,
            onOpenServers = { vm.openServersScreen() },
            onOpenServer = { srvId -> vm.openServersScreen(srvId) },
            onProbeServerHealth = vm::probeServerHealth,
            onRunServerSpeedTest = vm::runServerSpeedTest,
            onRescanServer = vm::rescanServerSource,
            localTrackCount = serversState.localMusicLibrary.tracks.size,
            localPermissionGranted = serversState.localMusicLibrary.permissionGranted,
            localTracks = serversState.localMusicLibrary.tracks,
            localAvailableFolders = serversState.localMusicLibrary.availableFolders,
            onRequestLocalPermission = onRequestLocalPermission,
            onRescanLocalMusic = vm::scanLocalMusic,
            onPlayLocalTrack = vm::playTrack,
            onToggleExcludeNonMusic = { excluded ->
                vm.updateSettings { it.copy(excludeNonMusicAudio = excluded) }
            },
            onToggleLocalMusicFolder = toggleLocalMusicFolder,
            onAddLocalMusicFolder = onAddLocalMusicFolder,
            onClearLocalMusicFolders = {
                vm.updateSettings { it.copy(localMusicFolders = emptySet()) }
            },
            extensionSessionCoordinator = vm.extensionSessionCoordinator,
            onExtensionVerificationRequested = vm::requestExtensionVerification,
        )
    }
    val downloadsBundle = remember(
        downloadStorageStats,
        smartSyncStatus,
        losslessUpgradeStatus,
        vm,
    ) {
        SettingsDownloadsBundle(
            downloadStorageStats = downloadStorageStats,
            smartSyncStatus = smartSyncStatus,
            losslessUpgradeStatus = losslessUpgradeStatus,
            onTriggerSmartSync = { vm.triggerSmartOfflineSync(manual = true) },
            onCancelSmartSync = vm::cancelSmartOfflineSync,
            onUpdateDownloadsToFlac = vm::triggerLosslessDownloadsUpgrade,
            onClearMediaCache = vm::clearMediaCache,
            onClearImageCache = vm::clearImageCache,
            onClearAllDownloads = vm::clearAllDownloads,
            onPickDownloadFolder = onPickDownloadFolder,
            onSelectDownloadStorage = vm::setDownloadStorageLocationAndMove,
        )
    }
    val previewLyrics = remember(lyricsTrackId, lyricsLines, activeTrack?.id) {
        if (lyricsTrackId == activeTrack?.id) lyricsLines else emptyList()
    }
    val ecosystemBundle = remember(
        statusMessage,
        updateState.installedVersionName,
        updateState.updateInfo,
        updateState.checkingUpdates,
        discordConnected,
        discordStatus,
        ecosystemState.scrobbleConfig,
        ecosystemState.lastFmStatus,
        ecosystemState.listenBrainzStatus,
        ecosystemState.statsSummary,
        onOpenWatchSync,
        activeTrack,
        previewLyrics,
        isPlaying,
        vm,
    ) {
        SettingsEcosystemBundle(
            statusMessage = statusMessage,
            installedVersionName = updateState.installedVersionName,
            updateInfo = updateState.updateInfo,
            checkingUpdates = updateState.checkingUpdates,
            onCheckForUpdates = { vm.checkForUpdates(autoPopup = true, isManual = true) },
            onDownloadUpdate = vm::downloadAndInstallUpdate,
            discordConnected = discordConnected,
            discordStatus = discordStatus,
            onSaveDiscordToken = vm::saveDiscordToken,
            onClearDiscordToken = vm::signOutDiscord,
            onReconnectDiscord = vm::reconnectDiscord,
            scrobbleConfig = ecosystemState.scrobbleConfig,
            lastFmStatus = ecosystemState.lastFmStatus,
            listenBrainzStatus = ecosystemState.listenBrainzStatus,
            onSaveScrobbleConfig = vm::saveScrobbleConfig,
            onTestLastFm = vm::verifyLastFm,
            onTestListenBrainz = vm::verifyListenBrainz,
            statsSummary = ecosystemState.statsSummary,
            onOpenStats = vm::openStatsScreen,
            onOpenWatchSync = onOpenWatchSync,
            previewTrack = activeTrack,
            previewLyrics = previewLyrics,
            previewIsPlaying = isPlaying,
            previewPositionMsProvider = { vm.playbackClock.positionMs },
        )
    }
    LaunchedEffect(vm) {
        vm.refreshSonataModelsStatus()
    }
    SonataSettingsScreen(
        settings = settings,
        onUpdateSettings = vm::updateSettings,
        onBack = vm::dismissSettingsSheet,
        appearance = appearanceBundle,
        playback = playbackBundle,
        sources = sourcesBundle,
        downloads = downloadsBundle,
        ecosystem = ecosystemBundle,
    )
}

@Composable
internal fun StatsScreenHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
) {
    BackHandler { vm.dismissStatsScreen() }
    val ecosystemState by vm.ecosystemState.collectAsStateWithLifecycle()
    StatsScreen(
        window = ecosystemState.statsWindow,
        summary = ecosystemState.statsSummary,
        loading = ecosystemState.statsLoading,
        appLanguage = appLanguage,
        onSelectWindow = vm::selectStatsWindow,
        onRefresh = { vm.refreshListeningStats() },
        onBack = vm::dismissStatsScreen,
    )
}

@Composable
internal fun ServersScreenHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
) {
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val serverBrowserState by vm.serverBrowserState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    ServersScreen(
        servers = serversState.servers,
        browserState = serverBrowserState,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        onBack = vm::dismissServersScreen,
        onOpenServer = vm::openServerBrowser,
        onCloseServerBrowser = vm::closeServerBrowser,
        onSelectLibrary = vm::selectServerLibrary,
        onOpenArtist = vm::openServerArtist,
        onCloseArtist = vm::closeServerArtist,
        onOpenAlbum = vm::openServerAlbum,
        onOpenPlaylist = vm::openPlaylist,
        onOpenWebDavFolder = { path, label -> vm.openWebDavFolder(path, label) },
        onNavigateWebDavBack = vm::navigateWebDavBack,
        onSearchInServer = vm::searchInsideServer,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onSaveServer = vm::saveServer,
        onDeleteServer = vm::deleteServer,
        onSetServerEnabled = vm::setServerEnabled,
        onTestConnection = vm::testServerConnection,
        onClearTestResult = vm::clearServerTestResult,
        appLanguage = appLanguage,
        serverDiagnostics = serversState.serverDiagnostics,
        onProbeServerHealth = vm::probeServerHealth,
        onRunServerSpeedTest = vm::runServerSpeedTest,
        onRescanServer = vm::rescanServerSource,
    )
}

@Composable
internal fun NowPlayingHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    showNowPlaying: Boolean,
    onOpenAudioControls: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onOpenEqualizerStudio: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onShareTrack: (SonataShareTarget.Track) -> Unit,
    onStatusMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val playbackState by vm.playbackState.collectAsStateWithLifecycle()
    val lyricsState by vm.lyricsState.collectAsStateWithLifecycle()
    val videoState by vm.videoState.collectAsStateWithLifecycle()
    val likedTrackIds by vm.libraryState.collectSliceAsStateWithLifecycle { it.likedTrackIds }
    val track = playbackState.activeTrack ?: return
    BackHandler(enabled = showNowPlaying) { onDismiss() }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val activeDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
    val currentCanvas by vm.currentCanvas.collectAsStateWithLifecycle()
    val audioPipelineInfo by vm.audioPipelineInfo.collectAsStateWithLifecycle()
    val mixingState by vm.mixingState.collectAsStateWithLifecycle()
    val sleepTimerRemaining by vm.sleepTimerRemainingMinutes.collectAsStateWithLifecycle()
    val activeLyricsSource by vm.activeLyricsSource.collectAsStateWithLifecycle()
    val isTrackDownloaded = remember(downloads, track.id) {
        downloads.any { it.videoId == track.id }
    }
    val activeTrackDownload = activeDownloads[track.id]
    val lyricOffsetKey = trackLyricOffsetStorageKey(track.id, videoState.videoModeEnabled)
    var trackLyricOffsetMs by remember(lyricOffsetKey, settings.lyricsOffsetMs) {
        mutableLongStateOf(vm.getTrackLyricOffsetMs(lyricOffsetKey))
    }
    NowPlayingScreen(
        track = track,
        playbackState = playbackState,
        lyricsState = lyricsState,
        videoState = videoState,
        isLiked = track.id in likedTrackIds,
        settings = settings,
        currentCanvas = currentCanvas,
        audioPipelineSummary = audioPipelineInfo.codec.ifBlank { null },
        isTrackDownloaded = isTrackDownloaded,
        activeTrackDownload = activeTrackDownload,
        sleepTimerRemaining = sleepTimerRemaining,
        activeLyricsSource = activeLyricsSource,
        trackLyricOffsetMs = trackLyricOffsetMs,
        clock = vm.playbackClock,
        mixingState = mixingState,
        onOpenAudioOutput = onOpenAudioOutput,
        onToggleLyrics = vm::toggleLyrics,
        onToggleStar = { vm.toggleStarTrack(track.id, track) },
        onTogglePlayPause = vm::togglePlayPause,
        onNext = vm::nextTrack,
        onPrevious = vm::prevTrack,
        onToggleShuffle = vm::toggleShuffle,
        onToggleRepeat = vm::toggleRepeatMode,
        onSeekTo = vm::seekTo,
        onSeekFraction = vm::seekToFraction,
        onJumpToQueueIndex = vm::jumpToQueueIndex,
        onDownloadTrack = { vm.downloadTrack(track) },
        onRemoveDownload = { vm.removeTrackFromCache(track.id) },
        onOpenAudioControls = onOpenAudioControls,
        onOpenSleepTimer = onOpenSleepTimer,
        onOpenAudioPipeline = onOpenAudioPipeline,
        onOpenEqualizerStudio = onOpenEqualizerStudio,
        onToggleLyricsTranslation = {
            vm.updateSettings { it.copy(lyricsTranslationEnabled = !it.lyricsTranslationEnabled) }
        },
        onToggleLyricsRomanization = {
            vm.updateSettings { it.copy(lyricsRomanizationEnabled = !it.lyricsRomanizationEnabled) }
        },
        onStepLyricOffsetMs = { delta ->
            val next = stepTrackLyricOffsetMs(trackLyricOffsetMs, delta)
            trackLyricOffsetMs = next
            vm.setTrackLyricOffsetMs(lyricOffsetKey, next)
        },
        onResetLyricOffsetMs = {
            trackLyricOffsetMs = 0L
            vm.setTrackLyricOffsetMs(lyricOffsetKey, 0L)
        },
        onToggleAutoplay = vm::toggleAutoplay,
        onShareInApp = { onShareTrack(SonataShareTarget.Track(track)) },
        onStartRadio = { vm.startQuickRadio(track) },
        onPlayNext = { vm.playNext(track) },
        onAddToQueue = { vm.addToQueue(track) },
        onOpenAlbum = {
            onDismiss()
            vm.openAlbum(
                albumId = track.albumId.orEmpty(),
                albumTitle = track.album.ifBlank { track.title },
                artistName = track.artist,
                coverUrl = track.thumbnailUrl,
            )
        },
        onOpenArtist = {
            onDismiss()
            vm.openArtist("", track.artist)
        },
        onOpenSettings = {
            onDismiss()
            vm.openSettingsSheet()
        },
        onAddToPlaylist = { vm.openAddToPlaylist(listOf(track)) },
        onEnableVideoMode = vm::enableVideoMode,
        onDisableVideoMode = vm::disableVideoMode,
        onSelectVideoQuality = vm::selectVideoQuality,
        onSetVideoFullscreen = vm::setVideoFullscreen,
        onSuppressVideoWarning = vm::setSuppressVideoAudioWarning,
        onSelectLyricFont = { fontId -> vm.updateSettings { it.copy(lyricFontId = fontId) } },
        onStatusMessage = onStatusMessage,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun AddToPlaylistHost(
    vm: SonataViewModel,
    visible: Boolean,
    overrideTitle: String?,
    overrideSubtitle: String?,
    overrideCoverUrl: String?,
    appLanguage: dev.sonata.android.data.AppLanguage,
    onClearMeta: () -> Unit,
) {
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    AddToPlaylistSheet(
        visible = visible,
        targets = libraryState.addToPlaylistTargets,
        playlists = libraryState.playlists,
        existingPlaylistIds = libraryState.addToPlaylistExistingIds,
        overrideTitle = overrideTitle,
        overrideSubtitle = overrideSubtitle,
        overrideCoverUrl = overrideCoverUrl,
        onDismiss = {
            onClearMeta()
            vm.dismissAddToPlaylist()
        },
        onConfirmAdd = { playlistIds, tracks ->
            onClearMeta()
            vm.addTracksToPlaylists(tracks, playlistIds)
            vm.dismissAddToPlaylist()
        },
        onCreatePlaylist = { title, tracks ->
            onClearMeta()
            vm.createPlaylistWithTracks(title, tracks)
        },
        appLanguage = appLanguage,
    )
}


internal fun AndroidArtistPage.toArtistScreenData(
    downloadedIds: Set<String>,
    strings: SonataStrings,
    subscribedArtistIds: Set<String> = emptySet(),
    savedCollectionIds: Set<String> = emptySet(),
): ArtistScreenData {
    val isReleaseSaved: (String) -> Boolean = { releaseId ->
        val norm = normalizeCollectionId(releaseId)
        norm.isNotBlank() && norm in savedCollectionIds
    }
    val latest = latestRelease?.let { card ->
        ArtistReleaseItem(
            id = card.id,
            title = card.title,
            subtitle = card.subtitle,
            kindLabel = if (card.kind == AndroidHomeCardKind.ALBUM) strings.albumLabel else strings.singleLabel,
            thumbnailUrl = card.thumbnailUrl,
            isSaved = isReleaseSaved(card.id),
        )
    }
    val songs = popularTracks.map { t ->
        ArtistTrackItem(
            track = t,
            isExplicit = t.isExplicit,
            isDownloaded = t.id in downloadedIds,
        )
    }
    val albumItems = releases
        .filter { card ->
            card.kind == AndroidHomeCardKind.ALBUM &&
                !card.subtitle.contains("Single", ignoreCase = true) &&
                !card.subtitle.contains("EP", ignoreCase = true)
        }
        .map { card ->
            ArtistReleaseItem(
                id = card.id,
                title = card.title,
                subtitle = card.subtitle,
                kindLabel = strings.albumLabel,
                thumbnailUrl = card.thumbnailUrl,
                isSaved = isReleaseSaved(card.id),
            )
        }
    val singleItems = releases
        .filter { card ->
            card.kind != AndroidHomeCardKind.ALBUM ||
                card.subtitle.contains("Single", ignoreCase = true) ||
                card.subtitle.contains("EP", ignoreCase = true)
        }
        .map { card ->
            ArtistReleaseItem(
                id = card.id,
                title = card.title,
                subtitle = card.subtitle,
                kindLabel = if (card.subtitle.contains("EP", ignoreCase = true)) "EP" else strings.singleLabel,
                thumbnailUrl = card.thumbnailUrl,
                isSaved = isReleaseSaved(card.id),
            )
        }
    val similar = relatedArtists.map { card ->
        ArtistSimilarItem(
            id = card.id,
            name = card.title,
            subtitle = card.subtitle.takeIf { it.isNotBlank() },
            thumbnailUrl = card.thumbnailUrl,
        )
    }
    val subscriptionKey = dev.sonata.android.viewmodel.canonicalArtistSubscriptionKey(id, channelId)
    val subscribed = isSubscribed || subscriptionKey in subscribedArtistIds
    val webdavFallbackSubtitle = if (id.startsWith("webdav:") && subscribers == null && subtitle.isBlank()) {
        listOfNotNull(
            releases.size.takeIf { it > 0 }?.let { strings.servers.serverAlbumsCount(it) },
            popularTracks.size.takeIf { it > 0 }?.let { strings.tracksCount(it) },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    } else {
        null
    }
    return ArtistScreenData(
        id = id,
        name = name,
        subscriberText = subscribers ?: subtitle.takeIf { it.isNotBlank() } ?: webdavFallbackSubtitle,
        monthlyListeners = monthlyListeners?.takeIf { it.isNotBlank() },
        aboutBio = description?.takeIf { it.isNotBlank() },
        avatarUrl = thumbnailUrl,
        isSubscribed = subscribed,
        latestRelease = latest,
        topSongs = songs,
        albums = albumItems,
        singles = singleItems,
        similarArtists = similar,
    )
}

internal fun isCollectionAlbumDetail(
    kindLabel: String?,
    browseId: String,
    strings: dev.sonata.android.ui.i18n.SonataStrings,
): Boolean = kindLabel.equals("Album", ignoreCase = true) ||
    kindLabel.equals("Single", ignoreCase = true) ||
    kindLabel.equals(strings.albumLabel, ignoreCase = true) ||
    kindLabel.equals(strings.singleLabel, ignoreCase = true) ||
    browseId.startsWith("MPRE") ||
    browseId.startsWith("local:album:")
