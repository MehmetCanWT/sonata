/*
 * Crimson Reliquary Detail, Artist, and Now Playing screens.
 */
package dev.sonata.android.ui.themes.crimson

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
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.Player
import coil3.compose.AsyncImage
import dev.sonata.android.AvatarCircleContent
import dev.sonata.android.DetailShareIcon
import dev.sonata.android.LocalNowPlayingExtras
import dev.sonata.android.MixingStatusPill
import dev.sonata.android.MixingVisualState
import dev.sonata.android.NowPlayingBottomScrim
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.ReorderableDetailTrackRow
import dev.sonata.android.Shape8
import dev.sonata.android.SonataViewModel
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.LyricFontRepository
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.rememberResolvedLyricFontFamily
import dev.sonata.android.formatDurationMs
import dev.sonata.android.playback.mapMusicToVideoMs
import dev.sonata.android.playback.mapVideoToMusicMs
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.FullArtworkBlurBackdrop
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.HERO_FADE_FRACTION
import dev.sonata.android.ui.HERO_FADE_STOPS
import dev.sonata.android.ui.MarqueeText
import dev.sonata.android.ui.MeshGradientBackground
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.PLAYER_ART_PX
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.SonataShimmerHost
import dev.sonata.android.ui.ThinSlider
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.artworkMemoryCacheKey
import dev.sonata.android.ui.detailSkeleton
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.lyrics.EnhancedLyricsPanel
import dev.sonata.android.ui.lyrics.LyricShareLineItem
import dev.sonata.android.ui.lyrics.LyricShareSelectionOverlay
import dev.sonata.android.ui.lyrics.LyricShareSheet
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
import dev.sonata.android.ui.screens.ArtistLoadingSkeleton
import dev.sonata.android.ui.screens.ArtistReleaseItem
import dev.sonata.android.ui.screens.ArtistScreenData
import dev.sonata.android.ui.screens.ArtistSimilarItem
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.toMeshPalette
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.VideoModeUiState
import uniffi.sonata_android.AndroidTrack
import kotlin.math.roundToInt

@Composable
internal fun CrimsonDetailScreen(
    detailState: CollectionDetailUiState,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    isDownloading: Boolean,
    isSynced: Boolean,
    allDownloaded: Boolean,
    isPlaylistShuffleEnabled: Boolean,
    isReordering: Boolean,
    onPlayTrack: (AndroidTrack) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onPlayAll: () -> Unit,
    onTogglePlaylistShuffle: () -> Unit,
    onDownloadAll: (() -> Unit)?,
    onMoreOptions: (() -> Unit)?,
    onOpenArtist: ((String) -> Unit)?,
    onMoveTrack: ((Int, Int) -> Unit)?,
    onRemoveTrack: ((AndroidTrack) -> Unit)?,
    onExitReordering: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val artUrl = remember(detailState.collectionCoverUrl) { detailState.collectionCoverUrl.artworkAt(HEADER_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 512, 512)
    val subtitleArtist = detailState.collectionSubtitle?.takeIf {
        it.isNotBlank() &&
            detailState.collectionKindLabel != "Offline Library" &&
            detailState.collectionKindLabel != strings.offlineLibrary
    }

    SonataShimmerHost {
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = contentPadding.calculateTopPadding() + 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item(key = "crimson_detail_hero", contentType = "detail_hero") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(216.dp)
                            .clip(CrimsonHeroShape)
                            .background(tokens.eclipseCard)
                            .border(1.dp, tokens.petalLavender.copy(alpha = 0.45f), CrimsonHeroShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (artReq != null) {
                            AsyncImage(
                                model = artReq,
                                contentDescription = detailState.collectionTitle,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Icon(
                                imageVector = SonataIcons.MusicNote,
                                contentDescription = null,
                                tint = tokens.onSurfaceSecondary,
                                modifier = Modifier.size(56.dp),
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    Text(
                        text = detailState.collectionTitle.orEmpty(),
                        style = MaterialTheme.typography.headlineLarge.copy(fontFamily = FontFamily.Serif),
                        color = tokens.onSurfacePrimary,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (!detailState.collectionSubtitle.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = detailState.collectionSubtitle,
                            style = MaterialTheme.typography.titleSmall,
                            color = tokens.petalLavender,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.then(
                                if (subtitleArtist != null && onOpenArtist != null) {
                                    Modifier.clickable { onOpenArtist(subtitleArtist) }
                                } else {
                                    Modifier
                                },
                            ),
                        )
                    }

                    val meta = listOfNotNull(
                        detailState.collectionKindLabel?.takeIf { it.isNotBlank() },
                        detailState.collectionYear?.takeIf { it.isNotBlank() },
                        detailState.collectionTracks.size.takeIf { it > 0 }?.let { strings.tracksCount(it) },
                    ).joinToString("  •  ")
                    if (meta.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = tokens.onSurfaceSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(Modifier.height(16.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isPlaylistShuffleEnabled) tokens.petalLavender.copy(alpha = 0.16f) else tokens.eclipseCard,
                                )
                                .border(
                                    0.85.dp,
                                    if (isPlaylistShuffleEnabled) tokens.petalLavender.copy(alpha = 0.40f) else tokens.cardStroke,
                                    CircleShape,
                                )
                                .clickable(onClick = onTogglePlaylistShuffle),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = SonataIcons.Shuffle,
                                contentDescription = strings.shuffle,
                                tint = if (isPlaylistShuffleEnabled) tokens.petalLavender else tokens.onSurfacePrimary,
                                modifier = Modifier.size(19.dp),
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(58.dp)
                                .clip(CircleShape)
                                .background(tokens.petalLavender)
                                .clickable(onClick = onPlayAll),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = SonataIcons.Play,
                                contentDescription = strings.play,
                                tint = Color.White,
                                modifier = Modifier.size(26.dp),
                            )
                        }

                        if (onDownloadAll != null && (detailState.collectionTracks.isNotEmpty() || isSynced || isDownloading)) {
                            val downloadActive = isSynced || allDownloaded
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (downloadActive) tokens.petalLavender.copy(alpha = 0.14f) else tokens.eclipseCard,
                                    )
                                    .border(
                                        0.85.dp,
                                        if (downloadActive) tokens.petalLavender.copy(alpha = 0.34f) else tokens.cardStroke,
                                        CircleShape,
                                    )
                                    .clickable(onClick = onDownloadAll),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isDownloading) {
                                    CircularProgressIndicator(
                                        color = tokens.petalLavender,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(18.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (allDownloaded) SonataIcons.DownloadDone else SonataIcons.Download,
                                        contentDescription = strings.download,
                                        tint = if (allDownloaded) tokens.petalLavender else tokens.onSurfacePrimary,
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                            }
                        }

                        if (onMoreOptions != null) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(tokens.eclipseCard)
                                    .border(0.75.dp, tokens.cardStroke, CircleShape)
                                    .clickable(onClick = onMoreOptions),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = SonataIcons.MoreHoriz,
                                    contentDescription = strings.options,
                                    tint = tokens.onSurfacePrimary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }

                    SonataSectionDivider(modifier = Modifier.padding(vertical = 6.dp))
                }
            }

            if (isReordering && onMoveTrack != null && detailState.collectionTracks.isNotEmpty()) {
                item(key = "crimson_reorder_banner", contentType = "reorder_banner") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
                            .clip(CrimsonCardShape)
                            .background(tokens.eclipseCard)
                            .border(0.75.dp, tokens.cardStroke, CrimsonCardShape)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = SonataIcons.DragHandle,
                            contentDescription = null,
                            tint = tokens.petalLavender,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = strings.reorderHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onSurfaceSecondary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onExitReordering) {
                            Text(strings.doneReordering, color = tokens.petalLavender)
                        }
                    }
                }
            }

            if (detailState.loading && detailState.collectionTracks.isEmpty()) {
                detailSkeleton(trackRows = 8)
            } else if (detailState.collectionTracks.isEmpty() && detailState.collectionBrowseId == SonataViewModel.DISLIKED_PLAYLIST_ID) {
                item(key = "crimson_disliked_empty") {
                    Text(
                        text = strings.dislikedSongsEmpty,
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onSurfaceSecondary,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 24.dp),
                    )
                }
            } else {
                itemsIndexed(
                    items = detailState.collectionTracks,
                    key = { idx, tr -> "cd_${idx}_${tr.id}" },
                    contentType = { _, _ -> "crimson_track_row" },
                ) { idx, track ->
                    if (isReordering && onMoveTrack != null) {
                        ReorderableDetailTrackRow(
                            stableKey = "${track.id}_$idx",
                            track = track,
                            index = idx,
                            totalCount = detailState.collectionTracks.size,
                            isCurrent = track.id == activeTrackId,
                            accentColor = tokens.petalLavender,
                            primaryInk = tokens.onSurfacePrimary,
                            secondaryInk = tokens.onSurfaceSecondary,
                            dividerColor = tokens.cardStroke,
                            showDivider = idx < detailState.collectionTracks.lastIndex,
                            onMove = onMoveTrack,
                            onRemove = onRemoveTrack?.let { rm -> { rm(track) } },
                        )
                    } else {
                        CrimsonTrackRow(
                            track = track,
                            isCurrent = track.id == activeTrackId,
                            isPlaying = isPlaying,
                            indexBadge = idx + 1,
                            onClick = { onPlayTrack(track) },
                            onOptions = { bounds -> onTrackOptions(track, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                            showDivider = idx < detailState.collectionTracks.lastIndex,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CrimsonArtistScreen(
    artist: ArtistScreenData?,
    loading: Boolean,
    activeTrackId: String?,
    userAvatarUrl: String?,
    contentBottomPadding: PaddingValues,
    onBack: () -> Unit,
    onShareArtist: (ArtistScreenData) -> Unit,
    onAvatarClick: () -> Unit,
    onPlayTopSongs: (ArtistScreenData) -> Unit,
    onShuffleTopSongs: (ArtistScreenData) -> Unit,
    onToggleSubscribe: (ArtistScreenData) -> Unit,
    onOpenRelease: (ArtistReleaseItem) -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onOpenSimilarArtist: (ArtistSimilarItem) -> Unit,
    backdrop: LayerBackdrop?,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val statusTop = rememberSafeTopInset()
    val localBackdrop = backdrop ?: rememberLayerBackdrop {
        drawRect(tokens.eclipseBase)
        drawContent()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.eclipseBase),
    ) {
        if (loading && artist == null) {
            ArtistLoadingSkeleton(
                artistName = null,
                heroUrl = null,
                statusTop = statusTop,
                moodyWash = tokens.eclipseSurface,
                bottomPadding = contentBottomPadding.calculateBottomPadding(),
            )
        } else if (artist != null) {
            val heroUrl = remember(artist) {
                artist.avatarUrl?.takeIf { it.isNotBlank() }
                    ?: artist.latestRelease?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: artist.albums.firstOrNull()?.thumbnailUrl
            }
            val heroReq = rememberArtworkRequest(heroUrl.artworkAt(HEADER_ART_PX), 720, 720)
            val topQueue = remember(artist.topSongs) { artist.topSongs.map { it.track } }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(localBackdrop),
                contentPadding = PaddingValues(bottom = contentBottomPadding.calculateBottomPadding() + 20.dp),
            ) {
                item(key = "ca_hero") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(340.dp),
                    ) {
                        if (heroReq != null) {
                            AsyncImage(
                                model = heroReq,
                                contentDescription = artist.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        0f to tokens.eclipseBase.copy(alpha = 0.20f),
                                        0.55f to tokens.eclipseBase.copy(alpha = 0.65f),
                                        1f to tokens.eclipseBase,
                                    ),
                                ),
                        )
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = artist.name,
                                style = MaterialTheme.typography.displayLarge.copy(fontFamily = FontFamily.Serif),
                                color = tokens.onSurfacePrimary,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val statsLine = listOfNotNull(artist.monthlyListeners, artist.subscriberText)
                                .filter { it.isNotBlank() }
                                .joinToString("  •  ")
                            if (statsLine.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = statsLine,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = tokens.onSurfaceSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(14.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(tokens.eclipseCard)
                                        .border(0.75.dp, tokens.cardStroke, CircleShape)
                                        .clickable { onShuffleTopSongs(artist) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Shuffle,
                                        contentDescription = strings.shuffle,
                                        tint = tokens.onSurfacePrimary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(66.dp)
                                        .clip(CircleShape)
                                        .background(tokens.petalLavender)
                                        .clickable { onPlayTopSongs(artist) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Play,
                                        contentDescription = strings.play,
                                        tint = Color.White,
                                        modifier = Modifier.size(28.dp),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (artist.isSubscribed) tokens.petalLavender.copy(alpha = 0.16f) else tokens.eclipseCard,
                                        )
                                        .border(
                                            0.85.dp,
                                            if (artist.isSubscribed) tokens.petalLavender.copy(alpha = 0.40f) else tokens.cardStroke,
                                            CircleShape,
                                        )
                                        .clickable { onToggleSubscribe(artist) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = if (artist.isSubscribed) SonataIcons.Check else SonataIcons.Add,
                                        contentDescription = if (artist.isSubscribed) strings.subscribed else strings.subscribe,
                                        tint = if (artist.isSubscribed) tokens.petalLavender else tokens.onSurfacePrimary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                    SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                }

                artist.latestRelease?.let { latest ->
                    item(key = "ca_latest") {
                        CrimsonSectionHeader(title = strings.latestRelease)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
                                .clip(CrimsonHeroShape)
                                .background(tokens.eclipseCard)
                                .border(0.85.dp, tokens.cardStroke, CrimsonHeroShape)
                                .clickable { onOpenRelease(latest) }
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val req = rememberArtworkRequest(latest.thumbnailUrl.artworkAt(CARD_ART_PX), 240, 240)
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(tokens.eclipseSurface),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (req != null) {
                                    AsyncImage(
                                        model = req,
                                        contentDescription = latest.title,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = latest.title,
                                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Serif),
                                    color = tokens.onSurfacePrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = listOfNotNull(latest.kindLabel, latest.year).joinToString("  •  "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.onSurfaceSecondary,
                                )
                            }
                            Icon(
                                imageVector = SonataIcons.ChevronRight,
                                contentDescription = null,
                                tint = tokens.petalLavender,
                            )
                        }
                    }
                }

                if (artist.topSongs.isNotEmpty()) {
                    item(key = "ca_top_hdr") {
                        CrimsonSectionHeader(title = strings.topSongs)
                    }
                    itemsIndexed(
                        items = artist.topSongs.take(10),
                        key = { idx, item -> "ca_song_${idx}_${item.track.id}" },
                    ) { idx, item ->
                        CrimsonTrackRow(
                            track = item.track,
                            isCurrent = item.track.id == activeTrackId,
                            isPlaying = item.track.id == activeTrackId,
                            indexBadge = idx + 1,
                            onClick = { onPlayTrack(item.track, topQueue) },
                            onOptions = { bounds -> onTrackOptions(item.track, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(item.track, idx + 1, bounds) },
                            showDivider = idx < artist.topSongs.take(10).lastIndex,
                        )
                    }
                }

                if (artist.albums.isNotEmpty() || artist.singles.isNotEmpty()) {
                    val releases = artist.albums + artist.singles
                    item(key = "ca_rel_hdr") {
                        SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                        CrimsonSectionHeader(title = strings.albums)
                    }
                    item(key = "ca_rel_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(releases, key = { "ca_r_${it.id}_${it.title}" }) { rel ->
                                CrimsonGalleryCard(
                                    title = rel.title,
                                    subtitle = rel.year ?: rel.subtitle,
                                    artworkUrl = rel.thumbnailUrl,
                                    onClick = { onOpenRelease(rel) },
                                    onLongClick = null,
                                )
                            }
                        }
                    }
                }

                if (artist.similarArtists.isNotEmpty()) {
                    item(key = "ca_sim_hdr") {
                        Spacer(Modifier.height(8.dp))
                        CrimsonSectionHeader(title = strings.similarArtists)
                    }
                    item(key = "ca_sim_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            items(artist.similarArtists, key = { "ca_s_${it.id}_${it.name}" }) { sim ->
                                val req = rememberArtworkRequest(sim.thumbnailUrl.artworkAt(CARD_ART_PX), 200, 200)
                                Column(
                                    modifier = Modifier
                                        .width(88.dp)
                                        .clickable { onOpenSimilarArtist(sim) },
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(80.dp)
                                            .clip(CircleShape)
                                            .background(tokens.eclipseCard)
                                            .border(0.85.dp, tokens.cardStroke, CircleShape),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (req != null) {
                                            AsyncImage(
                                                model = req,
                                                contentDescription = sim.name,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                    }
                                    Text(
                                        text = sim.name,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = tokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                if (!artist.aboutBio.isNullOrBlank()) {
                    item(key = "ca_about") {
                        Spacer(Modifier.height(10.dp))
                        CrimsonSectionHeader(title = strings.aboutArtist)
                        Text(
                            text = artist.aboutBio,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onSurfaceSecondary,
                            modifier = Modifier
                                .padding(horizontal = PAGE_GUTTER)
                                .clip(CrimsonCardShape)
                                .background(tokens.eclipseCard)
                                .border(0.75.dp, tokens.cardStroke, CrimsonCardShape)
                                .padding(14.dp),
                        )
                    }
                }
            }
        }

        // Floating sibling top chrome outside artist backdrop
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = statusTop + 6.dp, start = PAGE_GUTTER, end = PAGE_GUTTER),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface.copy(alpha = 0.90f))
                    .clip(CircleShape)
                    .border(0.75.dp, tokens.cardStroke, CircleShape)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.ChevronLeft,
                    contentDescription = strings.back,
                    tint = tokens.onSurfacePrimary,
                    modifier = Modifier.size(20.dp),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (artist != null) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface.copy(alpha = 0.90f))
                            .clip(CircleShape)
                            .border(0.75.dp, tokens.cardStroke, CircleShape)
                            .clickable { onShareArtist(artist) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = DetailShareIcon,
                            contentDescription = strings.share,
                            tint = tokens.onSurfacePrimary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                AvatarCircleContent(
                    profile = userAvatarUrl?.let {
                        uniffi.sonata_android.AndroidAccountProfile(name = "", email = null, handle = null, avatarUrl = it)
                    },
                    signedIn = !userAvatarUrl.isNullOrBlank(),
                    size = 40.dp,
                    onClick = onAvatarClick,
                )
            }
        }
    }
}

@Composable
internal fun CrimsonNowPlayingScreen(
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
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val extras = LocalNowPlayingExtras.current
    val context = LocalContext.current
    val viewModelStoreOwner = LocalViewModelStoreOwner.current
    val sharedVm: SonataViewModel? = viewModelStoreOwner?.let { viewModel(viewModelStoreOwner = it) }
    val resolvedOnSelectLyricFont: (String) -> Unit = onSelectLyricFont ?: { fontId ->
        sharedVm?.updateSettings { it.copy(lyricFontId = fontId) }
    }
    val resolvedOnStatusMessage: (String) -> Unit = onStatusMessage ?: { msg ->
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    var showQueue by remember { mutableStateOf(false) }
    var showPlayerOptions by remember { mutableStateOf(false) }
    var showLyricFontPicker by remember { mutableStateOf(false) }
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

    val lyricFontFamily = rememberResolvedLyricFontFamily(settings.lyricFontId)
    val lyricTypeface = remember(settings.lyricFontId, context) {
        LyricFontRepository.getInstance(context).resolveTypeface(settings.lyricFontId)
    }
    val lyricPreviewLines = remember(lyricsState.lyrics) {
        lyricsState.lyrics.take(3).map { it.text.trim() }.filter { it.isNotEmpty() }
    }

    if (showLyricFontPicker) BackHandler { showLyricFontPicker = false }
    if (selectedShareLines.isNotEmpty()) BackHandler { selectedShareLines = emptyList() }
    if (isSelectingLyricsToShare) BackHandler { isSelectingLyricsToShare = false }
    if (showQueue && !showPlayerOptions) BackHandler { showQueue = false }
    if (lyricsState.showLyrics && !showQueue && !isSelectingLyricsToShare && selectedShareLines.isEmpty() && !showLyricFontPicker && !showPlayerOptions) {
        BackHandler { onToggleLyrics() }
    }
    if (showPlayerOptions) BackHandler { showPlayerOptions = false }

    val panelOpen = lyricsState.showLyrics || showQueue
    val palette = rememberArtworkPalette(artworkUrl = track.thumbnailUrl, dark = true, artPx = CARD_ART_PX)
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
    DisposableEffect(settings.hideStatusBarInPlayer, videoState.videoModeEnabled, playerView) {
        val window = (playerView.context as? android.app.Activity)?.window
        val insets = window?.let { WindowCompat.getInsetsController(it, playerView) }
        if (settings.hideStatusBarInPlayer) {
            insets?.hide(WindowInsetsCompat.Type.statusBars())
        }
        if (videoState.videoModeEnabled) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            if (settings.hideStatusBarInPlayer) {
                insets?.show(WindowInsetsCompat.Type.statusBars())
            }
            if (videoState.videoModeEnabled) {
                window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val heroUrl = remember(track.thumbnailUrl) { track.thumbnailUrl.artworkAt(PLAYER_ART_PX) }
    val heroPlaceholderKey = remember(track.thumbnailUrl) {
        artworkMemoryCacheKey(track.thumbnailUrl.artworkAt(CARD_ART_PX), 360, 360)
    }
    val heroRequest = rememberArtworkRequest(heroUrl, 1024, 1024, placeholderKey = heroPlaceholderKey)
    val coverScale by animateFloatAsState(
        targetValue = when {
            scrubbing -> 0.94f
            playbackState.isPlaying -> 1.0f
            else -> 0.92f
        },
        animationSpec = tween(360),
        label = "crimsonCoverScale",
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { IntOffset(0, dragOffsetY.roundToInt().coerceAtLeast(0)) }
            .pointerInput(onDismiss, videoState.videoFullscreen) {
                if (videoState.videoFullscreen) return@pointerInput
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
                .background(palette.background)
                .layerBackdrop(nowPlayingBackdrop),
        ) {
            // Full-bleed artwork spread backdrop matching Basic Now Playing
            Crossfade(
                targetState = panelOpen to settings.playerBackdropMode,
                animationSpec = tween(320, easing = FastOutSlowInEasing),
                label = "crimsonNpBg",
            ) { (blurred, mode) ->
                if (blurred || mode == PlayerBackdropMode.BLURRED_COVER) {
                    Box(Modifier.fillMaxSize()) {
                        FullArtworkBlurBackdrop(
                            artworkUrl = track.thumbnailUrl.artworkAt(CARD_ART_PX),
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
                        artworkUrl = track.thumbnailUrl.artworkAt(CARD_ART_PX),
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
                            CrimsonNowPlayingStage(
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
                                onOpenSourceInfo = { showPlayerOptions = true },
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
                            CrimsonNowPlayingControls(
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
                                onToggleLyricShareSelection = {
                                    if (isSelectingLyricsToShare) {
                                        isSelectingLyricsToShare = false
                                    } else {
                                        lyricShareInitialIndex = null
                                        isSelectingLyricsToShare = true
                                    }
                                },
                                onOpenOptions = { showPlayerOptions = true },
                                onTogglePlayPause = onTogglePlayPause,
                                onPrevious = onPrevious,
                                onNext = onNext,
                                onToggleShuffle = onToggleShuffle,
                                onToggleRepeat = onToggleRepeat,
                                onToggleLyrics = {
                                    if (showQueue) showQueue = false
                                    onToggleLyrics()
                                },
                                onToggleQueue = {
                                    val open = !showQueue
                                    showQueue = open
                                    if (open && lyricsState.showLyrics) onToggleLyrics()
                                },
                                onOpenConnectDevices = onOpenConnectDevices,
                            )
                        }
                    }
                } else {
                    val crimsonAccent = tokens.petalLavender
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
                                label = "crimsonHeroToPanel",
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
                                            val thumbUrl = remember(track.thumbnailUrl) {
                                                track.thumbnailUrl.artworkAt(ROW_ART_PX)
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
                                                MarqueeText(
                                                    text = track.title,
                                                    style = MaterialTheme.typography.titleMedium.copy(
                                                        fontFamily = FontFamily.Serif,
                                                        fontSize = 18.sp,
                                                        fontWeight = FontWeight.Bold,
                                                    ),
                                                    color = Color.White,
                                                    enabled = playbackState.isPlaying,
                                                )
                                                Text(
                                                    text = track.artist,
                                                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.5.sp),
                                                    color = Color.White.copy(alpha = 0.72f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Spacer(Modifier.width(10.dp))
                                            if (lyricsState.showLyrics && !showQueue && lyricsState.lyrics.isNotEmpty()) {
                                                IconButton(
                                                    onClick = {
                                                        if (isSelectingLyricsToShare) {
                                                            isSelectingLyricsToShare = false
                                                        } else {
                                                            lyricShareInitialIndex = null
                                                            isSelectingLyricsToShare = true
                                                        }
                                                    },
                                                ) {
                                                    Icon(
                                                        imageVector = DetailShareIcon,
                                                        contentDescription = strings.lyricShare.shareLyricsAction,
                                                        tint = if (isSelectingLyricsToShare) crimsonAccent else Color.White,
                                                    )
                                                }
                                            } else {
                                                IconButton(onClick = onToggleStar) {
                                                    Icon(
                                                        imageVector = if (isLiked) SonataIcons.HeartFilled else SonataIcons.Heart,
                                                        contentDescription = strings.like,
                                                        tint = if (isLiked) crimsonAccent else Color.White,
                                                    )
                                                }
                                            }
                                            IconButton(onClick = { showPlayerOptions = true }) {
                                                Icon(
                                                    imageVector = SonataIcons.MoreHoriz,
                                                    contentDescription = strings.options,
                                                    tint = Color.White,
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(10.dp))
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth(),
                                        ) {
                                            CrimsonNowPlayingStage(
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
                                                onOpenSourceInfo = { showPlayerOptions = true },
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
                                                            ?: track.thumbnailUrl,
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
                                                                shape = CrimsonHeroShape
                                                                clip = true
                                                            }
                                                            .background(tokens.eclipseCard)
                                                            .border(1.dp, crimsonAccent.copy(alpha = 0.45f), CrimsonHeroShape),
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
                                                MarqueeText(
                                                    text = track.title,
                                                    style = MaterialTheme.typography.headlineSmall.copy(
                                                        fontFamily = FontFamily.Serif,
                                                        fontSize = 21.sp,
                                                        fontWeight = FontWeight.Bold,
                                                    ),
                                                    color = Color.White,
                                                    enabled = playbackState.isPlaying,
                                                )
                                                Spacer(Modifier.height(2.dp))
                                                Text(
                                                    text = track.artist,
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
                                            IconButton(onClick = onToggleStar) {
                                                Icon(
                                                    imageVector = if (isLiked) SonataIcons.HeartFilled else SonataIcons.Heart,
                                                    contentDescription = strings.like,
                                                    tint = if (isLiked) crimsonAccent else Color.White,
                                                )
                                            }
                                            IconButton(onClick = { showPlayerOptions = true }) {
                                                Icon(
                                                    imageVector = SonataIcons.MoreHoriz,
                                                    contentDescription = strings.options,
                                                    tint = Color.White,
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

                                ThinSlider(
                                    value = shownFrac,
                                    onValueChange = { f ->
                                        if (!sliderScrubbing) {
                                            sliderScrubbing = true
                                            scrubbing = true
                                        }
                                        scrubFraction = f
                                    },
                                    onValueChangeFinished = {
                                        onSeekFraction(scrubFraction)
                                        sliderScrubbing = false
                                        scrubbing = false
                                    },
                                    loading = playbackState.isBuffering,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth().offset(y = (-6).dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        formatDurationMs(shownMs),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White.copy(alpha = 0.65f),
                                    )
                                    Text(
                                        formatDurationMs(dur),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White.copy(alpha = 0.65f),
                                    )
                                }

                                Spacer(Modifier.height(if (panelOpen) 12.dp else portraitTopGap))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconButton(onClick = onToggleShuffle) {
                                        Icon(
                                            imageVector = SonataIcons.Shuffle,
                                            contentDescription = strings.shuffle,
                                            tint = if (playbackState.shuffleEnabled) crimsonAccent else Color.White.copy(alpha = 0.72f),
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    IconButton(onClick = onPrevious) {
                                        Icon(
                                            imageVector = SonataIcons.SkipPrevious,
                                            contentDescription = strings.previous,
                                            tint = Color.White,
                                            modifier = Modifier.size(30.dp),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(68.dp)
                                            .clip(CircleShape)
                                            .background(crimsonAccent)
                                            .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                                            .clickable(onClick = onTogglePlayPause),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = if (playbackState.isPlaying) SonataIcons.Pause else SonataIcons.Play,
                                            contentDescription = if (playbackState.isPlaying) strings.pause else strings.play,
                                            tint = Color.White,
                                            modifier = Modifier.size(30.dp),
                                        )
                                    }
                                    IconButton(onClick = onNext) {
                                        Icon(
                                            imageVector = SonataIcons.SkipNext,
                                            contentDescription = strings.next,
                                            tint = Color.White,
                                            modifier = Modifier.size(30.dp),
                                        )
                                    }
                                    IconButton(onClick = onToggleRepeat) {
                                        Icon(
                                            imageVector = if (playbackState.repeatMode == Player.REPEAT_MODE_ONE) SonataIcons.RepeatOne else SonataIcons.Repeat,
                                            contentDescription = when (playbackState.repeatMode) {
                                                Player.REPEAT_MODE_ALL -> strings.repeatAll
                                                Player.REPEAT_MODE_ONE -> strings.repeatOne
                                                else -> strings.repeatOff
                                            },
                                            tint = if (playbackState.repeatMode != Player.REPEAT_MODE_OFF) crimsonAccent else Color.White.copy(alpha = 0.72f),
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }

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
                                        activeAccentColor = crimsonAccent,
                                        onToggleLyrics = {
                                            if (showQueue) showQueue = false
                                            onToggleLyrics()
                                        },
                                        onOpenAudioOutput = onOpenConnectDevices,
                                        onToggleQueue = {
                                            val open = !showQueue
                                            showQueue = open
                                            if (open && lyricsState.showLyrics) onToggleLyrics()
                                        },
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
    }
}

@Composable
private fun CrimsonNowPlayingStage(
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
    effectiveLyricClockMs: androidx.compose.runtime.State<Long>,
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
    val tokens = LocalLunariaColors.current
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
                sourceLabel = lyricsExtras.activeLyricsSource,
                onToggleTranslation = lyricsExtras.onToggleLyricsTranslation,
                onToggleRomanization = lyricsExtras.onToggleLyricsRomanization,
                onStepOffsetMs = lyricsExtras.onStepLyricOffsetMs,
                onSeekTo = onLyricSeekTo,
                fontFamily = lyricFontFamily,
                onOpenSourceInfo = onOpenSourceInfo,
                onLongPressLine = { idx -> onEnterLyricShareSelection(idx) },
                controlsVisible = lyricsControlsVisible,
                onControlsVisibilityChange = onLyricsControlsVisibilityChange,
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
                artworkUrl = videoState.musicVideoCandidate?.thumbnailUrl ?: track.thumbnailUrl,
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
                    .fillMaxWidth(0.86f)
                    .aspectRatio(1f)
                    .graphicsLayer {
                        scaleX = coverScale
                        scaleY = coverScale
                        shape = CrimsonHeroShape
                        clip = true
                    }
                    .background(tokens.eclipseCard)
                    .border(1.dp, tokens.petalLavender.copy(alpha = 0.45f), CrimsonHeroShape),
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
private fun CrimsonNowPlayingControls(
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
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val extras = LocalNowPlayingExtras.current
    val crimson = tokens.petalLavender

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                MarqueeText(
                    text = track.title,
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = Color.White,
                )
                MarqueeText(
                    text = track.artist,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFD0BFC4),
                )
            }
            if (lyricsState.showLyrics && !showQueue && lyricsState.lyrics.isNotEmpty()) {
                IconButton(onClick = onToggleLyricShareSelection) {
                    Icon(
                        imageVector = DetailShareIcon,
                        contentDescription = strings.lyricShare.shareLyricsAction,
                        tint = if (isSelectingLyricsToShare) crimson else Color.White,
                    )
                }
            } else {
                IconButton(onClick = onToggleStar) {
                    Icon(
                        imageVector = if (isLiked) SonataIcons.HeartFilled else SonataIcons.Heart,
                        contentDescription = strings.like,
                        tint = if (isLiked) crimson else Color.White,
                    )
                }
            }
            IconButton(onClick = onOpenOptions) {
                Icon(
                    imageVector = SonataIcons.MoreHoriz,
                    contentDescription = strings.options,
                    tint = Color.White,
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
                // Isolated progress scrubber
                var scrubbing by remember { mutableStateOf(false) }
                var scrubFraction by remember { mutableFloatStateOf(0f) }
                val dur = clock.durationMs
                val pos = clock.positionMs
                val frac = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
                val shownFrac = if (scrubbing) scrubFraction else frac
                val shownMs = (shownFrac * dur).toLong()

                ThinSlider(
                    value = shownFrac,
                    onValueChange = { f ->
                        if (!scrubbing) {
                            scrubbing = true
                            onScrubbingChanged(true)
                        }
                        scrubFraction = f
                    },
                    onValueChangeFinished = {
                        onSeekFraction(scrubFraction)
                        scrubbing = false
                        onScrubbingChanged(false)
                    },
                    loading = playbackState.isBuffering,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().offset(y = (-6).dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatDurationMs(shownMs), style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.65f))
                    Text(formatDurationMs(dur), style = MaterialTheme.typography.labelSmall, color = Color.White.copy(alpha = 0.65f))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onToggleShuffle) {
                        Icon(
                            imageVector = SonataIcons.Shuffle,
                            contentDescription = strings.shuffle,
                            tint = if (playbackState.shuffleEnabled) crimson else Color.White.copy(alpha = 0.72f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(onClick = onPrevious) {
                        Icon(
                            imageVector = SonataIcons.SkipPrevious,
                            contentDescription = strings.previous,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(68.dp)
                            .clip(CircleShape)
                            .background(crimson)
                            .border(1.dp, Color.White.copy(alpha = 0.24f), CircleShape)
                            .clickable(onClick = onTogglePlayPause),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (playbackState.isPlaying) SonataIcons.Pause else SonataIcons.Play,
                            contentDescription = if (playbackState.isPlaying) strings.pause else strings.play,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    IconButton(onClick = onNext) {
                        Icon(
                            imageVector = SonataIcons.SkipNext,
                            contentDescription = strings.next,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    IconButton(onClick = onToggleRepeat) {
                        Icon(
                            imageVector = if (playbackState.repeatMode == Player.REPEAT_MODE_ONE) SonataIcons.RepeatOne else SonataIcons.Repeat,
                            contentDescription = when (playbackState.repeatMode) {
                                Player.REPEAT_MODE_ALL -> strings.repeatAll
                                Player.REPEAT_MODE_ONE -> strings.repeatOne
                                else -> strings.repeatOff
                            },
                            tint = if (playbackState.repeatMode != Player.REPEAT_MODE_OFF) crimson else Color.White.copy(alpha = 0.72f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (!lyricsState.showLyrics) {
                    NowPlayingCleanBottomBar(
                        showLyrics = lyricsState.showLyrics,
                        showQueue = showQueue,
                        connectDeviceName = connectDeviceName,
                        userDisplayName = extras.settings.userDisplayName,
                        compact = isLandscape,
                        activeAccentColor = crimson,
                        onToggleLyrics = onToggleLyrics,
                        onOpenAudioOutput = onOpenConnectDevices,
                        onToggleQueue = onToggleQueue,
                    )
                }
            }
        }
    }
}
