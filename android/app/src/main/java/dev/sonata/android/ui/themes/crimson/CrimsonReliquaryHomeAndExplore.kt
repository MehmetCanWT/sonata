/*
 * Crimson Reliquary Home & Explore screens.
 *
 * Home layout follows the asymmetric gothic editorial showcase:
 * - Framed square hero pager with Serif title, uppercase type label & crimson Play circle
 * - Hairline section divider
 * - 3-column Mixes / Stations triptych with subtle crimson frames
 * - Hairline section divider
 * - Recently Played vertical list + framed gallery shelves
 *
 * Explore integrates Radio & Mixes seamlessly via a top segmented bar.
 */
package dev.sonata.android.ui.themes.crimson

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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import dev.sonata.android.ui.trackColumnWidth
import dev.sonata.android.ui.PAGE_GUTTER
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
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun CrimsonHomeScreen(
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
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current

    val heroItems = remember(homeState.shelves, homeState.tracks) {
        val fromShelves = homeState.shelves.flatMap { shelf ->
            shelf.cards
                .filter { it.kind != AndroidHomeCardKind.MOOD && !it.thumbnailUrl.isNullOrBlank() }
                .map { it to shelf.tracks }
        }.distinctBy { it.first.id }.take(5)
        if (fromShelves.isNotEmpty()) {
            fromShelves
        } else {
            homeState.tracks.take(4).map { track ->
                AndroidHomeCard(
                    kind = AndroidHomeCardKind.SONG,
                    id = track.id,
                    title = track.title,
                    subtitle = track.artist,
                    thumbnailUrl = track.thumbnailUrl,
                    track = track,
                ) to homeState.tracks
            }
        }
    }

    val triptychCards = remember(homeState.shelves, libraryState.playlists) {
        val candidates = homeState.shelves
            .flatMap { shelf -> shelf.cards.map { it to shelf.tracks } }
            .filter { (c, _) ->
                c.kind == AndroidHomeCardKind.PLAYLIST || c.kind == AndroidHomeCardKind.ALBUM
            }
            .distinctBy { it.first.id }
            .drop(1)
            .take(3)
        if (candidates.isNotEmpty()) {
            candidates
        } else {
            libraryState.playlists.take(3).map { pl ->
                AndroidHomeCard(
                    kind = AndroidHomeCardKind.PLAYLIST,
                    id = pl.id,
                    title = pl.name,
                    subtitle = strings.playlistLabel,
                    thumbnailUrl = pl.thumbnailUrl,
                    track = null,
                ) to emptyList<AndroidTrack>()
            }
        }
    }

    val recentTracks = remember(libraryState.lastPlayedTracks, homeState.shelves, homeState.tracks) {
        libraryState.lastPlayedTracks
            .ifEmpty {
                homeState.shelves.flatMap { it.tracks }.ifEmpty { homeState.tracks }
            }
            .distinctBy { it.id }
            .take(8)
    }

    val shelves = remember(homeState.shelves) {
        mergeNewReleaseShelves(homeState.shelves)
            .filter { it.cards.any { c -> c.kind != AndroidHomeCardKind.MOOD } || it.tracks.isNotEmpty() }
            .distinctBy { it.title.trim().lowercase() }
    }

    val topPaddingWithMasthead = contentPadding.calculateTopPadding() + 64.dp
    val effectivePadding = PaddingValues(
        top = topPaddingWithMasthead,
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
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = effectivePadding,
                ) {
                    feedSkeleton(sections = 3)
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = effectivePadding,
            ) {
                // 1. Asymmetric Hero Pager (matching crimson-reliquary-home-v1.png)
                if (heroItems.isNotEmpty() && !settings.hideTopPicks) {
                    item(key = "crimson_hero_pager", contentType = "hero_pager") {
                        val pagerState = rememberPagerState(pageCount = { heroItems.size })
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            HorizontalPager(
                                state = pagerState,
                                modifier = Modifier.fillMaxWidth(),
                            ) { page ->
                                val (card, shelfTracks) = heroItems[page]
                            CrimsonAsymmetricHeroCard(
                                card = card,
                                onOpen = { onOpenCard(card, shelfTracks) },
                                onPlay = {
                                    if (card.track != null) {
                                        onPlayTrack(card.track!!, shelfTracks)
                                    } else {
                                        onOpenCard(card, shelfTracks)
                                    }
                                },
                                onLongClick = { bounds ->
                                    onCardLongClick(card, null, true, bounds)
                                },
                            )
                        }
                        if (heroItems.size > 1) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                repeat(heroItems.size) { idx ->
                                    val active = idx == pagerState.currentPage
                                    Box(
                                        modifier = Modifier
                                            .size(if (active) 7.dp else 5.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (active) tokens.petalLavender else tokens.onSurfaceSecondary.copy(alpha = 0.4f),
                                            ),
                                    )
                                }
                            }
                        }
                        SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                    }
                }
            }

            // 2. 3-Column Mixes / Stations Triptych
            if (triptychCards.isNotEmpty() && !serversState.personalOnlyMode) {
                item(key = "crimson_triptych", contentType = "triptych") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        triptychCards.forEach { (card, shelfTracks) ->
                            CrimsonTriptychCard(
                                card = card,
                                onClick = { onOpenCard(card, shelfTracks) },
                                onLongClick = { bounds -> onCardLongClick(card, null, false, bounds) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (triptychCards.size < 3) {
                            repeat(3 - triptychCards.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                }
            }

                // 3. Quick Station Triggers (Personal / Discovery) when signed in
                if (!serversState.personalOnlyMode && (libraryState.pinnedCollections.isNotEmpty() || authState.signedIn)) {
                    item(key = "crimson_stations_row", contentType = "stations_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(bottom = 8.dp),
                        ) {
                            item(key = "st_personal") {
                                CrimsonQuickStationChip(
                                    title = strings.myStation,
                                    onClick = onStartPersonalStation,
                                )
                            }
                            item(key = "st_discovery") {
                                CrimsonQuickStationChip(
                                    title = strings.discoveryStation,
                                    onClick = onStartDiscoveryStation,
                                )
                            }
                            items(libraryState.pinnedCollections.take(4), key = { "pin_${it.id}" }) { entry ->
                                CrimsonQuickStationChip(
                                    title = entry.title,
                                    onClick = { onOpenPinnedCollection(entry) },
                                )
                            }
                        }
                    }
                }

                // 4. Recently Played Vertical List
                if (recentTracks.isNotEmpty() && !settings.hideRecents) {
                    item(key = "crimson_recent_hdr", contentType = "section_hdr") {
                        CrimsonSectionHeader(title = strings.lastPlayed)
                    }
                    itemsIndexed(
                        items = recentTracks,
                        key = { idx, tr -> "crimson_rec_${tr.id}_$idx" },
                        contentType = { _, _ -> "crimson_track_row" },
                    ) { idx, track ->
                        CrimsonTrackRow(
                            track = track,
                            isCurrent = track.id == activeTrackId,
                            isPlaying = isPlaying,
                            onClick = { onPlayTrack(track, recentTracks) },
                            onOptions = { bounds -> onTrackOptions(track, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                            showDivider = idx < recentTracks.lastIndex,
                        )
                    }
                }

                // 5. Find Your Mood Artwork Shelf
                if (!settings.hideHomeMoods && homeState.moodCategories.isNotEmpty()) {
                    item(key = "crimson_moods_hdr", contentType = "section_hdr") {
                        Spacer(Modifier.height(6.dp))
                        CrimsonSectionHeader(
                            title = strings.findYourMood,
                            onClick = onShowAllMoods,
                        )
                    }
                    item(key = "crimson_moods_row", contentType = "moods_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(homeState.moodCategories.take(16), key = { _, it -> "cm_${it.title}" }) { idx, cat ->
                                val title = localizeMoodTitle(cat.title, strings)
                                Box(
                                    modifier = Modifier
                                        .width(156.dp)
                                        .height(98.dp)
                                        .clip(CrimsonCardShape)
                                        .border(0.75.dp, tokens.cardStroke, CrimsonCardShape)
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
                                                    0.45f to tokens.eclipseBase.copy(alpha = 0.25f),
                                                    1f to tokens.eclipseBase.copy(alpha = 0.84f),
                                                ),
                                            ),
                                    )
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.labelLarge.copy(
                                            fontFamily = FontFamily.Serif,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = Color.White,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // 6. Playlists Shelf shown on Home only in Personal Only Mode (otherwise owned by Library)
                if (serversState.personalOnlyMode && libraryState.playlists.isNotEmpty()) {
                    item(key = "crimson_pl_hdr", contentType = "section_hdr") {
                        Spacer(Modifier.height(10.dp))
                        CrimsonSectionHeader(title = strings.playlists)
                    }
                    item(key = "crimson_pl_row", contentType = "pl_row") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(libraryState.playlists.take(10), key = { "cpl_${it.id}" }) { pl ->
                                CrimsonGalleryCard(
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

                // 7. Remaining Personalized Shelves (BitChord-aligned LIST / VIDEO / CAROUSEL layout)
                shelves.forEachIndexed { sIdx, shelf ->
                    val galleryCards = shelf.cards.filter { card ->
                        card.kind != AndroidHomeCardKind.MOOD &&
                            (!settings.hideHomeVideos || card.kind != AndroidHomeCardKind.VIDEO)
                    }
                    val layout = classifyHomeShelfLayout(shelf, galleryCards)
                    val listTracks = resolveShelfTrackItems(shelf)
                    val isTopPickShelf = sIdx == 0 || "pick" in shelf.title.lowercase() || "seçilen" in shelf.title.lowercase()
                    val cardWidth = if (isTopPickShelf) 168.dp else 144.dp
                    if (layout == HomeShelfLayout.LIST && listTracks.isNotEmpty()) {
                        val trackColumns = listTracks.chunked(4)
                        item(key = "cs_hdr_${sIdx}_${shelf.title}", contentType = "section_hdr") {
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                            CrimsonSectionHeader(title = shelf.title)
                        }
                        item(key = "cs_list_${sIdx}_${shelf.title}", contentType = "shelf_list_row") {
                            val colWidth = trackColumnWidth(LocalConfiguration.current.screenWidthDp.dp)
                            val rowState = rememberLazyListState()
                            val snap = rememberSnapFlingBehavior(lazyListState = rowState)
                            LazyRow(
                                state = rowState,
                                flingBehavior = snap,
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                itemsIndexed(
                                    items = trackColumns,
                                    key = { cIdx, col -> "csl_${sIdx}_${cIdx}_${col.firstOrNull()?.id.orEmpty()}" },
                                ) { _, colTracks ->
                                    Column(Modifier.width(colWidth)) {
                                        colTracks.forEachIndexed { tIdx, tr ->
                                            CrimsonTrackRow(
                                                track = tr,
                                                isCurrent = tr.id == activeTrackId,
                                                isPlaying = isPlaying,
                                                onClick = { onPlayTrack(tr, listTracks) },
                                                onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                                onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                                showDivider = tIdx < colTracks.lastIndex,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (galleryCards.isNotEmpty()) {
                        val isVideoShelf = layout == HomeShelfLayout.VIDEO
                        item(key = "cs_hdr_${sIdx}_${shelf.title}", contentType = "section_hdr") {
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                            CrimsonSectionHeader(title = shelf.title)
                        }
                        item(key = "cs_row_${sIdx}_${shelf.title}", contentType = "shelf_row") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                items(galleryCards, key = { c -> "cc_${sIdx}_${c.id}_${c.title}" }) { card ->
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
                                        CrimsonGalleryCard(
                                            title = card.title,
                                            subtitle = card.subtitle,
                                            artworkUrl = card.thumbnailUrl,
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
                        item(key = "cst_hdr_${sIdx}_${shelf.title}", contentType = "section_hdr") {
                            Spacer(Modifier.height(8.dp))
                            CrimsonSectionHeader(title = shelf.title)
                        }
                        itemsIndexed(
                            items = shelf.tracks.take(5),
                            key = { tIdx, tr -> "cst_${sIdx}_${tr.id}_$tIdx" },
                            contentType = { _, _ -> "crimson_track_row" },
                        ) { tIdx, tr ->
                            CrimsonTrackRow(
                                track = tr,
                                isCurrent = tr.id == activeTrackId,
                                isPlaying = isPlaying,
                                onClick = { onPlayTrack(tr, shelf.tracks) },
                                onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                showDivider = tIdx < shelf.tracks.take(5).lastIndex,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CrimsonAsymmetricHeroCard(
    card: AndroidHomeCard,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onLongClick: (Rect?) -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    val artUrl = remember(card.thumbnailUrl) { card.thumbnailUrl.artworkAt(HEADER_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 512, 512)
    val typeTag = when (card.kind) {
        AndroidHomeCardKind.ALBUM -> strings.albumLabel.uppercase()
        AndroidHomeCardKind.PLAYLIST -> strings.playlistLabel.uppercase()
        AndroidHomeCardKind.ARTIST -> strings.artists.uppercase()
        else -> strings.songs.uppercase()
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onOpen,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(cardBounds.boundsInRoot())
                },
            )
            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(176.dp)
                .clip(CrimsonHeroShape)
                .background(tokens.eclipseCard)
                .border(0.9.dp, tokens.petalLavender.copy(alpha = 0.42f), CrimsonHeroShape),
            contentAlignment = Alignment.Center,
        ) {
            if (artReq != null) {
                AsyncImage(
                    model = artReq,
                    contentDescription = card.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(40.dp),
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = card.title,
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = tokens.onSurfacePrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = typeTag,
                style = MaterialTheme.typography.labelSmall.copy(
                    letterSpacing = 2.6.sp,
                ),
                color = tokens.onSurfaceSecondary,
                maxLines = 1,
            )
            if (card.subtitle.isNotBlank()) {
                Text(
                    text = card.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .shadow(10.dp, CircleShape, clip = false, ambientColor = tokens.activeGlowColor, spotColor = tokens.activeGlowColor)
                        .clip(CircleShape)
                        .background(tokens.petalLavender)
                        .border(0.75.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPlay()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.Play,
                        contentDescription = strings.play,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(tokens.eclipseCard.copy(alpha = 0.72f))
                        .border(0.75.dp, tokens.cardStroke, CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onLongClick(cardBounds.boundsInRoot())
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.MoreVert,
                        contentDescription = strings.options,
                        tint = tokens.onSurfaceSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CrimsonTriptychCard(
    card: AndroidHomeCard,
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val artUrl = remember(card.thumbnailUrl) { card.thumbnailUrl.artworkAt(CARD_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 320, 320)

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .onGloballyPositioned { bounds.coordinates = it }
            .clip(CrimsonCardShape)
            .background(tokens.eclipseCard)
            .border(0.85.dp, tokens.cardStroke, CrimsonCardShape)
            .combinedClickable(
                onClick = onClick,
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
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.45f to tokens.eclipseBase.copy(alpha = 0.18f),
                        1f to tokens.eclipseBase.copy(alpha = 0.86f),
                    ),
                ),
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = card.title,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.5.sp,
                ),
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = SonataIcons.Play,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.90f),
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

@Composable
private fun CrimsonQuickStationChip(
    title: String,
    onClick: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .clip(CircleShape)
            .background(tokens.eclipseCard)
            .border(0.75.dp, tokens.petalLavender.copy(alpha = 0.42f), CircleShape)
            .clickable {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = SonataIcons.Sparkles,
            contentDescription = null,
            tint = tokens.petalLavender,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = tokens.onSurfacePrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CrimsonGalleryCard(
    title: String,
    subtitle: String,
    artworkUrl: String?,
    onClick: () -> Unit,
    onLongClick: ((Rect?) -> Unit)?,
    modifier: Modifier = Modifier.width(142.dp),
) {
    val tokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val bounds = rememberLayoutBoundsHolder()
    val artUrl = remember(artworkUrl) { artworkUrl.artworkAt(CARD_ART_PX) }
    val artReq = rememberArtworkRequest(artUrl, 360, 360)

    Column(
        modifier = modifier
            .onGloballyPositioned { bounds.coordinates = it }
            .clip(CrimsonCardShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick?.let { cb ->
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        cb(bounds.boundsInRoot())
                    }
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(CrimsonCardShape)
                .background(tokens.eclipseCard)
                .border(0.75.dp, tokens.cardStroke, CrimsonCardShape),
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
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.5.sp),
            color = tokens.onSurfacePrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun CrimsonExploreScreen(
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
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    var selectedSegment by remember { mutableIntStateOf(0) } // 0 = Explore, 1 = Radio & Mixes
    val topPadding = contentPadding.calculateTopPadding() + 46.dp
    val effectivePadding = PaddingValues(
        top = topPadding,
        bottom = contentPadding.calculateBottomPadding() + 28.dp,
    )

    Column(modifier = modifier.fillMaxSize()) {
        if (selectedSegment == 1 && !personalOnlyMode) {
            Box(Modifier.fillMaxSize()) {
                RadioMixesScreen(
                    homeShelves = homeState.shelves,
                    radioMixShelves = homeState.radioMixShelves,
                    activeTrack = activeTrack,
                    contentPadding = PaddingValues(
                        top = topPadding + 52.dp,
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
                CrimsonExploreTopBar(
                    selectedSegment = selectedSegment,
                    onSelectSegment = { selectedSegment = it },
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
        val spotlightCard = remember(shelves) {
            shelves.flatMap { s -> s.cards.map { it to s.tracks } }
                .firstOrNull { (c, _) -> c.kind != AndroidHomeCardKind.MOOD && !c.thumbnailUrl.isNullOrBlank() }
        }

        TrackScrollActivity(listState)
        PullToRefreshBox(
            isRefreshing = homeState.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val columns = if (maxWidth >= 600.dp) 3 else 2
                val moodRows = remember(homeState.moodCategories, columns) {
                    homeState.moodCategories.chunked(columns)
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = effectivePadding,
                ) {
                    item(key = "crimson_explore_header", contentType = "explore_header") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = strings.exploreHeading,
                                style = MaterialTheme.typography.displayLarge.copy(fontFamily = FontFamily.Serif),
                                color = tokens.onSurfacePrimary,
                                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                            )
                            if (!personalOnlyMode) {
                                CrimsonExploreTopBar(
                                    selectedSegment = selectedSegment,
                                    onSelectSegment = { selectedSegment = it },
                                )
                            }
                        }
                    }

                    if (spotlightCard != null) {
                        item(key = "crimson_explore_spotlight", contentType = "spotlight") {
                            Spacer(Modifier.height(10.dp))
                            CrimsonAsymmetricHeroCard(
                                card = spotlightCard.first,
                                onOpen = { onOpenCard(spotlightCard.first, spotlightCard.second) },
                                onPlay = {
                                    spotlightCard.first.track?.let { onPlayTrack(it, spotlightCard.second) }
                                        ?: onOpenCard(spotlightCard.first, spotlightCard.second)
                                },
                                onLongClick = { bounds -> onCardLongClick(spotlightCard.first, bounds) },
                            )
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }

                    if (moodRows.isNotEmpty()) {
                        item(key = "crimson_explore_moods_hdr", contentType = "section_hdr") {
                            CrimsonSectionHeader(title = strings.findYourMood)
                        }
                        itemsIndexed(
                            items = moodRows,
                            key = { rIdx, _ -> "cmood_row_$rIdx" },
                            contentType = { _, _ -> "mood_row" },
                        ) { rIdx, pair ->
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
                                            .height(78.dp)
                                            .clip(CrimsonCardShape)
                                            .border(0.75.dp, tokens.cardStroke, CrimsonCardShape)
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
                                            slotIndex = rIdx * columns + colIdx,
                                            modifier = Modifier.fillMaxSize(),
                                            contentDescription = moodTitle,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(
                                                    Brush.verticalGradient(
                                                        0f to Color.Transparent,
                                                        0.45f to tokens.eclipseBase.copy(alpha = 0.25f),
                                                        1f to tokens.eclipseBase.copy(alpha = 0.82f),
                                                    ),
                                                ),
                                        )
                                        Text(
                                            text = moodTitle,
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontFamily = FontFamily.Serif,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = Color.White,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier
                                                .align(Alignment.BottomStart)
                                                .padding(horizontal = 12.dp, vertical = 9.dp),
                                        )
                                    }
                                }
                                if (pair.size < columns) {
                                    repeat(columns - pair.size) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }

                    if (viralTracks.isNotEmpty()) {
                        item(key = "crimson_explore_viral_hdr", contentType = "section_hdr") {
                            SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                            CrimsonSectionHeader(title = strings.trendingViralHits)
                        }
                        itemsIndexed(
                            items = viralTracks,
                            key = { idx, tr -> "cviral_${tr.id}_$idx" },
                            contentType = { _, _ -> "crimson_track_row" },
                        ) { idx, track ->
                            CrimsonTrackRow(
                                track = track,
                                isCurrent = track.id == activeTrackId,
                                isPlaying = isPlaying,
                                indexBadge = idx + 1,
                                onClick = { onPlayTrack(track, viralTracks) },
                                onOptions = { bounds -> onTrackOptions(track, bounds) },
                                onLongClick = { bounds -> onTrackLongClick(track, idx + 1, bounds) },
                                showDivider = idx < viralTracks.lastIndex,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CrimsonExploreTopBar(
    selectedSegment: Int,
    onSelectSegment: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val segments = listOf(strings.exploreSegmentExplore, strings.exploreSegmentRadio)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
            .clip(CircleShape)
            .background(tokens.eclipseCard)
            .border(0.75.dp, tokens.cardStroke, CircleShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        segments.forEachIndexed { idx, label ->
            val selected = idx == selectedSegment
            val pillBg by animateColorAsState(
                targetValue = if (selected) tokens.petalLavender else Color.Transparent,
                animationSpec = tween(180),
                label = "crimsonExploreSegBg",
            )
            val textColor by animateColorAsState(
                targetValue = if (selected) Color.White else tokens.onSurfaceSecondary,
                animationSpec = tween(180),
                label = "crimsonExploreSegText",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 38.dp)
                    .clip(CircleShape)
                    .background(pillBg)
                    .clickable {
                        if (!selected) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectSegment(idx)
                        }
                    }
                    .padding(vertical = 8.dp),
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
