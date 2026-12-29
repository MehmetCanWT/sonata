/*
 * Full-screen Now Playing player (Portrait & Landscape), Queue, Changelog dialog, and share helpers.
 */
package dev.sonata.android

import android.content.Intent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import dev.sonata.android.ui.i18n.LocalSonataStrings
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import coil3.request.crossfade
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.CircleGlyph
import dev.sonata.android.ui.FullArtworkBlurBackdrop
import dev.sonata.android.ui.HERO_FADE_FRACTION
import dev.sonata.android.ui.HERO_FADE_STOPS
import dev.sonata.android.ui.MarqueeText
import dev.sonata.android.ui.MeshGradientBackground
import dev.sonata.android.ui.PLAYER_ART_PX
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.VideoModeUiState
import dev.sonata.android.ui.nowPlayingAccent
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.artworkMemoryCacheKey
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.effectiveArtworkUrl
import dev.sonata.android.ui.rememberArtworkPalette
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.rememberSmoothLyricClock
import dev.sonata.android.ui.toMeshPalette
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.data.rememberResolvedLyricFont
import dev.sonata.android.ui.lyrics.EnhancedLyricsPanel
import dev.sonata.android.ui.lyrics.LyricShareLineItem
import dev.sonata.android.ui.lyrics.LyricShareSelectionOverlay
import dev.sonata.android.ui.lyrics.LyricShareSheet
import dev.sonata.android.ui.lyrics.LyricsProviderHeaderButton
import dev.sonata.android.ui.lyrics.LyricsProviderPickerSheet
import dev.sonata.android.ui.lyrics.buildLyricShareLines
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataMotion
import dev.sonata.android.ui.themes.crimson.CrimsonNowPlayingScreen
import dev.sonata.android.ui.themes.material3.Material3NowPlayingScreen
import dev.sonata.android.playback.mapMusicToVideoMs
import dev.sonata.android.playback.mapVideoToMusicMs
import dev.sonata.android.ui.player.BakedArtworkMeshBackdrop
import dev.sonata.android.ui.player.CanvasVideoSurface
import dev.sonata.android.ui.player.CurrentLyricStrip
import dev.sonata.android.ui.player.NowPlayingCleanBottomBar
import dev.sonata.android.ui.player.NowPlayingOverlays
import dev.sonata.android.ui.player.NowPlayingQueuePanel
import dev.sonata.android.ui.player.NowPlayingScrubberAndTransportBlock
import dev.sonata.android.ui.player.NowPlayingTopHandleAndModeBar
import dev.sonata.android.ui.player.NowPlayingUpdateDialog
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidUpdateInfo
import kotlin.math.roundToInt


internal data class NowPlayingExtras(
    val trackId: String = "",
    val settings: SonataSettingsState = SonataSettingsState(),
    val currentCanvas: CanvasMedia? = null,
    val isTrackDownloaded: Boolean = false,
    val activeTrackDownload: ActiveDownload? = null,
    val sleepTimerRemaining: Int? = null,
    val activeLyricsSource: String = "",
    val trackLyricOffsetMs: Long = 0L,
    val onOpenAudioOutput: () -> Unit = {},
    val onDownloadTrack: () -> Unit = {},
    val onOpenAudioControls: () -> Unit = {},
    val onOpenSleepTimer: () -> Unit = {},
    val onOpenAudioPipeline: () -> Unit = {},
    val onOpenEqualizerStudio: () -> Unit = {},
    val onToggleLyricsTranslation: () -> Unit = {},
    val onToggleLyricsRomanization: () -> Unit = {},
    val onStepLyricOffsetMs: (Long) -> Unit = {},
    val onToggleAutoplay: () -> Unit = {},
    val onOpenVideoQualityPicker: () -> Unit = {},
    val onEnterVideoFullscreen: () -> Unit = {},
    val onSelectLyricsProvider: (String) -> Unit = {},
)

internal val LocalDownloadedTrackIds = androidx.compose.runtime.compositionLocalOf<Set<String>> { emptySet() }

internal val LocalLikedTrackIds = androidx.compose.runtime.compositionLocalOf<Set<String>> { emptySet() }

internal val LocalOnToggleTrackLike = androidx.compose.runtime.compositionLocalOf<((String) -> Unit)?> { null }

internal val LocalNowPlayingExtras = androidx.compose.runtime.compositionLocalOf { NowPlayingExtras() }

@Composable
internal fun NowPlayingScreen(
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
    activeLyricsSource: String,
    trackLyricOffsetMs: Long,
    clock: PlaybackClockState,
    mixingState: MixingVisualState = MixingVisualState(),
    onOpenAudioOutput: () -> Unit = {},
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
    onRemoveDownload: () -> Unit = {},
    onOpenAudioControls: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onOpenEqualizerStudio: () -> Unit = {},
    onToggleLyricsTranslation: () -> Unit,
    onToggleLyricsRomanization: () -> Unit,
    onStepLyricOffsetMs: (Long) -> Unit,
    onResetLyricOffsetMs: () -> Unit,
    onToggleAutoplay: () -> Unit = {},
    onShareInApp: () -> Unit,
    onStartRadio: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenArtist: () -> Unit,
    onOpenSettings: () -> Unit,
    onAddToPlaylist: () -> Unit = {},
    onEnableVideoMode: () -> Unit = {},
    onDisableVideoMode: () -> Unit = {},
    onSelectVideoQuality: (dev.sonata.android.data.VideoQualityPreference, Int?) -> Unit = { _, _ -> },
    onSetVideoFullscreen: (Boolean) -> Unit = {},
    onSuppressVideoWarning: (Boolean) -> Unit = {},
    onSelectLyricFont: (String) -> Unit = {},
    onSelectLyricsProvider: ((String) -> Unit)? = null,
    onStatusMessage: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val viewModelStoreOwner = LocalViewModelStoreOwner.current
    val sharedVm: SonataViewModel? = viewModelStoreOwner?.let { viewModel<SonataSessionOwner>(viewModelStoreOwner = it).model }
    val resolvedOnSelectLyricsProvider: (String) -> Unit = onSelectLyricsProvider ?: { providerId ->
        sharedVm?.selectLyricsProvider(providerId)
    }
    var showVideoWarningDialog by remember { mutableStateOf(false) }
    var showVideoQualityDialog by remember { mutableStateOf(false) }
    val extras = remember(
        track.id,
        settings,
        isTrackDownloaded,
        activeTrackDownload,
        sleepTimerRemaining,
        activeLyricsSource,
        trackLyricOffsetMs,
    ) {
        NowPlayingExtras(
            trackId = track.id,
            settings = settings,
            currentCanvas = currentCanvas,
            isTrackDownloaded = isTrackDownloaded,
            activeTrackDownload = activeTrackDownload,
            sleepTimerRemaining = sleepTimerRemaining,
            activeLyricsSource = activeLyricsSource,
            trackLyricOffsetMs = trackLyricOffsetMs,
            onOpenAudioOutput = onOpenAudioOutput,
            onDownloadTrack = onDownloadTrack,
            onOpenAudioControls = onOpenAudioControls,
            onOpenSleepTimer = onOpenSleepTimer,
            onOpenAudioPipeline = onOpenAudioPipeline,
            onOpenEqualizerStudio = onOpenEqualizerStudio,
            onToggleLyricsTranslation = onToggleLyricsTranslation,
            onToggleLyricsRomanization = onToggleLyricsRomanization,
            onStepLyricOffsetMs = onStepLyricOffsetMs,
            onToggleAutoplay = onToggleAutoplay,
            onOpenVideoQualityPicker = { showVideoQualityDialog = true },
            onEnterVideoFullscreen = { onSetVideoFullscreen(true) },
            onSelectLyricsProvider = resolvedOnSelectLyricsProvider,
        )
    }
    CompositionLocalProvider(LocalNowPlayingExtras provides extras) {
    when (LocalLunariaColors.current.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonNowPlayingScreen(
                track = track,
                playbackState = playbackState,
                lyricsState = lyricsState,
                videoState = videoState,
                isLiked = isLiked,
                settings = settings,
                currentCanvas = currentCanvas,
                audioPipelineSummary = audioPipelineSummary,
                isTrackDownloaded = isTrackDownloaded,
                activeTrackDownload = activeTrackDownload,
                sleepTimerRemaining = sleepTimerRemaining,
                trackLyricOffsetMs = trackLyricOffsetMs,
                clock = clock,
                mixingState = mixingState,
                onOpenAudioOutput = onOpenAudioOutput,
                onToggleLyrics = onToggleLyrics,
                onToggleStar = onToggleStar,
                onTogglePlayPause = onTogglePlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onToggleShuffle = onToggleShuffle,
                onToggleRepeat = onToggleRepeat,
                onSeekTo = onSeekTo,
                onSeekFraction = onSeekFraction,
                onJumpToQueueIndex = onJumpToQueueIndex,
                onDownloadTrack = onDownloadTrack,
                onRemoveDownload = onRemoveDownload,
                onOpenAudioControls = onOpenAudioControls,
                onOpenSleepTimer = onOpenSleepTimer,
                onOpenAudioPipeline = onOpenAudioPipeline,
                onToggleLyricsTranslation = onToggleLyricsTranslation,
                onToggleLyricsRomanization = onToggleLyricsRomanization,
                onStepLyricOffsetMs = onStepLyricOffsetMs,
                onResetLyricOffsetMs = onResetLyricOffsetMs,
                onShareInApp = onShareInApp,
                onStartRadio = onStartRadio,
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onOpenAlbum = onOpenAlbum,
                onOpenArtist = onOpenArtist,
                onAddToPlaylist = onAddToPlaylist,
                onEnableVideoMode = onEnableVideoMode,
                onDisableVideoMode = onDisableVideoMode,
                onSelectVideoQuality = onSelectVideoQuality,
                onSetVideoFullscreen = onSetVideoFullscreen,
                onSuppressVideoWarning = onSuppressVideoWarning,
                onDismiss = onDismiss,
            )
            return@CompositionLocalProvider
        }
        DesignTheme.MATERIAL_3 -> {
            Material3NowPlayingScreen(
                track = track,
                playbackState = playbackState,
                lyricsState = lyricsState,
                videoState = videoState,
                isLiked = isLiked,
                settings = settings,
                currentCanvas = currentCanvas,
                audioPipelineSummary = audioPipelineSummary,
                isTrackDownloaded = isTrackDownloaded,
                activeTrackDownload = activeTrackDownload,
                sleepTimerRemaining = sleepTimerRemaining,
                trackLyricOffsetMs = trackLyricOffsetMs,
                clock = clock,
                mixingState = mixingState,
                onOpenAudioOutput = onOpenAudioOutput,
                onToggleLyrics = onToggleLyrics,
                onToggleStar = onToggleStar,
                onTogglePlayPause = onTogglePlayPause,
                onNext = onNext,
                onPrevious = onPrevious,
                onToggleShuffle = onToggleShuffle,
                onToggleRepeat = onToggleRepeat,
                onSeekTo = onSeekTo,
                onSeekFraction = onSeekFraction,
                onJumpToQueueIndex = onJumpToQueueIndex,
                onDownloadTrack = onDownloadTrack,
                onRemoveDownload = onRemoveDownload,
                onOpenAudioControls = onOpenAudioControls,
                onOpenSleepTimer = onOpenSleepTimer,
                onOpenAudioPipeline = onOpenAudioPipeline,
                onToggleLyricsTranslation = onToggleLyricsTranslation,
                onToggleLyricsRomanization = onToggleLyricsRomanization,
                onStepLyricOffsetMs = onStepLyricOffsetMs,
                onResetLyricOffsetMs = onResetLyricOffsetMs,
                onShareInApp = onShareInApp,
                onStartRadio = onStartRadio,
                onPlayNext = onPlayNext,
                onAddToQueue = onAddToQueue,
                onOpenAlbum = onOpenAlbum,
                onOpenArtist = onOpenArtist,
                onAddToPlaylist = onAddToPlaylist,
                onEnableVideoMode = onEnableVideoMode,
                onDisableVideoMode = onDisableVideoMode,
                onSelectVideoQuality = onSelectVideoQuality,
                onSetVideoFullscreen = onSetVideoFullscreen,
                onSuppressVideoWarning = onSuppressVideoWarning,
                onDismiss = onDismiss,
            )
            return@CompositionLocalProvider
        }
        DesignTheme.BASIC -> Unit
    }
    var showQueue by remember { mutableStateOf(false) }
    var showPlayerOptions by remember { mutableStateOf(false) }
    var showLyricFontPicker by remember { mutableStateOf(false) }
    var showLyricsProviderPicker by remember { mutableStateOf(false) }
    var isSelectingLyricsToShare by remember(track.id, lyricsState.showLyrics) { mutableStateOf(false) }
    var lyricShareInitialIndex by remember(track.id, lyricsState.showLyrics) { mutableStateOf<Int?>(null) }
    var selectedShareLines by remember { mutableStateOf<List<LyricShareLineItem>>(emptyList()) }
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

    if (showLyricsProviderPicker) {
        BackHandler { showLyricsProviderPicker = false }
    }
    if (showLyricFontPicker) {
        BackHandler { showLyricFontPicker = false }
    }
    if (selectedShareLines.isNotEmpty()) {
        BackHandler { selectedShareLines = emptyList() }
    }
    if (showQueue && !showPlayerOptions) {
        BackHandler { showQueue = false }
    }
    if (lyricsState.showLyrics && !showQueue && !isSelectingLyricsToShare && selectedShareLines.isEmpty() && !showLyricFontPicker && !showLyricsProviderPicker && !showPlayerOptions) {
        BackHandler { onToggleLyrics() }
    }

    if (showPlayerOptions) {
        BackHandler { showPlayerOptions = false }
    }

    val panelOpen = lyricsState.showLyrics || showQueue
    val effectiveArtwork = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkUrl() }
    val palette = rememberArtworkPalette(
        artworkUrl = effectiveArtwork,
        dark = true,
        artPx = CARD_ART_PX,
    )

    // Reads PlaybackClockState strictly inside withFrameNanos / snapshotFlow -> 0 recompositions here.
    val smoothClockMs = rememberSmoothLyricClock(
        clock = clock,
        isPlaying = playbackState.isPlaying,
        isBuffering = playbackState.isBuffering,
        fpsLimit = settings.fpsLimit,
        trackKey = track.id,
        playbackSpeed = settings.playbackSpeed,
    )
    val effectiveLyricClockMs = remember(
        smoothClockMs,
        videoState.videoModeEnabled,
        videoState.musicVideoCandidate,
    ) {
        derivedStateOf {
            if (videoState.videoModeEnabled) {
                mapVideoToMusicMs(
                    videoMs = smoothClockMs.value,
                    segments = videoState.musicVideoCandidate?.syncSegments.orEmpty(),
                )
            } else {
                smoothClockMs.value
            }
        }
    }
    val lyricSeekTo: (Long) -> Unit = { musicPosMs ->
        val mappedPosMs = if (videoState.videoModeEnabled) {
            mapMusicToVideoMs(
                musicMs = musicPosMs,
                segments = videoState.musicVideoCandidate?.syncSegments.orEmpty(),
            )
        } else {
            musicPosMs
        }
        onSeekTo(mappedPosMs)
    }
    val density = LocalDensity.current
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val playerGutter = 30.dp
    val playerMaxWidth = 560.dp
    val headerHeight = 60.dp
    val artTitleGap = 20.dp
    val controlGapSpreadMax = 24.dp
    val topHandleStripHeight = 24.dp

    val isLandscapePlayer = screenWidth > screenHeight && screenWidth >= 560.dp
    val compactLandscape = isLandscapePlayer && screenHeight < 440.dp
    // Portrait viewports use full-bleed hero artwork unless user switches to framed cover art or video mode.
    val playerFillsWindow = !isLandscapePlayer && settings.fullScreenCoverArt && !videoState.videoModeEnabled
    val showPortraitHero = playerFillsWindow && !panelOpen

    val playerView = androidx.compose.ui.platform.LocalView.current
    val keepScreenOn = videoState.videoModeEnabled || lyricsState.showLyrics
    DisposableEffect(settings.hideStatusBarInPlayer, keepScreenOn, playerView) {
        val window = (playerView.context as? android.app.Activity)?.window
        val insetsController = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, playerView) }
        if (settings.hideStatusBarInPlayer) {
            insetsController?.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        }
        if (keepScreenOn) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (settings.hideStatusBarInPlayer) {
                insetsController?.show(androidx.core.view.WindowInsetsCompat.Type.statusBars())
            }
            if (keepScreenOn) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
    val primaryHeroUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(PLAYER_ART_PX) }
    val syntheticFallbackUrl = remember(track.id, track.thumbnailUrl) {
        SonataThumbnailInterceptor.syntheticFallbackUrlFor(track)
    }
    var fallbackStage by remember(track.id, track.thumbnailUrl) { mutableIntStateOf(0) }
    val onArtworkError: () -> Unit = remember(primaryHeroUrl, syntheticFallbackUrl) {
        {
            fallbackStage = when (fallbackStage) {
                0 -> if (syntheticFallbackUrl != null && syntheticFallbackUrl != primaryHeroUrl) 1 else 2
                1 -> 2
                else -> 2
            }
        }
    }
    val heroUrl = when (fallbackStage) {
        0 -> primaryHeroUrl
        1 -> syntheticFallbackUrl
        else -> null
    }
    val heroPlaceholderKey = remember(track.id, track.thumbnailUrl, fallbackStage) {
        if (fallbackStage == 0) {
            artworkMemoryCacheKey(track.effectiveArtworkAt(CARD_ART_PX), 360, 360)
                ?: artworkMemoryCacheKey(track.effectiveArtworkAt(ROW_ART_PX), ROW_ART_PX, ROW_ART_PX)
        } else {
            null
        }
    }
    val heroRequest = rememberArtworkRequest(heroUrl, 1024, 1024, placeholderKey = heroPlaceholderKey)
    val hasArtwork = heroRequest != null

    // Measured portrait column and artwork slot dimensions via onSizeChanged.
    var portraitColumnWidthPx by remember { mutableIntStateOf(0) }
    var portraitColumnHeightPx by remember { mutableIntStateOf(0) }
    var portraitSlotHeightPx by remember { mutableIntStateOf(0) }

    val statusBarTop = rememberSafeTopInset()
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
    val controlSpread = if (!panelOpen && !isLandscapePlayer) {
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

    val reduceAnimation = LocalReduceAnimation.current
    val coverScale by animateFloatAsState(
        targetValue = when {
            scrubbing -> 0.94f
            playbackState.isPlaying -> 1.0f
            else -> 0.88f
        },
        animationSpec = SonataMotion.ambientSpec(reduceAnimation),
        label = "nowPlayingCoverScale",
    )

    val nowPlayingBackdrop = rememberLayerBackdrop()
    val playerSurfaceBackdrop = rememberLayerBackdrop()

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

        // Smooth crossfade between selected Now Playing backdrop and FullArtworkBlurBackdrop (lyrics/queue mode)
        Crossfade(
            targetState = panelOpen to settings.playerBackdropMode,
            animationSpec = SonataMotion.ambientSpec(reduceAnimation),
            label = "nowPlayingBgCrossfade",
        ) { (blurred, backdropMode) ->
            if (blurred || backdropMode == PlayerBackdropMode.BLURRED_COVER) {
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
            } else if (backdropMode == PlayerBackdropMode.ARTWORK_MESH) {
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

        // Subtle dark readability gradient under lower controls
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(NowPlayingBottomScrim),
        )

        // Full-bleed edge-to-edge hero cover at y = 0 dissolving smoothly into mesh backdrop
        // (covers phones and portrait tablets).
        AnimatedVisibility(
            visible = showPortraitHero,
            enter = fadeIn(SonataMotion.standardSpec(reduceAnimation)),
            exit = fadeOut(SonataMotion.standardSpec(reduceAnimation)),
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
                        onError = { onArtworkError() },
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
                // Top scrim keeps white status-bar icons legible over bright/white album covers.
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(statusBarTop + 36.dp)
                        .background(
                            dev.sonata.android.ui.smoothScrimBrush(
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
                    if (isLandscapePlayer) {
                        Modifier
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(bottom = if (compactLandscape) 8.dp else 20.dp)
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
                onDismiss = onDismiss,
                onSelectMusic = onDisableVideoMode,
                onSelectVideo = {
                    if (settings.suppressVideoAudioQualityWarning) {
                        onEnableVideoMode()
                    } else {
                        showVideoWarningDialog = true
                    }
                },
            )

            AnimatedVisibility(
                visible = mixingState.active,
                enter = fadeIn(SonataMotion.snappySpec(reduceAnimation)),
                exit = fadeOut(SonataMotion.snappySpec(reduceAnimation)),
            ) {
                MixingStatusPill(
                    mixingState = mixingState,
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                )
            }

            if (isLandscapePlayer) {
                NowPlayingLandscapeLayout(
                    onOpenArtist = onOpenArtist,
                    track = track,
                    playbackState = playbackState,
                    lyricsState = lyricsState,
                    videoState = videoState,
                    clock = clock,
                    showQueue = showQueue,
                    isLiked = isLiked,
                    elevatedColor = palette.elevated,
                    washColor = palette.wash,
                    heroRequest = heroRequest,
                    hasArtwork = hasArtwork,
                    onArtworkError = onArtworkError,
                    coverScale = coverScale,
                    smoothClockMs = effectiveLyricClockMs,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    compactLandscape = compactLandscape,
                    onScrubbingChanged = { scrubbing = it },
                    onSeekFraction = onSeekFraction,
                    onToggleLyrics = {
                        if (showQueue) showQueue = false
                        onToggleLyrics()
                    },
                    onToggleQueue = {
                        val openingQueue = !showQueue
                        showQueue = openingQueue
                        if (openingQueue && lyricsState.showLyrics) onToggleLyrics()
                    },
                    onClosePanels = {
                        if (showQueue) showQueue = false
                        if (lyricsState.showLyrics) onToggleLyrics()
                    },
                    onOpenLyrics = {
                        showQueue = false
                        if (!lyricsState.showLyrics) onToggleLyrics()
                    },
                    onToggleStar = onToggleStar,
                    onTogglePlayPause = onTogglePlayPause,
                    onNext = onNext,
                    onPrevious = onPrevious,
                    onToggleShuffle = onToggleShuffle,
                    onToggleRepeat = onToggleRepeat,
                    onSeekTo = lyricSeekTo,
                    onJumpToQueueIndex = onJumpToQueueIndex,
                    onOpenSettings = { showPlayerOptions = true },
                    lyricFontFamily = lyricFontFamily,
                    isSelectingLyricsToShare = isSelectingLyricsToShare,
                    lyricShareInitialIndex = lyricShareInitialIndex,
                    lyricsControlsVisible = lyricsControlsVisible,
                    onLyricsControlsVisibilityChange = { visible ->
                        if (!isSelectingLyricsToShare && !scrubbing) {
                            lyricsControlsVisible = visible
                        }
                    },
                    onEnterLyricShareSelection = { idx ->
                        lyricShareInitialIndex = idx
                        isSelectingLyricsToShare = true
                    },
                    onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                    onConfirmLyricShareSelection = { chosen ->
                        isSelectingLyricsToShare = false
                        selectedShareLines = chosen
                    },
                    onOpenAudioOutput = onOpenAudioOutput,
                    onOpenLyricsProviderPicker = { showLyricsProviderPicker = true },
                    modifier = Modifier.weight(1f),
                )
            } else {
                NowPlayingPortraitLayout(
                    onOpenArtist = onOpenArtist,
                    track = track,
                    playbackState = playbackState,
                    lyricsState = lyricsState,
                    videoState = videoState,
                    clock = clock,
                    showQueue = showQueue,
                    panelOpen = panelOpen,
                    isLiked = isLiked,
                    elevatedColor = palette.elevated,
                    washColor = palette.wash,
                    heroRequest = heroRequest,
                    hasArtwork = hasArtwork,
                    onArtworkError = onArtworkError,
                    coverScale = coverScale,
                    smoothClockMs = effectiveLyricClockMs,
                    playerMaxWidth = playerMaxWidth,
                    headerHeight = headerHeight,
                    artTitleGap = artTitleGap,
                    playerFillsWindow = playerFillsWindow,
                    portraitWantArt = portraitWantArt,
                    portraitTopGap = portraitTopGap,
                    portraitBottomGap = portraitBottomGap,
                    onPortraitSlotHeightChanged = { portraitSlotHeightPx = it },
                    onScrubbingChanged = { scrubbing = it },
                    onSeekFraction = onSeekFraction,
                    onToggleLyrics = {
                        if (showQueue) showQueue = false
                        onToggleLyrics()
                    },
                    onToggleQueue = {
                        val openingQueue = !showQueue
                        showQueue = openingQueue
                        if (openingQueue && lyricsState.showLyrics) onToggleLyrics()
                    },
                    onClosePanels = {
                        isSelectingLyricsToShare = false
                        if (showQueue) showQueue = false
                        if (lyricsState.showLyrics) onToggleLyrics()
                    },
                    onOpenLyrics = {
                        showQueue = false
                        if (!lyricsState.showLyrics) onToggleLyrics()
                    },
                    onToggleStar = onToggleStar,
                    onTogglePlayPause = onTogglePlayPause,
                    onNext = onNext,
                    onPrevious = onPrevious,
                    onToggleShuffle = onToggleShuffle,
                    onToggleRepeat = onToggleRepeat,
                    onSeekTo = lyricSeekTo,
                    onJumpToQueueIndex = onJumpToQueueIndex,
                    onOpenSettings = { showPlayerOptions = true },
                    lyricFontFamily = lyricFontFamily,
                    isSelectingLyricsToShare = isSelectingLyricsToShare,
                    lyricShareInitialIndex = lyricShareInitialIndex,
                    lyricsControlsVisible = lyricsControlsVisible,
                    onLyricsControlsVisibilityChange = { visible ->
                        if (!isSelectingLyricsToShare && !scrubbing) {
                            lyricsControlsVisible = visible
                        }
                    },
                    onEnterLyricShareSelection = { idx ->
                        lyricShareInitialIndex = idx
                        isSelectingLyricsToShare = true
                    },
                    onCancelLyricShareSelection = { isSelectingLyricsToShare = false },
                    onConfirmLyricShareSelection = { chosen ->
                        isSelectingLyricsToShare = false
                        selectedShareLines = chosen
                    },
                    onOpenAudioOutput = onOpenAudioOutput,
                    onOpenLyricsProviderPicker = { showLyricsProviderPicker = true },
                    modifier = Modifier.weight(1f),
                )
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
            nowPlayingBackdrop = nowPlayingBackdrop,
            showPlayerOptions = showPlayerOptions,
            showVideoWarningDialog = showVideoWarningDialog,
            showVideoQualityDialog = showVideoQualityDialog,
            onDismissOptions = { showPlayerOptions = false },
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
            onSelectLyricFont = onSelectLyricFont,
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
                onStatusMessage = onStatusMessage,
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
}

@Composable
internal fun MixingStatusPill(
    mixingState: MixingVisualState,
    modifier: Modifier = Modifier,
) {
    val strings = LocalSonataStrings.current
    val progress = mixingState.progress.coerceIn(0f, 1f)
    val bpmText = if (mixingState.outBpm != null && mixingState.inBpm != null) {
        strings.mixingBpmGlide(mixingState.outBpm.roundToInt(), mixingState.inBpm.roundToInt())
    } else if (mixingState.kind == dev.sonata.android.playback.AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE) {
        strings.mixingBeatSync
    } else {
        null
    }
    val loopText = mixingState.loopBars?.let { bars -> strings.mixingLoopBars(bars) }

    Row(
        modifier = modifier
            .adaptiveLiquidGlass(
                shape = CapsulePillShape,
                fallbackColor = Color.White.copy(alpha = 0.14f),
            )
            .clip(CapsulePillShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
        Text(
            text = strings.mixingLabel,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!bpmText.isNullOrBlank()) {
            Text(
                text = bpmText,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.78f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (mixingState.kind == dev.sonata.android.playback.AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE ||
            mixingState.kind == dev.sonata.android.playback.AndroidAutomixEngine.KIND_LOOP_MIX
        ) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.16f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = strings.mixingBeatThisBadge,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = Color.White.copy(alpha = 0.92f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!loopText.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.16f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = loopText,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .width(42.dp)
                .height(3.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.24f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(progress.coerceAtLeast(0.06f))
                    .clip(CircleShape)
                    .background(Color.White),
            )
        }
    }
}

@Composable
internal fun NowPlayingLandscapeLayout(
    onOpenArtist: () -> Unit,
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    videoState: VideoModeUiState,
    clock: PlaybackClockState,
    showQueue: Boolean,
    isLiked: Boolean,
    elevatedColor: Color,
    washColor: Color = elevatedColor,
    heroRequest: coil3.request.ImageRequest?,
    hasArtwork: Boolean,
    onArtworkError: () -> Unit = {},
    coverScale: Float,
    smoothClockMs: State<Long>,
    screenWidth: Dp,
    screenHeight: Dp,
    compactLandscape: Boolean,
    onScrubbingChanged: (Boolean) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleQueue: () -> Unit,
    onClosePanels: () -> Unit,
    onOpenLyrics: () -> Unit,
    onToggleStar: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onJumpToQueueIndex: (Int) -> Unit,
    onOpenSettings: () -> Unit,
    lyricFontFamily: FontFamily = FontFamily.Default,
    isSelectingLyricsToShare: Boolean = false,
    lyricShareInitialIndex: Int? = null,
    lyricsControlsVisible: Boolean = true,
    onLyricsControlsVisibilityChange: (Boolean) -> Unit = {},
    onEnterLyricShareSelection: (Int?) -> Unit = {},
    onCancelLyricShareSelection: () -> Unit = {},
    onConfirmLyricShareSelection: (List<LyricShareLineItem>) -> Unit = {},
    onOpenAudioOutput: () -> Unit = {},
    onOpenLyricsProviderPicker: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val activePane = when {
        showQueue -> 2
        lyricsState.showLyrics -> 1
        else -> 0
    }
    val colPadding = if (compactLandscape) 20.dp else 30.dp
    var sleeveSlotWidthPx by remember { mutableIntStateOf(0) }
    var sleeveSlotHeightPx by remember { mutableIntStateOf(0) }

    Row(
        modifier = modifier
            .widthIn(max = 1100.dp)
            .fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(horizontal = colPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged {
                        sleeveSlotWidthPx = it.width
                        sleeveSlotHeightPx = it.height
                    },
                contentAlignment = Alignment.Center,
            ) {
                val measuredSizeDp = with(density) {
                    minOf(sleeveSlotWidthPx, sleeveSlotHeightPx).toDp()
                }
                val coverSize = if (measuredSizeDp > 100.dp) {
                    measuredSizeDp.coerceIn(180.dp, 420.dp)
                } else {
                    minOf(screenWidth * 0.40f, screenHeight * 0.66f).coerceIn(200.dp, 360.dp)
                }
                val extras = LocalNowPlayingExtras.current
                if (videoState.videoModeEnabled && !videoState.videoFullscreen) {
                    dev.sonata.android.ui.player.InlineMusicVideoStage(
                        artworkUrl = videoState.musicVideoCandidate?.thumbnailUrl ?: track.effectiveArtworkUrl(),
                        qualityLabel = videoState.activeVideoQualityLabel,
                        isBuffering = playbackState.isBuffering,
                        videoLoading = videoState.videoLoading,
                        onOpenQualityPicker = extras.onOpenVideoQualityPicker,
                        onEnterFullscreen = extras.onEnterVideoFullscreen,
                        modifier = Modifier
                            .widthIn(max = 480.dp)
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f),
                    )
                } else {
                Box(
                    modifier = Modifier
                        .size(coverSize)
                        .graphicsLayer {
                            scaleX = coverScale
                            scaleY = coverScale
                            if (hasArtwork) {
                                shadowElevation = 18.dp.toPx()
                                ambientShadowColor = Color.Black.copy(alpha = 0.65f)
                                spotShadowColor = Color.Black.copy(alpha = 0.75f)
                            }
                            shape = Shape11
                            clip = true
                        }
                        .background(elevatedColor)
                        .border(0.5.dp, Color.White.copy(alpha = 0.08f), Shape11)
                        .clickable {
                            if (showQueue) onClosePanels() else onToggleLyrics()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (heroRequest != null) {
                        AsyncImage(
                            model = heroRequest,
                            contentDescription = track.title,
                            contentScale = ContentScale.Crop,
                            onError = { onArtworkError() },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(washColor),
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
                    if (extras.settings.animatedArtwork &&
                        extras.currentCanvas != null &&
                        !videoState.videoModeEnabled &&
                        !videoState.videoLoading
                    ) {
                        CanvasVideoSurface(
                            media = extras.currentCanvas,
                            isVisible = playbackState.isPlaying,
                            preferPortrait = false,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                }
            }

            Column(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (activePane != 0) {
                    Spacer(Modifier.height(8.dp))
                    NowPlayingScrubberAndTransportBlock(
                        playbackState = playbackState,
                        showLyrics = lyricsState.showLyrics,
                        clock = clock,
                        showQueue = showQueue,
                        includeActions = false,
                        compactTransport = true,
                        transportTopGap = 4.dp,
                        onScrubbingChanged = onScrubbingChanged,
                        onSeekFraction = onSeekFraction,
                        onPrevious = onPrevious,
                        onTogglePlayPause = onTogglePlayPause,
                        onNext = onNext,
                        onToggleLyrics = onToggleLyrics,
                        onToggleQueue = onToggleQueue,
                        onToggleShuffle = onToggleShuffle,
                        onToggleRepeat = onToggleRepeat,
                        onOpenSettings = onOpenSettings,
                    )
                    Spacer(Modifier.height(6.dp))
                } else {
                    Spacer(Modifier.height(if (compactLandscape) 8.dp else 14.dp))
                }
                val landscapeExtras = LocalNowPlayingExtras.current
                NowPlayingCleanBottomBar(
                    showLyrics = lyricsState.showLyrics,
                    showQueue = showQueue,
                    userDisplayName = landscapeExtras.settings.userDisplayName,
                    compact = activePane != 0 || compactLandscape,
                    onToggleLyrics = onToggleLyrics,
                    onOpenAudioOutput = onOpenAudioOutput,
                    onToggleQueue = onToggleQueue,
                )
            }
        }

        val landscapeReduceAnimation = LocalReduceAnimation.current
        AnimatedContent(
            targetState = activePane,
            transitionSpec = {
                fadeIn(SonataMotion.standardSpec(landscapeReduceAnimation)) togetherWith
                    fadeOut(SonataMotion.snappySpec(landscapeReduceAnimation))
            },
            label = "landscapeTabletPane",
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(horizontal = colPadding),
        ) { pane ->
            when (pane) {
                1 -> {
                    if (isSelectingLyricsToShare && lyricsState.lyrics.isNotEmpty()) {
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
                    } else {
                        val lyricsExtras = LocalNowPlayingExtras.current
                        Column(modifier = Modifier.fillMaxSize()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    MarqueeText(
                                        text = track.title,
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = Color.White,
                                        enabled = playbackState.isPlaying,
                                    )
                                    Text(
                                        text = track.artist,
                                        modifier = Modifier.clickable(enabled = track.artist.isNotBlank(), onClick = onOpenArtist),
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp),
                                        color = Color.White.copy(alpha = 0.70f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                LyricsProviderHeaderButton(
                                    lyricsState = lyricsState,
                                    onClick = onOpenLyricsProviderPicker,
                                    compact = true,
                                )
                            }
                            EnhancedLyricsPanel(
                                trackId = lyricsExtras.trackId,
                                lyrics = lyricsState.lyrics,
                                lyricsLoading = lyricsState.lyricsLoading,
                                clockMs = smoothClockMs,
                                clock = clock,
                                lyricsBlurEnabled = lyricsExtras.settings.lyricsBlurEnabled,
                                translationEnabled = lyricsExtras.settings.lyricsTranslationEnabled,
                                translationLang = lyricsExtras.settings.effectiveLyricsTranslationLang(),
                                romanizationEnabled = lyricsExtras.settings.lyricsRomanizationEnabled,
                                offsetMs = lyricsExtras.settings.lyricsOffsetMs + lyricsExtras.trackLyricOffsetMs,
                                sourceLabel = lyricsState.activeProvider?.providerName ?: lyricsExtras.activeLyricsSource,
                                activeProviderKey = lyricsState.activeLyricsProviderId.orEmpty(),
                                lyricsAlignedByVerse = lyricsState.lyricsAlignedByVerse,
                                onToggleTranslation = lyricsExtras.onToggleLyricsTranslation,
                                onToggleRomanization = lyricsExtras.onToggleLyricsRomanization,
                                onStepOffsetMs = lyricsExtras.onStepLyricOffsetMs,
                                onSeekTo = onSeekTo,
                                fontFamily = lyricFontFamily,
                                onOpenSourceInfo = onOpenLyricsProviderPicker,
                                onLongPressLine = { idx -> onEnterLyricShareSelection(idx) },
                                controlsVisible = lyricsControlsVisible,
                                onControlsVisibilityChange = onLyricsControlsVisibilityChange,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            )
                        }
                    }
                }

                2 -> {
                    val queueExtras = LocalNowPlayingExtras.current
                    NowPlayingQueuePanel(
                        queue = playbackState.queue,
                        queueIndex = playbackState.queueIndex,
                        isPlaying = playbackState.isPlaying,
                        shuffleEnabled = playbackState.shuffleEnabled,
                        repeatMode = playbackState.repeatMode,
                        autoplayEnabled = queueExtras.settings.autoplayEnabled,
                        onToggleShuffle = onToggleShuffle,
                        onToggleRepeat = onToggleRepeat,
                        onToggleAutoplay = queueExtras.onToggleAutoplay,
                        onSelectIndex = onJumpToQueueIndex,
                    )
                }

                else -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 460.dp)
                            .fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                MarqueeText(
                                    text = track.title,
                                    style = MaterialTheme.typography.headlineSmall.copy(
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = Color.White,
                                    enabled = playbackState.isPlaying,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = track.artist,
                                    modifier = Modifier.clickable(enabled = track.artist.isNotBlank(), onClick = onOpenArtist),
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 17.sp,
                                        fontWeight = FontWeight.Normal,
                                    ),
                                    color = Color.White.copy(alpha = 0.62f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            CircleGlyph(
                                icon = if (isLiked) SonataIcons.StarFilled else SonataIcons.Star,
                                contentDescription = LocalSonataStrings.current.favorite,
                                active = isLiked,
                                tint = if (isLiked) nowPlayingAccent() else Color.White,
                                useLiquidGlass = true,
                                onClick = onToggleStar,
                            )
                            Spacer(Modifier.width(10.dp))
                            CircleGlyph(
                                icon = SonataIcons.MoreHoriz,
                                contentDescription = LocalSonataStrings.current.options,
                                tint = Color.White,
                                useLiquidGlass = true,
                                onClick = onOpenSettings,
                            )
                            if (lyricsState.showLyrics && !showQueue) {
                                Spacer(Modifier.width(8.dp))
                                LyricsProviderHeaderButton(
                                    lyricsState = lyricsState,
                                    onClick = onOpenLyricsProviderPicker,
                                    compact = true,
                                )
                            }
                        }

                        Spacer(Modifier.height(if (compactLandscape) 2.dp else 10.dp))

                        CurrentLyricStrip(
                            trackId = track.id,
                            lyrics = lyricsState.lyrics,
                            lyricsLoading = lyricsState.lyricsLoading,
                            lyricsUnavailable = lyricsState.lyricsUnavailable,
                            clockMs = smoothClockMs,
                            clock = clock,
                            onClick = onOpenLyrics,
                        )

                        NowPlayingScrubberAndTransportBlock(
                            playbackState = playbackState,
                            showLyrics = lyricsState.showLyrics,
                            clock = clock,
                            showQueue = showQueue,
                            includeActions = false,
                            transportTopGap = if (compactLandscape) 0.dp else 8.dp,
                            onScrubbingChanged = onScrubbingChanged,
                            onSeekFraction = onSeekFraction,
                            onPrevious = onPrevious,
                            onTogglePlayPause = onTogglePlayPause,
                            onNext = onNext,
                            onToggleLyrics = onToggleLyrics,
                            onToggleQueue = onToggleQueue,
                            onToggleShuffle = onToggleShuffle,
                            onToggleRepeat = onToggleRepeat,
                            onOpenSettings = onOpenSettings,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun NowPlayingPortraitLayout(
    onOpenArtist: () -> Unit,
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    lyricsState: LyricsUiState,
    videoState: VideoModeUiState,
    clock: PlaybackClockState,
    showQueue: Boolean,
    panelOpen: Boolean,
    isLiked: Boolean,
    elevatedColor: Color,
    washColor: Color = elevatedColor,
    heroRequest: coil3.request.ImageRequest?,
    hasArtwork: Boolean,
    onArtworkError: () -> Unit = {},
    coverScale: Float,
    smoothClockMs: State<Long>,
    playerMaxWidth: Dp,
    headerHeight: Dp,
    artTitleGap: Dp,
    playerFillsWindow: Boolean,
    portraitWantArt: Dp,
    portraitTopGap: Dp,
    portraitBottomGap: Dp,
    onPortraitSlotHeightChanged: (Int) -> Unit,
    onScrubbingChanged: (Boolean) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onToggleLyrics: () -> Unit,
    onToggleQueue: () -> Unit,
    onClosePanels: () -> Unit,
    onOpenLyrics: () -> Unit,
    onToggleStar: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onToggleRepeat: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onJumpToQueueIndex: (Int) -> Unit,
    onOpenSettings: () -> Unit,
    lyricFontFamily: FontFamily = FontFamily.Default,
    isSelectingLyricsToShare: Boolean = false,
    lyricShareInitialIndex: Int? = null,
    lyricsControlsVisible: Boolean = true,
    onLyricsControlsVisibilityChange: (Boolean) -> Unit = {},
    onEnterLyricShareSelection: (Int?) -> Unit = {},
    onCancelLyricShareSelection: () -> Unit = {},
    onConfirmLyricShareSelection: (List<LyricShareLineItem>) -> Unit = {},
    onOpenAudioOutput: () -> Unit = {},
    onOpenLyricsProviderPicker: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .widthIn(max = playerMaxWidth)
            .fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 14.dp)
                .onSizeChanged { onPortraitSlotHeightChanged(it.height) },
        ) {
            val portraitReduceAnimation = LocalReduceAnimation.current
            AnimatedContent(
                targetState = panelOpen,
                transitionSpec = {
                    fadeIn(SonataMotion.standardSpec(portraitReduceAnimation)) togetherWith
                        fadeOut(SonataMotion.snappySpec(portraitReduceAnimation))
                },
                label = "heroToPanelTransition",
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
                            val thumbUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
                            val thumbRequest = rememberArtworkRequest(thumbUrl, ROW_ART_PX, ROW_ART_PX)
                            Box(
                                modifier = Modifier
                                    .size(54.dp)
                                    .clip(Shape8)
                                    .background(Color.White.copy(alpha = 0.1f))
                                    .border(0.5.dp, Color.White.copy(alpha = 0.18f), Shape8)
                                    .clickable(onClick = onClosePanels),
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
                                    .clickable(onClick = onClosePanels),
                            ) {
                                MarqueeText(
                                    text = track.title,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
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
                            if (lyricsState.showLyrics && !showQueue && lyricsState.lyrics.isNotEmpty()) {
                                CircleGlyph(
                                    icon = DetailShareIcon,
                                    contentDescription = LocalSonataStrings.current.lyricShare.shareLyricsAction,
                                    active = isSelectingLyricsToShare,
                                    tint = Color.White,
                                    useLiquidGlass = true,
                                    onClick = {
                                        if (isSelectingLyricsToShare) {
                                            onCancelLyricShareSelection()
                                        } else {
                                            onEnterLyricShareSelection(null)
                                        }
                                    },
                                )
                                Spacer(Modifier.width(8.dp))
                            } else {
                                CircleGlyph(
                                    icon = if (isLiked) SonataIcons.StarFilled else SonataIcons.Star,
                                    contentDescription = LocalSonataStrings.current.favorite,
                                    active = isLiked,
                                    tint = if (isLiked) nowPlayingAccent() else Color.White,
                                    useLiquidGlass = true,
                                    onClick = onToggleStar,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            CircleGlyph(
                                icon = SonataIcons.MoreHoriz,
                                contentDescription = LocalSonataStrings.current.options,
                                tint = Color.White,
                                useLiquidGlass = true,
                                onClick = onOpenSettings,
                            )
                            if (lyricsState.showLyrics && !showQueue) {
                                Spacer(Modifier.width(8.dp))
                                LyricsProviderHeaderButton(
                                    lyricsState = lyricsState,
                                    onClick = onOpenLyricsProviderPicker,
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
                            if (showQueue) {
                                val queueExtras = LocalNowPlayingExtras.current
                                NowPlayingQueuePanel(
                                    queue = playbackState.queue,
                                    queueIndex = playbackState.queueIndex,
                                    isPlaying = playbackState.isPlaying,
                                    shuffleEnabled = playbackState.shuffleEnabled,
                                    repeatMode = playbackState.repeatMode,
                                    autoplayEnabled = queueExtras.settings.autoplayEnabled,
                                    onToggleShuffle = onToggleShuffle,
                                    onToggleRepeat = onToggleRepeat,
                                    onToggleAutoplay = queueExtras.onToggleAutoplay,
                                    onSelectIndex = onJumpToQueueIndex,
                                )
                            } else if (isSelectingLyricsToShare && lyricsState.lyrics.isNotEmpty()) {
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
                            } else {
                                val lyricsExtras = LocalNowPlayingExtras.current
                                EnhancedLyricsPanel(
                                    trackId = lyricsExtras.trackId,
                                    lyrics = lyricsState.lyrics,
                                    lyricsLoading = lyricsState.lyricsLoading,
                                    clockMs = smoothClockMs,
                                    clock = clock,
                                    lyricsBlurEnabled = lyricsExtras.settings.lyricsBlurEnabled,
                                    translationEnabled = lyricsExtras.settings.lyricsTranslationEnabled,
                                    translationLang = lyricsExtras.settings.effectiveLyricsTranslationLang(),
                                    romanizationEnabled = lyricsExtras.settings.lyricsRomanizationEnabled,
                                    offsetMs = lyricsExtras.settings.lyricsOffsetMs + lyricsExtras.trackLyricOffsetMs,
                                    sourceLabel = lyricsState.activeProvider?.providerName ?: lyricsExtras.activeLyricsSource,
                                    activeProviderKey = lyricsState.activeLyricsProviderId.orEmpty(),
                                    lyricsAlignedByVerse = lyricsState.lyricsAlignedByVerse,
                                    onToggleTranslation = lyricsExtras.onToggleLyricsTranslation,
                                    onToggleRomanization = lyricsExtras.onToggleLyricsRomanization,
                                    onStepOffsetMs = lyricsExtras.onStepLyricOffsetMs,
                                    onSeekTo = onSeekTo,
                                    fontFamily = lyricFontFamily,
                                    onOpenSourceInfo = onOpenLyricsProviderPicker,
                                    onLongPressLine = { idx -> onEnterLyricShareSelection(idx) },
                                    controlsVisible = lyricsControlsVisible,
                                    onControlsVisibilityChange = onLyricsControlsVisibilityChange,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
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
                                val portraitExtras = LocalNowPlayingExtras.current
                                if (videoState.videoModeEnabled && !videoState.videoFullscreen) {
                                    dev.sonata.android.ui.player.InlineMusicVideoStage(
                                        artworkUrl = videoState.musicVideoCandidate?.thumbnailUrl ?: track.effectiveArtworkUrl(),
                                        qualityLabel = videoState.activeVideoQualityLabel,
                                        isBuffering = playbackState.isBuffering,
                                        videoLoading = videoState.videoLoading,
                                        onOpenQualityPicker = portraitExtras.onOpenVideoQualityPicker,
                                        onEnterFullscreen = portraitExtras.onEnterVideoFullscreen,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(16f / 9f),
                                    )
                                } else {
                                val portraitArtSize = portraitWantArt.coerceIn(260.dp, 460.dp)
                                val plinthAccent = nowPlayingAccent()
                                val plinthRim = remember(plinthAccent) {
                                    Brush.linearGradient(
                                        listOf(
                                            Color.White.copy(alpha = 0.30f),
                                            plinthAccent.copy(alpha = 0.16f),
                                            Color.White.copy(alpha = 0.06f),
                                        ),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(portraitArtSize)
                                        .graphicsLayer {
                                            scaleX = coverScale
                                            scaleY = coverScale
                                            if (hasArtwork) {
                                                shadowElevation = 28.dp.toPx()
                                                ambientShadowColor = Color.Black.copy(alpha = 0.72f)
                                                spotShadowColor = washColor.copy(alpha = 0.55f)
                                            }
                                            shape = Shape22
                                            clip = true
                                        }
                                        .background(elevatedColor)
                                        .border(1.dp, plinthRim, Shape22),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (heroRequest != null) {
                                        AsyncImage(
                                            model = heroRequest,
                                            contentDescription = track.title,
                                            contentScale = ContentScale.Crop,
                                            onError = { onArtworkError() },
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(washColor),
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
                                    if (portraitExtras.settings.animatedArtwork &&
                                        portraitExtras.currentCanvas != null &&
                                        !videoState.videoModeEnabled &&
                                        !videoState.videoLoading &&
                                        !panelOpen
                                    ) {
                                        CanvasVideoSurface(
                                            media = portraitExtras.currentCanvas,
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
                                MarqueeText(
                                    text = track.title,
                                    style = MaterialTheme.typography.headlineSmall.copy(
                                        fontSize = 21.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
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
                            CircleGlyph(
                                icon = if (isLiked) SonataIcons.StarFilled else SonataIcons.Star,
                                contentDescription = LocalSonataStrings.current.favorite,
                                active = isLiked,
                                tint = if (isLiked) nowPlayingAccent() else Color.White,
                                useLiquidGlass = true,
                                onClick = onToggleStar,
                            )
                            Spacer(Modifier.width(10.dp))
                            CircleGlyph(
                                icon = SonataIcons.MoreHoriz,
                                contentDescription = LocalSonataStrings.current.options,
                                tint = Color.White,
                                useLiquidGlass = true,
                                onClick = onOpenSettings,
                            )
                            if (lyricsState.showLyrics && !showQueue) {
                                Spacer(Modifier.width(8.dp))
                                LyricsProviderHeaderButton(
                                    lyricsState = lyricsState,
                                    onClick = onOpenLyricsProviderPicker,
                                    compact = true,
                                )
                            }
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
                clockMs = smoothClockMs,
                clock = clock,
                onClick = onOpenLyrics,
            )
            Spacer(Modifier.height(8.dp))
        } else {
            Spacer(Modifier.height(8.dp))
        }

        AnimatedVisibility(
            visible = !lyricsState.showLyrics || lyricsControlsVisible || isSelectingLyricsToShare,
            enter = fadeIn(SonataMotion.standardSpec(LocalReduceAnimation.current)) +
                expandVertically(SonataMotion.standardSpec(LocalReduceAnimation.current)),
            exit = fadeOut(SonataMotion.standardSpec(LocalReduceAnimation.current)) +
                shrinkVertically(SonataMotion.standardSpec(LocalReduceAnimation.current)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                NowPlayingScrubberAndTransportBlock(
                    playbackState = playbackState,
                    showLyrics = lyricsState.showLyrics,
                    clock = clock,
                    showQueue = showQueue,
                    includeActions = false,
                    transportTopGap = if (panelOpen) 12.dp else portraitTopGap,
                    transportBottomGap = if (panelOpen) 10.dp else portraitBottomGap,
                    onScrubbingChanged = onScrubbingChanged,
                    onSeekFraction = onSeekFraction,
                    onPrevious = onPrevious,
                    onTogglePlayPause = onTogglePlayPause,
                    onNext = onNext,
                    onToggleLyrics = onToggleLyrics,
                    onToggleQueue = onToggleQueue,
                    onToggleShuffle = onToggleShuffle,
                    onToggleRepeat = onToggleRepeat,
                    onOpenSettings = onOpenSettings,
                )
                if (!lyricsState.showLyrics) {
                    val portraitBottomExtras = LocalNowPlayingExtras.current
                    Spacer(Modifier.height(6.dp))
                    NowPlayingCleanBottomBar(
                        showLyrics = lyricsState.showLyrics,
                        showQueue = showQueue,
                        userDisplayName = portraitBottomExtras.settings.userDisplayName,
                        compact = panelOpen,
                        onToggleLyrics = onToggleLyrics,
                        onOpenAudioOutput = onOpenAudioOutput,
                        onToggleQueue = onToggleQueue,
                    )
                    Spacer(Modifier.height(6.dp))
                } else {
                    Spacer(Modifier.height(10.dp))
                }
            }
        }
    }
}

internal sealed interface ChangelogEntry {
    data class Heading(val title: String) : ChangelogEntry
    data class Bullet(val lead: String?, val body: String) : ChangelogEntry
    data class Note(val text: String) : ChangelogEntry
}

internal val MarkdownLinkRegex = Regex("""\[([^\]]+)]\([^)]+\)""")
internal val MarkdownInlineNoiseRegex = Regex("""(\*\*\*|\*\*|__|~~|`)""")
internal val MarkdownItalicRegex = Regex("""(?<!\w)\*([^*]+)\*(?!\w)""")
internal val MarkdownRuleRegex = Regex("""^[-*_]{3,}$""")

internal fun cleanChangelogMarkdown(raw: String): String = raw
    .replace(MarkdownLinkRegex, "$1")
    .replace(MarkdownInlineNoiseRegex, "")
    .replace(MarkdownItalicRegex, "$1")
    .replace(Regex("""\s+"""), " ")
    .trim()

internal fun parseChangelogEntries(raw: String): List<ChangelogEntry> {
    if (raw.isBlank()) return emptyList()
    val result = mutableListOf<ChangelogEntry>()
    for (rawLine in raw.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || MarkdownRuleRegex.matches(trimmed)) continue
        when {
            trimmed.startsWith("#") -> {
                val heading = cleanChangelogMarkdown(trimmed.trimStart('#').trim())
                if (heading.isNotBlank()) result += ChangelogEntry.Heading(heading)
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ") -> {
                val cleaned = cleanChangelogMarkdown(trimmed.drop(2))
                if (cleaned.isBlank()) continue
                val splitIdx = cleaned.indexOf(": ").takeIf { it in 2..42 }
                    ?: cleaned.indexOf(" — ").takeIf { it in 2..42 }
                    ?: cleaned.indexOf(" - ").takeIf { it in 2..42 }
                if (splitIdx != null) {
                    val lead = cleaned.substring(0, splitIdx).trim()
                    val sepLen = if (cleaned.startsWith(": ", splitIdx)) 2 else 3
                    val body = cleaned.substring(splitIdx + sepLen).trim()
                    result += ChangelogEntry.Bullet(lead = lead, body = body)
                } else {
                    result += ChangelogEntry.Bullet(lead = null, body = cleaned)
                }
            }
            else -> {
                val cleaned = cleanChangelogMarkdown(trimmed)
                if (cleaned.isNotBlank()) result += ChangelogEntry.Note(cleaned)
            }
        }
    }
    return result
}

@Composable
internal fun UpdateAvailableDialog(
    info: AndroidUpdateInfo,
    downloading: Boolean,
    progress: Float?,
    detail: String,
    error: String?,
    hasDownloadedApk: Boolean,
    onDownloadOrInstall: () -> Unit,
    onCancelDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    NowPlayingUpdateDialog(
        info = info,
        downloading = downloading,
        progress = progress,
        detail = detail,
        error = error,
        hasDownloadedApk = hasDownloadedApk,
        onDownloadOrInstall = onDownloadOrInstall,
        onCancelDownload = onCancelDownload,
        onDismiss = onDismiss,
    )
}

internal fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return "$mins:${secs.toString().padStart(2, '0')}"
}

internal fun shareYouTubeMusicUrl(
    context: android.content.Context,
    url: String,
    title: String,
    chooserFallback: String = "",
) {
    val cleanUrl = url.trim()
    if (cleanUrl.isBlank()) return
    dev.sonata.android.data.runCatchingUnit { context.startActivity(musicShareChooser(cleanUrl, title, chooserFallback)) }
}

private fun musicShareChooser(url: String, title: String, chooserFallback: String = ""): Intent {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, url)
        if (title.isNotBlank()) {
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TITLE, title)
        }
    }
    return Intent.createChooser(sendIntent, title.ifBlank { chooserFallback.ifBlank { url } })
}

internal fun encodeUrlQuery(value: String): String =
    java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

internal fun buildShareUrlForTrack(trackId: String, title: String, artist: String): String {
    val cleanId = trackId.trim()
    val details = listOf(title, artist).filter { it.isNotBlank() }
    return when {
        cleanId.startsWith("deezer:track:") ->
            "https://www.deezer.com/track/${cleanId.removePrefix("deezer:track:")}"
        cleanId.startsWith("tidal:track:") ->
            "https://listen.tidal.com/track/${cleanId.removePrefix("tidal:track:")}"
        cleanId.startsWith("qobuz:track:") ->
            "https://play.qobuz.com/track/${cleanId.removePrefix("qobuz:track:")}"
        cleanId.matches(Regex("[a-zA-Z0-9_-]{11}")) ->
            "https://music.youtube.com/watch?v=$cleanId"
        else -> {
            val query = encodeUrlQuery(details.joinToString(" "))
            "https://music.youtube.com/search?q=$query"
        }
    }
}

internal fun trackShareChooser(trackId: String, title: String, artist: String): Intent {
    val details = listOf(title, artist).filter { it.isNotBlank() }
    return musicShareChooser(buildShareUrlForTrack(trackId, title, artist), details.joinToString(" — "))
}

internal fun buildShareUrlForCollection(browseId: String, title: String): String {
    val cleanId = browseId.trim()
    return when {
        cleanId.startsWith("deezer:album:") ->
            "https://www.deezer.com/album/${cleanId.removePrefix("deezer:album:")}"
        cleanId.startsWith("deezer:playlist:") ->
            "https://www.deezer.com/playlist/${cleanId.removePrefix("deezer:playlist:")}"
        cleanId.startsWith("deezer:artist:") ->
            "https://www.deezer.com/artist/${cleanId.removePrefix("deezer:artist:")}"
        cleanId.startsWith("tidal:album:") ->
            "https://listen.tidal.com/album/${cleanId.removePrefix("tidal:album:")}"
        cleanId.startsWith("tidal:playlist:") ->
            "https://listen.tidal.com/playlist/${cleanId.removePrefix("tidal:playlist:")}"
        cleanId.startsWith("tidal:artist:") ->
            "https://listen.tidal.com/artist/${cleanId.removePrefix("tidal:artist:")}"
        cleanId.startsWith("qobuz:album:") ->
            "https://play.qobuz.com/album/${cleanId.removePrefix("qobuz:album:")}"
        cleanId.startsWith("qobuz:playlist:") ->
            "https://play.qobuz.com/playlist/${cleanId.removePrefix("qobuz:playlist:")}"
        cleanId.startsWith("qobuz:artist:") ->
            "https://play.qobuz.com/artist/${cleanId.removePrefix("qobuz:artist:")}"
        cleanId.startsWith("VL") -> "https://music.youtube.com/playlist?list=${cleanId.removePrefix("VL")}"
        cleanId.startsWith("PL") || cleanId.startsWith("OLAK") || cleanId.startsWith("RD") ->
            "https://music.youtube.com/playlist?list=$cleanId"
        cleanId.startsWith("MPRE") -> "https://music.youtube.com/browse/$cleanId"
        cleanId.startsWith("UC") -> "https://music.youtube.com/channel/$cleanId"
        else -> "https://music.youtube.com/search?q=${encodeUrlQuery(title)}"
    }
}

