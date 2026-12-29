/*
 * Explore tab screen, editorial hero carousel, Viral Hits chart, and All Moods grid.
 */
package dev.sonata.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.components.MoodCoverArtwork
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.themes.crimson.CrimsonExploreScreen
import dev.sonata.android.ui.themes.material3.Material3ExploreScreen
import dev.sonata.android.ui.TopPickMood
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.PersonalMixesUiState


internal fun collectHomeMoodFallbackArt(
    shelves: List<AndroidHomeShelf>,
    exploreShelves: List<AndroidHomeShelf> = emptyList(),
    tracks: List<AndroidTrack> = emptyList(),
): List<String> = buildList {
    for (shelf in shelves + exploreShelves) {
        for (card in shelf.cards) {
            card.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        for (track in shelf.tracks) {
            track.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
    }
    for (track in tracks) {
        track.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
}.distinct()

@Composable
internal fun MoodCategoryPlatformTile(
    titleOrId: String,
    displayTitle: String,
    artworkUrl: String?,
    fallbackArtworkUrl: String?,
    animated: Boolean,
    slotIndex: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val designTheme = tokens.designTheme
    val cardShape = when (designTheme) {
        DesignTheme.BASIC -> RoundedCornerShape(14.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(12.dp)
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(18.dp)
    }
    val containerColor = when (designTheme) {
        DesignTheme.BASIC -> if (tokens.isDark) BasicPalette.DarkSurfaceElevated else BasicPalette.LightSurfaceElevated
        DesignTheme.CRIMSON_RELIQUARY -> tokens.eclipseCard
        DesignTheme.MATERIAL_3 -> scheme.surfaceContainerHigh
    }
    val borderColor = when (designTheme) {
        DesignTheme.BASIC -> tokens.cardStroke.copy(alpha = if (tokens.isDark) 0.50f else 0.65f)
        DesignTheme.CRIMSON_RELIQUARY -> tokens.cardStroke
        DesignTheme.MATERIAL_3 -> scheme.outlineVariant.copy(alpha = 0.24f)
    }
    val titleColor = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> tokens.onSurfacePrimary
        DesignTheme.MATERIAL_3 -> scheme.onSurface
        DesignTheme.BASIC -> scheme.onSurface
    }
    val titleStyle = when (designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> MaterialTheme.typography.titleSmall.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            lineHeight = 19.sp,
        )
        DesignTheme.MATERIAL_3 -> MaterialTheme.typography.titleSmall.copy(
            fontWeight = FontWeight.Bold,
            fontSize = 14.5.sp,
            lineHeight = 18.sp,
        )
        DesignTheme.BASIC -> MaterialTheme.typography.titleSmall.copy(
            fontWeight = FontWeight.Bold,
            fontSize = 14.5.sp,
            lineHeight = 18.sp,
        )
    }
    val resolvedArtUrl = remember(artworkUrl, fallbackArtworkUrl) {
        (artworkUrl?.takeIf { it.isNotBlank() } ?: fallbackArtworkUrl?.takeIf { it.isNotBlank() })
            ?.artworkAt(ROW_ART_PX)
    }
    val artRequest = rememberArtworkRequest(resolvedArtUrl, 256, 256)
    val thumbShape = when (designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(12.dp)
        else -> RoundedCornerShape(10.dp)
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .height(76.dp)
            .clip(cardShape)
            .background(containerColor)
            .border(0.5.dp, borderColor, cardShape)
            .clickable(onClick = onClick)
            .padding(start = 13.dp, end = 9.dp, top = 9.dp, bottom = 9.dp),
    ) {
        Text(
            text = displayTitle,
            style = titleStyle,
            color = titleColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(58.dp)
                .clip(thumbShape),
        ) {
            if (artRequest != null) {
                AsyncImage(
                    model = artRequest,
                    contentDescription = displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                MoodCoverArtwork(
                    titleOrId = titleOrId,
                    animated = animated,
                    slotIndex = slotIndex,
                    modifier = Modifier.fillMaxSize(),
                    contentDescription = displayTitle,
                )
            }
        }
    }
}

@Composable
internal fun AllMoodsScreen(
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    moodCategories: List<AndroidMoodCategory> = emptyList(),
    artPool: List<String> = emptyList(),
    animatedArtwork: Boolean = true,
    onOpenMood: (String) -> Unit,
    onOpenMoodCategory: (String, String, String) -> Unit = { title, _, _ -> onOpenMood(title) },
) {
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val tokens = LocalLunariaColors.current
    val scheme = MaterialTheme.colorScheme
    val columns = if (LocalConfiguration.current.screenWidthDp >= 600) 3 else 2
    val headingStyle = when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> MaterialTheme.typography.displaySmall.copy(
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
        )
        DesignTheme.MATERIAL_3 -> MaterialTheme.typography.headlineLarge.copy(
            fontWeight = FontWeight.ExtraBold,
        )
        DesignTheme.BASIC -> MaterialTheme.typography.headlineLarge.copy(
            fontWeight = FontWeight.ExtraBold,
        )
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = PAGE_GUTTER),
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(
            key = "all_moods_heading",
            span = { GridItemSpan(maxLineSpan) },
            contentType = "all_moods_heading",
        ) {
            Text(
                text = strings.allMoodsAndGenres,
                style = headingStyle,
                color = if (tokens.designTheme == DesignTheme.CRIMSON_RELIQUARY) {
                    tokens.onSurfacePrimary
                } else {
                    scheme.onBackground
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp, bottom = 6.dp),
            )
        }
        if (moodCategories.isNotEmpty()) {
            gridItemsIndexed(
                items = moodCategories,
                key = { idx, cat -> "all_cat_${idx}_${cat.browseId}_${cat.params}_${cat.title}" },
                contentType = { _, _ -> "mood_grid_tile" },
            ) { idx, cat ->
                val title = dev.sonata.android.ui.i18n.localizeMoodTitle(cat.title, strings)
                MoodCategoryPlatformTile(
                    titleOrId = cat.title,
                    displayTitle = title,
                    artworkUrl = cat.thumbnailUrl,
                    fallbackArtworkUrl = artPool.getOrNull(idx % artPool.size.coerceAtLeast(1)),
                    animated = animatedArtwork,
                    slotIndex = idx,
                    onClick = { onOpenMoodCategory(cat.title, cat.browseId, cat.params) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            gridItemsIndexed(
                items = TopPickMood.entries,
                key = { _, it -> it.name },
                contentType = { _, _ -> "mood_grid_tile" },
            ) { idx, mood ->
                val localizedMood = dev.sonata.android.ui.i18n.localizeMoodTitle(mood.displayName, strings)
                MoodCategoryPlatformTile(
                    titleOrId = mood.displayName,
                    displayTitle = localizedMood,
                    artworkUrl = null,
                    fallbackArtworkUrl = artPool.getOrNull(idx % artPool.size.coerceAtLeast(1)),
                    animated = animatedArtwork,
                    slotIndex = idx,
                    onClick = { onOpenMoodCategory(mood.displayName, "", "") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun MoodCoverTile(
    titleOrId: String,
    displayTitle: String,
    animated: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    slotIndex: Int = -1,
    scrimEndAlpha: Float = 0.62f,
) {
    val tokens = LocalLunariaColors.current
    Box(
        modifier = modifier
            .clip(shape)
            .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), shape)
            .clickable(onClick = onClick),
    ) {
        MoodCoverArtwork(
            titleOrId = titleOrId,
            animated = animated,
            slotIndex = slotIndex,
            modifier = Modifier.fillMaxSize(),
            contentDescription = displayTitle,
        )
        Box(
            Modifier
                .matchParentSize()
                .background(
                    dev.sonata.android.ui.smoothScrimBrush(
                        from = Color.Black.copy(alpha = 0.04f),
                        to = Color.Black.copy(alpha = scrimEndAlpha),
                        startFraction = 0.35f,
                    ),
                ),
        )
        Text(
            text = displayTitle,
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Bold,
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.45f),
                    offset = Offset(0f, 1f),
                    blurRadius = 6f,
                ),
            ),
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ExploreTabContent(
    homeState: HomeExploreUiState,
    playlists: List<AndroidPlaylist>,
    likedTrackIds: Set<String>,
    personalOnlyMode: Boolean,
    lastPlayedTracks: List<AndroidTrack>,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    appLanguage: dev.sonata.android.data.AppLanguage = dev.sonata.android.data.AppLanguage.SYSTEM,
    animatedArtwork: Boolean = true,
    squareVideoThumbnails: Boolean = false,
    onRefresh: () -> Unit = {},
    onOpenMood: (String) -> Unit,
    onOpenMoodCategory: (String, String, String) -> Unit = { title, _, _ -> onOpenMood(title) },
    onOpenCard: (AndroidHomeCard, List<AndroidTrack>) -> Unit,
    onCardLongClick: (AndroidHomeCard, Rect?) -> Unit = { _, _ -> },
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    onTrackOptions: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    onTrackLongClick: (AndroidTrack, Int, Rect?) -> Unit = { _, _, _ -> },
    onStartDiscoveryStation: () -> Unit = {},
    activeTrack: AndroidTrack? = null,
    onStartQuickRadio: (AndroidTrack?) -> Unit = {},
    onStartPersonalStation: () -> Unit = {},
) {
    when (LocalLunariaColors.current.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonExploreScreen(
                homeState = homeState,
                personalOnlyMode = personalOnlyMode,
                lastPlayedTracks = lastPlayedTracks,
                activeTrack = activeTrack,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                listState = listState,
                contentPadding = contentPadding,
                appLanguage = appLanguage,
                onRefresh = onRefresh,
                onOpenMood = onOpenMood,
                onOpenMoodCategory = onOpenMoodCategory,
                onOpenCard = onOpenCard,
                onCardLongClick = onCardLongClick,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onStartQuickRadio = onStartQuickRadio,
                onStartPersonalStation = onStartPersonalStation,
                onStartDiscoveryStation = onStartDiscoveryStation,
                modifier = modifier,
                animatedArtwork = animatedArtwork,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3ExploreScreen(
                homeState = homeState,
                personalOnlyMode = personalOnlyMode,
                lastPlayedTracks = lastPlayedTracks,
                activeTrack = activeTrack,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                listState = listState,
                contentPadding = contentPadding,
                appLanguage = appLanguage,
                onRefresh = onRefresh,
                onOpenMood = onOpenMood,
                onOpenMoodCategory = onOpenMoodCategory,
                onOpenCard = onOpenCard,
                onCardLongClick = onCardLongClick,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onStartQuickRadio = onStartQuickRadio,
                onStartPersonalStation = onStartPersonalStation,
                onStartDiscoveryStation = onStartDiscoveryStation,
                modifier = modifier,
                animatedArtwork = animatedArtwork,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val moodColumns = if (screenWidthDp >= 780) 3 else 2
    val heroCardWidth = when {
        screenWidthDp >= 900 -> 380.dp
        screenWidthDp >= 600 -> 348.dp
        else -> (screenWidthDp - 48).coerceIn(286, 336).dp
    }
    val songColumnWidth = when {
        screenWidthDp >= 900 -> ((screenWidthDp - 56) / 3f).coerceIn(270f, 340f).dp
        screenWidthDp >= 600 -> ((screenWidthDp - 48) / 2f).coerceIn(270f, 360f).dp
        else -> (screenWidthDp - 44).coerceIn(280, 360).dp
    }

    val mergedSourceShelves = remember(homeState.exploreShelves, homeState.radioMixShelves, homeState.shelves) {
        val out = ArrayList<AndroidHomeShelf>(
            homeState.exploreShelves.size + homeState.radioMixShelves.size + homeState.shelves.size,
        )
        val seenTitles = HashSet<String>()
        for (shelf in homeState.exploreShelves + homeState.radioMixShelves + homeState.shelves) {
            val key = shelf.title.trim().lowercase()
            if (key.isNotBlank() && seenTitles.add(key)) {
                out.add(shelf)
            }
        }
        out
    }
    if (personalOnlyMode) {
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize(),
            contentPadding = contentPadding,
        ) {
            item(key = "explore_heading", contentType = "tab_heading") {
                Text(
                    text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.exploreHeading,
                    style = MaterialTheme.typography.displayLarge.copy(
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                )
            }
        }
        return
    }
    val artPool = remember(mergedSourceShelves, homeState.tracks, playlists) {
        (
            mergedSourceShelves.flatMap { shelf ->
                shelf.cards.mapNotNull { it.thumbnailUrl } + shelf.tracks.mapNotNull { it.thumbnailUrl }
            } +
                homeState.tracks.mapNotNull { it.thumbnailUrl } +
                playlists.mapNotNull { it.thumbnailUrl }
            ).distinct()
    }
    val preferredArtistWeights = remember(lastPlayedTracks, likedTrackIds, mergedSourceShelves, homeState.tracks) {
        val weights = HashMap<String, Int>()
        fun primaryArtist(raw: String): String =
            raw.substringBefore(",").substringBefore("&").substringBefore(" feat.").trim().lowercase()
        lastPlayedTracks.take(40).forEachIndexed { idx, track ->
            val artist = primaryArtist(track.artist)
            if (artist.isNotBlank()) {
                weights[artist] = (weights[artist] ?: 0) + (40 - idx).coerceAtLeast(2)
            }
        }
        (homeState.tracks + mergedSourceShelves.flatMap { it.tracks })
            .filter { it.id in likedTrackIds }
            .forEach { track ->
                val artist = primaryArtist(track.artist)
                if (artist.isNotBlank()) {
                    weights[artist] = (weights[artist] ?: 0) + 14
                }
            }
        homeState.tracks.take(25).forEach { track ->
            val artist = primaryArtist(track.artist)
            if (artist.isNotBlank()) {
                weights[artist] = (weights[artist] ?: 0) + 4
            }
        }
        weights
    }
    val recentTrackIds = remember(lastPlayedTracks) {
        lastPlayedTracks.take(3).map { it.id }.toSet()
    }
    val orderedExploreShelves = remember(mergedSourceShelves, preferredArtistWeights, likedTrackIds, recentTrackIds) {
        val raw = mergedSourceShelves.filter { shelf ->
            val t = shelf.title.lowercase()
            "forgotten" !in t && "unutulan" !in t && "забыт" !in t &&
                (
                    shelf.tracks.isNotEmpty() ||
                        shelf.cards.any {
                            it.kind == AndroidHomeCardKind.ALBUM ||
                                it.kind == AndroidHomeCardKind.PLAYLIST ||
                                it.kind == AndroidHomeCardKind.ARTIST ||
                                it.kind == AndroidHomeCardKind.VIDEO ||
                                it.kind == AndroidHomeCardKind.SONG
                        }
                    )
        }
        val ordered = orderedHomeShelves(raw)
            .filter { it.cards.isNotEmpty() || it.tracks.isNotEmpty() }
            .distinctBy { it.title.trim().lowercase() }
        val personalized = personalizeExploreShelves(
            shelves = ordered,
            preferredArtistWeights = preferredArtistWeights,
            likedTrackIds = likedTrackIds,
            recentTrackIds = recentTrackIds,
        )
        deduplicateExploreTrackShelves(personalized)
    }
    val topReleaseAndChartShelves = remember(orderedExploreShelves) {
        orderedExploreShelves.filter { shelf ->
            val t = shelf.title.lowercase()
            "new" in t || "release" in t || "chart" in t || "trend" in t || "album" in t || "single" in t ||
                "yeni çıkan" in t || "listeler" in t || "albüm" in t ||
                "новинк" in t || "чарт" in t || "тренд" in t || "альбом" in t
        }.sortedBy { homeShelfSortOrder(it.title) }
    }
    val lowerExploreShelves = remember(orderedExploreShelves, topReleaseAndChartShelves) {
        orderedExploreShelves.filter { it !in topReleaseAndChartShelves }
    }

    // Editorial featured hero cards (Playlists, New Releases & Charts with rich artwork, deduplicated + personalized)
    val editorialHeroes = remember(topReleaseAndChartShelves, orderedExploreShelves, preferredArtistWeights) {
        val primary = (topReleaseAndChartShelves + orderedExploreShelves)
            .flatMap { shelf ->
                shelf.cards.map { card -> card to shelf }
            }
            .filter { (card, _) ->
                (card.kind == AndroidHomeCardKind.PLAYLIST || card.kind == AndroidHomeCardKind.ALBUM) &&
                    !card.thumbnailUrl.isNullOrBlank()
            }
            .distinctBy { (card, _) -> card.id.removePrefix("VL").ifBlank { card.dedupeContentKey() } }
            .distinctBy { (card, _) -> card.dedupeContentKey() }
            .sortedByDescending { (card, _) ->
                val text = "${card.title} ${card.subtitle}".lowercase()
                preferredArtistWeights.entries.firstOrNull { (k, _) -> text.contains(k) }?.value ?: 0
            }
            .take(8)
        primary
    }

    // Trending / Viral Hits 4-row horizontal paging song columns (suppressed when a ranked track shelf already renders)
    val viralHitsTracks = remember(orderedExploreShelves, mergedSourceShelves, lastPlayedTracks, preferredArtistWeights) {
        val hasRankedTrackShelf = orderedExploreShelves.any { shelf ->
            val nonMoodCards = shelf.cards.filter { it.kind != AndroidHomeCardKind.MOOD }
            classifyHomeShelfLayout(shelf, nonMoodCards) == HomeShelfLayout.LIST &&
                resolveShelfTrackItems(shelf).isNotEmpty()
        }
        if (hasRankedTrackShelf) {
            return@remember emptyList()
        }
        val recentPlayedIds = lastPlayedTracks.take(4).map { it.id }.toSet()
        val trendShelves = mergedSourceShelves.filter { shelf ->
            val t = shelf.title.lowercase()
            "trend" in t || "chart" in t || "hit" in t || "top" in t || "new" in t || "pop" in t ||
                "yeni çıkan" in t || "listeler" in t || "новинк" in t || "чарт" in t
        }
        val fromTrend = trendShelves.flatMap { shelf ->
            shelf.tracks + shelf.cards.mapNotNull { it.track }
        }
        val fromAll = mergedSourceShelves.flatMap { shelf ->
            shelf.tracks + shelf.cards.mapNotNull { it.track }
        }
        val pool = (fromTrend + fromAll).distinctBy { it.id }
        val nonRecent = pool.filter { it.id !in recentPlayedIds }
        val candidatePool = if (nonRecent.size >= 12) nonRecent else pool
        candidatePool.take(24)
    }
    val viralColumns = remember(viralHitsTracks) { viralHitsTracks.chunked(4) }

    if (LocalLunariaColors.current.isBasic) {
        dev.sonata.android.ui.screens.BasicExploreScreen(
            moodCards = emptyList(),
            moodCategories = emptyList(),
            artPool = artPool,
            listState = listState,
            refreshing = homeState.refreshing,
            onRefresh = onRefresh,
            onOpenMood = onOpenMood,
            onOpenMoodCategory = onOpenMoodCategory,
            contentPadding = contentPadding,
            personalizedHeroCards = editorialHeroes.map { it.first },
            viralHitsTracks = viralHitsTracks,
            exploreShelves = orderedExploreShelves,
            onOpenCard = { card ->
                val shelfTracks = (editorialHeroes.firstOrNull { it.first.id == card.id }?.second?.tracks)
                    ?: (orderedExploreShelves.firstOrNull { s -> s.cards.any { it.id == card.id } }?.tracks)
                    ?: emptyList()
                onOpenCard(card, shelfTracks)
            },
            onPlayTrack = onPlayTrack,
            onStartDiscoveryStation = onStartDiscoveryStation,
            modifier = modifier,
        )
        return
    }
    val heroRowState = rememberLazyListState()
    val heroSnap = rememberSnapFlingBehavior(lazyListState = heroRowState)
    val viralRowState = rememberLazyListState()
    val viralSnap = rememberSnapFlingBehavior(lazyListState = viralRowState)
    TrackScrollActivity(listState)

    PullToRefreshBox(
        isRefreshing = homeState.refreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
        ) {
        item(key = "explore_heading", contentType = "tab_heading") {
            Text(
                text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.exploreHeading,
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                ),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
            )
        }

        // 1. Editorial Hero Carousel (Eyebrow + Title + Subtitle above wide rounded cover)
        if (editorialHeroes.isNotEmpty()) {
            item(key = "explore_editorial_hero", contentType = "explore_hero") {
                LazyRow(
                    state = heroRowState,
                    flingBehavior = heroSnap,
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.padding(top = 4.dp, bottom = 20.dp),
                ) {
                    itemsIndexed(
                        items = editorialHeroes,
                        key = { idx, (card, _) -> "hero_${idx}_${card.kind}_${card.id}" },
                        contentType = { _, _ -> "editorial_hero_card" },
                    ) { _, (card, shelf) ->
                        val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                        val shelfLower = shelf.title.lowercase()
                        val eyebrow = when {
                            card.kind == AndroidHomeCardKind.ALBUM -> strings.newReleaseEyebrow
                            "chart" in shelfLower || "trend" in shelfLower ||
                                "listeler" in shelfLower || "чарт" in shelfLower || "тренд" in shelfLower ->
                                strings.featuredChartEyebrow
                            else -> strings.updatedPlaylistEyebrow
                        }
                        val caption = dev.sonata.android.ui.i18n.localizeHomeSubtitle(
                            card.subtitle,
                            card.kind,
                            strings,
                        ).ifBlank { dev.sonata.android.ui.i18n.localizeShelfTitle(shelf.title, strings) }
                        ExploreEditorialHeroCard(
                            eyebrow = eyebrow,
                            title = card.title,
                            subtitle = caption,
                            artworkUrl = card.thumbnailUrl,
                            cardWidth = heroCardWidth,
                            onClick = { onOpenCard(card, shelf.tracks) },
                            onLongClick = { bounds -> onCardLongClick(card, bounds) },
                        )
                    }
                }
            }
        }

        // 2. Trending & Viral Hits — 4-row horizontal paging track columns
        if (viralColumns.isNotEmpty()) {
            item(key = "explore_viral_hits", contentType = "explore_viral_hits") {
                Column(modifier = Modifier.padding(bottom = 22.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = SonataIcons.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.trendingViralHits,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.3).sp,
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = SonataIcons.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    LazyRow(
                        state = viralRowState,
                        flingBehavior = viralSnap,
                        contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        itemsIndexed(
                            items = viralColumns,
                            key = { colIdx, col -> "viral_col_${colIdx}_${col.firstOrNull()?.id.orEmpty()}" },
                            contentType = { _, _ -> "viral_column" },
                        ) { colIdx, columnTracks ->
                            Column(modifier = Modifier.width(songColumnWidth)) {
                                columnTracks.forEachIndexed { rowIdx, track ->
                                    val globalIdx = colIdx * 4 + rowIdx + 1
                                    val isCurrent = activeTrackId == track.id
                                    val isLiked = track.id in likedTrackIds
                                    ExploreViralHitRow(
                                        track = track,
                                        isCurrent = isCurrent,
                                        isPlaying = isCurrent && isPlaying,
                                        isLiked = isLiked,
                                        onClick = { onPlayTrack(track, viralHitsTracks) },
                                        onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                        onLongClick = { bounds -> onTrackLongClick(track, globalIdx, bounds) },
                                    )
                                    if (rowIdx < columnTracks.lastIndex) {
                                        HorizontalDivider(
                                            color = LocalLunariaColors.current.cardStroke,
                                            thickness = 0.5.dp,
                                            modifier = Modifier.padding(start = 62.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. New Releases & Charts / Trending shelves
        itemsIndexed(
            items = topReleaseAndChartShelves,
            key = { idx, shelf -> "explore_top_${idx}_${shelf.title}" },
            contentType = { _, _ -> "explore_shelf" },
        ) { _, shelf ->
            val cards = remember(shelf.cards) {
                shelf.cards
                    .filter { it.kind != AndroidHomeCardKind.MOOD }
                    .distinctBy { "${it.kind}_${it.id}_${it.title}" }
            }
            if (cards.isNotEmpty()) {
                val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                Column(Modifier.padding(top = 4.dp, bottom = 14.dp)) {
                    SectionHeader(title = dev.sonata.android.ui.i18n.localizeShelfTitle(shelf.title, strings))
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        itemsIndexed(
                            items = cards,
                            key = { idx, card -> "top_${idx}_${card.kind}_${card.id}_${card.title}" },
                            contentType = { _, _ -> "shelf_card" },
                        ) { _, card ->
                            val activeId = activeTrackId
                            val current = activeId != null && card.track?.id == activeId
                            ShelfCard(
                                card = card,
                                isCurrent = current,
                                isPlaying = current && isPlaying,
                                onClick = { onOpenCard(card, shelf.tracks) },
                                onLongClick = if (card.kind == AndroidHomeCardKind.ARTIST) {
                                    null
                                } else {
                                    { bounds -> onCardLongClick(card, bounds) }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 3. Featured Videos & Remaining Explore shelves
        itemsIndexed(
            items = lowerExploreShelves,
            key = { idx, shelf -> "explore_rest_${idx}_${shelf.title}" },
            contentType = { _, _ -> "explore_shelf" },
        ) { _, shelf ->
            val cards = remember(shelf.cards) {
                shelf.cards
                    .filter { it.kind != AndroidHomeCardKind.MOOD }
                    .distinctBy { "${it.kind}_${it.id}_${it.title}" }
            }
            if (cards.isNotEmpty()) {
                val isMusicVideoShelf = remember(shelf.title) { isMusicVideoShelfTitle(shelf.title) }
                val isVideoShelf = remember(cards, isMusicVideoShelf) {
                    isMusicVideoShelf || (cards.count { it.kind == AndroidHomeCardKind.VIDEO } * 2 > cards.size)
                }
                Column(Modifier.padding(top = 10.dp, bottom = 10.dp)) {
                    dev.sonata.android.ui.SonataSectionDivider(modifier = Modifier.padding(bottom = 8.dp))
                    SectionHeader(
                        title = dev.sonata.android.ui.i18n.localizeShelfTitle(
                            shelf.title,
                            dev.sonata.android.ui.i18n.LocalSonataStrings.current,
                        ),
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        itemsIndexed(
                            items = cards,
                            key = { idx, card -> "${idx}_${card.kind}_${card.id}_${card.title}" },
                            contentType = { _, _ -> if (isVideoShelf) "video_card" else "shelf_card" },
                        ) { _, card ->
                            val activeId = activeTrackId
                            val current = activeId != null && card.track?.id == activeId
                            val dispatchCard = if (isVideoShelf && card.track != null && card.kind != AndroidHomeCardKind.VIDEO) {
                                card.copy(kind = AndroidHomeCardKind.VIDEO)
                            } else {
                                card
                            }
                            if (isVideoShelf) {
                                VideoShelfCard(
                                    card = card,
                                    isCurrent = current,
                                    isPlaying = current && isPlaying,
                                    onClick = { onOpenCard(dispatchCard, shelf.tracks) },
                                    onLongClick = { bounds -> onCardLongClick(dispatchCard, bounds) },
                                    squareThumbnails = squareVideoThumbnails,
                                )
                            } else {
                                ShelfCard(
                                    card = card,
                                    isCurrent = current,
                                    isPlaying = current && isPlaying,
                                    onClick = { onOpenCard(card, shelf.tracks) },
                                    onLongClick = if (card.kind == AndroidHomeCardKind.ARTIST) {
                                        null
                                    } else {
                                        { bounds -> onCardLongClick(card, bounds) }
                                    },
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
internal fun ExploreEditorialHeroCard(
    eyebrow: String,
    title: String,
    subtitle: String,
    artworkUrl: String?,
    cardWidth: Dp,
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    val heroShape = tokens.cardShape
    val sizedUrl = remember(artworkUrl) { artworkUrl.artworkAt(HEADER_ART_PX) }
    val artRequest = rememberArtworkRequest(sizedUrl, HEADER_ART_PX, HEADER_ART_PX)
    val captionScrim = remember {
        dev.sonata.android.ui.smoothScrimBrush(
            from = Color.Black.copy(alpha = 0f),
            to = Color.Black.copy(alpha = 0.80f),
            startFraction = 0.52f,
        )
    }

    Column(
        modifier = Modifier
            .width(cardWidth)
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(cardBounds.boundsInRoot())
                },
            ),
    ) {
        Text(
            text = eyebrow,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.1.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.3).sp,
            ),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = 16.sp,
                fontWeight = FontWeight.Normal,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(9.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1.42f)
                .clip(heroShape)
                .background(tokens.eclipseCard)
                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), heroShape),
        ) {
            if (artRequest != null) {
                AsyncImage(
                    model = artRequest,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(captionScrim),
            )
            Text(
                text = subtitle.ifBlank { title },
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 18.sp,
                ),
                color = Color.White.copy(alpha = 0.92f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ExploreViralHitRow(
    track: AndroidTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    isLiked: Boolean,
    onClick: () -> Unit,
    onOptionsClick: (Rect?) -> Unit,
    onLongClick: (Rect?) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val rowBounds = rememberLayoutBoundsHolder()
    val optionsBounds = rememberLayoutBoundsHolder()
    val thumbShape = remember { RoundedCornerShape(8.dp) }
    val thumb = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(ROW_ART_PX) }
    val thumbReq = rememberArtworkRequest(thumb, ROW_ART_PX, ROW_ART_PX)
    val isDownloaded = track.id in LocalDownloadedTrackIds.current

    val tokens = LocalLunariaColors.current
    val themeAccent = sonataThemeAccent()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(Shape10)
            .onGloballyPositioned { rowBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(rowBounds.boundsInRoot())
                },
            )
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isLiked) {
            Icon(
                imageVector = SonataIcons.StarFilled,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.favorite,
                tint = themeAccent,
                modifier = Modifier
                    .padding(end = 5.dp)
                    .size(10.dp),
            )
        }
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(thumbShape)
                .background(tokens.eclipseCard)
                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), thumbShape),
            contentAlignment = Alignment.Center,
        ) {
            if (thumbReq != null) {
                AsyncImage(
                    model = thumbReq,
                    contentDescription = track.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
            if (isCurrent) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.48f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isPlaying) SonataIcons.GraphicEq else SonataIcons.Pause,
                        contentDescription = null,
                        tint = themeAccent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.sp,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (isCurrent) themeAccent else MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (track.isExplicit) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "E",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
            }
            Spacer(Modifier.height(1.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (isDownloaded) {
                    Icon(
                        imageVector = SonataIcons.Download,
                        contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.downloaded,
                        tint = themeAccent,
                        modifier = Modifier.size(12.dp),
                    )
                }
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .onGloballyPositioned { optionsBounds.coordinates = it }
                .clickable { onOptionsClick(optionsBounds.boundsInRoot()) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SonataIcons.MoreHoriz,
                contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.trackOptions,
                tint = tokens.onSurfaceSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Re-ranks Explore shelves (tracks and cards) using the user's preferred artist weights and likes
 * while preserving original regional chart order on ties.
 */
internal fun personalizeExploreShelves(
    shelves: List<AndroidHomeShelf>,
    preferredArtistWeights: Map<String, Int>,
    likedTrackIds: Set<String> = emptySet(),
    recentTrackIds: Set<String> = emptySet(),
): List<AndroidHomeShelf> {
    if (preferredArtistWeights.isEmpty() && likedTrackIds.isEmpty() && recentTrackIds.isEmpty()) {
        return shelves
    }
    fun primaryArtist(raw: String): String =
        raw.substringBefore(",").substringBefore("&").substringBefore(" feat.").trim().lowercase()

    fun trackTasteScore(track: AndroidTrack): Int {
        var score = preferredArtistWeights[primaryArtist(track.artist)] ?: 0
        if (track.id in likedTrackIds) score += 16
        if (track.id in recentTrackIds && score > 0) score -= 6
        return score
    }

    fun cardTasteScore(card: AndroidHomeCard): Int {
        card.track?.let { return trackTasteScore(it) }
        val titleKey = primaryArtist(card.title)
        val subtitleKey = primaryArtist(card.subtitle)
        var score = maxOf(
            preferredArtistWeights[titleKey] ?: 0,
            preferredArtistWeights[subtitleKey] ?: 0,
        )
        if (score == 0) {
            val haystack = "${card.title} ${card.subtitle}".lowercase()
            for ((artist, weight) in preferredArtistWeights) {
                if (artist.length >= 3 && haystack.contains(artist)) {
                    score = maxOf(score, weight)
                }
            }
        }
        return score
    }

    return shelves.map { shelf ->
        val rankedTracks = if (shelf.tracks.size <= 1) {
            shelf.tracks
        } else {
            shelf.tracks
                .withIndex()
                .sortedWith(compareByDescending<IndexedValue<AndroidTrack>> { trackTasteScore(it.value) }.thenBy { it.index })
                .map { it.value }
        }
        val rankedCards = if (shelf.cards.size <= 1) {
            shelf.cards
        } else {
            shelf.cards
                .withIndex()
                .sortedWith(compareByDescending<IndexedValue<AndroidHomeCard>> { cardTasteScore(it.value) }.thenBy { it.index })
                .map { it.value }
        }
        shelf.copy(tracks = rankedTracks, cards = rankedCards)
    }
}

/**
 * Deduplicates tracks across Explore track-list shelves (e.g. regional `Top Tracks` vs overlapping
 * `Top Worldwide`). Drops any later track-list shelf that retains fewer than 4 unique songs while
 * passing non-list card shelves through untouched.
 */
internal fun deduplicateExploreTrackShelves(shelves: List<AndroidHomeShelf>): List<AndroidHomeShelf> {
    val seenTrackIds = HashSet<String>()
    val seenTitleArtist = HashSet<String>()
    fun trackKey(track: AndroidTrack): String =
        "${track.title.trim().lowercase()}|${track.artist.trim().lowercase()}"

    val out = ArrayList<AndroidHomeShelf>(shelves.size)
    for (shelf in shelves) {
        val nonMoodCards = shelf.cards.filter { it.kind != AndroidHomeCardKind.MOOD }
        if (classifyHomeShelfLayout(shelf, nonMoodCards) != HomeShelfLayout.LIST) {
            out += shelf
            continue
        }
        val shelfSeenIds = HashSet<String>()
        val shelfSeenKeys = HashSet<String>()
        fun isFresh(track: AndroidTrack): Boolean {
            val id = track.id.trim()
            val key = trackKey(track)
            if (id.isNotEmpty() && (id in seenTrackIds || id in shelfSeenIds)) return false
            if (key != "|" && (key in seenTitleArtist || key in shelfSeenKeys)) return false
            if (id.isNotEmpty()) shelfSeenIds += id
            if (key != "|") shelfSeenKeys += key
            return true
        }
        val uniqueTracks = shelf.tracks.filter(::isFresh)
        val uniqueCards = shelf.cards.filter { card ->
            val track = card.track
            if (card.kind == AndroidHomeCardKind.SONG && track != null) {
                isFresh(track)
            } else {
                true
            }
        }
        val uniqueSongCount = uniqueTracks.size + uniqueCards.count { it.kind == AndroidHomeCardKind.SONG && it.track != null }
        if (uniqueSongCount < 4) {
            continue
        }
        seenTrackIds += shelfSeenIds
        seenTitleArtist += shelfSeenKeys
        out += shelf.copy(tracks = uniqueTracks, cards = uniqueCards)
    }
    return out
}

