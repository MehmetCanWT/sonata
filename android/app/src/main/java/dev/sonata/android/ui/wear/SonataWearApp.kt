package dev.sonata.android.ui.wear

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.AnimatedPage
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.HorizontalPagerScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.PagerScaffoldDefaults
import androidx.wear.compose.material3.SwipeToDismissBox
import androidx.wear.compose.ui.tooling.preview.WearPreviewDevices
import androidx.wear.compose.ui.tooling.preview.WearPreviewFontScales
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.SonataViewModel
import dev.sonata.android.ui.i18n.LocalWearStrings
import dev.sonata.android.ui.i18n.resolveWearStrings
import dev.sonata.android.viewmodel.PlaybackUiState
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack

private enum class WearCollectionOverlayMode {
    NONE,
    COLLECTION,
    RECENT_PLAYED,
    MOOD,
    PHONE_SYNC,
}

@Composable
internal fun SonataWearApp(vm: SonataViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val playbackState by vm.playbackState.collectAsStateWithLifecycle()
    val libraryState by vm.libraryState.collectAsStateWithLifecycle()
    val collectionDetailState by vm.collectionDetailState.collectAsStateWithLifecycle()
    val homeExploreState by vm.homeExploreState.collectAsStateWithLifecycle()
    val searchState by vm.searchState.collectAsStateWithLifecycle()
    val connectState by vm.connectState.collectAsStateWithLifecycle()
    val authState by vm.authState.collectAsStateWithLifecycle()
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val currentCanvas by vm.currentCanvas.collectAsStateWithLifecycle()

    val wearStrings = remember(settings.appLanguage) { resolveWearStrings(settings.appLanguage) }
    val pagerState = rememberPagerState(pageCount = { 4 })
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var overlayMode by remember { mutableStateOf(WearCollectionOverlayMode.NONE) }
    var overlayFallbackTitle by remember { mutableStateOf("") }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshWearCachesIfStale()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(connectState.activePeer?.deviceId) {
        if (connectState.activePeer != null) {
            vm.refreshWearCachesIfStale()
        }
    }

    fun openNowPlayingPage() {
        overlayMode = WearCollectionOverlayMode.NONE
        vm.closeCollection()
        scope.launch { pagerState.animateScrollToPage(0) }
    }

    SonataWearTheme {
        CompositionLocalProvider(LocalWearStrings provides wearStrings) {
            AppScaffold {
                val closeOverlay: () -> Unit = {
                    overlayMode = WearCollectionOverlayMode.NONE
                    vm.closeCollection()
                    vm.closeMoodCategory()
                }

                fun handleOpenCard(card: AndroidHomeCard, shelfTracks: List<AndroidTrack>) {
                    when (card.kind) {
                        AndroidHomeCardKind.SONG, AndroidHomeCardKind.VIDEO -> {
                            val track = card.track
                            if (track != null) {
                                vm.playTrack(track, shelfTracks.ifEmpty { listOf(track) })
                                openNowPlayingPage()
                            } else {
                                overlayFallbackTitle = card.title
                                overlayMode = WearCollectionOverlayMode.COLLECTION
                                vm.openCard(card, shelfTracks)
                            }
                        }
                        AndroidHomeCardKind.MOOD -> {
                            overlayFallbackTitle = card.title
                            overlayMode = WearCollectionOverlayMode.MOOD
                            vm.openCard(card, shelfTracks)
                        }
                        else -> {
                            overlayFallbackTitle = card.title
                            overlayMode = WearCollectionOverlayMode.COLLECTION
                            vm.openCard(card, shelfTracks)
                        }
                    }
                }

                BackHandler(enabled = overlayMode != WearCollectionOverlayMode.NONE) {
                    closeOverlay()
                }

                val pagerContent: @Composable () -> Unit = {
                    HorizontalPagerScaffold(pagerState = pagerState) {
                        HorizontalPager(
                            state = pagerState,
                            flingBehavior = androidx.wear.compose.foundation.pager.PagerDefaults.snapFlingBehavior(
                                state = pagerState,
                                maxFlingPages = 1,
                                snapPositionalThreshold = PagerScaffoldDefaults.HighSnapPositionalThreshold,
                                snapAnimationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                            ),
                            rotaryScrollableBehavior = null,
                        ) { page ->
                            AnimatedPage(pageIndex = page, pagerState = pagerState) {
                                when (page) {
                                    0 -> {
                                        val activeTrackId = playbackState.activeTrack?.id
                                        val isLiked = activeTrackId != null && activeTrackId in libraryState.likedTrackIds
                                        WearNowPlayingScreen(
                                            playbackState = playbackState,
                                            clock = vm.playbackClock,
                                            currentCanvas = currentCanvas,
                                            animatedArtworkEnabled = settings.animatedArtwork,
                                            isPageVisible = overlayMode == WearCollectionOverlayMode.NONE && pagerState.currentPage == 0,
                                            activeConnectDeviceName = connectState.activePeer?.deviceName,
                                            isLiked = isLiked,
                                            onTogglePlayPause = { vm.togglePlayPause() },
                                            onNext = { vm.nextTrack() },
                                            onPrevious = { vm.prevTrack() },
                                            onSeekTo = { positionMs -> vm.seekTo(positionMs) },
                                            onToggleLike = { trackId -> vm.toggleStarTrack(trackId) },
                                            onToggleShuffle = { vm.toggleShuffle() },
                                            onOpenPlaylists = { scope.launch { pagerState.animateScrollToPage(1) } },
                                            onOpenSearch = { scope.launch { pagerState.animateScrollToPage(2) } },
                                            onOpenQueue = { scope.launch { pagerState.animateScrollToPage(3) } },
                                        )
                                    }

                                    1 -> WearPlaylistsScreen(
                                        libraryState = libraryState,
                                        homeExploreState = homeExploreState,
                                        downloadsCount = downloads.size,
                                        onOpenDownloads = {
                                            overlayFallbackTitle = wearStrings.downloadsTitle
                                            overlayMode = WearCollectionOverlayMode.COLLECTION
                                            vm.openDownloadsPlaylist()
                                        },
                                        onOpenRecentPlayed = {
                                            overlayFallbackTitle = wearStrings.recentPlayedTitle
                                            overlayMode = WearCollectionOverlayMode.RECENT_PLAYED
                                        },
                                        onOpenPlaylist = { playlist ->
                                            overlayFallbackTitle = playlist.name
                                            overlayMode = WearCollectionOverlayMode.COLLECTION
                                            vm.openPlaylist(playlist)
                                        },
                                        onOpenPinnedCollection = { entry ->
                                            overlayFallbackTitle = entry.title
                                            overlayMode = WearCollectionOverlayMode.COLLECTION
                                            vm.openPinnedCollection(entry)
                                        },
                                        onOpenCard = { card, shelfTracks -> handleOpenCard(card, shelfTracks) },
                                        onPlayTrack = { track, queue ->
                                            vm.playTrack(track, queue)
                                            openNowPlayingPage()
                                        },
                                        onRefreshLibrary = { vm.loadHome(forceRefresh = true) },
                                        onOpenSearch = { scope.launch { pagerState.animateScrollToPage(2) } },
                                    )

                                    2 -> WearSearchScreen(
                                        searchState = searchState,
                                        activeTrackId = playbackState.activeTrack?.id,
                                        onQueryChange = { q -> vm.onQueryChange(q) },
                                        onSearch = { q -> vm.search(q) },
                                        onPlayTrack = { track, queue ->
                                            vm.playTrack(track, queue)
                                            openNowPlayingPage()
                                        },
                                    )

                                    else -> WearQueueAndConnectScreen(
                                        playbackState = playbackState,
                                        connectState = connectState,
                                        authState = authState,
                                        onJumpToQueueIndex = { index ->
                                            vm.jumpToQueueIndex(index)
                                            openNowPlayingPage()
                                        },
                                        onRefreshConnect = {
                                            if (!settings.connectEnabled) {
                                                vm.setConnectEnabled(true)
                                            }
                                            vm.refreshConnectDiscovery()
                                        },
                                        onConnectOrPair = { peer, isPaired ->
                                            if (isPaired) {
                                                vm.connectPairedDevice(peer)
                                            } else {
                                                vm.requestPairConnectDevice(peer)
                                            }
                                        },
                                        onDisconnectConnect = { vm.disconnectConnectDevice() },
                                        onTransferQueue = { vm.transferQueueToConnectDevice() },
                                        onAdjustRemoteVolume = { volume -> vm.setConnectRemoteVolume(volume) },
                                        onRefreshLibrary = { vm.loadHome(forceRefresh = true) },
                                        onOpenPhoneSync = { overlayMode = WearCollectionOverlayMode.PHONE_SYNC },
                                    )
                                }
                            }
                        }
                    }
                }

                if (overlayMode == WearCollectionOverlayMode.NONE) {
                    pagerContent()
                } else {
                    SwipeToDismissBox(onDismissed = closeOverlay) { isBackground ->
                        if (isBackground) {
                            Box(modifier = Modifier.fillMaxSize())
                        } else if (overlayMode == WearCollectionOverlayMode.PHONE_SYNC) {
                            WearSessionSyncScreen(
                                localDeviceId = vm.getLocalConnectDeviceId(),
                                localDeviceName = settings.connectDeviceName,
                                onSessionClaimed = { claimResult ->
                                    vm.completeLogin(claimResult.cookieHeader)
                                    val secret = claimResult.connectSecret
                                    val peerId = claimResult.peerDeviceId
                                    if (!secret.isNullOrBlank() && !peerId.isNullOrBlank()) {
                                        vm.registerCompanionPeer(
                                            peerDeviceId = peerId,
                                            peerDeviceName = claimResult.peerDeviceName.orEmpty(),
                                            sharedSecret = secret,
                                            peerHostAddress = claimResult.peerHostAddress,
                                            peerConnectPort = claimResult.peerConnectPort,
                                            autoConnectNow = true,
                                        )
                                    }
                                    vm.refreshAllCachesAfterSync(force = true)
                                },
                                onClose = closeOverlay,
                            )
                        } else if (overlayMode == WearCollectionOverlayMode.MOOD) {
                            WearMoodCategoryScreen(
                                title = homeExploreState.moodCategoryTitle ?: overlayFallbackTitle,
                                shelves = homeExploreState.moodCategoryShelves,
                                isLoading = homeExploreState.moodCategoryLoading,
                                activeTrackId = playbackState.activeTrack?.id,
                                onOpenCard = { card, shelfTracks -> handleOpenCard(card, shelfTracks) },
                                onPlayTrack = { track, queue ->
                                    vm.playTrack(track, queue)
                                    openNowPlayingPage()
                                },
                            )
                        } else {
                            val tracks = if (overlayMode == WearCollectionOverlayMode.RECENT_PLAYED) {
                                libraryState.lastPlayedTracks
                            } else {
                                collectionDetailState.collectionTracks
                            }
                            val browseId = if (overlayMode == WearCollectionOverlayMode.RECENT_PLAYED) {
                                null
                            } else {
                                collectionDetailState.collectionBrowseId
                            }
                            val isLoading = overlayMode == WearCollectionOverlayMode.COLLECTION &&
                                collectionDetailState.loading
                            WearCollectionDetailScreen(
                                title = overlayFallbackTitle,
                                tracks = tracks,
                                isLoading = isLoading,
                                activeTrackId = playbackState.activeTrack?.id,
                                detailState = if (overlayMode == WearCollectionOverlayMode.COLLECTION) {
                                    collectionDetailState
                                } else {
                                    null
                                },
                                onPlayAll = {
                                    if (tracks.isNotEmpty()) {
                                        if (browseId != null) {
                                            vm.playCollectionAll(tracks, browseId)
                                        } else {
                                            vm.playTrack(tracks.first(), tracks)
                                        }
                                        openNowPlayingPage()
                                    }
                                },
                                onShufflePlay = {
                                    if (tracks.isNotEmpty()) {
                                        vm.toggleShuffleAndPlay(tracks)
                                        openNowPlayingPage()
                                    }
                                },
                                onPlayTrack = { track ->
                                    if (browseId != null) {
                                        vm.playCollectionTrack(track, tracks, browseId)
                                    } else {
                                        vm.playTrack(track, tracks)
                                    }
                                    openNowPlayingPage()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@WearPreviewDevices
@WearPreviewFontScales
@Composable
private fun WearNowPlayingPreview() {
    val sampleTrack = AndroidTrack(
        id = "test-track-1",
        title = "Test Track",
        artist = "Test Artist",
        album = "Test Album",
        durationSecs = 214u,
        thumbnailUrl = null,
        liked = true,
        albumId = null,
        isExplicit = false,
    )
    SonataWearTheme {
        AppScaffold {
            WearNowPlayingScreen(
                playbackState = PlaybackUiState(
                    queue = listOf(sampleTrack),
                    queueIndex = 0,
                    activeTrack = sampleTrack,
                    isPlaying = true,
                    streamBadge = "Opus",
                ),
                clock = PlaybackClockState().apply {
                    sync(positionMs = 64_000L, durationMs = 214_000L)
                },
                currentCanvas = null,
                animatedArtworkEnabled = true,
                isPageVisible = true,
                activeConnectDeviceName = null,
                isLiked = true,
                onTogglePlayPause = {},
                onNext = {},
                onPrevious = {},
                onSeekTo = {},
                onToggleLike = {},
                onToggleShuffle = {},
                onOpenPlaylists = {},
                onOpenSearch = {},
                onOpenQueue = {},
            )
        }
    }
}
