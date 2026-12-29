@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.ui.screens.ListeningHistoryScreen
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.components.HeldContextTarget
import dev.sonata.android.ui.components.SonataShareTarget
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.screens.ArtistReleaseItem
import dev.sonata.android.ui.screens.ArtistScreen
import dev.sonata.android.ui.screens.MoodCategoryScreen
import dev.sonata.android.ui.screens.RadioMixesScreen
import kotlinx.coroutines.flow.map
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack


@Composable
internal fun PendingAddToPlaylistEffect(
    vm: SonataViewModel,
    pendingAddToPlaylistBrowseId: String?,
    onClearPending: () -> Unit,
    onShowPlaylistStatus: (String, Boolean) -> Unit,
) {
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val addToPlaylistStatus by vm.libraryState.collectSliceAsStateWithLifecycle { it.addToPlaylistStatus }
    val addToPlaylistStatusIsError by vm.libraryState.collectSliceAsStateWithLifecycle { it.addToPlaylistStatusIsError }

    LaunchedEffect(detailState.loading, detailState.collectionTracks, pendingAddToPlaylistBrowseId) {
        val pendingId = pendingAddToPlaylistBrowseId
        if (pendingId != null && !detailState.loading) {
            if (detailState.collectionTracks.isNotEmpty()) {
                vm.openAddToPlaylist(detailState.collectionTracks)
                onClearPending()
            } else if (detailState.collectionTitle != null) {
                onClearPending()
            }
        }
    }

    LaunchedEffect(addToPlaylistStatus) {
        val msg = addToPlaylistStatus
        if (!msg.isNullOrBlank()) {
            onShowPlaylistStatus(msg, addToPlaylistStatusIsError)
            vm.clearAddToPlaylistStatus()
        }
    }
}

@Composable
internal fun SonataBackHandlerHost(
    vm: SonataViewModel,
    hasOverlayOpen: Boolean,
    collectionOpen: Boolean,
    moodCategoryOpen: Boolean,
    showAllMoods: Boolean,
    showListeningHistory: Boolean,
    activeTab: AndroidTab,
    tabBackStack: MutableList<AndroidTab>,
    onCloseListeningHistory: () -> Unit,
    onCloseAllMoods: () -> Unit,
) {
    val hasSearchQuery by vm.searchState.collectSliceAsStateWithLifecycle { it.query.isNotEmpty() }
    val canStepBackFromSearch = activeTab == AndroidTab.Search && hasSearchQuery
    if (!hasOverlayOpen && (collectionOpen || moodCategoryOpen || showAllMoods || showListeningHistory || canStepBackFromSearch || activeTab != AndroidTab.Home)) {
        BackHandler {
            when {
                collectionOpen -> vm.closeCollection()
                moodCategoryOpen -> vm.closeMoodCategory()
                showListeningHistory -> onCloseListeningHistory()
                showAllMoods -> onCloseAllMoods()
                canStepBackFromSearch -> vm.searchDebounced("")
                tabBackStack.isNotEmpty() -> {
                    val prevTab = tabBackStack.removeAt(tabBackStack.lastIndex)
                    vm.selectTab(prevTab)
                }
                activeTab != AndroidTab.Home -> vm.selectTab(AndroidTab.Home)
            }
        }
    }
}

@Composable
internal fun LoginScreenHost(vm: SonataViewModel) {
    val authState by vm.authState.collectAsStateWithLifecycle()
    BackHandler { if (!authState.loginSubmitting) vm.dismissLoginSheet() }
    when (authState.loginSheetProvider) {
        uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC -> {
            YtMusicLoginScreen(
                onCaptured = vm::completeLogin,
                onDismiss = vm::dismissLoginSheet,
                freshSignIn = false,
                submitting = authState.loginSubmitting,
                submissionError = authState.loginError,
            )
        }
        uniffi.sonata_android.AndroidCatalogProvider.TIDAL -> {
            dev.sonata.android.ui.screens.TidalLoginScreen(
                submitting = authState.loginSubmitting,
                errorMessage = authState.loginError,
                onStartPkce = vm::startTidalPkceAuth,
                onCompletePkce = vm::completeTidalPkceAuth,
                onStartDeviceAuth = vm::startTidalDeviceAuth,
                onPollDeviceAuthOnce = vm::pollTidalDeviceAuthOnce,
                onDismiss = vm::dismissLoginSheet,
            )
        }
        uniffi.sonata_android.AndroidCatalogProvider.QOBUZ -> {
            dev.sonata.android.ui.screens.QobuzLoginScreen(
                submitting = authState.loginSubmitting,
                errorMessage = authState.loginError,
                onSubmitCredentials = vm::signInQobuzCredentials,
                onSubmitToken = vm::signInQobuzToken,
                onDismiss = vm::dismissLoginSheet,
            )
        }
        uniffi.sonata_android.AndroidCatalogProvider.DEEZER -> {
            dev.sonata.android.ui.screens.DeezerLoginScreen(
                submitting = authState.loginSubmitting,
                errorMessage = authState.loginError,
                onSubmitArl = vm::signInDeezerArl,
                onDismiss = vm::dismissLoginSheet,
            )
        }
    }
}

@Composable
internal fun EditPlaylistDialogHost(
    vm: SonataViewModel,
    onDismiss: () -> Unit,
) {
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val browseId = detailState.collectionBrowseId ?: return
    dev.sonata.android.ui.components.EditPlaylistDialog(
        initialTitle = detailState.collectionTitle.orEmpty(),
        currentCoverUrl = detailState.collectionCoverUrl,
        onDismiss = onDismiss,
        onSave = { newTitle, newDesc, newPrivacy, coverBytes, mimeType, onComplete ->
            vm.editPlaylist(
                playlistId = browseId,
                title = newTitle,
                description = newDesc,
                privacy = newPrivacy,
                coverBytes = coverBytes,
                mimeType = mimeType,
                onComplete = onComplete,
            )
        },
    )
}

@Composable
internal fun UpdateAvailableDialogHost(vm: SonataViewModel) {
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val info = updateState.updateInfo
    if (updateState.showUpdateDialog && info?.updateAvailable == true) {
        UpdateAvailableDialog(
            info = info,
            downloading = updateState.updateDownloading,
            progress = updateState.updateDownloadProgress,
            detail = updateState.updateDownloadDetail,
            error = updateState.updateError,
            hasDownloadedApk = !updateState.downloadedUpdateApkPath.isNullOrBlank(),
            onDownloadOrInstall = vm::downloadAndInstallUpdate,
            onCancelDownload = vm::cancelUpdateDownload,
            onDismiss = vm::dismissUpdateDialog,
        )
    }
}

@Composable
internal fun ExtensionVerificationDialogHost(vm: SonataViewModel) {
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, vm) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.onAppForegrounded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val pending by vm.pendingExtensionVerification.collectAsStateWithLifecycle()
    val active = pending ?: return
    androidx.compose.runtime.key(active.extensionId, active.authUrl) {
        dev.sonata.android.ui.components.ExtensionVerificationDialog(
            extensionId = active.extensionId,
            authUrl = active.authUrl,
            networkRevision = active.networkRevision,
            onGrantCaptured = { vm.completeExtensionVerification(active.extensionId, active.authUrl, it) },
            onDismiss = vm::dismissExtensionVerification,
            onOpenInteractive = vm::openInteractiveExtensionVerification,
            trySilently = active.trySilently,
            userInitiated = active.userInitiated,
        )
    }
}

@Composable
internal fun DetailScreenHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    isReorderingCollection: Boolean,
    searchQuery: String = "",
    sortOrder: DetailTrackSortOrder = DetailTrackSortOrder.DEFAULT,
    onExitReordering: () -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onMoreOptions: (HeldContextTarget.AlbumOrPlaylistCard) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    val detailDownloads by vm.downloads.collectAsStateWithLifecycle()
    val detailSyncedCollections by vm.syncedCollectionIds.collectAsStateWithLifecycle()
    val detailActiveDownloadCollections by vm.activeDownloadCollectionIds.collectAsStateWithLifecycle()
    val detailNormalizedId = remember(detailState.collectionBrowseId, detailState.collectionTitle) {
        val raw = detailState.collectionBrowseId?.takeIf { it.isNotBlank() }
            ?: detailState.collectionTitle?.takeIf { it.isNotBlank() }
            ?: "collection"
        dev.sonata.android.data.SonataDownloadManager.normalizeCollectionOwnershipId(raw)
    }
    val detailIsSynced = remember(detailNormalizedId, detailSyncedCollections) {
        detailNormalizedId in detailSyncedCollections
    }
    val detailTrackIds = remember(detailState.collectionTracks) {
        detailState.collectionTracks.mapTo(HashSet()) { it.id }
    }
    val detailIsDownloading = remember(detailNormalizedId, detailActiveDownloadCollections) {
        detailNormalizedId.isNotEmpty() && detailNormalizedId in detailActiveDownloadCollections
    }
    val detailAllDownloaded = remember(detailIsSynced, detailTrackIds, detailDownloads) {
        if (!detailIsSynced || detailTrackIds.isEmpty()) false
        else {
            val downloadedIds = detailDownloads.mapTo(HashSet()) { it.videoId }
            detailTrackIds.all { it in downloadedIds }
        }
    }
    val detailBrowseId = detailState.collectionBrowseId
    val detailCanSave = !detailBrowseId.isNullOrBlank() &&
        dev.sonata.android.ui.components.isSaveableExternalCollection(
            browseId = detailBrowseId,
            isOwned = vm.isOwnedEditablePlaylist(detailBrowseId),
        )
    val detailIsSaved = remember(
        detailBrowseId,
        libraryState.savedAlbums,
        libraryState.savedExternalPlaylistIds,
        libraryState.playlists,
    ) {
        !detailBrowseId.isNullOrBlank() && vm.isPlaylistSavedToLibrary(detailBrowseId)
    }
    val canSyncDetailCollection = detailState.collectionBrowseId != SonataViewModel.DOWNLOADS_PLAYLIST_ID &&
        detailState.collectionBrowseId?.startsWith("local:album:") != true
    DetailScreen(
        detailState = detailState,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        isDownloading = detailIsDownloading,
        isSynced = detailIsSynced,
        allDownloaded = detailAllDownloaded,
        isSavedInLibrary = detailIsSaved,
        isPlaylistShuffleEnabled = vm.isPlaylistShuffleEnabled(detailState.collectionBrowseId),
        isReordering = isReorderingCollection,
        fullScreenDetailCover = settings.fullScreenDetailCover,
        artworkTintedPages = settings.artworkTintedPages,
        searchQuery = searchQuery,
        sortOrder = sortOrder,
        onPlayTrack = { track ->
            vm.playCollectionTrack(track, detailState.collectionTracks, detailState.collectionBrowseId)
        },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onPlayAll = {
            vm.playCollectionAll(detailState.collectionTracks, detailState.collectionBrowseId)
        },
        onTogglePlaylistShuffle = {
            vm.togglePlaylistShuffle(detailState.collectionBrowseId)
        },
        onToggleSaveToLibrary = if (detailCanSave) {
            {
                vm.toggleSaveExternalPlaylist(
                    id = detailBrowseId.orEmpty(),
                    title = detailState.collectionTitle.orEmpty(),
                    subtitle = detailState.collectionSubtitle.orEmpty(),
                    coverUrl = detailState.collectionCoverUrl,
                    kindLabel = detailState.collectionKindLabel.orEmpty(),
                )
            }
        } else {
            null
        },
        onDownloadAll = if (canSyncDetailCollection) {
            {
                vm.toggleCollectionOfflineSync(
                    tracks = detailState.collectionTracks,
                    collectionId = detailNormalizedId,
                )
            }
        } else {
            null
        },
        onMoreOptions = {
            onMoreOptions(
                HeldContextTarget.AlbumOrPlaylistCard(
                    browseId = detailState.collectionBrowseId.orEmpty(),
                    title = detailState.collectionTitle.orEmpty(),
                    subtitle = detailState.collectionSubtitle.orEmpty(),
                    coverUrl = detailState.collectionCoverUrl,
                    isAlbum = isCollectionAlbumDetail(
                        detailState.collectionKindLabel,
                        detailState.collectionBrowseId.orEmpty(),
                        strings,
                    ),
                    eyebrow = detailState.collectionKindLabel,
                ),
            )
        },
        onOpenArtist = { artistName -> vm.openArtist("", artistName) },
        onMoveTrack = detailState.collectionBrowseId?.takeIf { it.isNotBlank() }?.let { bid ->
            { fromIndex, toIndex -> vm.reorderCollectionTrack(bid, fromIndex, toIndex) }
        },
        onRemoveTrack = detailState.collectionBrowseId?.takeIf { vm.canRemoveTrackFromCollection(it) }?.let { bid ->
            { track -> vm.removeTrackFromCollection(bid, track) }
        },
        onExitReordering = onExitReordering,
    )
}

@Composable
internal fun MoodCategoryHost(
    vm: SonataViewModel,
    contentPadding: PaddingValues,
    listState: androidx.compose.foundation.lazy.LazyListState,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onCardLongClick: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int?, Rect?) -> Unit,
    onOpenVideoNowPlaying: () -> Unit = {},
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    MoodCategoryScreen(
        title = homeState.moodCategoryTitle.orEmpty(),
        shelves = homeState.moodCategoryShelves,
        loading = homeState.moodCategoryLoading,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        contentPadding = contentPadding,
        listState = listState,
        modifier = Modifier.nestedScroll(navBarScroll),
        onOpenCard = { card, shelfTracks ->
            vm.openCard(card, shelfTracks)
            if (card.kind == AndroidHomeCardKind.VIDEO) {
                onOpenVideoNowPlaying()
            }
        },
        onCardLongClick = onCardLongClick,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
    )
}

@Composable
internal fun AllMoodsHost(
    vm: SonataViewModel,
    animatedArtwork: Boolean,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onCloseAllMoods: () -> Unit,
) {
    val homeExploreState by vm.homeExploreState.collectAsStateWithLifecycle()
    val artPool = remember(homeExploreState.shelves, homeExploreState.exploreShelves) {
        collectHomeMoodFallbackArt(
            shelves = homeExploreState.shelves,
            exploreShelves = homeExploreState.exploreShelves,
        )
    }
    AllMoodsScreen(
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        moodCategories = homeExploreState.moodCategories,
        artPool = artPool,
        animatedArtwork = animatedArtwork,
        onOpenMood = { title ->
            onCloseAllMoods()
            vm.openMood(title)
        },
        onOpenMoodCategory = { title, browseId, params ->
            onCloseAllMoods()
            vm.openMoodCategory(title, browseId, params)
        },
    )
}

@Composable
internal fun ListeningHistoryHost(
    vm: SonataViewModel,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
) {
    val lastPlayedTracks by vm.libraryState.collectSliceAsStateWithLifecycle { it.lastPlayedTracks }
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    ListeningHistoryScreen(
        tracks = lastPlayedTracks,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onShuffleAll = { tracks -> vm.toggleShuffleAndPlay(tracks) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
    )
}

@Composable
internal fun HomeTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    onLastPlayedTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    onCardLongClick: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit,
    onPlaylistLongClick: (uniffi.sonata_android.AndroidPlaylist, Rect?) -> Unit,
    onPinnedLongClick: (PinnedCollectionEntry, Rect?) -> Unit,
    onShowAllMoods: () -> Unit,
    onOpenVideoNowPlaying: () -> Unit = {},
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    HomeTabContent(
        homeState = homeState,
        libraryState = libraryState,
        authState = authState,
        serversState = serversState,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        settings = settings,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        onRefresh = vm::loadHome,
        onSignIn = { vm.openProviderSignInPicker() },
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onLastPlayedTrackLongClick = onLastPlayedTrackLongClick,
        onCardLongClick = onCardLongClick,
        onPlaylistLongClick = onPlaylistLongClick,
        onPinnedLongClick = onPinnedLongClick,
        onOpenCard = { card, shelfTracks ->
            vm.openCard(card, shelfTracks)
            if (card.kind == AndroidHomeCardKind.VIDEO) {
                onOpenVideoNowPlaying()
            }
        },
        onOpenPlaylist = vm::openPlaylist,
        onOpenPinnedCollection = vm::openPinnedCollection,
        onOpenMood = vm::openMood,
        onSelectHomeMoodChip = vm::selectHomeMoodChip,
        onOpenMoodCategory = vm::openMoodCategory,
        onShowAllMoods = onShowAllMoods,
        onStartPersonalStation = vm::startPersonalStation,
        onStartDiscoveryStation = vm::startDiscoveryStation,
        onOpenServers = { srvId -> vm.openServersScreen(srvId) },
    )
}

@Composable
internal fun ExploreTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onCardLongClick: (AndroidHomeCard, Rect?) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onOpenVideoNowPlaying: () -> Unit = {},
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val playlists by vm.libraryState.collectSliceAsStateWithLifecycle { it.playlists }
    val likedTrackIds by vm.libraryState.collectSliceAsStateWithLifecycle { it.likedTrackIds }
    val lastPlayedTracks by vm.libraryState.collectSliceAsStateWithLifecycle { it.lastPlayedTracks }
    val personalOnlyMode by vm.serversState.collectSliceAsStateWithLifecycle { it.personalOnlyMode }
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val activeTrackId = activeTrack?.id
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    ExploreTabContent(
        homeState = homeState,
        playlists = playlists,
        likedTrackIds = likedTrackIds,
        personalOnlyMode = personalOnlyMode,
        lastPlayedTracks = lastPlayedTracks,
        activeTrackId = activeTrackId,
        isPlaying = isPlaying,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        appLanguage = settings.appLanguage,
        animatedArtwork = settings.animatedArtwork,
        squareVideoThumbnails = settings.squareVideoThumbnails,
        onRefresh = vm::loadHome,
        onOpenMood = vm::openMood,
        onOpenMoodCategory = vm::openMoodCategory,
        onOpenCard = { card, shelfTracks ->
            vm.openCard(card, shelfTracks)
            if (card.kind == AndroidHomeCardKind.VIDEO) {
                onOpenVideoNowPlaying()
            }
        },
        onCardLongClick = onCardLongClick,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onStartDiscoveryStation = vm::startDiscoveryStation,
        activeTrack = activeTrack,
        onStartQuickRadio = { tr -> vm.startQuickRadio(tr) },
        onStartPersonalStation = vm::startPersonalStation,
    )
}

@Composable
internal fun PersonalMixDetailHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    mixId: String,
    backdrop: LayerBackdrop,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onBack: () -> Unit,
) {
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val personalMixesState by vm.personalMixesState.collectAsStateWithLifecycle()
    val mix = remember(personalMixesState.mixes, mixId) {
        personalMixesState.mixes.firstOrNull { it.id == mixId }
    } ?: return
    val mixStrings = remember(settings.appLanguage) {
        dev.sonata.android.ui.i18n.mixUiStrings(settings.appLanguage)
    }
    dev.sonata.android.ui.screens.PersonalMixPlaylistDetailScreen(
        mix = mix,
        activeTrackId = activeTrack?.id,
        appLanguage = settings.appLanguage,
        strings = mixStrings,
        contentPadding = contentPadding,
        fullScreenCoverArt = settings.fullScreenCoverArt && settings.fullScreenDetailCover,
        animatedArtwork = settings.animatedArtwork && !settings.reduceAnimation,
        isRefreshing = personalMixesState.refreshingMixId == mix.id,
        isSaving = personalMixesState.savingMixId == mix.id,
        isSaved = mix.id in personalMixesState.savedMixIds,
        onBack = onBack,
        onEnqueue = { vm.enqueuePersonalMix(mix) },
        onPlayNow = { vm.playPersonalMixNow(mix) },
        onSave = { vm.savePersonalMixToLibrary(mix) },
        onRefreshMix = { vm.refreshPersonalMix(mix.id) },
        onPlayTrack = { track -> vm.playTrack(track, mix.tracks.map { it.track }) },
        onExclude = vm::excludeFromMixes,
        modifier = Modifier.nestedScroll(navBarScroll),
        backdrop = backdrop,
    )
}

@Composable
internal fun RadioTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    contentPadding: PaddingValues,
    listState: androidx.compose.foundation.lazy.LazyListState,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    selectedMixId: String?,
    onSelectedMixIdChange: (String?) -> Unit,
    onCardLongClick: (AndroidHomeCard, Rect?) -> Unit,
) {
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val lastPlayedTracks by vm.libraryState.collectSliceAsStateWithLifecycle { it.lastPlayedTracks }
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val personalOnlyMode by vm.serversState.collectSliceAsStateWithLifecycle { it.personalOnlyMode }
    val personalMixesState by vm.personalMixesState.collectAsStateWithLifecycle()
    RadioMixesScreen(
        homeShelves = homeState.shelves,
        radioMixShelves = homeState.radioMixShelves,
        activeTrack = activeTrack,
        contentPadding = contentPadding,
        onStartQuickRadio = { vm.startQuickRadio(activeTrack) },
        onCardClick = { card -> vm.openCard(card, emptyList()) },
        onCardLongClick = onCardLongClick,
        onMoodQueryClick = { title, query -> vm.openMood(title.ifBlank { query }) },
        modifier = Modifier.nestedScroll(navBarScroll),
        listState = listState,
        lastPlayedTracks = lastPlayedTracks,
        refreshing = homeState.refreshing,
        onRefresh = vm::loadHome,
        onStartTrackRadio = { tr -> vm.startQuickRadio(tr) },
        onStartPersonalStation = vm::startPersonalStation,
        onStartDiscoveryStation = vm::startDiscoveryStation,
        personalOnlyMode = personalOnlyMode,
        appLanguage = settings.appLanguage,
        animatedArtwork = settings.animatedArtwork && !settings.reduceAnimation,
        fullScreenCoverArt = settings.fullScreenCoverArt && settings.fullScreenDetailCover,
        selectedMixId = selectedMixId,
        onSelectedMixIdChange = onSelectedMixIdChange,
        personalMixesState = personalMixesState,
        onLoadMixes = vm::loadPersonalMixes,
        onRefreshSingleMix = vm::refreshPersonalMix,
        onEnqueueMix = vm::enqueuePersonalMix,
        onPlayMixNow = vm::playPersonalMixNow,
        onPlayTrackInMix = { track, queue -> vm.playTrack(track, queue) },
        onSaveMixToLibrary = vm::savePersonalMixToLibrary,
        onExcludeFromMixes = vm::excludeFromMixes,
        onRemoveMixExclusion = vm::removeMixExclusion,
        onSetHistoryPaused = vm::setMixHistoryPaused,
        onClearHistory = vm::clearMixHistory,
    )
}

@Composable
internal fun LibraryTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onPlaylistLongClick: (uniffi.sonata_android.AndroidPlaylist, Rect?) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
) {
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val homeShelves by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.shelves }
    val homeTracks by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.tracks }
    val statsSummary by vm.ecosystemState.collectSliceAsStateWithLifecycle { it.statsSummary }
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val activeTrackTitle by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.title }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val latestDownloadCoverUrl = remember(downloads) {
        downloads.maxByOrNull { it.downloadedAtMs }?.coverUrl?.takeIf { it.isNotBlank() }
            ?: downloads.firstOrNull { !it.coverUrl.isNullOrBlank() }?.coverUrl
    }
    LibraryTabContent(
        libraryState = libraryState,
        authState = authState,
        serversState = serversState,
        homeShelves = homeShelves,
        homeTracks = homeTracks,
        activeTrackId = activeTrackId,
        activeTrackTitle = activeTrackTitle,
        isPlaying = isPlaying,
        downloadsCount = downloads.size,
        latestDownloadCoverUrl = latestDownloadCoverUrl,
        listState = listState,
        contentPadding = contentPadding,
        modifier = Modifier.nestedScroll(navBarScroll),
        appLanguage = settings.appLanguage,
        localMusicEnabled = settings.localMusicEnabled,
        onSignIn = { vm.openProviderSignInPicker() },
        onOpenPlaylist = vm::openPlaylist,
        onPlaylistLongClick = onPlaylistLongClick,
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onOpenDownloads = vm::openDownloadsPlaylist,
        onOpenServers = { srvId -> vm.openServersScreen(srvId) },
        onOpenArtist = { id, name -> vm.openArtist(id, name) },
        onRequestLocalPermission = onRequestLocalPermission,
        onRescanLocalMusic = vm::scanLocalMusic,
        onCreatePersonalPlaylist = vm::createPersonalPlaylist,
        onLoadServerSource = { srvId -> vm.loadServerSourceSummary(srvId) },
        onOpenAlbumOrPlaylist = { id, title, cover, sub, kind ->
            vm.openAlbumOrPlaylist(
                id = id,
                title = title,
                coverUrl = cover,
                subtitle = sub,
                kindLabel = kind,
            )
        },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        statsSummary = statsSummary,
        onOpenStats = vm::openStatsScreen,
        onOpenDislikedSongs = vm::openDislikedSongsPlaylist,
    )
}

@Composable
internal fun SearchTabHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    listState: androidx.compose.foundation.lazy.LazyListState,
    contentPadding: PaddingValues,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
) {
    val searchState by vm.searchState.collectAsStateWithLifecycle()
    val homeState by vm.homeExploreState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val serversState by vm.serversState.collectAsStateWithLifecycle()
    val activeProvider by vm.authState.collectSliceAsStateWithLifecycle { it.activeProvider }
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    LaunchedEffect(vm) {
        vm.refreshSearchExtensionProviders()
    }
    Column(modifier = Modifier.fillMaxSize()) {
        if (searchState.availableExtensionProviders.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = contentPadding.calculateTopPadding() + 4.dp, bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "search_provider_default") {
                    val selected = searchState.selectedExtensionProviderId == null
                    FilterChip(
                        selected = selected,
                        onClick = { vm.selectSearchExtensionProvider(null) },
                        label = { Text("Sonata") },
                    )
                }
                items(
                    items = searchState.availableExtensionProviders,
                    key = { "search_provider_${it.id}" },
                ) { provider ->
                    val selected = searchState.selectedExtensionProviderId == provider.id
                    FilterChip(
                        selected = selected,
                        onClick = { vm.selectSearchExtensionProvider(provider.id) },
                        label = { Text(provider.displayName) },
                    )
                }
            }
        }
        val adjustedPadding = if (searchState.availableExtensionProviders.isNotEmpty()) {
            PaddingValues(
                start = contentPadding.calculateStartPadding(androidx.compose.ui.platform.LocalLayoutDirection.current),
                top = 4.dp,
                end = contentPadding.calculateEndPadding(androidx.compose.ui.platform.LocalLayoutDirection.current),
                bottom = contentPadding.calculateBottomPadding(),
            )
        } else {
            contentPadding
        }
        SearchTabContent(
            searchState = searchState,
            homeState = homeState,
            libraryState = libraryState,
            serversState = serversState,
            activeProvider = activeProvider,
            activeTrackId = activeTrackId,
            isPlaying = isPlaying,
            listState = listState,
            contentPadding = adjustedPadding,
            modifier = Modifier.weight(1f).nestedScroll(navBarScroll),
            appLanguage = settings.appLanguage,
            onSearchQuery = { q -> vm.searchDebounced(q) },
            onRemoveRecentSearch = vm::removeRecentSearch,
            onClearRecentSearches = vm::clearRecentSearches,
            onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
            onTrackOptions = onTrackOptions,
            onTrackLongClick = onTrackLongClick,
            onOpenPlaylist = vm::openPlaylist,
            onOpenCard = { vm.openCard(it) },
            onOpenAlbumOrPlaylist = { id, title, cover, sub, kind ->
                vm.openAlbumOrPlaylist(
                    id = id,
                    title = title,
                    coverUrl = cover,
                    subtitle = sub,
                    kindLabel = kind,
                )
            },
        )
    }
}

@Composable
internal fun ArtistScreenHost(
    vm: SonataViewModel,
    settings: SonataSettingsState,
    artistBackdrop: LayerBackdrop,
    bottomBarInset: androidx.compose.ui.unit.Dp,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    hasBlockingOverlay: Boolean,
    onShareTarget: (SonataShareTarget) -> Unit,
    onStatusMessage: (String) -> Unit,
    onAvatarClick: () -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onReleaseLongClick: (ArtistReleaseItem, Rect?) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val activeTrackId by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack?.id }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val downloadedIds = remember(downloads) { downloads.map { it.videoId }.toSet() }
    val savedCollectionIds = remember(
        libraryState.savedAlbums,
        libraryState.savedExternalPlaylistIds,
        libraryState.ownedPlaylistIds,
        libraryState.playlists,
    ) {
        buildSet {
            addAll(libraryState.savedExternalPlaylistIds)
            for (alb in libraryState.savedAlbums) {
                val norm = normalizeCollectionId(alb.id)
                if (norm.isNotBlank()) add(norm)
            }
            for (pl in libraryState.playlists) {
                val norm = normalizeCollectionId(pl.id)
                if (norm.isNotBlank() && norm !in libraryState.ownedPlaylistIds) {
                    add(norm)
                }
            }
        }
    }
    val artistData = remember(
        detailState.artistPage,
        libraryState.subscribedArtistIds,
        savedCollectionIds,
        downloadedIds,
        strings,
    ) {
        detailState.artistPage?.toArtistScreenData(
            downloadedIds = downloadedIds,
            strings = strings,
            subscribedArtistIds = libraryState.subscribedArtistIds,
            savedCollectionIds = savedCollectionIds,
        )
    }
    BackHandler(enabled = !hasBlockingOverlay) {
        vm.closeArtist()
    }
    ArtistScreen(
        artist = artistData,
        loading = detailState.artistLoading,
        activeTrackId = activeTrackId,
        userAvatarUrl = if (authState.signedIn) authState.accountProfile?.avatarUrl else null,
        backdrop = artistBackdrop,
        artworkTintedPages = settings.artworkTintedPages,
        contentBottomPadding = PaddingValues(bottom = bottomBarInset),
        onBack = vm::closeArtist,
        onShareArtist = { data ->
            onShareTarget(
                SonataShareTarget.Artist(
                    artistId = data.id,
                    artistName = data.name,
                    subscribers = data.monthlyListeners ?: data.subscriberText,
                    avatarUrl = data.avatarUrl,
                ),
            )
        },
        onAvatarClick = onAvatarClick,
        onPlayTopSongs = { data ->
            val tracks = data.topSongs.map { it.track }
            tracks.firstOrNull()?.let { first -> vm.playTrack(first, tracks) }
        },
        onShuffleTopSongs = { data ->
            val tracks = data.topSongs.map { it.track }
            if (tracks.isNotEmpty()) vm.toggleShuffleAndPlay(tracks)
        },
        onToggleSubscribe = { data ->
            vm.toggleArtistSubscription(
                artistId = data.id,
                channelId = detailState.artistPage?.channelId,
                artistName = data.name,
            )
            onStatusMessage(
                if (data.isSubscribed) strings.unfollowedArtistStatus(data.name) else strings.followedArtistStatus(data.name),
            )
        },
        onOpenRelease = { release ->
            vm.openAlbumOrPlaylist(
                id = release.id,
                title = release.title,
                coverUrl = release.thumbnailUrl,
                subtitle = release.subtitle,
                kindLabel = release.kindLabel,
                year = release.year,
            )
        },
        onSaveRelease = { release ->
            vm.toggleSaveExternalPlaylist(
                id = release.id,
                title = release.title,
                subtitle = release.subtitle,
                coverUrl = release.thumbnailUrl,
                kindLabel = release.kindLabel,
            )
        },
        onPlayTrack = { track, queue -> vm.playTrack(track, queue) },
        onTrackOptions = onTrackOptions,
        onTrackLongClick = onTrackLongClick,
        onReleaseLongClick = onReleaseLongClick,
        onOpenAllTopSongs = { data ->
            val tracks = data.topSongs.map { it.track }
            tracks.firstOrNull()?.let { first -> vm.playTrack(first, tracks) }
        },
        onOpenSimilarArtist = { similar -> vm.openArtist(similar.id, similar.name) },
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(navBarScroll),
    )
}
