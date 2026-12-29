package dev.sonata.android.playback

import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPersonalMix
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import java.util.Locale
import java.util.UUID

/**
 * Android Auto and Media3 `MediaLibraryService` browse tree and search provider.
 *
 * Features:
 * - Customizable top-level tabs (`Home`, `Made for you`, `Recents`, `Library`, plus legacy IDs)
 * - Content-style grid/list hints (`EXTRAS_KEY_CONTENT_STYLE_*`) and group headers
 * - Home shelves, Made for you personal mixes, Albums, Artists, Recent searches, Local files
 * - `Shuffle play` and `Play as a DJ set` (Automix) action rows at the top of multi-track lists
 * - Bounded caches for resolved tracks, folders, and searches
 * - `content://` JPEG artwork proxy with `ic_auto_*` vector fallbacks
 * - Overflow-safe pagination (`page.toLong() * pageSize`)
 */
class SonataAutoBrowser(
    @Volatile var dataProvider: AutoDataProvider = EmptyAutoDataProvider,
    @Volatile var stringsProvider: () -> EcosystemStrings = { ecosystemStrings(AppLanguage.SYSTEM) },
    @Volatile var gridEnabledProvider: () -> Boolean = { true },
    @Volatile var rootFoldersCsvProvider: () -> String = { "" },
    @Volatile var artworkUriProvider: (rawUrl: String?, fallbackIcon: String?) -> Uri? = ::defaultArtworkUri,
) {
    interface AutoDataProvider {
        fun getLikedTracks(): List<AndroidTrack> = emptyList()
        fun getPlaylists(): List<AndroidPlaylist> = emptyList()
        fun getPlaylistTracks(playlistId: String): List<AndroidTrack> = emptyList()
        fun getDownloadedTracks(): List<AndroidTrack> = emptyList()
        fun getLocalTracks(): List<AndroidTrack> = emptyList()
        fun getRecentlyPlayedTracks(): List<AndroidTrack> = emptyList()
        fun getHomeShelves(): List<AndroidHomeShelf> = emptyList()
        fun getPersonalMixes(): List<AndroidPersonalMix> = emptyList()
        fun getSavedAlbums(): List<AndroidHomeCard> = emptyList()
        fun getFollowedArtists(): List<AndroidHomeCard> = emptyList()
        fun getRecentSearches(): List<String> = emptyList()
        fun getCollectionTracks(collectionId: String): List<AndroidTrack> = emptyList()
        fun getArtistTracks(artistId: String): List<AndroidTrack> = emptyList()
        suspend fun loadCollection(id: String, artist: Boolean): List<AndroidTrack> = emptyList()
        suspend fun awaitColdBootstrap() {}
        suspend fun loadHomeShelves(): List<AndroidHomeShelf> = getHomeShelves()
        suspend fun loadPersonalMixes(): List<AndroidPersonalMix> = getPersonalMixes()
        suspend fun loadPlaylists(): List<AndroidPlaylist> = getPlaylists()
        fun isHistoryPaused(): Boolean = false
        fun searchTracks(query: String): List<AndroidTrack> = emptyList()
        suspend fun searchCatalog(query: String): List<AndroidHomeShelf> = emptyList()
        fun getTrackById(mediaId: String): AndroidTrack? = null
    }

    private object EmptyAutoDataProvider : AutoDataProvider

    internal data class Selection(val tracks: List<AndroidTrack>, val index: Int)

    private data class Folder(
        val id: String,
        val title: String,
        val tracks: List<AndroidTrack>,
        val shelf: AndroidHomeShelf? = null,
    )

    // The host can retain old rows after a refresh. Never reinterpret their indices in a newer list.
    private val folderLock = Any()
    private val cachedFolders = object : LinkedHashMap<String, Folder>(MAX_FOLDERS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Folder>) = size > MAX_FOLDERS
    }
    private val songLock = Any()
    private val cachedSongs = object : LinkedHashMap<String, AndroidTrack>(MAX_SONGS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AndroidTrack>): Boolean =
            size > MAX_SONGS
    }

    private val searchLock = Any()
    private val cachedSearches = object : LinkedHashMap<String, List<MediaItem>>(MAX_SEARCHES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MediaItem>>): Boolean =
            size > MAX_SEARCHES
    }

    fun clearProviders() {
        dataProvider = EmptyAutoDataProvider
        stringsProvider = { ecosystemStrings(AppLanguage.SYSTEM) }
        gridEnabledProvider = { true }
        rootFoldersCsvProvider = { "" }
        synchronized(folderLock) { cachedFolders.clear() }
        synchronized(songLock) { cachedSongs.clear() }
        synchronized(searchLock) { cachedSearches.clear() }
    }

    fun getRootItem(): MediaItem {
        val strings = stringsProvider()
        return buildFolderItem(
            mediaId = ROOT_ID,
            title = strings.autoRootTitle,
            subtitle = null,
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            artworkUri = artworkUriProvider(null, ICON_HOME),
            extras = getRootExtras(),
        )
    }

    fun getRecentRootItem(): MediaItem {
        val strings = stringsProvider()
        return buildFolderItem(
            mediaId = RECENT_ID,
            title = strings.autoRecentlyPlayed,
            subtitle = null,
            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            artworkUri = artworkUriProvider(null, ICON_RECENT),
        )
    }

    fun getRootExtras(): Bundle? = contentStyleExtras(browsableGrid = true, playableGrid = false)

    // Network reads belong to a single opened folder, never the local search / metadata scans.
    internal suspend fun loadChildren(parentId: String, page: Int, pageSize: Int): List<MediaItem>? {
        if (parentId.startsWith(SEARCHED_PREFIX)) {
            return search(parentId.removePrefix(SEARCHED_PREFIX), page, pageSize)
        }
        val items = getChildren(parentId, page, pageSize)
        if (items == null || items.isNotEmpty() || page != 0 || parentId == ROOT_ID) return items
        dataProvider.awaitColdBootstrap()
        val retried = getChildren(parentId, page, pageSize)
        if (retried == null || retried.isNotEmpty()) return retried
        val strings = stringsProvider()
        return when {
            parentId == HOME_ID -> {
                val shelves = dataProvider.loadHomeShelves()
                paginate(buildHomeItems(shelves, strings), page, pageSize)
            }
            parentId == MADE_FOR_YOU_ID -> {
                val mixes = dataProvider.loadPersonalMixes()
                paginate(buildMadeForYouItems(mixes), page, pageSize)
            }
            parentId == LIBRARY_ID -> {
                val playlists = dataProvider.loadPlaylists()
                paginate(buildLibraryItems(playlists), page, pageSize)
            }
            parentId == PLAYLISTS_ID -> {
                val playlists = dataProvider.loadPlaylists()
                paginate(playlists.map(::playlistToMediaItem), page, pageSize)
            }
            parentId.startsWith(PLAYLIST_PREFIX) -> {
                val id = parentId.removePrefix(PLAYLIST_PREFIX)
                val title = dataProvider.getPlaylists().firstOrNull { it.id == id }?.name ?: strings.autoPlaylists
                val tracks = dataProvider.loadCollection(id, false)
                paginate(buildSongList(parentId, title, tracks), page, pageSize)
            }
            parentId.startsWith(ALBUM_PREFIX) -> {
                val id = parentId.removePrefix(ALBUM_PREFIX)
                val title = dataProvider.getSavedAlbums().firstOrNull { it.id == id }?.title ?: strings.autoAlbums
                val tracks = dataProvider.loadCollection(id, false)
                paginate(buildSongList(parentId, title, tracks), page, pageSize)
            }
            parentId.startsWith(ARTIST_PREFIX) -> {
                val id = parentId.removePrefix(ARTIST_PREFIX)
                val artistName = dataProvider.getFollowedArtists().firstOrNull { it.id == id }?.title?.trim().orEmpty()
                val title = artistName.ifEmpty { strings.autoArtists }
                val tracks = dataProvider.loadCollection(id, true)
                val effectiveTracks = if (tracks.isEmpty() && artistName.isNotEmpty()) {
                    val lowered = artistName.lowercase(Locale.ROOT)
                    val seen = HashSet<String>()
                    sequenceOf(
                        dataProvider.getLocalTracks(),
                        dataProvider.getDownloadedTracks(),
                        dataProvider.getLikedTracks(),
                        dataProvider.getRecentlyPlayedTracks(),
                    ).flatten().filter { track ->
                        track.artist.lowercase(Locale.ROOT).contains(lowered) && seen.add(track.id)
                    }.toList()
                } else {
                    tracks
                }
                paginate(buildSongList(parentId, title, effectiveTracks), page, pageSize)
            }
            else -> retried
        }
    }

    fun getChildren(
        parentId: String,
        page: Int = 0,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): List<MediaItem>? {
        val strings = stringsProvider()
        val items: List<MediaItem> = when {
            parentId == ROOT_ID -> buildRootChildren()
            parentId == HOME_ID -> buildHomeItems(strings = strings)
            parentId.startsWith(SHELF_PREFIX) -> buildShelfItems(parentId)
            parentId == MADE_FOR_YOU_ID -> buildMadeForYouItems()
            parentId.startsWith(MIX_PREFIX) -> {
                val mixId = parentId.removePrefix(MIX_PREFIX)
                val mix = dataProvider.getPersonalMixes().firstOrNull { it.id == mixId } ?: return emptyList()
                buildSongList(parentId, mix.title, mix.tracks.map { it.track })
            }
            parentId == LIBRARY_ID -> buildLibraryItems()
            parentId == LIKED_ID -> buildSongList(LIKED_ID, strings.autoLikedMusic, dataProvider.getLikedTracks())
            parentId == PLAYLISTS_ID -> dataProvider.getPlaylists().map(::playlistToMediaItem)
            parentId == DOWNLOADS_ID -> buildSongList(DOWNLOADS_ID, strings.autoDownloads, dataProvider.getDownloadedTracks())
            parentId == LOCAL_ID -> buildSongList(LOCAL_ID, strings.autoLocalMusic, dataProvider.getLocalTracks())
            parentId == RECENT_ID -> buildSongList(RECENT_ID, strings.autoRecentlyPlayed, dataProvider.getRecentlyPlayedTracks())
            parentId == ALBUMS_ID -> dataProvider.getSavedAlbums().take(LIBRARY_SECTION_LIMIT).map(::cardToMediaItem)
            parentId == ARTISTS_ID -> dataProvider.getFollowedArtists().take(LIBRARY_SECTION_LIMIT).map(::cardToMediaItem)
            parentId == RECENT_SEARCHES_ID -> visibleRecentSearches().map { query ->
                buildFolderItem(
                    mediaId = "$SEARCHED_PREFIX$query",
                    title = query,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    artworkUri = artworkUriProvider(null, ICON_SEARCH),
                )
            }
            parentId.startsWith(SEARCHED_PREFIX) -> {
                val query = parentId.removePrefix(SEARCHED_PREFIX).trim()
                val key = query.lowercase(Locale.ROOT)
                synchronized(searchLock) { cachedSearches[key] } ?: searchLocal(query)
            }
            parentId.startsWith(PLAYLIST_PREFIX) -> {
                val playlistId = parentId.removePrefix(PLAYLIST_PREFIX)
                if (playlistId.isBlank()) return null
                val title = dataProvider.getPlaylists().firstOrNull { it.id == playlistId }?.name ?: strings.autoPlaylists
                buildSongList(parentId, title, dataProvider.getPlaylistTracks(playlistId))
            }
            parentId.startsWith(ALBUM_PREFIX) -> {
                val albumId = parentId.removePrefix(ALBUM_PREFIX)
                if (albumId.isBlank()) return null
                val title = dataProvider.getSavedAlbums().firstOrNull { it.id == albumId }?.title ?: strings.autoAlbums
                buildSongList(parentId, title, dataProvider.getCollectionTracks(albumId))
            }
            parentId.startsWith(ARTIST_PREFIX) -> {
                val artistId = parentId.removePrefix(ARTIST_PREFIX)
                if (artistId.isBlank()) return null
                val title = dataProvider.getFollowedArtists().firstOrNull { it.id == artistId }?.title ?: strings.autoArtists
                buildSongList(parentId, title, dataProvider.getArtistTracks(artistId))
            }
            else -> return null
        }
        return paginate(items, page, pageSize)
    }

    fun getItem(mediaId: String): MediaItem? {
        if (mediaId.isBlank()) return null
        val strings = stringsProvider()
        when (mediaId) {
            ROOT_ID -> return getRootItem()
            HOME_ID -> return buildFolderItem(HOME_ID, strings.autoHome, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, artworkUriProvider(null, ICON_HOME), contentStyleExtras(true, true))
            MADE_FOR_YOU_ID -> return buildFolderItem(MADE_FOR_YOU_ID, strings.autoMadeForYou, null, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, artworkUriProvider(null, ICON_FORYOU), contentStyleExtras(true, false))
            LIBRARY_ID -> return buildFolderItem(LIBRARY_ID, strings.autoLibrary, null, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, artworkUriProvider(null, ICON_LIBRARY), contentStyleExtras(true, false))
            LIKED_ID -> return buildFolderItem(LIKED_ID, strings.autoLikedMusic, null, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, artworkUriProvider(null, ICON_LIKED))
            PLAYLISTS_ID -> return buildFolderItem(PLAYLISTS_ID, strings.autoPlaylists, strings.autoPersonalPlaylists, MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS, artworkUriProvider(null, ICON_PLAYLIST))
            DOWNLOADS_ID -> return buildFolderItem(DOWNLOADS_ID, strings.autoDownloads, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, artworkUriProvider(null, ICON_DOWNLOADS))
            LOCAL_ID -> return buildFolderItem(LOCAL_ID, strings.autoLocalMusic, null, MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, artworkUriProvider(null, ICON_LOCAL))
            RECENT_ID -> return buildFolderItem(RECENT_ID, strings.autoRecents, null, MediaMetadata.MEDIA_TYPE_PLAYLIST, artworkUriProvider(null, ICON_RECENT))
            ALBUMS_ID -> return buildFolderItem(ALBUMS_ID, strings.autoAlbums, null, MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, artworkUriProvider(null, ICON_ALBUMS), contentStyleExtras(true, false))
            ARTISTS_ID -> return buildFolderItem(ARTISTS_ID, strings.autoArtists, null, MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS, artworkUriProvider(null, ICON_ARTISTS), contentStyleExtras(true, false))
            RECENT_SEARCHES_ID -> return buildFolderItem(RECENT_SEARCHES_ID, strings.autoRecentSearches, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, artworkUriProvider(null, ICON_SEARCH))
        }
        if (mediaId.startsWith(PLAYLIST_PREFIX)) {
            val playlistId = mediaId.removePrefix(PLAYLIST_PREFIX)
            val playlist = dataProvider.getPlaylists().firstOrNull { it.id == playlistId } ?: return null
            return playlistToMediaItem(playlist)
        }
        if (mediaId.startsWith(ROW_PREFIX)) {
            val selection = resolveSelection(mediaId) ?: return null
            return trackToMediaItem(selection.tracks[selection.index], mediaId = mediaId)
        }
        val track = findTrackById(mediaId) ?: return null
        return trackToMediaItem(track)
    }

    private fun searchLocal(query: String): List<MediaItem> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val key = clean.lowercase(Locale.ROOT)
        val strings = stringsProvider()
        val yoursGroup = groupExtras(strings.autoYourMusic)
        val combined = LinkedHashMap<String, MediaItem>()

        dataProvider.getPlaylists()
            .filter { VoiceSearch.names(it.name, clean) > 0 }
            .take(SEARCH_SECTION_LIMIT)
            .forEach { playlist ->
                val item = playlistToMediaItem(playlist, yoursGroup)
                combined.putIfAbsent(item.mediaId, item)
            }

        val trackResults = LinkedHashMap<String, AndroidTrack>()
        dataProvider.searchTracks(clean).forEach { trackResults.putIfAbsent(it.id, it) }
        val localPools = sequenceOf(
            dataProvider.getLikedTracks(),
            dataProvider.getDownloadedTracks(),
            dataProvider.getLocalTracks(),
            dataProvider.getRecentlyPlayedTracks(),
        ).flatten()
        localPools.forEach { track ->
            if (trackMatchesQuery(track, key)) {
                trackResults.putIfAbsent(track.id, track)
            }
        }
        trackResults.values.take(SEARCH_SECTION_LIMIT * 2).forEach { track ->
            val item = trackToMediaItem(track, yoursGroup)
            combined.putIfAbsent(item.mediaId, item)
        }
        val visibleTracks = combined.keys.mapNotNull { trackResults[it] }
        val token = cacheFolder(SEARCH_FOLDER_ID, clean, visibleTracks)
        var index = 0
        return combined.values.map { item ->
            if (item.mediaId !in trackResults) item
            else item.buildUpon().setMediaId("$ROW_PREFIX$token:${index++}").build()
        }
    }

    suspend fun search(
        query: String,
        page: Int = 0,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): List<MediaItem> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val key = clean.lowercase(Locale.ROOT)
        val cached = synchronized(searchLock) { cachedSearches[key] }
        if (cached != null && cached.none { it.mediaId.startsWith(ROW_PREFIX) && resolveSelection(it.mediaId) == null }) {
            return paginate(cached, page, pageSize)
        }

        val strings = stringsProvider()
        val yoursGroup = groupExtras(strings.autoYourMusic)
        val combined = LinkedHashMap<String, MediaItem>()

        dataProvider.getPlaylists()
            .filter { VoiceSearch.names(it.name, clean) > 0 }
            .take(SEARCH_SECTION_LIMIT)
            .forEach { playlist ->
                val item = playlistToMediaItem(playlist, yoursGroup)
                combined.putIfAbsent(item.mediaId, item)
            }

        val trackResults = LinkedHashMap<String, AndroidTrack>()
        dataProvider.searchTracks(clean).forEach { trackResults.putIfAbsent(it.id, it) }
        val localPools = sequenceOf(
            dataProvider.getLikedTracks(),
            dataProvider.getDownloadedTracks(),
            dataProvider.getLocalTracks(),
            dataProvider.getRecentlyPlayedTracks(),
        ).flatten()
        localPools.forEach { track ->
            if (trackMatchesQuery(track, key)) {
                trackResults.putIfAbsent(track.id, track)
            }
        }
        trackResults.values.take(SEARCH_SECTION_LIMIT * 2).forEach { track ->
            val item = trackToMediaItem(track, yoursGroup)
            combined.putIfAbsent(item.mediaId, item)
        }

        val catalogShelves = runCatching { dataProvider.searchCatalog(clean) }.getOrNull()
        val searchTracks = LinkedHashMap(trackResults)
        catalogShelves.orEmpty().forEach { shelf ->
            val heading = groupExtras(shelf.title.ifBlank { strings.autoTopResults })
            shelf.cards.take(SEARCH_SECTION_LIMIT).forEach { card ->
                if (card.kind == AndroidHomeCardKind.SONG || card.kind == AndroidHomeCardKind.VIDEO) {
                    if (card.track == null) return@forEach
                }
                val mapped = cardToMediaItem(card, heading)
                combined.putIfAbsent(mapped.mediaId, mapped)
                card.playableTrack()?.let { searchTracks.putIfAbsent(it.id, it) }
            }
            shelf.tracks.take(SEARCH_SECTION_LIMIT).forEach { track ->
                val mapped = trackToMediaItem(track, heading)
                combined.putIfAbsent(mapped.mediaId, mapped)
                searchTracks.putIfAbsent(track.id, track)
            }
        }
        val visibleTracks = combined.keys.mapNotNull { searchTracks[it] }
        val token = cacheFolder(SEARCH_FOLDER_ID, clean, visibleTracks)
        var index = 0
        val allItems = combined.values.map { item ->
            if (item.mediaId !in searchTracks) item
            else item.buildUpon().setMediaId("$ROW_PREFIX$token:${index++}").build()
        }
        if (catalogShelves != null) {
            synchronized(searchLock) { cachedSearches[key] = allItems }
        }
        return paginate(allItems, page, pageSize)
    }

    fun resolveActionList(mediaId: String): Pair<String, List<AndroidTrack>>? {
        val token = when {
            mediaId.startsWith(SHUFFLE_PREFIX) -> mediaId.removePrefix(SHUFFLE_PREFIX)
            mediaId.startsWith(DJ_PREFIX) -> mediaId.removePrefix(DJ_PREFIX)
            else -> return null
        }
        val folder = synchronized(folderLock) { cachedFolders[token] } ?: return null
        return folder.title to folder.tracks
    }

    internal fun resolveSelection(mediaId: String): Selection? {
        if (!mediaId.startsWith(ROW_PREFIX)) return null
        val row = mediaId.removePrefix(ROW_PREFIX)
        val index = row.substringAfter(':').toIntOrNull() ?: return null
        val folder = synchronized(folderLock) { cachedFolders[row.substringBefore(':')] } ?: return null
        if (index !in folder.tracks.indices) return null
        return Selection(folder.tracks, index)
    }

    fun countOfFolder(folderId: String): Int = when (folderId) {
        ROOT_ID -> rootFolderIds(rootFoldersCsvProvider()).size
        LIBRARY_ID -> buildLibraryItems().size
        RECENT_ID -> songRowCount(dataProvider.getRecentlyPlayedTracks())
        LOCAL_ID -> songRowCount(dataProvider.getLocalTracks())
        DOWNLOADS_ID -> songRowCount(dataProvider.getDownloadedTracks())
        RECENT_SEARCHES_ID -> visibleRecentSearches().size
        ALBUMS_ID -> dataProvider.getSavedAlbums().size.coerceAtMost(LIBRARY_SECTION_LIMIT)
        ARTISTS_ID -> dataProvider.getFollowedArtists().size.coerceAtMost(LIBRARY_SECTION_LIMIT)
        LIKED_ID -> songRowCount(dataProvider.getLikedTracks())
        MADE_FOR_YOU_ID -> dataProvider.getPersonalMixes().count { it.tracks.isNotEmpty() }
        HOME_ID -> dataProvider.getHomeShelves().sumOf { shelf ->
            val size = shelfCards(shelf).size
            if (gridEnabledProvider()) size.coerceAtMost(HOME_TILES_LIMIT) else size.coerceAtMost(1)
        }
        else -> 0
    }

    private fun tabArtwork(name: String): Uri? =
        artworkUriProvider("${SonataAutoArtworkProvider.TAB_PREFIX}$name", null)

    private fun buildRootChildren(): List<MediaItem> {
        val strings = stringsProvider()
        return rootFolderIds(rootFoldersCsvProvider()).map { id ->
            when (id) {
                HOME_ID -> buildFolderItem(
                    mediaId = HOME_ID,
                    title = strings.autoHome,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    artworkUri = tabArtwork(ICON_HOME),
                    extras = contentStyleExtras(browsableGrid = true, playableGrid = true),
                )
                MADE_FOR_YOU_ID -> buildFolderItem(
                    mediaId = MADE_FOR_YOU_ID,
                    title = strings.autoMadeForYou,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                    artworkUri = tabArtwork(ICON_FORYOU),
                    extras = contentStyleExtras(browsableGrid = true, playableGrid = false),
                )
                LIBRARY_ID -> buildFolderItem(
                    mediaId = LIBRARY_ID,
                    title = strings.autoLibrary,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                    artworkUri = tabArtwork(ICON_LIBRARY),
                    extras = contentStyleExtras(browsableGrid = true, playableGrid = false),
                )
                LIKED_ID -> buildFolderItem(
                    mediaId = LIKED_ID,
                    title = strings.autoLikedMusic,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                    artworkUri = tabArtwork(ICON_LIKED),
                )
                PLAYLISTS_ID -> buildFolderItem(
                    mediaId = PLAYLISTS_ID,
                    title = strings.autoPlaylists,
                    subtitle = strings.autoPersonalPlaylists,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                    artworkUri = tabArtwork(ICON_PLAYLIST),
                )
                DOWNLOADS_ID -> buildFolderItem(
                    mediaId = DOWNLOADS_ID,
                    title = strings.autoDownloads,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    artworkUri = tabArtwork(ICON_DOWNLOADS),
                )
                LOCAL_ID -> buildFolderItem(
                    mediaId = LOCAL_ID,
                    title = strings.autoLocalMusic,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
                    artworkUri = tabArtwork(ICON_LOCAL),
                )
                else -> buildFolderItem(
                    mediaId = RECENT_ID,
                    title = strings.autoRecents,
                    subtitle = null,
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    artworkUri = tabArtwork(ICON_RECENT),
                )
            }
        }
    }

    private fun shelfCards(shelf: AndroidHomeShelf): List<AndroidHomeCard> {
        val songs = HashSet<String>()
        val cards = HashSet<Pair<AndroidHomeCardKind, String>>()
        return buildList {
            for (card in shelf.cards) {
                if (card.kind == AndroidHomeCardKind.SONG || card.kind == AndroidHomeCardKind.VIDEO) {
                    val track = card.track ?: continue
                    if (track.id.isNotBlank() && songs.add(track.id)) add(card)
                } else if (card.id.isNotBlank() && cards.add(card.kind to card.id)) {
                    add(card)
                }
            }
            for (track in shelf.tracks) {
                if (track.id.isNotBlank() && songs.add(track.id)) {
                    add(AndroidHomeCard(AndroidHomeCardKind.SONG, track.id, track.title, track.artist, track.thumbnailUrl, track))
                }
            }
        }
    }

    private fun buildHomeItems(
        shelves: List<AndroidHomeShelf> = dataProvider.getHomeShelves(),
        strings: EcosystemStrings = stringsProvider(),
    ): List<MediaItem> {
        val grid = gridEnabledProvider()
        return shelves.flatMap { shelf ->
            val cards = shelfCards(shelf)
            if (cards.isEmpty()) return@flatMap emptyList()
            val shelfTitle = localizedShelfTitle(shelf.title, strings)
            val tracks = cards.mapNotNull { it.playableTrack() }
            val token = cacheFolder(HOME_ID, shelfTitle, tracks, shelf)
            if (grid) {
                shelfItems(cards.take(HOME_TILES_LIMIT), token, groupExtras(shelfTitle))
            } else {
                listOf(buildFolderItem(
                    "$SHELF_PREFIX$token", shelfTitle, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                    artworkUriProvider(cards.first().thumbnailUrl, ICON_HOME),
                ))
            }
        }
    }

    private fun buildShelfItems(parentId: String): List<MediaItem> {
        val token = parentId.removePrefix(SHELF_PREFIX)
        val shelf = synchronized(folderLock) { cachedFolders[token]?.shelf } ?: return emptyList()
        return shelfItems(shelfCards(shelf), token, null)
    }

    private fun AndroidHomeCard.playableTrack(): AndroidTrack? =
        if (kind == AndroidHomeCardKind.SONG || kind == AndroidHomeCardKind.VIDEO) track else null

    private fun shelfItems(cards: List<AndroidHomeCard>, token: String, group: Bundle?): List<MediaItem> {
        var index = 0
        return cards.map { card ->
            val track = card.playableTrack()
            if (track == null) cardToMediaItem(card, group)
            else trackToMediaItem(track, group, "$ROW_PREFIX$token:${index++}")
        }
    }

    private fun buildMadeForYouItems(mixes: List<AndroidPersonalMix> = dataProvider.getPersonalMixes()): List<MediaItem> =
        mixes
            .filter { it.tracks.isNotEmpty() }
            .map { mix ->
                val thumb = mix.tracks.firstOrNull()?.track?.thumbnailUrl
                buildFolderItem(
                    mediaId = "$MIX_PREFIX${mix.id}",
                    title = mix.title,
                    subtitle = mix.subtitle.ifBlank { null },
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    artworkUri = artworkUriProvider(thumb, ICON_FORYOU),
                )
            }

    private fun buildLibraryItems(playlists: List<AndroidPlaylist> = dataProvider.getPlaylists()): List<MediaItem> {
        val strings = stringsProvider()
        val fixed = listOfNotNull(
            buildFolderItem(LIKED_ID, strings.autoLikedMusic, null, MediaMetadata.MEDIA_TYPE_PLAYLIST, artworkUriProvider(null, ICON_LIKED)),
            buildFolderItem(DOWNLOADS_ID, strings.autoDownloads, null, MediaMetadata.MEDIA_TYPE_PLAYLIST, artworkUriProvider(null, ICON_DOWNLOADS)),
            if (dataProvider.getLocalTracks().isEmpty()) {
                null
            } else {
                buildFolderItem(LOCAL_ID, strings.autoLocalMusic, null, MediaMetadata.MEDIA_TYPE_PLAYLIST, artworkUriProvider(null, ICON_LOCAL))
            },
            if (dataProvider.getSavedAlbums().isEmpty()) {
                null
            } else {
                buildFolderItem(ALBUMS_ID, strings.autoAlbums, null, MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS, artworkUriProvider(null, ICON_ALBUMS), contentStyleExtras(true, false))
            },
            if (dataProvider.getFollowedArtists().isEmpty()) {
                null
            } else {
                buildFolderItem(ARTISTS_ID, strings.autoArtists, null, MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS, artworkUriProvider(null, ICON_ARTISTS), contentStyleExtras(true, false))
            },
            if (visibleRecentSearches().isEmpty()) {
                null
            } else {
                buildFolderItem(RECENT_SEARCHES_ID, strings.autoRecentSearches, null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED, artworkUriProvider(null, ICON_SEARCH))
            },
        )
        return fixed + playlists.map(::playlistToMediaItem)
    }

    private fun visibleRecentSearches(): List<String> =
        if (dataProvider.isHistoryPaused()) emptyList() else dataProvider.getRecentSearches().take(RECENT_SEARCHES_LIMIT)

    private fun buildSongList(folderId: String, title: String, tracks: List<AndroidTrack>): List<MediaItem> {
        if (tracks.isEmpty()) return emptyList()
        val token = cacheFolder(folderId, title, tracks)
        val strings = stringsProvider()
        val actions = if (tracks.size > 1) {
            listOf(
                buildActionItem("$SHUFFLE_PREFIX$token", strings.autoShufflePlay, "${tracks.size}", ICON_SHUFFLE),
                buildActionItem("$DJ_PREFIX$token", strings.autoPlayAsDjSet, strings.autoPlayAsDjSetSubtitle, ICON_DJ),
            )
        } else {
            emptyList()
        }
        return actions + tracks.mapIndexed { index, track ->
            trackToMediaItem(track, mediaId = "$ROW_PREFIX$token:$index")
        }
    }

    private fun buildActionItem(mediaId: String, title: String, subtitle: String?, iconName: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtworkUri(artworkUriProvider(null, iconName))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            )
            .build()

    private fun cardToMediaItem(card: AndroidHomeCard, extras: Bundle? = null): MediaItem = when (card.kind) {
        AndroidHomeCardKind.SONG, AndroidHomeCardKind.VIDEO -> {
            val track = card.track
            if (track != null) {
                trackToMediaItem(track, extras)
            } else {
                buildFolderItem(card.id, card.title, card.subtitle.ifBlank { null }, MediaMetadata.MEDIA_TYPE_MUSIC, artworkUriProvider(card.thumbnailUrl, ICON_PLAYLIST), extras)
            }
        }
        AndroidHomeCardKind.ALBUM -> buildFolderItem(
            mediaId = "$ALBUM_PREFIX${card.id}",
            title = card.title,
            subtitle = card.subtitle.ifBlank { null },
            mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
            artworkUri = artworkUriProvider(SonataThumbnailInterceptor.effectiveCardCoverUrl(card), ICON_PLAYLIST),
            extras = extras,
        )
        AndroidHomeCardKind.ARTIST -> buildFolderItem(
            mediaId = "$ARTIST_PREFIX${card.id}",
            title = card.title,
            subtitle = card.subtitle.ifBlank { null },
            mediaType = MediaMetadata.MEDIA_TYPE_ARTIST,
            artworkUri = artworkUriProvider(SonataThumbnailInterceptor.effectiveCardCoverUrl(card), ICON_PLAYLIST),
            extras = extras,
        )
        AndroidHomeCardKind.PLAYLIST, AndroidHomeCardKind.MOOD -> buildFolderItem(
            mediaId = "$PLAYLIST_PREFIX${card.id}",
            title = card.title,
            subtitle = card.subtitle.ifBlank { null },
            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            artworkUri = artworkUriProvider(SonataThumbnailInterceptor.effectiveCardCoverUrl(card), ICON_PLAYLIST),
            extras = extras,
        )
    }

    private fun playlistToMediaItem(playlist: AndroidPlaylist, extras: Bundle? = null): MediaItem {
        val artwork = artworkUriProvider(playlist.thumbnailUrl, ICON_PLAYLIST)
        val metadata = MediaMetadata.Builder()
            .setTitle(playlist.name)
            .setSubtitle(
                if (playlist.id.startsWith("personal:")) {
                    stringsProvider().autoPersonalPlaylists
                } else {
                    null
                },
            )
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
            .apply {
                if (artwork != null) setArtworkUri(artwork)
                if (extras != null) setExtras(extras)
            }
            .build()
        return MediaItem.Builder()
            .setMediaId("$PLAYLIST_PREFIX${playlist.id}")
            .setMediaMetadata(metadata)
            .build()
    }

    private fun trackToMediaItem(track: AndroidTrack, extras: Bundle? = null, mediaId: String = track.id): MediaItem {
        synchronized(songLock) { cachedSongs[track.id] = track }
        val artwork = artworkUriProvider(SonataThumbnailInterceptor.effectiveCoverUrl(track), ICON_PLAYLIST)
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setSubtitle(track.artist)
            .setAlbumTitle(track.album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .apply {
                if (artwork != null) setArtworkUri(artwork)
                if (extras != null) setExtras(extras)
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun buildFolderItem(
        mediaId: String,
        title: String,
        subtitle: String?,
        mediaType: Int,
        artworkUri: Uri? = null,
        extras: Bundle? = null,
    ): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
            .apply {
                if (artworkUri != null) setArtworkUri(artworkUri)
                if (extras != null) setExtras(extras)
            }
            .build()
        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun findTrackById(mediaId: String): AndroidTrack? {
        synchronized(songLock) { cachedSongs[mediaId] }?.let { return it }
        dataProvider.getTrackById(mediaId)?.let { return it }
        return sequenceOf(
            dataProvider.getLikedTracks(),
            dataProvider.getDownloadedTracks(),
            dataProvider.getLocalTracks(),
            dataProvider.getRecentlyPlayedTracks(),
        ).flatten().firstOrNull { it.id == mediaId }
    }

    private fun songRowCount(tracks: List<AndroidTrack>) = tracks.size + if (tracks.size > 1) 2 else 0

    private fun cacheFolder(
        folderId: String,
        title: String,
        tracks: List<AndroidTrack>,
        shelf: AndroidHomeShelf? = null,
    ): String = synchronized(folderLock) {
        val folder = Folder(folderId, title, tracks.toList(), shelf)
        val previous = cachedFolders.entries.firstOrNull { it.value == folder }?.key
        if (previous != null) {
            val _ = cachedFolders[previous] // Refresh access order for pagination.
            previous
        } else {
            UUID.randomUUID().toString().also { cachedFolders[it] = folder }
        }
    }

    @OptIn(UnstableApi::class)
    private fun contentStyleExtras(browsableGrid: Boolean, playableGrid: Boolean): Bundle? {
        if (!gridEnabledProvider()) return null
        return Bundle().apply {
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                if (browsableGrid) MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                if (playableGrid) MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM else MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
        }
    }

    @OptIn(UnstableApi::class)
    private fun groupExtras(title: String): Bundle = Bundle().apply {
        putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, title)
    }

    companion object {
        const val ROOT_ID = "sonata:root"
        const val HOME_ID = "sonata:home"
        const val MADE_FOR_YOU_ID = "sonata:foryou"
        const val LIBRARY_ID = "sonata:library"
        const val LIKED_ID = "sonata:liked"
        const val PLAYLISTS_ID = "sonata:playlists"
        const val DOWNLOADS_ID = "sonata:downloads"
        const val LOCAL_ID = "sonata:local"
        const val RECENT_ID = "sonata:recent"
        const val ALBUMS_ID = "sonata:albums"
        const val ARTISTS_ID = "sonata:artists"
        const val RECENT_SEARCHES_ID = "sonata:searches"
        const val SEARCH_FOLDER_ID = "sonata:search"

        const val PLAYLIST_PREFIX = "sonata:playlist:"
        const val ALBUM_PREFIX = "sonata:album:"
        const val ARTIST_PREFIX = "sonata:artist:"
        const val SHELF_PREFIX = "sonata:shelf:"
        const val MIX_PREFIX = "sonata:mix:"
        const val SEARCHED_PREFIX = "sonata:sq:"
        const val SHUFFLE_PREFIX = "sonata:shuffle:"
        const val DJ_PREFIX = "sonata:dj:"

        internal const val ROW_PREFIX = "sonata:row:"
        const val MAX_ROOT_TABS = 4
        const val DEFAULT_PAGE_SIZE = 50
        private const val HOME_TILES_LIMIT = 8
        private const val LIBRARY_SECTION_LIMIT = 100
        private const val SEARCH_SECTION_LIMIT = 8
        private const val RECENT_SEARCHES_LIMIT = 8
        private const val MAX_FOLDERS = 48
        private const val MAX_SONGS = 512
        private const val MAX_SEARCHES = 6

        const val ICON_HOME = "ic_auto_home"
        const val ICON_FORYOU = "ic_auto_foryou"
        const val ICON_LIBRARY = "ic_auto_library"
        const val ICON_RECENT = "ic_auto_recent"
        const val ICON_LIKED = "ic_auto_liked"
        const val ICON_DOWNLOADS = "ic_auto_downloads"
        const val ICON_LOCAL = "ic_auto_local"
        const val ICON_ALBUMS = "ic_auto_albums"
        const val ICON_ARTISTS = "ic_auto_artists"
        const val ICON_PLAYLIST = "ic_auto_playlist"
        const val ICON_SEARCH = "ic_auto_search"
        const val ICON_SHUFFLE = "ic_auto_shuffle"
        const val ICON_DJ = "ic_auto_dj"

        val CAR_ROOT_FOLDERS: List<String> = listOf(HOME_ID, MADE_FOR_YOU_ID, RECENT_ID, LIBRARY_ID)
        val ALL_ROOT_FOLDER_IDS: List<String> = listOf(
            HOME_ID,
            MADE_FOR_YOU_ID,
            RECENT_ID,
            LIBRARY_ID,
            LIKED_ID,
            PLAYLISTS_ID,
            DOWNLOADS_ID,
            LOCAL_ID,
        )

        fun rootFolderIds(chosenCsv: String): List<String> {
            val parsed = chosenCsv.split(',')
                .map { token ->
                    val clean = token.trim().lowercase(Locale.ROOT)
                    if (clean.startsWith("sonata:")) clean else "sonata:$clean"
                }
                .filter { it in ALL_ROOT_FOLDER_IDS }
                .distinct()
            return parsed.ifEmpty { CAR_ROOT_FOLDERS }.take(MAX_ROOT_TABS)
        }

        internal fun localizedShelfTitle(raw: String, strings: EcosystemStrings): String =
            when (raw.trim().lowercase(Locale.ROOT)) {
                "recently played" -> strings.autoRecentlyPlayed
                "liked music", "liked songs" -> strings.autoLikedMusic
                "downloads" -> strings.autoDownloads
                "playlists" -> strings.autoPlaylists
                else -> raw
            }

        internal fun defaultArtworkUri(rawUrl: String?, fallbackIcon: String?): Uri? {
            val clean = rawUrl?.trim()?.takeIf { it.isNotEmpty() }
            if (clean != null && clean.startsWith("android.resource:")) {
                return Uri.parse(clean)
            }
            if (clean != null && clean.startsWith(SonataAutoArtworkProvider.TAB_PREFIX)) {
                return SonataAutoArtworkProvider.tabUri(clean.removePrefix(SonataAutoArtworkProvider.TAB_PREFIX))
            }
            val target = clean ?: fallbackIcon?.let { "${SonataAutoArtworkProvider.RES_PREFIX}$it" } ?: return null
            return runCatching { SonataAutoArtworkProvider.contentUri(target, if (clean != null) fallbackIcon else null) }.getOrNull()
        }

        internal fun trackMatchesQuery(track: AndroidTrack, loweredQuery: String): Boolean {
            return track.title.lowercase(Locale.ROOT).contains(loweredQuery) ||
                track.artist.lowercase(Locale.ROOT).contains(loweredQuery) ||
                track.album.lowercase(Locale.ROOT).contains(loweredQuery)
        }

        internal fun <T> paginate(items: List<T>, page: Int, pageSize: Int): List<T> {
            if (items.isEmpty()) return emptyList()
            val safePage = page.coerceAtLeast(0).toLong()
            val safeSize = pageSize.coerceAtLeast(1).toLong()
            val from = (safePage * safeSize).coerceAtMost(items.size.toLong()).toInt()
            if (from >= items.size) return emptyList()
            val to = (from.toLong() + safeSize).coerceAtMost(items.size.toLong()).toInt()
            return items.subList(from, to)
        }
    }
}
