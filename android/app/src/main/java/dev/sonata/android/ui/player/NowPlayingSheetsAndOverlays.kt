/*
 * Now Playing lyrics panel, queue panel, modal/dialog overlays, and update changelog dialog.
 */
package dev.sonata.android.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.Player
import coil3.compose.AsyncImage
import dev.sonata.android.ChangelogEntry
import dev.sonata.android.LocalNowPlayingExtras
import dev.sonata.android.Pill50Shape
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.R
import dev.sonata.android.Shape10
import dev.sonata.android.Shape7
import dev.sonata.android.SquirclePillShape
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.VideoModeUiState
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.LyricFontRepository
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.rememberResolvedLyricFontFamily
import dev.sonata.android.parseChangelogEntries
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.lyrics.EnhancedLyricsPanel
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.ui.theme.LocalLunariaColors
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidUpdateInfo
import kotlin.math.roundToInt

@Composable
internal fun NowPlayingLyricsPanel(
    lyrics: List<AndroidLyricLine>,
    lyricsLoading: Boolean,
    clockMs: State<Long>,
    clock: PlaybackClockState,
    onSeekTo: (Long) -> Unit,
    fontFamily: FontFamily = FontFamily.Default,
    onOpenSourceInfo: (() -> Unit)? = null,
    onLongPressLine: ((Int) -> Unit)? = null,
) {
    val extras = LocalNowPlayingExtras.current
    EnhancedLyricsPanel(
        trackId = extras.trackId,
        lyrics = lyrics,
        lyricsLoading = lyricsLoading,
        clockMs = clockMs,
        clock = clock,
        lyricsBlurEnabled = extras.settings.lyricsBlurEnabled,
        translationEnabled = extras.settings.lyricsTranslationEnabled,
        translationLang = extras.settings.lyricsTranslationLang,
        romanizationEnabled = extras.settings.lyricsRomanizationEnabled,
        offsetMs = extras.settings.lyricsOffsetMs + extras.trackLyricOffsetMs,
        sourceLabel = extras.activeLyricsSource,
        onToggleTranslation = extras.onToggleLyricsTranslation,
        onToggleRomanization = extras.onToggleLyricsRomanization,
        onStepOffsetMs = extras.onStepLyricOffsetMs,
        onSeekTo = onSeekTo,
        fontFamily = fontFamily,
        onOpenSourceInfo = onOpenSourceInfo,
        onLongPressLine = onLongPressLine,
        modifier = Modifier.fillMaxSize(),
    )
}

/**
 * Clean 3-icon bottom bar `[Lyrics | Audio Output (broadcast waves) | Queue]` with soft luminous
 * active glow and centered `"<DisplayName>’s Phone"` / connected device label below.
 */
@Composable
internal fun NowPlayingCleanBottomBar(
    showLyrics: Boolean,
    showQueue: Boolean,
    connectDeviceName: String?,
    userDisplayName: String,
    compact: Boolean = false,
    activeAccentColor: Color = Color.White,
    onToggleLyrics: () -> Unit,
    onOpenAudioOutput: () -> Unit,
    onToggleQueue: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val remoteConnected = !connectDeviceName.isNullOrBlank()
    val deviceLabel = remember(connectDeviceName, userDisplayName, strings) {
        when {
            !connectDeviceName.isNullOrBlank() -> connectDeviceName
            userDisplayName.isNotBlank() -> strings.audioOutput.usersPhone(userDisplayName.trim())
            else -> strings.audioOutput.thisPhoneFallback
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlowActionTile(
                active = showLyrics,
                activeGlowColor = activeAccentColor,
                onClick = onToggleLyrics,
            ) {
                Icon(
                    imageVector = SonataIcons.LyricsQuote,
                    contentDescription = strings.lyrics,
                    tint = if (showLyrics) activeAccentColor else Color.White.copy(alpha = 0.78f),
                    modifier = Modifier.size(24.dp),
                )
            }

            GlowActionTile(
                active = remoteConnected,
                activeGlowColor = Color(0xFF34C759),
                onClick = onOpenAudioOutput,
            ) {
                Icon(
                    imageVector = AudioOutputBroadcastWavesIcon,
                    contentDescription = strings.audioOutput.title,
                    tint = if (remoteConnected) Color(0xFF34C759) else Color.White.copy(alpha = 0.84f),
                    modifier = Modifier.size(24.dp),
                )
            }

            GlowActionTile(
                active = showQueue,
                activeGlowColor = activeAccentColor,
                onClick = onToggleQueue,
            ) {
                Icon(
                    imageVector = SonataIcons.Queue,
                    contentDescription = strings.queue,
                    tint = if (showQueue) activeAccentColor else Color.White.copy(alpha = 0.78f),
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        Spacer(Modifier.height(if (compact) 2.dp else 4.dp))

        Text(
            text = deviceLabel,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = if (remoteConnected) Color(0xFF34C759).copy(alpha = 0.92f) else Color.White.copy(alpha = 0.62f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onOpenAudioOutput)
                .padding(horizontal = 10.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun GlowActionTile(
    active: Boolean,
    activeGlowColor: Color = Color.White,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .then(
                if (active) {
                    Modifier.drawBehind {
                        val glowRadius = size.maxDimension * 0.9f
                        drawCircle(
                            brush = Brush.radialGradient(
                                0f to activeGlowColor.copy(alpha = 0.28f),
                                0.55f to activeGlowColor.copy(alpha = 0.14f),
                                1f to Color.Transparent,
                                center = center,
                                radius = glowRadius,
                            ),
                            radius = glowRadius,
                        )
                    }
                } else {
                    Modifier
                },
            )
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

private val AudioOutputBroadcastWavesIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "AudioOutputBroadcastWaves",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(6.3f, 16.5f)
            arcTo(7.5f, 7.5f, 0f, false, true, 6.3f, 5.5f)
            moveTo(17.7f, 5.5f)
            arcTo(7.5f, 7.5f, 0f, false, true, 17.7f, 16.5f)
            moveTo(8.9f, 14f)
            arcTo(4.2f, 4.2f, 0f, false, true, 8.9f, 8f)
            moveTo(15.1f, 8f)
            arcTo(4.2f, 4.2f, 0f, false, true, 15.1f, 14f)
            moveTo(12f, 13.5f)
            lineTo(7.5f, 20f)
            lineTo(16.5f, 20f)
            close()
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(12f, 9.6f)
            arcToRelative(1.4f, 1.4f, 0f, true, true, -0.01f, 0f)
            close()
        }
    }.build()
}

@Composable
internal fun NowPlayingQueuePanel(
    queue: List<AndroidTrack>,
    queueIndex: Int,
    isPlaying: Boolean,
    shuffleEnabled: Boolean = false,
    repeatMode: Int = Player.REPEAT_MODE_OFF,
    autoplayEnabled: Boolean = false,
    onToggleShuffle: () -> Unit = {},
    onToggleRepeat: () -> Unit = {},
    onToggleAutoplay: () -> Unit = {},
    onSelectIndex: (Int) -> Unit,
) {
    val strings = LocalSonataStrings.current
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(key = "queue_header", contentType = "queue_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = strings.upNext,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White,
                )
                Row(
                    modifier = Modifier
                        .clip(SquirclePillShape())
                        .background(Color.White.copy(alpha = 0.14f))
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onToggleShuffle, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = SonataIcons.Shuffle,
                            contentDescription = strings.shuffle,
                            tint = if (shuffleEnabled) Color.White else Color.White.copy(alpha = 0.50f),
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    IconButton(onClick = onToggleRepeat, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = if (repeatMode == Player.REPEAT_MODE_ONE) SonataIcons.RepeatOne else SonataIcons.Repeat,
                            contentDescription = strings.repeatAll,
                            tint = if (repeatMode != Player.REPEAT_MODE_OFF) Color.White else Color.White.copy(alpha = 0.50f),
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    IconButton(onClick = onToggleAutoplay, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = SonataIcons.Infinity,
                            contentDescription = strings.autoplay,
                            tint = if (autoplayEnabled) Color.White else Color.White.copy(alpha = 0.50f),
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }
        }
        itemsIndexed(
            items = queue,
            key = { idx, t -> "q_${t.id}_$idx" },
            contentType = { _, _ -> "queue_track" },
        ) { idx, item ->
            val isCurrent = idx == queueIndex
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(Shape10)
                    .background(if (isCurrent) Color.White.copy(alpha = 0.14f) else Color.Transparent)
                    .clickable { onSelectIndex(idx) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(Shape7)
                        .background(Color.White.copy(alpha = 0.1f)),
                    contentAlignment = Alignment.Center,
                ) {
                    val thumb = remember(item.thumbnailUrl) { item.thumbnailUrl.artworkAt(ROW_ART_PX) }
                    val thumbRequest = rememberArtworkRequest(thumb, ROW_ART_PX, ROW_ART_PX)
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
                            tint = Color.White.copy(alpha = 0.6f),
                        )
                    }
                    if (isCurrent) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isPlaying) SonataIcons.GraphicEq else SonataIcons.Pause,
                                contentDescription = null,
                                tint = sonataThemeAccent(),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 15.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                        ),
                        color = if (isCurrent) sonataThemeAccent() else Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = item.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.65f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun NowPlayingOverlays(
    track: AndroidTrack,
    playbackState: PlaybackUiState,
    videoState: VideoModeUiState,
    settings: SonataSettingsState,
    clock: PlaybackClockState,
    isLiked: Boolean,
    isTrackDownloaded: Boolean,
    activeTrackDownload: ActiveDownload?,
    sleepTimerRemaining: Int?,
    trackLyricOffsetMs: Long,
    audioPipelineSummary: String?,
    connectDeviceName: String? = null,
    nowPlayingBackdrop: LayerBackdrop,
    showPlayerOptions: Boolean,
    showVideoWarningDialog: Boolean,
    showVideoQualityDialog: Boolean,
    onDismissOptions: () -> Unit,
    onOpenConnectDevices: () -> Unit = {},
    onToggleStar: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onShareInApp: () -> Unit,
    onOpenAudioControls: () -> Unit,
    onOpenAudioPipeline: () -> Unit,
    onDownloadTrack: () -> Unit,
    onRemoveDownload: () -> Unit = {},
    onOpenSleepTimer: () -> Unit,
    onStepLyricOffsetMs: (Long) -> Unit,
    onResetLyricOffsetMs: () -> Unit,
    onToggleLyricsRomanization: () -> Unit,
    onToggleLyricsTranslation: () -> Unit,
    showLyricFontPicker: Boolean = false,
    onOpenLyricsFontPicker: () -> Unit = {},
    onDismissLyricsFontPicker: () -> Unit = {},
    onSelectLyricFont: (String) -> Unit = {},
    lyricPreviewLines: List<String> = emptyList(),
    onStartRadio: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onOpenAlbum: () -> Unit,
    onOpenArtist: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSeekFraction: (Float) -> Unit,
    onOpenVideoQualityDialog: () -> Unit,
    onDismissVideoQualityDialog: () -> Unit,
    onExitVideoFullscreen: () -> Unit,
    onSuppressVideoWarning: (Boolean) -> Unit,
    onConfirmVideoMode: () -> Unit,
    onDismissVideoWarning: () -> Unit,
    onSelectVideoQuality: (VideoQualityPreference, Int?) -> Unit,
) {
    val context = LocalContext.current
    val fontRepo = remember(context) { LyricFontRepository.getInstance(context) }
    val installedFonts by fontRepo.installedFonts.collectAsState()
    val strings = LocalSonataStrings.current
    val activeFontName = remember(settings.lyricFontId, installedFonts, strings) {
        when (settings.lyricFontId) {
            LyricFontRepository.FONT_ID_SYSTEM, "" -> strings.fontPicker.systemDefaultTitle
            LyricFontRepository.FONT_ID_SONATA_SANS -> strings.fontPicker.sonataSansTitle
            else -> installedFonts.firstOrNull { it.id == settings.lyricFontId }?.displayName
                ?: strings.fontPicker.systemDefaultTitle
        }
    }
    // Now Playing `⋯` Options floating Liquid Glass menu (sibling OUTSIDE nowPlayingBackdrop — zero RenderNode cycle)
    NowPlayingOptionsMenu(
        visible = showPlayerOptions,
        track = track,
        isLiked = isLiked,
        isDownloaded = isTrackDownloaded,
        activeDownload = activeTrackDownload,
        sleepTimerRemainingMinutes = sleepTimerRemaining,
        lyricOffsetMs = trackLyricOffsetMs,
        romanizationEnabled = settings.lyricsRomanizationEnabled,
        translationEnabled = settings.lyricsTranslationEnabled,
        pipelineSummary = audioPipelineSummary,
        connectDeviceName = connectDeviceName,
        activeLyricFontName = activeFontName,
        appLanguage = settings.appLanguage,
        backdrop = nowPlayingBackdrop,
        onDismiss = onDismissOptions,
        onOpenConnectDevices = onOpenConnectDevices,
        onToggleLike = onToggleStar,
        onAddToPlaylist = onAddToPlaylist,
        onShareInApp = onShareInApp,
        onOpenAudioControls = onOpenAudioControls,
        onOpenAudioPipeline = onOpenAudioPipeline,
        onDownloadTrack = onDownloadTrack,
        onRemoveDownload = onRemoveDownload,
        onOpenSleepTimer = onOpenSleepTimer,
        onStepLyricOffsetMs = onStepLyricOffsetMs,
        onResetLyricOffset = onResetLyricOffsetMs,
        onToggleRomanization = onToggleLyricsRomanization,
        onToggleTranslation = onToggleLyricsTranslation,
        onOpenLyricsFontPicker = onOpenLyricsFontPicker,
        onStartRadio = onStartRadio,
        onPlayNext = onPlayNext,
        onAddToQueue = onAddToQueue,
        onOpenAlbum = onOpenAlbum,
        onOpenArtist = onOpenArtist,
    )

    if (showLyricFontPicker) {
        LyricFontPickerSheet(
            selectedFontId = settings.lyricFontId,
            previewLines = lyricPreviewLines,
            onSelectFont = onSelectLyricFont,
            onDismiss = onDismissLyricsFontPicker,
        )
    }

    if (videoState.videoModeEnabled && videoState.videoFullscreen) {
        FullscreenMusicVideoOverlay(
            track = track,
            isPlaying = playbackState.isPlaying,
            isBuffering = playbackState.isBuffering || videoState.videoLoading,
            hasNext = playbackState.hasNext,
            hasPrevious = playbackState.hasPrevious(clock.positionMs),
            clock = clock,
            qualityLabel = videoState.activeVideoQualityLabel,
            suspendAutoHide = showVideoQualityDialog,
            onTogglePlayPause = onTogglePlayPause,
            onNext = onNext,
            onPrevious = onPrevious,
            onSeekTo = onSeekTo,
            onSeekFraction = onSeekFraction,
            onOpenQualityPicker = onOpenVideoQualityDialog,
            onExitFullscreen = onExitVideoFullscreen,
        )
    }

    if (showVideoWarningDialog) {
        VideoAudioQualityWarningDialog(
            onConfirm = { dontShowAgain ->
                if (dontShowAgain) {
                    onSuppressVideoWarning(true)
                }
                onDismissVideoWarning()
                onConfirmVideoMode()
            },
            onDismiss = onDismissVideoWarning,
        )
    }

    if (showVideoQualityDialog) {
        VideoQualityPickerDialog(
            qualities = videoState.availableVideoQualities,
            selectedPreference = settings.videoQuality,
            activeHeight = videoState.activeVideoQualityHeight,
            onSelect = onSelectVideoQuality,
            onDismiss = onDismissVideoQualityDialog,
        )
    }
}

@Composable
internal fun NowPlayingUpdateDialog(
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
    val changelogEntries = remember(info.releaseNotes) {
        parseChangelogEntries(info.releaseNotes)
    }
    val strings = LocalSonataStrings.current
    val themeAccent = sonataThemeAccent()
    val dialogSurface = MaterialTheme.colorScheme.surface
    val dialogInk = MaterialTheme.colorScheme.onSurface
    val dialogMuted = MaterialTheme.colorScheme.onSurfaceVariant
    val dialogBorder = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    Dialog(
        onDismissRequest = { if (!downloading) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !downloading,
            dismissOnClickOutside = !downloading,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(dialogSurface)
                .border(1.dp, dialogBorder, RoundedCornerShape(24.dp))
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(themeAccent.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_sonata_moon),
                        contentDescription = null,
                        tint = themeAccent,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = strings.updateAvailable,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = dialogInk,
                    )
                    Text(
                        text = "v${info.currentVersion}  →  v${info.latestVersion}",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = themeAccent,
                    )
                }
            }

            if (changelogEntries.isNotEmpty() && !downloading) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    changelogEntries.forEachIndexed { idx, entry ->
                        when (entry) {
                            is ChangelogEntry.Heading -> {
                                if (idx > 0) Spacer(Modifier.height(4.dp))
                                Text(
                                    text = entry.title.uppercase(),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.8.sp,
                                    ),
                                    color = themeAccent,
                                )
                            }
                            is ChangelogEntry.Bullet -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Text(
                                        text = "•",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = themeAccent,
                                    )
                                    val formatted = buildAnnotatedString {
                                        if (!entry.lead.isNullOrBlank()) {
                                            pushStyle(
                                                SpanStyle(
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = dialogInk,
                                                ),
                                            )
                                            append(entry.lead)
                                            pop()
                                            if (entry.body.isNotBlank()) {
                                                append(" — ")
                                            }
                                        }
                                        pushStyle(
                                            SpanStyle(
                                                color = dialogMuted,
                                            ),
                                        )
                                        append(entry.body)
                                        pop()
                                    }
                                    Text(
                                        text = formatted,
                                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            is ChangelogEntry.Note -> {
                                Text(
                                    text = entry.text,
                                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                                    color = dialogMuted,
                                )
                            }
                        }
                    }
                }
            }

            if (downloading) {
                val themeTokens = LocalLunariaColors.current
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(Pill50Shape),
                            color = themeTokens.petalLavender,
                            trackColor = themeTokens.onSurfacePrimary.copy(alpha = 0.14f),
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(Pill50Shape),
                            color = themeTokens.petalLavender,
                            trackColor = themeTokens.onSurfacePrimary.copy(alpha = 0.14f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = detail.ifBlank { strings.downloadingApk },
                            style = MaterialTheme.typography.labelMedium,
                            color = dialogMuted,
                        )
                        if (progress != null) {
                            Text(
                                text = "${(progress * 100f).roundToInt()}%",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = dialogInk,
                            )
                        }
                    }
                }
            } else if (detail.isNotBlank() && error == null) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = dialogMuted,
                )
            }

            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFF6B6B),
                )
            }

            val themeTokens = LocalLunariaColors.current
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(themeTokens.eclipseCard)
                        .clickable {
                            if (downloading) onCancelDownload() else onDismiss()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (downloading) strings.cancel else if (hasDownloadedApk) strings.close else strings.later,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = dialogInk,
                    )
                }
                if (!downloading) {
                    val primaryBtnInk = if (themeTokens.petalLavender.luminance() > 0.55f) Color.Black else Color.White
                    Box(
                        modifier = Modifier
                            .weight(1.35f)
                            .height(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(themeTokens.petalLavender)
                            .clickable(onClick = onDownloadOrInstall),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (hasDownloadedApk) strings.installNow else strings.downloadNow,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                            color = primaryBtnInk,
                        )
                    }
                }
            }
        }
    }
}
