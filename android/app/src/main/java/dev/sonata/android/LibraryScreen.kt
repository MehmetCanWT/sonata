/*
 * Library tab screen with Replay summary cards, offline navigation rows, artists, and playlists.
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
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.ui.CARD_ART_PX
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.PillSegmentedControl
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.ReplayCreditCard
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.rememberLayoutBoundsHolder
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.ui.themes.crimson.CrimsonLibraryScreen
import dev.sonata.android.ui.themes.material3.Material3LibraryScreen
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.screens.ServerDiagnosticState
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidStatsSummary
import dev.sonata.android.ui.components.SonataArtistCircleCard
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.sonataThemeAccent
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.LibraryUiState
import dev.sonata.android.viewmodel.ServersSourcesUiState
import dev.sonata.android.viewmodel.belongsToActiveProviderOrPersonal
import dev.sonata.android.viewmodel.displayName
import dev.sonata.android.viewmodel.toKey


enum class LibrarySourceTab {
    ALL,
    YOUTUBE,
    LOCAL,
    JELLYFIN,
    SUBSONIC,
    SMB,
    WEB_DAV,
}

internal fun buildVisibleLibrarySourceTabs(
    personalOnlyMode: Boolean,
    localMusicEnabled: Boolean,
    servers: List<AndroidServerProfile>,
): List<LibrarySourceTab> = buildList {
    add(LibrarySourceTab.ALL)
    if (!personalOnlyMode) {
        add(LibrarySourceTab.YOUTUBE)
    }
    if (localMusicEnabled) {
        add(LibrarySourceTab.LOCAL)
    }
    val activeKinds = servers.filter { it.enabled }.map { it.kind }.toSet()
    if (AndroidServerKind.JELLYFIN in activeKinds) add(LibrarySourceTab.JELLYFIN)
    if (AndroidServerKind.SUBSONIC in activeKinds) add(LibrarySourceTab.SUBSONIC)
    if (AndroidServerKind.SMB in activeKinds) add(LibrarySourceTab.SMB)
    if (AndroidServerKind.WEB_DAV in activeKinds) add(LibrarySourceTab.WEB_DAV)
}

internal fun filterTracksForSourceTab(
    tab: LibrarySourceTab,
    tracks: List<AndroidTrack>,
    personalOnlyMode: Boolean,
): List<AndroidTrack> = when (tab) {
    LibrarySourceTab.ALL -> if (personalOnlyMode) tracks.filter { isPersonalTrackId(it.id) } else tracks
    LibrarySourceTab.YOUTUBE -> tracks.filterNot { isPersonalTrackId(it.id) }
    LibrarySourceTab.LOCAL -> tracks.filter { it.id.startsWith("local:") }
    LibrarySourceTab.JELLYFIN -> tracks.filter { it.id.startsWith("jellyfin:") }
    LibrarySourceTab.SUBSONIC -> tracks.filter { it.id.startsWith("subsonic:") }
    LibrarySourceTab.SMB -> tracks.filter { it.id.startsWith("smb:") }
    LibrarySourceTab.WEB_DAV -> tracks.filter { it.id.startsWith("webdav:") }
}

internal fun filterPlaylistsForSourceTab(
    tab: LibrarySourceTab,
    playlists: List<AndroidPlaylist>,
    personalOnlyMode: Boolean,
): List<AndroidPlaylist> = when (tab) {
    LibrarySourceTab.ALL -> if (personalOnlyMode) {
        playlists.filter {
            it.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID ||
                it.id.startsWith("local:") ||
                it.id.startsWith("personal:") ||
                it.id.startsWith("jellyfin:") ||
                it.id.startsWith("subsonic:") ||
                it.id.startsWith("smb:") ||
                it.id.startsWith("webdav:")
        }
    } else {
        playlists
    }
    LibrarySourceTab.YOUTUBE -> playlists.filterNot {
        it.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID ||
            it.id.startsWith("local:") ||
            it.id.startsWith("personal:") ||
            it.id.startsWith("jellyfin:") ||
            it.id.startsWith("subsonic:") ||
            it.id.startsWith("smb:") ||
            it.id.startsWith("webdav:")
    }
    LibrarySourceTab.LOCAL -> playlists.filter {
        it.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID ||
            it.id.startsWith("local:") ||
            it.id.startsWith("personal:")
    }
    LibrarySourceTab.JELLYFIN -> playlists.filter { it.id.startsWith("jellyfin:") }
    LibrarySourceTab.SUBSONIC -> playlists.filter { it.id.startsWith("subsonic:") }
    LibrarySourceTab.SMB -> playlists.filter { it.id.startsWith("smb:") }
    LibrarySourceTab.WEB_DAV -> playlists.filter { it.id.startsWith("webdav:") }
}

private fun serverTagForKind(kind: AndroidServerKind): String = when (kind) {
    AndroidServerKind.JELLYFIN -> "Jellyfin"
    AndroidServerKind.SUBSONIC -> "Subsonic"
    AndroidServerKind.SMB -> "SMB"
    AndroidServerKind.WEB_DAV -> "WebDAV"
}

private fun serverKindForTab(tab: LibrarySourceTab): AndroidServerKind? = when (tab) {
    LibrarySourceTab.JELLYFIN -> AndroidServerKind.JELLYFIN
    LibrarySourceTab.SUBSONIC -> AndroidServerKind.SUBSONIC
    LibrarySourceTab.SMB -> AndroidServerKind.SMB
    LibrarySourceTab.WEB_DAV -> AndroidServerKind.WEB_DAV
    else -> null
}

@Composable
internal fun LibraryTabContent(
    libraryState: LibraryUiState,
    authState: AuthUiState,
    serversState: ServersSourcesUiState,
    homeShelves: List<AndroidHomeShelf>,
    homeTracks: List<AndroidTrack>,
    activeTrackId: String?,
    activeTrackTitle: String?,
    isPlaying: Boolean,
    downloadsCount: Int,
    latestDownloadCoverUrl: String?,
    listState: LazyListState,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
    appLanguage: AppLanguage = AppLanguage.SYSTEM,
    localMusicEnabled: Boolean = true,
    onSignIn: () -> Unit,
    onOpenPlaylist: (AndroidPlaylist) -> Unit,
    onPlaylistLongClick: (AndroidPlaylist, Rect?) -> Unit = { _, _ -> },
    onPlayTrack: (AndroidTrack, List<AndroidTrack>) -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenServers: (String?) -> Unit = {},
    onOpenArtist: (String, String) -> Unit,
    onRequestLocalPermission: () -> Unit = {},
    onRescanLocalMusic: () -> Unit = {},
    onCreatePersonalPlaylist: (String) -> Unit = {},
    onLoadServerSource: (String) -> Unit = {},
    onOpenAlbumOrPlaylist: (id: String, title: String, coverUrl: String?, subtitle: String?, kindLabel: String?) -> Unit = { _, _, _, _, _ -> },
    onTrackOptions: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    onTrackLongClick: (AndroidTrack, Rect?) -> Unit = { _, _ -> },
    @Suppress("UNUSED_PARAMETER") statsSummary: AndroidStatsSummary? = null,
    @Suppress("UNUSED_PARAMETER") onOpenStats: () -> Unit = {},
    onOpenDislikedSongs: () -> Unit = {},
) {
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    val tokens = LocalLunariaColors.current
    when (tokens.designTheme) {
        DesignTheme.CRIMSON_RELIQUARY -> {
            CrimsonLibraryScreen(
                libraryState = libraryState,
                authState = authState,
                serversState = serversState,
                homeShelves = homeShelves,
                homeTracks = homeTracks,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                downloadsCount = downloadsCount,
                latestDownloadCoverUrl = latestDownloadCoverUrl,
                listState = listState,
                contentPadding = contentPadding,
                appLanguage = appLanguage,
                localMusicEnabled = localMusicEnabled,
                onSignIn = onSignIn,
                onOpenPlaylist = onOpenPlaylist,
                onPlaylistLongClick = onPlaylistLongClick,
                onPlayTrack = onPlayTrack,
                onOpenDownloads = onOpenDownloads,
                onOpenServers = onOpenServers,
                onOpenArtist = onOpenArtist,
                onRequestLocalPermission = onRequestLocalPermission,
                onRescanLocalMusic = onRescanLocalMusic,
                onCreatePersonalPlaylist = onCreatePersonalPlaylist,
                onLoadServerSource = onLoadServerSource,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                statsSummary = statsSummary,
                onOpenStats = onOpenStats,
                onOpenDislikedSongs = onOpenDislikedSongs,
                modifier = modifier,
            )
            return
        }
        DesignTheme.MATERIAL_3 -> {
            Material3LibraryScreen(
                libraryState = libraryState,
                authState = authState,
                serversState = serversState,
                homeShelves = homeShelves,
                homeTracks = homeTracks,
                activeTrackId = activeTrackId,
                isPlaying = isPlaying,
                downloadsCount = downloadsCount,
                latestDownloadCoverUrl = latestDownloadCoverUrl,
                listState = listState,
                contentPadding = contentPadding,
                appLanguage = appLanguage,
                localMusicEnabled = localMusicEnabled,
                onSignIn = onSignIn,
                onOpenPlaylist = onOpenPlaylist,
                onPlaylistLongClick = onPlaylistLongClick,
                onPlayTrack = onPlayTrack,
                onOpenDownloads = onOpenDownloads,
                onOpenServers = onOpenServers,
                onOpenArtist = onOpenArtist,
                onRequestLocalPermission = onRequestLocalPermission,
                onRescanLocalMusic = onRescanLocalMusic,
                onCreatePersonalPlaylist = onCreatePersonalPlaylist,
                onLoadServerSource = onLoadServerSource,
                onTrackOptions = onTrackOptions,
                onTrackLongClick = onTrackLongClick,
                statsSummary = statsSummary,
                onOpenStats = onOpenStats,
                onOpenDislikedSongs = onOpenDislikedSongs,
                modifier = modifier,
            )
            return
        }
        DesignTheme.BASIC -> Unit
    }
    val accent = sonataThemeAccent()
    val srcStrings = remember(appLanguage) { sourcesStrings(appLanguage) }
    val visibleTabs = remember(serversState.personalOnlyMode, localMusicEnabled, serversState.servers) {
        buildVisibleLibrarySourceTabs(
            personalOnlyMode = serversState.personalOnlyMode,
            localMusicEnabled = localMusicEnabled,
            servers = serversState.servers,
        )
    }
    var selectedTab by remember(visibleTabs) { mutableStateOf(LibrarySourceTab.ALL) }
    LaunchedEffect(visibleTabs) {
        if (selectedTab !in visibleTabs) {
            selectedTab = LibrarySourceTab.ALL
        }
    }
    var localSubTabIndex by remember { mutableIntStateOf(0) }
    var showCreatePersonalDialog by remember { mutableStateOf(false) }
    var newPersonalPlaylistName by remember { mutableStateOf("") }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val playlistColumns = ((screenWidthDp - 32) / 160).coerceIn(2, 6)
    val visibleTracksForTab = remember(selectedTab, homeTracks, serversState.personalOnlyMode) {
        filterTracksForSourceTab(selectedTab, homeTracks, serversState.personalOnlyMode)
    }
    val replayArt = remember(visibleTracksForTab, libraryState.playlists) {
        visibleTracksForTab.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            ?: libraryState.playlists.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
    }
    val holderName = authState.accountProfile?.name?.takeIf { it.isNotBlank() } ?: strings.sonataListenerPlaceholder
    val downloadsPlaylist = remember(latestDownloadCoverUrl, strings) {
        AndroidPlaylist(
            id = SonataViewModel.DOWNLOADS_PLAYLIST_ID,
            name = strings.downloads,
            thumbnailUrl = latestDownloadCoverUrl,
        )
    }
    val activeProviderKey = authState.activeProvider.toKey()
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
            if (norm !in pinnedIdSet && addedKeys.add(norm)) {
                ordered.add(pl)
            }
        }
        filterPlaylistsForSourceTab(selectedTab, ordered, serversState.personalOnlyMode)
    }
    val playlistRows = remember(combinedPlaylists, playlistColumns) {
        combinedPlaylists.chunked(playlistColumns)
    }
    val libraryArtists = remember(
        libraryState.followedArtists,
        libraryState.recentArtistCards,
        libraryState.lastPlayedTracks,
        homeShelves,
        strings,
        serversState.personalOnlyMode,
    ) {
        val merged = linkedMapOf<String, AndroidHomeCard>()
        if (!serversState.personalOnlyMode) {
            libraryState.followedArtists.forEach { card ->
                val key = card.title.trim().lowercase()
                if (key.isNotBlank()) merged.putIfAbsent(key, card)
            }
            libraryState.recentArtistCards.forEach { card ->
                val key = card.title.trim().lowercase()
                if (key.isNotBlank()) merged.putIfAbsent(key, card)
            }
        }
        libraryState.lastPlayedTracks
            .filter { !serversState.personalOnlyMode || isPersonalTrackId(it.id) }
            .forEach { track ->
                val cleanArtist = track.artist
                    .split(Regex("\\s*,\\s*|\\s+&\\s+|(?i)\\s+(?:feat\\.?|ft\\.?|featuring|x|×)\\s+"), limit = 2)
                    .firstOrNull()
                    ?.trim()
                    .orEmpty()
                val key = cleanArtist.lowercase()
                if (key.isNotBlank() && !merged.containsKey(key)) {
                    merged[key] = AndroidHomeCard(
                        kind = AndroidHomeCardKind.ARTIST,
                        id = "",
                        title = cleanArtist,
                        subtitle = strings.recentlyPlayedFallback,
                        thumbnailUrl = track.thumbnailUrl,
                        track = null,
                    )
                }
            }
        if (!serversState.personalOnlyMode) {
            homeShelves.asSequence()
                .flatMap { it.cards.asSequence() }
                .filter { it.kind == AndroidHomeCardKind.ARTIST }
                .forEach { card ->
                    val key = card.title.trim().lowercase()
                    if (key.isNotBlank()) merged.putIfAbsent(key, card)
                }
        }
        merged.values.take(24)
    }
    val visibleSavedAlbums = remember(libraryState.savedAlbums, serversState.personalOnlyMode, activeProviderKey) {
        if (serversState.personalOnlyMode) {
            emptyList()
        } else {
            libraryState.savedAlbums.filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) }
        }
    }

    val activeServerKind = serverKindForTab(selectedTab)
    val activeTabServers = remember(serversState.servers, activeServerKind) {
        if (activeServerKind == null) {
            emptyList()
        } else {
            serversState.servers.filter { it.enabled && it.kind == activeServerKind }
        }
    }
    LaunchedEffect(selectedTab, activeTabServers) {
        activeTabServers.forEach { srv ->
            onLoadServerSource(srv.id)
        }
    }

    if (showCreatePersonalDialog) {
        val tokens = LocalLunariaColors.current
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showCreatePersonalDialog = false },
            containerColor = tokens.eclipseSurface,
            title = {
                Text(
                    text = srcStrings.addPersonalPlaylist,
                    color = tokens.onSurfacePrimary,
                )
            },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = newPersonalPlaylistName,
                    onValueChange = { newPersonalPlaylistName = it },
                    placeholder = { Text(strings.playlistName) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        val trimmed = newPersonalPlaylistName.trim()
                        if (trimmed.isNotEmpty()) {
                            onCreatePersonalPlaylist(trimmed)
                            newPersonalPlaylistName = ""
                            showCreatePersonalDialog = false
                        }
                    },
                ) {
                    Text(strings.create, color = sonataThemeAccent())
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showCreatePersonalDialog = false }) {
                    Text(strings.cancel, color = tokens.onSurfaceSecondary)
                }
            },
        )
    }

    val personalLocalQueue = remember(serversState.localMusicLibrary.tracks) {
        serversState.localMusicLibrary.tracks.map { it.toAndroidTrack() }
    }

    TrackScrollActivity(listState)

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item(key = "library_heading", contentType = "tab_heading") {
            val tokens = LocalLunariaColors.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = strings.libraryHeading,
                    style = MaterialTheme.typography.displayLarge.copy(
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                if (serversState.personalOnlyMode) {
                    Box(
                        modifier = Modifier
                            .clip(CapsulePillShape)
                            .background(tokens.petalLavender.copy(alpha = 0.16f))
                            .border(0.75.dp, tokens.petalLavender.copy(alpha = 0.45f), CapsulePillShape)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = srcStrings.personalOnlyModeBadge,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.petalLavender,
                        )
                    }
                }
            }
        }

        // Dynamic Library Source Tabs
        item(key = "library_source_tabs", contentType = "source_tabs") {
            val tokens = LocalLunariaColors.current
            val accent = sonataThemeAccent()
            LazyRow(
                contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
            ) {
                items(
                    items = visibleTabs,
                    key = { "src_tab_${it.name}" },
                    contentType = { "source_tab_chip" },
                ) { tab ->
                    val label = when (tab) {
                        LibrarySourceTab.ALL -> srcStrings.tabAll
                        LibrarySourceTab.YOUTUBE -> authState.activeProvider.displayName()
                        LibrarySourceTab.LOCAL -> srcStrings.tabLocal
                        LibrarySourceTab.JELLYFIN -> srcStrings.tabJellyfin
                        LibrarySourceTab.SUBSONIC -> srcStrings.tabSubsonic
                        LibrarySourceTab.SMB -> srcStrings.tabSmb
                        LibrarySourceTab.WEB_DAV -> srcStrings.tabWebDav
                    }
                    val selected = selectedTab == tab
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(CapsulePillShape)
                            .background(if (selected) accent else tokens.eclipseSurface.copy(alpha = 0.78f))
                            .border(
                                width = if (selected) 0.75.dp else 0.5.dp,
                                color = if (selected) accent else tokens.cardStroke.copy(alpha = 0.65f),
                                shape = CapsulePillShape,
                            )
                            .clickable { selectedTab = tab }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = if (selected) {
                                contrastingForegroundFor(accent)
                            } else {
                                tokens.onSurfacePrimary
                            },
                        )
                    }
                }
            }
        }

        if (selectedTab == LibrarySourceTab.ALL || selectedTab == LibrarySourceTab.YOUTUBE) {
            // Horizontal ReplayCreditCard carousel
            item(key = "library_replay_carousel", contentType = "replay_carousel") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    item(key = "replay_card_tracks", contentType = "replay_card") {
                        val isPersonalAll = serversState.personalOnlyMode && selectedTab == LibrarySourceTab.ALL
                        val cardTracks = if (isPersonalAll) personalLocalQueue else visibleTracksForTab
                        ReplayCreditCard(
                            label = if (isPersonalAll) {
                                srcStrings.tabLocal
                            } else {
                                strings.quickPicks
                            },
                            value = strings.tracksCount(cardTracks.size),
                            detail = activeTrackTitle ?: strings.playSongsToBuildHistory,
                            artworkUrl = replayArt.artworkAt(CARD_ART_PX),
                            backgroundDrawableRes = R.drawable.bg_experience_picks,
                            motionRawRes = R.raw.replay_motion_picks,
                            holder = holderName,
                            cardIndex = 0,
                            onClick = null,
                            modifier = Modifier.width(300.dp),
                        )
                    }
                    item(key = "replay_card_playlists", contentType = "replay_card") {
                        ReplayCreditCard(
                            label = strings.offlineLabel,
                            value = strings.savedCount(downloadsCount),
                            detail = if (downloadsCount > 0) strings.downloaded else strings.noDownloadsHint,
                            artworkUrl = latestDownloadCoverUrl?.artworkAt(CARD_ART_PX)
                                ?: replayArt.artworkAt(CARD_ART_PX),
                            backgroundDrawableRes = R.drawable.bg_experience_offline,
                            motionRawRes = R.raw.replay_motion_offline,
                            holder = holderName,
                            cardIndex = 1,
                            onClick = null,
                            modifier = Modifier.width(300.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            // Downloads & Self-Hosted Servers rows (Self-Hosted hidden when servers.isEmpty())
            if (selectedTab == LibrarySourceTab.ALL && (!serversState.personalOnlyMode || serversState.servers.isNotEmpty())) {
                item(key = "library_device_rows", contentType = "device_rows") {
                    val enabledServers = remember(serversState.servers) { serversState.servers.filter { it.enabled } }
                    Column(modifier = Modifier.padding(horizontal = PAGE_GUTTER)) {
                        if (!serversState.personalOnlyMode) {
                            LibraryNavRow(
                                icon = SonataIcons.Download,
                                label = strings.downloads,
                                subtitle = if (downloadsCount > 0) strings.tracksCount(downloadsCount) else strings.offlineLabel,
                                onClick = onOpenDownloads,
                            )
                        }
                        if (serversState.servers.isNotEmpty()) {
                            LibraryNavRow(
                                icon = SonataIcons.Folder,
                                label = strings.servers.selfHostedServers,
                                subtitle = strings.servers.enabledCountSummary(enabledServers.size, serversState.servers.size),
                                onClick = { onOpenServers(null) },
                            )
                        }
                    }
                    if (enabledServers.isNotEmpty()) {
                        val tokens = LocalLunariaColors.current
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(
                                items = enabledServers,
                                key = { idx, srv -> "lib_srv_${idx}_${srv.id}" },
                                contentType = { _, _ -> "server_chip" },
                            ) { _, srv ->
                                val tag = serverTagForKind(srv.kind)
                                Row(
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(tokens.eclipseCard)
                                        .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                                        .clickable { onOpenServers(srv.id) }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = tag,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = tokens.petalLavender,
                                    )
                                    Text(
                                        text = srv.name,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                                        color = tokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }

            if (libraryArtists.isNotEmpty()) {
                item(key = "library_artists_shelf", contentType = "library_artists") {
                    Column(Modifier.padding(bottom = 18.dp)) {
                        dev.sonata.android.ui.SonataSectionDivider(modifier = Modifier.padding(bottom = 8.dp))
                        SectionHeader(title = strings.artists)
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(
                                items = libraryArtists,
                                key = { idx, card ->
                                    "lib_artist_${card.id.ifBlank { card.title.trim().lowercase() }}_$idx"
                                },
                                contentType = { _, _ -> "artist_circle" },
                            ) { _, artist ->
                                SonataArtistCircleCard(
                                    name = artist.title,
                                    artworkUrl = artist.thumbnailUrl,
                                    onClick = { onOpenArtist(artist.id, artist.title) },
                                )
                            }
                        }
                    }
                }
            }

            if (visibleSavedAlbums.isNotEmpty()) {
                item(key = "library_saved_albums_shelf", contentType = "library_saved_albums") {
                    Column(Modifier.padding(bottom = 18.dp)) {
                        dev.sonata.android.ui.SonataSectionDivider(modifier = Modifier.padding(bottom = 8.dp))
                        SectionHeader(title = strings.albums)
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = PAGE_GUTTER),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            itemsIndexed(
                                items = visibleSavedAlbums,
                                key = { idx, album -> "lib_album_${album.id}_$idx" },
                                contentType = { _, _ -> "saved_album_card" },
                            ) { _, album ->
                                val artUrl = remember(album.id, album.thumbnailUrl) { album.effectiveArtworkAt(CARD_ART_PX) }
                                val artReq = rememberArtworkRequest(artUrl, CARD_ART_PX, CARD_ART_PX)
                                Column(
                                    modifier = Modifier
                                        .width(142.dp)
                                        .clickable {
                                            onOpenAlbumOrPlaylist(
                                                album.id,
                                                album.title,
                                                album.thumbnailUrl,
                                                album.subtitle,
                                                strings.albumLabel,
                                            )
                                        },
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(tokens.eclipseCard)
                                            .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), RoundedCornerShape(14.dp)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (artReq != null) {
                                            AsyncImage(
                                                model = artReq,
                                                contentDescription = album.title,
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
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = album.title,
                                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                        color = tokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (album.subtitle.isNotBlank()) {
                                        Text(
                                            text = album.subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = tokens.onSurfaceSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "library_playlists_header", contentType = "section_header") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    dev.sonata.android.ui.SonataSectionDivider(modifier = Modifier.padding(bottom = 6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = PAGE_GUTTER),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SectionHeader(title = strings.playlists)
                        }
                        if (selectedTab == LibrarySourceTab.ALL) {
                            androidx.compose.material3.TextButton(
                                onClick = { showCreatePersonalDialog = true },
                            ) {
                                Text(
                                    text = "+ ${srcStrings.addPersonalPlaylist}",
                                    color = sonataThemeAccent(),
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                )
                            }
                        }
                    }
                }
            }
            itemsIndexed(
                items = playlistRows,
                key = { idx, row -> "pl_row_${selectedTab.name}_${idx}_${row.joinToString("_") { it.id }}" },
                contentType = { _, _ -> "playlist_grid_row" },
            ) { _, rowPlaylists ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    rowPlaylists.forEach { playlist ->
                        PlaylistGridCard(
                            playlist = playlist,
                            isPinned = normalizeCollectionId(playlist.id) in pinnedIdSet,
                            onClick = {
                                if (playlist.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                                    onOpenDownloads()
                                } else {
                                    onOpenPlaylist(playlist)
                                }
                            },
                            onLongClick = { bounds -> onPlaylistLongClick(playlist, bounds) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(playlistColumns - rowPlaylists.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }

        } else if (selectedTab == LibrarySourceTab.LOCAL) {
            val localLib = serversState.localMusicLibrary
            item(key = "local_header_controls", contentType = "local_header_controls") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (!localLib.permissionGranted) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(tokens.eclipseCard)
                                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = srcStrings.localMusicPermissionTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.onSurfacePrimary,
                            )
                            Text(
                                text = srcStrings.localMusicPermissionSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.onSurfaceSecondary,
                            )
                            val localPermAccent = sonataThemeAccent()
                            Button(
                                onClick = onRequestLocalPermission,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = localPermAccent,
                                    contentColor = contrastingForegroundFor(localPermAccent),
                                ),
                            ) {
                                Text(srcStrings.grantPermission)
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = srcStrings.localTracksCount(localLib.tracks.size),
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            androidx.compose.material3.TextButton(onClick = onRescanLocalMusic) {
                                Text(srcStrings.rescanLocalMusic, color = sonataThemeAccent())
                            }
                        }
                        PillSegmentedControl(
                            options = listOf(
                                srcStrings.localTracksTab,
                                srcStrings.localAlbumsTab,
                                srcStrings.localFoldersTab,
                            ),
                            selectedIndex = localSubTabIndex,
                            onSelect = { localSubTabIndex = it },
                        )
                    }
                }
            }

            if (localLib.permissionGranted) {
                if (serversState.localMusicLoading) {
                    item(key = "local_loading", contentType = "loading_indicator") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(color = sonataThemeAccent(), strokeWidth = 2.5.dp)
                        }
                    }
                } else if (localLib.tracks.isEmpty()) {
                    item(key = "local_empty", contentType = "empty_message") {
                        Text(
                            text = srcStrings.emptyLocalMusic,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onSurfaceSecondary,
                            modifier = Modifier.padding(horizontal = PAGE_GUTTER, vertical = 20.dp),
                        )
                    }
                } else {
                    when (localSubTabIndex) {
                        0 -> {
                            itemsIndexed(
                                items = personalLocalQueue,
                                key = { idx, tr -> "loc_trk_${idx}_${tr.id}" },
                                contentType = { _, _ -> "local_track_row" },
                            ) { _, track ->
                                val activeId = activeTrackId
                                val isCurrent = activeId != null && track.id == activeId
                                Box(modifier = Modifier.padding(horizontal = PAGE_GUTTER)) {
                                    CompactTrackRow(
                                        track = track,
                                        isCurrent = isCurrent,
                                        isPlaying = isCurrent && isPlaying,
                                        onClick = { onPlayTrack(track, personalLocalQueue) },
                                        onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                        onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                                    )
                                }
                            }
                        }
                        1 -> {
                            itemsIndexed(
                                items = localLib.albums,
                                key = { idx, album -> "loc_alb_${idx}_${album.id}" },
                                contentType = { _, _ -> "local_album_row" },
                            ) { _, album ->
                                val albumQueue = remember(album.tracks) { album.tracks.map { it.toAndroidTrack() } }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            albumQueue.firstOrNull()?.let { first ->
                                                onPlayTrack(first, albumQueue)
                                            }
                                        }
                                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(Shape8)
                                            .background(tokens.eclipseCard),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        val req = rememberArtworkRequest(album.albumArtUri, ROW_ART_PX, ROW_ART_PX)
                                        if (req != null) {
                                            AsyncImage(
                                                model = req,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            Icon(
                                                imageVector = SonataIcons.MusicNote,
                                                contentDescription = null,
                                                tint = tokens.onSurfaceSecondary,
                                            )
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = album.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = tokens.onSurfacePrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${album.artist} · ${srcStrings.localTracksCount(album.tracks.size)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = tokens.onSurfaceSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                        else -> {
                            itemsIndexed(
                                items = localLib.folders,
                                key = { idx, folder -> "loc_fld_${idx}_${folder.relativePath.ifBlank { folder.folderName }}" },
                                contentType = { _, _ -> "local_folder_row" },
                            ) { _, folder ->
                                val folderQueue = remember(folder.tracks) { folder.tracks.map { it.toAndroidTrack() } }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            folderQueue.firstOrNull()?.let { first ->
                                                onPlayTrack(first, folderQueue)
                                            }
                                        }
                                        .padding(horizontal = PAGE_GUTTER, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Folder,
                                        contentDescription = null,
                                        tint = tokens.petalLavender,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = folder.folderName,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = tokens.onSurfacePrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${folder.relativePath} · ${srcStrings.localTracksCount(folder.tracks.size)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = tokens.onSurfaceSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "local_personal_playlists_hdr", contentType = "section_header") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(end = PAGE_GUTTER, top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            SectionHeader(title = srcStrings.personalPlaylistsTitle)
                        }
                        androidx.compose.material3.TextButton(
                            onClick = { showCreatePersonalDialog = true },
                        ) {
                            Text("+ ${srcStrings.addPersonalPlaylist}", color = sonataThemeAccent())
                        }
                    }
                }
            }
            itemsIndexed(
                items = playlistRows,
                key = { idx, row -> "loc_pl_row_${idx}_${row.joinToString("_") { it.id }}" },
                contentType = { _, _ -> "playlist_grid_row" },
            ) { _, rowPlaylists ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    rowPlaylists.forEach { playlist ->
                        PlaylistGridCard(
                            playlist = playlist,
                            isPinned = normalizeCollectionId(playlist.id) in pinnedIdSet,
                            onClick = {
                                if (playlist.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                                    onOpenDownloads()
                                } else {
                                    onOpenPlaylist(playlist)
                                }
                            },
                            onLongClick = { bounds -> onPlaylistLongClick(playlist, bounds) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(playlistColumns - rowPlaylists.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        } else {
            // Specific Self-Hosted Server protocol tab (Jellyfin / Subsonic / SMB / WebDAV)
            itemsIndexed(
                items = activeTabServers,
                key = { idx, srv -> "tab_srv_hdr_${idx}_${srv.id}" },
                contentType = { _, _ -> "server_card" },
            ) { _, srv ->
                val diag: ServerDiagnosticState? = serversState.serverDiagnostics[srv.id]
                val snap = serversState.serverSourceSnapshots[srv.id]
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PAGE_GUTTER, vertical = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(tokens.eclipseCard)
                        .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                        .clickable { onOpenServers(srv.id) }
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = serverTagForKind(srv.kind),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = tokens.petalLavender,
                        )
                        Text(
                            text = srv.name,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.onSurfacePrimary,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val report = diag?.healthReport
                        if (report != null) {
                            val badgeText = if (report.alive) {
                                val ms = report.latencyMs?.toLong()
                                if (ms != null) "${srcStrings.statusAlive} · ${srcStrings.latencyMs(ms)}" else srcStrings.statusAlive
                            } else {
                                srcStrings.statusOffline
                            }
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (report.alive) tokens.success else tokens.destructive,
                            )
                        }
                    }
                    val subtitle = srv.share?.takeIf { it.isNotBlank() }?.let { "${srv.baseUrl}/$it" }
                        ?: srv.localMountPath?.takeIf { it.isNotBlank() }
                        ?: srv.baseUrl
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onSurfaceSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (snap?.loading == true) {
                        CircularProgressIndicator(
                            color = accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp),
                        )
                    } else if (snap != null) {
                        val tracks = snap.tracks
                        val albums = snap.albums
                        val playlists = snap.playlists
                        Text(
                            text = "${strings.tracksCount(tracks.size)} · ${albums.size} ${strings.servers.albumsTab} · ${playlists.size} ${strings.playlists}",
                            style = MaterialTheme.typography.labelMedium,
                            color = tokens.onSurfaceSecondary,
                        )
                        playlists.take(6).forEach { pl ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onOpenPlaylist(pl) }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = pl.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tokens.onSurfacePrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = SonataIcons.ChevronRight,
                                    contentDescription = null,
                                    tint = tokens.onSurfaceSecondary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        albums.take(6).forEach { album ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        onOpenAlbumOrPlaylist(
                                            album.id,
                                            album.title,
                                            album.thumbnailUrl,
                                            album.subtitle,
                                            "Album",
                                        )
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${album.title}${album.subtitle.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tokens.onSurfacePrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = SonataIcons.ChevronRight,
                                    contentDescription = null,
                                    tint = tokens.onSurfaceSecondary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        tracks.take(10).forEach { track ->
                            val isCurrent = activeTrackId == track.id
                            CompactTrackRow(
                                track = track,
                                isCurrent = isCurrent,
                                isPlaying = isCurrent && isPlaying,
                                onClick = { onPlayTrack(track, tracks) },
                                onOptionsClick = { bounds -> onTrackOptions(track, bounds) },
                                onLongClick = { bounds -> onTrackLongClick(track, bounds) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun LibraryNavRow(
    icon: ImageVector,
    label: String,
    @Suppress("UNUSED_PARAMETER") subtitle: String,
    onClick: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.petalLavender,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(16.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium),
            color = tokens.onSurfacePrimary,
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

internal val BasicLikedPlaylistBrush = Brush.linearGradient(
    listOf(BasicPalette.LuminousCyanContainer, BasicPalette.DarkSurfaceElevated, BasicPalette.DarkLowest),
)
internal val BasicDownloadsPlaylistBrush = Brush.linearGradient(
    listOf(BasicPalette.DarkSurfaceElevated, BasicPalette.DarkSurface, BasicPalette.DarkLowest),
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PlaylistGridCard(
    playlist: AndroidPlaylist,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isPinned: Boolean = false,
    onLongClick: ((Rect?) -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    val tokens = LocalLunariaColors.current
    val cardBounds = rememberLayoutBoundsHolder()
    val isDownloadsPlaylist = playlist.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID
    val isLikedPlaylist = !isDownloadsPlaylist && (
        playlist.id.equals("LM", ignoreCase = true) ||
            playlist.id.equals("VLLM", ignoreCase = true) ||
            playlist.name.contains("Liked", ignoreCase = true)
        )
    val cover = remember(playlist.thumbnailUrl) { playlist.thumbnailUrl.artworkAt(CARD_ART_PX) }
    val coverRequest = rememberArtworkRequest(cover, 360, 360)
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
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(tokens.cardShape)
                .then(
                    when {
                        coverRequest != null -> Modifier.background(tokens.eclipseCard)
                        isDownloadsPlaylist -> Modifier.background(BasicDownloadsPlaylistBrush)
                        else -> Modifier.background(BasicLikedPlaylistBrush)
                    }
                )
                .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), tokens.cardShape),
            contentAlignment = Alignment.Center,
        ) {
            when {
                coverRequest != null -> {
                    AsyncImage(
                        model = coverRequest,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                isDownloadsPlaylist -> {
                    Icon(
                        imageVector = SonataIcons.Download,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(54.dp),
                    )
                }
                else -> {
                    Icon(
                        imageVector = SonataIcons.ThumbUp,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(64.dp),
                    )
                }
            }
            if (isPinned) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(tokens.eclipseSurface.copy(alpha = 0.88f))
                        .border(0.5.dp, tokens.cardStroke.copy(alpha = 0.65f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.PinFilled,
                        contentDescription = null,
                        tint = if (tokens.isBasic) tokens.onSurfacePrimary else tokens.petalLavender,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        val displayPlaylistName = dev.sonata.android.ui.i18n.localizePlaylistName(
            playlist.id,
            playlist.name,
            dev.sonata.android.ui.i18n.LocalSonataStrings.current,
        )
        Text(
            text = displayPlaylistName,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            color = LocalLunariaColors.current.onSurfacePrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
