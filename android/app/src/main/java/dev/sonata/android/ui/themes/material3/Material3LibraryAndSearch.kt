/*
 * Material 3 Expressive Library & Search screens.
 */
package dev.sonata.android.ui.themes.material3

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.sonata.android.LibrarySourceTab
import dev.sonata.android.SonataViewModel
import dev.sonata.android.viewmodel.belongsToActiveProviderOrPersonal
import dev.sonata.android.viewmodel.displayName
import dev.sonata.android.viewmodel.toKey
import dev.sonata.android.TrackScrollActivity
import dev.sonata.android.buildVisibleLibrarySourceTabs
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.filterPlaylistsForSourceTab
import dev.sonata.android.filterTracksForSourceTab
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.themes.ThemedCreatePersonalPlaylistDialog
import dev.sonata.android.ui.themes.rememberThemedLibraryDerivedState
import dev.sonata.android.searchCatalogItems
import dev.sonata.android.searchCatalogTrailingShelves
import dev.sonata.android.ui.themes.SearchSection
import dev.sonata.android.ui.themes.rememberThemedSearchDerivedState
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidTrack

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Material3LibraryScreen(
    libraryState: LibraryUiState,
    authState: AuthUiState,
    serversState: ServersSourcesUiState,
    homeShelves: List<AndroidHomeShelf>,
    homeTracks: List<AndroidTrack>,
    activeTrackId: String?,
    isPlaying: Boolean,
    downloadsCount: Int,
    latestDownloadCoverUrl: String?,
    listState: LazyListState,
    contentPadding: PaddingValues,
    appLanguage: AppLanguage,
    localMusicEnabled: Boolean,
    onSignIn: () -> Unit,
    onOpenPlaylist: (AndroidPlaylist) -> Unit,
    onPlaylistLongClick: (AndroidPlaylist, Rect?) -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenServers: (String?) -> Unit,
    onOpenArtist: (String, String) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onRescanLocalMusic: () -> Unit,
    onCreatePersonalPlaylist: (String) -> Unit,
    onLoadServerSource: (String) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    statsSummary: AndroidStatsSummary?,
    onOpenStats: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenDislikedSongs: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val srcStrings = remember(appLanguage) { sourcesStrings(appLanguage) }
    val haptics = LocalHapticFeedback.current

    val visibleTabs = remember(serversState.personalOnlyMode, localMusicEnabled, serversState.servers) {
        buildVisibleLibrarySourceTabs(
            personalOnlyMode = serversState.personalOnlyMode,
            localMusicEnabled = localMusicEnabled,
            servers = serversState.servers,
        )
    }
    var selectedTab by remember(visibleTabs) { mutableStateOf(LibrarySourceTab.ALL) }
    LaunchedEffect(visibleTabs) {
        if (selectedTab !in visibleTabs) selectedTab = LibrarySourceTab.ALL
    }
    var showCreatePersonalDialog by remember { mutableStateOf(false) }
    var newPersonalPlaylistName by remember { mutableStateOf("") }

    val activeProviderKey = authState.activeProvider.toKey()
    val libDerived = rememberThemedLibraryDerivedState(
        selectedTab = selectedTab,
        libraryState = libraryState,
        serversState = serversState,
        homeShelves = homeShelves,
        homeTracks = homeTracks,
        latestDownloadCoverUrl = latestDownloadCoverUrl,
        onLoadServerSource = onLoadServerSource,
        activeProviderKey = activeProviderKey,
    )
    val visibleSavedAlbums = remember(libraryState.savedAlbums, serversState.personalOnlyMode, activeProviderKey) {
        if (serversState.personalOnlyMode) {
            emptyList()
        } else {
            libraryState.savedAlbums.filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) }
        }
    }
    val pinnedIdSet = libDerived.pinnedIdSet
    val playlistColumns = libDerived.playlistColumns
    val playlistRows = libDerived.playlistRows
    val visibleTracks = libDerived.visibleTracks
    val libraryArtists = libDerived.libraryArtists

    if (showCreatePersonalDialog) {
        ThemedCreatePersonalPlaylistDialog(
            title = srcStrings.addPersonalPlaylist,
            value = newPersonalPlaylistName,
            onValueChange = { newPersonalPlaylistName = it },
            onConfirm = {
                val trimmed = newPersonalPlaylistName.trim()
                if (trimmed.isNotEmpty()) {
                    onCreatePersonalPlaylist(trimmed)
                    newPersonalPlaylistName = ""
                    showCreatePersonalDialog = false
                }
            },
            onDismiss = { showCreatePersonalDialog = false },
        )
    }

    TrackScrollActivity(listState)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 54.dp,
            bottom = contentPadding.calculateBottomPadding() + 28.dp,
        ),
    ) {
        item(key = "m3_lib_heading") {
            Text(
                text = strings.libraryHeading,
                style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.ExtraBold),
                color = scheme.onBackground,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
            )
        }

        if (visibleTabs.size > 1) {
            item(key = "m3_lib_chips") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(visibleTabs, key = { it.name }) { tab ->
                        val selected = tab == selectedTab
                        val label = when (tab) {
                            LibrarySourceTab.ALL -> srcStrings.tabAll
                            LibrarySourceTab.YOUTUBE -> authState.activeProvider.displayName()
                            LibrarySourceTab.LOCAL -> srcStrings.tabLocal
                            LibrarySourceTab.JELLYFIN -> "Jellyfin"
                            LibrarySourceTab.SUBSONIC -> "Subsonic"
                            LibrarySourceTab.SMB -> "SMB"
                            LibrarySourceTab.WEB_DAV -> "WebDAV"
                        }
                        FilterChip(
                            selected = selected,
                            onClick = { selectedTab = tab },
                            label = { Text(label) },
                            shape = RoundedCornerShape(12.dp),
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = scheme.surfaceContainer,
                                selectedContainerColor = scheme.secondaryContainer,
                                selectedLabelColor = scheme.onSecondaryContainer,
                            ),
                        )
                    }
                }
            }
        }

        // Compact light action pills (Stats moved to top Replay bar, Import removed, Servers hidden when empty)
        item(key = "m3_lib_tiles") {
            val hasServers = serversState.servers.isNotEmpty()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    M3TonalPillButton(
                        icon = SonataIcons.Download,
                        label = if (downloadsCount > 0) "${strings.downloads} ($downloadsCount)" else strings.downloads,
                        onClick = onOpenDownloads,
                        modifier = Modifier.weight(1f),
                    )
                    M3TonalPillButton(
                        icon = SonataIcons.Add,
                        label = srcStrings.addPersonalPlaylist,
                        onClick = { showCreatePersonalDialog = true },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (localMusicEnabled) {
                        M3TonalPillButton(
                            icon = SonataIcons.Folder,
                            label = srcStrings.tabLocal,
                            onClick = {
                                if (serversState.localMusicLibrary.permissionGranted) {
                                    onRescanLocalMusic()
                                    selectedTab = LibrarySourceTab.LOCAL
                                } else {
                                    onRequestLocalPermission()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (hasServers) {
                        M3TonalPillButton(
                            icon = SonataIcons.Settings,
                            label = strings.servers.serversTab,
                            onClick = { onOpenServers(null) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        if (visibleSavedAlbums.isNotEmpty() && (selectedTab == LibrarySourceTab.ALL || selectedTab == LibrarySourceTab.YOUTUBE)) {
            item(key = "m3_lib_albums_hdr") {
                SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                M3SectionHeader(title = strings.albums)
            }
            item(key = "m3_lib_albums_row") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(visibleSavedAlbums, key = { "m3alb_${it.id}" }) { album ->
                        M3GalleryCard(
                            title = album.title,
                            subtitle = album.subtitle,
                            artworkUrl = album.effectiveArtworkAt(CARD_ART_PX),
                            onClick = {
                                onOpenPlaylist(
                                    AndroidPlaylist(
                                        id = album.id,
                                        name = album.title,
                                        thumbnailUrl = album.thumbnailUrl,
                                        isOwned = false,
                                    ),
                                )
                            },
                            onLongClick = null,
                        )
                    }
                }
            }
        }

        if (libraryArtists.isNotEmpty() && selectedTab == LibrarySourceTab.ALL) {
            item(key = "m3_lib_artists_hdr") {
                SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                M3SectionHeader(title = strings.artists)
            }
            item(key = "m3_lib_artists_row") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(libraryArtists, key = { "m3a_${it.title}" }) { card ->
                        M3GalleryCard(
                            title = card.title,
                            subtitle = "",
                            artworkUrl = card.thumbnailUrl,
                            isCircle = true,
                            onClick = { onOpenArtist(card.id, card.title) },
                            onLongClick = null,
                            modifier = Modifier.width(86.dp),
                        )
                    }
                }
            }
        }

        if (playlistRows.isNotEmpty()) {
            item(key = "m3_lib_pl_hdr") {
                SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                M3SectionHeader(title = strings.playlists)
            }
            itemsIndexed(playlistRows, key = { rIdx, _ -> "m3_pl_row_$rIdx" }) { _, row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    row.forEach { playlist ->
                        val bounds = rememberLayoutBoundsHolder()
                        val req = rememberArtworkRequest(playlist.thumbnailUrl.artworkAt(CARD_ART_PX), 360, 360)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = scheme.surfaceContainer,
                            tonalElevation = 1.dp,
                            modifier = Modifier
                                .weight(1f)
                                .onGloballyPositioned { bounds.coordinates = it }
                                .clip(RoundedCornerShape(16.dp))
                                .combinedClickable(
                                    onClick = { onOpenPlaylist(playlist) },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onPlaylistLongClick(playlist, bounds.boundsInRoot())
                                    },
                                ),
                        ) {
                            Column(modifier = Modifier.padding(8.dp)) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(scheme.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (req != null) {
                                        AsyncImage(
                                            model = req,
                                            contentDescription = playlist.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Icon(
                                            imageVector = SonataIcons.TabLibrary,
                                            contentDescription = null,
                                            tint = scheme.primary,
                                            modifier = Modifier.size(30.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                val displayName = dev.sonata.android.ui.i18n.localizePlaylistName(
                                    playlist.id,
                                    playlist.name,
                                    strings,
                                )
                                Text(
                                    text = displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    repeat((playlistColumns - row.size).coerceAtLeast(0)) { Spacer(Modifier.weight(1f)) }
                }
            }
        }

        if (visibleTracks.isNotEmpty()) {
            item(key = "m3_lib_tracks") {
                M3SectionHeader(title = strings.songs)
                Surface(
                    shape = M3HeroShape,
                    color = scheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER),
                ) {
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        visibleTracks.take(20).forEach { tr ->
                            M3ExpressiveTrackRow(
                                track = tr,
                                isCurrent = tr.id == activeTrackId,
                                isPlaying = isPlaying,
                                onClick = { onPlayTrack(tr, visibleTracks) },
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


@Composable
private fun M3TonalPillButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    FilledTonalButton(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        shape = CircleShape,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = scheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Material3SearchScreen(
    searchState: SearchUiState,
    homeState: HomeExploreUiState,
    libraryState: LibraryUiState,
    serversState: ServersSourcesUiState,
    activeProvider: uniffi.sonata_android.AndroidCatalogProvider = uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC,
    activeTrackId: String?,
    isPlaying: Boolean,
    listState: LazyListState,
    contentPadding: PaddingValues,
    appLanguage: AppLanguage,
    onSearchQuery: (String) -> Unit,
    onRemoveRecentSearch: (String) -> Unit,
    onClearRecentSearches: () -> Unit,
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onTrackOptions: (AndroidTrack, Rect?) -> Unit,
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit,
    onOpenPlaylist: (AndroidPlaylist) -> Unit,
    onOpenCard: (AndroidHomeCard) -> Unit,
    onOpenAlbumOrPlaylist: (String, String, String?, String?, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val strings = LocalSonataStrings.current
    val haptics = LocalHapticFeedback.current
    val hasEnabledServers = remember(serversState.servers, searchState.serverSearchResult) {
        serversState.servers.any { it.enabled } || searchState.serverSearchResult != null
    }
    var selectedSegment by remember(hasEnabledServers, serversState.personalOnlyMode, activeProvider, searchState.selectedExtensionProviderId) { mutableIntStateOf(0) }
    val searchDerived = rememberThemedSearchDerivedState(
        selectedSegment = selectedSegment,
        hasEnabledServers = hasEnabledServers,
        searchState = searchState,
        homeState = homeState,
        libraryState = libraryState,
        serversState = serversState,
        appLanguage = appLanguage,
        activeProvider = activeProvider,
    )
    val segments = searchDerived.segments
    val isExtensionSearchActive = searchDerived.isExtensionSearchActive
    val activeKey = searchDerived.activeKey
    val recentTracks = searchDerived.recentTracks
    val filteredLibTracks = searchDerived.filteredLibTracks
    val filteredPlaylists = searchDerived.filteredPlaylists

    TrackScrollActivity(listState)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 28.dp,
        ),
    ) {
        if (searchState.query.isBlank()) {
            if (searchState.recentSearches.isNotEmpty()) {
                item(key = "m3_search_rec_hdr") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.recentSearches,
                            style = MaterialTheme.typography.titleLarge,
                            color = scheme.onBackground,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onClearRecentSearches) {
                            Text(strings.clear)
                        }
                    }
                }
                item(key = "m3_search_chips") {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        searchState.recentSearches.take(10).forEach { chip ->
                            InputChip(
                                selected = false,
                                onClick = { onSearchQuery(chip) },
                                label = { Text(chip) },
                                trailingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(CircleShape)
                                            .clickable {
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                onRemoveRecentSearch(chip)
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = SonataIcons.Close,
                                            contentDescription = strings.remove,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }
                }
            }

            if (recentTracks.isNotEmpty()) {
                item(key = "m3_search_recent_hdr") {
                    M3SectionHeader(title = strings.lastPlayed)
                }
                items(recentTracks.chunked(3), key = { r -> "m3sr_${r.first().id}" }) { row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        row.forEach { tr ->
                            M3GalleryCard(
                                title = tr.title,
                                subtitle = tr.artist,
                                artworkUrl = tr.effectiveArtworkAt(CARD_ART_PX),
                                onClick = { onPlayTrack(tr, recentTracks) },
                                onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat((3 - row.size).coerceAtLeast(0)) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        } else {
            if (!isExtensionSearchActive) {
                item(key = "m3_search_scope") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(segments) { idx, label ->
                            FilterChip(
                                selected = idx == selectedSegment,
                                onClick = {
                                    if (idx != selectedSegment) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        selectedSegment = idx
                                    }
                                },
                                label = { Text(label) },
                                shape = RoundedCornerShape(12.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = scheme.surfaceContainer,
                                    selectedContainerColor = scheme.secondaryContainer,
                                    selectedLabelColor = scheme.onSecondaryContainer,
                                ),
                            )
                        }
                    }
                }
            }

            if ((searchState.loading && activeKey != SearchSection.SERVERS && activeKey != SearchSection.LIBRARY) || (searchState.serverSearchLoading && activeKey == SearchSection.SERVERS)) {
                item(key = "m3_search_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
            }

            searchCatalogItems(searchDerived, onOpenCard)
            when (activeKey) {
                SearchSection.ARTISTS, SearchSection.ALBUMS -> Unit
                SearchSection.CATALOG, SearchSection.SONGS -> {
                    if (isExtensionSearchActive && !searchState.loading && searchState.tracks.isEmpty()) {
                        item(key = "m3_ext_empty") {
                            Text(
                                text = searchState.extensionSearchError?.takeIf { it.isNotBlank() }
                                    ?: strings.songsFoundCount(0),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                            )
                        }
                    }
                    if (searchState.tracks.isNotEmpty()) {
                        item(key = "m3_yt_group") {
                            Surface(
                                shape = M3HeroShape,
                                color = scheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER),
                            ) {
                                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                    searchState.tracks.forEach { tr ->
                                        M3ExpressiveTrackRow(
                                            track = tr,
                                            isCurrent = tr.id == activeTrackId,
                                            isPlaying = isPlaying,
                                            onClick = { onPlayTrack(tr, searchState.tracks) },
                                            onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (activeKey == SearchSection.CATALOG) {
                        searchCatalogTrailingShelves(searchDerived, onOpenCard)
                    }
                }
                SearchSection.SERVERS -> {
                    val srv = searchState.serverSearchResult
                    val tracks = srv?.tracks.orEmpty()
                    if (tracks.isNotEmpty()) {
                        item(key = "m3_srv_tracks") {
                            Surface(
                                shape = M3HeroShape,
                                color = scheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER),
                            ) {
                                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                    tracks.forEach { tr ->
                                        M3ExpressiveTrackRow(
                                            track = tr,
                                            isCurrent = tr.id == activeTrackId,
                                            isPlaying = isPlaying,
                                            onClick = { onPlayTrack(tr, tracks) },
                                            onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val albums = srv?.albums.orEmpty()
                    itemsIndexed(albums, key = { idx, c -> "m3_salb_${idx}_${c.id}" }) { _, card ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = scheme.surfaceContainerHigh,
                            tonalElevation = 1.dp,
                            onClick = {
                                onOpenAlbumOrPlaylist(card.id, card.title, card.thumbnailUrl, card.subtitle, strings.albumLabel)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 4.dp)
                                .heightIn(min = 52.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(SonataIcons.MusicNote, contentDescription = null, tint = scheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = card.title,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(SonataIcons.ChevronRight, contentDescription = null, tint = scheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                SearchSection.LIBRARY -> {
                    if (filteredLibTracks.isNotEmpty()) {
                        item(key = "m3_lib_search_group") {
                            Surface(
                                shape = M3HeroShape,
                                color = scheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER),
                            ) {
                                Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                    filteredLibTracks.forEach { tr ->
                                        M3ExpressiveTrackRow(
                                            track = tr,
                                            isCurrent = tr.id == activeTrackId,
                                            isPlaying = isPlaying,
                                            onClick = { onPlayTrack(tr, filteredLibTracks) },
                                            onOptions = { bounds -> onTrackOptions(tr, bounds) },
                                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                SearchSection.PLAYLISTS -> {
                    itemsIndexed(filteredPlaylists, key = { idx, pl -> "m3_spl_${idx}_${pl.id}" }) { _, pl ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = scheme.surfaceContainerHigh,
                            tonalElevation = 1.dp,
                            onClick = { onOpenPlaylist(pl) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = PAGE_GUTTER, vertical = 4.dp)
                                .heightIn(min = 52.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(SonataIcons.TabLibrary, contentDescription = null, tint = scheme.primary)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = pl.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(SonataIcons.ChevronRight, contentDescription = null, tint = scheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
