/*
 * Album, Playlist, and Mood detail screen and shared shelf/track row cards.
 */
package dev.sonata.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SHELF_CARD_WIDTH
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.ui.SonataShimmerHost
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.themes.crimson.CrimsonDetailScreen
import dev.sonata.android.ui.themes.material3.Material3DetailScreen
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.detailSkeleton
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.rememberArtworkPalette
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.viewmodel.CollectionDetailUiState
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidTrack


enum class DetailTrackSortOrder {
    DEFAULT,
    DATE_ADDED,
    TITLE_ASC,
    TITLE_DESC,
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CompactTrackRow(
    track: AndroidTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    leadingIndex: Int? = null,
    onArtworkWash: Boolean = false,
    accentColor: Color = sonataThemeAccent(),
    showLikeButton: Boolean = true,
    onOptionsClick: ((Rect?) -> Unit)? = null,
    onLongClick: ((Rect?) -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    val rowBounds = rememberLayoutBoundsHolder()
    val optionsBounds = rememberLayoutBoundsHolder()
    val primaryInk = if (onArtworkWash) Color.White else MaterialTheme.colorScheme.onBackground
    val secondaryInk = if (onArtworkWash) Color.White.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant
    val thumbBorder = if (onArtworkWash) Color.White.copy(alpha = 0.16f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    val rowBg = if (isCurrent) {
        if (onArtworkWash) Color.White.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.74f)
    } else {
        Color.Transparent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(Shape14)
            .background(rowBg, Shape14)
            .then(
                if (isCurrent) {
                    Modifier.border(0.75.dp, accentColor.copy(alpha = 0.42f), Shape14)
                } else {
                    Modifier
                },
            )
            .onGloballyPositioned { rowBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { callback ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        callback(rowBounds.boundsInRoot())
                    }
                },
            )
            .padding(vertical = 8.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIndex != null) {
            Text(
                text = leadingIndex.toString(),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = if (isCurrent) accentColor else secondaryInk,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(26.dp),
            )
            Spacer(Modifier.width(6.dp))
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(Shape12)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(0.5.dp, thumbBorder, Shape12),
            contentAlignment = Alignment.Center,
        ) {
            val thumb = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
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
                    tint = secondaryInk,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        if (isCurrent) {
            Icon(
                imageVector = SonataIcons.GraphicEq,
                contentDescription = if (isPlaying) dev.sonata.android.ui.i18n.LocalSonataStrings.current.playing else dev.sonata.android.ui.i18n.LocalSonataStrings.current.paused,
                tint = accentColor,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.5.sp,
                    fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (isCurrent) accentColor else primaryInk,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (track.id in LocalDownloadedTrackIds.current) {
                    Icon(
                        imageVector = SonataIcons.Download,
                        contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.downloaded,
                        tint = accentColor,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                    color = secondaryInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        if (showLikeButton) {
            dev.sonata.android.ui.TrackRowLikeButton(
                trackId = track.id,
                likedTint = accentColor,
                unlikedTint = secondaryInk.copy(alpha = 0.72f),
                buttonSize = 48.dp,
                iconSize = 18.dp,
            )
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .onGloballyPositioned { optionsBounds.coordinates = it }
                .then(
                    if (onOptionsClick != null) Modifier.clickable { onOptionsClick(optionsBounds.boundsInRoot()) } else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SonataIcons.MoreVert,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.trackOptions,
                tint = secondaryInk,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ShelfCard(
    card: AndroidHomeCard,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onLongClick: ((Rect?) -> Unit)? = null,
    modifier: Modifier = Modifier.width(SHELF_CARD_WIDTH),
) {
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    Column(
        modifier = modifier
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { callback ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        callback(cardBounds.boundsInRoot())
                    }
                },
            ),
    ) {
        val thumb = remember(card.id, card.thumbnailUrl) { card.effectiveArtworkAt(CARD_ART_PX) }
        val thumbRequest = rememberArtworkRequest(thumb, 360, 360)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(LocalLunariaColors.current.cardShape)
                .then(
                    if (thumbRequest == null) {
                        Modifier.background(LocalLunariaColors.current.eclipseCard)
                    } else {
                        Modifier
                    },
                ),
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
                    tint = LocalLunariaColors.current.onSurfaceSecondary,
                    modifier = Modifier.size(34.dp),
                )
            }
            if (isCurrent && isPlaying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.42f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = sonataThemeAccent(),
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = card.title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (card.subtitle.isNotBlank()) {
            Text(
                text = dev.sonata.android.ui.i18n.localizeHomeSubtitle(
                    card.subtitle,
                    card.kind,
                    dev.sonata.android.ui.i18n.LocalSonataStrings.current,
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VideoShelfCard(
    card: AndroidHomeCard,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onLongClick: ((Rect?) -> Unit)? = null,
    squareThumbnails: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    Column(
        modifier = Modifier
            .width(if (squareThumbnails) 150.dp else 248.dp)
            .then(modifier)
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { callback ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        callback(cardBounds.boundsInRoot())
                    }
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(if (squareThumbnails) 1f else 16f / 9f)
                .clip(LocalLunariaColors.current.cardShape)
                .background(LocalLunariaColors.current.eclipseCard)
                .border(0.5.dp, LocalLunariaColors.current.cardStroke.copy(alpha = 0.65f), LocalLunariaColors.current.cardShape),
            contentAlignment = Alignment.Center,
        ) {
            if (!card.thumbnailUrl.isNullOrBlank()) {
                AsyncImage(
                    model = card.thumbnailUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (isCurrent && isPlaying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = sonataThemeAccent(),
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = card.title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (card.subtitle.isNotBlank()) {
            Text(
                text = dev.sonata.android.ui.i18n.localizeHomeSubtitle(
                    card.subtitle,
                    card.kind,
                    dev.sonata.android.ui.i18n.LocalSonataStrings.current,
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun DetailScreen(
    detailState: CollectionDetailUiState,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    isDownloading: Boolean = false,
    isSynced: Boolean = false,
    allDownloaded: Boolean = false,
    isSavedInLibrary: Boolean = false,
    isPlaylistShuffleEnabled: Boolean = false,
    isReordering: Boolean = false,
    fullScreenDetailCover: Boolean = true,
    artworkTintedPages: Boolean = true,
    searchQuery: String = "",
    sortOrder: DetailTrackSortOrder = DetailTrackSortOrder.DEFAULT,
    onPlayTrack: (AndroidTrack) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit = { _, _, _ -> },
    onPlayAll: () -> Unit,
    onTogglePlaylistShuffle: () -> Unit,
    onToggleSaveToLibrary: (() -> Unit)? = null,
    onDownloadAll: (() -> Unit)? = null,
    onMoreOptions: (() -> Unit)? = null,
    onOpenArtist: ((String) -> Unit)? = null,
    onMoveTrack: ((fromIndex: Int, toIndex: Int) -> Unit)? = null,
    onRemoveTrack: ((AndroidTrack) -> Unit)? = null,
    onExitReordering: () -> Unit = {},
) {
    val themeTokens = LocalLunariaColors.current
    when (themeTokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonDetailScreen(
                detailState = detailState,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                listState = listState,
                contentPadding = contentPadding,
                isDownloading = isDownloading,
                isSynced = isSynced,
                allDownloaded = allDownloaded,
                isSavedInLibrary = isSavedInLibrary,
                isPlaylistShuffleEnabled = isPlaylistShuffleEnabled,
                isReordering = isReordering,
                fullScreenDetailCover = fullScreenDetailCover,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onPlayAll = onPlayAll,
                onTogglePlaylistShuffle = onTogglePlaylistShuffle,
                onToggleSaveToLibrary = onToggleSaveToLibrary,
                onDownloadAll = onDownloadAll,
                onMoreOptions = onMoreOptions,
                onOpenArtist = onOpenArtist,
                onMoveTrack = onMoveTrack,
                onRemoveTrack = onRemoveTrack,
                onExitReordering = onExitReordering,
                modifier = modifier,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3DetailScreen(
                detailState = detailState,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                listState = listState,
                contentPadding = contentPadding,
                isDownloading = isDownloading,
                isSynced = isSynced,
                allDownloaded = allDownloaded,
                isSavedInLibrary = isSavedInLibrary,
                isPlaylistShuffleEnabled = isPlaylistShuffleEnabled,
                isReordering = isReordering,
                fullScreenDetailCover = fullScreenDetailCover,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onPlayAll = onPlayAll,
                onTogglePlaylistShuffle = onTogglePlaylistShuffle,
                onToggleSaveToLibrary = onToggleSaveToLibrary,
                onDownloadAll = onDownloadAll,
                onMoreOptions = onMoreOptions,
                onOpenArtist = onOpenArtist,
                onMoveTrack = onMoveTrack,
                onRemoveTrack = onRemoveTrack,
                onExitReordering = onExitReordering,
                modifier = modifier,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    LaunchedEffect(isReordering, detailState.loading, detailState.collectionTracks.isEmpty()) {
        if (isReordering && !detailState.loading && detailState.collectionTracks.isEmpty()) {
            onExitReordering()
        }
    }
    val displayedTracks = remember(detailState.collectionTracks, searchQuery, sortOrder) {
        val q = searchQuery.trim().lowercase(java.util.Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            detailState.collectionTracks
        } else {
            detailState.collectionTracks.filter {
                it.title.lowercase(java.util.Locale.ROOT).contains(q) ||
                    it.artist.lowercase(java.util.Locale.ROOT).contains(q)
            }
        }
        when (sortOrder) {
            DetailTrackSortOrder.DEFAULT -> filtered
            DetailTrackSortOrder.DATE_ADDED -> filtered.asReversed()
            DetailTrackSortOrder.TITLE_ASC -> filtered.sortedBy { it.title.lowercase(java.util.Locale.ROOT) }
            DetailTrackSortOrder.TITLE_DESC -> filtered.sortedByDescending { it.title.lowercase(java.util.Locale.ROOT) }
        }
    }
    val collageCoverUrls = remember(detailState.collectionTracks) {
        detailState.collectionTracks.mapNotNull { it.thumbnailUrl?.takeIf(String::isNotBlank) }.distinct().take(4)
    }
    val effectiveReordering = isReordering &&
        onMoveTrack != null &&
        sortOrder == DetailTrackSortOrder.DEFAULT &&
        searchQuery.isBlank()
    val useArtworkTint = artworkTintedPages && !themeTokens.isBasic
    val rawPalette = rememberArtworkPalette(
        artworkUrl = if (useArtworkTint) detailState.collectionCoverUrl else null,
        dark = themeTokens.isDark,
        artPx = HEADER_ART_PX,
    )
    val palette = remember(rawPalette, themeTokens.designTheme, themeTokens.isDark, useArtworkTint) {
        if (!useArtworkTint) {
            rawPalette.copy(
                background = themeTokens.eclipseBase,
                wash = themeTokens.eclipseSurface,
                elevated = themeTokens.eclipseCard,
                accent = themeTokens.petalLavender,
                onBackground = themeTokens.onSurfacePrimary,
                onBackgroundVariant = themeTokens.onSurfaceSecondary,
                divider = themeTokens.cardStroke,
            )
        } else if (!themeTokens.isDark) {
            rawPalette.copy(
                background = androidx.compose.ui.graphics.lerp(
                    rawPalette.background,
                    themeTokens.eclipseBase,
                    0.76f,
                ),
                wash = androidx.compose.ui.graphics.lerp(
                    rawPalette.wash,
                    themeTokens.eclipseSurface,
                    0.66f,
                ),
                elevated = androidx.compose.ui.graphics.lerp(
                    rawPalette.elevated,
                    themeTokens.eclipseCard,
                    0.72f,
                ),
                accent = themeTokens.petalLavender,
                onBackground = themeTokens.onSurfacePrimary,
                onBackgroundVariant = themeTokens.onSurfaceSecondary,
                divider = themeTokens.cardStroke,
            )
        } else {
            rawPalette.copy(
                background = androidx.compose.ui.graphics.lerp(
                    rawPalette.background,
                    themeTokens.eclipseBase,
                    0.60f,
                ),
                wash = androidx.compose.ui.graphics.lerp(
                    rawPalette.wash,
                    themeTokens.eclipseSurface,
                    0.46f,
                ),
                accent = themeTokens.petalLavender,
                onBackground = themeTokens.onSurfacePrimary,
                onBackgroundVariant = themeTokens.onSurfaceSecondary,
                divider = themeTokens.cardStroke,
            )
        }
    }
    // Lush full-page artwork color wash — stays tinted all the way down the tracklist.
    val midWash = remember(palette) {
        androidx.compose.ui.graphics.lerp(palette.wash, palette.background, 0.35f)
    }
    val bottomWash = remember(palette) {
        androidx.compose.ui.graphics.lerp(palette.background, palette.wash, 0.28f)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                if (!useArtworkTint) {
                    Brush.verticalGradient(listOf(themeTokens.eclipseBase, themeTokens.eclipseBase))
                } else {
                    Brush.verticalGradient(
                        0.0f to palette.wash,
                        0.48f to midWash,
                        1.0f to bottomWash,
                    )
                },
            ),
    ) {
        SonataShimmerHost {
            val detailTopInset = contentPadding.calculateTopPadding()
            val stableTrackKeys = remember(displayedTracks) {
                buildStableOccurrenceKeys(displayedTracks.map { it.id })
            }
            val headerItemCount = if (effectiveReordering && detailState.collectionTracks.isNotEmpty()) 2 else 1
            val reorderState = rememberLazyListDragReorderState(
                listState = listState,
                headerItemCount = headerItemCount,
                itemCount = displayedTracks.size,
                onMove = { from, to -> onMoveTrack?.invoke(from, to) },
            )
            LazyColumn(
                state = listState,
                userScrollEnabled = !reorderState.isDragging,
                modifier = Modifier
                    .fillMaxSize()
                    .lazyListDragReorder(
                        state = reorderState,
                        enabled = effectiveReordering && displayedTracks.size > 1,
                        handleSide = DragHandleSide.Start,
                    ),
                contentPadding = PaddingValues(
                    top = 0.dp,
                    bottom = contentPadding.calculateBottomPadding(),
                ),
            ) {
                item(key = "detail_header", contentType = "detail_header") {
                    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                    val subtitleArtist = detailState.collectionSubtitle?.takeIf {
                        it.isNotBlank() &&
                            detailState.collectionKindLabel != "Offline Library" &&
                            detailState.collectionKindLabel != strings.offlineLibrary
                    }
                    dev.sonata.android.ui.screens.BasicDetailHeroHeader(
                        title = detailState.collectionTitle.orEmpty(),
                        subtitle = detailState.collectionSubtitle?.let {
                            dev.sonata.android.ui.i18n.localizeHomeSubtitle(
                                it,
                                uniffi.sonata_android.AndroidHomeCardKind.PLAYLIST,
                                strings,
                            )
                        },
                        kindLabel = detailState.collectionKindLabel?.let {
                            dev.sonata.android.ui.i18n.localizeKindLabel(it, strings)
                        },
                        year = detailState.collectionYear,
                        trackCount = detailState.collectionTracks.size,
                        artworkUrl = detailState.collectionCoverUrl,
                        topInset = detailTopInset,
                        onPlayAll = onPlayAll,
                        isShuffleEnabled = isPlaylistShuffleEnabled,
                        onToggleShuffle = onTogglePlaylistShuffle,
                        onDownloadAll = onDownloadAll?.takeIf { detailState.collectionTracks.isNotEmpty() || isSynced || isDownloading },
                        isDownloading = isDownloading,
                        isSynced = isSynced,
                        allDownloaded = allDownloaded,
                        isSavedInLibrary = isSavedInLibrary,
                        onToggleSaveToLibrary = onToggleSaveToLibrary,
                        onMoreOptions = onMoreOptions,
                        onOpenArtist = subtitleArtist?.let { artist -> { onOpenArtist?.invoke(artist) } },
                        fullScreenDetailCover = fullScreenDetailCover,
                        collageCoverUrls = collageCoverUrls,
                    )
                }

                if (effectiveReordering && detailState.collectionTracks.isNotEmpty()) {
                    item(key = "detail_reorder_banner", contentType = "reorder_banner") {
                        val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(themeTokens.eclipseCard)
                                .border(0.5.dp, themeTokens.cardStroke.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.DragHandle,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = strings.reorderHint,
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                color = palette.onBackgroundVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Box(
                                modifier = Modifier
                                    .clip(CapsulePillShape)
                                    .background(if (themeTokens.isDark) Color.White else Color.Black)
                                    .clickable(onClick = onExitReordering)
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = strings.doneReordering,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (themeTokens.isDark) Color.Black else Color.White,
                                )
                            }
                        }
                    }
                }

                if (detailState.loading && detailState.collectionTracks.isEmpty()) {
                    detailSkeleton(trackRows = 8)
                } else if (detailState.collectionTracks.isEmpty() && detailState.collectionBrowseId == SonataViewModel.DISLIKED_PLAYLIST_ID) {
                    item(key = "detail_disliked_empty", contentType = "empty_message") {
                        val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 40.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.ThumbDown,
                                contentDescription = null,
                                tint = palette.onBackgroundVariant.copy(alpha = 0.65f),
                                modifier = Modifier.size(34.dp),
                            )
                            Text(
                                text = strings.dislikedSongsEmpty,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = palette.onBackground,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = strings.dislikedSongsSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.onBackgroundVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                } else {
                    itemsIndexed(
                        items = displayedTracks,
                        key = { idx, _ -> stableTrackKeys[idx] },
                        contentType = { _, _ -> if (effectiveReordering) "detail_track_reorder" else "detail_track" },
                    ) { idx, track ->
                        val activeId = activeTrackId
                        val current = activeId != null && track.id == activeId
                        if (effectiveReordering) {
                            val rowKey = stableTrackKeys[idx]
                            ReorderableDetailTrackRow(
                                track = track,
                                isCurrent = current,
                                isDragging = reorderState.isItemDragging(rowKey),
                                dragOffsetYProvider = { reorderState.offsetForItem(rowKey) },
                                accentColor = palette.accent,
                                primaryInk = if (themeTokens.isDark) Color.White else MaterialTheme.colorScheme.onBackground,
                                secondaryInk = if (themeTokens.isDark) Color.White.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant,
                                dividerColor = palette.divider,
                                showDivider = themeTokens.isBasic,
                                onRemove = onRemoveTrack?.let { remove -> { remove(track) } },
                            )
                        } else {
                            Column(modifier = Modifier.padding(horizontal = PAGE_GUTTER)) {
                                CompactTrackRow(
                                    track = track,
                                    isCurrent = current,
                                    isPlaying = current && isPlaying,
                                    leadingIndex = idx + 1,
                                    onArtworkWash = themeTokens.isDark,
                                    accentColor = palette.accent,
                                    onClick = { onPlayTrack(track) },
                                    onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                    onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                                )
                                if (themeTokens.isBasic) {
                                    HorizontalDivider(
                                        color = palette.divider.copy(alpha = 0.45f),
                                        thickness = 0.5.dp,
                                        modifier = Modifier.padding(start = 84.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (detailState.collectionTracks.isNotEmpty()) {
                        item(key = "detail_footer", contentType = "detail_footer") {
                            val totalMinutes = remember(detailState.collectionTracks) {
                                val totalSecs = detailState.collectionTracks.sumOf { it.durationSecs?.toLong() ?: 0L }
                                ((totalSecs + 30L) / 60L).coerceAtLeast(0L)
                            }
                            val detailStrings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                            val summaryLine = remember(detailState.collectionTracks.size, totalMinutes, detailStrings) {
                                detailStrings.tracksCountWithDuration(detailState.collectionTracks.size, totalMinutes)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                detailState.collectionYear?.takeIf { it.isNotBlank() }?.let { year ->
                                    Text(
                                        text = year,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.onBackgroundVariant,
                                    )
                                }
                                Text(
                                    text = summaryLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.onBackgroundVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReorderableDetailTrackRow(
    track: AndroidTrack,
    isCurrent: Boolean,
    isDragging: Boolean,
    dragOffsetYProvider: () -> Float,
    accentColor: Color,
    primaryInk: Color,
    secondaryInk: Color,
    dividerColor: Color,
    showDivider: Boolean,
    onRemove: (() -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    val tokens = LocalLunariaColors.current
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val thumbBorder = if (tokens.isDark) Color.White.copy(alpha = 0.16f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)

    Column(
        modifier = Modifier
            .padding(horizontal = PAGE_GUTTER)
            .zIndex(if (isDragging) 4f else 0f)
            .graphicsLayer {
                translationY = dragOffsetYProvider()
                val scale = if (isDragging) 1.02f else 1f
                scaleX = scale
                scaleY = scale
                shadowElevation = if (isDragging) 16f else 0f
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(Shape10)
                .background(if (isDragging) tokens.eclipseCard else Color.Transparent)
                .padding(vertical = 6.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Grab handle (gesture is tracked on the parent LazyColumn so continuous drags never cancel)
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.DragHandle,
                    contentDescription = strings.reorderSongs,
                    tint = if (isDragging) accentColor else secondaryInk,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(Shape10)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, thumbBorder, Shape10),
                contentAlignment = Alignment.Center,
            ) {
                val thumb = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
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
                        tint = secondaryInk,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.sp,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (isCurrent) accentColor else primaryInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.5.sp),
                    color = secondaryInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onRemove != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onRemove()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = dev.sonata.android.ui.components.TrackTrashIcon,
                        contentDescription = strings.removeFromPlaylist,
                        tint = secondaryInk,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        if (showDivider && !isDragging) {
            HorizontalDivider(
                color = dividerColor,
                thickness = 0.5.dp,
                modifier = Modifier.padding(start = 84.dp),
            )
        }
    }
}
