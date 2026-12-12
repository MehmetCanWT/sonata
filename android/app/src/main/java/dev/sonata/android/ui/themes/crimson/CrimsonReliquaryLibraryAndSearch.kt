/*
 * Crimson Reliquary Library & Search screens.
 */
package dev.sonata.android.ui.themes.crimson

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.LibrarySourceTab
import dev.sonata.android.SignInBanner
import dev.sonata.android.SonataViewModel
import dev.sonata.android.TrackScrollActivity
import dev.sonata.android.buildVisibleLibrarySourceTabs
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.filterPlaylistsForSourceTab
import dev.sonata.android.filterTracksForSourceTab
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.SonataSectionDivider
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.ui.theme.LocalLunariaColors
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
internal fun CrimsonLibraryScreen(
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
    connectDeviceLabel: String?,
    onOpenStats: () -> Unit,
    onOpenConnect: () -> Unit,
    onOpenDislikedSongs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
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

    val downloadsPlaylist = remember(latestDownloadCoverUrl, strings) {
        AndroidPlaylist(
            id = SonataViewModel.DOWNLOADS_PLAYLIST_ID,
            name = strings.downloads,
            thumbnailUrl = latestDownloadCoverUrl,
        )
    }
    val pinnedIdSet = remember(libraryState.pinnedCollections) {
        libraryState.pinnedCollections.mapTo(HashSet()) { normalizeCollectionId(it.id) }
    }
    val combinedPlaylists = remember(
        selectedTab,
        downloadsPlaylist,
        libraryState.playlists,
        libraryState.pinnedCollections,
        pinnedIdSet,
        serversState.personalOnlyMode,
    ) {
        val baseById = LinkedHashMap<String, AndroidPlaylist>().apply {
            if (!serversState.personalOnlyMode) {
                put(normalizeCollectionId(downloadsPlaylist.id), downloadsPlaylist)
            }
            libraryState.playlists.forEach { pl ->
                val norm = normalizeCollectionId(pl.id)
                if (norm.isNotBlank() && norm != normalizeCollectionId(SonataViewModel.DOWNLOADS_PLAYLIST_ID)) {
                    putIfAbsent(norm, pl)
                }
            }
        }
        val ordered = ArrayList<AndroidPlaylist>(libraryState.pinnedCollections.size + baseById.size)
        val addedKeys = HashSet<String>()
        libraryState.pinnedCollections.forEach { pinned ->
            val norm = normalizeCollectionId(pinned.id)
            if (norm.isNotBlank() && addedKeys.add(norm)) {
                val base = baseById[norm]
                val resolved = if (base != null) {
                    if (base.thumbnailUrl.isNullOrBlank() && !pinned.coverUrl.isNullOrBlank()) {
                        base.copy(thumbnailUrl = pinned.coverUrl)
                    } else {
                        base
                    }
                } else {
                    AndroidPlaylist(
                        id = pinned.id,
                        name = pinned.title,
                        thumbnailUrl = pinned.coverUrl,
                        isOwned = false,
                    )
                }
                ordered.add(resolved)
            }
        }
        baseById.forEach { (norm, pl) ->
            if (norm !in pinnedIdSet && addedKeys.add(norm)) ordered.add(pl)
        }
        filterPlaylistsForSourceTab(selectedTab, ordered, serversState.personalOnlyMode)
    }

    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val playlistColumns = ((screenWidthDp - 32) / 160).coerceIn(2, 5)
    val playlistRows = remember(combinedPlaylists, playlistColumns) { combinedPlaylists.chunked(playlistColumns) }

    val activeServerKind = when (selectedTab) {
        LibrarySourceTab.JELLYFIN -> AndroidServerKind.JELLYFIN
        LibrarySourceTab.SUBSONIC -> AndroidServerKind.SUBSONIC
        LibrarySourceTab.SMB -> AndroidServerKind.SMB
        LibrarySourceTab.WEB_DAV -> AndroidServerKind.WEB_DAV
        else -> null
    }
    LaunchedEffect(selectedTab, serversState.servers) {
        if (activeServerKind != null) {
            serversState.servers.filter { it.enabled && it.kind == activeServerKind }.forEach { srv ->
                onLoadServerSource(srv.id)
            }
        }
    }

    if (showCreatePersonalDialog) {
        AlertDialog(
            onDismissRequest = { showCreatePersonalDialog = false },
            containerColor = tokens.eclipseSurface,
            title = { Text(srcStrings.addPersonalPlaylist, color = tokens.onSurfacePrimary) },
            text = {
                OutlinedTextField(
                    value = newPersonalPlaylistName,
                    onValueChange = { newPersonalPlaylistName = it },
                    placeholder = { Text(strings.playlistName) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newPersonalPlaylistName.trim()
                        if (trimmed.isNotEmpty()) {
                            onCreatePersonalPlaylist(trimmed)
                            newPersonalPlaylistName = ""
                            showCreatePersonalDialog = false
                        }
                    },
                ) {
                    Text(strings.create, color = tokens.petalLavender)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreatePersonalDialog = false }) {
                    Text(strings.cancel, color = tokens.onSurfaceSecondary)
                }
            },
        )
    }

    val visibleTracks = remember(selectedTab, homeTracks, serversState.personalOnlyMode, serversState.localMusicLibrary.tracks) {
        if (selectedTab == LibrarySourceTab.LOCAL) {
            serversState.localMusicLibrary.tracks.map { it.toAndroidTrack() }
        } else {
            filterTracksForSourceTab(selectedTab, homeTracks, serversState.personalOnlyMode)
        }
    }

    val libraryArtists = remember(libraryState.recentArtistCards, libraryState.lastPlayedTracks, homeShelves, serversState.personalOnlyMode, strings) {
        val merged = linkedMapOf<String, AndroidHomeCard>()
        if (!serversState.personalOnlyMode) {
            libraryState.recentArtistCards.forEach { c ->
                val k = c.title.trim().lowercase()
                if (k.isNotBlank()) merged.putIfAbsent(k, c)
            }
        }
        libraryState.lastPlayedTracks.take(12).forEach { track ->
            val artist = track.artist.substringBefore(",").substringBefore("&").trim()
            val key = artist.lowercase()
            if (key.isNotBlank() && !merged.containsKey(key)) {
                merged[key] = AndroidHomeCard(
                    kind = AndroidHomeCardKind.ARTIST,
                    id = "",
                    title = artist,
                    subtitle = strings.recentlyPlayedFallback,
                    thumbnailUrl = track.thumbnailUrl,
                    track = null,
                )
            }
        }
        merged.values.take(12)
    }

    val effectivePadding = PaddingValues(
        top = contentPadding.calculateTopPadding() + 46.dp,
        bottom = contentPadding.calculateBottomPadding() + 28.dp,
    )

    TrackScrollActivity(listState)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = effectivePadding,
    ) {
        item(key = "crimson_lib_heading", contentType = "lib_heading") {
            Text(
                text = strings.libraryHeading,
                style = MaterialTheme.typography.displayLarge.copy(fontFamily = FontFamily.Serif),
                color = tokens.onSurfacePrimary,
                modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
            )
        }

        if (visibleTabs.size > 1) {
            item(key = "crimson_lib_tabs", contentType = "lib_tabs") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(visibleTabs, key = { it.name }) { tab ->
                        val selected = tab == selectedTab
                        val label = when (tab) {
                            LibrarySourceTab.ALL -> srcStrings.tabAll
                            LibrarySourceTab.YOUTUBE -> srcStrings.tabYouTube
                            LibrarySourceTab.LOCAL -> srcStrings.tabLocal
                            LibrarySourceTab.JELLYFIN -> "Jellyfin"
                            LibrarySourceTab.SUBSONIC -> "Subsonic"
                            LibrarySourceTab.SMB -> "SMB"
                            LibrarySourceTab.WEB_DAV -> "WebDAV"
                        }
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { selectedTab = tab }
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                ),
                                color = if (selected) tokens.onSurfacePrimary else tokens.onSurfaceSecondary,
                            )
                            Spacer(Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .width(24.dp)
                                    .height(2.dp)
                                    .clip(CircleShape)
                                    .background(if (selected) tokens.petalLavender else Color.Transparent),
                            )
                        }
                    }
                }
            }
        }

        if (!authState.signedIn && !serversState.personalOnlyMode) {
            item(key = "crimson_lib_signin", contentType = "signin") {
                SignInBanner(onSignIn = onSignIn, modifier = Modifier.padding(vertical = 6.dp))
            }
        }

        // Quick Reliquary Nav Rows (light & airy, hiding Servers when empty)
        item(key = "crimson_lib_nav_rows", contentType = "nav_rows") {
            val hasServers = serversState.servers.isNotEmpty()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PAGE_GUTTER, vertical = 6.dp)
                    .clip(CrimsonCardShape)
                    .background(tokens.eclipseCard)
                    .border(0.75.dp, tokens.cardStroke, CrimsonCardShape),
            ) {
                CrimsonLibRow(
                    icon = SonataIcons.Download,
                    title = strings.downloads,
                    trailing = if (downloadsCount > 0) downloadsCount.toString() else null,
                    onClick = onOpenDownloads,
                    showDivider = true,
                )
                if (hasServers) {
                    CrimsonLibRow(
                        icon = SonataIcons.Wifi,
                        title = strings.servers.serversTab,
                        trailing = serversState.servers.count { it.enabled }.takeIf { it > 0 }?.toString(),
                        onClick = { onOpenServers(null) },
                        showDivider = true,
                    )
                }
                if (localMusicEnabled) {
                    CrimsonLibRow(
                        icon = SonataIcons.Folder,
                        title = srcStrings.tabLocal,
                        trailing = serversState.localMusicLibrary.tracks.size.takeIf { it > 0 }?.toString(),
                        onClick = {
                            if (serversState.localMusicLibrary.permissionGranted) {
                                onRescanLocalMusic()
                                selectedTab = LibrarySourceTab.LOCAL
                            } else {
                                onRequestLocalPermission()
                            }
                        },
                        showDivider = true,
                    )
                }
                CrimsonLibRow(
                    icon = SonataIcons.ThumbDown,
                    title = strings.dislikedSongs,
                    trailing = null,
                    onClick = onOpenDislikedSongs,
                    showDivider = true,
                )
                CrimsonLibRow(
                    icon = SonataIcons.Add,
                    title = srcStrings.addPersonalPlaylist,
                    trailing = null,
                    onClick = { showCreatePersonalDialog = true },
                    showDivider = false,
                )
            }
        }

        if (libraryArtists.isNotEmpty() && selectedTab == LibrarySourceTab.ALL) {
            item(key = "crimson_lib_artists_hdr", contentType = "section_hdr") {
                SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                CrimsonSectionHeader(title = strings.artists)
            }
            item(key = "crimson_lib_artists_row", contentType = "artists_row") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(libraryArtists, key = { "ca_${it.title}" }) { card ->
                        val artUrl = remember(card.thumbnailUrl) { card.thumbnailUrl.artworkAt(CARD_ART_PX) }
                        val artReq = rememberArtworkRequest(artUrl, 240, 240)
                        Column(
                            modifier = Modifier
                                .width(84.dp)
                                .clickable { onOpenArtist(card.id, card.title) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(78.dp)
                                    .clip(CircleShape)
                                    .background(tokens.eclipseCard)
                                    .border(1.dp, tokens.petalLavender.copy(alpha = 0.45f), CircleShape),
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
                                        imageVector = SonataIcons.Person,
                                        contentDescription = null,
                                        tint = tokens.onSurfaceSecondary,
                                    )
                                }
                            }
                            Text(
                                text = card.title,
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

        if (playlistRows.isNotEmpty()) {
            item(key = "crimson_lib_pl_hdr", contentType = "section_hdr") {
                SonataSectionDivider(modifier = Modifier.padding(vertical = 4.dp))
                CrimsonSectionHeader(title = strings.playlists)
            }
            itemsIndexed(
                items = playlistRows,
                key = { rIdx, _ -> "crimson_pl_row_$rIdx" },
                contentType = { _, _ -> "pl_grid_row" },
            ) { _, row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    row.forEach { playlist ->
                        val bounds = rememberLayoutBoundsHolder()
                        val thumb = remember(playlist.thumbnailUrl) { playlist.thumbnailUrl.artworkAt(CARD_ART_PX) }
                        val req = rememberArtworkRequest(thumb, 360, 360)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .onGloballyPositioned { bounds.coordinates = it }
                                .combinedClickable(
                                    onClick = { onOpenPlaylist(playlist) },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onPlaylistLongClick(playlist, bounds.boundsInRoot())
                                    },
                                ),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(CrimsonCardShape)
                                    .background(tokens.eclipseCard)
                                    .border(0.85.dp, tokens.cardStroke, CrimsonCardShape),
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
                                        tint = tokens.petalLavender,
                                        modifier = Modifier.size(30.dp),
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = playlist.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = tokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat((playlistColumns - row.size).coerceAtLeast(0)) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        if (visibleTracks.isNotEmpty()) {
            item(key = "crimson_lib_tracks_hdr", contentType = "section_hdr") {
                Spacer(Modifier.height(8.dp))
                CrimsonSectionHeader(title = strings.songs)
            }
            itemsIndexed(
                items = visibleTracks.take(24),
                key = { idx, tr -> "crimson_lib_trk_${tr.id}_$idx" },
                contentType = { _, _ -> "crimson_track_row" },
            ) { idx, track ->
                CrimsonTrackRow(
                    track = track,
                    isCurrent = track.id == activeTrackId,
                    isPlaying = isPlaying,
                    onClick = { onPlayTrack(track, visibleTracks) },
                    onOptions = { bounds -> onTrackOptions(track, bounds) },
                    onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                    showDivider = idx < visibleTracks.take(24).lastIndex,
                )
            }
        }
    }
}

@Composable
private fun CrimsonLibRow(
    icon: ImageVector,
    title: String,
    trailing: String?,
    onClick: () -> Unit,
    showDivider: Boolean,
) {
    val tokens = LocalLunariaColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = tokens.petalLavender,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = tokens.onSurfacePrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!trailing.isNullOrBlank()) {
                Text(
                    text = trailing,
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.onSurfaceSecondary,
                )
            }
            Icon(
                imageVector = SonataIcons.ChevronRight,
                contentDescription = null,
                tint = tokens.onSurfaceSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
        if (showDivider) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 46.dp, end = 14.dp)
                    .height(0.5.dp)
                    .background(tokens.cardStroke),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun CrimsonSearchScreen(
    searchState: SearchUiState,
    homeState: HomeExploreUiState,
    libraryState: LibraryUiState,
    serversState: ServersSourcesUiState,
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
    onOpenAlbumOrPlaylist: (String, String, String?, String?, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val primarySegmentLabel = remember(serversState.personalOnlyMode, appLanguage) {
        if (serversState.personalOnlyMode) sourcesStrings(appLanguage).tabLocal else "YouTube"
    }
    val hasEnabledServers = remember(serversState.servers, searchState.serverSearchResult) {
        serversState.servers.any { it.enabled } || searchState.serverSearchResult != null
    }
    var selectedSegment by remember(hasEnabledServers, serversState.personalOnlyMode) { mutableIntStateOf(0) }
    val segments = remember(strings, hasEnabledServers, primarySegmentLabel) {
        if (hasEnabledServers) {
            listOf(primarySegmentLabel, strings.servers.serversTab, strings.libraryHeading, strings.playlists)
        } else {
            listOf(primarySegmentLabel, strings.libraryHeading, strings.playlists)
        }
    }
    val isExtensionSearchActive = !searchState.selectedExtensionProviderId.isNullOrBlank()
    val activeKey = if (isExtensionSearchActive) {
        "YOUTUBE"
    } else if (hasEnabledServers) {
        when (selectedSegment) {
            0 -> "YOUTUBE"
            1 -> "SERVERS"
            2 -> "LIBRARY"
            else -> "PLAYLISTS"
        }
    } else {
        when (selectedSegment) {
            0 -> "YOUTUBE"
            1 -> "LIBRARY"
            else -> "PLAYLISTS"
        }
    }

    val recentTracks = remember(libraryState.lastPlayedTracks, homeState.tracks, serversState.personalOnlyMode) {
        val pool = if (serversState.personalOnlyMode) {
            libraryState.lastPlayedTracks.filter { isPersonalTrackId(it.id) }
        } else {
            libraryState.lastPlayedTracks + homeState.tracks
        }
        pool.filter { !it.thumbnailUrl.isNullOrBlank() }.distinctBy { it.id }.take(6)
    }

    val filteredLibTracks = remember(serversState.localMusicLibrary.tracks, libraryState.lastPlayedTracks, searchState.query) {
        val pool = (serversState.localMusicLibrary.tracks.map { it.toAndroidTrack() } + libraryState.lastPlayedTracks).distinctBy { it.id }
        if (searchState.query.isBlank()) pool
        else pool.filter {
            it.title.contains(searchState.query, ignoreCase = true) ||
                it.artist.contains(searchState.query, ignoreCase = true) ||
                it.album.contains(searchState.query, ignoreCase = true)
        }
    }
    val filteredPlaylists = remember(libraryState.playlists, searchState.query) {
        if (searchState.query.isBlank()) libraryState.playlists
        else libraryState.playlists.filter { it.name.contains(searchState.query, ignoreCase = true) }
    }

    val effectivePadding = PaddingValues(
        top = contentPadding.calculateTopPadding() + 8.dp,
        bottom = contentPadding.calculateBottomPadding() + 28.dp,
    )

    TrackScrollActivity(listState)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = effectivePadding,
    ) {
        if (searchState.query.isBlank()) {
            if (searchState.recentSearches.isNotEmpty()) {
                item(key = "crimson_search_rec_hdr", contentType = "section_hdr") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.recentSearches,
                            style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Serif),
                            color = tokens.onSurfacePrimary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onClearRecentSearches) {
                            Text(strings.clear, color = tokens.petalLavender)
                        }
                    }
                }
                item(key = "crimson_search_chips", contentType = "chips") {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        searchState.recentSearches.take(10).forEach { chip ->
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(tokens.eclipseCard)
                                    .border(0.75.dp, tokens.cardStroke, CircleShape)
                                    .clickable { onSearchQuery(chip) }
                                    .padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = chip,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = tokens.onSurfacePrimary,
                                )
                                Icon(
                                    imageVector = SonataIcons.Close,
                                    contentDescription = strings.remove,
                                    tint = tokens.onSurfaceSecondary,
                                    modifier = Modifier
                                        .size(14.dp)
                                        .clickable { onRemoveRecentSearch(chip) },
                                )
                            }
                        }
                    }
                }
            }

            if (recentTracks.isNotEmpty()) {
                item(key = "crimson_search_covers_hdr", contentType = "section_hdr") {
                    SonataSectionDivider(modifier = Modifier.padding(vertical = 2.dp))
                    CrimsonSectionHeader(title = strings.lastPlayed)
                }
                items(recentTracks.chunked(3), key = { r -> "csr_${r.first().id}" }) { row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        row.forEach { tr ->
                            CrimsonGalleryCard(
                                title = tr.title,
                                subtitle = tr.artist,
                                artworkUrl = tr.thumbnailUrl,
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
                item(key = "crimson_search_segs", contentType = "segments") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        segments.forEachIndexed { idx, label ->
                            val selected = idx == selectedSegment
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(CircleShape)
                                    .background(if (selected) tokens.petalLavender else tokens.eclipseCard)
                                    .border(
                                        0.75.dp,
                                        if (selected) tokens.petalLavender else tokens.cardStroke,
                                        CircleShape,
                                    )
                                    .clickable { selectedSegment = idx }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) Color.White else tokens.onSurfaceSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if ((searchState.loading && activeKey == "YOUTUBE") || (searchState.serverSearchLoading && activeKey == "SERVERS")) {
                item(key = "crimson_search_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = tokens.petalLavender, strokeWidth = 2.5.dp)
                    }
                }
            }

            when (activeKey) {
                "YOUTUBE" -> {
                    if (isExtensionSearchActive && !searchState.loading && searchState.tracks.isEmpty()) {
                        item(key = "crimson_ext_empty") {
                            Text(
                                text = searchState.extensionSearchError?.takeIf { it.isNotBlank() }
                                    ?: strings.songsFoundCount(0),
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.onSurfaceSecondary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                            )
                        }
                    }
                    itemsIndexed(
                        items = searchState.tracks,
                        key = { idx, tr -> "cyt_${idx}_${tr.id}" },
                    ) { idx, tr ->
                        CrimsonTrackRow(
                            track = tr,
                            isCurrent = tr.id == activeTrackId,
                            isPlaying = isPlaying,
                            onClick = { onPlayTrack(tr, searchState.tracks) },
                            onOptions = { bounds -> onTrackOptions(tr, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                            showDivider = idx < searchState.tracks.lastIndex,
                        )
                    }
                }
                "SERVERS" -> {
                    val srv = searchState.serverSearchResult
                    val tracks = srv?.tracks.orEmpty()
                    itemsIndexed(tracks, key = { idx, tr -> "csrv_${idx}_${tr.id}" }) { idx, tr ->
                        CrimsonTrackRow(
                            track = tr,
                            isCurrent = tr.id == activeTrackId,
                            isPlaying = isPlaying,
                            onClick = { onPlayTrack(tr, tracks) },
                            onOptions = { bounds -> onTrackOptions(tr, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                            showDivider = idx < tracks.lastIndex,
                        )
                    }
                    val albums = srv?.albums.orEmpty()
                    itemsIndexed(albums, key = { idx, c -> "csrv_alb_${idx}_${c.id}" }) { _, card ->
                        CrimsonLibRow(
                            icon = SonataIcons.MusicNote,
                            title = card.title,
                            trailing = card.subtitle.takeIf { it.isNotBlank() },
                            onClick = {
                                onOpenAlbumOrPlaylist(card.id, card.title, card.thumbnailUrl, card.subtitle, "Album")
                            },
                            showDivider = true,
                        )
                    }
                }
                "LIBRARY" -> {
                    itemsIndexed(filteredLibTracks, key = { idx, tr -> "clib_${idx}_${tr.id}" }) { idx, tr ->
                        CrimsonTrackRow(
                            track = tr,
                            isCurrent = tr.id == activeTrackId,
                            isPlaying = isPlaying,
                            onClick = { onPlayTrack(tr, filteredLibTracks) },
                            onOptions = { bounds -> onTrackOptions(tr, bounds) },
                            onLongClick = { bounds -> onTrackLongClick(tr, bounds) },
                            showDivider = idx < filteredLibTracks.lastIndex,
                        )
                    }
                }
                else -> {
                    itemsIndexed(filteredPlaylists, key = { idx, pl -> "cpl_${idx}_${pl.id}" }) { _, pl ->
                        CrimsonLibRow(
                            icon = SonataIcons.TabLibrary,
                            title = pl.name,
                            trailing = null,
                            onClick = { onOpenPlaylist(pl) },
                            showDivider = true,
                        )
                    }
                }
            }
        }
    }
}
