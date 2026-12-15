/*
 * Shared Library and Search derived state and dialog helpers used by themed
 * screen variants (Crimson Reliquary and Material 3 Expressive).
 */
package dev.sonata.android.ui.themes

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import dev.sonata.android.LibrarySourceTab
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.filterPlaylistsForSourceTab
import dev.sonata.android.filterTracksForSourceTab
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.displayName
import uniffi.sonata_android.AndroidCatalogProvider
import dev.sonata.android.viewmodel.belongsToActiveProviderOrPersonal
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidTrack

internal data class ThemedLibraryDerivedState(
    val pinnedIdSet: Set<String>,
    val combinedPlaylists: List<AndroidPlaylist>,
    val playlistColumns: Int,
    val playlistRows: List<List<AndroidPlaylist>>,
    val visibleTracks: List<AndroidTrack>,
    val libraryArtists: List<AndroidHomeCard>,
)

@Composable
internal fun rememberThemedLibraryDerivedState(
    selectedTab: LibrarySourceTab,
    libraryState: LibraryUiState,
    serversState: ServersSourcesUiState,
    homeShelves: List<AndroidHomeShelf>,
    homeTracks: List<AndroidTrack>,
    latestDownloadCoverUrl: String?,
    onLoadServerSource: (String) -> Unit,
    activeProviderKey: String = "ytm",
): ThemedLibraryDerivedState {
    val strings = LocalSonataStrings.current
    val downloadsPlaylist = remember(latestDownloadCoverUrl, strings) {
        AndroidPlaylist(
            id = SonataViewModel.DOWNLOADS_PLAYLIST_ID,
            name = strings.downloads,
            thumbnailUrl = latestDownloadCoverUrl,
        )
    }
    val visiblePinnedCollections = remember(libraryState.pinnedCollections, activeProviderKey) {
        libraryState.pinnedCollections.filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) }
    }
    val pinnedIdSet = remember(visiblePinnedCollections) {
        visiblePinnedCollections.mapTo(HashSet()) { normalizeCollectionId(it.id) }
    }
    val combinedPlaylists = remember(
        selectedTab,
        downloadsPlaylist,
        libraryState.playlists,
        visiblePinnedCollections,
        pinnedIdSet,
        serversState.personalOnlyMode,
        activeProviderKey,
    ) {
        val baseById = LinkedHashMap<String, AndroidPlaylist>().apply {
            if (!serversState.personalOnlyMode) {
                put(normalizeCollectionId(downloadsPlaylist.id), downloadsPlaylist)
            }
            libraryState.playlists
                .filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) }
                .forEach { pl ->
                    val norm = normalizeCollectionId(pl.id)
                    if (norm.isNotBlank() && norm != normalizeCollectionId(SonataViewModel.DOWNLOADS_PLAYLIST_ID)) {
                        putIfAbsent(norm, pl)
                    }
                }
        }
        val ordered = ArrayList<AndroidPlaylist>(visiblePinnedCollections.size + baseById.size)
        val addedKeys = HashSet<String>()
        visiblePinnedCollections.forEach { pinned ->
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
    val playlistRows = remember(combinedPlaylists, playlistColumns) {
        combinedPlaylists.chunked(playlistColumns)
    }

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

    val visibleTracks = remember(selectedTab, homeTracks, serversState.personalOnlyMode, serversState.localMusicLibrary.tracks) {
        if (selectedTab == LibrarySourceTab.LOCAL) {
            serversState.localMusicLibrary.tracks.map { it.toAndroidTrack() }
        } else {
            filterTracksForSourceTab(selectedTab, homeTracks, serversState.personalOnlyMode)
        }
    }

    val libraryArtists = remember(
        libraryState.followedArtists,
        libraryState.recentArtistCards,
        libraryState.lastPlayedTracks,
        homeShelves,
        serversState.personalOnlyMode,
        strings,
    ) {
        val merged = linkedMapOf<String, AndroidHomeCard>()
        if (!serversState.personalOnlyMode) {
            libraryState.followedArtists.forEach { c ->
                val k = c.title.trim().lowercase()
                if (k.isNotBlank()) merged.putIfAbsent(k, c)
            }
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
        merged.values.take(24)
    }

    return ThemedLibraryDerivedState(
        pinnedIdSet = pinnedIdSet,
        combinedPlaylists = combinedPlaylists,
        playlistColumns = playlistColumns,
        playlistRows = playlistRows,
        visibleTracks = visibleTracks,
        libraryArtists = libraryArtists,
    )
}

@Composable
internal fun ThemedCreatePersonalPlaylistDialog(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    containerColor: Color = Color.Unspecified,
    titleColor: Color = Color.Unspecified,
    confirmColor: Color = Color.Unspecified,
    dismissColor: Color = Color.Unspecified,
) {
    val strings = LocalSonataStrings.current
    if (containerColor != Color.Unspecified) {
        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = containerColor,
            title = { Text(title, color = titleColor) },
            text = {
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = { Text(strings.playlistName) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirm) {
                    Text(strings.create, color = confirmColor)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(strings.cancel, color = dismissColor)
                }
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = { Text(strings.playlistName) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirm) {
                    Text(strings.create)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(strings.cancel)
                }
            },
        )
    }
}

internal enum class SearchSection(val kind: AndroidHomeCardKind? = null) {
    CATALOG, SONGS, ARTISTS(AndroidHomeCardKind.ARTIST), ALBUMS(AndroidHomeCardKind.ALBUM),
    PLAYLISTS(AndroidHomeCardKind.PLAYLIST), LIBRARY, SERVERS,
}

internal fun searchSections(personalOnly: Boolean, servers: Boolean): List<SearchSection> = buildList {
    add(SearchSection.CATALOG)
    if (!personalOnly) {
        add(SearchSection.SONGS)
        add(SearchSection.ARTISTS)
        add(SearchSection.ALBUMS)
    }
    add(SearchSection.PLAYLISTS)
    add(SearchSection.LIBRARY)
    if (servers) add(SearchSection.SERVERS)
}

internal fun searchCardsForSection(
    section: SearchSection,
    cards: List<AndroidHomeCard>,
): List<AndroidHomeCard> = when (section) {
    SearchSection.CATALOG -> cards.distinctBy { it.kind to it.id }
    else -> cards.filter { it.kind == section.kind }.distinctBy { it.id }
}

internal data class ThemedSearchDerivedState(
    val segments: List<String>,
    val isExtensionSearchActive: Boolean,
    val activeKey: SearchSection,
    val visibleCards: List<AndroidHomeCard>,
    val showEmpty: Boolean,
    val recentTracks: List<AndroidTrack>,
    val filteredLibTracks: List<AndroidTrack>,
    val filteredPlaylists: List<AndroidPlaylist>,
)

@Composable
internal fun rememberThemedSearchDerivedState(
    selectedSegment: Int,
    hasEnabledServers: Boolean,
    searchState: SearchUiState,
    homeState: HomeExploreUiState,
    libraryState: LibraryUiState,
    serversState: ServersSourcesUiState,
    appLanguage: AppLanguage,
    activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
): ThemedSearchDerivedState {
    val strings = LocalSonataStrings.current
    val primarySegmentLabel = remember(serversState.personalOnlyMode, appLanguage, activeProvider) {
        if (serversState.personalOnlyMode) sourcesStrings(appLanguage).tabLocal else activeProvider.displayName()
    }
    val sections = remember(serversState.personalOnlyMode, hasEnabledServers) {
        searchSections(serversState.personalOnlyMode, hasEnabledServers)
    }
    val segments = remember(strings, sections, primarySegmentLabel) {
        sections.map {
            when (it) {
                SearchSection.CATALOG -> primarySegmentLabel
                SearchSection.SONGS -> strings.songs
                SearchSection.ARTISTS -> strings.artists
                SearchSection.ALBUMS -> strings.albums
                SearchSection.PLAYLISTS -> strings.playlists
                SearchSection.LIBRARY -> strings.libraryHeading
                SearchSection.SERVERS -> strings.servers.serversTab
            }
        }
    }
    val isExtensionSearchActive = !searchState.selectedExtensionProviderId.isNullOrBlank()
    val activeKey = if (isExtensionSearchActive) SearchSection.CATALOG else sections.getOrElse(selectedSegment) { SearchSection.CATALOG }
    val visibleCards = remember(searchState.catalogCards, activeKey, isExtensionSearchActive, serversState.personalOnlyMode) {
        if (isExtensionSearchActive || serversState.personalOnlyMode) emptyList()
        else searchCardsForSection(activeKey, searchState.catalogCards)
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
    val filteredPlaylists = remember(libraryState.playlists, searchState.query, visibleCards) {
        val shown = visibleCards.mapTo(hashSetOf()) { it.id }
        libraryState.playlists.filter { it.id !in shown && it.name.contains(searchState.query.trim(), ignoreCase = true) }
    }
    val showEmpty = !isExtensionSearchActive && !searchState.loading && searchState.query.trim().length >= 2 &&
        when (activeKey) {
            SearchSection.CATALOG, SearchSection.SONGS -> visibleCards.isEmpty() && searchState.tracks.isEmpty()
            SearchSection.ARTISTS, SearchSection.ALBUMS -> visibleCards.isEmpty()
            SearchSection.PLAYLISTS -> visibleCards.isEmpty() && filteredPlaylists.isEmpty()
            SearchSection.LIBRARY -> filteredLibTracks.isEmpty()
            SearchSection.SERVERS -> false
        }

    return ThemedSearchDerivedState(
        segments = segments,
        isExtensionSearchActive = isExtensionSearchActive,
        activeKey = activeKey,
        visibleCards = visibleCards,
        showEmpty = showEmpty,
        recentTracks = recentTracks,
        filteredLibTracks = filteredLibTracks,
        filteredPlaylists = filteredPlaylists,
    )
}
