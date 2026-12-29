/*
 * Material 3 Expressive Home & Explore screens.
 */
package dev.sonata.android.ui.themes.material3

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.sonata.android.HomeShelfLayout
import dev.sonata.android.MoodCategoryPlatformTile
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.TrackScrollActivity
import dev.sonata.android.VideoShelfCard
import dev.sonata.android.classifyHomeShelfLayout
import dev.sonata.android.collectHomeMoodFallbackArt
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.HOME_TRACK_ROWS
import dev.sonata.android.HomeChartCard
import dev.sonata.android.HomeChartTrack
import dev.sonata.android.orderedHomeShelves
import dev.sonata.android.ui.i18n.homeChart
import dev.sonata.android.ui.i18n.localizeHomeSubtitle
import dev.sonata.android.ui.i18n.localizeShelfTitle
import dev.sonata.android.resolveShelfTrackItems
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.SonataShimmerHost
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.components.MoodCoverArtwork
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.feedSkeleton
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.player.CardCanvasSurface
import dev.sonata.android.ui.player.rememberCardCanvas
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.trackColumnWidth
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.displayName
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import java.util.Calendar

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun Material3HomeScreen(
    homeState: HomeExploreUiState,
    libraryState: LibraryUiState,
    authState: AuthUiState,
    serversState: ServersSourcesUiState,
    activeTrackId: String?,
    isPlaying: Boolean,
    settings: SonataSettingsState,
    listState: LazyListState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    onRefresh: () -> Unit,
    onSignIn: () -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    onCardLongClick: (AndroidHomeCard, String?, Boolean, Rect?) -> Unit,
    onOpenCard: (AndroidHomeCard, List<AndroidTrack>) -> Unit,
    onOpenPlaylist: (AndroidPlaylist) -> Unit,
    onOpenPinnedCollection: (PinnedCollectionEntry) -> Unit,
    onOpenMood: (String) -> Unit,
    onOpenMoodCategory: (String, String, String) -> Unit,
    onShowAllMoods: () -> Unit,
    onStartPersonalStation: () -> Unit,
    onStartDiscoveryStation: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current

    val greeting = remember(strings) {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        when {
            hour in 5..11 -> strings.greetingMorning
            hour in 12..17 -> strings.greetingAfternoon
            else -> strings.greetingEvening
        }
    }

    val quickResumeTracks = remember(libraryState.lastPlayedTracks, homeState.shelves, homeState.tracks) {
        libraryState.lastPlayedTracks
            .ifEmpty { homeState.shelves.flatMap { it.tracks }.ifEmpty { homeState.tracks } }
            .distinctBy { it.id }
            .take(6)
    }

    val featuredPair = remember(homeState.shelves, homeState.tracks) {
        homeState.shelves.flatMap { shelf ->
            shelf.cards
                .filter { it.kind != AndroidHomeCardKind.MOOD && !it.thumbnailUrl.isNullOrBlank() }
                .map { it to shelf.tracks }
        }.firstOrNull()
    }

    val shelves = remember(homeState.shelves) {
        orderedHomeShelves(homeState.shelves)
            .filter { it.cards.any { c -> c.kind != AndroidHomeCardKind.MOOD } || it.tracks.isNotEmpty() }
            .distinctBy { it.title.trim().lowercase() }
    }

    val effectivePadding = PaddingValues(
        top = contentPadding.calculateTopPadding() + 56.dp,
        bottom = contentPadding.calculateBottomPadding() + 28.dp,
    )

    TrackScrollActivity(listState)

    PullToRefreshBox(
        isRefreshing = homeState.refreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        if (homeState.loading && homeState.shelves.isEmpty() && homeState.tracks.isEmpty()) {
            SonataShimmerHost {
                LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = effectivePadding) {
                    feedSkeleton(sections = 3)
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = effectivePadding,
            ) {
                // 1. Expressive Time-of-Day Greeting + Active Provider Subtitle
                item(key = "m3_home_greeting", contentType = "greeting") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = greeting,
                            style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.ExtraBold),
                            color = scheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!serversState.personalOnlyMode && authState.signedIn) {
                            Text(
                                text = authState.activeProvider.displayName(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // 2. 2-Column Tonal Quick-Resume Grid
                if (quickResumeTracks.isNotEmpty() && !settings.hideRecents) {
                    item(key = "m3_quick_resume", contentType = "quick_resume") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            quickResumeTracks.chunked(2).forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    pair.forEach { tr ->
                                        M3QuickResumeTile(
                                            track = tr,
                                            isActive = tr.id == activeTrackId,
                                            onClick = { onPlayTrack(tr, quickResumeTracks) },
                                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // 3. Expressive Featured Hero Card
                if (featuredPair != null && !settings.hideTopPicks) {
                    item(key = "m3_featured_hero", contentType = "featured_hero") {
                        val (card, shelfTracks) = featuredPair
                        M3FeaturedHeroCard(
                            card = card,
                            shelfTracks = shelfTracks,
                            animatedArtwork = settings.animatedArtwork,
                            reduceAnimation = settings.reduceAnimation,
                            onOpen = { onOpenCard(card, shelfTracks) },
                            onPlay = {
                                card.track?.let { onPlayTrack(it, shelfTracks) }
                                    ?: onOpenCard(card, shelfTracks)
                            },
                            onLongClick = { bounds -> onCardLongClick(card, null, true, bounds) },
                        )
                    }
                }

                // 4. Find Your Mood (Home-only: exactly 2 side-by-side full-width cards + "See all")
                if (!settings.hideHomeMoods && !serversState.personalOnlyMode && homeState.moodCategories.isNotEmpty()) {
                    item(key = "m3_moods_hdr", contentType = "section_hdr") {
                        SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                        M3SectionHeader(
                            title = strings.findYourMood,
                            actionLabel = strings.seeAll,
                            onClick = onShowAllMoods,
                        )
                    }
                    item(key = "m3_moods_row", contentType = "moods_row") {
                        val moodPreviewItems = remember(homeState.moodCategories) {
                            homeState.moodCategories.take(2)
                        }
                        val moodFallbackArt = remember(homeState.shelves, homeState.exploreShelves, libraryState.lastPlayedTracks) {
                            collectHomeMoodFallbackArt(
                                shelves = homeState.shelves,
                                exploreShelves = homeState.exploreShelves,
                                tracks = libraryState.lastPlayedTracks,
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            moodPreviewItems.forEachIndexed { idx, cat ->
                                val title = localizeMoodTitle(cat.title, strings)
                                MoodCategoryPlatformTile(
                                    titleOrId = cat.title,
                                    displayTitle = title,
                                    artworkUrl = cat.thumbnailUrl,
                                    fallbackArtworkUrl = moodFallbackArt.getOrNull(idx % moodFallbackArt.size.coerceAtLeast(1)),
                                    animated = settings.animatedArtwork,
                                    slotIndex = idx,
                                    onClick = {
                                        if (cat.browseId.isNotBlank()) {
                                            onOpenMoodCategory(cat.title, cat.browseId, cat.params)
                                        } else {
                                            onOpenMood(cat.title)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (moodPreviewItems.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                // 5. Pinned Collections & Playlists
                if (libraryState.pinnedCollections.isNotEmpty()) {
                    item(key = "m3_pinned_hdr", contentType = "section_hdr") {
                        M3SectionHeader(title = strings.pinned)
                    }
                    item(key = "m3_pinned_row", contentType = "shelf_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(libraryState.pinnedCollections, key = { "m3pin_${it.id}" }) { entry ->
                                M3GalleryCard(
                                    title = entry.title,
                                    subtitle = entry.subtitle,
                                    artworkUrl = entry.coverUrl,
                                    onClick = { onOpenPinnedCollection(entry) },
                                    onLongClick = null,
                                )
                            }
                        }
                    }
                }

                if (serversState.personalOnlyMode && libraryState.playlists.isNotEmpty()) {
                    item(key = "m3_pl_hdr", contentType = "section_hdr") {
                        M3SectionHeader(title = strings.playlists)
                    }
                    item(key = "m3_pl_row", contentType = "shelf_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(libraryState.playlists.take(10), key = { "m3pl_${it.id}" }) { pl ->
                                M3GalleryCard(
                                    title = pl.name,
                                    subtitle = strings.playlistLabel,
                                    artworkUrl = pl.thumbnailUrl,
                                    onClick = { onOpenPlaylist(pl) },
                                    onLongClick = null,
                                )
                            }
                        }
                    }
                }

                // 6. Expressive Carousels & 4-row Track Pagers
                shelves.forEachIndexed { sIdx, shelf ->
                    val galleryCards = shelf.cards.filter { card ->
                        card.kind != AndroidHomeCardKind.MOOD &&
                            (!settings.hideHomeVideos || card.kind != AndroidHomeCardKind.VIDEO)
                    }
                    val layout = classifyHomeShelfLayout(shelf, galleryCards)
                    val listTracks = resolveShelfTrackItems(shelf)
                    val ranked = homeChart(shelf.title) != null
                    val isTopPickShelf = ranked || sIdx == 0 ||
                        "pick" in shelf.title.lowercase() ||
                        "seçilen" in shelf.title.lowercase() ||
                        "выбор" in shelf.title.lowercase() ||
                        "подбор" in shelf.title.lowercase() ||
                        "для вас" in shelf.title.lowercase()
                    val cardWidth = if (isTopPickShelf) 172.dp else 148.dp
                    if (layout == HomeShelfLayout.LIST && listTracks.isNotEmpty()) {
                        val trackColumns = listTracks.chunked(HOME_TRACK_ROWS)
                        item(key = "m3s_list_${sIdx}_${shelf.title}", contentType = "track_group") {
                            val colWidth = trackColumnWidth(LocalConfiguration.current.screenWidthDp.dp)
                            val rowState = rememberLazyListState()
                            val snap = rememberSnapFlingBehavior(lazyListState = rowState)
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                            M3SectionHeader(title = localizeShelfTitle(shelf.title, strings))
                            LazyRow(
                                state = rowState,
                                flingBehavior = snap,
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = trackColumns,
                                    key = { cIdx, col -> "m3sl_${sIdx}_${cIdx}_${col.firstOrNull()?.id.orEmpty()}" },
                                ) { page, colTracks ->
                                    Column(modifier = Modifier.width(colWidth)) {
                                        colTracks.forEachIndexed { tIdx, tr ->
                                            HomeChartTrack(ranked, page, tIdx) {
                                                M3ExpressiveTrackRow(
                                                    track = tr,
                                                    isCurrent = tr.id == activeTrackId,
                                                    isPlaying = isPlaying,
                                                    onClick = { onPlayTrack(tr, listTracks) },
                                                    onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                                    onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                                    showLikeButton = false,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (galleryCards.isNotEmpty()) {
                        val isVideoShelf = layout == HomeShelfLayout.VIDEO
                        item(key = "m3s_hdr_${sIdx}_${shelf.title}", contentType = "section_hdr") {
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                            M3SectionHeader(title = localizeShelfTitle(shelf.title, strings))
                        }
                        item(key = "m3s_row_${sIdx}_${shelf.title}", contentType = "shelf_row") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(galleryCards, key = { _, c -> "m3c_${sIdx}_${c.id}_${c.title}" }) { index, card ->
                                    val dispatchCard = if (isVideoShelf && card.track != null && card.kind != AndroidHomeCardKind.VIDEO) {
                                        card.copy(kind = AndroidHomeCardKind.VIDEO)
                                    } else {
                                        card
                                    }
                                    HomeChartCard(ranked && !isVideoShelf, index) {
                                        if (isVideoShelf) {
                                            val isCurrent = activeTrackId != null && card.track?.id == activeTrackId
                                            VideoShelfCard(
                                                card = card,
                                                isCurrent = isCurrent,
                                                isPlaying = isCurrent && isPlaying,
                                                onClick = { onOpenCard(dispatchCard, shelf.tracks) },
                                                onLongClick = { bounds ->
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    onCardLongClick(dispatchCard, strings.videos, false, bounds)
                                                },
                                                squareThumbnails = settings.squareVideoThumbnails,
                                            )
                                        } else {
                                            M3GalleryCard(
                                                title = card.title,
                                                subtitle = localizeHomeSubtitle(card.subtitle, card.kind, strings),
                                                artworkUrl = card.effectiveArtworkAt(CARD_ART_PX),
                                                isCircle = card.kind == AndroidHomeCardKind.ARTIST,
                                                onClick = { onOpenCard(dispatchCard, shelf.tracks) },
                                                onLongClick = { bounds ->
                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    onCardLongClick(card, null, false, bounds)
                                                },
                                                modifier = Modifier.width(cardWidth),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (shelf.tracks.isNotEmpty()) {
                        item(key = "m3st_group_${sIdx}_${shelf.title}", contentType = "track_group") {
                            M3SectionHeader(title = localizeShelfTitle(shelf.title, strings))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER),
                            ) {
                                shelf.tracks.take(5).forEach { tr ->
                                    M3ExpressiveTrackRow(
                                        track = tr,
                                        isCurrent = tr.id == activeTrackId,
                                        isPlaying = isPlaying,
                                        onClick = { onPlayTrack(tr, shelf.tracks) },
                                        onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                        onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun M3QuickResumeTile(
    track: AndroidTrack,
    isActive: Boolean,
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val shape = RoundedCornerShape(16.dp)
    val artReq = rememberArtworkRequest(track.effectiveArtworkAt(ROW_ART_PX), ROW_ART_PX, ROW_ART_PX)
    val containerColor = if (isActive) scheme.secondaryContainer else scheme.surfaceContainerHigh
    val contentColor = if (isActive) scheme.onSecondaryContainer else scheme.onSurface

    Surface(
        shape = shape,
        color = containerColor,
        tonalElevation = if (isActive) 2.dp else 1.dp,
        modifier = modifier
            .height(58.dp)
            .onGloballyPositioned { bounds.coordinates = it }
            .clip(shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(bounds.boundsInRoot())
                },
            ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .background(scheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                if (artReq != null) {
                    AsyncImage(
                        model = artReq,
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = if (isActive) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Text(
                text = track.title,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun M3FeaturedHeroCard(
    card: AndroidHomeCard,
    shelfTracks: List<AndroidTrack>,
    animatedArtwork: Boolean,
    reduceAnimation: Boolean,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onLongClick: (Rect?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val artUrl = remember(card.id, card.thumbnailUrl) { card.effectiveArtworkAt(HEADER_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 640, 400)
    val cardCanvas = rememberCardCanvas(
        card = card,
        shelfTracks = shelfTracks,
        animatedArtwork = animatedArtwork,
        reduceAnimation = reduceAnimation,
    )

    Surface(
        shape = M3HeroShape,
        color = scheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp)
            .height(224.dp)
            .onGloballyPositioned { bounds.coordinates = it }
            .clip(M3HeroShape)
            .combinedClickable(
                onClick = onOpen,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(bounds.boundsInRoot())
                },
            ),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (artReq != null) {
                AsyncImage(
                    model = artReq,
                    contentDescription = card.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (cardCanvas != null && animatedArtwork && !reduceAnimation) {
                CardCanvasSurface(
                    media = cardCanvas,
                    isVisible = true,
                    reduceAnimation = reduceAnimation,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0f to scheme.scrim.copy(alpha = 0.80f),
                            0.62f to scheme.scrim.copy(alpha = 0.46f),
                            1f to scheme.scrim.copy(alpha = 0.14f),
                        ),
                    ),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth(0.74f)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(scheme.tertiaryContainer)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = strings.featuredLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = scheme.onTertiaryContainer,
                    )
                }
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (card.subtitle.isNotBlank()) {
                    Text(
                        text = localizeHomeSubtitle(card.subtitle, card.kind, strings),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            FloatingActionButton(
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPlay()
                },
                shape = RoundedCornerShape(16.dp),
                containerColor = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer,
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 2.dp,
                    pressedElevation = 4.dp,
                ),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .size(56.dp),
            ) {
                Icon(
                    imageVector = SonataIcons.Play,
                    contentDescription = strings.play,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun M3GalleryCard(
    title: String,
    subtitle: String,
    artworkUrl: String?,
    onClick: () -> Unit,
    onLongClick: ((Rect?) -> Unit)?,
    modifier: Modifier = Modifier.width(148.dp),
    isCircle: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val artReq = rememberArtworkRequest(artworkUrl.artworkAt(CARD_ART_PX), 360, 360)
    val shape = if (isCircle) CircleShape else M3CardShape

    Column(
        modifier = modifier
            .onGloballyPositioned { bounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { cb ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        cb(bounds.boundsInRoot())
                    }
                },
            ),
        horizontalAlignment = if (isCircle) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(shape)
                .then(
                    if (artReq == null) {
                        Modifier.background(scheme.surfaceContainerHigh)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (artReq != null) {
                AsyncImage(
                    model = artReq,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = if (isCircle) SonataIcons.Person else SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = scheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (isCircle) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (isCircle) TextAlign.Center else TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Material3ExploreScreen(
    homeState: HomeExploreUiState,
    personalOnlyMode: Boolean,
    lastPlayedTracks: List<AndroidTrack>,
    activeTrack: AndroidTrack?,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    appLanguage: AppLanguage,
    onRefresh: () -> Unit,
    onOpenMood: (String) -> Unit,
    onOpenMoodCategory: (String, String, String) -> Unit,
    onOpenCard: (AndroidHomeCard, List<AndroidTrack>) -> Unit,
    onCardLongClick: (AndroidHomeCard, Rect?) -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit,
    onStartQuickRadio: (AndroidTrack?) -> Unit,
    onStartPersonalStation: () -> Unit,
    onStartDiscoveryStation: () -> Unit,
    modifier: Modifier = Modifier,
    animatedArtwork: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val topPadding = contentPadding.calculateTopPadding() + 54.dp

    val shelves = remember(homeState.exploreShelves, homeState.radioMixShelves, homeState.shelves) {
        val combined = ArrayList<AndroidHomeShelf>(
            homeState.exploreShelves.size + homeState.radioMixShelves.size + homeState.shelves.size,
        )
        val seen = HashSet<String>()
        for (shelf in homeState.exploreShelves + homeState.radioMixShelves + homeState.shelves) {
            val key = shelf.title.trim().lowercase()
            if (key.isNotBlank() &&
                "forgotten" !in key && "unutulan" !in key && "забыт" !in key &&
                seen.add(key)
            ) {
                combined.add(shelf)
            }
        }
        orderedHomeShelves(combined)
    }

    TrackScrollActivity(listState)
    PullToRefreshBox(
        isRefreshing = homeState.refreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = topPadding,
                bottom = contentPadding.calculateBottomPadding() + 28.dp,
            ),
        ) {
            item(key = "m3_explore_hdr", contentType = "explore_header") {
                    Text(
                        text = strings.exploreHeading,
                        style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.ExtraBold),
                        color = scheme.onBackground,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                    )
                }

                // Full Explore shelves from all providers (flat Top Songs, Top Worldwide, Top Artists, Playlists, Mixes, Albums, Releases)
                shelves.forEachIndexed { sIdx, shelf ->
                    val galleryCards = shelf.cards.filter { it.kind != AndroidHomeCardKind.MOOD }
                    val layout = classifyHomeShelfLayout(shelf, galleryCards)
                    val listTracks = resolveShelfTrackItems(shelf)
                    val ranked = homeChart(shelf.title) != null
                    val cardWidth = if (ranked || sIdx == 0) 164.dp else 148.dp
                    if (layout == HomeShelfLayout.LIST && listTracks.isNotEmpty()) {
                        val trackColumns = listTracks.chunked(HOME_TRACK_ROWS)
                        item(key = "m3e_list_${sIdx}_${shelf.title}", contentType = "track_group") {
                            val colWidth = trackColumnWidth(LocalConfiguration.current.screenWidthDp.dp)
                            val rowState = rememberLazyListState()
                            val snap = rememberSnapFlingBehavior(lazyListState = rowState)
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                            M3SectionHeader(title = localizeShelfTitle(shelf.title, strings))
                            LazyRow(
                                state = rowState,
                                flingBehavior = snap,
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = trackColumns,
                                    key = { cIdx, col -> "m3el_${sIdx}_${cIdx}_${col.firstOrNull()?.id.orEmpty()}" },
                                ) { page, colTracks ->
                                    Column(modifier = Modifier.width(colWidth)) {
                                        colTracks.forEachIndexed { tIdx, tr ->
                                            val globalIdx = page * HOME_TRACK_ROWS + tIdx + 1
                                            HomeChartTrack(ranked, page, tIdx) {
                                                M3ExpressiveTrackRow(
                                                    track = tr,
                                                    isCurrent = tr.id == activeTrackId,
                                                    isPlaying = isPlaying,
                                                    onClick = { onPlayTrack(tr, listTracks) },
                                                    onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                                    onLongClick = { bounds -> onTrackLongClick(tr, globalIdx, bounds) },
                                                    showLikeButton = false,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (galleryCards.isNotEmpty()) {
                        val isVideoShelf = layout == HomeShelfLayout.VIDEO
                        item(key = "m3e_hdr_${sIdx}_${shelf.title}", contentType = "section_hdr") {
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                            M3SectionHeader(title = localizeShelfTitle(shelf.title, strings))
                        }
                        item(key = "m3e_row_${sIdx}_${shelf.title}", contentType = "shelf_row") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = galleryCards,
                                    key = { cIdx, c -> "m3ec_${sIdx}_${cIdx}_${c.id}_${c.title}" },
                                ) { index, card ->
                                    val dispatchCard = if (isVideoShelf && card.track != null && card.kind != AndroidHomeCardKind.VIDEO) {
                                        card.copy(kind = AndroidHomeCardKind.VIDEO)
                                    } else {
                                        card
                                    }
                                    HomeChartCard(ranked && !isVideoShelf, index) {
                                        if (isVideoShelf) {
                                            val isCurrent = activeTrackId != null && card.track?.id == activeTrackId
                                            VideoShelfCard(
                                                card = card,
                                                isCurrent = isCurrent,
                                                isPlaying = isCurrent && isPlaying,
                                                onClick = { onOpenCard(dispatchCard, shelf.tracks) },
                                                onLongClick = { bounds -> onCardLongClick(dispatchCard, bounds) },
                                            )
                                        } else {
                                            M3GalleryCard(
                                                title = card.title,
                                                subtitle = localizeHomeSubtitle(card.subtitle, card.kind, strings),
                                                artworkUrl = card.effectiveArtworkAt(CARD_ART_PX),
                                                isCircle = card.kind == AndroidHomeCardKind.ARTIST,
                                                onClick = { onOpenCard(dispatchCard, shelf.tracks) },
                                                onLongClick = { bounds -> onCardLongClick(card, bounds) },
                                                modifier = Modifier.width(cardWidth),
                                            )
                                        }
                                    }
                                }
                        }
                    }
                }
            }
        }
    }
}
