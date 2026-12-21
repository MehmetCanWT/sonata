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
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.screens.ArtistLoadingSkeleton
import dev.sonata.android.ui.screens.ArtistReleaseItem
import dev.sonata.android.ui.screens.ArtistScreenData
import dev.sonata.android.ui.screens.ArtistSimilarItem
import dev.sonata.android.ui.theme.CrimsonPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.themes.SharedThemedNowPlayingScreen
import dev.sonata.android.ui.themes.ThemedNowPlayingStyle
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
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp
    val topInset = contentPadding.calculateTopPadding()
    val bleedHeight = if (isLandscape) {
        (config.screenHeightDp * 0.46f).coerceIn(220f, 320f).dp
    } else {
        (config.screenWidthDp * 0.86f).coerceIn(280f, 430f).dp
    }
    val artUrl = remember(detailState.collectionCoverUrl) { detailState.collectionCoverUrl.artworkAt(HEADER_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 1080, 1080)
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
            buildStableOccurrenceKeys(detailState.collectionTracks.map { it.id }, prefix = "cd_")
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
            contentPadding = PaddingValues(
                top = if (fullScreenDetailCover) 0.dp else topInset + 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 16.dp,
            ),
        ) {
            item(key = "crimson_detail_hero", contentType = "detail_hero") {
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
                                        .background(tokens.eclipseCard),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.MusicNote,
                                        contentDescription = null,
                                        tint = tokens.onSurfaceSecondary,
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
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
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
                        detailState.collectionKindLabel?.takeIf { it.isNotBlank() }?.let {
                            dev.sonata.android.ui.i18n.localizeKindLabel(it, strings)
                        },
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
                                tint = contrastingForegroundFor(tokens.petalLavender),
                                modifier = Modifier.size(26.dp),
                            )
                        }

                        if (onToggleSaveToLibrary != null) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isSavedInLibrary) tokens.petalLavender.copy(alpha = 0.16f) else tokens.eclipseCard,
                                    )
                                    .border(
                                        0.85.dp,
                                        if (isSavedInLibrary) tokens.petalLavender.copy(alpha = 0.40f) else tokens.cardStroke,
                                        CircleShape,
                                    )
                                    .clickable(onClick = onToggleSaveToLibrary),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (isSavedInLibrary) SonataIcons.HeartFilled else SonataIcons.Heart,
                                    contentDescription = if (isSavedInLibrary) strings.removeFromLibrary else strings.addToLibrary,
                                    tint = if (isSavedInLibrary) tokens.petalLavender else tokens.onSurfacePrimary,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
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
                                    .border(0.85.dp, tokens.cardStroke, CircleShape)
                                    .clickable(onClick = onMoreOptions),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = SonataIcons.MoreHoriz,
                                    contentDescription = strings.options,
                                    tint = tokens.onSurfacePrimary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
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
                    key = { idx, _ -> stableTrackKeys[idx] },
                    contentType = { _, _ -> if (effectiveReordering) "crimson_track_reorder" else "crimson_track_row" },
                ) { idx, track ->
                    if (effectiveReordering) {
                        val rowKey = stableTrackKeys[idx]
                        ReorderableDetailTrackRow(
                            track = track,
                            isCurrent = track.id == activeTrackId,
                            isDragging = reorderState.isItemDragging(rowKey),
                            dragOffsetYProvider = { reorderState.offsetForItem(rowKey) },
                            accentColor = tokens.petalLavender,
                            primaryInk = tokens.onSurfacePrimary,
                            secondaryInk = tokens.onSurfaceSecondary,
                            dividerColor = tokens.cardStroke,
                            showDivider = idx < detailState.collectionTracks.lastIndex,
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
                item(key = "ca_hero") {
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
                                        from = tokens.eclipseBase.copy(alpha = 0f),
                                        to = tokens.eclipseBase,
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
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(tokens.eclipseCard)
                                        .border(0.85.dp, tokens.cardStroke, CircleShape)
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
                                        .size(62.dp)
                                        .clip(CircleShape)
                                        .background(tokens.petalLavender)
                                        .clickable { onPlayTopSongs(artist) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Play,
                                        contentDescription = strings.play,
                                        tint = contrastingForegroundFor(tokens.petalLavender),
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                                val followCd = if (artist.isSubscribed) {
                                    strings.unfollowArtistCd(artist.name)
                                } else {
                                    strings.followArtistCd(artist.name)
                                }
                                Row(
                                    modifier = Modifier
                                        .heightIn(min = 44.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (artist.isSubscribed) {
                                                tokens.petalLavender.copy(alpha = 0.18f)
                                            } else {
                                                tokens.eclipseCard
                                            },
                                        )
                                        .border(
                                            width = 0.85.dp,
                                            color = if (artist.isSubscribed) {
                                                tokens.petalLavender.copy(alpha = 0.56f)
                                            } else {
                                                tokens.cardStroke
                                            },
                                            shape = CircleShape,
                                        )
                                        .semantics { contentDescription = followCd }
                                        .clickable { onToggleSubscribe(artist) }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = if (artist.isSubscribed) SonataIcons.Check else SonataIcons.Add,
                                        contentDescription = null,
                                        tint = if (artist.isSubscribed) tokens.petalLavender else tokens.onSurfacePrimary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = if (artist.isSubscribed) strings.following else strings.follow,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (artist.isSubscribed) tokens.petalLavender else tokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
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
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER)
                                .clip(CrimsonCardShape)
                                .background(tokens.eclipseCard)
                                .border(0.85.dp, tokens.cardStroke, CrimsonCardShape)
                                .padding(14.dp),
                        )
                    }
                }
            }
        }

        CompositionLocalProvider(LocalAppBackdrop provides localBackdrop) {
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
                        .size(44.dp)
                        .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface.copy(alpha = 0.90f))
                        .clip(CircleShape)
                        .border(0.85.dp, tokens.cardStroke, CircleShape)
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
                                .size(44.dp)
                                .adaptiveLiquidGlass(shape = CircleShape, fallbackColor = tokens.eclipseSurface.copy(alpha = 0.90f))
                                .clip(CircleShape)
                                .border(0.85.dp, tokens.cardStroke, CircleShape)
                                .clickable { onShareArtist(artist) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DetailShareIcon,
                                contentDescription = strings.shareArtist,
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
                        size = 44.dp,
                        onClick = onAvatarClick,
                    )
                }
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
    val crimsonAccent = if (tokens.isDark) tokens.petalLavender else CrimsonPalette.CrimsonGlow
    val style = ThemedNowPlayingStyle(
        animationTag = "crimson",
        coverScaleDurationMs = 360,
        accentColor = crimsonAccent,
        titleFontFamily = FontFamily.Serif,
        landscapeTitleStyle = MaterialTheme.typography.headlineMedium.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
        ),
        landscapeArtistColor = Color(0xFFD0BFC4),
        timeLabelColor = Color.White.copy(alpha = 0.65f),
        stageArtWidthFraction = 0.86f,
        heroShape = CrimsonHeroShape,
        artPlaceholderBackground = tokens.eclipseCard,
        artBorderColor = crimsonAccent.copy(alpha = 0.45f),
    )
    SharedThemedNowPlayingScreen(
        style = style,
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
        headerActionButtons = { isShareMode, isSelectingLyricsToShare, liked, onToggleShare, onStar, onOptions ->
            if (isShareMode) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .adaptiveLiquidGlass(
                            shape = CircleShape,
                            fallbackColor = Color.White.copy(alpha = if (isSelectingLyricsToShare) 0.24f else 0.14f),
                        )
                        .clip(CircleShape)
                        .clickable(onClick = onToggleShare),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DetailShareIcon,
                        contentDescription = strings.lyricShare.shareLyricsAction,
                        tint = if (isSelectingLyricsToShare) crimsonAccent else Color.White,
                        modifier = Modifier.size(19.dp),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .adaptiveLiquidGlass(
                            shape = CircleShape,
                            fallbackColor = Color.White.copy(alpha = if (liked) 0.24f else 0.14f),
                        )
                        .clip(CircleShape)
                        .clickable(onClick = onStar),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (liked) SonataIcons.HeartFilled else SonataIcons.Heart,
                        contentDescription = strings.like,
                        tint = if (liked) crimsonAccent else Color.White,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .adaptiveLiquidGlass(
                        shape = CircleShape,
                        fallbackColor = Color.White.copy(alpha = 0.14f),
                    )
                    .clip(CircleShape)
                    .clickable(onClick = onOptions),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.MoreHoriz,
                    contentDescription = strings.options,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
        },
        progressSlider = { value, _, isBuffering, onValueChange, onValueChangeFinished ->
            ThinSlider(
                value = value,
                onValueChange = onValueChange,
                onValueChangeFinished = onValueChangeFinished,
                loading = isBuffering,
            )
        },
        transportRow = { isPlaying, shuffleEnabled, repeatMode, onShuffle, onPrev, onPlayPause, onNextClick, onRepeat ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onShuffle) {
                    Icon(
                        imageVector = SonataIcons.Shuffle,
                        contentDescription = strings.shuffle,
                        tint = if (shuffleEnabled) crimsonAccent else Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(onClick = onPrev) {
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
                        .clickable(onClick = onPlayPause),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isPlaying) SonataIcons.Pause else SonataIcons.Play,
                        contentDescription = if (isPlaying) strings.pause else strings.play,
                        tint = contrastingForegroundFor(crimsonAccent),
                        modifier = Modifier.size(30.dp),
                    )
                }
                IconButton(onClick = onNextClick) {
                    Icon(
                        imageVector = SonataIcons.SkipNext,
                        contentDescription = strings.next,
                        tint = Color.White,
                        modifier = Modifier.size(30.dp),
                    )
                }
                val repeatIsAutoplay = repeatMode == Player.REPEAT_MODE_OFF &&
                    LocalNowPlayingExtras.current.settings.autoplayEnabled
                IconButton(onClick = onRepeat) {
                    Icon(
                        imageVector = when {
                            repeatMode == Player.REPEAT_MODE_ONE -> SonataIcons.RepeatOne
                            repeatIsAutoplay -> SonataIcons.RepeatAutoplay
                            else -> SonataIcons.Repeat
                        },
                        contentDescription = when {
                            repeatMode == Player.REPEAT_MODE_ALL -> strings.repeatAll
                            repeatMode == Player.REPEAT_MODE_ONE -> strings.repeatOne
                            repeatIsAutoplay -> strings.autoplay
                            else -> strings.repeatOff
                        },
                        tint = if (repeatMode != Player.REPEAT_MODE_OFF || repeatIsAutoplay) crimsonAccent else Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        },
    )
}
