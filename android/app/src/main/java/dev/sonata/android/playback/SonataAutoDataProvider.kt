package dev.sonata.android.playback

import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPersonalMix
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack
import java.util.Locale

/**
 * Snapshot-backed [SonataAutoBrowser.AutoDataProvider] powering Android Auto browse trees,
 * Home shelves, Made for you mixes, Albums, Artists, Recent searches, and playback resolution.
 */
class LiveAutoDataProvider(
    private val likedTracksProvider: () -> List<AndroidTrack>,
    private val playlistsProvider: () -> List<AndroidPlaylist>,
    private val playlistTracksProvider: (String) -> List<AndroidTrack>,
    private val downloadedTracksProvider: () -> List<AndroidTrack>,
    private val localTracksProvider: () -> List<AndroidTrack>,
    private val recentTracksProvider: () -> List<AndroidTrack>,
    private val fallbackTracksProvider: () -> List<AndroidTrack> = { emptyList() },
    private val homeShelvesProvider: () -> List<AndroidHomeShelf> = { emptyList() },
    private val personalMixesProvider: () -> List<AndroidPersonalMix> = { emptyList() },
    private val savedAlbumsProvider: () -> List<AndroidHomeCard> = { emptyList() },
    private val followedArtistsProvider: () -> List<AndroidHomeCard> = { emptyList() },
    private val recentSearchesProvider: () -> List<String> = { emptyList() },
    private val historyPausedProvider: () -> Boolean = { false },
    private val collectionTracksProvider: (String) -> List<AndroidTrack> = { emptyList() },
    private val artistTracksProvider: (String) -> List<AndroidTrack> = { emptyList() },
    private val collectionLoader: suspend (String, Boolean) -> List<AndroidTrack> = { _, _ -> emptyList() },
    private val catalogSearchProvider: suspend (String) -> List<AndroidHomeShelf> = { emptyList() },
    private val coldBootstrapAwaiter: suspend () -> Unit = {},
    private val homeShelvesLoader: suspend () -> List<AndroidHomeShelf> = { homeShelvesProvider() },
    private val personalMixesLoader: suspend () -> List<AndroidPersonalMix> = { personalMixesProvider() },
    private val playlistsLoader: suspend () -> List<AndroidPlaylist> = { playlistsProvider() },
) : SonataAutoBrowser.AutoDataProvider {

    override fun getLikedTracks(): List<AndroidTrack> = likedTracksProvider()
    override fun getPlaylists(): List<AndroidPlaylist> = playlistsProvider()
    override fun getPlaylistTracks(playlistId: String): List<AndroidTrack> = playlistTracksProvider(playlistId)
    override fun getDownloadedTracks(): List<AndroidTrack> = downloadedTracksProvider()
    override fun getLocalTracks(): List<AndroidTrack> = localTracksProvider()
    override fun getRecentlyPlayedTracks(): List<AndroidTrack> = recentTracksProvider()
    override fun getHomeShelves(): List<AndroidHomeShelf> = homeShelvesProvider()
    override fun getPersonalMixes(): List<AndroidPersonalMix> = personalMixesProvider()
    override fun getSavedAlbums(): List<AndroidHomeCard> = savedAlbumsProvider()
    override fun getFollowedArtists(): List<AndroidHomeCard> = followedArtistsProvider()
    override fun getRecentSearches(): List<String> = recentSearchesProvider()
    override fun isHistoryPaused(): Boolean = historyPausedProvider()
    override fun getCollectionTracks(collectionId: String): List<AndroidTrack> = collectionTracksProvider(collectionId)
    override fun getArtistTracks(artistId: String): List<AndroidTrack> = artistTracksProvider(artistId)
    override suspend fun loadCollection(id: String, artist: Boolean) = collectionLoader(id, artist)
    override suspend fun searchCatalog(query: String): List<AndroidHomeShelf> = catalogSearchProvider(query)
    override suspend fun awaitColdBootstrap() = coldBootstrapAwaiter()
    override suspend fun loadHomeShelves(): List<AndroidHomeShelf> = homeShelvesLoader()
    override suspend fun loadPersonalMixes(): List<AndroidPersonalMix> = personalMixesLoader()
    override suspend fun loadPlaylists(): List<AndroidPlaylist> = playlistsLoader()

    override fun searchTracks(query: String): List<AndroidTrack> {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return emptyList()
        val combined = LinkedHashMap<String, AndroidTrack>()
        sequenceOf(
            getLikedTracks(),
            getDownloadedTracks(),
            getLocalTracks(),
            getRecentlyPlayedTracks(),
            fallbackTracksProvider(),
        ).flatten().forEach { track ->
            if (SonataAutoBrowser.trackMatchesQuery(track, clean)) {
                combined.putIfAbsent(track.id, track)
            }
        }
        getPlaylists().forEach { playlist ->
            getPlaylistTracks(playlist.id).forEach { track ->
                if (SonataAutoBrowser.trackMatchesQuery(track, clean)) {
                    combined.putIfAbsent(track.id, track)
                }
            }
        }
        return combined.values.toList()
    }

    override fun getTrackById(mediaId: String): AndroidTrack? {
        if (mediaId.isBlank()) return null
        val directPools = sequenceOf(
            getLikedTracks(),
            getDownloadedTracks(),
            getLocalTracks(),
            getRecentlyPlayedTracks(),
            fallbackTracksProvider(),
        ).flatten()
        directPools.firstOrNull { it.id == mediaId }?.let { return it }
        getPersonalMixes().forEach { mix ->
            mix.tracks.firstOrNull { it.track.id == mediaId }?.let { return it.track }
        }
        getPlaylists().forEach { playlist ->
            getPlaylistTracks(playlist.id).firstOrNull { it.id == mediaId }?.let { return it }
        }
        return null
    }

    fun resolvePlaybackTarget(mediaId: String): Pair<AndroidTrack, List<AndroidTrack>>? {
        if (mediaId.isBlank()) return null
        if (mediaId.startsWith(SonataAutoBrowser.PLAYLIST_PREFIX)) {
            val playlistId = mediaId.removePrefix(SonataAutoBrowser.PLAYLIST_PREFIX)
            val tracks = getPlaylistTracks(playlistId)
            val first = tracks.firstOrNull() ?: return null
            return first to tracks
        }
        if (mediaId.startsWith(SonataAutoBrowser.MIX_PREFIX)) {
            val mixId = mediaId.removePrefix(SonataAutoBrowser.MIX_PREFIX)
            val tracks = getPersonalMixes().firstOrNull { it.id == mixId }?.tracks?.map { it.track }.orEmpty()
            val first = tracks.firstOrNull() ?: return null
            return first to tracks
        }
        if (mediaId.startsWith(SonataAutoBrowser.ALBUM_PREFIX)) {
            val albumId = mediaId.removePrefix(SonataAutoBrowser.ALBUM_PREFIX)
            val tracks = getCollectionTracks(albumId)
            val first = tracks.firstOrNull() ?: return null
            return first to tracks
        }
        if (mediaId.startsWith(SonataAutoBrowser.ARTIST_PREFIX)) {
            val artistId = mediaId.removePrefix(SonataAutoBrowser.ARTIST_PREFIX)
            val tracks = getArtistTracks(artistId)
            val first = tracks.firstOrNull() ?: return null
            return first to tracks
        }
        val pools = listOf(
            getLikedTracks(),
            getDownloadedTracks(),
            getLocalTracks(),
            getRecentlyPlayedTracks(),
            fallbackTracksProvider(),
        )
        for (pool in pools) {
            val match = pool.firstOrNull { it.id == mediaId }
            if (match != null) return match to pool
        }
        for (mix in getPersonalMixes()) {
            val tracks = mix.tracks.map { it.track }
            val match = tracks.firstOrNull { it.id == mediaId }
            if (match != null) return match to tracks
        }
        for (playlist in getPlaylists()) {
            val playlistTracks = getPlaylistTracks(playlist.id)
            val match = playlistTracks.firstOrNull { it.id == mediaId }
            if (match != null) return match to playlistTracks
        }
        val fallback = getTrackById(mediaId) ?: return null
        return fallback to listOf(fallback)
    }
}
