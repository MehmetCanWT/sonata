/*
 * Expressive Search tab screen with recent discovery carousel and live segmented filtering.
 */
package dev.sonata.android

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.HEADER_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.PillSegmentedControl
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.themes.crimson.CrimsonSearchScreen
import dev.sonata.android.ui.themes.material3.Material3SearchScreen
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import androidx.compose.foundation.lazy.LazyListScope
import dev.sonata.android.ui.themes.ThemedSearchDerivedState
import dev.sonata.android.ui.themes.SearchSection
import dev.sonata.android.ui.themes.rememberThemedSearchDerivedState
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidCatalogProvider


@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun SearchTabContent(
    searchState: SearchUiState,
    homeState: HomeExploreUiState,
    libraryState: LibraryUiState,
    serversState: ServersSourcesUiState,
    activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    appLanguage: dev.sonata.android.data.AppLanguage = dev.sonata.android.data.AppLanguage.SYSTEM,
    onSearchQuery: (String) -> Unit,
    onRemoveRecentSearch: (String) -> Unit,
    onClearRecentSearches: () -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    onOpenPlaylist: (AndroidPlaylist) -> Unit,
    onOpenCard: (AndroidHomeCard) -> Unit,
    onOpenAlbumOrPlaylist: (String, String, String?, String?, String?) -> Unit = { _, _, _, _, _ -> },
) {
    when (LocalLunariaColors.current.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonSearchScreen(
                searchState = searchState,
                homeState = homeState,
                libraryState = libraryState,
                serversState = serversState,
                activeProvider = activeProvider,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                listState = listState,
                contentPadding = contentPadding,
                appLanguage = appLanguage,
                onSearchQuery = onSearchQuery,
                onRemoveRecentSearch = onRemoveRecentSearch,
                onClearRecentSearches = onClearRecentSearches,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onOpenPlaylist = onOpenPlaylist,
                onOpenCard = onOpenCard,
                onOpenAlbumOrPlaylist = onOpenAlbumOrPlaylist,
                modifier = modifier,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3SearchScreen(
                searchState = searchState,
                homeState = homeState,
                libraryState = libraryState,
                serversState = serversState,
                activeProvider = activeProvider,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                listState = listState,
                contentPadding = contentPadding,
                appLanguage = appLanguage,
                onSearchQuery = onSearchQuery,
                onRemoveRecentSearch = onRemoveRecentSearch,
                onClearRecentSearches = onClearRecentSearches,
                onPlayTrack = onPlayTrack,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                onOpenPlaylist = onOpenPlaylist,
                onOpenCard = onOpenCard,
                onOpenAlbumOrPlaylist = onOpenAlbumOrPlaylist,
                modifier = modifier,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val recentCols = when {
        screenWidthDp >= 900 -> 6
        screenWidthDp >= 600 -> 4
        else -> 3
    }
    val sampleCols = when {
        screenWidthDp >= 900 -> 5
        screenWidthDp >= 600 -> 3
        else -> 2
    }
    val sampleRowsCount = 2
    val maxQuickChips = when {
        screenWidthDp >= 900 -> 10
        screenWidthDp >= 600 -> 7
        else -> 6
    }

    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val hasEnabledServers = serversState.servers.any { it.enabled } || searchState.serverSearchResult != null
    var selectedSegment by remember(hasEnabledServers, serversState.personalOnlyMode, activeProvider, searchState.selectedExtensionProviderId) { mutableIntStateOf(0) }
    val searchDerived = rememberThemedSearchDerivedState(
        selectedSegment, hasEnabledServers, searchState, homeState, libraryState, serversState, appLanguage, activeProvider,
    )
    val segments = searchDerived.segments
    val isExtensionSearchActive = searchDerived.isExtensionSearchActive
    val activeKey = searchDerived.activeKey
    val filteredLibraryTracks = searchDerived.filteredLibTracks
    val filteredPlaylists = searchDerived.filteredPlaylists

    // Quick suggestion pills (recent searches + top artists from user's personalized feed)
    val quickChips = remember(searchState.recentSearches, libraryState.lastPlayedTracks, homeState.shelves, serversState.personalOnlyMode, maxQuickChips) {
        if (serversState.personalOnlyMode) {
            searchState.recentSearches
                .distinctBy { it.lowercase() }
                .take(maxQuickChips)
        } else {
            val fromArtists = (libraryState.lastPlayedTracks.map { it.artist } +
                homeState.shelves.flatMap { it.tracks }.map { it.artist })
                .map { it.substringBefore(",").substringBefore("&").trim() }
                .filter { it.length in 2..22 && !it.equals("Unknown Artist", ignoreCase = true) }
            (searchState.recentSearches + fromArtists)
                .distinctBy { it.lowercase() }
                .take(maxQuickChips)
        }
    }

    // Recent visual square cards (exact fit to screen width — zero right-edge overflow)
    val recentVisualTracks = remember(libraryState.lastPlayedTracks, homeState.tracks, serversState.personalOnlyMode, recentCols) {
        val pool = if (serversState.personalOnlyMode) {
            libraryState.lastPlayedTracks.filter { dev.sonata.android.data.isPersonalTrackId(it.id) }
        } else {
            libraryState.lastPlayedTracks + homeState.tracks
        }
        pool
            .filter { !it.thumbnailUrl.isNullOrBlank() }
            .distinctBy { it.id }
            .take(recentCols)
    }

    // Vertical Sample discovery grid (hidden in Personal Only Mode)
    val sampleTracks = remember(homeState.shelves, homeState.tracks, libraryState.lastPlayedTracks, serversState.personalOnlyMode, sampleCols) {
        if (serversState.personalOnlyMode) {
            emptyList()
        } else {
            val recentHeadIds = libraryState.lastPlayedTracks.take(4).mapTo(HashSet()) { it.id }
            val pool = homeState.shelves.flatMap { shelf ->
                shelf.tracks + shelf.cards.mapNotNull { it.track }
            } + homeState.tracks
            val preferred = pool
                .filter { !it.thumbnailUrl.isNullOrBlank() && it.id !in recentHeadIds }
                .distinctBy { it.id }
            (preferred.ifEmpty { pool.filter { !it.thumbnailUrl.isNullOrBlank() }.distinctBy { it.id } })
                .take(sampleCols * sampleRowsCount)
        }
    }
    val sampleRows = remember(sampleTracks, sampleCols) { sampleTracks.chunked(sampleCols) }
    TrackScrollActivity(listState)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        // Wrapped quick-search pill chips (fits cleanly within page margins — never clips mid-word)
        if (quickChips.isNotEmpty()) {
            item(key = "search_quick_chips", contentType = "search_chips") {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    quickChips.forEach { chipText ->
                        val isActiveQuery = searchState.query.equals(chipText, ignoreCase = true)
                        val themeAccent = sonataThemeAccent()
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(22.dp))
                                .background(
                                    if (isActiveQuery) themeAccent.copy(alpha = 0.20f)
                                    else MaterialTheme.colorScheme.surfaceVariant,
                                )
                                .border(
                                    width = 0.5.dp,
                                    color = if (isActiveQuery) themeAccent.copy(alpha = 0.6f)
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(22.dp),
                                )
                                .clickable { onSearchQuery(chipText) }
                                .padding(horizontal = 15.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = chipText,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = if (isActiveQuery) themeAccent else MaterialTheme.colorScheme.onBackground,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        if (searchState.query.isBlank()) {
            // Material 3 Expressive Discovery Mode — fitted grid (zero right overflow, zero portrait dead space)
            if (recentVisualTracks.isNotEmpty()) {
                item(key = "search_recent_header", contentType = "section_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val badgeBg = LocalLunariaColors.current.eclipseCard
                        val badgeInk = LocalLunariaColors.current.onSurfacePrimary
                        ExpressiveScallopedBadge(
                            badgeColor = badgeBg,
                            icon = SonataIcons.History,
                            iconTint = badgeInk,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = strings.recentSearches,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.3).sp,
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.weight(1f),
                        )
                        if (searchState.recentSearches.isNotEmpty()) {
                            Text(
                                text = strings.clear,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = sonataThemeAccent(),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClick = onClearRecentSearches)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
                item(key = "search_recent_cards", contentType = "search_recent_row") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = PAGE_GUTTER, end = PAGE_GUTTER, bottom = 22.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        recentVisualTracks.forEach { track ->
                            SearchRecentSquareCard(
                                track = track,
                                isCurrent = activeTrackId == track.id,
                                isPlaying = activeTrackId == track.id && isPlaying,
                                onClick = { onPlayTrack(track, recentVisualTracks) },
                                onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat((recentCols - recentVisualTracks.size).coerceAtLeast(0)) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            if (sampleRows.isNotEmpty()) {
                item(key = "search_samples_header", contentType = "section_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = PAGE_GUTTER, end = PAGE_GUTTER, top = 2.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val badgeBg = LocalLunariaColors.current.eclipseCard
                        val badgeInk = LocalLunariaColors.current.onSurfacePrimary
                        ExpressiveScallopedBadge(
                            badgeColor = badgeBg,
                            icon = SonataIcons.GraphicEq,
                            iconTint = badgeInk,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = strings.samples,
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.3).sp,
                            ),
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
                itemsIndexed(
                    items = sampleRows,
                    key = { rowIdx, row -> "sample_row_${rowIdx}_${row.firstOrNull()?.id.orEmpty()}" },
                    contentType = { _, _ -> "sample_grid_row" },
                ) { _, rowTracks ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = PAGE_GUTTER, end = PAGE_GUTTER, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        rowTracks.forEach { track ->
                            SearchSamplePortraitCard(
                                track = track,
                                isCurrent = activeTrackId == track.id,
                                isPlaying = activeTrackId == track.id && isPlaying,
                                onClick = { onPlayTrack(track, sampleTracks) },
                                onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat((sampleCols - rowTracks.size).coerceAtLeast(0)) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            // Active Query Results Mode
            if (!isExtensionSearchActive) {
                item(key = "search_segmented_control") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        PillSegmentedControl(
                            options = segments,
                            selectedIndex = selectedSegment,
                            onSelect = { selectedSegment = it },
                        )
                    }
                }
            }

            if (searchState.loading && activeKey != SearchSection.SERVERS && activeKey != SearchSection.LIBRARY) {
                item(key = "search_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = LocalLunariaColors.current.petalLavender, strokeWidth = 2.5.dp)
                    }
                }
            }

            searchCatalogItems(searchDerived, onOpenCard)
            when (activeKey) {
                SearchSection.ARTISTS, SearchSection.ALBUMS -> Unit
                SearchSection.CATALOG, SearchSection.SONGS -> {
                    if (searchState.tracks.isNotEmpty()) {
                        item(key = "search_results_header", contentType = "section_header") {
                            SectionHeader(title = searchState.listTitle)
                        }
                        itemsIndexed(
                            items = searchState.tracks,
                            key = { idx, tr -> "yt_${idx}_${tr.id}" },
                            contentType = { _, _ -> "search_track" },
                        ) { _, track ->
                            val activeId = activeTrackId
                            val current = activeId != null && track.id == activeId
                            Box(modifier = Modifier.padding(horizontal = PAGE_GUTTER)) {
                                CompactTrackRow(
                                    track = track,
                                    isCurrent = current,
                                    isPlaying = current && isPlaying,
                                    onClick = { onPlayTrack(track, searchState.tracks) },
                                    onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                    onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                                )
                            }
                        }
                    } else if (isExtensionSearchActive && !searchState.loading) {
                        item(key = "ext_search_empty") {
                            Text(
                                text = searchState.extensionSearchError?.takeIf { it.isNotBlank() }
                                    ?: strings.songsFoundCount(0),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                            )
                        }
                    }
                    if (activeKey == SearchSection.CATALOG) {
                        searchCatalogTrailingShelves(searchDerived, onOpenCard)
                    }
                }

                SearchSection.SERVERS -> {
                    if (searchState.serverSearchLoading) {
                        item(key = "server_search_loading") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = LocalLunariaColors.current.petalLavender, strokeWidth = 2.5.dp)
                            }
                        }
                    } else {
                        val srvRes = searchState.serverSearchResult
                        val srvTracks = srvRes?.tracks.orEmpty()
                        val srvAlbums = srvRes?.albums.orEmpty()
                        val srvPlaylists = srvRes?.playlists.orEmpty()
                        if (srvTracks.isEmpty() && srvAlbums.isEmpty() && srvPlaylists.isEmpty()) {
                            item(key = "server_search_empty") {
                                Text(
                                    text = strings.servers.serverSearchEmpty,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = LocalLunariaColors.current.onSurfaceSecondary,
                                    modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 24.dp),
                                )
                            }
                        }
                        if (srvTracks.isNotEmpty()) {
                            item(key = "srv_res_tracks_hdr", contentType = "section_header") {
                                SectionHeader(title = strings.servers.serverTracksCount(srvTracks.size))
                            }
                            itemsIndexed(
                                items = srvTracks,
                                key = { idx, tr -> "srv_trk_${idx}_${tr.id}" },
                                contentType = { _, _ -> "search_track" },
                            ) { _, track ->
                                val activeId = activeTrackId
                                val current = activeId != null && track.id == activeId
                                Box(modifier = Modifier.padding(horizontal = PAGE_GUTTER)) {
                                    CompactTrackRow(
                                        track = track,
                                        isCurrent = current,
                                        isPlaying = current && isPlaying,
                                        onClick = { onPlayTrack(track, srvTracks) },
                                        onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                        onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                                    )
                                }
                            }
                        }
                        if (srvAlbums.isNotEmpty()) {
                            item(key = "srv_res_albums_hdr", contentType = "section_header") {
                                SectionHeader(title = strings.servers.albumsTab)
                            }
                            itemsIndexed(
                                items = srvAlbums,
                                key = { idx, card -> "srv_alb_${idx}_${card.id}" },
                                contentType = { _, _ -> "search_playlist" },
                            ) { _, card ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onOpenAlbumOrPlaylist(
                                                card.id,
                                                card.title,
                                                card.thumbnailUrl,
                                                card.subtitle,
                                                strings.albumLabel,
                                            )
                                        }
                                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(50.dp)
                                            .clip(Shape8)
                                            .background(MaterialTheme.colorScheme.surfaceVariant),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val thumb = remember(card.id, card.thumbnailUrl) { card.effectiveArtworkAt(ROW_ART_PX) }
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
                                                tint = LocalLunariaColors.current.onSurfaceSecondary,
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = card.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = LocalLunariaColors.current.onSurfacePrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (card.subtitle.isNotBlank()) {
                                            Text(
                                                text = dev.sonata.android.ui.i18n.localizeHomeSubtitle(
                                                    card.subtitle,
                                                    card.kind,
                                                    strings,
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = LocalLunariaColors.current.onSurfaceSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Icon(
                                        imageVector = SonataIcons.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                        if (srvPlaylists.isNotEmpty()) {
                            item(key = "srv_res_pl_hdr", contentType = "section_header") {
                                SectionHeader(title = strings.servers.playlistsTab)
                            }
                            itemsIndexed(
                                items = srvPlaylists,
                                key = { idx, card -> "srv_pl_${idx}_${card.id}" },
                                contentType = { _, _ -> "search_playlist" },
                            ) { _, card ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onOpenPlaylist(
                                                AndroidPlaylist(
                                                    id = card.id,
                                                    name = card.title,
                                                    thumbnailUrl = card.thumbnailUrl,
                                                    isOwned = false,
                                                ),
                                            )
                                        }
                                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(50.dp)
                                            .clip(Shape8)
                                            .background(MaterialTheme.colorScheme.surfaceVariant),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val thumb = remember(card.id, card.thumbnailUrl) { card.effectiveArtworkAt(ROW_ART_PX) }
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
                                                imageVector = SonataIcons.TabLibrary,
                                                contentDescription = null,
                                                tint = LocalLunariaColors.current.onSurfaceSecondary,
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Text(
                                        text = card.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = LocalLunariaColors.current.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Icon(
                                        imageVector = SonataIcons.ChevronRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                SearchSection.LIBRARY -> {
                    itemsIndexed(
                        items = filteredLibraryTracks,
                        key = { idx, tr -> "lib_search_${idx}_${tr.id}" },
                        contentType = { _, _ -> "search_track" },
                    ) { _, track ->
                        val activeId = activeTrackId
                        val current = activeId != null && track.id == activeId
                        Box(modifier = Modifier.padding(horizontal = PAGE_GUTTER)) {
                            CompactTrackRow(
                                track = track,
                                isCurrent = current,
                                isPlaying = current && isPlaying,
                                onClick = { onPlayTrack(track, filteredLibraryTracks) },
                                onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                            )
                        }
                    }
                }

                SearchSection.PLAYLISTS -> {
                    itemsIndexed(
                        items = filteredPlaylists,
                        key = { idx, pl -> "pl_search_${idx}_${pl.id}" },
                        contentType = { _, _ -> "search_playlist" },
                    ) { _, playlist ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenPlaylist(playlist) }
                                .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(Shape8)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) {
                                val thumb = remember(playlist.thumbnailUrl) { playlist.thumbnailUrl.artworkAt(ROW_ART_PX) }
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
                                        imageVector = SonataIcons.TabLibrary,
                                        contentDescription = null,
                                        tint = LocalLunariaColors.current.onSurfaceSecondary,
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = playlist.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = LocalLunariaColors.current.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = SonataIcons.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ExpressiveScallopedBadge(
    badgeColor: Color,
    icon: ImageVector,
    iconTint: Color,
    size: Dp = 36.dp,
) {
    Box(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val cx = this.size.width / 2f
                val cy = this.size.height / 2f
                val baseR = this.size.minDimension * 0.44f
                val amp = this.size.minDimension * 0.06f
                val lobes = 10
                val steps = 120
                val path = Path().apply {
                    for (i in 0..steps) {
                        val theta = (i.toDouble() / steps) * 2.0 * kotlin.math.PI
                        val r = baseR + amp * kotlin.math.cos(lobes * theta).toFloat()
                        val x = cx + r * kotlin.math.cos(theta).toFloat()
                        val y = cy + r * kotlin.math.sin(theta).toFloat()
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                    close()
                }
                onDrawBehind {
                    drawPath(path = path, color = badgeColor)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(18.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SearchRecentSquareCard(
    track: AndroidTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    val artShape = tokens.cardShape
    val sizedUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(CARD_ART_PX) }
    val artReq = rememberArtworkRequest(sizedUrl, CARD_ART_PX, CARD_ART_PX)

    Column(
        modifier = modifier
            .onGloballyPositioned { cardBounds.coordinates = it }
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(cardBounds.boundsInRoot())
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(artShape)
                .background(tokens.eclipseCard)
                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), artShape),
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
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(34.dp),
                )
            }
            if (isCurrent) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.42f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isPlaying) SonataIcons.GraphicEq else SonataIcons.Pause,
                        contentDescription = null,
                        tint = tokens.petalLavender,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = track.title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = if (isCurrent) tokens.petalLavender else tokens.onSurfacePrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = track.artist,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
            color = tokens.onSurfaceSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SearchSamplePortraitCard(
    track: AndroidTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onLongClick: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val cardBounds = rememberLayoutBoundsHolder()
    val cardShape = remember { RoundedCornerShape(24.dp) }
    val sizedUrl = remember(track.id, track.thumbnailUrl) { track.effectiveArtworkAt(HEADER_ART_PX) }
    val artReq = rememberArtworkRequest(sizedUrl, HEADER_ART_PX, HEADER_ART_PX)
    val scrim = remember {
        Brush.verticalGradient(
            0.0f to Color.Transparent,
            0.48f to Color.Transparent,
            0.78f to Color.Black.copy(alpha = 0.62f),
            1.0f to Color.Black.copy(alpha = 0.88f),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(0.68f)
            .onGloballyPositioned { cardBounds.coordinates = it }
            .clip(cardShape)
            .background(LocalLunariaColors.current.eclipseCard)
            .border(0.5.dp, LocalLunariaColors.current.cardStroke.copy(alpha = 0.65f), cardShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick(cardBounds.boundsInRoot())
                },
            ),
    ) {
        if (artReq != null) {
            AsyncImage(
                model = artReq,
                contentDescription = track.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(scrim),
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = Color.White.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(Color.White),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (isCurrent && isPlaying) SonataIcons.Pause else SonataIcons.Play,
                    contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.playSample,
                    tint = Color(0xFF101012),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}


internal fun LazyListScope.searchCatalogItems(
    results: ThemedSearchDerivedState,
    onOpenCard: (AndroidHomeCard) -> Unit,
) {
    if (results.showEmpty) {
        item(key = "search_empty") {
            Text(
                text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.noSearchResults,
                color = LocalLunariaColors.current.onSurfaceSecondary,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 24.dp),
            )
        }
    }

    val artists = results.visibleCards.filter { it.kind == AndroidHomeCardKind.ARTIST }
    val albums = results.visibleCards.filter { it.kind == AndroidHomeCardKind.ALBUM }
    val playlists = results.visibleCards.filter { it.kind == AndroidHomeCardKind.PLAYLIST }

    when (results.activeKey) {
        SearchSection.CATALOG -> {
            if (artists.isNotEmpty()) {
                item(key = "search_catalog_artists_hdr", contentType = "section_header") {
                    SectionHeader(title = dev.sonata.android.ui.i18n.LocalSonataStrings.current.artists)
                }
                item(key = "search_catalog_artists_row", contentType = "search_artists_row") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        items(artists, key = { "cat_art_${it.id}" }) { card ->
                            SearchArtistCircleCard(
                                card = card,
                                onClick = { onOpenCard(card) },
                                modifier = Modifier.width(96.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }

        SearchSection.ARTISTS -> {
            if (artists.isNotEmpty()) {
                val artistRows = artists.chunked(3)
                itemsIndexed(
                    items = artistRows,
                    key = { idx, row -> "search_art_grid_${idx}_${row.first().id}" },
                    contentType = { _, _ -> "search_artists_grid_row" },
                ) { _, row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        row.forEach { card ->
                            SearchArtistCircleCard(
                                card = card,
                                onClick = { onOpenCard(card) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat((3 - row.size).coerceAtLeast(0)) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        SearchSection.ALBUMS, SearchSection.PLAYLISTS -> {
            val gridCards = if (results.activeKey == SearchSection.ALBUMS) albums else playlists
            if (gridCards.isNotEmpty()) {
                val cardRows = gridCards.chunked(2)
                itemsIndexed(
                    items = cardRows,
                    key = { idx, row -> "search_col_grid_${idx}_${row.first().id}" },
                    contentType = { _, _ -> "search_collection_grid_row" },
                ) { _, row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        row.forEach { card ->
                            SearchCollectionSquareCard(
                                card = card,
                                onClick = { onOpenCard(card) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat((2 - row.size).coerceAtLeast(0)) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        else -> Unit
    }
}

internal fun LazyListScope.searchCatalogTrailingShelves(
    results: ThemedSearchDerivedState,
    onOpenCard: (AndroidHomeCard) -> Unit,
) {
    if (results.activeKey != SearchSection.CATALOG) return
    val albums = results.visibleCards.filter { it.kind == AndroidHomeCardKind.ALBUM }
    val playlists = results.visibleCards.filter { it.kind == AndroidHomeCardKind.PLAYLIST }

    if (albums.isNotEmpty()) {
        item(key = "search_catalog_albums_hdr", contentType = "section_header") {
            Spacer(Modifier.height(8.dp))
            SectionHeader(title = dev.sonata.android.ui.i18n.LocalSonataStrings.current.albums)
        }
        item(key = "search_catalog_albums_row", contentType = "search_albums_row") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(albums, key = { "cat_alb_${it.id}" }) { card ->
                    SearchCollectionSquareCard(
                        card = card,
                        onClick = { onOpenCard(card) },
                        modifier = Modifier.width(138.dp),
                    )
                }
            }
        }
    }

    if (playlists.isNotEmpty()) {
        item(key = "search_catalog_playlists_hdr", contentType = "section_header") {
            Spacer(Modifier.height(8.dp))
            SectionHeader(title = dev.sonata.android.ui.i18n.LocalSonataStrings.current.playlists)
        }
        item(key = "search_catalog_playlists_row", contentType = "search_playlists_row") {
            LazyRow(
                contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(playlists, key = { "cat_pl_${it.id}" }) { card ->
                    SearchCollectionSquareCard(
                        card = card,
                        onClick = { onOpenCard(card) },
                        modifier = Modifier.width(138.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchArtistCircleCard(
    card: AndroidHomeCard,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val thumb = remember(card.id, card.thumbnailUrl) { card.effectiveArtworkAt(CARD_ART_PX) }
    val request = rememberArtworkRequest(thumb, 360, 360)
    val sub = remember(card.subtitle, strings) {
        dev.sonata.android.ui.i18n.localizeHomeSubtitle(card.subtitle, card.kind, strings).trim().takeUnless {
            it.isBlank() || it.equals(strings.artistDefault, ignoreCase = true) ||
                it.equals("Artist", ignoreCase = true)
        }
    }
    Column(
        modifier = modifier.clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(CircleShape)
                .background(tokens.eclipseCard)
                .border(
                    width = if (tokens.isCrimsonReliquary) 1.dp else 0.5.dp,
                    color = if (tokens.isCrimsonReliquary) tokens.petalLavender.copy(alpha = 0.45f)
                    else tokens.cardStroke.copy(alpha = 0.65f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (request != null) {
                AsyncImage(
                    model = request,
                    contentDescription = card.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = SonataIcons.Person,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = card.title,
            style = MaterialTheme.typography.titleSmall.copy(fontSize = 13.sp),
            color = tokens.onSurfacePrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if (sub != null) {
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SearchCollectionSquareCard(
    card: AndroidHomeCard,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val thumb = remember(card.id, card.thumbnailUrl) { card.effectiveArtworkAt(CARD_ART_PX) }
    val request = rememberArtworkRequest(thumb, 360, 360)
    val artShape = when (tokens.designTheme) {
        DesignTheme.MATERIAL_3 -> RoundedCornerShape(16.dp)
        DesignTheme.CRIMSON_RELIQUARY -> RoundedCornerShape(12.dp)
        DesignTheme.BASIC -> RoundedCornerShape(14.dp)
    }
    val kind = if (card.kind == AndroidHomeCardKind.ALBUM) strings.albumLabel else strings.playlistLabel
    val sub = remember(card.subtitle, kind, strings) {
        dev.sonata.android.ui.i18n.localizeHomeSubtitle(card.subtitle, card.kind, strings).trim().takeUnless {
            it.isBlank() || it.equals(kind, ignoreCase = true) ||
                it.equals("Album", ignoreCase = true) ||
                it.equals("Playlist", ignoreCase = true)
        }
    }
    Column(
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(artShape)
                .background(tokens.eclipseCard)
                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), artShape),
            contentAlignment = Alignment.Center,
        ) {
            if (request != null) {
                AsyncImage(
                    model = request,
                    contentDescription = card.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = if (card.kind == AndroidHomeCardKind.PLAYLIST) SonataIcons.TabLibrary else SonataIcons.MusicNote,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            text = card.title,
            style = MaterialTheme.typography.titleSmall,
            color = tokens.onSurfacePrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = sub ?: kind,
            style = MaterialTheme.typography.bodySmall,
            color = tokens.onSurfaceSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
