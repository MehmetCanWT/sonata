@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.TopFadeBlur
import dev.sonata.android.ui.components.HeldContextMenu
import dev.sonata.android.ui.components.HeldContextTarget
import dev.sonata.android.ui.components.SonataShareTarget
import dev.sonata.android.ui.components.TrackOptionsMenu
import dev.sonata.android.ui.components.UserMenuSheet
import dev.sonata.android.ui.screens.FollowedArtistsScreen
import uniffi.sonata_android.AndroidTrack


@Composable
internal fun TopFadeBlurOverlay(
    activeListState: androidx.compose.foundation.lazy.LazyListState,
    alwaysScrolled: Boolean,
    enabled: Boolean,
    pageColor: Color,
    topHeight: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val scrolled by remember(activeListState, alwaysScrolled) {
        derivedStateOf {
            alwaysScrolled ||
                activeListState.firstVisibleItemIndex > 0 ||
                activeListState.firstVisibleItemScrollOffset > 28
        }
    }
    val alphaState = animateFloatAsState(
        targetValue = if (enabled && scrolled) 1f else 0f,
        animationSpec = tween(180),
        label = "topFadeAlpha",
    )
    TopFadeBlur(
        pageColor = pageColor,
        topHeight = topHeight,
        modifier = modifier.graphicsLayer { alpha = alphaState.value },
    )
}

@Composable
internal fun FloatingTopChromeHost(
    vm: SonataViewModel,
    showAllMoods: Boolean,
    showListeningHistory: Boolean,
    onCloseListeningHistory: () -> Unit,
    onCloseAllMoods: () -> Unit,
    onOpenHistory: () -> Unit,
    scrollCollapseProvider: () -> Float = { 0f },
    detailSearchActive: Boolean = false,
    detailSearchQuery: String = "",
    detailSortOrder: DetailTrackSortOrder = DetailTrackSortOrder.DEFAULT,
    onToggleDetailSearch: () -> Unit = {},
    onDetailSearchQueryChange: (String) -> Unit = {},
    onDetailSortOrderChange: (DetailTrackSortOrder) -> Unit = {},
    onDetailMoreClick: (() -> Unit)? = null,
    onShareCollection: (SonataShareTarget.Collection) -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current
    val navState by vm.navigationState.collectAsStateWithLifecycle()
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val moodCategoryTitle by vm.homeExploreState.collectSliceAsStateWithLifecycle { it.moodCategoryTitle }
    val query by vm.searchState.collectSliceAsStateWithLifecycle { it.query }
    val authState by vm.authState.collectAsStateWithLifecycle()
    FloatingTopChrome(
        navigationState = navState,
        collectionBrowseId = detailState.collectionBrowseId,
        collectionTitle = detailState.collectionTitle,
        moodCategoryTitle = moodCategoryTitle,
        query = query,
        signedIn = authState.signedIn,
        accountProfile = authState.accountProfile,
        showAllMoods = showAllMoods,
        showListeningHistory = showListeningHistory,
        onBack = {
            when {
                detailState.collectionTitle != null -> vm.closeCollection()
                moodCategoryTitle != null -> vm.closeMoodCategory()
                showListeningHistory -> onCloseListeningHistory()
                showAllMoods -> onCloseAllMoods()
            }
        },
        onQueryChange = vm::searchDebounced,
        onSearchSubmit = { vm.search() },
        onShareCollectionClick = {
            val browseId = detailState.collectionBrowseId.orEmpty()
            val colTitle = detailState.collectionTitle.orEmpty()
            if (colTitle.isNotBlank()) {
                onShareCollection(
                    SonataShareTarget.Collection(
                        browseId = browseId,
                        collectionTitle = colTitle,
                        collectionSubtitle = detailState.collectionSubtitle.orEmpty(),
                        coverUrl = detailState.collectionCoverUrl
                            ?: detailState.collectionTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        isAlbum = detailState.collectionKindLabel.equals("Album", ignoreCase = true) ||
                            detailState.collectionKindLabel.equals("Single", ignoreCase = true) ||
                            detailState.collectionKindLabel.equals(strings.albumLabel, ignoreCase = true) ||
                            detailState.collectionKindLabel.equals(strings.singleLabel, ignoreCase = true) ||
                            browseId.startsWith("MPRE"),
                        trackCount = detailState.collectionTracks.size.takeIf { it > 0 },
                        year = detailState.collectionYear,
                    ),
                )
            }
        },
        onHistoryClick = onOpenHistory,
        onAvatarClick = onAvatarClick,
        modifier = modifier,
        scrollCollapseProvider = scrollCollapseProvider,
        detailSearchActive = detailSearchActive,
        detailSearchQuery = detailSearchQuery,
        detailSortOrder = detailSortOrder,
        onToggleDetailSearch = onToggleDetailSearch,
        onDetailSearchQueryChange = onDetailSearchQueryChange,
        onDetailSortOrderChange = onDetailSortOrderChange,
        onDetailMoreClick = onDetailMoreClick,
    )
}

@Composable
internal fun BottomNavAndConnectHost(
    vm: SonataViewModel,
    appLanguage: dev.sonata.android.data.AppLanguage,
    navBarScroll: dev.sonata.android.floatingtabbar.FloatingTabBarScrollConnection,
    onNavigateTab: (AndroidTab) -> Unit,
    onExpandNowPlaying: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navTab by vm.navigationState.collectSliceAsStateWithLifecycle { it.activeTab }
    val personalOnlyMode by vm.navigationState.collectSliceAsStateWithLifecycle { it.personalOnlyMode }
    val activeTrack by vm.playbackState.collectSliceAsStateWithLifecycle { it.activeTrack }
    val isPlaying by vm.playbackState.collectSliceAsStateWithLifecycle { it.isPlaying }
    val isBuffering by vm.playbackState.collectSliceAsStateWithLifecycle { it.isBuffering }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SonataGlassNavBar(
            selectedTab = navTab,
            onTabSelected = onNavigateTab,
            scrollConnection = navBarScroll,
            activeTrack = activeTrack,
            isPlaying = isPlaying,
            isBuffering = isBuffering,
            onPlayPause = vm::togglePlayPause,
            onNext = vm::nextTrack,
            onPrevious = vm::prevTrack,
            onExpand = onExpandNowPlaying,
            personalOnlyMode = personalOnlyMode,
        )
    }
}

@Composable
internal fun TrackOptionsHost(
    vm: SonataViewModel,
    target: TrackMenuRequest?,
    backdrop: LayerBackdrop,
    onDismiss: () -> Unit,
    onShare: (SonataShareTarget.Track) -> Unit,
    onShowAudioPipeline: () -> Unit,
    onEditMetadata: ((AndroidTrack) -> Unit)? = null,
) {
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val menuDownloads by vm.downloads.collectAsStateWithLifecycle()
    val menuActiveDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
    TrackOptionsMenu(
        track = target?.track,
        isLiked = target?.track?.id?.let { it in libraryState.likedTrackIds } == true,
        isDisliked = target?.track?.id?.let { it in libraryState.dislikedTrackIds } == true,
        isDownloaded = target?.track?.id?.let { id -> menuDownloads.any { it.videoId == id } } == true,
        activeDownload = target?.track?.id?.let { menuActiveDownloads[it] },
        backdrop = backdrop,
        anchorBounds = target?.anchorBounds,
        onDismiss = onDismiss,
        onToggleLike = { t -> vm.toggleStarTrack(t.id, t) },
        onToggleDislike = { t -> vm.toggleDislikeTrack(t) },
        onShareInApp = { t -> onShare(SonataShareTarget.Track(t)) },
        onAddToPlaylist = { t -> vm.openAddToPlaylist(listOf(t)) },
        onRemoveFromPlaylist = detailState.collectionBrowseId
            ?.takeIf { bid ->
                detailState.collectionTitle != null &&
                    vm.canRemoveTrackFromCollection(bid) &&
                    target?.track?.id?.let { tid -> detailState.collectionTracks.any { it.id == tid } } == true
            }
            ?.let { bid ->
                { t -> vm.removeTrackFromCollection(bid, t) }
            },
        onStartRadio = { t -> vm.startQuickRadio(t) },
        onPlayNext = { t -> vm.playNext(t) },
        onAddToQueue = { t -> vm.addToQueue(t) },
        onDownloadTrack = { t -> vm.downloadTrack(t) },
        onRemoveFromCache = { t -> vm.removeTrackFromCache(t.id) },
        onOpenAlbum = { t ->
            vm.openAlbum(
                albumId = t.albumId.orEmpty(),
                albumTitle = t.album.ifBlank { t.title },
                artistName = t.artist,
                coverUrl = t.thumbnailUrl,
            )
        },
        onOpenArtist = { t -> vm.openArtist("", t.artist) },
        onSongInfo = { _ -> onShowAudioPipeline() },
        onEditMetadata = onEditMetadata,
    )
}

@Composable
internal fun HeldContextMenuHost(
    vm: SonataViewModel,
    target: HeldContextTarget?,
    backdrop: LayerBackdrop,
    onToggleReordering: () -> Unit,
    onEditPlaylist: () -> Unit,
    onDeletePlaylist: (HeldContextTarget.AlbumOrPlaylistCard) -> Unit,
    onDismiss: () -> Unit,
    onShare: (SonataShareTarget) -> Unit,
    onShowAudioPipeline: () -> Unit,
    onSetCollectionPickerMeta: (HeldContextTarget.AlbumOrPlaylistCard) -> Unit,
    onSetPendingAddBrowseId: (String) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val detailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val heldDownloads by vm.downloads.collectAsStateWithLifecycle()
    val heldActiveDownloads by vm.activeDownloads.collectAsStateWithLifecycle()
    val heldSyncedCollections by vm.syncedCollectionIds.collectAsStateWithLifecycle()
    val targetTrack = (target as? HeldContextTarget.TrackRow)?.track
    val targetCollection = target as? HeldContextTarget.AlbumOrPlaylistCard
    val targetColId = targetCollection?.browseId
    val targetNormalizedColId = targetColId?.let(dev.sonata.android.data.SonataDownloadManager::normalizeCollectionOwnershipId)
    val targetIsCollectionSynced = targetNormalizedColId != null && targetNormalizedColId in heldSyncedCollections
    val targetCanDownloadCollection = targetColId != SonataViewModel.DOWNLOADS_PLAYLIST_ID &&
        targetColId?.startsWith("local:album:") != true
    val targetIsPinned = targetColId?.let { vm.isCollectionPinned(it) } == true
    val targetCanSave = targetColId != null &&
        dev.sonata.android.ui.components.isSaveableExternalCollection(
            browseId = targetColId,
            isOwned = vm.isOwnedEditablePlaylist(targetColId),
        )
    val targetIsSaved = targetColId?.let { vm.isPlaylistSavedToLibrary(it) } == true
    val targetIsActiveCollection = targetColId != null && targetColId == detailState.collectionBrowseId
    val targetCanEdit = targetIsActiveCollection && vm.isOwnedEditablePlaylist(targetColId)
    val targetCanDelete = targetColId != null && vm.isDeletablePlaylist(targetColId)
    val targetCanReorder = targetIsActiveCollection && detailState.collectionTracks.size > 1
    val targetCanDeduplicate = targetColId?.startsWith(dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX) == true
    HeldContextMenu(
        target = target,
        isLiked = targetTrack?.id?.let { it in libraryState.likedTrackIds } == true,
        isDisliked = targetTrack?.id?.let { it in libraryState.dislikedTrackIds } == true,
        isDownloaded = targetTrack?.id?.let { id -> heldDownloads.any { it.videoId == id } } == true,
        activeDownload = targetTrack?.id?.let { heldActiveDownloads[it] },
        isCollectionPinned = targetIsPinned,
        isCollectionSynced = targetIsCollectionSynced,
        canDownloadCollection = targetCanDownloadCollection,
        isCollectionSavedToLibrary = targetIsSaved,
        canSaveCollectionToLibrary = targetCanSave,
        onTogglePinCollection = { col ->
            vm.togglePinCollection(
                id = col.browseId,
                title = col.title,
                subtitle = col.subtitle,
                coverUrl = col.coverUrl,
                kindLabel = col.eyebrow.orEmpty(),
                isAlbum = col.isAlbum,
            )
        },
        onToggleSaveCollectionToLibrary = { col ->
            vm.toggleSaveExternalPlaylist(
                id = col.browseId,
                title = col.title,
                subtitle = col.subtitle,
                coverUrl = col.coverUrl,
                kindLabel = col.eyebrow.orEmpty(),
            )
        },
        onEditCollection = if (targetCanEdit) { { _ -> onEditPlaylist() } } else null,
        onReorderCollectionTracks = if (targetCanReorder) { { _ -> onToggleReordering() } } else null,
        onDeduplicateCollection = targetColId?.takeIf { targetCanDeduplicate }?.let { bid ->
            { vm.deduplicatePersonalPlaylist(bid) }
        },
        onDeleteCollection = if (targetCanDelete) { { col -> onDeletePlaylist(col) } } else null,
        backdrop = backdrop,
        onDismiss = onDismiss,
        onToggleLike = { t -> vm.toggleStarTrack(t.id, t) },
        onToggleDislike = { t -> vm.toggleDislikeTrack(t) },
        onShareTrack = { t -> onShare(SonataShareTarget.Track(t)) },
        onAddTrackToPlaylist = { t -> vm.openAddToPlaylist(listOf(t)) },
        onStartRadio = { t -> vm.startQuickRadio(t) },
        onPlayTrackNext = { t -> vm.playNext(t) },
        onAddTrackToQueue = { t -> vm.addToQueue(t) },
        onDownloadTrack = { t -> vm.downloadTrack(t) },
        onRemoveFromCache = { t -> vm.removeTrackFromCache(t.id) },
        onOpenAlbum = { t ->
            vm.openAlbum(
                albumId = t.albumId.orEmpty(),
                albumTitle = t.album.ifBlank { t.title },
                artistName = t.artist,
                coverUrl = t.thumbnailUrl,
            )
        },
        onOpenArtist = { t -> vm.openArtist("", t.artist) },
        onSongInfo = { _ -> onShowAudioPipeline() },
        onRemoveFromPlaylist = detailState.collectionBrowseId
            ?.takeIf { bid ->
                detailState.collectionTitle != null &&
                    vm.canRemoveTrackFromCollection(bid) &&
                    targetTrack?.id?.let { tid -> detailState.collectionTracks.any { it.id == tid } } == true
            }
            ?.let { bid ->
                { t -> vm.removeTrackFromCollection(bid, t) }
            },
        onRemoveFromLastPlayed = vm::removeFromLastPlayed,
        onPlayCollection = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.playCollectionAll(detailState.collectionTracks, col.browseId)
            } else if (col.browseId == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                vm.openDownloadsPlaylist()
            } else {
                vm.openAlbumOrPlaylist(
                    id = col.browseId,
                    title = col.title,
                    coverUrl = col.coverUrl,
                    subtitle = col.subtitle,
                    kindLabel = if (col.isAlbum) strings.albumLabel else strings.playlistLabel,
                )
            }
        },
        onShuffleCollection = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.toggleShuffleAndPlay(detailState.collectionTracks)
            } else {
                vm.playCollectionShuffled(
                    browseId = col.browseId,
                    title = col.title,
                    subtitle = col.subtitle,
                    coverUrl = col.coverUrl,
                )
            }
        },
        onAddCollectionToPlaylist = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.openAddToPlaylist(detailState.collectionTracks)
            } else {
                onSetCollectionPickerMeta(col)
                onSetPendingAddBrowseId(col.browseId)
                vm.openAlbumOrPlaylist(
                    id = col.browseId,
                    title = col.title,
                    coverUrl = col.coverUrl,
                    subtitle = col.subtitle,
                    kindLabel = if (col.isAlbum) strings.albumLabel else strings.playlistLabel,
                )
            }
        },
        onPlayCollectionNext = { col -> vm.enqueueCollectionNext(col.browseId) },
        onAddCollectionToQueue = { col -> vm.enqueueCollectionLater(col.browseId) },
        onDownloadCollection = { col ->
            if (col.browseId == detailState.collectionBrowseId && detailState.collectionTracks.isNotEmpty()) {
                vm.downloadCollection(
                    tracks = detailState.collectionTracks,
                    collectionId = col.browseId.ifBlank { col.title },
                )
            } else {
                vm.downloadCollectionById(col.browseId)
            }
        },
        onOpenCollection = { col ->
            if (col.browseId == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                vm.openDownloadsPlaylist()
            } else {
                vm.openAlbumOrPlaylist(
                    id = col.browseId,
                    title = col.title,
                    coverUrl = col.coverUrl,
                    subtitle = col.subtitle,
                    kindLabel = if (col.isAlbum) strings.albumLabel else strings.playlistLabel,
                )
            }
        },
        onShareCollection = { col ->
            onShare(
                SonataShareTarget.Collection(
                    browseId = col.browseId,
                    collectionTitle = col.title,
                    collectionSubtitle = col.subtitle,
                    coverUrl = col.coverUrl,
                    isAlbum = col.isAlbum,
                ),
            )
        },
    )
}

@Composable
internal fun UserMenuHost(
    vm: SonataViewModel,
    visible: Boolean,
    backdrop: LayerBackdrop,
    onDismiss: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenFollowedArtists: () -> Unit,
) {
    val authState by vm.authState.collectAsStateWithLifecycle()
    val userMenuDownloads by vm.downloads.collectAsStateWithLifecycle()
    val followedArtistsCount by vm.libraryState.collectSliceAsStateWithLifecycle { it.followedArtists.size }
    UserMenuSheet(
        visible = visible,
        signedIn = authState.signedIn,
        accountProfile = authState.accountProfile,
        downloadedCount = userMenuDownloads.size,
        followedArtistsCount = followedArtistsCount,
        backdrop = backdrop,
        onDismiss = onDismiss,
        onSignIn = { vm.openProviderSignInPicker() },
        onSignOut = vm::signOut,
        onOpenDownloads = onOpenDownloads,
        onOpenHistory = onOpenHistory,
        onOpenFollowedArtists = onOpenFollowedArtists,
        onOpenSettings = vm::openSettingsSheet,
        activeProvider = authState.activeProvider,
        onSignInProvider = { provider -> vm.openLoginSheet(provider) },
        onSignOutProvider = vm::signOutProvider,
    )
}

@Composable
internal fun ProviderSignInPickerHost(
    vm: SonataViewModel,
    visible: Boolean,
    backdrop: LayerBackdrop,
    onDismiss: () -> Unit,
) {
    val authState by vm.authState.collectAsStateWithLifecycle()
    dev.sonata.android.ui.components.ProviderSignInPickerSheet(
        visible = visible,
        providerAccounts = authState.providerAccounts,
        backdrop = backdrop,
        onSelectProvider = { provider, alreadySignedIn ->
            if (alreadySignedIn) {
                vm.switchActiveProvider(provider)
            } else {
                vm.openLoginSheet(provider)
            }
        },
        onDismiss = onDismiss,
    )
}

@Composable
internal fun FollowedArtistsHost(
    vm: SonataViewModel,
    hasBlockingOverlay: Boolean,
    onBack: () -> Unit,
    onStatusMessage: (String) -> Unit,
) {
    BackHandler(enabled = !hasBlockingOverlay) { onBack() }
    val strings = LocalSonataStrings.current
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    LaunchedEffect(authState.signedIn, authState.activeProvider) {
        if (authState.signedIn) {
            vm.refreshFollowedArtists()
        }
    }
    FollowedArtistsScreen(
        artists = libraryState.followedArtists,
        subscribedArtistIds = libraryState.subscribedArtistIds,
        signedIn = authState.signedIn,
        activeProvider = authState.activeProvider,
        onBack = onBack,
        onRefresh = vm::refreshFollowedArtists,
        onSignIn = { vm.openProviderSignInPicker() },
        onOpenArtist = { artistId, artistName -> vm.openArtist(artistId, artistName) },
        onToggleFollow = { card ->
            val key = dev.sonata.android.viewmodel.canonicalArtistSubscriptionKey(card.id)
            val wasFollowed = key in libraryState.subscribedArtistIds ||
                libraryState.followedArtists.any { it.id == card.id }
            vm.toggleArtistSubscription(
                artistId = card.id,
                channelId = card.id,
                artistName = card.title,
                thumbnailUrl = card.thumbnailUrl,
                subtitle = card.subtitle,
            )
            onStatusMessage(
                if (wasFollowed) strings.unfollowedArtistStatus(card.title) else strings.followedArtistStatus(card.title),
            )
        },
    )
}
