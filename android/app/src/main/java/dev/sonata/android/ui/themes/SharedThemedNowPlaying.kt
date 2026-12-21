/*
 * Shared Now Playing layout, state, backdrop, stage, and overlay shell used by
 * themed player variants (Crimson Reliquary and Material 3 Expressive).
 *
 * Each theme supplies only its visual tokens and control slots (header action buttons,
 * progress slider, and transport row) while sharing 100% of playback lifecycle,
 * lyric/queue/video stage routing, gestures, and overlays.
 */
package dev.sonata.android.ui.themes

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalGlassDarkSurface
import dev.sonata.android.LocalNowPlayingExtras
import dev.sonata.android.MixingStatusPill
import dev.sonata.android.MixingVisualState
import dev.sonata.android.NowPlayingBottomScrim
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.PlaybackService
import dev.sonata.android.Shape8
import dev.sonata.android.SonataViewModel
import dev.sonata.android.SonataSessionOwner
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.rememberResolvedLyricFont
import dev.sonata.android.formatDurationMs
import dev.sonata.android.playback.mapMusicToVideoMs
import dev.sonata.android.playback.mapVideoToMusicMs
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.FullArtworkBlurBackdrop
import dev.sonata.android.ui.HERO_FADE_FRACTION
import dev.sonata.android.ui.HERO_FADE_STOPS
import dev.sonata.android.ui.MarqueeText
import dev.sonata.android.ui.MeshGradientBackground
import dev.sonata.android.ui.PLAYER_ART_PX
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.artworkMemoryCacheKey
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.effectiveArtworkUrl
import dev.sonata.android.ui.lyrics.EnhancedLyricsPanel
import dev.sonata.android.ui.lyrics.LyricShareLineItem
import dev.sonata.android.ui.lyrics.LyricShareSelectionOverlay
import dev.sonata.android.ui.lyrics.LyricShareSheet
import dev.sonata.android.ui.lyrics.LyricsProviderHeaderButton
import dev.sonata.android.ui.lyrics.LyricsProviderPickerSheet
import dev.sonata.android.ui.lyrics.buildLyricShareLines
import dev.sonata.android.ui.player.BakedArtworkMeshBackdrop
import dev.sonata.android.ui.player.CanvasVideoSurface
import dev.sonata.android.ui.player.CurrentLyricStrip
import dev.sonata.android.ui.player.InlineMusicVideoStage
import dev.sonata.android.ui.player.NowPlayingCleanBottomBar
import dev.sonata.android.ui.player.NowPlayingOverlays
import dev.sonata.android.ui.player.NowPlayingQueuePanel
import dev.sonata.android.ui.player.NowPlayingTopHandleAndModeBar
import dev.sonata.android.ui.rememberArtworkPalette
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.rememberSmoothLyricClock
import dev.sonata.android.ui.smoothScrimBrush
import dev.sonata.android.ui.toMeshPalette
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.VideoModeUiState
import uniffi.sonata_android.AndroidTrack
import kotlin.math.roundToInt

internal data class ThemedNowPlayingStyle(
    val animationTag: String,
    val coverScaleDurationMs: Int,
    val accentColor: Color,
    val titleFontFamily: FontFamily?,
    val landscapeTitleStyle: TextStyle,
    val landscapeArtistColor: Color,
    val timeLabelColor: Color,
    val stageArtWidthFraction: Float,
    val heroShape: Shape,
    val artPlaceholderBackground: Color,
    val artBorderColor: Color?,
)

@Composable
internal fun SharedThemedNowPlayingScreen(
    style: ThemedNowPlayingStyle,
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    videoState: VideoModeUiState,
    isLiked: Boolean,
    settings: SonataSettingsState,
    currentCanvas: CanvasMedia?,
    audioPipelineSummary: String?,
    isTrackDownloaded: Boolean,
    activeTrackDownload: ActiveDownload?,
    sleepTimerRemaining: Int?,
    trackLyricOffsetMs: Long,
    clock: PlaybackClockState,
    mixingState: MixingVisualState,
    connectDeviceName: String?,
    onOpenConnectDevices: () -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleStar: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onJumpToQueueIndex: (Int) -> Unit,
    onDownloadTrack: () -> Unit,
    onRemoveDownload: () -> Unit,
    onOpenAudioControls: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onToggleLyricsTranslation: () -> Unit,
    onToggleLyricsRomanization: () -> Unit,
    onStepLyricOffsetMs: (Long) -> Unit,
    onResetLyricOffsetMs: () -> Unit,
    onShareInApp: () -> Unit,
    onStartRadio: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenArtist: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onEnableVideoMode: () -> Unit,
    onDisableVideoMode: () -> Unit,
    onSelectVideoQuality: (VideoQualityPreference, Int?) -> Unit,
    onSetVideoFullscreen: (Boolean) -> Unit,
    onSuppressVideoWarning: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSelectLyricFont: ((String) -> Unit)? = null,
    onStatusMessage: ((String) -> Unit)? = null,
    headerActionButtons: @Composable RowScope.(
        isShareMode: Boolean,
        isSelectingLyricsToShare: Boolean,
        isLiked: Boolean,
        onToggleShare: () -> Unit,
        onToggleStar: () -> Unit,
        onOpenOptions: () -> Unit,
    ) -> Unit,
    progressSlider: @Composable (
        value: Float,
        isPlaying: Boolean,
        isBuffering: Boolean,
        onValueChange: (Float) -> Unit,
        onValueChangeFinished: () -> Unit,
    ) -> Unit,
    transportRow: @Composable (
        isPlaying: Boolean,
        shuffleEnabled: Boolean,
        repeatMode: Int,
        onToggleShuffle: () -> Unit,
        onPrevious: () -> Unit,
        onTogglePlayPause: () -> Unit,
        onNext: () -> Unit,
        onToggleRepeat: () -> Unit,
    ) -> Unit,
) {
    val extras = LocalNowPlayingExtras.current
    val context = LocalContext.current
    val viewModelStoreOwner = LocalViewModelStoreOwner.current
    val sharedVm: SonataViewModel? = viewModelStoreOwner?.let { viewModel<SonataSessionOwner>(viewModelStoreOwner = it).model }
    val resolvedOnSelectLyricFont: (String) -> Unit = onSelectLyricFont ?: { fontId ->
        sharedVm?.updateSettings { it.copy(lyricFontId = fontId) }
    }
    val resolvedOnStatusMessage: (String) -> Unit = onStatusMessage ?: { msg ->
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }
    val resolvedOnSelectLyricsProvider: (String) -> Unit = { providerId ->
        if (sharedVm != null) {
            sharedVm.selectLyricsProvider(providerId)
        } else {
            extras.onSelectLyricsProvider(providerId)
        }
    }

    var showQueue by remember { mutableStateOf(false) }
    var showPlayerOptions by remember { mutableStateOf(false) }
    var showLyricFontPicker by remember { mutableStateOf(false) }
    var showLyricsProviderPicker by remember { mutableStateOf(false) }
    var isSelectingLyricsToShare by remember(track.id, lyricsState.showLyrics) { mutableStateOf(false) }
    var lyricShareInitialIndex by remember(track.id, lyricsState.showLyrics) { mutableStateOf<Int?>(null) }
    var selectedShareLines by remember { mutableStateOf<List<LyricShareLineItem>>(emptyList()) }
    var showVideoWarningDialog by remember { mutableStateOf(false) }
    var showVideoQualityDialog by remember { mutableStateOf(false) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var scrubbing by remember { mutableStateOf(false) }
    var lyricsControlsVisible by remember(lyricsState.showLyrics) { mutableStateOf(true) }

    LaunchedEffect(isSelectingLyricsToShare, scrubbing) {
        if (isSelectingLyricsToShare || scrubbing) {
            lyricsControlsVisible = true
        }
    }

    val (lyricFontFamily, lyricTypeface) = rememberResolvedLyricFont(settings.lyricFontId)
    val lyricPreviewLines = remember(lyricsState.lyrics) {
        lyricsState.lyrics.take(3).map { it.text.trim() }.filter { it.isNotEmpty() }
    }

    if (showLyricsProviderPicker) BackHandler { showLyricsProviderPicker = false }
    if (showLyricFontPicker) BackHandler { showLyricFontPicker = false }
    if (selectedShareLines.isNotEmpty()) BackHandler { selectedShareLines = emptyList() }
    if (isSelectingLyricsToShare) BackHandler { isSelectingLyricsToShare = false }
    if (showQueue && !showPlayerOptions) BackHandler { showQueue = false }
    if (lyricsState.showLyrics && !showQueue && !isSelectingLyricsToShare && selectedShareLines.isEmpty() && !showLyricFontPicker && !showLyricsProviderPicker && !showPlayerOptions) {
        BackHandler { onToggleLyrics() }
    }
    if (showPlayerOptions) BackHandler { showPlayerOptions = false }

    val panelOpen = lyricsState.showLyrics || showQueue
    val effectiveArtwork = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkUrl() }
    val palette = rememberArtworkPalette(artworkUrl = effectiveArtwork, dark = true, artPx = CARD_ART_PX)
    val smoothClockMs = rememberSmoothLyricClock(
        clock = clock,
        isPlaying = playbackState.isPlaying,
        isBuffering = playbackState.isBuffering,
        fpsLimit = settings.fpsLimit,
        trackKey = track.id,
        playbackSpeed = settings.playbackSpeed,
    )
    val effectiveLyricClockMs = remember(smoothClockMs, videoState.videoModeEnabled, videoState.musicVideoCandidate) {
        derivedStateOf {
            if (videoState.videoModeEnabled) {
                mapVideoToMusicMs(smoothClockMs.value, videoState.musicVideoCandidate?.syncSegments.orEmpty())
            } else {
                smoothClockMs.value
            }
        }
    }
    val lyricSeekTo: (Long) -> Unit = { musicPosMs ->
        val mapped = if (videoState.videoModeEnabled) {
            mapMusicToVideoMs(musicPosMs, videoState.musicVideoCandidate?.syncSegments.orEmpty())
        } else {
            musicPosMs
        }
        onSeekTo(mapped)
    }

    val playerView = LocalView.current
    val keepScreenOn = videoState.videoModeEnabled || lyricsState.showLyrics
    DisposableEffect(settings.hideStatusBarInPlayer, keepScreenOn, playerView) {
        val window = (playerView.context as? android.app.Activity)?.window
        val insets = window?.let { WindowCompat.getInsetsController(it, playerView) }
        if (settings.hideStatusBarInPlayer) {
            insets?.hide(WindowInsetsCompat.Type.statusBars())
        }
        if (keepScreenOn) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (settings.hideStatusBarInPlayer) {
                insets?.show(WindowInsetsCompat.Type.statusBars())
            }
            if (keepScreenOn) {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val heroUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(PLAYER_ART_PX) }
    val heroPlaceholderKey = remember(track.id, track.thumbnailUrl) {
        artworkMemoryCacheKey(track.effectiveArtworkAt(CARD_ART_PX), 360, 360)
    }
    val heroRequest = rememberArtworkRequest(heroUrl, 1024, 1024, placeholderKey = heroPlaceholderKey)
    val coverScale by animateFloatAsState(
        targetValue = when {
            scrubbing -> 0.94f
            playbackState.isPlaying -> 1.0f
            else -> 0.92f
        },
        animationSpec = tween(style.coverScaleDurationMs),
        label = "${style.animationTag}CoverScale",
    )
    val density = LocalDensity.current
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val playerGutter = 30.dp
    val playerMaxWidth = 560.dp
    val headerHeight = 60.dp
    val artTitleGap = 20.dp
    val controlGapSpreadMax = 24.dp
    val topHandleStripHeight = 24.dp
    val isLandscape = screenWidth > screenHeight && screenWidth >= 560.dp
    val playerFillsWindow = !isLandscape && settings.fullScreenCoverArt && !videoState.videoModeEnabled
    val showPortraitHero = playerFillsWindow && !panelOpen
    val statusBarTop = rememberSafeTopInset()
    val nowPlayingBackdrop = rememberLayerBackdrop()
    val playerSurfaceBackdrop = rememberLayerBackdrop()

    var portraitColumnWidthPx by remember { mutableIntStateOf(0) }
    var portraitColumnHeightPx by remember { mutableIntStateOf(0) }
    var portraitSlotHeightPx by remember { mutableIntStateOf(0) }
    val portraitColWidthDp = if (portraitColumnWidthPx > 0) {
        with(density) { portraitColumnWidthPx.toDp() }
    } else {
        (screenWidth - playerGutter * 2).coerceAtMost(playerMaxWidth)
    }
    val portraitColHeightDp = if (portraitColumnHeightPx > 0) {
        with(density) { portraitColumnHeightPx.toDp() }
    } else {
        (screenHeight - statusBarTop - 24.dp).coerceAtLeast(480.dp)
    }
    val portraitRoomy = (portraitColHeightDp - 309.dp).coerceAtLeast(240.dp)
    val portraitWantArt = minOf(
        portraitColWidthDp,
        (portraitRoomy - headerHeight - artTitleGap).coerceAtLeast(180.dp),
    )
    val portraitSlack = (portraitRoomy - portraitWantArt - headerHeight - artTitleGap).coerceAtLeast(0.dp)
    val controlSpread = if (!panelOpen && !isLandscape) {
        portraitSlack.coerceAtMost(controlGapSpreadMax * 2)
    } else {
        0.dp
    }
    val portraitTopGap = 12.dp + controlSpread / 2
    val portraitBottomGap = 16.dp + controlSpread / 2
    val portraitSlotHeightDp = if (portraitSlotHeightPx > 0) {
        with(density) { portraitSlotHeightPx.toDp() }
    } else {
        (portraitRoomy - controlSpread).coerceAtLeast(240.dp)
    }
    val heroHeight = (statusBarTop + topHandleStripHeight + 8.dp + portraitSlotHeightDp - headerHeight + 16.dp)
        .coerceIn(260.dp, screenHeight * 0.74f)

    val toggleLyricShareSelection = {
        if (isSelectingLyricsToShare) {
            isSelectingLyricsToShare = false
        } else {
            lyricShareInitialIndex = null
            isSelectingLyricsToShare = true
        }
    }
    val handleToggleLyrics = {
        if (showQueue) showQueue = false
        onToggleLyrics()
    }
    val handleToggleQueue = {
        val open = !showQueue
        showQueue = open
        if (open && lyricsState.showLyrics) onToggleLyrics()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { IntOffset(0, dragOffsetY.roundToInt().coerceAtLeast(0)) }
            .pointerInput(onDismiss, videoState.videoFullscreen, panelOpen) {
                if (videoState.videoFullscreen || panelOpen) return@pointerInput
                detectVerticalDragGestures(
                    onVerticalDrag = { change, amount ->
                        change.consume()
                        dragOffsetY = (dragOffsetY + amount).coerceAtLeast(0f)
                    },
                    onDragEnd = {
                        if (dragOffsetY > 220f) onDismiss()
                        dragOffsetY = 0f
                    },
                    onDragCancel = { dragOffsetY = 0f },
                )
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(nowPlayingBackdrop)
                .background(palette.background),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(playerSurfaceBackdrop),
            ) {
            Crossfade(
                targetState = panelOpen to settings.playerBackdropMode,
                animationSpec = tween(320, easing = FastOutSlowInEasing),
                label = "${style.animationTag}NpBg",
            ) { (blurred, mode) ->
                if (blurred || mode == PlayerBackdropMode.BLURRED_COVER) {
                    Box(Modifier.fillMaxSize()) {
                        FullArtworkBlurBackdrop(
                            artworkUrl = track.effectiveArtworkAt(CARD_ART_PX),
                            modifier = Modifier.fillMaxSize(),
                        )
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = if (blurred) 0.28f else 0.18f)),
                        )
                    }
                } else if (mode == PlayerBackdropMode.ARTWORK_MESH) {
                    BakedArtworkMeshBackdrop(
                        artworkUrl = track.effectiveArtworkAt(CARD_ART_PX),
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    MeshGradientBackground(
                        palette = palette.toMeshPalette(),
                        paused = !playbackState.isPlaying || !settings.animatedArtwork || settings.reduceAnimation,
                        trackKey = track.id,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Box(Modifier.fillMaxSize().background(NowPlayingBottomScrim))

            AnimatedVisibility(
                visible = showPortraitHero,
                enter = fadeIn(tween(260)),
                exit = fadeOut(tween(220)),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(heroHeight)
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                        .drawWithCache {
                            val fadeBrush = Brush.verticalGradient(
                                colorStops = HERO_FADE_STOPS,
                                startY = size.height * (1f - HERO_FADE_FRACTION),
                                endY = size.height,
                            )
                            onDrawWithContent {
                                drawContent()
                                drawRect(brush = fadeBrush, blendMode = BlendMode.DstIn)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (heroRequest != null) {
                        AsyncImage(
                            model = heroRequest,
                            contentDescription = track.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(palette.wash),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = SonataIcons.MusicNote,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.45f),
                                modifier = Modifier.size(84.dp),
                            )
                        }
                    }
                    if (settings.animatedArtwork &&
                        currentCanvas != null &&
                        !videoState.videoModeEnabled &&
                        !videoState.videoLoading
                    ) {
                        CanvasVideoSurface(
                            media = currentCanvas,
                            isVisible = showPortraitHero && playbackState.isPlaying,
                            preferPortrait = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(statusBarTop + 36.dp)
                            .background(
                                smoothScrimBrush(
                                    from = Color.Black.copy(alpha = 0.42f),
                                    to = Color.Black.copy(alpha = 0f),
                                ),
                            ),
                    )
                }
            }
            }

            CompositionLocalProvider(
                LocalAppBackdrop provides playerSurfaceBackdrop,
                LocalGlassDarkSurface provides true,
            ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (isLandscape) {
                            Modifier
                                .windowInsetsPadding(WindowInsets.safeDrawing)
                                .padding(horizontal = 24.dp, vertical = 10.dp)
                        } else {
                            Modifier
                                .padding(top = statusBarTop)
                                .navigationBarsPadding()
                                .padding(horizontal = playerGutter)
                                .onSizeChanged {
                                    portraitColumnWidthPx = it.width
                                    portraitColumnHeightPx = it.height
                                }
                        },
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                NowPlayingTopHandleAndModeBar(
                    topHandleStripHeight = topHandleStripHeight,
                    showModePill = videoState.musicVideoCandidate != null || videoState.videoModeEnabled,
                    videoModeEnabled = videoState.videoModeEnabled,
                    videoLoading = videoState.videoLoading,
                    connectDeviceName = connectDeviceName,
                    onOpenConnectDevices = onOpenConnectDevices,
                    onDismiss = onDismiss,
                    onSelectMusic = onDisableVideoMode,
                    onSelectVideo = {
                        if (settings.suppressVideoAudioQualityWarning) onEnableVideoMode()
                        else showVideoWarningDialog = true
                    },
                )

                AnimatedVisibility(
                    visible = mixingState.active,
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(180)),
                ) {
                    MixingStatusPill(
                        mixingState = mixingState,
                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                    )
                }

                if (isLandscape) {
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            contentAlignment = Alignment.Center,
                        ) {
                            ThemedNowPlayingStage(
                                style = style,
                                track = track,
                                playbackState = playbackState,
                                lyricsState = lyricsState,
                                videoState = videoState,
                                showQueue = showQueue,
                                showPortraitHero = false,
                                currentCanvas = currentCanvas,
                                heroRequest = heroRequest,
                                coverScale = coverScale,
                                settings = settings,
                                effectiveLyricClockMs = effectiveLyricClockMs,
                                clock = clock,
                                lyricFontFamily = lyricFontFamily,
                                isSelectingLyricsToShare = isSelectingLyricsToShare,
                                lyricShareInitialIndex = lyricShareInitialIndex,
                                lyricsControlsVisible = lyricsControlsVisible,
                                onLyricsControlsVisibilityChange = { visible ->
                                    if (!isSelectingLyricsToShare && !scrubbing) {
                                        lyricsControlsVisible = visible
                                    }
                                },
                                onToggleShuffle = onToggleShuffle,
                                onToggleRepeat = onToggleRepeat,
                                onToggleAutoplay = extras.onToggleAutoplay,
                                onJumpToQueueIndex = onJumpToQueueIndex,
                                onLyricSeekTo = lyricSeekTo,
                                onOpenSourceInfo = { showLyricsProviderPicker = true },
                                onEnterLyricShareSelection = { idx ->
                                    lyricShareInitialIndex = idx
                                    isSelectingLyricsToShare = true
                                },
                                onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                                onConfirmLyricShareSelection = { chosen ->
                                    isSelectingLyricsToShare = false
                                    selectedShareLines = chosen
                                },
                                onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                                onEnterFullscreen = extras.onEnterVideoFullscreen,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            verticalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            ThemedNowPlayingControls(
                                style = style,
                                onOpenArtist = onOpenArtist,
                                track = track,
                                playbackState = playbackState,
                                lyricsState = lyricsState,
                                showQueue = showQueue,
                                isLiked = isLiked,
                                isSelectingLyricsToShare = isSelectingLyricsToShare,
                                isLandscape = true,
                                lyricsControlsVisible = lyricsControlsVisible,
                                connectDeviceName = connectDeviceName,
                                clock = clock,
                                onScrubbingChanged = { scrubbing = it },
                                onSeekFraction = onSeekFraction,
                                onToggleStar = onToggleStar,
                                onToggleLyricShareSelection = toggleLyricShareSelection,
                                onOpenOptions = { showPlayerOptions = true },
                                onTogglePlayPause = onTogglePlayPause,
                                onPrevious = onPrevious,
                                onNext = onNext,
                                onToggleShuffle = onToggleShuffle,
                                onToggleRepeat = onToggleRepeat,
                                onToggleLyrics = handleToggleLyrics,
                                onToggleQueue = handleToggleQueue,
                                onOpenConnectDevices = onOpenConnectDevices,
                                onOpenLyricsProviderPicker = { showLyricsProviderPicker = true },
                                headerActionButtons = headerActionButtons,
                                progressSlider = progressSlider,
                                transportRow = transportRow,
                            )
                        }
                    }
                } else {
                    val closePanels = {
                        isSelectingLyricsToShare = false
                        if (showQueue) showQueue = false
                        if (lyricsState.showLyrics) onToggleLyrics()
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .widthIn(max = playerMaxWidth)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(top = 8.dp, bottom = 14.dp)
                                .onSizeChanged { portraitSlotHeightPx = it.height },
                        ) {
                            AnimatedContent(
                                targetState = panelOpen,
                                transitionSpec = {
                                    fadeIn(tween(240, easing = FastOutSlowInEasing)) togetherWith
                                        fadeOut(tween(180, easing = FastOutSlowInEasing))
                                },
                                label = "${style.animationTag}HeroToPanel",
                                modifier = Modifier.fillMaxSize(),
                            ) { isPanelMode ->
                                if (isPanelMode) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(top = 6.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(headerHeight),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            val thumbUrl = remember(track.id, track.thumbnailUrl) {
                                                track.effectiveArtworkAt(ROW_ART_PX)
                                            }
                                            val thumbRequest = rememberArtworkRequest(thumbUrl, ROW_ART_PX, ROW_ART_PX)
                                            Box(
                                                modifier = Modifier
                                                    .size(54.dp)
                                                    .clip(Shape8)
                                                    .background(Color.White.copy(alpha = 0.1f))
                                                    .border(0.5.dp, Color.White.copy(alpha = 0.18f), Shape8)
                                                    .clickable(onClick = closePanels),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                if (thumbRequest != null) {
                                                    AsyncImage(
                                                        model = thumbRequest,
                                                        contentDescription = null,
                                                        contentScale = ContentScale.Crop,
                                                        modifier = Modifier.fillMaxSize(),
                                                    )
                                                } else {
                                                    Icon(
                                                        imageVector = SonataIcons.MusicNote,
                                                        contentDescription = null,
                                                        tint = Color.White.copy(alpha = 0.65f),
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.width(12.dp))
                                            Column(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .clickable(onClick = closePanels),
                                            ) {
                                                val panelTitleStyle = MaterialTheme.typography.titleMedium.copy(
                                                    fontSize = 18.sp,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                                MarqueeText(
                                                    text = track.title,
                                                    style = if (style.titleFontFamily != null) {
                                                        panelTitleStyle.copy(fontFamily = style.titleFontFamily)
                                                    } else {
                                                        panelTitleStyle
                                                    },
                                                    color = Color.White,
                                                    enabled = playbackState.isPlaying,
                                                )
                                                Text(
                                                    text = track.artist,
                                                    modifier = Modifier.clickable(enabled = track.artist.isNotBlank(), onClick = onOpenArtist),
                                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                                                    color = Color.White.copy(alpha = 0.72f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Spacer(Modifier.width(10.dp))
                                            headerActionButtons(
                                                lyricsState.showLyrics && !showQueue && lyricsState.lyrics.isNotEmpty(),
                                                isSelectingLyricsToShare,
                                                isLiked,
                                                toggleLyricShareSelection,
                                                onToggleStar,
                                                { showPlayerOptions = true },
                                            )
                                            if (lyricsState.showLyrics && !showQueue) {
                                                Spacer(Modifier.width(6.dp))
                                                LyricsProviderHeaderButton(
                                                    lyricsState = lyricsState,
                                                    onClick = { showLyricsProviderPicker = true },
                                                    compact = true,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(10.dp))
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                        ) {
                                            ThemedNowPlayingStage(
                                                style = style,
                                                track = track,
                                                playbackState = playbackState,
                                                lyricsState = lyricsState,
                                                videoState = videoState,
                                                showQueue = showQueue,
                                                showPortraitHero = showPortraitHero,
                                                currentCanvas = currentCanvas,
                                                heroRequest = heroRequest,
                                                coverScale = coverScale,
                                                settings = settings,
                                                effectiveLyricClockMs = effectiveLyricClockMs,
                                                clock = clock,
                                                lyricFontFamily = lyricFontFamily,
                                                isSelectingLyricsToShare = isSelectingLyricsToShare,
                                                lyricShareInitialIndex = lyricShareInitialIndex,
                                                lyricsControlsVisible = lyricsControlsVisible,
                                                onLyricsControlsVisibilityChange = { visible ->
                                                    if (!isSelectingLyricsToShare && !scrubbing) {
                                                        lyricsControlsVisible = visible
                                                    }
                                                },
                                                onToggleShuffle = onToggleShuffle,
                                                onToggleRepeat = onToggleRepeat,
                                                onToggleAutoplay = extras.onToggleAutoplay,
                                                onJumpToQueueIndex = onJumpToQueueIndex,
                                                onLyricSeekTo = lyricSeekTo,
                                                onOpenSourceInfo = { showLyricsProviderPicker = true },
                                                onEnterLyricShareSelection = { idx ->
                                                    lyricShareInitialIndex = idx
                                                    isSelectingLyricsToShare = true
                                                },
                                                onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                                                onConfirmLyricShareSelection = { chosen ->
                                                    isSelectingLyricsToShare = false
                                                    selectedShareLines = chosen
                                                },
                                                onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                                                onEnterFullscreen = extras.onEnterVideoFullscreen,
                                            )
                                        }
                                    }
                                } else {
                                    Column(
                                        modifier = Modifier.fillMaxSize(),
                                        verticalArrangement = Arrangement.Bottom,
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        if (!playerFillsWindow) {
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxWidth(),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                if (videoState.videoModeEnabled && !videoState.videoFullscreen) {
                                                    InlineMusicVideoStage(
                                                        artworkUrl = videoState.musicVideoCandidate?.thumbnailUrl
                                                            ?: track.effectiveArtworkUrl(),
                                                        qualityLabel = videoState.activeVideoQualityLabel,
                                                        isBuffering = playbackState.isBuffering,
                                                        videoLoading = videoState.videoLoading,
                                                        onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                                                        onEnterFullscreen = extras.onEnterVideoFullscreen,
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .aspectRatio(16f / 9f),
                                                    )
                                                } else {
                                                    val portraitArtSize = portraitWantArt.coerceIn(260.dp, 460.dp)
                                                    Box(
                                                        modifier = Modifier
                                                            .size(portraitArtSize)
                                                            .graphicsLayer {
                                                                scaleX = coverScale
                                                                scaleY = coverScale
                                                                shape = style.heroShape
                                                                clip = true
                                                            }
                                                            .background(style.artPlaceholderBackground)
                                                            .then(
                                                                if (style.artBorderColor != null) {
                                                                    Modifier.border(1.dp, style.artBorderColor, style.heroShape)
                                                                } else {
                                                                    Modifier
                                                                },
                                                            ),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        if (heroRequest != null) {
                                                            AsyncImage(
                                                                model = heroRequest,
                                                                contentDescription = track.title,
                                                                contentScale = ContentScale.Crop,
                                                                modifier = Modifier.fillMaxSize(),
                                                            )
                                                        } else {
                                                            Icon(
                                                                imageVector = SonataIcons.MusicNote,
                                                                contentDescription = null,
                                                                tint = Color.White.copy(alpha = 0.45f),
                                                                modifier = Modifier.size(84.dp),
                                                            )
                                                        }
                                                        if (settings.animatedArtwork &&
                                                            currentCanvas != null &&
                                                            !videoState.videoModeEnabled &&
                                                            !videoState.videoLoading
                                                        ) {
                                                            CanvasVideoSurface(
                                                                media = currentCanvas,
                                                                isVisible = playbackState.isPlaying,
                                                                preferPortrait = false,
                                                                modifier = Modifier.fillMaxSize(),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                            Spacer(Modifier.height(artTitleGap))
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(headerHeight),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                val heroTitleStyle = MaterialTheme.typography.headlineSmall.copy(
                                                    fontSize = 21.sp,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                                MarqueeText(
                                                    text = track.title,
                                                    style = if (style.titleFontFamily != null) {
                                                        heroTitleStyle.copy(fontFamily = style.titleFontFamily)
                                                    } else {
                                                        heroTitleStyle
                                                    },
                                                    color = Color.White,
                                                    enabled = playbackState.isPlaying,
                                                )
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    text = track.artist,
                                                    modifier = Modifier.clickable(enabled = track.artist.isNotBlank(), onClick = onOpenArtist),
                                                    style = MaterialTheme.typography.titleMedium.copy(
                                                        fontSize = 16.sp,
                                                        fontWeight = FontWeight.Normal,
                                                    ),
                                                    color = Color.White.copy(alpha = 0.72f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Spacer(Modifier.width(12.dp))
                                            headerActionButtons(
                                                false,
                                                false,
                                                isLiked,
                                                toggleLyricShareSelection,
                                                onToggleStar,
                                                { showPlayerOptions = true },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (!panelOpen) {
                            CurrentLyricStrip(
                                trackId = track.id,
                                lyrics = lyricsState.lyrics,
                                lyricsLoading = lyricsState.lyricsLoading,
                                lyricsUnavailable = lyricsState.lyricsUnavailable,
                                clockMs = effectiveLyricClockMs,
                                clock = clock,
                                onClick = {
                                    showQueue = false
                                    if (!lyricsState.showLyrics) onToggleLyrics()
                                },
                            )
                        } else {
                            Spacer(Modifier.height(8.dp))
                        }

                        AnimatedVisibility(
                            visible = !lyricsState.showLyrics || lyricsControlsVisible || isSelectingLyricsToShare,
                            enter = fadeIn(tween(220)) + expandVertically(tween(240)),
                            exit = fadeOut(tween(240)) + shrinkVertically(tween(260)),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                var sliderScrubbing by remember { mutableStateOf(false) }
                                var scrubFraction by remember { mutableFloatStateOf(0f) }
                                val dur = clock.durationMs
                                val pos = clock.positionMs
                                val frac = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
                                val shownFrac = if (sliderScrubbing) scrubFraction else frac
                                val shownMs = (shownFrac * dur).toLong()

                                progressSlider(
                                    shownFrac,
                                    playbackState.isPlaying,
                                    playbackState.isBuffering,
                                    { f ->
                                        if (!sliderScrubbing) {
                                            sliderScrubbing = true
                                            scrubbing = true
                                            PlaybackService.setScrubbingModeEnabled(true)
                                        }
                                        scrubFraction = f
                                    },
                                    {
                                        onSeekFraction(scrubFraction)
                                        sliderScrubbing = false
                                        scrubbing = false
                                        PlaybackService.setScrubbingModeEnabled(false)
                                    },
                                )
                                DisposableEffect(Unit) {
                                    onDispose {
                                        if (sliderScrubbing) PlaybackService.setScrubbingModeEnabled(false)
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().offset(y = (-6).dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        formatDurationMs(shownMs),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = style.timeLabelColor,
                                    )
                                    Text(
                                        formatDurationMs(dur),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = style.timeLabelColor,
                                    )
                                }

                                Spacer(Modifier.height(if (panelOpen) 12.dp else portraitTopGap))

                                transportRow(
                                    playbackState.isPlaying,
                                    playbackState.shuffleEnabled,
                                    playbackState.repeatMode,
                                    onToggleShuffle,
                                    onPrevious,
                                    onTogglePlayPause,
                                    onNext,
                                    onToggleRepeat,
                                )

                                if (panelOpen) {
                                    Spacer(Modifier.height(10.dp))
                                } else if (portraitBottomGap > 0.dp) {
                                    Spacer(Modifier.height(portraitBottomGap))
                                }

                                if (!lyricsState.showLyrics) {
                                    NowPlayingCleanBottomBar(
                                        showLyrics = lyricsState.showLyrics,
                                        showQueue = showQueue,
                                        connectDeviceName = connectDeviceName,
                                        userDisplayName = settings.userDisplayName,
                                        compact = panelOpen,
                                        activeAccentColor = style.accentColor,
                                        onToggleLyrics = handleToggleLyrics,
                                        onOpenAudioOutput = onOpenConnectDevices,
                                        onToggleQueue = handleToggleQueue,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                } else {
                                    Spacer(Modifier.height(10.dp))
                                }
                            }
                        }
                    }
                }
            }
            }
        }

        NowPlayingOverlays(
            track = track,
            playbackState = playbackState,
            videoState = videoState,
            settings = settings,
            clock = clock,
            isLiked = isLiked,
            isTrackDownloaded = isTrackDownloaded,
            activeTrackDownload = activeTrackDownload,
            sleepTimerRemaining = sleepTimerRemaining,
            trackLyricOffsetMs = trackLyricOffsetMs,
            audioPipelineSummary = audioPipelineSummary,
            connectDeviceName = connectDeviceName,
            nowPlayingBackdrop = nowPlayingBackdrop,
            showPlayerOptions = showPlayerOptions,
            showVideoWarningDialog = showVideoWarningDialog,
            showVideoQualityDialog = showVideoQualityDialog,
            onDismissOptions = { showPlayerOptions = false },
            onOpenConnectDevices = onOpenConnectDevices,
            onToggleStar = onToggleStar,
            onAddToPlaylist = onAddToPlaylist,
            onShareInApp = onShareInApp,
            onOpenAudioControls = onOpenAudioControls,
            onOpenAudioPipeline = onOpenAudioPipeline,
            onDownloadTrack = onDownloadTrack,
            onRemoveDownload = onRemoveDownload,
            onOpenSleepTimer = onOpenSleepTimer,
            onStepLyricOffsetMs = onStepLyricOffsetMs,
            onResetLyricOffsetMs = onResetLyricOffsetMs,
            onToggleLyricsRomanization = onToggleLyricsRomanization,
            onToggleLyricsTranslation = onToggleLyricsTranslation,
            showLyricFontPicker = showLyricFontPicker,
            onOpenLyricsFontPicker = { showLyricFontPicker = true },
            onDismissLyricsFontPicker = { showLyricFontPicker = false },
            onSelectLyricFont = resolvedOnSelectLyricFont,
            lyricPreviewLines = lyricPreviewLines,
            onStartRadio = onStartRadio,
            onPlayNext = onPlayNext,
            onAddToQueue = onAddToQueue,
            onOpenAlbum = onOpenAlbum,
            onOpenArtist = onOpenArtist,
            onTogglePlayPause = onTogglePlayPause,
            onNext = onNext,
            onPrevious = onPrevious,
            onSeekTo = onSeekTo,
            onSeekFraction = onSeekFraction,
            onOpenVideoQualityDialog = { showVideoQualityDialog = true },
            onDismissVideoQualityDialog = { showVideoQualityDialog = false },
            onExitVideoFullscreen = { onSetVideoFullscreen(false) },
            onSuppressVideoWarning = onSuppressVideoWarning,
            onConfirmVideoMode = onEnableVideoMode,
            onDismissVideoWarning = { showVideoWarningDialog = false },
            onSelectVideoQuality = onSelectVideoQuality,
        )

        if (selectedShareLines.isNotEmpty()) {
            LyricShareSheet(
                track = track,
                selectedLines = selectedShareLines,
                fontFamily = lyricFontFamily,
                customTypeface = lyricTypeface,
                onDismiss = { selectedShareLines = emptyList() },
                onStatusMessage = resolvedOnStatusMessage,
            )
        }

        if (showLyricsProviderPicker) {
            LyricsProviderPickerSheet(
                lyricsState = lyricsState,
                onSelectProvider = resolvedOnSelectLyricsProvider,
                onDismiss = { showLyricsProviderPicker = false },
                providerOrder = settings.lyricsProviderOrder,
                onReorderProviders = { nextOrder -> sharedVm?.updateLyricsProviderOrder(nextOrder) },
            )
        }
    }
}

@Composable
private fun ThemedNowPlayingStage(
    style: ThemedNowPlayingStyle,
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    videoState: VideoModeUiState,
    showQueue: Boolean,
    showPortraitHero: Boolean,
    currentCanvas: CanvasMedia?,
    heroRequest: Any?,
    coverScale: Float,
    settings: SonataSettingsState,
    effectiveLyricClockMs: State<Long>,
    clock: PlaybackClockState,
    lyricFontFamily: FontFamily,
    isSelectingLyricsToShare: Boolean,
    lyricShareInitialIndex: Int?,
    lyricsControlsVisible: Boolean,
    onLyricsControlsVisibilityChange: (Boolean) -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onToggleAutoplay: () -> Unit,
    onJumpToQueueIndex: (Int) -> Unit,
    onLyricSeekTo: (Long) -> Unit,
    onOpenSourceInfo: () -> Unit,
    onEnterLyricShareSelection: (Int?) -> Unit,
    onCancelLyricShareSelection: () -> Unit,
    onConfirmLyricShareSelection: (List<LyricShareLineItem>) -> Unit,
    onOpenQualityPicker: () -> Unit,
    onEnterFullscreen: () -> Unit,
) {
    when {
        lyricsState.showLyrics && isSelectingLyricsToShare && lyricsState.lyrics.isNotEmpty() -> {
            val shareLines = remember(lyricsState.lyrics, clock.durationMs) {
                buildLyricShareLines(lyricsState.lyrics, clock.durationMs)
            }
            LyricShareSelectionOverlay(
                lines = shareLines,
                initialSelectedIndex = lyricShareInitialIndex,
                fontFamily = lyricFontFamily,
                onCancel = onCancelLyricShareSelection,
                onShareSelected = onConfirmLyricShareSelection,
                modifier = Modifier.fillMaxSize(),
            )
        }
        lyricsState.showLyrics -> {
            val lyricsExtras = LocalNowPlayingExtras.current
            EnhancedLyricsPanel(
                trackId = lyricsExtras.trackId,
                lyrics = lyricsState.lyrics,
                lyricsLoading = lyricsState.lyricsLoading,
                clockMs = effectiveLyricClockMs,
                clock = clock,
                lyricsBlurEnabled = lyricsExtras.settings.lyricsBlurEnabled,
                translationEnabled = lyricsExtras.settings.lyricsTranslationEnabled,
                translationLang = lyricsExtras.settings.effectiveLyricsTranslationLang(),
                romanizationEnabled = lyricsExtras.settings.lyricsRomanizationEnabled,
                offsetMs = lyricsExtras.settings.lyricsOffsetMs + lyricsExtras.trackLyricOffsetMs,
                sourceLabel = lyricsState.activeProvider?.providerName ?: lyricsExtras.activeLyricsSource,
                activeProviderKey = lyricsState.activeLyricsProviderId.orEmpty(),
                onToggleTranslation = lyricsExtras.onToggleLyricsTranslation,
                onToggleRomanization = lyricsExtras.onToggleLyricsRomanization,
                onStepOffsetMs = lyricsExtras.onStepLyricOffsetMs,
                onSeekTo = onLyricSeekTo,
                fontFamily = lyricFontFamily,
                onOpenSourceInfo = onOpenSourceInfo,
                onLongPressLine = { idx -> onEnterLyricShareSelection(idx) },
                controlsVisible = lyricsControlsVisible,
                onControlsVisibilityChange = onLyricsControlsVisibilityChange,
                lyricsAlignedByVerse = lyricsState.lyricsAlignedByVerse,
                modifier = Modifier.fillMaxSize(),
            )
        }
        showQueue -> {
            NowPlayingQueuePanel(
                queue = playbackState.queue,
                queueIndex = playbackState.queueIndex,
                isPlaying = playbackState.isPlaying,
                shuffleEnabled = playbackState.shuffleEnabled,
                repeatMode = playbackState.repeatMode,
                autoplayEnabled = settings.autoplayEnabled,
                onToggleShuffle = onToggleShuffle,
                onToggleRepeat = onToggleRepeat,
                onToggleAutoplay = onToggleAutoplay,
                onSelectIndex = onJumpToQueueIndex,
            )
        }
        videoState.videoModeEnabled && !videoState.videoFullscreen -> {
            InlineMusicVideoStage(
                artworkUrl = videoState.musicVideoCandidate?.thumbnailUrl ?: track.effectiveArtworkUrl(),
                qualityLabel = videoState.activeVideoQualityLabel,
                isBuffering = playbackState.isBuffering,
                videoLoading = videoState.videoLoading,
                onOpenQualityPicker = onOpenQualityPicker,
                onEnterFullscreen = onEnterFullscreen,
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
            )
        }
        else -> if (showPortraitHero) {
            Spacer(Modifier.fillMaxSize())
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth(style.stageArtWidthFraction)
                    .aspectRatio(1f)
                    .graphicsLayer {
                        scaleX = coverScale
                        scaleY = coverScale
                        shape = style.heroShape
                        clip = true
                    }
                    .background(style.artPlaceholderBackground)
                    .then(
                        if (style.artBorderColor != null) {
                            Modifier.border(1.dp, style.artBorderColor, style.heroShape)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (heroRequest != null) {
                    AsyncImage(
                        model = heroRequest,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (settings.animatedArtwork && currentCanvas != null && !videoState.videoLoading) {
                    CanvasVideoSurface(
                        media = currentCanvas,
                        isVisible = playbackState.isPlaying,
                        preferPortrait = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ThemedNowPlayingControls(
    style: ThemedNowPlayingStyle,
    onOpenArtist: () -> Unit,
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    showQueue: Boolean,
    isLiked: Boolean,
    isSelectingLyricsToShare: Boolean,
    isLandscape: Boolean,
    lyricsControlsVisible: Boolean,
    connectDeviceName: String?,
    clock: PlaybackClockState,
    onScrubbingChanged: (Boolean) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onToggleStar: () -> Unit,
    onToggleLyricShareSelection: () -> Unit,
    onOpenOptions: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleQueue: () -> Unit,
    onOpenConnectDevices: () -> Unit,
    onOpenLyricsProviderPicker: () -> Unit = {},
    headerActionButtons: @Composable RowScope.(
        isShareMode: Boolean,
        isSelectingLyricsToShare: Boolean,
        isLiked: Boolean,
        onToggleShare: () -> Unit,
        onToggleStar: () -> Unit,
        onOpenOptions: () -> Unit,
    ) -> Unit,
    progressSlider: @Composable (
        value: Float,
        isPlaying: Boolean,
        isBuffering: Boolean,
        onValueChange: (Float) -> Unit,
        onValueChangeFinished: () -> Unit,
    ) -> Unit,
    transportRow: @Composable (
        isPlaying: Boolean,
        shuffleEnabled: Boolean,
        repeatMode: Int,
        onToggleShuffle: () -> Unit,
        onPrevious: () -> Unit,
        onTogglePlayPause: () -> Unit,
        onNext: () -> Unit,
        onToggleRepeat: () -> Unit,
    ) -> Unit,
) {
    val extras = LocalNowPlayingExtras.current

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                MarqueeText(
                    text = track.title,
                    style = style.landscapeTitleStyle,
                    color = Color.White,
                )
                MarqueeText(
                    text = track.artist,
                    modifier = Modifier.clickable(enabled = track.artist.isNotBlank(), onClick = onOpenArtist),
                    style = MaterialTheme.typography.bodyMedium,
                    color = style.landscapeArtistColor,
                )
            }
            headerActionButtons(
                lyricsState.showLyrics && !showQueue && lyricsState.lyrics.isNotEmpty(),
                isSelectingLyricsToShare,
                isLiked,
                onToggleLyricShareSelection,
                onToggleStar,
                onOpenOptions,
            )
            if (lyricsState.showLyrics && !showQueue) {
                LyricsProviderHeaderButton(
                    lyricsState = lyricsState,
                    onClick = onOpenLyricsProviderPicker,
                    compact = true,
                )
            }
        }

        AnimatedVisibility(
            visible = isLandscape || !lyricsState.showLyrics || lyricsControlsVisible || isSelectingLyricsToShare,
            enter = fadeIn(tween(220)) + expandVertically(tween(240)),
            exit = fadeOut(tween(240)) + shrinkVertically(tween(260)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                var scrubbing by remember { mutableStateOf(false) }
                var scrubFraction by remember { mutableFloatStateOf(0f) }
                val dur = clock.durationMs
                val pos = clock.positionMs
                val frac = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
                val shownFrac = if (scrubbing) scrubFraction else frac
                val shownMs = (shownFrac * dur).toLong()

                progressSlider(
                    shownFrac,
                    playbackState.isPlaying,
                    playbackState.isBuffering,
                    { f ->
                        if (!scrubbing) {
                            scrubbing = true
                            onScrubbingChanged(true)
                            PlaybackService.setScrubbingModeEnabled(true)
                        }
                        scrubFraction = f
                    },
                    {
                        onSeekFraction(scrubFraction)
                        scrubbing = false
                        onScrubbingChanged(false)
                        PlaybackService.setScrubbingModeEnabled(false)
                    },
                )
                DisposableEffect(Unit) {
                    onDispose {
                        if (scrubbing) PlaybackService.setScrubbingModeEnabled(false)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().offset(y = (-6).dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        formatDurationMs(shownMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = style.timeLabelColor,
                    )
                    Text(
                        formatDurationMs(dur),
                        style = MaterialTheme.typography.labelSmall,
                        color = style.timeLabelColor,
                    )
                }

                transportRow(
                    playbackState.isPlaying,
                    playbackState.shuffleEnabled,
                    playbackState.repeatMode,
                    onToggleShuffle,
                    onPrevious,
                    onTogglePlayPause,
                    onNext,
                    onToggleRepeat,
                )

                if (!lyricsState.showLyrics) {
                    NowPlayingCleanBottomBar(
                        showLyrics = lyricsState.showLyrics,
                        showQueue = showQueue,
                        connectDeviceName = connectDeviceName,
                        userDisplayName = extras.settings.userDisplayName,
                        compact = isLandscape,
                        activeAccentColor = style.accentColor,
                        onToggleLyrics = onToggleLyrics,
                        onOpenAudioOutput = onOpenConnectDevices,
                        onToggleQueue = onToggleQueue,
                    )
                }
            }
        }
    }
}
