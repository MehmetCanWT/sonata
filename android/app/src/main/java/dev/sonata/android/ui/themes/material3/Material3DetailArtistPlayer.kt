/*
 * Material 3 Expressive Detail, Artist, and Now Playing screens.
 */
package dev.sonata.android.ui.themes.material3

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import dev.sonata.android.ui.components.DragHandleSide
import dev.sonata.android.ui.components.buildStableOccurrenceKeys
import dev.sonata.android.ui.components.lazyListDragReorder
import dev.sonata.android.ui.components.rememberLazyListDragReorderState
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import androidx.compose.runtime.CompositionLocalProvider
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.adaptiveLiquidGlass
import dev.sonata.android.backdrop.backdrops.LayerBackdrop
import dev.sonata.android.backdrop.backdrops.layerBackdrop
import dev.sonata.android.backdrop.backdrops.rememberLayerBackdrop
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.VideoQualityPreference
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
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.artworkMemoryCacheKey
import dev.sonata.android.ui.detailSkeleton
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.themes.SharedThemedNowPlayingScreen
import dev.sonata.android.ui.themes.ThemedNowPlayingStyle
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
import dev.sonata.android.ui.toMeshPalette
import dev.sonata.android.viewmodel.CollectionDetailUiState
import dev.sonata.android.viewmodel.LyricsUiState
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.VideoModeUiState
import uniffi.sonata_android.AndroidTrack
import kotlin.math.roundToInt

@Composable
internal fun Material3DetailScreen(
    detailState: CollectionDetailUiState,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    isDownloading: Boolean,
    isSynced: Boolean,
    allDownloaded: Boolean,
    isSavedInLibrary: Boolean = false,
    isPlaylistShuffleEnabled: Boolean,
    isReordering: Boolean,
    fullScreenDetailCover: Boolean = true,
    onPlayTrack: (AndroidTrack) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onPlayAll: () -> Unit,
    onTogglePlaylistShuffle: () -> Unit,
    onToggleSaveToLibrary: (() -> Unit)? = null,
    onDownloadAll: (() -> Unit)?,
    onMoreOptions: (() -> Unit)?,
    onOpenArtist: ((String) -> Unit)?,
    onMoveTrack: ((Int, Int) -> Unit)?,
    onRemoveTrack: ((AndroidTrack) -> Unit)?,
    onExitReordering: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp
    val topInset = contentPadding.calculateTopPadding()
    val bleedHeight = if (isLandscape) {
        (config.screenHeightDp * 0.46f).coerceIn(220f, 320f).dp
    } else {
        (config.screenWidthDp * 0.86f).coerceIn(280f, 430f).dp
    }
    val artReq = rememberArtworkRequest(detailState.collectionCoverUrl.artworkAt(HEADER_ART_PX), 1080, 1080)
    val collageCoverUrls = remember(detailState.collectionTracks) {
        detailState.collectionTracks.mapNotNull { it.thumbnailUrl?.takeIf(String::isNotBlank) }.distinct().take(4)
    }
    val subtitleArtist = detailState.collectionSubtitle?.takeIf {
        it.isNotBlank() &&
            detailState.collectionKindLabel != "Offline Library" &&
            detailState.collectionKindLabel != strings.offlineLibrary
    }

    SonataShimmerHost {
        val stableTrackKeys = remember(detailState.collectionTracks) {
            buildStableOccurrenceKeys(detailState.collectionTracks.map { it.id }, prefix = "m3d_")
        }
        val effectiveReordering = isReordering && onMoveTrack != null && detailState.collectionTracks.isNotEmpty()
        val reorderState = rememberLazyListDragReorderState(
            listState = listState,
            headerItemCount = if (effectiveReordering) 2 else 1,
            itemCount = detailState.collectionTracks.size,
            onMove = { from, to -> onMoveTrack?.invoke(from, to) },
        )
        LazyColumn(
            state = listState,
            userScrollEnabled = !reorderState.isDragging,
            modifier = modifier
                .fillMaxSize()
                .lazyListDragReorder(
                    state = reorderState,
                    enabled = effectiveReordering && detailState.collectionTracks.size > 1,
                    handleSide = DragHandleSide.Start,
                ),
            contentPadding = PaddingValues(bottom = contentPadding.calculateBottomPadding() + 16.dp),
        ) {
            item(key = "m3_detail_hero") {
                Surface(
                    shape = RoundedCornerShape(bottomStart = 32.dp, bottomEnd = 32.dp),
                    color = scheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (fullScreenDetailCover) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(bleedHeight + topInset)
                                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                                    .drawWithCache {
                                        val fadeBrush = Brush.verticalGradient(
                                            colorStops = HERO_FADE_STOPS,
                                            startY = size.height * 0.42f,
                                            endY = size.height,
                                        )
                                        onDrawWithContent {
                                            drawContent()
                                            drawRect(brush = fadeBrush, blendMode = BlendMode.DstIn)
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (artReq != null) {
                                    AsyncImage(
                                        model = artReq,
                                        contentDescription = detailState.collectionTitle,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else if (collageCoverUrls.size >= 4) {
                                    Column(modifier = Modifier.fillMaxSize()) {
                                        for (rowIdx in 0 until 2) {
                                            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                                for (colIdx in 0 until 2) {
                                                    val cellUrl = remember(collageCoverUrls, rowIdx, colIdx) {
                                                        collageCoverUrls[rowIdx * 2 + colIdx].artworkAt(CARD_ART_PX)
                                                    }
                                                    val cellReq = rememberArtworkRequest(cellUrl, 540, 540)
                                                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                                        if (cellReq != null) {
                                                            AsyncImage(
                                                                model = cellReq,
                                                                contentDescription = null,
                                                                contentScale = ContentScale.Crop,
                                                                modifier = Modifier.fillMaxSize(),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(scheme.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = SonataIcons.MusicNote,
                                            contentDescription = null,
                                            tint = scheme.onSurfaceVariant,
                                            modifier = Modifier.size(64.dp),
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(topInset + 44.dp)
                                        .align(Alignment.TopCenter)
                                        .background(
                                            dev.sonata.android.ui.smoothScrimBrush(
                                                from = Color.Black.copy(alpha = 0.45f),
                                                to = Color.Black.copy(alpha = 0f),
                                            ),
                                        ),
                                )
                            }
                        } else {
                            Spacer(Modifier.height(topInset + 8.dp))
                            Box(
                                modifier = Modifier
                                    .size(200.dp)
                                    .clip(M3HeroShape)
                                    .background(scheme.surfaceContainerHigh),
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
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.size(56.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    bottom = 14.dp,
                                    start = PAGE_GUTTER,
                                    end = PAGE_GUTTER,
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                        Text(
                            text = detailState.collectionTitle.orEmpty(),
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = scheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!detailState.collectionSubtitle.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = detailState.collectionSubtitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = scheme.primary,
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
                            detailState.collectionKindLabel?.takeIf { it.isNotBlank() }?.let {
                                dev.sonata.android.ui.i18n.localizeKindLabel(it, strings)
                            },
                            detailState.collectionYear?.takeIf { it.isNotBlank() },
                            detailState.collectionTracks.size.takeIf { it > 0 }?.let { strings.tracksCount(it) },
                        ).joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }

                        Spacer(Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = onPlayAll,
                                shape = CircleShape,
                                modifier = Modifier.weight(1f).height(48.dp),
                            ) {
                                Icon(SonataIcons.Play, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(strings.play, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            FilledTonalButton(
                                onClick = onTogglePlaylistShuffle,
                                shape = CircleShape,
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (isPlaylistShuffleEnabled) scheme.primary.copy(alpha = 0.14f) else scheme.secondaryContainer,
                                    contentColor = if (isPlaylistShuffleEnabled) scheme.primary else scheme.onSecondaryContainer,
                                ),
                                border = if (isPlaylistShuffleEnabled) {
                                    BorderStroke(0.85.dp, scheme.primary.copy(alpha = 0.36f))
                                } else {
                                    null
                                },
                                modifier = Modifier.weight(1f).height(48.dp),
                            ) {
                                Icon(SonataIcons.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(strings.shuffle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (onToggleSaveToLibrary != null) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isSavedInLibrary) scheme.primary.copy(alpha = 0.14f) else scheme.surfaceContainerHigh,
                                        )
                                        .then(
                                            if (isSavedInLibrary) {
                                                Modifier.border(0.85.dp, scheme.primary.copy(alpha = 0.36f), CircleShape)
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .clickable(onClick = onToggleSaveToLibrary),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = if (isSavedInLibrary) SonataIcons.HeartFilled else SonataIcons.Heart,
                                        contentDescription = if (isSavedInLibrary) strings.removeFromLibrary else strings.addToLibrary,
                                        tint = if (isSavedInLibrary) scheme.primary else scheme.onSurface,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            if (onDownloadAll != null && (detailState.collectionTracks.isNotEmpty() || isSynced || isDownloading)) {
                                val downloadActive = isSynced || allDownloaded
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (downloadActive) scheme.primary.copy(alpha = 0.12f) else scheme.surfaceContainerHigh,
                                        )
                                        .then(
                                            if (downloadActive) {
                                                Modifier.border(0.85.dp, scheme.primary.copy(alpha = 0.32f), CircleShape)
                                            } else {
                                                Modifier
                                            },
                                        )
                                        .clickable(onClick = onDownloadAll),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (isDownloading) {
                                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                                    } else {
                                        Icon(
                                            imageVector = if (allDownloaded) SonataIcons.DownloadDone else SonataIcons.Download,
                                            contentDescription = strings.download,
                                            tint = if (allDownloaded) scheme.primary else scheme.onSurface,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                            if (onMoreOptions != null) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(scheme.surfaceContainerHigh)
                                        .clickable(onClick = onMoreOptions),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.MoreHoriz,
                                        contentDescription = strings.options,
                                        tint = scheme.onSurface,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            if (isReordering && onMoveTrack != null && detailState.collectionTracks.isNotEmpty()) {
                item(key = "m3_reorder_banner") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
                            .clip(M3CardShape)
                            .background(scheme.surfaceContainerHigh)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(SonataIcons.DragHandle, contentDescription = null, tint = scheme.primary)
                        Text(strings.reorderHint, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        TextButton(onClick = onExitReordering) { Text(strings.doneReordering) }
                    }
                }
            }

            if (detailState.loading && detailState.collectionTracks.isEmpty()) {
                detailSkeleton(trackRows = 8)
            } else if (detailState.collectionTracks.isEmpty() && detailState.collectionBrowseId == SonataViewModel.DISLIKED_PLAYLIST_ID) {
                item(key = "m3_disliked_empty") {
                    Text(
                        text = strings.dislikedSongsEmpty,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 24.dp),
                    )
                }
            } else {
                itemsIndexed(
                    items = detailState.collectionTracks,
                    key = { idx, _ -> stableTrackKeys[idx] },
                    contentType = { _, _ -> if (effectiveReordering) "m3_track_reorder" else "m3_track" },
                ) { idx, track ->
                    if (effectiveReordering) {
                        val rowKey = stableTrackKeys[idx]
                        ReorderableDetailTrackRow(
                            track = track,
                            isCurrent = track.id == activeTrackId,
                            isDragging = reorderState.isItemDragging(rowKey),
                            dragOffsetYProvider = { reorderState.offsetForItem(rowKey) },
                            accentColor = scheme.primary,
                            primaryInk = scheme.onSurface,
                            secondaryInk = scheme.onSurfaceVariant,
                            dividerColor = scheme.outlineVariant,
                            showDivider = idx < detailState.collectionTracks.lastIndex,
                            onRemove = onRemoveTrack?.let { rm -> { rm(track) } },
                        )
                    } else {
                        M3ExpressiveTrackRow(
                            track = track,
                            isCurrent = track.id == activeTrackId,
                            isPlaying = isPlaying,
                            indexBadge = idx + 1,
                            onClick = { onPlayTrack(track) },
                            onOptions = { bounds -> onTrackOptions(track, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun Material3ArtistScreen(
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
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val statusTop = rememberSafeTopInset()
    val localBackdrop = backdrop ?: rememberLayerBackdrop {
        drawRect(scheme.background)
        drawContent()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(scheme.background),
    ) {
        if (loading && artist == null) {
            ArtistLoadingSkeleton(
                artistName = null,
                heroUrl = null,
                statusTop = statusTop,
                moodyWash = scheme.surfaceContainerLow,
                bottomPadding = contentBottomPadding.calculateBottomPadding(),
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(localBackdrop),
            )
        } else if (artist != null) {
            val heroUrl = remember(artist) {
                artist.avatarUrl?.takeIf { it.isNotBlank() }
                    ?: artist.latestRelease?.thumbnailUrl?.takeIf { it.isNotBlank() }
                    ?: artist.albums.firstOrNull()?.thumbnailUrl
            }
            val heroConfig = LocalConfiguration.current
            val heroIsLandscape = heroConfig.screenWidthDp > heroConfig.screenHeightDp
            val artistPhotoHeight = if (heroIsLandscape) {
                (heroConfig.screenHeightDp * 0.46f).coerceIn(220f, 320f).dp
            } else {
                (heroConfig.screenWidthDp * 0.88f).coerceIn(280f, 440f).dp
            }
            val heroReq = rememberArtworkRequest(heroUrl.artworkAt(HEADER_ART_PX), 1080, 1080)
            val topQueue = remember(artist.topSongs) { artist.topSongs.map { it.track } }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .layerBackdrop(localBackdrop),
                contentPadding = PaddingValues(bottom = contentBottomPadding.calculateBottomPadding() + 20.dp),
            ) {
                item(key = "m3a_hero") {
                    Surface(
                        shape = RoundedCornerShape(bottomStart = 32.dp, bottomEnd = 32.dp),
                        color = scheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(artistPhotoHeight + statusTop),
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
                                        .fillMaxWidth()
                                        .height(statusTop + 44.dp)
                                        .align(Alignment.TopCenter)
                                        .background(
                                            dev.sonata.android.ui.smoothScrimBrush(
                                                from = Color.Black.copy(alpha = 0.45f),
                                                to = Color.Black.copy(alpha = 0f),
                                            ),
                                        ),
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .fillMaxHeight(0.60f)
                                        .align(Alignment.BottomCenter)
                                        .background(
                                            dev.sonata.android.ui.smoothScrimBrush(
                                                from = scheme.surfaceContainerLow.copy(alpha = 0f),
                                                to = scheme.surfaceContainerLow,
                                            ),
                                        ),
                                )
                                Column(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(PAGE_GUTTER),
                                ) {
                                    Text(
                                        text = artist.name,
                                        style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.ExtraBold),
                                        color = scheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val statsLine = listOfNotNull(artist.monthlyListeners, artist.subscriberText)
                                        .filter { it.isNotBlank() }
                                        .joinToString(" · ")
                                    if (statsLine.isNotBlank()) {
                                        Text(
                                            text = statsLine,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Button(
                                        onClick = { onPlayTopSongs(artist) },
                                        shape = CircleShape,
                                        modifier = Modifier.weight(1f).height(48.dp),
                                    ) {
                                        Icon(SonataIcons.Play, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.play, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    FilledTonalButton(
                                        onClick = { onShuffleTopSongs(artist) },
                                        shape = CircleShape,
                                        modifier = Modifier.weight(1f).height(48.dp),
                                    ) {
                                        Icon(SonataIcons.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.shuffle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                val followCd = if (artist.isSubscribed) {
                                    strings.unfollowArtistCd(artist.name)
                                } else {
                                    strings.followArtistCd(artist.name)
                                }
                                FilledTonalButton(
                                    onClick = { onToggleSubscribe(artist) },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = if (artist.isSubscribed) {
                                            scheme.primaryContainer
                                        } else {
                                            scheme.surfaceContainerHigh
                                        },
                                        contentColor = if (artist.isSubscribed) {
                                            scheme.onPrimaryContainer
                                        } else {
                                            scheme.onSurface
                                        },
                                    ),
                                    border = BorderStroke(
                                        width = 0.85.dp,
                                        color = if (artist.isSubscribed) {
                                            scheme.primary.copy(alpha = 0.45f)
                                        } else {
                                            scheme.outlineVariant
                                        },
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 44.dp)
                                        .semantics { contentDescription = followCd },
                                ) {
                                    Icon(
                                        imageVector = if (artist.isSubscribed) SonataIcons.Check else SonataIcons.Add,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = if (artist.isSubscribed) strings.following else strings.follow,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                artist.latestRelease?.let { latest ->
                    item(key = "m3a_latest") {
                        SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                        M3SectionHeader(title = strings.latestRelease)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER)
                                .clip(M3HeroShape)
                                .background(scheme.surfaceContainerHigh)
                                .clickable { onOpenRelease(latest) }
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val req = rememberArtworkRequest(latest.thumbnailUrl.artworkAt(CARD_ART_PX), 240, 240)
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(scheme.surfaceContainerHighest),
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
                                Text(latest.title, style = MaterialTheme.typography.titleMedium, color = scheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(latest.kindLabel, latest.year).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                            }
                            Icon(SonataIcons.ChevronRight, contentDescription = null, tint = scheme.onSurfaceVariant)
                        }
                    }
                }

                if (artist.topSongs.isNotEmpty()) {
                    item(key = "m3a_top") {
                        M3SectionHeader(title = strings.topSongs)
                        Surface(
                            shape = M3HeroShape,
                            color = scheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER),
                        ) {
                            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                artist.topSongs.take(8).forEachIndexed { idx, item ->
                                    M3ExpressiveTrackRow(
                                        track = item.track,
                                        isCurrent = item.track.id == activeTrackId,
                                        isPlaying = item.track.id == activeTrackId,
                                        indexBadge = idx + 1,
                                        onClick = { onPlayTrack(item.track, topQueue) },
                                        onOptions = { bounds -> onTrackOptions(item.track, bounds) },
                                        onLongClick = { bounds -> onTrackLongClick(item.track, idx + 1, bounds) },
                                    )
                                }
                            }
                        }
                    }
                }

                if (artist.albums.isNotEmpty() || artist.singles.isNotEmpty()) {
                    val releases = artist.albums + artist.singles
                    item(key = "m3a_rel_hdr") { M3SectionHeader(title = strings.albums) }
                    item(key = "m3a_rel_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(releases, key = { "m3ar_${it.id}_${it.title}" }) { rel ->
                                M3GalleryCard(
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
                    item(key = "m3a_sim_hdr") { M3SectionHeader(title = strings.similarArtists) }
                    item(key = "m3a_sim_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(artist.similarArtists, key = { "m3as_${it.id}_${it.name}" }) { sim ->
                                M3GalleryCard(
                                    title = sim.name,
                                    subtitle = "",
                                    artworkUrl = sim.thumbnailUrl,
                                    isCircle = true,
                                    onClick = { onOpenSimilarArtist(sim) },
                                    onLongClick = null,
                                    modifier = Modifier.width(88.dp),
                                )
                            }
                        }
                    }
                }

                if (!artist.aboutBio.isNullOrBlank()) {
                    item(key = "m3a_about") {
                        M3SectionHeader(title = strings.aboutArtist)
                        Text(
                            text = artist.aboutBio,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER)
                                .clip(M3HeroShape)
                                .background(scheme.surfaceContainer)
                                .padding(16.dp),
                        )
                    }
                }
            }
        }

        CompositionLocalProvider(LocalAppBackdrop provides localBackdrop) {
            // Sibling floating top bar outside artist backdrop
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
                        .size(44.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = scheme.surfaceContainerHigh)
                        .clip(CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(SonataIcons.ChevronLeft, contentDescription = strings.back, tint = scheme.onSurface, modifier = Modifier.size(20.dp))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (artist != null) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = scheme.surfaceContainerHigh)
                                .clip(CircleShape)
                                .clickable { onShareArtist(artist) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(DetailShareIcon, contentDescription = strings.shareArtist, tint = scheme.onSurface, modifier = Modifier.size(18.dp))
                        }
                    }
                    AvatarCircleContent(
                        profile = userAvatarUrl?.let {
                            uniffi.sonata_android.AndroidAccountProfile(name = "", email = null, handle = null, avatarUrl = it)
                        },
                        signedIn = !userAvatarUrl.isNullOrBlank(),
                        size = 44.dp,
                        onClick = onAvatarClick,
                    )
                }
            }
        }
    }
}

@Composable
internal fun Material3NowPlayingScreen(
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
    mixingState: MixingVisualState = MixingVisualState(),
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
    Material3ExpressiveNowPlayingScreen(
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
        connectDeviceName = connectDeviceName,
        onOpenConnectDevices = onOpenConnectDevices,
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
        onSelectLyricFont = onSelectLyricFont,
        onStatusMessage = onStatusMessage,
    )
}
