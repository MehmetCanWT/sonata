/*
 * Material 3 Expressive Home & Explore screens.
 */
package dev.sonata.android.ui.themes.material3

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.shadow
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
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.TrackScrollActivity
import dev.sonata.android.VideoShelfCard
import dev.sonata.android.classifyHomeShelfLayout
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.mergeNewReleaseShelves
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
import dev.sonata.android.ui.feedSkeleton
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.localizeMoodTitle
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.screens.RadioMixesScreen
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.trackColumnWidth
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.displayName
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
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
        mergeNewReleaseShelves(homeState.shelves)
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
                // 1. Expressive Time-of-Day Greeting + Active Provider Pill
                item(key = "m3_home_greeting", contentType = "greeting") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = greeting,
                            style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.ExtraBold),
                            color = scheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (!serversState.personalOnlyMode && authState.signedIn) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(scheme.secondaryContainer)
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    text = authState.activeProvider.displayName(),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = scheme.onSecondaryContainer,
                                    maxLines = 1,
                                )
                            }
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
                            onOpen = { onOpenCard(card, shelfTracks) },
                            onPlay = {
                                card.track?.let { onPlayTrack(it, shelfTracks) }
                                    ?: onOpenCard(card, shelfTracks)
                            },
                            onLongClick = { bounds -> onCardLongClick(card, null, true, bounds) },
                        )
                    }
                }

                // 4. Find Your Mood bespoke artwork shelf (category filter chips removed from Home)
                if (!settings.hideHomeMoods && homeState.moodCategories.isNotEmpty()) {
                    item(key = "m3_moods_hdr", contentType = "section_hdr") {
                        SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                        M3SectionHeader(
                            title = strings.findYourMood,
                            onClick = onShowAllMoods,
                        )
                    }
                    item(key = "m3_moods_row", contentType = "moods_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(homeState.moodCategories.take(16), key = { _, it -> "m3m_${it.title}" }) { idx, cat ->
                                val title = localizeMoodTitle(cat.title, strings)
                                Box(
                                    modifier = Modifier
                                        .width(156.dp)
                                        .height(98.dp)
                                        .clip(M3CardShape)
                                        .clickable {
                                            if (cat.browseId.isNotBlank()) {
                                                onOpenMoodCategory(cat.title, cat.browseId, cat.params)
                                            } else {
                                                onOpenMood(cat.title)
                                            }
                                        },
                                ) {
                                    MoodCoverArtwork(
                                        titleOrId = cat.title,
                                        animated = settings.animatedArtwork,
                                        slotIndex = idx,
                                        modifier = Modifier.fillMaxSize(),
                                        contentDescription = title,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                Brush.verticalGradient(
                                                    0f to Color.Transparent,
                                                    0.45f to Color(0xFF100E16).copy(alpha = 0.24f),
                                                    1f to Color(0xFF100E16).copy(alpha = 0.80f),
                                                ),
                                            ),
                                    )
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = Color.White,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(horizontal = 12.dp, vertical = 9.dp),
                                    )
                                }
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

                // 6. Expressive Carousels & BitChord-aligned 4-row Track Pagers
                shelves.forEachIndexed { sIdx, shelf ->
                    val galleryCards = shelf.cards.filter { card ->
                        card.kind != AndroidHomeCardKind.MOOD &&
                            (!settings.hideHomeVideos || card.kind != AndroidHomeCardKind.VIDEO)
                    }
                    val layout = classifyHomeShelfLayout(shelf, galleryCards)
                    val listTracks = resolveShelfTrackItems(shelf)
                    val isTopPickShelf = sIdx == 0 || "pick" in shelf.title.lowercase() || "seçilen" in shelf.title.lowercase()
                    val cardWidth = if (isTopPickShelf) 172.dp else 148.dp
                    if (layout == HomeShelfLayout.LIST && listTracks.isNotEmpty()) {
                        val trackColumns = listTracks.chunked(4)
                        item(key = "m3s_list_${sIdx}_${shelf.title}", contentType = "track_group") {
                            val colWidth = trackColumnWidth(LocalConfiguration.current.screenWidthDp.dp)
                            val rowState = rememberLazyListState()
                            val snap = rememberSnapFlingBehavior(lazyListState = rowState)
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                            M3SectionHeader(title = shelf.title)
                            LazyRow(
                                state = rowState,
                                flingBehavior = snap,
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = trackColumns,
                                    key = { cIdx, col -> "m3sl_${sIdx}_${cIdx}_${col.firstOrNull()?.id.orEmpty()}" },
                                ) { _, colTracks ->
                                    Surface(
                                        shape = M3HeroShape,
                                        color = scheme.surfaceContainerLow,
                                        modifier = Modifier.width(colWidth),
                                    ) {
                                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                            colTracks.forEach { tr ->
                                                M3ExpressiveTrackRow(
                                                    track = tr,
                                                    isCurrent = tr.id == activeTrackId,
                                                    isPlaying = isPlaying,
                                                    onClick = { onPlayTrack(tr, listTracks) },
                                                    onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                                    onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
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
                            M3SectionHeader(title = shelf.title)
                        }
                        item(key = "m3s_row_${sIdx}_${shelf.title}", contentType = "shelf_row") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(galleryCards, key = { c -> "m3c_${sIdx}_${c.id}_${c.title}" }) { card ->
                                    val dispatchCard = if (isVideoShelf && card.track != null && card.kind != AndroidHomeCardKind.VIDEO) {
                                        card.copy(kind = AndroidHomeCardKind.VIDEO)
                                    } else {
                                        card
                                    }
                                    if (isVideoShelf) {
                                        val isCurrent = activeTrackId != null && card.track?.id == activeTrackId
                                        VideoShelfCard(
                                            card = card,
                                            isCurrent = isCurrent,
                                            isPlaying = isCurrent && isPlaying,
                                            onClick = { onOpenCard(dispatchCard, shelf.tracks) },
                                            onLongClick = { bounds ->
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onCardLongClick(dispatchCard, strings.videos.uppercase(), false, bounds)
                                            },
                                            squareThumbnails = settings.squareVideoThumbnails,
                                        )
                                    } else {
                                        M3GalleryCard(
                                            title = card.title,
                                            subtitle = card.subtitle,
                                            artworkUrl = card.thumbnailUrl,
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
                    } else if (shelf.tracks.isNotEmpty()) {
                        item(key = "m3st_group_${sIdx}_${shelf.title}", contentType = "track_group") {
                            M3SectionHeader(title = shelf.title)
                            Surface(
                                shape = M3HeroShape,
                                color = scheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER),
                            ) {
                                Column(modifier = Modifier.padding(vertical = 6.dp)) {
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
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun M3QuickResumeTile(
    track: AndroidTrack,
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val shape = RoundedCornerShape(16.dp)
    val artReq = rememberArtworkRequest(track.thumbnailUrl.artworkAt(ROW_ART_PX), ROW_ART_PX, ROW_ART_PX)

    Row(
        modifier = modifier
            .height(58.dp)
            .onGloballyPositioned { bounds.coordinates = it }
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.30f), shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(bounds.boundsInRoot())
                },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Text(
            text = track.title,
            style = MaterialTheme.typography.labelLarge,
            color = scheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun M3FeaturedHeroCard(
    card: AndroidHomeCard,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onLongClick: (Rect?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val artReq = rememberArtworkRequest(card.thumbnailUrl.artworkAt(HEADER_ART_PX), 640, 400)

    val tokens = LocalLunariaColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp)
            .height(224.dp)
            .onGloballyPositioned { bounds.coordinates = it }
            .clip(M3HeroShape)
            .background(scheme.surfaceContainerHigh)
            .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.32f), M3HeroShape)
            .combinedClickable(
                onClick = onOpen,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(bounds.boundsInRoot())
                },
            ),
    ) {
        if (artReq != null) {
            AsyncImage(
                model = artReq,
                contentDescription = card.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0f to Color(0xFF100E16).copy(alpha = 0.80f),
                        0.62f to Color(0xFF100E16).copy(alpha = 0.46f),
                        1f to Color(0xFF100E16).copy(alpha = 0.14f),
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
                    text = card.subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .size(52.dp)
                .shadow(12.dp, RoundedCornerShape(18.dp), clip = false, ambientColor = tokens.activeGlowColor, spotColor = tokens.activeGlowColor)
                .clip(RoundedCornerShape(18.dp))
                .background(scheme.primary)
                .border(0.75.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(18.dp))
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onPlay()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SonataIcons.Play,
                contentDescription = strings.play,
                tint = scheme.onPrimary,
                modifier = Modifier.size(24.dp),
            )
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
                .background(scheme.surfaceContainerHigh)
                .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.28f), shape),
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
    var selectedSegment by remember { mutableIntStateOf(0) }
    val topPadding = contentPadding.calculateTopPadding() + 54.dp

    if (selectedSegment == 1 && !personalOnlyMode) {
        Box(modifier = modifier.fillMaxSize()) {
            RadioMixesScreen(
                homeShelves = homeState.shelves,
                radioMixShelves = homeState.radioMixShelves,
                activeTrack = activeTrack,
                contentPadding = PaddingValues(
                    top = topPadding + 56.dp,
                    bottom = contentPadding.calculateBottomPadding() + 28.dp,
                ),
                onStartQuickRadio = { onStartQuickRadio(activeTrack) },
                onCardClick = { card -> onOpenCard(card, emptyList()) },
                onCardLongClick = onCardLongClick,
                onMoodQueryClick = { title, query -> onOpenMood(title.ifBlank { query }) },
                listState = listState,
                lastPlayedTracks = lastPlayedTracks,
                refreshing = homeState.refreshing,
                onRefresh = onRefresh,
                onStartTrackRadio = { tr -> onStartQuickRadio(tr) },
                onStartPersonalStation = onStartPersonalStation,
                onStartDiscoveryStation = onStartDiscoveryStation,
                personalOnlyMode = personalOnlyMode,
                appLanguage = appLanguage,
                animatedArtwork = animatedArtwork,
            )
            M3ExploreSegmentedBar(
                selectedSegment = selectedSegment,
                onSelect = { selectedSegment = it },
                modifier = Modifier.padding(top = topPadding),
            )
        }
        return
    }

    val shelves = remember(homeState.exploreShelves, homeState.shelves) {
        if (homeState.exploreShelves.isNotEmpty()) homeState.exploreShelves else homeState.shelves
    }
    val viralTracks = remember(shelves, homeState.tracks) {
        shelves.flatMap { it.tracks }.ifEmpty { homeState.tracks }.distinctBy { it.id }.take(8)
    }

    TrackScrollActivity(listState)
    PullToRefreshBox(
        isRefreshing = homeState.refreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val cols = if (maxWidth >= 600.dp) 3 else 2
            val moodRows = remember(homeState.moodCategories, cols) {
                homeState.moodCategories.chunked(cols)
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = topPadding,
                    bottom = contentPadding.calculateBottomPadding() + 28.dp,
                ),
            ) {
                item(key = "m3_explore_hdr") {
                    Text(
                        text = strings.exploreHeading,
                        style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.ExtraBold),
                        color = scheme.onBackground,
                        modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                    )
                    if (!personalOnlyMode) {
                        M3ExploreSegmentedBar(
                            selectedSegment = selectedSegment,
                            onSelect = { selectedSegment = it },
                        )
                    }
                }

                if (moodRows.isNotEmpty()) {
                    item(key = "m3_explore_moods_hdr") {
                        M3SectionHeader(title = strings.findYourMood)
                    }
                    itemsIndexed(moodRows, key = { idx, _ -> "m3_mood_row_$idx" }) { rIdx, pair ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            pair.forEachIndexed { colIdx, cat ->
                                val moodTitle = localizeMoodTitle(cat.title, strings)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(86.dp)
                                        .clip(RoundedCornerShape(20.dp))
                                        .clickable {
                                            if (cat.browseId.isNotBlank()) {
                                                onOpenMoodCategory(cat.title, cat.browseId, cat.params)
                                            } else {
                                                onOpenMood(cat.title)
                                            }
                                        },
                                ) {
                                    MoodCoverArtwork(
                                        titleOrId = cat.title,
                                        animated = animatedArtwork,
                                        slotIndex = rIdx * cols + colIdx,
                                        modifier = Modifier.fillMaxSize(),
                                        contentDescription = moodTitle,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                Brush.verticalGradient(
                                                    0f to Color.Transparent,
                                                    0.45f to Color(0xFF100E16).copy(alpha = 0.24f),
                                                    1f to Color(0xFF100E16).copy(alpha = 0.80f),
                                                ),
                                            ),
                                    )
                                    Text(
                                        text = moodTitle,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = Color.White,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                    )
                                }
                            }
                            repeat((cols - pair.size).coerceAtLeast(0)) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }

                if (viralTracks.isNotEmpty()) {
                    item(key = "m3_explore_viral") {
                        SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                        M3SectionHeader(title = strings.trendingViralHits)
                        Surface(
                            shape = M3HeroShape,
                            color = scheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER),
                        ) {
                            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                viralTracks.forEachIndexed { idx, tr ->
                                    M3ExpressiveTrackRow(
                                        track = tr,
                                        isCurrent = tr.id == activeTrackId,
                                        isPlaying = isPlaying,
                                        indexBadge = idx + 1,
                                        onClick = { onPlayTrack(tr, viralTracks) },
                                        onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                        onLongClick = { bounds -> onTrackLongClick(tr, idx + 1, bounds) },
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

@Composable
private fun M3ExploreSegmentedBar(
    selectedSegment: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val items = listOf(strings.exploreSegmentExplore, strings.exploreSegmentRadio)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
            .clip(CircleShape)
            .background(scheme.surfaceContainerHigh)
            .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.35f), CircleShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items.forEachIndexed { idx, label ->
            val selected = idx == selectedSegment
            val pillBg by animateColorAsState(
                targetValue = if (selected) scheme.secondaryContainer else Color.Transparent,
                animationSpec = tween(180),
                label = "m3ExploreSegBg",
            )
            val textColor by animateColorAsState(
                targetValue = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                animationSpec = tween(180),
                label = "m3ExploreSegText",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clip(CircleShape)
                    .background(pillBg)
                    .clickable {
                        if (!selected) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(idx)
                        }
                    }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
