/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import android.os.SystemClock
import android.util.Log
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.SavedExternalPlaylist
import dev.sonata.android.ServerSourceSummary
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.CacheFreshness
import dev.sonata.android.data.CollectionDetailCacheSnapshot
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.InFlightCoalescer
import dev.sonata.android.data.LocalMusicLibrary
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.PageCacheCodecs
import dev.sonata.android.data.PageCacheKind
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.isLocalTrackId
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.resolveEffectiveLanguageCode
import dev.sonata.android.data.resolveYtmFallbackCoverUrl
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX
import dev.sonata.android.ui.components.isDeletableUserPlaylist
import dev.sonata.android.ui.components.isEditableUserPlaylist
import dev.sonata.android.ui.components.isRemoteEditablePlaylistFormat
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal fun likedCollectionIdForProvider(providerKey: String): String = when (providerKey.lowercase()) {
    "deezer" -> "deezer:liked"
    "tidal" -> "tidal:liked"
    "qobuz" -> "qobuz:liked"
    else -> "VLLM"
}

internal fun isAnyLikedCollectionId(id: String): Boolean =
    id.equals("VLLM", ignoreCase = true) ||
        id.equals("LM", ignoreCase = true) ||
        id.equals("deezer:liked", ignoreCase = true) ||
        id.equals("tidal:liked", ignoreCase = true) ||
        id.equals("qobuz:liked", ignoreCase = true)

internal fun isRemoteArtistId(id: String): Boolean {
    val clean = id.trim()
    if (clean.isBlank()) return false
    return clean.startsWith("UC") ||
        clean.startsWith("tidal:", ignoreCase = true) ||
        clean.startsWith("qobuz:", ignoreCase = true) ||
        clean.startsWith("deezer:", ignoreCase = true)
}

internal fun belongsToActiveProviderOrPersonal(
    collectionId: String,
    activeProviderKey: String,
): Boolean {
    val clean = collectionId.trim()
    if (clean.isBlank()) return false
    if (clean == SonataViewModel.DOWNLOADS_PLAYLIST_ID ||
        clean == SonataViewModel.DISLIKED_PLAYLIST_ID ||
        clean.startsWith(PERSONAL_PLAYLIST_ID_PREFIX, ignoreCase = true) ||
        clean.startsWith("local:", ignoreCase = true) ||
        isSelfHostedId(clean)
    ) {
        return true
    }
    val lower = clean.lowercase()
    val providerKey = activeProviderKey.lowercase()
    return when {
        lower.startsWith("deezer:") -> providerKey == "deezer"
        lower.startsWith("tidal:") -> providerKey == "tidal"
        lower.startsWith("qobuz:") -> providerKey == "qobuz"
        lower.startsWith("ext:") || lower.startsWith("spotify:") || lower.startsWith("jiosaavn:") -> true
        else -> providerKey == "ytm"
    }
}

internal class LibraryAndPlaylistsController(
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    private val storage: PlaylistStorageAndHistory,
    private val downloadsPort: DownloadsPort,
    private val playbackActionsPort: PlaybackActionsPort,
    private val searchExplorePort: SearchExplorePort,
    private val connectTelemetryPort: ConnectTelemetryPort,
) : LibraryActionsPort, SessionLibraryTarget {
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val mainDispatcher get() = env.mainDispatcher
    private val preferences get() = env.preferences
    private val cacheDirProvider get() = env.cacheDirProvider
    private val statusMessageFlow get() = env.statusMessage
    private suspend fun catalogAuthProvider(): CatalogAuthGateway? = env.engineAccess.requireCatalogAuthOrNull()
    private suspend fun serversGatewayProvider(): ServersGateway? = env.engineAccess.requireServersOrNull()
    private suspend fun personalStatsProvider(): PersonalStatsGateway? = env.engineAccess.requirePersonalStatsOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun signedInProvider(): Boolean = slices.authState.value.signedIn
    private fun accountProfileProvider(): AndroidAccountProfile? = slices.authState.value.accountProfile
    private fun activeProviderKeyProvider(): String = slices.authState.value.activeProvider.toKey()
    private fun serversProvider(): List<AndroidServerProfile> = slices.serversState.value.servers
    private fun serverSourceSnapshotsProvider(): Map<String, ServerSourceSummary> = slices.serversState.value.serverSourceSnapshots
    private fun localMusicLibraryProvider(): LocalMusicLibrary = slices.serversState.value.localMusicLibrary
    private fun downloadsProvider(): List<DownloadedTrackRecord> = slices.downloads.value
    private fun downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack = downloadsPort.downloadedRecordToTrack(record)
    private fun isDownloadedProvider(id: String): Boolean = downloadsPort.isDownloaded(id)
    private fun shelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.shelves
    private fun exploreShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.exploreShelves
    private fun radioMixShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.radioMixShelves
    private fun moodCategoryShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.moodCategoryShelves
    private fun searchTracksProvider(): List<AndroidTrack> = slices.searchState.value.tracks
    private fun activeTrackProvider(): AndroidTrack? = slices.playbackState.value.activeTrack
    private fun queueProvider(): List<AndroidTrack> = slices.playbackState.value.queue
    private fun originalQueueProvider(): List<AndroidTrack> = slices.playbackState.value.originalQueue
    private fun queueIndexProvider(): Int = slices.playbackState.value.queueIndex
    private fun isPlayingProvider(): Boolean = slices.playbackState.value.isPlaying
    private fun shuffleEnabledProvider(): Boolean = slices.playbackState.value.shuffleEnabled
    private fun shuffledPlaylistIdsProvider(): Set<String> = slices.playbackState.value.shuffledPlaylistIds
    private fun activeQueuePlaylistIdProvider(): String? = playbackActionsPort.activeQueuePlaylistId
    private fun onUpdatePlaybackShuffleAndQueue(
        shuffleEnabled: Boolean,
        queue: List<AndroidTrack>?,
        originalQueue: List<AndroidTrack>?,
        queueIndex: Int?,
        shuffledPlaylistIds: Set<String>?,
    ) = playbackActionsPort.updateShuffleAndQueueFromLibrary(shuffleEnabled, queue, originalQueue, queueIndex, shuffledPlaylistIds)
    private fun onPlayTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>?,
        preserveOrder: Boolean,
        explicitQueueIndex: Int?,
        originalQueueOverride: List<AndroidTrack>?,
        startInVideoMode: Boolean,
    ) = playbackActionsPort.playTrack(track, queueList, preserveOrder, explicitQueueIndex, originalQueueOverride, startInVideoMode)
    private fun onToggleGlobalShuffle() = playbackActionsPort.toggleShuffle()
    private fun onStageCrossfadeNextIfEligible() = playbackActionsPort.stageCrossfadeNextIfEligible()
    private fun onSyncRemoteQueueIfConnected(queue: List<AndroidTrack>, queueIndex: Int, isPlaying: Boolean) =
        connectTelemetryPort.syncRemoteQueueIfConnected(queue, queueIndex, isPlaying)
    private fun onDownloadTrack(track: AndroidTrack) = downloadsPort.downloadTrack(track)
    private fun onDownloadCollection(tracks: List<AndroidTrack>, id: String) = downloadsPort.downloadCollection(tracks, id)
    private fun isCollectionSyncedProvider(id: String): Boolean = downloadsPort.isCollectionSynced(id)
    private fun onCollectionTracksAdded(collectionId: String, tracks: List<AndroidTrack>) =
        downloadsPort.onTracksAddedToCollection(collectionId, tracks)
    private fun onCollectionTrackRemoved(collectionId: String, trackId: String) =
        downloadsPort.onTrackRemovedFromCollection(collectionId, trackId)
    private fun onReconcileSyncedCollection(collectionId: String, tracks: List<AndroidTrack>) =
        downloadsPort.reconcileSyncedCollection(collectionId, tracks)
    private fun onAutoDownloadLikedTrack(track: AndroidTrack) =
        downloadsPort.downloadTrack(track, collectionId = SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)
    private fun onDetachLikedAutoDownload(trackId: String) = downloadsPort.detachLikedTrackAndPruneIfOrphaned(trackId)
    private fun onSyncLikedAutoDownloads(tracks: List<AndroidTrack>, pruneRemoved: Boolean) =
        downloadsPort.syncLikedMusicAutoDownloads(tracks, pruneRemoved)
    private fun onTriggerSmartOfflineSync(manual: Boolean) = downloadsPort.triggerSmartOfflineSync(manual)
    private fun onOpenMoodCategory(title: String, browseId: String, params: String) =
        searchExplorePort.openMoodCategory(title, browseId, params)
    private fun onClearMoodCategory() = searchExplorePort.clearMoodStateForOverlay()
    private fun onSearchFallback(query: String) = searchExplorePort.search(query)
    private fun onPrefetchTracks(tracks: List<AndroidTrack>, delayMs: Long) = playbackActionsPort.prefetchStreams(tracks, delayMs)
    private fun onCancelPrefetch() = playbackActionsPort.cancelPrefetch()
    private fun onFilterHomeShelvesDisliked(dislikedIds: Set<String>) = searchExplorePort.filterDislikedShelves(dislikedIds)
    private fun onRateLimitError(err: Throwable) = searchExplorePort.handleRateLimitIfNeeded(err)

    private val _libraryState = MutableStateFlow(LibraryUiState())
    val libraryState: StateFlow<LibraryUiState> = _libraryState.asStateFlow()

    private val _detailState = MutableStateFlow(CollectionDetailUiState())
    val detailState: StateFlow<CollectionDetailUiState> = _detailState.asStateFlow()

    private val _lastPlayedTracks = MutableStateFlow<List<AndroidTrack>>(emptyList())
    val lastPlayedTracks: StateFlow<List<AndroidTrack>> = _lastPlayedTracks.asStateFlow()

    private val artistPageCache = TimedBoundedCache<String, AndroidArtistPage>(
        maxEntries = MAX_ARTIST_PAGE_CACHE_ENTRIES,
        ttlMs = ARTIST_CACHE_TTL_MS,
    )
    internal val resolvedArtistCardCache = ConcurrentHashMap<String, AndroidHomeCard>()
    internal val inFlightArtistLookups = ConcurrentHashMap.newKeySet<String>()
    internal val pendingDownloadCollectionFetches = ConcurrentHashMap.newKeySet<String>()
    internal val jioToYtmIdCache = ConcurrentHashMap<String, String>()
    private val trackCollectionContext = ConcurrentHashMap<String, String>()
    internal val autoPlaylistTracksCache = ConcurrentHashMap<String, List<AndroidTrack>>()
    internal val collectionFetchedAtMs = ConcurrentHashMap<String, Long>()
    internal val albumBrowseIdCache = ConcurrentHashMap<String, String>()

    internal val pendingLikeOverrides = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    internal val pendingLikedTrackSnapshots = ConcurrentHashMap<String, AndroidTrack>()
    internal val pendingArtistSubscriptionOverrides = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    internal val pendingSavedPlaylistOverrides = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    @Volatile private var personalPlaylistsCache: List<AndroidPersonalPlaylist> = emptyList()
    @Volatile private var likedTracksCache: List<AndroidTrack> = emptyList()
    @Volatile private var latestLikedCoverUrl: String? = null

    fun currentLikedTracksSnapshot(): List<AndroidTrack> = likedTracksCache
    fun currentPersonalPlaylistsSnapshot(): List<AndroidPersonalPlaylist> = personalPlaylistsCache
    fun initSavedLikedCoverUrl(url: String?) {
        latestLikedCoverUrl = url?.takeIf { it.isNotBlank() }
    }
    private val artistCoalescer = InFlightCoalescer<String, AndroidArtistPage>()
    private val collectionCoalescer = InFlightCoalescer<String, List<AndroidTrack>>()

    private fun currentLangCode(): String =
        resolveEffectiveLanguageCode(preferences.state.value.appLanguage).trim().lowercase(Locale.ROOT).ifEmpty { "en" }

    private fun invalidatePlaylistCache(playlistId: String) {
        val store = HomeFeedSwrCache.storeOrNull() ?: return
        val providerKey = activeProviderKeyProvider()
        val langCode = currentLangCode()
        val rawId = playlistId.trim()
        val normId = normalizeCollectionId(rawId)
        val ids = buildSet {
            if (rawId.isNotBlank()) add(rawId)
            if (normId.isNotBlank()) add(normId)
            if (rawId.startsWith("PL")) add("VL$rawId")
            if (rawId.startsWith("VLPL")) add(rawId.removePrefix("VL"))
        }
        for (id in ids) {
            store.invalidate(PageCacheStore.buildKey(providerKey, true, langCode, PageCacheKind.PLAYLIST, id))
            store.invalidate(PageCacheStore.buildKey(providerKey, false, langCode, PageCacheKind.PLAYLIST, id))
        }
    }

    override fun clearArtistPageCache() {
        artistPageCache.clear()
        HomeFeedSwrCache.storeOrNull()?.invalidateKind(PageCacheKind.ARTIST)
    }
    override fun resolveTrackCollectionContext(trackId: String): String? = trackCollectionContext[trackId]
    override fun clearTrackCollectionContext(trackId: String) {
        trackCollectionContext.remove(trackId)
    }

    internal val playlistReorderEnqueueLock = Any()
    internal val playlistReorderChannel = Channel<PlaylistReorderOp>(Channel.UNLIMITED)
    internal var playlistReorderWorkerJob: Job? = null
    internal val playlistReorderGen = AtomicLong(0L)

    internal var artistJob: Job? = null
    internal var collectionJob: Job? = null
    internal var listeningHistoryJob: Job? = null
    internal var playlistMembershipJob: Job? = null
    internal var onLikedTracksLoaded: ((List<AndroidTrack>) -> Unit)? = null

    override fun setAddToPlaylistStatus(msg: String?) {
        _libraryState.update { it.copy(addToPlaylistStatus = msg, addToPlaylistStatusIsError = false) }
    }

    fun getAutoPlaylistTracks(playlistId: String): List<AndroidTrack> =
        autoPlaylistTracksCache[playlistId].orEmpty()

    override fun putAutoPlaylistTracks(playlistId: String, tracks: List<AndroidTrack>) {
        putBounded(autoPlaylistTracksCache, playlistId, tracks, MAX_AUTO_PLAYLIST_CACHE_ENTRIES)
    }

    fun getLocalPlaylistTracks(playlistId: String): List<AndroidTrack> =
        storage.getLocalPlaylistTracks(playlistId)

    fun isLikedMusicPlaylistId(id: String): Boolean = isAnyLikedCollectionId(id)

    private fun filterPinnedForActiveProvider(
        entries: List<PinnedCollectionEntry>,
        providerKey: String = activeProviderKeyProvider(),
    ): List<PinnedCollectionEntry> =
        entries.filter { belongsToActiveProviderOrPersonal(it.id, providerKey) }

    fun resolveTrackCoverUrl(track: AndroidTrack): String? =
        track.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: resolveYtmFallbackCoverUrl(
                trackId = track.id,
                personalOnlyMode = preferences.state.value.personalOnlyMode,
            )

    fun applyLatestLikedCover(playlists: List<AndroidPlaylist>): List<AndroidPlaylist> {
        val likedCover = latestLikedCoverUrl?.takeIf { it.isNotBlank() } ?: return playlists
        return playlists.map { pl ->
            if (isLikedMusicPlaylistId(pl.id)) pl.copy(thumbnailUrl = likedCover) else pl
        }
    }

    fun updateLatestLikedCover(coverUrl: String?, clearIfNull: Boolean = false) {
        val normalized = coverUrl?.takeIf { it.isNotBlank() }
        if (normalized != null) {
            latestLikedCoverUrl = normalized
            storage.prefs.edit().putString("last_liked_cover_url", normalized).apply()
        } else if (clearIfNull) {
            latestLikedCoverUrl = null
            storage.prefs.edit().remove("last_liked_cover_url").apply()
        } else {
            return
        }
        _libraryState.update { state ->
            val updatedPlaylists = state.playlists.map { pl ->
                if (isLikedMusicPlaylistId(pl.id)) pl.copy(thumbnailUrl = normalized) else pl
            }
            if (updatedPlaylists == state.playlists) state else state.copy(playlists = updatedPlaylists)
        }
        _detailState.update { detail ->
            val viewingLiked = detail.collectionBrowseId?.let { isLikedMusicPlaylistId(it) } == true
            if (viewingLiked && detail.collectionCoverUrl != normalized) {
                detail.copy(collectionCoverUrl = normalized)
            } else {
                detail
            }
        }
        if (normalized != null) {
            val likedId = likedCollectionIdForProvider(activeProviderKeyProvider())
            syncCollectionMetadataToSavedAndPinned(likedId, stringsProvider().likedSongs, null, normalized)
        }
    }

    fun computeOwnedPlaylistIds(
        remote: List<AndroidPlaylist>,
        savedExternalIds: Set<String>,
    ): Set<String> {
        val owned = LinkedHashSet<String>()
        remote.forEach { pl ->
            if (pl.isOwned) {
                val norm = normalizeCollectionId(pl.id)
                if (isRemoteEditablePlaylistFormat(norm) && norm !in savedExternalIds) {
                    owned.add(norm)
                }
            }
        }
        return owned
    }

    fun mergePlaylistsWithLocal(
        remote: List<AndroidPlaylist>,
        personalList: List<AndroidPersonalPlaylist> = personalPlaylistsCache,
        providerKeyOverride: String? = null,
    ): List<AndroidPlaylist> {
        val activeProviderKey = providerKeyOverride ?: activeProviderKeyProvider()
        val personalAsAndroid = personalList.map { p ->
            AndroidPlaylist(
                id = p.id,
                name = p.name,
                thumbnailUrl = p.tracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                isOwned = true,
            )
        }
        val local = storage.loadLocalPlaylistsAsAndroid()
        if (preferences.state.value.personalOnlyMode) {
            val combined = personalAsAndroid + local
            if (combined.isEmpty()) return emptyList()
            val seen = HashSet<String>(combined.size)
            return combined.filter { pl ->
                val key = normalizeCollectionId(pl.id).ifBlank { pl.id }
                seen.add(key)
            }
        }
        val filteredRemote = reconcileRemotePlaylistsWithOverrides(
            remotePlaylists = remote.filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) },
            pendingOverrides = pendingSavedPlaylistOverrides,
        )
        val pendingUnsaved = HashSet<String>()
        pendingSavedPlaylistOverrides.forEach { (id, entry) ->
            if (!entry.first) pendingUnsaved.add(id)
        }
        val decoratedRemote = applyLatestLikedCover(filteredRemote)
        val savedExternal = synchronized(storage.pinnedSavedLock) { storage.cachedSavedExternalPlaylists }
            .filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) }
            .filterNot { saved -> normalizeCollectionId(saved.id) in pendingUnsaved }
            .map { saved ->
                AndroidPlaylist(
                    id = saved.id,
                    name = saved.title,
                    thumbnailUrl = saved.coverUrl,
                    isOwned = false,
                )
            }
        val combined = decoratedRemote + savedExternal + personalAsAndroid + local
        if (combined.isEmpty()) return emptyList()
        val seen = HashSet<String>(combined.size)
        return combined.filter { pl ->
            val key = normalizeCollectionId(pl.id).ifBlank { pl.id }
            seen.add(key)
        }
    }

    fun initPinnedAndSavedFromPrefs(providerKeyOverride: String? = null) {
        val activeProviderKey = providerKeyOverride ?: activeProviderKeyProvider()
        val (pinned, saved) = synchronized(storage.pinnedSavedLock) {
            storage.cachedPinnedCollections = storage.loadPinnedCollectionsLocked()
            storage.cachedSavedExternalPlaylists = storage.loadSavedExternalPlaylistsLocked()
            storage.cachedPinnedCollections to storage.cachedSavedExternalPlaylists
        }
        val visiblePinned = filterPinnedForActiveProvider(pinned, activeProviderKey)
        val savedIds = saved
            .filter { belongsToActiveProviderOrPersonal(it.id, activeProviderKey) }
            .mapTo(HashSet()) { normalizeCollectionId(it.id) }
        _libraryState.update {
            it.copy(
                pinnedCollections = visiblePinned,
                savedExternalPlaylistIds = savedIds,
            )
        }
    }

    fun initDislikedTracksFromPrefs() {
        val loaded = synchronized(storage.dislikedTracksLock) {
            storage.loadDislikedTracksLocked()
        }
        val ids = loaded.mapTo(HashSet(loaded.size)) { it.id }
        _libraryState.update {
            it.copy(
                dislikedTracks = loaded,
                dislikedTrackIds = ids,
            )
        }
    }

    fun initSubscribedArtistsFromPrefs() {
        val loaded = storage.prefs
            .getStringSet(SonataViewModel.SUBSCRIBED_ARTISTS_PREFS_KEY, emptySet())
            .orEmpty()
            .map { canonicalArtistSubscriptionKey(it) }
            .filter { it.isNotBlank() }
            .toSet()
        _libraryState.update { it.copy(subscribedArtistIds = loaded) }
    }

    fun initLocalLikedIdsFromPrefs(signedIn: Boolean, personalOnlyMode: Boolean) {
        val persisted = synchronized(storage.localLikedLock) {
            storage.prefs.getStringSet(SonataViewModel.LOCAL_LIKED_IDS_PREFS_KEY, emptySet())
                .orEmpty()
                .map { it.trim() }
                .filter { it.isNotBlank() }
        }
        if (persisted.isEmpty()) return
        val restored = persisted.filterTo(HashSet(persisted.size)) { id ->
            when {
                personalOnlyMode -> isPersonalTrackId(id)
                signedIn -> !shouldSyncLikeToYtm(id, false) || id.startsWith("jiosaavn:", ignoreCase = true)
                else -> true
            }
        }
        if (restored.isEmpty()) return
        _libraryState.update { state ->
            val merged = state.likedTrackIds + restored
            if (merged == state.likedTrackIds) state else state.copy(likedTrackIds = merged)
        }
    }

    fun applyInitialBootstrapLibrary(
        personalList: List<AndroidPersonalPlaylist>,
        mergedCachedPlaylists: List<AndroidPlaylist>,
        ownedIds: Set<String>,
        savedHistory: List<AndroidTrack>,
        shelves: List<AndroidHomeShelf>,
    ) {
        personalPlaylistsCache = personalList
        _lastPlayedTracks.value = savedHistory
        val artists = buildRecentArtistCards(savedHistory, shelves)
        _libraryState.update {
            it.copy(
                personalPlaylists = personalList,
                playlists = if (it.playlists.isEmpty()) mergedCachedPlaylists else it.playlists,
                ownedPlaylistIds = if (it.ownedPlaylistIds.isEmpty()) ownedIds else it.ownedPlaylistIds,
                lastPlayedTracks = savedHistory,
                recentArtistCards = artists,
            )
        }
    }

    override fun applyFetchedRemotePlaylists(remotePlaylists: List<AndroidPlaylist>?) {
        if (remotePlaylists != null) {
            val reconciled = reconcileRemotePlaylistsWithOverrides(
                remotePlaylists = remotePlaylists,
                pendingOverrides = pendingSavedPlaylistOverrides,
            )
            val savedIds = _libraryState.value.savedExternalPlaylistIds
            val ownedIds = computeOwnedPlaylistIds(reconciled, savedIds)
            val merged = mergePlaylistsWithLocal(reconciled)
            _libraryState.update { it.copy(playlists = merged, ownedPlaylistIds = ownedIds) }
        } else {
            val localOnly = mergePlaylistsWithLocal(emptyList())
            _libraryState.update { it.copy(playlists = localOnly, ownedPlaylistIds = emptySet()) }
        }
    }

    override fun applyFetchedSavedAlbumsAndFollowedArtists(
        albums: List<AndroidHomeCard>,
        artists: List<AndroidHomeCard>,
    ) {
        if (preferences.state.value.personalOnlyMode) return
        val providerKey = activeProviderKeyProvider()
        val filteredAlbums = albums.filter { belongsToActiveProviderOrPersonal(it.id, providerKey) }
        val reconciled = reconcileRemoteFollowedArtists(artists, providerKey)
        val refreshedRecent = buildRecentArtistCards(_lastPlayedTracks.value, shelvesProvider())
        var nextPersistedSubs: Set<String>? = null
        _libraryState.update { state ->
            val staleProviderKeys = state.subscribedArtistIds.filterTo(HashSet()) { id ->
                isRemoteArtistId(id) &&
                    belongsToActiveProviderOrPersonal(id, providerKey) &&
                    id !in reconciled.followedKeys
            }
            val nextSubs = (state.subscribedArtistIds - staleProviderKeys + reconciled.followedKeys) - reconciled.pendingUnfollowed
            if (nextSubs != state.subscribedArtistIds) {
                nextPersistedSubs = nextSubs
            }
            state.copy(
                savedAlbums = filteredAlbums,
                followedArtists = reconciled.artists,
                subscribedArtistIds = nextSubs,
                recentArtistCards = refreshedRecent,
            )
        }
        nextPersistedSubs?.let(::persistSubscribedArtists)
    }

    private fun resolveProviderArtistSubscriptionState(
        canonicalKey: String,
        remoteIsSubscribed: Boolean,
        signedIn: Boolean,
    ): Boolean {
        prunePendingOverrides(pendingArtistSubscriptionOverrides)
        val pending = pendingArtistSubscriptionOverrides[canonicalKey]
        if (pending != null) return pending.first
        return if (signedIn && isRemoteArtistId(canonicalKey)) {
            remoteIsSubscribed
        } else {
            remoteIsSubscribed || canonicalKey in _libraryState.value.subscribedArtistIds
        }
    }

    private data class ReconciledFollowedArtists(
        val artists: List<AndroidHomeCard>,
        val followedKeys: Set<String>,
        val pendingUnfollowed: Set<String>,
    )

    private fun reconcileRemoteFollowedArtists(
        remoteArtists: List<AndroidHomeCard>,
        providerKey: String = activeProviderKeyProvider(),
    ): ReconciledFollowedArtists {
        prunePendingOverrides(pendingArtistSubscriptionOverrides)
        val pendingUnfollowed = HashSet<String>()
        val pendingFollowed = HashSet<String>()
        pendingArtistSubscriptionOverrides.forEach { (key, entry) ->
            if (entry.first) pendingFollowed.add(key) else pendingUnfollowed.add(key)
        }

        val filteredRemote = remoteArtists
            .filter { belongsToActiveProviderOrPersonal(it.id, providerKey) }
            .filterNot { card ->
                val canonical = canonicalArtistSubscriptionKey(card.id)
                canonical in pendingUnfollowed || card.id.trim() in pendingUnfollowed
            }

        val seenKeys = HashSet<String>(filteredRemote.size + pendingFollowed.size)
        val merged = ArrayList<AndroidHomeCard>(filteredRemote.size + pendingFollowed.size)

        // Keep optimistically followed artists until remote list reflects them
        val existingFollowed = _libraryState.value.followedArtists
        for (card in existingFollowed) {
            if (!belongsToActiveProviderOrPersonal(card.id, providerKey)) continue
            val canonical = canonicalArtistSubscriptionKey(card.id)
            if (canonical in pendingFollowed && canonical !in pendingUnfollowed) {
                val dedup = canonical.lowercase()
                if (dedup.isNotBlank() && seenKeys.add(dedup)) {
                    merged.add(card)
                }
            }
        }
        for (card in filteredRemote) {
            val canonical = canonicalArtistSubscriptionKey(card.id)
            val dedup = canonical.lowercase().ifBlank { card.title.trim().lowercase() }
            if (dedup.isNotBlank() && seenKeys.add(dedup)) {
                merged.add(card)
            }
        }

        merged.forEach { card ->
            val nameKey = card.title.trim().lowercase()
            if (nameKey.isNotBlank()) {
                putBounded(resolvedArtistCardCache, nameKey, card, MAX_ARTIST_CARD_CACHE_ENTRIES)
            }
        }
        val followedKeys = merged.mapNotNullTo(HashSet()) { card ->
            canonicalArtistSubscriptionKey(card.id).takeIf { it.isNotBlank() }
        }
        return ReconciledFollowedArtists(
            artists = merged,
            followedKeys = followedKeys,
            pendingUnfollowed = pendingUnfollowed,
        )
    }

    fun refreshFollowedArtists() {
        if (preferences.state.value.personalOnlyMode) return
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            runSuspendCatching { engine.fetchFollowedArtists() }
                .onSuccess { remoteArtists ->
                    val providerKey = activeProviderKeyProvider()
                    val reconciled = reconcileRemoteFollowedArtists(remoteArtists, providerKey)
                    val refreshedRecent = buildRecentArtistCards(_lastPlayedTracks.value, shelvesProvider())
                    var nextPersistedSubs: Set<String>? = null
                    _libraryState.update { state ->
                        val staleProviderKeys = state.subscribedArtistIds.filterTo(HashSet()) { id ->
                            isRemoteArtistId(id) &&
                                belongsToActiveProviderOrPersonal(id, providerKey) &&
                                id !in reconciled.followedKeys
                        }
                        val nextSubs = (state.subscribedArtistIds - staleProviderKeys + reconciled.followedKeys) - reconciled.pendingUnfollowed
                        if (nextSubs != state.subscribedArtistIds) {
                            nextPersistedSubs = nextSubs
                        }
                        state.copy(
                            followedArtists = reconciled.artists,
                            subscribedArtistIds = nextSubs,
                            recentArtistCards = refreshedRecent,
                        )
                    }
                    nextPersistedSubs?.let(::persistSubscribedArtists)
                }
                .onFailure { err ->
                    onRateLimitError(err)
                    Log.w("SonataLibrary", "Failed to refresh followed artists: ${err.message}")
                }
        }
    }

    override fun applyPersonalOnlyLibraryClear() {
        val personalOnlyHistory = _lastPlayedTracks.value.filter { isPersonalTrackId(it.id) }
        listeningHistoryJob?.cancel()
        artistJob?.cancel()
        _lastPlayedTracks.value = personalOnlyHistory
        val localOnly = mergePlaylistsWithLocal(emptyList())
        _libraryState.update {
            it.copy(
                lastPlayedTracks = personalOnlyHistory,
                recentArtistCards = emptyList(),
                playlists = localOnly,
                ownedPlaylistIds = emptySet(),
            )
        }
        _detailState.update { detail ->
            val id = detail.collectionBrowseId
            val keepCollection = id != null && (
                id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) ||
                    id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) ||
                    isSelfHostedId(id)
                )
            detail.copy(
                artistPage = null,
                artistLoading = false,
                collectionBrowseId = if (keepCollection) detail.collectionBrowseId else null,
                collectionTitle = if (keepCollection) detail.collectionTitle else null,
                collectionTracks = if (keepCollection) detail.collectionTracks else emptyList(),
            )
        }
    }

    override fun restoreHistoryOnPersonalOnlyDisabled() {
        val restored = storage.loadLocalLastPlayedHistory(signedInProvider(), activeProviderKeyProvider())
        _lastPlayedTracks.value = restored
        _libraryState.update { it.copy(lastPlayedTracks = restored) }
    }

    override fun restoreLocalLastPlayedHistory(signedIn: Boolean, providerKey: String) {
        val restored = storage.loadLocalLastPlayedHistory(signedIn, providerKey)
        _lastPlayedTracks.value = restored
        _libraryState.update { it.copy(lastPlayedTracks = restored) }
    }

    override fun resetRemotePlaylistsToLocalOnly() {
        val localOnly = mergePlaylistsWithLocal(emptyList())
        _libraryState.update {
            it.copy(playlists = localOnly, ownedPlaylistIds = emptySet())
        }
    }

    override fun reconcileAndApplyHomeLikedTracks(likedTracks: List<AndroidTrack>) {
        val reconciled = reconcileRemoteLikedTracks(likedTracks)
        updateLatestLikedCover(
            reconciled.firstNotNullOfOrNull { resolveTrackCoverUrl(it) },
        )
    }

    override fun refreshRecentArtistCardsForShelves(shelves: List<AndroidHomeShelf>) {
        val updatedArtists = buildRecentArtistCards(_lastPlayedTracks.value, shelves)
        _libraryState.update { it.copy(recentArtistCards = updatedArtists) }
    }

    fun syncCollectionMetadataToSavedAndPinned(
        id: String,
        title: String,
        subtitle: String?,
        coverUrl: String?,
    ) {
        val norm = normalizeCollectionId(id)
        if (norm.isBlank()) return
        val cleanTitle = title.trim()
        val cleanCover = coverUrl?.takeIf { it.isNotBlank() }
        val cleanSubtitle = subtitle?.trim()
        var pinnedUpdated: List<PinnedCollectionEntry>? = null
        var savedUpdated: List<SavedExternalPlaylist>? = null
        synchronized(storage.pinnedSavedLock) {
            val nextPinned = storage.cachedPinnedCollections.map { entry ->
                if (normalizeCollectionId(entry.id) == norm) {
                    entry.copy(
                        title = cleanTitle.ifBlank { entry.title },
                        subtitle = cleanSubtitle?.takeIf { it.isNotBlank() } ?: entry.subtitle,
                        coverUrl = cleanCover ?: entry.coverUrl,
                    )
                } else {
                    entry
                }
            }
            if (nextPinned != storage.cachedPinnedCollections) {
                storage.cachedPinnedCollections = nextPinned
                storage.savePinnedCollectionsLocked(nextPinned)
                pinnedUpdated = nextPinned
            }

            val nextSaved = storage.cachedSavedExternalPlaylists.map { entry ->
                if (normalizeCollectionId(entry.id) == norm) {
                    entry.copy(
                        title = cleanTitle.ifBlank { entry.title },
                        subtitle = cleanSubtitle?.takeIf { it.isNotBlank() } ?: entry.subtitle,
                        coverUrl = cleanCover ?: entry.coverUrl,
                    )
                } else {
                    entry
                }
            }
            if (nextSaved != storage.cachedSavedExternalPlaylists) {
                storage.cachedSavedExternalPlaylists = nextSaved
                storage.saveExternalPlaylistsLocked(nextSaved)
                savedUpdated = nextSaved
            }
        }
        if (pinnedUpdated != null || savedUpdated != null) {
            _libraryState.update { state ->
                val updatedPlaylists = if (savedUpdated != null) {
                    state.playlists.map { pl ->
                        if (normalizeCollectionId(pl.id) == norm) {
                            pl.copy(
                                name = cleanTitle.ifBlank { pl.name },
                                thumbnailUrl = cleanCover ?: pl.thumbnailUrl,
                            )
                        } else {
                            pl
                        }
                    }
                } else {
                    state.playlists
                }
                state.copy(
                    pinnedCollections = pinnedUpdated?.let(::filterPinnedForActiveProvider) ?: state.pinnedCollections,
                    playlists = updatedPlaylists,
                )
            }
        }
    }

    fun getCachedArtistPage(key: String): AndroidArtistPage? =
        key.trim().lowercase().takeIf { it.isNotBlank() }?.let { artistPageCache.get(it) }

    fun putCachedArtistPage(page: AndroidArtistPage, queryName: String = "") {
        putCachedArtistPageReturningChanged(page, queryName)
    }

    private fun putCachedArtistPageReturningChanged(page: AndroidArtistPage, queryName: String = ""): Boolean {
        if (page.id.isNotBlank()) {
            artistPageCache.put(page.id.trim().lowercase(), page)
        }
        if (page.name.isNotBlank()) {
            artistPageCache.put("name:${page.name.trim().lowercase()}", page)
        }
        if (queryName.isNotBlank()) {
            artistPageCache.put("name:${queryName.trim().lowercase()}", page)
        }
        val providerKey = activeProviderKeyProvider()
        val store = HomeFeedSwrCache.storeOrNull()
        var anyChanged = true
        if (store != null) {
            val signedIn = signedInProvider()
            val langCode = currentLangCode()
            val payload = PageCacheCodecs.encodeArtistPage(page)
            val ids = buildList {
                page.id.trim().lowercase().takeIf { it.isNotBlank() }?.let { add(it) }
                page.channelId?.trim()?.lowercase()?.takeIf { it.isNotBlank() }?.let { add(it) }
                page.name.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("name:$it") }
                queryName.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("name:$it") }
            }.distinct()
            if (ids.isNotEmpty()) {
                anyChanged = false
                for (id in ids) {
                    val key = PageCacheStore.buildKey(providerKey, signedIn, langCode, PageCacheKind.ARTIST, id)
                    if (store.put(key, PageCacheKind.ARTIST, providerKey, payload).changed) {
                        anyChanged = true
                    }
                }
            }
        } else {
            cacheDirProvider?.invoke()?.let { dir ->
                HomeFeedSwrCache.saveArtistPageSwr(dir, page, queryName, providerKey)
            }
        }
        val primaryKey = page.name.trim().lowercase()
        if (primaryKey.isNotBlank() && isRemoteArtistId(page.id)) {
            val card = AndroidHomeCard(
                kind = AndroidHomeCardKind.ARTIST,
                id = page.id,
                title = page.name,
                subtitle = page.monthlyListeners ?: page.subscribers ?: stringsProvider().artistDefault,
                thumbnailUrl = page.thumbnailUrl,
                track = null,
            )
            putBounded(resolvedArtistCardCache, primaryKey, card, MAX_ARTIST_CARD_CACHE_ENTRIES)
            queryName.trim().lowercase().takeIf { it.isNotBlank() }?.let { qKey ->
                if (!resolvedArtistCardCache.containsKey(qKey)) {
                    putBounded(resolvedArtistCardCache, qKey, card, MAX_ARTIST_CARD_CACHE_ENTRIES)
                }
            }
        }
        return anyChanged
    }

    private fun seedArtistCardsFromShelves(shelves: List<AndroidHomeShelf>) {
        shelves.asSequence()
            .flatMap { it.cards.asSequence() }
            .filter { it.kind == AndroidHomeCardKind.ARTIST && it.title.isNotBlank() }
            .forEach { card ->
                val key = card.title.trim().lowercase()
                val existing = resolvedArtistCardCache[key]
                if (existing == null || (!existing.id.startsWith("UC") && card.id.startsWith("UC"))) {
                    putBounded(resolvedArtistCardCache, key, card, MAX_ARTIST_CARD_CACHE_ENTRIES)
                }
            }
    }

    fun buildRecentArtistCards(
        historyTracks: List<AndroidTrack>,
        shelves: List<AndroidHomeShelf>,
    ): List<AndroidHomeCard> {
        seedArtistCardsFromShelves(shelves)
        val merged = linkedMapOf<String, AndroidHomeCard>()
        for (track in historyTracks) {
            val primary = SonataViewModel.extractPrimaryArtistName(track.artist)
            val key = primary.lowercase()
            if (key.isBlank() || merged.containsKey(key)) continue
            val cached = resolvedArtistCardCache[key]
            merged[key] = if (cached != null) {
                if (cached.thumbnailUrl.isNullOrBlank() && !track.thumbnailUrl.isNullOrBlank()) {
                    cached.copy(thumbnailUrl = track.thumbnailUrl)
                } else {
                    cached
                }
            } else {
                AndroidHomeCard(
                    kind = AndroidHomeCardKind.ARTIST,
                    id = "",
                    title = primary,
                    subtitle = stringsProvider().recentlyPlayedSubtitle,
                    thumbnailUrl = track.thumbnailUrl,
                    track = null,
                )
            }
        }
        shelves.asSequence()
            .flatMap { it.cards.asSequence() }
            .filter { it.kind == AndroidHomeCardKind.ARTIST && it.title.isNotBlank() }
            .forEach { card ->
                val key = card.title.trim().lowercase()
                if (!merged.containsKey(key)) {
                    merged[key] = card
                }
            }
        return merged.values.take(16)
    }

    private fun ensureArtistCardEnriched(rawArtist: String) {
        if (preferences.state.value.personalOnlyMode) return
        val primary = SonataViewModel.extractPrimaryArtistName(rawArtist)
        val key = primary.lowercase()
        if (key.isBlank()) return
        val existing = resolvedArtistCardCache[key]
        if (existing != null && existing.id.startsWith("UC") && !existing.thumbnailUrl.isNullOrBlank()) {
            return
        }
        if (!inFlightArtistLookups.add(key)) return
        scope.launch(ioDispatcher) {
            try {
                val engine = catalogAuthProvider() ?: return@launch
                val page = getCachedArtistPage("name:$key")
                    ?: runSuspendCatching { engine.fetchArtistByName(primary) }.getOrNull()
                        ?.also { putCachedArtistPage(it, primary) }
                if (page != null && page.id.startsWith("UC")) {
                    val refreshed = buildRecentArtistCards(_lastPlayedTracks.value, shelvesProvider())
                    _libraryState.update { it.copy(recentArtistCards = refreshed) }
                }
            } finally {
                inFlightArtistLookups.remove(key)
            }
        }
    }

    override fun recordLastPlayed(track: AndroidTrack) {
        if (track.id.isBlank() || track.title.isBlank()) return
        val signedIn = signedInProvider()
        val trackKey = SonataViewModel.canonicalTrackKey(track)
        val merged = synchronized(storage.historyLock) {
            val dismissed = storage.parseDismissedEntries(
                storage.historyPrefs.getString(SonataViewModel.DISMISSED_LAST_PLAYED_KEY, null),
            )
            val remainingDismissed = dismissed.filterNot {
                it.id == track.id || (trackKey.isNotBlank() && it.canonicalKey == trackKey)
            }
            if (remainingDismissed.size != dismissed.size) {
                storage.historyPrefs.edit()
                    .putString(SonataViewModel.DISMISSED_LAST_PLAYED_KEY, storage.encodeDismissedEntries(remainingDismissed))
                    .apply()
            }
            val providerKey = activeProviderKeyProvider()
            val currentLocal = storage.loadLocalLastPlayedHistory(signedIn, providerKey)
            val updatedLocal = SonataViewModel.deduplicateTracks(
                listOf(track) + currentLocal.filterNot {
                    it.id == track.id || SonataViewModel.canonicalTrackKey(it) == trackKey
                },
            ).take(SonataViewModel.MAX_LAST_PLAYED_HISTORY)
            storage.saveLocalLastPlayedHistory(updatedLocal, signedIn, providerKey)
            SonataViewModel.deduplicateTracks(
                updatedLocal + _lastPlayedTracks.value.filterNot { existing ->
                    existing.id == track.id ||
                        SonataViewModel.canonicalTrackKey(existing) == trackKey ||
                        updatedLocal.any { it.id == existing.id || SonataViewModel.canonicalTrackKey(it) == SonataViewModel.canonicalTrackKey(existing) }
                },
            ).take(SonataViewModel.MAX_LAST_PLAYED_HISTORY)
        }
        _lastPlayedTracks.value = merged
        val updatedArtists = buildRecentArtistCards(merged, shelvesProvider())
        _libraryState.update { it.copy(lastPlayedTracks = merged, recentArtistCards = updatedArtists) }
        ensureArtistCardEnriched(track.artist)
    }

    fun removeFromLastPlayed(track: AndroidTrack) {
        if (track.id.isBlank()) return
        val signedIn = signedInProvider()
        val trackKey = SonataViewModel.canonicalTrackKey(track)
        val updated = synchronized(storage.historyLock) {
            val currentDismissed = storage.parseDismissedEntries(
                storage.historyPrefs.getString(SonataViewModel.DISMISSED_LAST_PLAYED_KEY, null),
            )
            val nextDismissed = (
                currentDismissed.filterNot {
                    it.id == track.id || (trackKey.isNotBlank() && it.canonicalKey == trackKey)
                } + DismissedHistoryEntry(id = track.id, canonicalKey = trackKey)
                ).takeLast(SonataViewModel.MAX_DISMISSED_LAST_PLAYED)
            storage.historyPrefs.edit()
                .putString(SonataViewModel.DISMISSED_LAST_PLAYED_KEY, storage.encodeDismissedEntries(nextDismissed))
                .apply()

            val providerKey = activeProviderKeyProvider()
            val currentLocal = storage.loadLocalLastPlayedHistory(signedIn, providerKey)
            val nextLocal = currentLocal.filterNot {
                it.id == track.id || SonataViewModel.canonicalTrackKey(it) == trackKey
            }
            storage.saveLocalLastPlayedHistory(nextLocal, signedIn, providerKey)
            _lastPlayedTracks.value.filterNot {
                it.id == track.id || SonataViewModel.canonicalTrackKey(it) == trackKey
            }
        }
        _lastPlayedTracks.value = updated
        val updatedArtists = buildRecentArtistCards(updated, shelvesProvider())
        _libraryState.update { it.copy(lastPlayedTracks = updated, recentArtistCards = updatedArtists) }

        if (signedIn && !preferences.state.value.personalOnlyMode && !isPersonalTrackId(track.id)) {
            scope.launch(ioDispatcher) {
                val engine = catalogAuthProvider() ?: return@launch
                runSuspendCatching { engine.removeFromListeningHistory(track.id) }
                    .onFailure { err ->
                        onRateLimitError(err)
                        Log.w("SonataLibrary", "Failed to remove track from YTM listening history: ${err.message}")
                    }
            }
        }
    }

    override fun mergeYtmListeningHistory(ytmHistory: List<AndroidTrack>) {
        if (ytmHistory.isEmpty()) return
        val activeProviderKey = activeProviderKeyProvider()
        if (preferences.state.value.personalOnlyMode || !signedInProvider()) return
        if (activeProviderKey != "ytm" && activeProviderKey != "deezer") return
        val merged = synchronized(storage.historyLock) {
            val dismissedEntries = storage.parseDismissedEntries(
                storage.historyPrefs.getString(SonataViewModel.DISMISSED_LAST_PLAYED_KEY, null),
            )
            val dismissedPairs = dismissedEntries.mapTo(HashSet()) { it.id to it.canonicalKey }
            val dismissedIds = dismissedEntries.mapNotNullTo(HashSet()) { it.id.takeIf(String::isNotBlank) }
            val dismissedKeys = dismissedEntries.mapNotNullTo(HashSet()) { it.canonicalKey.takeIf(String::isNotBlank) }

            val filteredRemote = ytmHistory.filterNot {
                isDismissedHistoryTrack(it, dismissedPairs, dismissedIds, dismissedKeys)
            }
            val accountLocal = storage.loadLocalLastPlayedHistory(signedIn = true, providerKey = activeProviderKey).filterNot {
                isDismissedHistoryTrack(it, dismissedPairs, dismissedIds, dismissedKeys)
            }
            val combined = SonataViewModel.deduplicateTracks(filteredRemote + accountLocal)
                .take(SonataViewModel.MAX_LAST_PLAYED_HISTORY)
            storage.saveLocalLastPlayedHistory(combined, signedIn = true, providerKey = activeProviderKey)
            combined
        }
        _lastPlayedTracks.value = merged
        val updatedArtists = buildRecentArtistCards(merged, shelvesProvider())
        _libraryState.update { it.copy(lastPlayedTracks = merged, recentArtistCards = updatedArtists) }
    }

    override fun refreshListeningHistory() {
        if (preferences.state.value.personalOnlyMode) return
        if (listeningHistoryJob?.isActive == true) return
        listeningHistoryJob = scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            runSuspendCatching { engine.fetchListeningHistory() }
                .onSuccess { history -> mergeYtmListeningHistory(history) }
                .onFailure { err ->
                    onRateLimitError(err)
                    Log.w("SonataLibrary", "Listening history refresh failed: ${err.message}")
                }
        }
    }

    override suspend fun resolveYtmVideoIdForTrack(
        catalogAuth: CatalogAuthGateway,
        track: AndroidTrack,
    ): String? {
        if (preferences.state.value.personalOnlyMode) return null
        val rawId = track.id.trim()
        if (rawId.isBlank() ||
            isTidalTrackId(rawId) ||
            isQobuzTrackId(rawId) ||
            isDeezerTrackId(rawId) ||
            isExtensionTrackId(rawId) ||
            isLocalTrackId(rawId) ||
            isSelfHostedId(rawId) ||
            isPersonalTrackId(rawId) ||
            rawId.startsWith("personal:", ignoreCase = true) ||
            rawId.startsWith("spotify:", ignoreCase = true)
        ) {
            return null
        }
        if (!rawId.startsWith("jiosaavn:", ignoreCase = true)) {
            return rawId.takeIf(::isYtmNativeTrackId)
        }
        jioToYtmIdCache[rawId]?.let { return it }

        val query = listOf(track.title.trim(), track.artist.trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (query.isBlank()) return null

        val match = runSuspendCatching { catalogAuth.searchSongs(query) }
            .getOrNull()
            ?.firstOrNull { cand ->
                cand.id.isNotBlank() &&
                    !cand.id.startsWith("jiosaavn:", ignoreCase = true) &&
                    !cand.id.startsWith("personal:", ignoreCase = true) &&
                    !isPersonalTrackId(cand.id)
            }
            ?.id
            ?.takeIf { it.isNotBlank() }

        if (match != null) {
            putBounded(jioToYtmIdCache, rawId, match, MAX_JIO_TO_YTM_CACHE_ENTRIES)
        }
        return match
    }

    private suspend fun resolvePlaylistTrackIds(
        engine: CatalogAuthGateway,
        tracks: List<AndroidTrack>,
    ): List<String> {
        val provider = activeProviderKeyProvider()
        return tracks.map { track ->
            val id = if (provider == "ytm") {
                resolveYtmVideoIdForTrack(engine, track)?.takeIf(::isYtmNativeTrackId)
            } else {
                nativePlaylistTrackId(provider, track.id)
            }
            // Reject the whole selection before writing. The UI must not report skipped tracks as added.
            id ?: return emptyList()
        }.distinct()
    }

    private fun persistLocalLikedIdChange(trackId: String, nowLiked: Boolean) {
        val cleanId = trackId.trim()
        if (cleanId.isBlank()) return
        val shouldStoreWhenLiked = !signedInProvider() ||
            !shouldSyncLikeToYtm(cleanId, preferences.state.value.personalOnlyMode) ||
            cleanId.startsWith("jiosaavn:", ignoreCase = true)
        synchronized(storage.localLikedLock) {
            val current = storage.prefs.getStringSet(SonataViewModel.LOCAL_LIKED_IDS_PREFS_KEY, emptySet())
                .orEmpty()
                .toMutableSet()
            val changed = if (nowLiked) {
                if (shouldStoreWhenLiked) current.add(cleanId) else false
            } else {
                current.remove(cleanId)
            }
            if (changed) {
                storage.prefs.edit().putStringSet(SonataViewModel.LOCAL_LIKED_IDS_PREFS_KEY, HashSet(current)).apply()
            }
        }
    }

    fun reconcileRemoteLikedTracks(rawLikedTracks: List<AndroidTrack>): List<AndroidTrack> {
        val reconciled = reconcileLikedTracksState(
            rawLikedTracks = rawLikedTracks,
            currentLikedIds = _libraryState.value.likedTrackIds,
            existingLikedTracksCache = likedTracksCache,
            pendingOverrides = pendingLikeOverrides,
            pendingSnapshots = pendingLikedTrackSnapshots,
            jioToYtmIdMap = jioToYtmIdCache,
            personalOnlyMode = preferences.state.value.personalOnlyMode,
        )
        likedTracksCache = reconciled.tracks
        val activeLikedId = likedCollectionIdForProvider(activeProviderKeyProvider())
        putAutoPlaylistTracks(activeLikedId, reconciled.tracks)
        if (activeLikedId == "VLLM") {
            putAutoPlaylistTracks("LM", reconciled.tracks)
        }
        _libraryState.update { state ->
            if (reconciled.likedTrackIds == state.likedTrackIds) state
            else state.copy(likedTrackIds = reconciled.likedTrackIds)
        }
        if (preferences.state.value.autoDownloadLiked) {
            onSyncLikedAutoDownloads(reconciled.tracks, true)
        }
        if (reconciled.tracks.isNotEmpty()) {
            onLikedTracksLoaded?.invoke(reconciled.tracks)
        }
        return reconciled.tracks
    }

    override fun toggleStarTrack(trackId: String) {
        val nowLiked = trackId !in _libraryState.value.likedTrackIds
        val nowMs = System.currentTimeMillis()
        putBounded(pendingLikeOverrides, trackId, nowLiked to nowMs, MAX_PENDING_OVERRIDE_ENTRIES)
        jioToYtmIdCache[trackId]?.let { mappedYtmId ->
            putBounded(pendingLikeOverrides, mappedYtmId, nowLiked to nowMs, MAX_PENDING_OVERRIDE_ENTRIES)
        }
        if (!nowLiked) {
            jioToYtmIdCache.forEach { (jioId, ytmId) ->
                if (ytmId == trackId) {
                    putBounded(pendingLikeOverrides, jioId, false to nowMs, MAX_PENDING_OVERRIDE_ENTRIES)
                    pendingLikedTrackSnapshots.remove(jioId)
                }
            }
        }
        val lib = _libraryState.value
        val detail = _detailState.value
        val snapshotTrack = listOfNotNull(activeTrackProvider()).firstOrNull { it.id == trackId }
            ?: queueProvider().firstOrNull { it.id == trackId }
            ?: detail.collectionTracks.firstOrNull { it.id == trackId }
            ?: searchTracksProvider().firstOrNull { it.id == trackId }
            ?: lib.lastPlayedTracks.firstOrNull { it.id == trackId }
            ?: (shelvesProvider() + exploreShelvesProvider() + radioMixShelvesProvider() + moodCategoryShelvesProvider())
                .asSequence()
                .flatMap { shelf -> shelf.tracks.asSequence() + shelf.cards.asSequence().mapNotNull { it.track } }
                .firstOrNull { it.id == trackId }
        if (nowLiked && snapshotTrack != null) {
            putBounded(pendingLikedTrackSnapshots, trackId, snapshotTrack, MAX_PENDING_OVERRIDE_ENTRIES)
        } else if (!nowLiked) {
            pendingLikedTrackSnapshots.remove(trackId)
        }
        val updatedLikedCache = if (nowLiked) {
            if (snapshotTrack != null && likedTracksCache.none { it.id == trackId }) {
                listOf(snapshotTrack) + likedTracksCache
            } else {
                likedTracksCache
            }
        } else {
            likedTracksCache.filterNot { it.id == trackId }
        }
        likedTracksCache = updatedLikedCache
        val activeLikedId = likedCollectionIdForProvider(activeProviderKeyProvider())
        putAutoPlaylistTracks(activeLikedId, updatedLikedCache)
        if (activeLikedId == "VLLM") {
            putAutoPlaylistTracks("LM", updatedLikedCache)
        }

        var removedFromDisliked = false
        _libraryState.update { state ->
            val updated = if (nowLiked) {
                state.likedTrackIds + trackId
            } else {
                val mappedJioIds = jioToYtmIdCache.entries
                    .filter { it.value == trackId }
                    .map { it.key }
                state.likedTrackIds - trackId - mappedJioIds.toSet()
            }
            if (nowLiked && trackId in state.dislikedTrackIds) {
                removedFromDisliked = true
                val nextDisliked = state.dislikedTracks.filterNot { it.id == trackId }
                state.copy(
                    likedTrackIds = updated,
                    dislikedTrackIds = state.dislikedTrackIds - trackId,
                    dislikedTracks = nextDisliked,
                )
            } else {
                state.copy(likedTrackIds = updated)
            }
        }
        _detailState.update { d ->
            val viewingLiked = d.collectionBrowseId?.let { isLikedMusicPlaylistId(it) } == true
            val nextCollectionTracks = when {
                nowLiked && removedFromDisliked && d.collectionBrowseId == SonataViewModel.DISLIKED_PLAYLIST_ID ->
                    d.collectionTracks.filterNot { it.id == trackId }
                !nowLiked && viewingLiked ->
                    d.collectionTracks.filterNot { it.id == trackId }
                nowLiked && viewingLiked && snapshotTrack != null && d.collectionTracks.none { it.id == trackId } ->
                    listOf(snapshotTrack) + d.collectionTracks
                else -> d.collectionTracks
            }
            if (nextCollectionTracks == d.collectionTracks) d else d.copy(collectionTracks = nextCollectionTracks)
        }
        scope.launch(ioDispatcher) {
            persistLocalLikedIdChange(trackId, nowLiked)
        }
        if (removedFromDisliked) {
            val updatedDisliked = _libraryState.value.dislikedTracks
            scope.launch(ioDispatcher) {
                synchronized(storage.dislikedTracksLock) {
                    storage.saveDislikedTracksLocked(updatedDisliked)
                }
            }
        }
        if (nowLiked) {
            val likedCover = snapshotTrack?.let { resolveTrackCoverUrl(it) }
                ?: resolveYtmFallbackCoverUrl(
                    trackId = trackId,
                    personalOnlyMode = preferences.state.value.personalOnlyMode,
                )
            updateLatestLikedCover(likedCover)
        }
        if (nowLiked &&
            preferences.state.value.autoDownloadLiked &&
            snapshotTrack != null &&
            !isLocalTrackId(snapshotTrack.id)
        ) {
            onAutoDownloadLikedTrack(snapshotTrack)
        } else if (!nowLiked) {
            onDetachLikedAutoDownload(trackId)
            jioToYtmIdCache[trackId]?.let { onDetachLikedAutoDownload(it) }
            jioToYtmIdCache.forEach { (jioId, ytmId) ->
                if (ytmId == trackId) onDetachLikedAutoDownload(jioId)
            }
        }
        val activeProviderKey = activeProviderKeyProvider()
        val isNativeProviderLike = !preferences.state.value.personalOnlyMode && (
            (activeProviderKey == "tidal" && isTidalTrackId(trackId)) ||
                (activeProviderKey == "qobuz" && isQobuzTrackId(trackId)) ||
                (activeProviderKey == "deezer" && isDeezerTrackId(trackId))
            )
        val canSyncYtmLike = shouldSyncLikeToYtm(trackId, preferences.state.value.personalOnlyMode, activeProviderKey)
        if (isNativeProviderLike) {
            scope.launch(ioDispatcher) {
                if (preferences.state.value.personalOnlyMode) return@launch
                val engine = catalogAuthProvider() ?: return@launch
                if (runCatching { engine.isSignedIn() }.getOrDefault(false)) {
                    runSuspendCatching { engine.setLikeStatus(trackId, nowLiked) }
                        .onSuccess {
                            if (!nowLiked) {
                                val likedCollectionId = when (activeProviderKey) {
                                    "tidal" -> "tidal:liked"
                                    "deezer" -> "deezer:liked"
                                    else -> "qobuz:liked"
                                }
                                runSuspendCatching { engine.fetchCollectionTracks(likedCollectionId) }
                                    .onSuccess { likedTracks ->
                                        val reconciled = reconcileRemoteLikedTracks(likedTracks)
                                        val nextCover = reconciled.firstNotNullOfOrNull { resolveTrackCoverUrl(it) }
                                        updateLatestLikedCover(nextCover, clearIfNull = reconciled.isEmpty())
                                    }
                            }
                        }
                        .onFailure { err ->
                            Log.w("SonataLibrary", "Provider like status sync failed for '$trackId': ${err.message}")
                        }
                }
            }
        } else if (canSyncYtmLike) {
            scope.launch(ioDispatcher) {
                if (preferences.state.value.personalOnlyMode) return@launch
                val engine = catalogAuthProvider() ?: return@launch
                if (runCatching { engine.isSignedIn() }.getOrDefault(false)) {
                    val ytmId: String = (if (snapshotTrack != null) {
                        resolveYtmVideoIdForTrack(engine, snapshotTrack)
                    } else if (
                        !trackId.startsWith("jiosaavn:", ignoreCase = true) &&
                        !isPersonalTrackId(trackId) &&
                        !isSelfHostedId(trackId) &&
                        !isLocalTrackId(trackId) &&
                        !trackId.startsWith("personal:", ignoreCase = true)
                    ) {
                        trackId
                    } else {
                        null
                    }) ?: return@launch
                    if (ytmId != trackId) {
                        putBounded(pendingLikeOverrides, ytmId, nowLiked to System.currentTimeMillis(), MAX_PENDING_OVERRIDE_ENTRIES)
                        if (nowLiked && snapshotTrack != null) {
                            putBounded(pendingLikedTrackSnapshots, ytmId, snapshotTrack.copy(id = ytmId), MAX_PENDING_OVERRIDE_ENTRIES)
                        } else if (!nowLiked) {
                            pendingLikedTrackSnapshots.remove(ytmId)
                            onDetachLikedAutoDownload(ytmId)
                        }
                    }
                    runSuspendCatching { engine.setLikeStatus(ytmId, nowLiked) }
                        .onSuccess {
                            if (!nowLiked) {
                                runSuspendCatching { engine.fetchCollectionTracks("VLLM") }
                                    .onSuccess { likedTracks ->
                                        val reconciled = reconcileRemoteLikedTracks(likedTracks)
                                        val nextCover = reconciled.firstNotNullOfOrNull { resolveTrackCoverUrl(it) }
                                        updateLatestLikedCover(nextCover, clearIfNull = reconciled.isEmpty())
                                    }
                            }
                        }
                        .onFailure { err ->
                            Log.w("SonataLibrary", "Like status sync failed for '$ytmId': ${err.message}")
                        }
                }
            }
        }
    }

    private fun updateCachedArtistSubscription(
        canonicalKey: String,
        artistName: String,
        isSubscribed: Boolean,
    ) {
        val keysToCheck = buildSet {
            if (canonicalKey.isNotBlank()) add(canonicalKey.lowercase())
            if (artistName.isNotBlank()) add("name:${artistName.trim().lowercase()}")
        }
        artistPageCache.updateValuesInPlace { k, page ->
            val entryKey = canonicalArtistSubscriptionKey(page.id, page.channelId)
            if (k in keysToCheck || entryKey.equals(canonicalKey, ignoreCase = true)) {
                page.copy(isSubscribed = isSubscribed)
            } else {
                null
            }
        }
        HomeFeedSwrCache.storeOrNull()?.let { store ->
            val providerKey = activeProviderKeyProvider()
            val signedIn = signedInProvider()
            val langCode = currentLangCode()
            for (id in keysToCheck) {
                val key = PageCacheStore.buildKey(providerKey, signedIn, langCode, PageCacheKind.ARTIST, id)
                val existing = store.get(key, PageCacheKind.ARTIST)?.let { PageCacheCodecs.decodeArtistPage(it.payload) }
                if (existing != null) {
                    store.put(
                        key,
                        PageCacheKind.ARTIST,
                        providerKey,
                        PageCacheCodecs.encodeArtistPage(existing.copy(isSubscribed = isSubscribed)),
                    )
                }
            }
        }
    }

    fun toggleArtistSubscription(
        artistId: String,
        channelId: String? = null,
        artistName: String = "",
        thumbnailUrl: String? = null,
        subtitle: String? = null,
    ) {
        val key = canonicalArtistSubscriptionKey(artistId, channelId)
        if (key.isBlank()) return
        val s = stringsProvider()
        val currentState = _libraryState.value
        val currentSubs = currentState.subscribedArtistIds
        val currentFollowed = currentState.followedArtists
        val activePage = _detailState.value.artistPage
        val activeMatches = activePage != null &&
            canonicalArtistSubscriptionKey(activePage.id, activePage.channelId)
                .equals(key, ignoreCase = true)
        val existingFollowedCard = currentFollowed.firstOrNull { card ->
            canonicalArtistSubscriptionKey(card.id).equals(key, ignoreCase = true) ||
                card.id.equals(artistId.trim(), ignoreCase = true)
        }
        val currentlySubscribed = (activeMatches && activePage?.isSubscribed == true) ||
            key in currentSubs ||
            existingFollowedCard != null
        val nowSubscribed = !currentlySubscribed
        putBounded(pendingArtistSubscriptionOverrides, key, nowSubscribed to System.currentTimeMillis(), MAX_PENDING_OVERRIDE_ENTRIES)

        val displayName = artistName.trim()
            .ifBlank { existingFollowedCard?.title.orEmpty() }
            .ifBlank { activePage?.name.orEmpty() }
            .ifBlank { s.artistDefault }
        val cachedCard = resolvedArtistCardCache[displayName.lowercase()]
        val resolvedThumb = thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: existingFollowedCard?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: activePage?.takeIf { activeMatches }?.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: cachedCard?.thumbnailUrl
        val resolvedSubtitle = subtitle?.takeIf { it.isNotBlank() }
            ?: existingFollowedCard?.subtitle?.takeIf { it.isNotBlank() }
            ?: activePage?.takeIf { activeMatches }?.let { it.monthlyListeners ?: it.subscribers ?: it.subtitle }?.takeIf { it.isNotBlank() }
            ?: cachedCard?.subtitle?.takeIf { it.isNotBlank() }
            ?: s.artistDefault

        val optimisticCard = existingFollowedCard ?: AndroidHomeCard(
            kind = AndroidHomeCardKind.ARTIST,
            id = key,
            title = displayName,
            subtitle = resolvedSubtitle,
            thumbnailUrl = resolvedThumb,
            track = null,
        )

        val nextSet = if (nowSubscribed) currentSubs + key else currentSubs - key
        val nextFollowed = if (nowSubscribed) {
            listOf(optimisticCard) + currentFollowed
        } else {
            currentFollowed.filterNot { card ->
                canonicalArtistSubscriptionKey(card.id).equals(key, ignoreCase = true) ||
                    card.id.equals(artistId.trim(), ignoreCase = true)
            }
        }

        _libraryState.update {
            it.copy(
                subscribedArtistIds = nextSet,
                followedArtists = nextFollowed,
            )
        }
        _detailState.update { detail ->
            val updatedPage = detail.artistPage?.let { page ->
                val pageKey = canonicalArtistSubscriptionKey(page.id, page.channelId)
                if (pageKey.equals(key, ignoreCase = true)) {
                    page.copy(
                        channelId = page.channelId ?: key.takeIf { it.startsWith("UC") },
                        isSubscribed = nowSubscribed,
                    )
                } else {
                    page
                }
            }
            if (updatedPage == detail.artistPage) detail else detail.copy(artistPage = updatedPage)
        }
        val statusText = if (nowSubscribed) s.followedArtistStatus(displayName) else s.unfollowedArtistStatus(displayName)
        statusMessageFlow.value = statusText
        updateCachedArtistSubscription(key, displayName, nowSubscribed)
        persistSubscribedArtists(nextSet)

        scope.launch(ioDispatcher) {
            if (preferences.state.value.personalOnlyMode) return@launch
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            val resolvedChannelId = when {
                isRemoteArtistId(key) -> key
                displayName.isNotBlank() -> runSuspendCatching { engine.resolveArtistBrowseId(displayName) }
                    .getOrNull()
                    ?.let { canonicalArtistSubscriptionKey(it) }
                    ?.takeIf(::isRemoteArtistId)
                else -> null
            } ?: return@launch
            if (resolvedChannelId != key) {
                putBounded(
                    pendingArtistSubscriptionOverrides,
                    resolvedChannelId,
                    nowSubscribed to System.currentTimeMillis(),
                    MAX_PENDING_OVERRIDE_ENTRIES,
                )
            }
            runSuspendCatching { engine.setArtistSubscription(resolvedChannelId, nowSubscribed) }
                .onSuccess {
                    if (resolvedChannelId != key) {
                        var persisted: Set<String>? = null
                        _libraryState.update { state ->
                            val syncedSet = if (nowSubscribed) {
                                state.subscribedArtistIds + resolvedChannelId
                            } else {
                                state.subscribedArtistIds - resolvedChannelId
                            }
                            persisted = syncedSet
                            val syncedFollowed = if (nowSubscribed) {
                                state.followedArtists.map { card ->
                                    if (canonicalArtistSubscriptionKey(card.id).equals(key, ignoreCase = true)) {
                                        card.copy(id = resolvedChannelId)
                                    } else {
                                        card
                                    }
                                }
                            } else {
                                state.followedArtists.filterNot { card ->
                                    canonicalArtistSubscriptionKey(card.id).equals(resolvedChannelId, ignoreCase = true)
                                }
                            }
                            state.copy(
                                subscribedArtistIds = syncedSet,
                                followedArtists = syncedFollowed,
                            )
                        }
                        persisted?.let(::persistSubscribedArtists)
                    }
                }
                .onFailure { err ->
                    pendingArtistSubscriptionOverrides.remove(key)
                    if (resolvedChannelId != key) {
                        pendingArtistSubscriptionOverrides.remove(resolvedChannelId)
                    }
                    var revertedSubs: Set<String>? = null
                    _libraryState.update { state ->
                        val restoredSubs = if (currentlySubscribed) {
                            state.subscribedArtistIds + key
                        } else {
                            state.subscribedArtistIds - key - resolvedChannelId
                        }
                        revertedSubs = restoredSubs
                        val restoredFollowed = if (currentlySubscribed) {
                            val alreadyPresent = state.followedArtists.any { card ->
                                canonicalArtistSubscriptionKey(card.id).equals(key, ignoreCase = true)
                            }
                            if (alreadyPresent) state.followedArtists else listOf(optimisticCard) + state.followedArtists
                        } else {
                            state.followedArtists.filterNot { card ->
                                canonicalArtistSubscriptionKey(card.id).equals(key, ignoreCase = true) ||
                                    canonicalArtistSubscriptionKey(card.id).equals(resolvedChannelId, ignoreCase = true)
                            }
                        }
                        state.copy(
                            subscribedArtistIds = restoredSubs,
                            followedArtists = restoredFollowed,
                            addToPlaylistStatus = s.artistFollowUpdateFailed,
                        )
                    }
                    revertedSubs?.let(::persistSubscribedArtists)
                    _detailState.update { detail ->
                        val revertedPage = detail.artistPage?.let { page ->
                            val pageKey = canonicalArtistSubscriptionKey(page.id, page.channelId)
                            if (pageKey.equals(key, ignoreCase = true) || pageKey.equals(resolvedChannelId, ignoreCase = true)) {
                                page.copy(isSubscribed = currentlySubscribed)
                            } else {
                                page
                            }
                        }
                        if (revertedPage == detail.artistPage) detail else detail.copy(artistPage = revertedPage)
                    }
                    updateCachedArtistSubscription(key, displayName, currentlySubscribed)
                    statusMessageFlow.value = s.artistFollowUpdateFailed
                    onRateLimitError(err)
                    Log.w(
                        "SonataLibrary",
                        "Artist subscription sync failed for '$resolvedChannelId' (subscribed=$nowSubscribed): ${err.message}",
                    )
                }
        }
    }

    private fun persistSubscribedArtists(ids: Set<String>) {
        storage.prefs.edit()
            .putStringSet(SonataViewModel.SUBSCRIBED_ARTISTS_PREFS_KEY, HashSet(ids))
            .apply()
    }

    fun toggleDislikeTrack(track: AndroidTrack) {
        if (track.id.isBlank()) return
        val s = stringsProvider()
        val nowDisliked = track.id !in _libraryState.value.dislikedTrackIds
        if (nowDisliked) {
            putBounded(pendingLikeOverrides, track.id, false to System.currentTimeMillis(), MAX_PENDING_OVERRIDE_ENTRIES)
            pendingLikedTrackSnapshots.remove(track.id)
            val prunedLiked = likedTracksCache.filterNot { it.id == track.id }
            likedTracksCache = prunedLiked
            val activeLikedId = likedCollectionIdForProvider(activeProviderKeyProvider())
            putAutoPlaylistTracks(activeLikedId, prunedLiked)
            if (activeLikedId == "VLLM") {
                putAutoPlaylistTracks("LM", prunedLiked)
            }
        }
        val currentDisliked = _libraryState.value.dislikedTracks
        val updatedDislikedList = if (nowDisliked) {
            listOf(track) + currentDisliked.filterNot { it.id == track.id }
        } else {
            currentDisliked.filterNot { it.id == track.id }
        }
        val updatedDislikedIds = updatedDislikedList.mapTo(HashSet(updatedDislikedList.size)) { it.id }
        _libraryState.update { state ->
            val nextLiked = if (nowDisliked) state.likedTrackIds - track.id else state.likedTrackIds
            state.copy(
                likedTrackIds = nextLiked,
                dislikedTrackIds = updatedDislikedIds,
                dislikedTracks = updatedDislikedList,
            )
        }
        if (nowDisliked) {
            onFilterHomeShelvesDisliked(updatedDislikedIds)
        }
        _detailState.update { detail ->
            if (detail.collectionBrowseId == SonataViewModel.DISLIKED_PLAYLIST_ID) {
                detail.copy(
                    collectionTracks = updatedDislikedList,
                    collectionSubtitle = s.tracksCount(updatedDislikedList.size),
                )
            } else {
                detail
            }
        }
        statusMessageFlow.value = if (nowDisliked) {
            s.dislikedTrackStatus(track.title)
        } else {
            s.removedDislikeTrackStatus(track.title)
        }
        scope.launch(ioDispatcher) {
            synchronized(storage.dislikedTracksLock) {
                storage.saveDislikedTracksLocked(updatedDislikedList)
            }
            if (nowDisliked) {
                persistLocalLikedIdChange(track.id, nowLiked = false)
            }
            val canSyncYtm = shouldSyncLikeToYtm(track.id, preferences.state.value.personalOnlyMode)
            if (!canSyncYtm) return@launch
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            val ytmId = resolveYtmVideoIdForTrack(engine, track) ?: return@launch
            runSuspendCatching { engine.setDislikeStatus(ytmId, nowDisliked) }
                .onFailure { err ->
                    Log.w("SonataLibrary", "Dislike status sync failed for '$ytmId': ${err.message}")
                }
        }
    }

    fun openDislikedSongsPlaylist() {
        val s = stringsProvider()
        val tracks = _libraryState.value.dislikedTracks
        val cover = tracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
        openCollectionById(
            id = SonataViewModel.DISLIKED_PLAYLIST_ID,
            title = s.dislikedSongs,
            coverUrl = cover,
            subtitle = s.tracksCount(tracks.size),
            kindLabel = s.playlistLabel,
        )
    }

    private fun ensurePlaylistReorderWorkerStarted() {
        synchronized(playlistReorderEnqueueLock) {
            if (playlistReorderWorkerJob?.isActive == true) return
            playlistReorderWorkerJob = startFifoReorderLoop(
                scope = scope,
                channel = playlistReorderChannel,
                dispatcher = ioDispatcher,
            ) { op ->
                executePlaylistReorderOp(op)
            }
        }
    }

    private suspend fun executePlaylistReorderOp(op: PlaylistReorderOp) {
        when {
            op.browseId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) -> {
                val engine = personalStatsProvider() ?: return
                runSuspendCatching {
                    engine.reorderPersonalPlaylistTrack(op.browseId, op.fromIndex, op.toIndex)
                }.onSuccess { updated ->
                    val updatedList = personalPlaylistsCache.map { if (it.id == updated.id) updated else it }
                    personalPlaylistsCache = updatedList
                    val isLatest = playlistReorderGen.get() == op.generation
                    _libraryState.update { state ->
                        val baseRemote = state.playlists.filterNot {
                            it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                        }
                        state.copy(
                            personalPlaylists = updatedList,
                            playlists = mergePlaylistsWithLocal(baseRemote, updatedList),
                        )
                    }
                    if (isLatest) {
                        _detailState.update { detail ->
                            if (detail.collectionBrowseId == op.browseId) detail.copy(collectionTracks = updated.tracks)
                            else detail
                        }
                    }
                }.onFailure { err ->
                    Log.w("SonataLibrary", "Personal playlist reorder failed id=${op.browseId}: ${err.message}")
                }
            }
            op.browseId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) -> {
                synchronized(storage.localPlaylistsLock) {
                    val entries = storage.loadLocalPlaylistsLocked().toMutableList()
                    val idx = entries.indexOfFirst { it.id == op.browseId }
                    if (idx >= 0) {
                        val existing = entries[idx]
                        entries[idx] = existing.copy(tracks = moveTrackInList(existing.tracks, op.fromIndex, op.toIndex))
                        storage.saveLocalPlaylistsLocked(entries)
                    }
                }
            }
            op.browseId == SonataViewModel.DISLIKED_PLAYLIST_ID -> {
                if (playlistReorderGen.get() == op.generation) {
                    synchronized(storage.dislikedTracksLock) {
                        if (playlistReorderGen.get() == op.generation) {
                            storage.saveDislikedTracksLocked(op.snapshot)
                        }
                    }
                    if (playlistReorderGen.get() == op.generation) {
                        _libraryState.update { it.copy(dislikedTracks = op.snapshot) }
                    }
                }
            }
            else -> {
                if (playlistReorderGen.get() == op.generation) {
                    storage.saveCustomPlaylistOrder(op.browseId, op.snapshot.map { it.id })
                    if (playlistReorderGen.get() == op.generation) {
                        putAutoPlaylistTracks(op.browseId, op.snapshot)
                        invalidatePlaylistCache(op.browseId)
                    }
                }
            }
        }
    }

    fun reorderCollectionTrack(browseId: String, fromIndex: Int, toIndex: Int) {
        synchronized(playlistReorderEnqueueLock) {
            val currentTracks = _detailState.value.collectionTracks
            if (fromIndex == toIndex || fromIndex !in currentTracks.indices || toIndex !in currentTracks.indices) return
            val reorderGen = playlistReorderGen.incrementAndGet()
            val reordered = moveTrackInList(currentTracks, fromIndex, toIndex)
            _detailState.update { detail ->
                if (detail.collectionBrowseId == browseId) detail.copy(collectionTracks = reordered) else detail
            }
            playlistReorderChannel.trySend(
                PlaylistReorderOp(
                    browseId = browseId,
                    fromIndex = fromIndex,
                    toIndex = toIndex,
                    snapshot = reordered,
                    generation = reorderGen,
                ),
            )
        }
        ensurePlaylistReorderWorkerStarted()
    }

    fun canRemoveTrackFromCollection(browseId: String?): Boolean =
        !browseId.isNullOrBlank() && (
            browseId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) ||
                browseId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) ||
                browseId == SonataViewModel.DISLIKED_PLAYLIST_ID ||
                isOwnedEditablePlaylist(browseId)
            )

    fun removeTrackFromCollection(browseId: String, track: AndroidTrack) {
        if (browseId.isBlank() || track.id.isBlank()) return
        if (browseId == SonataViewModel.DISLIKED_PLAYLIST_ID) {
            toggleDislikeTrack(track)
            return
        }
        val s = stringsProvider()
        if (browseId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)) {
            val previousTracks = _detailState.value.collectionTracks
            _detailState.update { d ->
                if (d.collectionBrowseId == browseId) d.copy(collectionTracks = d.collectionTracks.filterNot { it.id == track.id }) else d
            }
            statusMessageFlow.value = s.removedFromPlaylistStatus
            scope.launch(ioDispatcher) {
                val engine = personalStatsProvider() ?: run {
                    _detailState.update { d ->
                        if (d.collectionBrowseId == browseId) d.copy(collectionTracks = previousTracks) else d
                    }
                    statusMessageFlow.value = engineUnavailableMessage()
                    return@launch
                }
                runSuspendCatching { engine.removeTrackFromPersonalPlaylist(browseId, track.id) }
                    .onSuccess { updatedPl ->
                        val updatedPersonal = runSuspendCatching { engine.listPersonalPlaylists() }
                            .getOrDefault(personalPlaylistsCache)
                            .also { personalPlaylistsCache = it }
                        _libraryState.update { state ->
                            val baseRemote = state.playlists.filterNot {
                                it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                            }
                            state.copy(
                                personalPlaylists = updatedPersonal,
                                playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                            )
                        }
                        _detailState.update { d ->
                            if (d.collectionBrowseId == browseId) d.copy(collectionTracks = updatedPl.tracks) else d
                        }
                        onCollectionTrackRemoved(browseId, track.id)
                        statusMessageFlow.value = s.removedFromPlaylistStatus
                    }
                    .onFailure {
                        _detailState.update { d ->
                            if (d.collectionBrowseId == browseId) d.copy(collectionTracks = previousTracks) else d
                        }
                        statusMessageFlow.value = s.couldNotRemoveFromPlaylist
                    }
            }
            return
        }
        if (browseId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX)) {
            _detailState.update { d ->
                if (d.collectionBrowseId == browseId) d.copy(collectionTracks = d.collectionTracks.filterNot { it.id == track.id }) else d
            }
            statusMessageFlow.value = s.removedFromPlaylistStatus
            scope.launch(ioDispatcher) {
                synchronized(storage.localPlaylistsLock) {
                    val entries = storage.loadLocalPlaylistsLocked().toMutableList()
                    val idx = entries.indexOfFirst { it.id == browseId }
                    if (idx >= 0) {
                        val existing = entries[idx]
                        entries[idx] = existing.copy(tracks = existing.tracks.filterNot { it.id == track.id })
                        storage.saveLocalPlaylistsLocked(entries)
                    }
                }
                _libraryState.update { state ->
                    val baseRemote = state.playlists.filterNot {
                        it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                    }
                    state.copy(playlists = mergePlaylistsWithLocal(baseRemote, personalPlaylistsCache))
                }
                onCollectionTrackRemoved(browseId, track.id)
                statusMessageFlow.value = s.removedFromPlaylistStatus
            }
            return
        }
        if (!isOwnedEditablePlaylist(browseId)) return
        val previousTracks = _detailState.value.collectionTracks
        val nextTracks = previousTracks.filterNot { it.id == track.id }
        _detailState.update { d ->
            if (d.collectionBrowseId == browseId) d.copy(collectionTracks = nextTracks) else d
        }
        statusMessageFlow.value = s.removedFromPlaylistStatus
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                _detailState.update { d ->
                    if (d.collectionBrowseId == browseId) d.copy(collectionTracks = previousTracks) else d
                }
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            runSuspendCatching { engine.removeTrackFromPlaylist(browseId, track.id, null) }
                .onSuccess {
                    putAutoPlaylistTracks(browseId, nextTracks)
                    invalidatePlaylistCache(browseId)
                    onCollectionTrackRemoved(browseId, track.id)
                    statusMessageFlow.value = s.removedFromPlaylistStatus
                }
                .onFailure { err ->
                    Log.w("SonataLibrary", "YTM playlist track removal failed id=$browseId: ${err.message}")
                    _detailState.update { d ->
                        if (d.collectionBrowseId == browseId) d.copy(collectionTracks = previousTracks) else d
                    }
                    statusMessageFlow.value = s.couldNotRemoveFromPlaylist
                }
        }
    }

    fun isPlaylistShuffleEnabled(browseId: String?): Boolean {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return false
        return norm in shuffledPlaylistIdsProvider()
    }

    fun togglePlaylistShuffle(browseId: String?) {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) {
            onToggleGlobalShuffle()
            return
        }
        val currentSet = preferences.state.value.shuffledPlaylistIds
        val nowEnabled = norm !in currentSet
        val nextSet = if (nowEnabled) currentSet + norm else currentSet - norm
        preferences.update { it.copy(shuffledPlaylistIds = nextSet) }
        onUpdatePlaybackShuffleAndQueue(shuffleEnabledProvider(), null, null, null, nextSet)

        val detail = _detailState.value
        val activeTrack = activeTrackProvider()
        val activePlaylistMatches = normalizeCollectionId(activeQueuePlaylistIdProvider()) == norm ||
            (detail.collectionBrowseId != null &&
                normalizeCollectionId(detail.collectionBrowseId) == norm &&
                queueProvider().isNotEmpty() &&
                activeTrack != null &&
                detail.collectionTracks.any { it.id == activeTrack.id })
        if (activePlaylistMatches && shuffleEnabledProvider() != nowEnabled) {
            onToggleGlobalShuffle()
        }
    }

    fun playCollectionAll(tracks: List<AndroidTrack>, browseId: String?) {
        if (tracks.isEmpty()) return
        val wantsShuffle = isPlaylistShuffleEnabled(browseId)
        if (wantsShuffle) {
            val shuffled = PlaybackQueueShuffler.shuffleForPlay(tracks, startIndex = null)
            preferences.update { it.copy(shuffleEnabled = true) }
            onUpdatePlaybackShuffleAndQueue(true, null, shuffled.originalQueue, null, null)
            val first = shuffled.queue.firstOrNull() ?: return
            onPlayTrack(first, shuffled.queue, true, 0, shuffled.originalQueue, false)
        } else {
            preferences.update { it.copy(shuffleEnabled = false) }
            onUpdatePlaybackShuffleAndQueue(false, null, tracks, null, null)
            onPlayTrack(tracks.first(), tracks, true, 0, tracks, false)
        }
    }

    fun playCollectionTrack(track: AndroidTrack, tracks: List<AndroidTrack>, browseId: String?) {
        if (tracks.isEmpty()) {
            onPlayTrack(track, null, false, null, null, false)
            return
        }
        val wantsShuffle = isPlaylistShuffleEnabled(browseId)
        if (wantsShuffle && tracks.size > 1) {
            val startIdx = tracks.indexOfFirst { it.id == track.id }.takeIf { it >= 0 }
            val shuffled = PlaybackQueueShuffler.shuffleForPlay(tracks, startIndex = startIdx)
            preferences.update { it.copy(shuffleEnabled = true) }
            onUpdatePlaybackShuffleAndQueue(true, null, shuffled.originalQueue, null, null)
            onPlayTrack(shuffled.queue.firstOrNull() ?: track, shuffled.queue, true, 0, shuffled.originalQueue, false)
        } else {
            preferences.update { it.copy(shuffleEnabled = false) }
            onUpdatePlaybackShuffleAndQueue(false, null, tracks, null, null)
            val idx = tracks.indexOfFirst { it.id == track.id }.takeIf { it >= 0 }
            onPlayTrack(track, tracks, true, idx, tracks, false)
        }
    }

    internal fun sanitizeUserErrorMessage(
        raw: String?,
        fallback: String,
        s: SonataStrings = stringsProvider(),
    ): String {
        val cleaned = raw
            ?.trim()
            ?.replace(Regex("""^(?:provider=[^,]+,\s*)?(?:retryAfterSecs=\d+,\s*)?reason="""), "")
            ?.trim()
            .orEmpty()
        if (cleaned.isEmpty()) return fallback
        if (cleaned.contains("ERROR_DATA_EXISTS", ignoreCase = true) ||
            cleaned.contains("already in playlist", ignoreCase = true)
        ) {
            return s.alreadyInPlaylist
        }
        if (cleaned.contains("{\"ERROR", ignoreCase = true) ||
            cleaned.contains("failed: {", ignoreCase = true) ||
            cleaned.contains("gw-light.php", ignoreCase = true)
        ) {
            return fallback
        }
        return cleaned
    }

    private fun playlistContainsTrack(target: AndroidTrack, existing: List<AndroidTrack>): Boolean {
        if (existing.isEmpty()) return false
        if (existing.any { it.id == target.id }) return true
        val targetKey = SonataViewModel.canonicalTrackKey(target)
        return targetKey.isNotBlank() && existing.any { SonataViewModel.canonicalTrackKey(it) == targetKey }
    }

    private fun playlistTracksIfKnown(playlistId: String, state: LibraryUiState): List<AndroidTrack>? {
        if (isLikedMusicPlaylistId(playlistId)) {
            return likedTracksCache.takeIf { it.isNotEmpty() }
        }
        if (playlistId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)) {
            return personalPlaylistsCache.firstOrNull { it.id == playlistId }?.tracks
                ?: state.personalPlaylists.firstOrNull { it.id == playlistId }?.tracks
        }
        if (playlistId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX)) {
            return storage.getLocalPlaylistTracks(playlistId)
        }
        val norm = normalizeCollectionId(playlistId)
        return autoPlaylistTracksCache[playlistId]
            ?: autoPlaylistTracksCache[norm]
            ?: _detailState.value.takeIf { normalizeCollectionId(it.collectionBrowseId) == norm }
                ?.collectionTracks
                ?.takeIf { it.isNotEmpty() }
    }

    internal fun computeKnownContainingPlaylistIds(
        targets: List<AndroidTrack>,
        state: LibraryUiState = _libraryState.value,
    ): Set<String> {
        if (targets.isEmpty()) return emptySet()
        val containing = LinkedHashSet<String>()
        for (pl in state.playlists) {
            if (pl.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) continue
            if (isLikedMusicPlaylistId(pl.id)) {
                val likedMatch = targets.all { tr ->
                    tr.id in state.likedTrackIds ||
                        playlistContainsTrack(tr, likedTracksCache)
                }
                if (likedMatch) containing.add(pl.id)
                continue
            }
            val tracks = playlistTracksIfKnown(pl.id, state) ?: continue
            if (targets.all { tr -> playlistContainsTrack(tr, tracks) }) {
                containing.add(pl.id)
            }
        }
        return containing
    }

    fun openAddToPlaylist(tracks: List<AndroidTrack>) {
        val unique = tracks.filter { it.id.isNotBlank() }.distinctBy { it.id }
        if (unique.isEmpty()) return
        playlistMembershipJob?.cancel()
        val snapshot = _libraryState.value
        val initialExisting = computeKnownContainingPlaylistIds(unique, snapshot)
        _libraryState.update {
            it.copy(
                addToPlaylistTargets = unique,
                addToPlaylistExistingIds = initialExisting,
                addToPlaylistStatus = null,
                addToPlaylistStatusIsError = false,
            )
        }
        val uncachedRemote = snapshot.playlists
            .filter { pl ->
                pl.isOwned &&
                    !isLikedMusicPlaylistId(pl.id) &&
                    !pl.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) &&
                    !pl.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) &&
                    pl.id != SonataViewModel.DOWNLOADS_PLAYLIST_ID &&
                    playlistTracksIfKnown(pl.id, snapshot) == null
            }
            .take(15)
        if (uncachedRemote.isEmpty() || preferences.state.value.personalOnlyMode) return
        val targetIds = unique.map { it.id }
        playlistMembershipJob = scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            for (batch in uncachedRemote.chunked(3)) {
                val found = coroutineScope {
                    batch.map { pl ->
                        async {
                            val fetched = runSuspendCatching { engine.fetchCollectionTracks(pl.id) }
                                .getOrNull()
                                ?: return@async null
                            putAutoPlaylistTracks(pl.id, fetched)
                            val norm = normalizeCollectionId(pl.id)
                            if (norm.isNotBlank() && norm != pl.id) {
                                putAutoPlaylistTracks(norm, fetched)
                            }
                            if (unique.all { tr -> playlistContainsTrack(tr, fetched) }) pl.id else null
                        }
                    }.awaitAll().filterNotNull()
                }
                if (found.isNotEmpty()) {
                    _libraryState.update { current ->
                        if (current.addToPlaylistTargets.map { it.id } == targetIds) {
                            current.copy(addToPlaylistExistingIds = current.addToPlaylistExistingIds + found)
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }

    fun dismissAddToPlaylist() {
        playlistMembershipJob?.cancel()
        playlistMembershipJob = null
        _libraryState.update {
            it.copy(
                addToPlaylistTargets = emptyList(),
                addToPlaylistExistingIds = emptySet(),
                addToPlaylistStatus = null,
                addToPlaylistStatusIsError = false,
            )
        }
    }

    fun clearAddToPlaylistStatus() {
        _libraryState.update {
            if (it.addToPlaylistStatus != null || it.addToPlaylistStatusIsError) {
                it.copy(addToPlaylistStatus = null, addToPlaylistStatusIsError = false)
            } else {
                it
            }
        }
    }

    fun addTracksToPlaylists(
        tracks: List<AndroidTrack>,
        playlistIds: List<String>,
        onComplete: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val s = stringsProvider()
        val cleanTracks = tracks.filter { it.id.isNotBlank() }.distinctBy { it.id }
        val cleanPlaylistIds = playlistIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanTracks.isEmpty() || cleanPlaylistIds.isEmpty()) {
            onComplete(false, s.selectAtLeastOnePlaylist)
            return
        }
        val hasPersonalTrack = cleanTracks.any { isPersonalTrackId(it.id) }
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                val msg = engineUnavailableMessage()
                statusMessageFlow.value = msg
                _libraryState.update { it.copy(addToPlaylistStatus = msg, addToPlaylistStatusIsError = true) }
                withContext(mainDispatcher) { onComplete(false, msg) }
                return@launch
            }
            val personalStats = personalStatsProvider()
            val personalOnly = preferences.state.value.personalOnlyMode
            val signedIn = !personalOnly && runCatching { engine.isSignedIn() }.getOrDefault(false)
            val resolvedTrackIds = if (signedIn && !hasPersonalTrack &&
                cleanPlaylistIds.any { !it.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) && !it.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) }
            ) {
                resolvePlaylistTrackIds(engine, cleanTracks)
            } else {
                emptyList()
            }
            _libraryState.update {
                it.copy(addToPlaylistStatus = s.addingToPlaylistStatus, addToPlaylistStatusIsError = false)
            }

            var successCount = 0
            var alreadyPresentCount = 0
            var firstError: String? = null
            val librarySnapshot = _libraryState.value
            val results = coroutineScope {
                cleanPlaylistIds.map { plId ->
                    async {
                        val existingTracks: List<AndroidTrack>? = when {
                            isLikedMusicPlaylistId(plId) -> likedTracksCache
                            plId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) ->
                                personalPlaylistsCache.firstOrNull { it.id == plId }?.tracks
                            plId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) ->
                                storage.getLocalPlaylistTracks(plId)
                            else -> playlistTracksIfKnown(plId, librarySnapshot)
                                ?: if (signedIn) {
                                    runSuspendCatching { engine.fetchCollectionTracks(plId) }
                                        .getOrNull()
                                        ?.also { fetched ->
                                            putAutoPlaylistTracks(plId, fetched)
                                            val norm = normalizeCollectionId(plId)
                                            if (norm.isNotBlank() && norm != plId) {
                                                putAutoPlaylistTracks(norm, fetched)
                                            }
                                        }
                                } else {
                                    null
                                }
                        }
                        val missingTracks = when {
                            isLikedMusicPlaylistId(plId) -> cleanTracks.filterNot { tr ->
                                tr.id in librarySnapshot.likedTrackIds ||
                                    playlistContainsTrack(tr, existingTracks.orEmpty())
                            }
                            existingTracks != null -> cleanTracks.filterNot { tr ->
                                playlistContainsTrack(tr, existingTracks)
                            }
                            else -> cleanTracks
                        }
                        if (missingTracks.isEmpty()) {
                            return@async Result.success(false)
                        }

                        val opResult = when {
                            plId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) -> runSuspendCatching {
                                val personal = personalStats ?: throw IllegalStateException(engineUnavailableMessage())
                                missingTracks.forEach { tr -> personal.addTrackToPersonalPlaylist(plId, tr) }
                            }
                            plId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) -> {
                                if (storage.appendTracksToLocalPlaylist(plId, missingTracks)) {
                                    Result.success(Unit)
                                } else {
                                    Result.failure(IllegalStateException(s.failedUpdatePlaylist))
                                }
                            }
                            hasPersonalTrack -> {
                                Result.failure(IllegalStateException(sourcesStrings(preferences.state.value.appLanguage).addToPersonalPlaylist))
                            }
                            !signedIn -> {
                                Result.failure(IllegalStateException(s.signInToEditPlaylists))
                            }
                            resolvedTrackIds.isEmpty() -> {
                                Result.failure(IllegalStateException(s.noProviderMatchFound))
                            }
                            else -> {
                                val missingIds = if (missingTracks.size == cleanTracks.size) {
                                    resolvedTrackIds
                                } else {
                                    resolvePlaylistTrackIds(engine, missingTracks)
                                }
                                if (missingIds.isEmpty()) {
                                    Result.failure(IllegalStateException(s.noProviderMatchFound))
                                } else {
                                    runSuspendCatching { engine.addTracksToPlaylist(plId, missingIds) }
                                }
                            }
                        }
                        opResult.map {
                            if (!plId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) &&
                                !plId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX)
                            ) {
                                val updatedCache = (existingTracks.orEmpty() + missingTracks).distinctBy { it.id }
                                putAutoPlaylistTracks(plId, updatedCache)
                                val norm = normalizeCollectionId(plId)
                                if (norm.isNotBlank() && norm != plId) {
                                    putAutoPlaylistTracks(norm, updatedCache)
                                }
                                if (isLikedMusicPlaylistId(plId)) {
                                    likedTracksCache = updatedCache
                                }
                                invalidatePlaylistCache(plId)
                            }
                            true
                        }
                    }
                }.awaitAll()
            }
            cleanPlaylistIds.zip(results).forEach { (plId, res) ->
                res.onSuccess { actuallyAdded ->
                    if (actuallyAdded) {
                        successCount++
                        onCollectionTracksAdded(plId, cleanTracks)
                    } else {
                        alreadyPresentCount++
                    }
                }.onFailure { err ->
                    if (firstError == null) {
                        firstError = sanitizeUserErrorMessage(err.message, s.couldNotAddToPlaylist, s)
                    }
                }
            }
            val updatedPersonal = personalStats?.let { personal ->
                runSuspendCatching { personal.listPersonalPlaylists() }
                    .getOrNull()
                    ?.also { personalPlaylistsCache = it }
            }
            val updatedRemote = if (signedIn && successCount > 0 &&
                cleanPlaylistIds.any { !it.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) && !it.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) }
            ) {
                runSuspendCatching { engine.fetchLibraryPlaylists() }.getOrNull()
            } else {
                null
            }
            val ok = (successCount + alreadyPresentCount) == cleanPlaylistIds.size
            val isError = !ok && successCount == 0 && alreadyPresentCount == 0
            val message = when {
                successCount > 0 && ok -> if (cleanTracks.size == 1) {
                    s.addedSingleTrackToPlaylists(cleanTracks.first().title, successCount)
                } else {
                    s.addedTracksToPlaylistsCount(cleanTracks.size, successCount)
                }
                successCount == 0 && alreadyPresentCount > 0 && firstError == null -> s.alreadyInPlaylist
                successCount > 0 -> s.addedToSomePlaylists(successCount, cleanPlaylistIds.size)
                else -> firstError ?: s.couldNotAddToPlaylist
            }
            statusMessageFlow.value = message
            _libraryState.update { state ->
                val personalNow = updatedPersonal ?: state.personalPlaylists
                val baseRemote = updatedRemote ?: state.playlists.filterNot {
                    it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                }
                val addedLikedIds = if (successCount > 0 && cleanPlaylistIds.any(::isLikedMusicPlaylistId)) {
                    state.likedTrackIds + cleanTracks.map { it.id }
                } else {
                    state.likedTrackIds
                }
                state.copy(
                    personalPlaylists = personalNow,
                    playlists = mergePlaylistsWithLocal(baseRemote, personalNow),
                    likedTrackIds = addedLikedIds,
                    addToPlaylistTargets = if (ok) emptyList() else state.addToPlaylistTargets,
                    addToPlaylistExistingIds = if (ok) emptySet() else state.addToPlaylistExistingIds,
                    addToPlaylistStatus = message,
                    addToPlaylistStatusIsError = isError,
                )
            }
            _detailState.update { d ->
                if (d.collectionBrowseId != null &&
                    d.collectionBrowseId in cleanPlaylistIds &&
                    d.collectionBrowseId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) &&
                    updatedPersonal != null
                ) {
                    val updatedTracks = updatedPersonal.firstOrNull { it.id == d.collectionBrowseId }?.tracks
                    if (updatedTracks != null) d.copy(collectionTracks = updatedTracks) else d
                } else {
                    d
                }
            }
            withContext(mainDispatcher) { onComplete(ok, message) }
        }
    }

    fun createPlaylistWithTracks(
        title: String,
        tracks: List<AndroidTrack>,
        onComplete: (Boolean, String) -> Unit = { _, _ -> },
        forcePersonal: Boolean = false,
    ) {
        val s = stringsProvider()
        val srcStrings = sourcesStrings(preferences.state.value.appLanguage)
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) {
            onComplete(false, s.playlistNameEmpty)
            return
        }
        val cleanTracks = tracks.filter { it.id.isNotBlank() }.distinctBy { it.id }
        val hasPersonalTrack = cleanTracks.any { isPersonalTrackId(it.id) }
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                val msg = engineUnavailableMessage()
                statusMessageFlow.value = msg
                _libraryState.update { it.copy(addToPlaylistStatus = msg) }
                withContext(mainDispatcher) { onComplete(false, msg) }
                return@launch
            }
            val personalOnly = preferences.state.value.personalOnlyMode
            val signedIn = !personalOnly && runCatching { engine.isSignedIn() }.getOrDefault(false)
            _libraryState.update { it.copy(addToPlaylistStatus = s.creatingPlaylistStatus(cleanTitle)) }

            if (shouldCreatePersonalPlaylist(forcePersonal, hasPersonalTrack, signedIn)) {
                val personal = personalStatsProvider() ?: run {
                    val msg = engineUnavailableMessage()
                    statusMessageFlow.value = msg
                    _libraryState.update { it.copy(addToPlaylistStatus = msg) }
                    withContext(mainDispatcher) { onComplete(false, msg) }
                    return@launch
                }
                val createRes = runSuspendCatching {
                    var created = personal.createPersonalPlaylist(cleanTitle)
                    cleanTracks.forEach { tr -> created = personal.addTrackToPersonalPlaylist(created.id, tr) }
                    created
                }
                if (createRes.isSuccess) {
                    val updatedPersonal = runSuspendCatching { personal.listPersonalPlaylists() }
                        .getOrDefault(personalPlaylistsCache)
                        .also { personalPlaylistsCache = it }
                    val message = srcStrings.personalPlaylistCreated(cleanTitle)
                    statusMessageFlow.value = message
                    _libraryState.update { state ->
                        val baseRemote = state.playlists.filterNot {
                            it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                        }
                        state.copy(
                            personalPlaylists = updatedPersonal,
                            playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                            addToPlaylistTargets = emptyList(),
                            addToPlaylistStatus = message,
                        )
                    }
                    withContext(mainDispatcher) { onComplete(true, message) }
                } else {
                    val errMsg = sanitizeUserErrorMessage(createRes.exceptionOrNull()?.message, s.failedCreatePlaylist, s)
                    statusMessageFlow.value = errMsg
                    _libraryState.update { it.copy(addToPlaylistStatus = errMsg, addToPlaylistStatusIsError = true) }
                    withContext(mainDispatcher) { onComplete(false, errMsg) }
                }
                return@launch
            }

            val resolvedTrackIds = resolvePlaylistTrackIds(engine, cleanTracks)
            val remoteResult = runSuspendCatching {
                check(cleanTracks.isEmpty() || resolvedTrackIds.isNotEmpty()) { s.noProviderMatchFound }
                engine.createPlaylist(cleanTitle, "", resolvedTrackIds)
            }
            if (remoteResult.isSuccess) {
                val createdId = remoteResult.getOrNull().orEmpty()
                val updatedRemote = runSuspendCatching { engine.fetchLibraryPlaylists() }.getOrNull()
                val createdThumb = cleanTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
                val message = s.createdPlaylistStatus(cleanTitle)
                statusMessageFlow.value = message
                _libraryState.update { state ->
                    val base = updatedRemote ?: (listOf(AndroidPlaylist(createdId, cleanTitle, createdThumb, isOwned = true)) + state.playlists)
                    val ownedNorm = normalizeCollectionId(createdId)
                    val nextOwned = if (isRemoteEditablePlaylistFormat(ownedNorm)) {
                        computeOwnedPlaylistIds(base, state.savedExternalPlaylistIds) + ownedNorm
                    } else {
                        computeOwnedPlaylistIds(base, state.savedExternalPlaylistIds)
                    }
                    state.copy(
                        playlists = mergePlaylistsWithLocal(base),
                        ownedPlaylistIds = nextOwned,
                        addToPlaylistTargets = emptyList(),
                        addToPlaylistStatus = message,
                    )
                }
                withContext(mainDispatcher) { onComplete(true, message) }
            } else {
                val errMsg = sanitizeUserErrorMessage(remoteResult.exceptionOrNull()?.message, s.failedCreatePlaylist, s)
                statusMessageFlow.value = errMsg
                _libraryState.update { it.copy(addToPlaylistStatus = errMsg, addToPlaylistStatusIsError = true) }
                withContext(mainDispatcher) { onComplete(false, errMsg) }
            }
        }
    }

    fun saveMixToLibrary(
        title: String,
        description: String,
        tracks: List<AndroidTrack>,
        existingPlaylistId: String? = null,
        onComplete: (Boolean, String, String?) -> Unit = { _, _, _ -> },
    ) {
        val s = stringsProvider()
        val srcStrings = sourcesStrings(preferences.state.value.appLanguage)
        val cleanTitle = title.trim()
        val cleanTracks = tracks.filter { it.id.isNotBlank() }.distinctBy { it.id }
        if (cleanTitle.isEmpty() || cleanTracks.isEmpty()) {
            onComplete(false, s.playlistNameEmpty, null)
            return
        }
        scope.launch(ioDispatcher) {
            // If this mix is already linked to an existing saved playlist, sync it in-place (never duplicate).
            val existingId = existingPlaylistId?.trim().orEmpty()
            if (existingId.isNotEmpty()) {
                val synced = syncSavedMixPlaylist(
                    playlistId = existingId,
                    title = cleanTitle,
                    description = description,
                    tracks = cleanTracks,
                )
                if (synced) {
                    withContext(mainDispatcher) { onComplete(true, s.createdPlaylistStatus(cleanTitle), existingId) }
                    return@launch
                }
            }

            val engine = catalogAuthProvider()
            val personalOnly = preferences.state.value.personalOnlyMode
            val signedIn = !personalOnly && engine != null && runCatching { engine.isSignedIn() }.getOrDefault(false)
            val nonPersonalTracks = cleanTracks.filterNot { isPersonalTrackId(it.id) }

            // Automatically save to the active streaming platform account (YTM, Tidal, Qobuz, Deezer)
            // whenever signed in and streamable tracks are present; otherwise save as Personal Playlist.
            if (signedIn && engine != null && nonPersonalTracks.isNotEmpty()) {
                _libraryState.update { it.copy(addToPlaylistStatus = s.creatingPlaylistStatus(cleanTitle), addToPlaylistStatusIsError = false) }
                val resolvedTrackIds = resolvePlaylistTrackIds(engine, nonPersonalTracks)
                if (resolvedTrackIds.isNotEmpty()) {
                    val remoteResult = runSuspendCatching {
                        engine.createPlaylist(cleanTitle, description.trim(), resolvedTrackIds)
                    }
                    if (remoteResult.isSuccess) {
                        val createdId = remoteResult.getOrNull().orEmpty()
                        val updatedRemote = runSuspendCatching { engine.fetchLibraryPlaylists() }.getOrNull()
                        val createdThumb = cleanTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
                        val message = s.createdPlaylistStatus(cleanTitle)
                        statusMessageFlow.value = message
                        _libraryState.update { state ->
                            val base = updatedRemote ?: (listOf(AndroidPlaylist(createdId, cleanTitle, createdThumb, isOwned = true)) + state.playlists)
                            val ownedNorm = normalizeCollectionId(createdId)
                            val nextOwned = if (isRemoteEditablePlaylistFormat(ownedNorm)) {
                                computeOwnedPlaylistIds(base, state.savedExternalPlaylistIds) + ownedNorm
                            } else {
                                computeOwnedPlaylistIds(base, state.savedExternalPlaylistIds)
                            }
                            state.copy(
                                playlists = mergePlaylistsWithLocal(base),
                                ownedPlaylistIds = nextOwned,
                                addToPlaylistStatus = message,
                                addToPlaylistStatusIsError = false,
                            )
                        }
                        withContext(mainDispatcher) { onComplete(true, message, createdId.takeIf { it.isNotBlank() }) }
                        return@launch
                    }
                }
            }

            // Offline / Personal-Only / purely-local fallback: persist cleanly into Sonata Personal Playlists.
            val personal = personalStatsProvider() ?: run {
                val msg = engineUnavailableMessage()
                statusMessageFlow.value = msg
                _libraryState.update { it.copy(addToPlaylistStatus = msg, addToPlaylistStatusIsError = true) }
                withContext(mainDispatcher) { onComplete(false, msg, null) }
                return@launch
            }
            val createRes = runSuspendCatching {
                var created = personal.createPersonalPlaylist(cleanTitle)
                cleanTracks.forEach { tr -> created = personal.addTrackToPersonalPlaylist(created.id, tr) }
                created
            }
            if (createRes.isSuccess) {
                val createdPersonalId = createRes.getOrNull()?.id
                val updatedPersonal = runSuspendCatching { personal.listPersonalPlaylists() }
                    .getOrDefault(personalPlaylistsCache)
                    .also { personalPlaylistsCache = it }
                val message = srcStrings.personalPlaylistCreated(cleanTitle)
                statusMessageFlow.value = message
                _libraryState.update { state ->
                    val baseRemote = state.playlists.filterNot {
                        it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                    }
                    state.copy(
                        personalPlaylists = updatedPersonal,
                        playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                        addToPlaylistStatus = message,
                        addToPlaylistStatusIsError = false,
                    )
                }
                withContext(mainDispatcher) { onComplete(true, message, createdPersonalId) }
            } else {
                val errMsg = sanitizeUserErrorMessage(createRes.exceptionOrNull()?.message, s.failedCreatePlaylist, s)
                statusMessageFlow.value = errMsg
                _libraryState.update { it.copy(addToPlaylistStatus = errMsg, addToPlaylistStatusIsError = true) }
                withContext(mainDispatcher) { onComplete(false, errMsg, null) }
            }
        }
    }

    /**
     * Synchronizes an already-saved personalized mix playlist in-place whenever the mix refreshes
     * (works for both active streaming platform playlists and local Sonata personal playlists).
     *
     * Returns `false` only if the playlist no longer exists in the library (e.g., deleted by the user).
     */
    suspend fun syncSavedMixPlaylist(
        playlistId: String,
        title: String,
        description: String,
        tracks: List<AndroidTrack>,
    ): Boolean {
        val cleanId = playlistId.trim()
        val cleanTracks = tracks.filter { it.id.isNotBlank() }.distinctBy { it.id }
        if (cleanId.isEmpty() || cleanTracks.isEmpty()) return false

        // Case 1: Sonata Personal Playlist
        if (cleanId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX, ignoreCase = true)) {
            val personal = personalStatsProvider() ?: return true
            val existing = runSuspendCatching { personal.listPersonalPlaylists() }
                .getOrNull()
                ?.firstOrNull { it.id == cleanId }
                ?: return false
            val existingIds = existing.tracks.map { it.id }
            val desiredIds = cleanTracks.map { it.id }
            if (existingIds == desiredIds) return true
            val existingSet = existingIds.toHashSet()
            val desiredSet = desiredIds.toHashSet()
            runSuspendCatching {
                existing.tracks.forEach { tr ->
                    if (tr.id !in desiredSet) {
                        personal.removeTrackFromPersonalPlaylist(cleanId, tr.id)
                    }
                }
                cleanTracks.forEach { tr ->
                    if (tr.id !in existingSet) {
                        personal.addTrackToPersonalPlaylist(cleanId, tr)
                    }
                }
            }
            val updatedPersonal = runSuspendCatching { personal.listPersonalPlaylists() }
                .getOrDefault(personalPlaylistsCache)
                .also { personalPlaylistsCache = it }
            _libraryState.update { state ->
                val baseRemote = state.playlists.filterNot {
                    it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                }
                state.copy(
                    personalPlaylists = updatedPersonal,
                    playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                )
            }
            val updatedItem = updatedPersonal.firstOrNull { it.id == cleanId }
            if (updatedItem != null && _detailState.value.collectionBrowseId == cleanId) {
                _detailState.update { it.copy(collectionTracks = updatedItem.tracks) }
            }
            return true
        }

        // Case 2: Active streaming platform playlist (Deezer / Tidal / Qobuz / YouTube Music)
        val engine = catalogAuthProvider() ?: return true
        val personalOnly = preferences.state.value.personalOnlyMode
        if (personalOnly || !runCatching { engine.isSignedIn() }.getOrDefault(false)) return true

        val normTarget = normalizeCollectionId(cleanId)
        val currentPlaylists = _libraryState.value.playlists
        if (currentPlaylists.isNotEmpty() && currentPlaylists.none { normalizeCollectionId(it.id) == normTarget }) {
            val freshRemote = runSuspendCatching { engine.fetchLibraryPlaylists() }.getOrNull()
            if (freshRemote != null && freshRemote.none { normalizeCollectionId(it.id) == normTarget }) {
                return false
            }
        }

        val existingTracks = runSuspendCatching { engine.fetchCollectionTracks(cleanId) }.getOrNull()
            ?: return true
        val nonPersonalTracks = cleanTracks.filterNot { isPersonalTrackId(it.id) }
        val resolvedIds = resolvePlaylistTrackIds(engine, nonPersonalTracks)
        if (resolvedIds.isEmpty()) return true

        val existingIdSet = existingTracks.mapTo(HashSet(existingTracks.size)) { it.id }
        val desiredIdSet = resolvedIds.toHashSet()
        val toRemove = existingTracks.filter { it.id !in desiredIdSet }
        val toAdd = resolvedIds.filter { it !in existingIdSet }

        if (toRemove.isEmpty() && toAdd.isEmpty()) return true

        if (toAdd.isNotEmpty()) {
            runSuspendCatching { engine.addTracksToPlaylist(cleanId, toAdd) }
        }
        for (tr in toRemove) {
            runSuspendCatching { engine.removeTrackFromPlaylist(cleanId, tr.id, null) }
        }
        if (description.isNotBlank()) {
            runSuspendCatching { engine.editPlaylistMetadata(cleanId, title.trim().takeIf { it.isNotEmpty() }, description.trim(), null) }
        }
        collectionFetchedAtMs.remove(cleanId)
        autoPlaylistTracksCache.remove(cleanId)
        autoPlaylistTracksCache.remove(normTarget)
        invalidatePlaylistCache(cleanId)
        if (normalizeCollectionId(_detailState.value.collectionBrowseId) == normTarget) {
            val refreshed = runSuspendCatching { engine.fetchCollectionTracks(cleanId) }.getOrNull()
            if (refreshed != null) {
                _detailState.update { it.copy(collectionTracks = refreshed) }
            }
        }
        return true
    }

    fun addTracksToQueue(tracks: List<AndroidTrack>, statusMessage: String) {
        val clean = tracks.filter { it.id.isNotBlank() }.distinctBy { it.id }
        if (clean.isEmpty()) return
        val currentQueue = queueProvider()
        if (currentQueue.isEmpty() || activeTrackProvider() == null) {
            onPlayTrack(clean.first(), clean, false, null, null, false)
            statusMessageFlow.value = statusMessage
            return
        }
        val existingIds = currentQueue.mapTo(HashSet(currentQueue.size)) { it.id }
        val toAppend = clean.filter { it.id !in existingIds }.ifEmpty { clean }
        val nextQueue = currentQueue + toAppend
        val nextOriginal = (originalQueueProvider().ifEmpty { currentQueue }) + toAppend
        onUpdatePlaybackShuffleAndQueue(
            shuffleEnabledProvider(),
            nextQueue,
            nextOriginal,
            queueIndexProvider(),
            null,
        )
        statusMessageFlow.value = statusMessage
        _libraryState.update { it.copy(addToPlaylistStatus = statusMessage, addToPlaylistStatusIsError = false) }
    }

    fun deletePlaylist(playlistId: String, title: String = "") {
        val cleanId = playlistId.trim()
        if (cleanId.isBlank()) return
        if (cleanId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX, ignoreCase = true)) {
            deletePersonalPlaylist(cleanId)
            return
        }
        val s = stringsProvider()
        val norm = normalizeCollectionId(cleanId)
        val displayTitle = title.trim().ifBlank {
            _libraryState.value.playlists.firstOrNull { normalizeCollectionId(it.id) == norm }?.name
                ?: _detailState.value.takeIf { normalizeCollectionId(it.collectionBrowseId) == norm }?.collectionTitle
                ?: s.playlistLabel
        }
        if (cleanId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX, ignoreCase = true)) {
            scope.launch(ioDispatcher) {
                storage.deleteLocalPlaylist(cleanId)
                purgeDeletedPlaylistFromLocalState(cleanId, norm, displayTitle)
                statusMessageFlow.value = s.playlistDeletedStatus(displayTitle)
            }
            return
        }
        if (!isDeletablePlaylist(cleanId)) return
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            runSuspendCatching { engine.deletePlaylist(cleanId) }
                .onSuccess {
                    purgeDeletedPlaylistFromLocalState(cleanId, norm, displayTitle)
                    statusMessageFlow.value = s.playlistDeletedStatus(displayTitle)
                }
                .onFailure { err ->
                    onRateLimitError(err)
                    Log.w("SonataLibrary", "Failed to delete playlist '$cleanId': ${err.message}")
                    statusMessageFlow.value = err.message?.takeIf { it.isNotBlank() } ?: s.failedDeletePlaylist
                }
        }
    }

    private fun purgeDeletedPlaylistFromLocalState(
        cleanId: String,
        norm: String,
        @Suppress("UNUSED_PARAMETER") displayTitle: String,
    ) {
        autoPlaylistTracksCache.remove(cleanId)
        autoPlaylistTracksCache.remove(norm)
        collectionFetchedAtMs.remove(cleanId)
        pendingSavedPlaylistOverrides.remove(norm)
        invalidatePlaylistCache(cleanId)
        val updatedPinned = synchronized(storage.pinnedSavedLock) {
            val nextPinned = storage.cachedPinnedCollections.filterNot { normalizeCollectionId(it.id) == norm }
            if (nextPinned != storage.cachedPinnedCollections) {
                storage.cachedPinnedCollections = nextPinned
                storage.savePinnedCollectionsLocked(nextPinned)
            }
            val nextSaved = storage.cachedSavedExternalPlaylists.filterNot { normalizeCollectionId(it.id) == norm }
            if (nextSaved != storage.cachedSavedExternalPlaylists) {
                storage.cachedSavedExternalPlaylists = nextSaved
                storage.saveExternalPlaylistsLocked(nextSaved)
            }
            filterPinnedForActiveProvider(storage.cachedPinnedCollections)
        }
        _libraryState.update { state ->
            val remainingPlaylists = state.playlists.filterNot { normalizeCollectionId(it.id) == norm }
            state.copy(
                playlists = remainingPlaylists,
                pinnedCollections = updatedPinned,
                ownedPlaylistIds = state.ownedPlaylistIds - norm,
                savedExternalPlaylistIds = state.savedExternalPlaylistIds - norm,
            )
        }
        preferences.update { prefs ->
            val cleaned = prefs.savedMixPlaylists.filterValues { normalizeCollectionId(it) != norm && it != cleanId }
            if (cleaned.size == prefs.savedMixPlaylists.size) prefs else prefs.copy(savedMixPlaylists = cleaned)
        }
        _detailState.update { detail ->
            if (normalizeCollectionId(detail.collectionBrowseId) == norm) {
                detail.copy(
                    collectionBrowseId = null,
                    collectionTitle = null,
                    collectionCoverUrl = null,
                    collectionSubtitle = null,
                    collectionKindLabel = null,
                    collectionYear = null,
                    collectionTracks = emptyList(),
                )
            } else {
                detail
            }
        }
    }

    fun deletePersonalPlaylist(playlistId: String) {
        if (!playlistId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)) return
        val srcStrings = sourcesStrings(preferences.state.value.appLanguage)
        val existingName = _libraryState.value.personalPlaylists.firstOrNull { it.id == playlistId }?.name ?: playlistId
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            runSuspendCatching { engine.deletePersonalPlaylist(playlistId) }
                .onSuccess {
                    val updatedPersonal = runSuspendCatching { engine.listPersonalPlaylists() }
                        .getOrDefault(emptyList())
                        .also { personalPlaylistsCache = it }
                    val msg = srcStrings.personalPlaylistRemoved(existingName)
                    statusMessageFlow.value = msg
                    _libraryState.update { state ->
                        val baseRemote = state.playlists.filterNot {
                            it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                        }
                        state.copy(
                            personalPlaylists = updatedPersonal,
                            playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                        )
                    }
                    preferences.update { prefs ->
                        val cleaned = prefs.savedMixPlaylists.filterValues { it != playlistId }
                        if (cleaned.size == prefs.savedMixPlaylists.size) prefs else prefs.copy(savedMixPlaylists = cleaned)
                    }
                    _detailState.update { d ->
                        if (d.collectionBrowseId == playlistId) {
                            d.copy(collectionBrowseId = null, collectionTitle = null, collectionTracks = emptyList())
                        } else {
                            d
                        }
                    }
                }
        }
    }

    fun removeTrackFromPersonalPlaylist(playlistId: String, trackId: String) {
        if (!playlistId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) || trackId.isBlank()) return
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            runSuspendCatching { engine.removeTrackFromPersonalPlaylist(playlistId, trackId) }
                .onSuccess { updatedPl ->
                    val updatedPersonal = runSuspendCatching { engine.listPersonalPlaylists() }
                        .getOrDefault(personalPlaylistsCache)
                        .also { personalPlaylistsCache = it }
                    _libraryState.update { state ->
                        val baseRemote = state.playlists.filterNot {
                            it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                        }
                        state.copy(
                            personalPlaylists = updatedPersonal,
                            playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                        )
                    }
                    _detailState.update { d ->
                        if (d.collectionBrowseId == playlistId) d.copy(collectionTracks = updatedPl.tracks) else d
                    }
                }
        }
    }

    suspend fun exportPlaylistContent(
        name: String,
        tracks: List<AndroidTrack>,
        format: String,
    ): Result<String> = withContext(ioDispatcher) {
        val engine = personalStatsProvider() ?: run {
            val msg = engineUnavailableMessage()
            statusMessageFlow.value = msg
            _libraryState.update { it.copy(addToPlaylistStatus = msg) }
            return@withContext Result.failure(IllegalStateException(msg))
        }
        exportPlaylistContentInternal(
            engine = engine,
            strings = stringsProvider(),
            libraryState = _libraryState,
            statusMessage = statusMessageFlow,
            name = name,
            tracks = tracks,
            format = format,
        )
    }

    fun importPersonalPlaylistContent(content: String, fallbackName: String) {
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                val msg = engineUnavailableMessage()
                statusMessageFlow.value = msg
                _libraryState.update { it.copy(addToPlaylistStatus = msg) }
                return@launch
            }
            importPersonalPlaylistContentInternal(
                engine = engine,
                strings = stringsProvider(),
                libraryState = _libraryState,
                statusMessage = statusMessageFlow,
                content = content,
                fallbackName = fallbackName,
                currentPersonalCache = { personalPlaylistsCache },
                updatePersonalCache = { personalPlaylistsCache = it },
                mergePlaylists = ::mergePlaylistsWithLocal,
            )
        }
    }

    fun deduplicatePersonalPlaylist(playlistId: String) {
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                val msg = engineUnavailableMessage()
                statusMessageFlow.value = msg
                _libraryState.update { it.copy(addToPlaylistStatus = msg) }
                return@launch
            }
            deduplicatePersonalPlaylistInternal(
                engine = engine,
                strings = stringsProvider(),
                libraryState = _libraryState,
                detailState = _detailState,
                statusMessage = statusMessageFlow,
                playlistId = playlistId,
                currentPersonalCache = { personalPlaylistsCache },
                updatePersonalCache = { personalPlaylistsCache = it },
                mergePlaylists = ::mergePlaylistsWithLocal,
            )
        }
    }

    fun reportPlaylistImportError(err: Throwable?) {
        val s = stringsProvider()
        val msg = if (err is dev.sonata.android.data.PlaylistImportTooLargeException) {
            s.playlistImportTooLarge
        } else {
            s.playlistImportFailed(err?.message.orEmpty())
        }
        statusMessageFlow.value = msg
        _libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }

    fun reportPlaylistExportWriteError(errorMessage: String?) {
        val msg = stringsProvider().playlistExportFailed(errorMessage.orEmpty())
        statusMessageFlow.value = msg
        _libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }

    fun editPlaylist(
        playlistId: String,
        title: String?,
        description: String?,
        privacy: String?,
        coverBytes: ByteArray?,
        mimeType: String?,
        onComplete: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val s = stringsProvider()
        val cleanId = playlistId.trim()
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDesc = description?.trim()?.takeIf { it.isNotEmpty() }
        val cleanPrivacy = privacy?.trim()?.takeIf { it.isNotEmpty() }
        val hasMetadata = cleanTitle != null || cleanDesc != null || cleanPrivacy != null
        val hasCover = coverBytes != null && coverBytes.isNotEmpty()
        if (cleanId.isEmpty() || (!hasMetadata && !hasCover)) {
            onComplete(false, s.nothingToUpdate)
            return
        }
        scope.launch(ioDispatcher) {
            if (cleanId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)) {
                val personal = personalStatsProvider() ?: run {
                    val msg = engineUnavailableMessage()
                    statusMessageFlow.value = msg
                    withContext(mainDispatcher) { onComplete(false, msg) }
                    return@launch
                }
                if (cleanTitle == null) {
                    withContext(mainDispatcher) { onComplete(false, s.nothingToUpdate) }
                    return@launch
                }
                val renameRes = runSuspendCatching { personal.renamePersonalPlaylist(cleanId, cleanTitle) }
                if (renameRes.isSuccess) {
                    val updatedPersonal = runSuspendCatching { personal.listPersonalPlaylists() }
                        .getOrDefault(personalPlaylistsCache)
                        .also { personalPlaylistsCache = it }
                    statusMessageFlow.value = s.updatedPlaylist
                    _libraryState.update { state ->
                        val baseRemote = state.playlists.filterNot {
                            it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
                        }
                        state.copy(
                            personalPlaylists = updatedPersonal,
                            playlists = mergePlaylistsWithLocal(baseRemote, updatedPersonal),
                        )
                    }
                    _detailState.update { d ->
                        if (d.collectionBrowseId == cleanId) d.copy(collectionTitle = cleanTitle) else d
                    }
                    withContext(mainDispatcher) { onComplete(true, s.updatedPlaylist) }
                } else {
                    val err = renameRes.exceptionOrNull()?.message ?: s.failedUpdatePlaylist
                    statusMessageFlow.value = err
                    withContext(mainDispatcher) { onComplete(false, err) }
                }
                return@launch
            }
            val engine = catalogAuthProvider() ?: run {
                val msg = engineUnavailableMessage()
                statusMessageFlow.value = msg
                withContext(mainDispatcher) { onComplete(false, msg) }
                return@launch
            }
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) {
                val msg = s.signInToEditPlaylists
                withContext(mainDispatcher) { onComplete(false, msg) }
                return@launch
            }
            if (hasMetadata) {
                val metaRes = runSuspendCatching {
                    engine.editPlaylistMetadata(cleanId, cleanTitle, cleanDesc, cleanPrivacy)
                }
                if (metaRes.isFailure) {
                    val err = metaRes.exceptionOrNull()?.message ?: s.failedUpdatePlaylist
                    statusMessageFlow.value = err
                    withContext(mainDispatcher) { onComplete(false, err) }
                    return@launch
                }
            }
            if (hasCover) {
                val bytes = coverBytes!!
                val mime = mimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
                val coverRes = runSuspendCatching { engine.uploadPlaylistCover(cleanId, bytes, mime) }
                if (coverRes.isFailure) {
                    val err = coverRes.exceptionOrNull()?.message ?: s.failedUploadCover
                    statusMessageFlow.value = err
                    withContext(mainDispatcher) { onComplete(false, err) }
                    return@launch
                }
            }
            val refreshedRemote = runSuspendCatching { engine.fetchLibraryPlaylists() }.getOrNull()
            invalidatePlaylistCache(cleanId)
            val normalizedId = cleanId.removePrefix("VL")
            val matchedRemote = refreshedRemote?.firstOrNull {
                it.id == cleanId || it.id.removePrefix("VL") == normalizedId
            }
            val updatedTitle = cleanTitle ?: matchedRemote?.name
            val statusMsg = if (hasCover && cleanTitle != null) {
                s.updatedPlaylistAndCover
            } else if (hasCover) {
                s.updatedPlaylistCover
            } else {
                s.updatedPlaylist
            }
            statusMessageFlow.value = statusMsg
            _libraryState.update { state ->
                val basePlaylists = refreshedRemote ?: state.playlists.map { pl ->
                    if (pl.id == cleanId || pl.id.removePrefix("VL") == normalizedId) {
                        pl.copy(name = updatedTitle ?: pl.name)
                    } else {
                        pl
                    }
                }
                state.copy(playlists = mergePlaylistsWithLocal(basePlaylists))
            }
            _detailState.update { d ->
                val isCurrentDetail = d.collectionBrowseId?.let {
                    it == cleanId || it.removePrefix("VL") == normalizedId
                } == true
                if (isCurrentDetail) {
                    d.copy(
                        collectionTitle = updatedTitle ?: d.collectionTitle,
                        collectionCoverUrl = matchedRemote?.thumbnailUrl ?: d.collectionCoverUrl,
                    )
                } else {
                    d
                }
            }
            withContext(mainDispatcher) { onComplete(true, statusMsg) }
        }
    }

    override suspend fun fetchTracksForCollectionAction(
        browseId: String,
    ): List<AndroidTrack> {
        return when {
            browseId == SonataViewModel.DOWNLOADS_PLAYLIST_ID -> {
                val base = downloadsProvider().map(::downloadedRecordToTrack)
                applyCustomTrackOrder(base, storage.loadCustomPlaylistOrder(browseId))
            }
            browseId == SonataViewModel.DISLIKED_PLAYLIST_ID -> _libraryState.value.dislikedTracks
            browseId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) -> {
                _libraryState.value.personalPlaylists.firstOrNull { it.id == browseId }?.tracks
                    ?: personalPlaylistsCache.firstOrNull { it.id == browseId }?.tracks
                    ?: runSuspendCatching {
                        personalStatsProvider()?.listPersonalPlaylists()?.firstOrNull { it.id == browseId }?.tracks
                    }.getOrNull().orEmpty()
            }
            browseId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) -> getLocalPlaylistTracks(browseId)
            browseId.startsWith("local:album:") -> {
                val library = localMusicLibraryProvider()
                library.albums.firstOrNull { it.id == browseId }?.tracks?.map { it.toAndroidTrack() }
                    ?: library.tracks
                        .filter { it.toAndroidTrack().albumId == browseId }
                        .map { it.toAndroidTrack() }
            }
            isLocalTrackId(browseId) -> emptyList()
            browseId.startsWith("smb:") -> {
                val srvId = browseId.removePrefix("smb:").substringBefore(':')
                val srv = serversProvider().firstOrNull { it.id == srvId }
                if (srv != null) {
                    runSuspendCatching { SmbClient.getAlbumTracks(srv, browseId) }.getOrDefault(emptyList())
                } else {
                    runSuspendCatching { serversGatewayProvider()?.getServerPlaylistTracks(browseId) }.getOrNull().orEmpty()
                }
            }
            isSelfHostedId(browseId) -> runSuspendCatching {
                serversGatewayProvider()?.getServerPlaylistTracks(browseId)
            }.getOrNull().orEmpty()
            preferences.state.value.personalOnlyMode -> emptyList()
            else -> runSuspendCatching {
                catalogAuthProvider()?.fetchCollectionTracks(browseId)
            }.getOrNull().orEmpty()
        }
    }

    fun playCollectionShuffled(
        browseId: String,
        title: String,
        subtitle: String = "",
        coverUrl: String? = null,
    ) {
        if (browseId.isBlank()) return
        scope.launch(ioDispatcher) {
            val tracks = fetchTracksForCollectionAction(browseId)
            if (tracks.isEmpty()) {
                statusMessageFlow.value = stringsProvider().noTracksInCollection(title)
                return@launch
            }
            val backfilled = SonataViewModel.backfillCollectionTracks(
                rawTracks = tracks,
                id = browseId,
                title = title.ifBlank { stringsProvider().playlistLabel },
                subtitle = subtitle.takeIf { it.isNotBlank() },
                coverUrl = coverUrl,
            )
            toggleShuffleAndPlay(backfilled)
        }
    }

    fun enqueueCollectionNext(browseId: String) {
        enqueueCollectionTracks(browseId, asPlayNext = true)
    }

    fun enqueueCollectionLater(browseId: String) {
        enqueueCollectionTracks(browseId, asPlayNext = false)
    }

    private fun enqueueCollectionTracks(browseId: String, asPlayNext: Boolean) {
        if (browseId.isBlank()) return
        scope.launch(ioDispatcher) {
            val tracks = fetchTracksForCollectionAction(browseId)
            if (tracks.isEmpty()) return@launch
            val existingQueue = queueProvider()
            val active = activeTrackProvider()
            if (existingQueue.isEmpty() || active == null) {
                onPlayTrack(tracks.first(), tracks, false, null, null, false)
                return@launch
            }
            val currentIdx = queueIndexProvider()
            val insertIndex = (currentIdx + 1).coerceIn(0, existingQueue.size)
            val mutable = existingQueue.toMutableList()
            mutable.addAll(insertIndex, tracks)
            val orig = originalQueueProvider().ifEmpty { existingQueue }.toMutableList().apply {
                val anchor = indexOfFirst { it.id == active.id }
                val origInsert = if (anchor >= 0) (anchor + 1).coerceIn(0, size) else size
                addAll(origInsert, tracks)
            }
            onUpdatePlaybackShuffleAndQueue(shuffleEnabledProvider(), mutable, orig, null, null)
            statusMessageFlow.value = if (asPlayNext) {
                stringsProvider().addedToPlayNextStatus(tracks.size)
            } else {
                stringsProvider().addedToQueueStatus(tracks.size)
            }
            onStageCrossfadeNextIfEligible()
            onSyncRemoteQueueIfConnected(mutable, currentIdx, isPlayingProvider())
        }
    }

    fun downloadCollectionById(browseId: String) {
        val normId = SonataDownloadManager.normalizeCollectionOwnershipId(browseId)
        if (normId.isEmpty() ||
            normId == SonataViewModel.DOWNLOADS_PLAYLIST_ID ||
            normId.startsWith("local:album:")
        ) {
            return
        }
        if (isCollectionSyncedProvider(normId)) {
            onDownloadCollection(emptyList(), normId)
            return
        }
        if (!pendingDownloadCollectionFetches.add(normId)) return
        scope.launch(ioDispatcher) {
            try {
                val tracks = fetchTracksForCollectionAction(browseId)
                if (tracks.isNotEmpty()) {
                    onDownloadCollection(tracks, normId)
                }
            } finally {
                pendingDownloadCollectionFetches.remove(normId)
            }
        }
    }

    fun playNext(track: AndroidTrack) {
        enqueueSingleTrack(track, isPlayNext = true)
    }

    fun addToQueue(track: AndroidTrack) {
        enqueueSingleTrack(track, isPlayNext = false)
    }

    private fun enqueueSingleTrack(track: AndroidTrack, isPlayNext: Boolean) {
        val queue = queueProvider()
        if (queue.isEmpty() || activeTrackProvider() == null) {
            onPlayTrack(track, listOf(track), false, null, null, false)
            return
        }
        val mutated = PlaybackQueueShuffler.insertPlayNext(
            queue = queue,
            originalQueue = originalQueueProvider().ifEmpty { queue },
            queueIndex = queueIndexProvider(),
            track = track,
            shuffleEnabled = shuffleEnabledProvider(),
        )
        onUpdatePlaybackShuffleAndQueue(
            shuffleEnabledProvider(),
            mutated.queue,
            mutated.originalQueue,
            mutated.queueIndex,
            null,
        )
        statusMessageFlow.value = if (isPlayNext) {
            stringsProvider().playingNextStatus(track.title)
        } else {
            stringsProvider().addedTrackToQueueStatus(track.title)
        }
        onStageCrossfadeNextIfEligible()
        onSyncRemoteQueueIfConnected(mutated.queue, mutated.queueIndex, isPlayingProvider())
    }

    fun toggleShuffleAndPlay(tracks: List<AndroidTrack>) {
        if (tracks.isEmpty()) return
        val shuffled = PlaybackQueueShuffler.shuffleForPlay(tracks, startIndex = null)
        preferences.update { it.copy(shuffleEnabled = true) }
        onUpdatePlaybackShuffleAndQueue(true, null, shuffled.originalQueue, null, null)
        val start = shuffled.queue.firstOrNull() ?: return
        onPlayTrack(start, shuffled.queue, true, 0, shuffled.originalQueue, false)
    }

    fun isCollectionPinned(browseId: String?): Boolean {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return false
        return _libraryState.value.pinnedCollections.any { normalizeCollectionId(it.id) == norm }
    }

    fun isPlaylistSavedToLibrary(browseId: String?): Boolean {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return false
        val state = _libraryState.value
        if (state.savedAlbums.any { normalizeCollectionId(it.id) == norm }) return true
        if (norm in state.savedExternalPlaylistIds) return true
        if (norm in state.ownedPlaylistIds) return false
        return state.playlists.any { normalizeCollectionId(it.id) == norm }
    }

    fun isOwnedEditablePlaylist(browseId: String?): Boolean {
        if (browseId?.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) == true) return true
        val state = _libraryState.value
        return isEditableUserPlaylist(
            browseId = browseId,
            signedIn = signedInProvider(),
            ownedPlaylistIds = state.ownedPlaylistIds,
            savedExternalPlaylistIds = state.savedExternalPlaylistIds,
        )
    }

    fun isDeletablePlaylist(browseId: String?): Boolean {
        val state = _libraryState.value
        return isDeletableUserPlaylist(
            browseId = browseId,
            signedIn = signedInProvider(),
            ownedPlaylistIds = state.ownedPlaylistIds,
            savedExternalPlaylistIds = state.savedExternalPlaylistIds,
        )
    }

    fun togglePinCollection(
        id: String,
        title: String,
        subtitle: String = "",
        coverUrl: String? = null,
        kindLabel: String = "",
        isAlbum: Boolean = false,
    ) {
        val norm = normalizeCollectionId(id)
        if (norm.isBlank()) return
        val s = stringsProvider()
        val cleanTitle = title.trim().ifBlank { s.playlistLabel }
        scope.launch(ioDispatcher) {
            var nowPinned = false
            val updatedList = synchronized(storage.pinnedSavedLock) {
                val existingIdx = storage.cachedPinnedCollections.indexOfFirst { normalizeCollectionId(it.id) == norm }
                val next = if (existingIdx >= 0) {
                    nowPinned = false
                    storage.cachedPinnedCollections.filterNot { normalizeCollectionId(it.id) == norm }
                } else {
                    nowPinned = true
                    val resolvedCover = coverUrl?.takeIf { it.isNotBlank() }
                        ?: _libraryState.value.playlists.firstOrNull { normalizeCollectionId(it.id) == norm }?.thumbnailUrl
                    val entry = PinnedCollectionEntry(
                        id = id.trim(),
                        title = cleanTitle,
                        subtitle = subtitle.trim().ifBlank { if (isAlbum) s.albumLabel else s.playlistLabel },
                        coverUrl = resolvedCover,
                        kindLabel = kindLabel.ifBlank { if (isAlbum) s.albumLabel else s.playlistLabel },
                        isAlbum = isAlbum,
                        pinnedAtMs = System.currentTimeMillis(),
                    )
                    listOf(entry) + storage.cachedPinnedCollections
                }
                storage.cachedPinnedCollections = next
                storage.savePinnedCollectionsLocked(next)
                next
            }
            statusMessageFlow.value = if (nowPinned) s.pinnedStatus(cleanTitle) else s.unpinnedStatus(cleanTitle)
            _libraryState.update { it.copy(pinnedCollections = filterPinnedForActiveProvider(updatedList)) }
            if (nowPinned &&
                preferences.state.value.smartOfflineSyncEnabled &&
                preferences.state.value.smartSyncPinnedPlaylists
            ) {
                onTriggerSmartOfflineSync(false)
            }
        }
    }

    private fun isRemoteAlbumCollection(id: String, kindLabel: String): Boolean {
        val trimmed = id.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("deezer:album:") ||
            lower.startsWith("tidal:album:") ||
            lower.startsWith("qobuz:album:") ||
            trimmed.startsWith("MPREb_") ||
            trimmed.startsWith("OLAK5uy_")
        ) {
            return true
        }
        val kindLower = kindLabel.trim().lowercase(Locale.ROOT)
        return kindLower == "album" || kindLower == "albüm" || kindLower == "альбом" ||
            kindLower == "ep" || kindLower == "single" || kindLower == "tekli" || kindLower == "сингл"
    }

    fun toggleSaveExternalPlaylist(
        id: String,
        title: String,
        subtitle: String = "",
        coverUrl: String? = null,
        kindLabel: String = "",
    ) {
        val norm = normalizeCollectionId(id)
        if (norm.isBlank() || isOwnedEditablePlaylist(id)) return
        val s = stringsProvider()
        val isAlbum = isRemoteAlbumCollection(id, kindLabel)
        val cleanTitle = title.trim().ifBlank { if (isAlbum) s.albumLabel else s.playlistLabel }
        scope.launch(ioDispatcher) {
            var nowSaved = false
            val inSavedAlbums = _libraryState.value.savedAlbums.any { normalizeCollectionId(it.id) == norm }
            val updatedSaved = synchronized(storage.pinnedSavedLock) {
                val existsInSaved = storage.cachedSavedExternalPlaylists.any { normalizeCollectionId(it.id) == norm }
                val inPlaylists = _libraryState.value.playlists.any { normalizeCollectionId(it.id) == norm }
                val shouldRemove = inSavedAlbums || existsInSaved || inPlaylists
                val next = if (shouldRemove) {
                    nowSaved = false
                    storage.cachedSavedExternalPlaylists.filterNot { normalizeCollectionId(it.id) == norm }
                } else {
                    nowSaved = true
                    if (isAlbum) {
                        storage.cachedSavedExternalPlaylists
                    } else {
                        val entry = SavedExternalPlaylist(
                            id = id.trim(),
                            title = cleanTitle,
                            subtitle = subtitle.trim().ifBlank { s.playlistLabel },
                            coverUrl = coverUrl?.takeIf { it.isNotBlank() },
                            kindLabel = kindLabel.ifBlank { s.playlistLabel },
                            savedAtMs = System.currentTimeMillis(),
                        )
                        listOf(entry) + storage.cachedSavedExternalPlaylists
                    }
                }
                storage.cachedSavedExternalPlaylists = next
                storage.saveExternalPlaylistsLocked(next)
                next
            }
            putBounded(
                pendingSavedPlaylistOverrides,
                norm,
                nowSaved to System.currentTimeMillis(),
                MAX_PENDING_OVERRIDE_ENTRIES,
            )
            val savedIdSet = updatedSaved.mapTo(HashSet()) { normalizeCollectionId(it.id) }
            statusMessageFlow.value = if (nowSaved) s.addedToLibraryStatus(cleanTitle) else s.removedFromLibraryStatus(cleanTitle)
            _libraryState.update { state ->
                if (isAlbum) {
                    val nextAlbums = if (nowSaved) {
                        val card = AndroidHomeCard(
                            id = id.trim(),
                            title = cleanTitle,
                            subtitle = subtitle.trim().ifBlank { s.albumLabel },
                            thumbnailUrl = coverUrl?.takeIf { it.isNotBlank() },
                            kind = AndroidHomeCardKind.ALBUM,
                            track = null,
                        )
                        listOf(card) + state.savedAlbums.filterNot { normalizeCollectionId(it.id) == norm }
                    } else {
                        state.savedAlbums.filterNot { normalizeCollectionId(it.id) == norm }
                    }
                    state.copy(
                        savedAlbums = nextAlbums,
                        savedExternalPlaylistIds = savedIdSet,
                    )
                } else {
                    val remoteClean = state.playlists.filter { pl ->
                        val plNorm = normalizeCollectionId(pl.id)
                        !pl.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) &&
                            !pl.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) &&
                            plNorm !in state.savedExternalPlaylistIds &&
                            (nowSaved || plNorm != norm)
                    }
                    state.copy(
                        savedExternalPlaylistIds = savedIdSet,
                        playlists = mergePlaylistsWithLocal(remoteClean),
                    )
                }
            }
            val engine = catalogAuthProvider() ?: return@launch
            if (runCatching { engine.isSignedIn() }.getOrDefault(false)) {
                runSuspendCatching { engine.setPlaylistSaved(id, nowSaved) }
                    .onFailure { err ->
                        Log.w("SonataLibrary", "setPlaylistSaved($id, $nowSaved) remote sync failed: ${err.message}")
                    }
            }
        }
    }

    fun openPinnedCollection(entry: PinnedCollectionEntry) {
        if (entry.id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
            openDownloadsPlaylist()
        } else {
            openAlbumOrPlaylist(
                id = entry.id,
                title = entry.title,
                coverUrl = entry.coverUrl,
                subtitle = entry.subtitle,
                kindLabel = entry.kindLabel,
            )
        }
    }

    fun openPlaylist(playlist: AndroidPlaylist) {
        val s = stringsProvider()
        openCollectionById(
            id = playlist.id,
            title = playlist.name,
            coverUrl = playlist.thumbnailUrl,
            subtitle = if (playlist.isOwned) (accountProfileProvider()?.name ?: s.playlistLabel) else s.playlistLabel,
            kindLabel = s.playlistLabel,
        )
    }

    fun openDownloadsPlaylist() {
        val s = stringsProvider()
        val currentDownloads = downloadsProvider()
        val latestCover = currentDownloads.maxByOrNull { it.downloadedAtMs }?.coverUrl?.takeIf { it.isNotBlank() }
            ?: currentDownloads.firstOrNull { !it.coverUrl.isNullOrBlank() }?.coverUrl
        openCollectionById(
            id = SonataViewModel.DOWNLOADS_PLAYLIST_ID,
            title = s.downloads,
            coverUrl = latestCover,
            subtitle = s.offlineSongsCount(currentDownloads.size),
            kindLabel = s.offlineLibrary,
        )
    }

    override fun refreshOpenDownloadsCollectionIfVisible() {
        if (_detailState.value.collectionBrowseId != SonataViewModel.DOWNLOADS_PLAYLIST_ID) return
        val s = stringsProvider()
        val currentDownloads = downloadsProvider()
        val latestDownloadCover = currentDownloads.maxByOrNull { it.downloadedAtMs }?.coverUrl?.takeIf { it.isNotBlank() }
        val offlineTracks = applyCustomTrackOrder(
            currentDownloads.map(::downloadedRecordToTrack),
            storage.loadCustomPlaylistOrder(SonataViewModel.DOWNLOADS_PLAYLIST_ID),
        )
        val resolvedCover = latestDownloadCover
            ?: offlineTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
        syncCollectionMetadataToSavedAndPinned(
            id = SonataViewModel.DOWNLOADS_PLAYLIST_ID,
            title = s.downloads,
            subtitle = s.offlineSongsCount(offlineTracks.size),
            coverUrl = resolvedCover,
        )
        _detailState.update { d ->
            if (d.collectionBrowseId == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
                d.copy(
                    collectionTracks = offlineTracks,
                    collectionSubtitle = s.offlineSongsCount(offlineTracks.size),
                    collectionCoverUrl = resolvedCover,
                )
            } else {
                d
            }
        }
    }

    fun openAlbumOrPlaylist(
        id: String,
        title: String,
        coverUrl: String? = null,
        subtitle: String? = null,
        kindLabel: String? = null,
        year: String? = null,
    ) {
        val isAlbumKind = kindLabel.equals("Album", ignoreCase = true) ||
            kindLabel.equals(stringsProvider().albumLabel, ignoreCase = true)
        if (isSelfHostedId(id)) {
            if (isAlbumKind) {
                openServerAlbumById(
                    albumId = id,
                    albumTitle = title,
                    artistName = subtitle.orEmpty(),
                    coverUrl = coverUrl,
                    year = year,
                )
            } else {
                openCollectionById(id, title, coverUrl, subtitle, kindLabel, year)
            }
            return
        }
        if (isAlbumKind &&
            !id.startsWith("MPRE") &&
            !id.startsWith("OLAK") &&
            !id.startsWith("VL") &&
            !id.startsWith("PL")
        ) {
            openAlbum(
                albumId = id,
                albumTitle = title,
                artistName = subtitle.orEmpty(),
                coverUrl = coverUrl,
                year = year,
            )
            return
        }
        openCollectionById(id, title, coverUrl, subtitle, kindLabel, year)
    }

    fun openAlbum(
        albumId: String,
        albumTitle: String,
        artistName: String = "",
        coverUrl: String? = null,
        year: String? = null,
    ) {
        val s = stringsProvider()
        val cleanId = albumId.trim()
        val cleanTitle = albumTitle.trim()
        if (isSelfHostedId(cleanId)) {
            openServerAlbumById(
                albumId = cleanId,
                albumTitle = cleanTitle.ifBlank { s.albumLabel },
                artistName = artistName,
                coverUrl = coverUrl,
                year = year,
            )
            return
        }
        if (cleanId.startsWith("MPRE") ||
            cleanId.startsWith("OLAK") ||
            cleanId.startsWith("VL") ||
            cleanId.startsWith("PL")
        ) {
            openCollectionById(
                id = cleanId,
                title = cleanTitle.ifBlank { s.albumLabel },
                coverUrl = coverUrl,
                subtitle = artistName.takeIf { it.isNotBlank() },
                kindLabel = s.albumLabel,
                year = year,
            )
            return
        }
        if (cleanTitle.isBlank()) {
            if (artistName.isNotBlank()) openArtist("", artistName)
            return
        }
        onCancelPrefetch()
        val albumCacheKey = "${cleanTitle.lowercase()}|${artistName.lowercase()}"
        albumBrowseIdCache[albumCacheKey]?.let { cachedAlbumId ->
            openCollectionById(
                id = cachedAlbumId,
                title = cleanTitle,
                coverUrl = coverUrl,
                subtitle = artistName.takeIf { sub -> sub.isNotBlank() },
                kindLabel = s.albumLabel,
                year = year,
            )
            return
        }
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: run {
                _detailState.update { it.copy(loading = false) }
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            onClearMoodCategory()
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionTitle = cleanTitle,
                    collectionCoverUrl = coverUrl,
                    collectionSubtitle = artistName.takeIf { sub -> sub.isNotBlank() },
                    collectionKindLabel = s.albumLabel,
                    collectionYear = year,
                    collectionTracks = emptyList(),
                    loading = true,
                )
            }
            statusMessageFlow.value = s.openingNamedStatus(cleanTitle)
            val resolvedId = runSuspendCatching {
                engine.resolveAlbumBrowseId(cleanTitle, artistName)
            }.getOrNull()
            if (!resolvedId.isNullOrBlank()) {
                putBounded(albumBrowseIdCache, albumCacheKey, resolvedId, MAX_ARTIST_CARD_CACHE_ENTRIES)
                openCollectionById(
                    id = resolvedId,
                    title = cleanTitle,
                    coverUrl = coverUrl,
                    subtitle = artistName.takeIf { sub -> sub.isNotBlank() },
                    kindLabel = s.albumLabel,
                    year = year,
                )
            } else {
                _detailState.update {
                    it.copy(loading = false, collectionTitle = null, collectionTracks = emptyList())
                }
                onSearchFallback(listOf(cleanTitle, artistName).filter { part -> part.isNotBlank() }.joinToString(" "))
            }
        }
    }

    override fun openServerAlbumById(
        albumId: String,
        albumTitle: String,
        artistName: String,
        coverUrl: String?,
        year: String?,
    ) {
        val s = stringsProvider()
        collectionJob?.cancel()
        collectionJob = scope.launch(ioDispatcher) {
            onClearMoodCategory()
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionBrowseId = albumId,
                    collectionTitle = albumTitle,
                    collectionCoverUrl = coverUrl,
                    collectionSubtitle = artistName.takeIf { sub -> sub.isNotBlank() },
                    collectionKindLabel = s.albumLabel,
                    collectionYear = year,
                    collectionTracks = emptyList(),
                    loading = true,
                )
            }
            statusMessageFlow.value = s.loadingNamedStatus(albumTitle)
            if (albumId.startsWith("smb:")) {
                val srvId = albumId.removePrefix("smb:").substringBefore(':')
                val srv = serversProvider().firstOrNull { it.id == srvId }
                if (srv != null) {
                    runSuspendCatching { SmbClient.getAlbumTracks(srv, albumId) }
                        .onSuccess { tracks ->
                            _detailState.update { it.copy(loading = false, collectionTracks = tracks) }
                            statusMessageFlow.value = s.tracksInCollectionStatus(tracks.size, albumTitle)
                        }
                        .onFailure { err ->
                            _detailState.update { it.copy(loading = false) }
                            statusMessageFlow.value = s.collectionErrorStatus(err.message.orEmpty())
                        }
                    return@launch
                }
            }
            val engine = serversGatewayProvider() ?: run {
                _detailState.update { it.copy(loading = false) }
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            runSuspendCatching { engine.getServerAlbum(albumId) }
                .onSuccess { detail ->
                    val resolvedCover = detail.coverUrl ?: coverUrl
                    val resolvedTitle = detail.title.ifBlank { albumTitle }
                    val resolvedSubtitle = detail.subtitle.ifBlank { artistName }.takeIf { it.isNotBlank() }
                    _detailState.update {
                        it.copy(
                            loading = false,
                            collectionBrowseId = detail.id,
                            collectionTitle = resolvedTitle,
                            collectionCoverUrl = resolvedCover,
                            collectionSubtitle = resolvedSubtitle,
                            collectionYear = detail.year ?: year,
                            collectionTracks = detail.tracks,
                        )
                    }
                    statusMessageFlow.value = s.tracksInCollectionStatus(detail.tracks.size, resolvedTitle)
                }
                .onFailure { err ->
                    _detailState.update { it.copy(loading = false) }
                    statusMessageFlow.value = s.collectionErrorStatus(err.message.orEmpty())
                }
        }
    }

    override fun openArtist(browseId: String, name: String) {
        val cleanBrowseId = browseId.trim()
        val rawName = name.trim().ifBlank { cleanBrowseId.substringAfter(":artist:", "").trim() }
        if (cleanBrowseId.isBlank() && rawName.isBlank()) return
        onCancelPrefetch()

        val isPersonalOnly = preferences.state.value.personalOnlyMode
        val isPersonalArtistRequest = isPersonalOnly ||
            isPersonalTrackId(cleanBrowseId) ||
            cleanBrowseId.startsWith("personal:artist:")
        val preferPersonalFirst = isPersonalArtistRequest ||
            (cleanBrowseId.isBlank() && activeTrackProvider()?.id?.let { isPersonalTrackId(it) } == true)

        val canonicalBrowseId = canonicalArtistSubscriptionKey(cleanBrowseId)
        val cached = if (!isPersonalArtistRequest) {
            (if (isRemoteArtistId(canonicalBrowseId)) getCachedArtistPage(canonicalBrowseId) else null)
                ?: (if (isRemoteArtistId(cleanBrowseId)) getCachedArtistPage(cleanBrowseId) else null)
                ?: rawName.takeIf { it.isNotBlank() }?.let { getCachedArtistPage("name:$it") }
        } else {
            null
        }
        if (cached != null) {
            val cacheKey = canonicalArtistSubscriptionKey(cached.id, cached.channelId)
            val mergedSubscribed = resolveProviderArtistSubscriptionState(
                canonicalKey = cacheKey,
                remoteIsSubscribed = cached.isSubscribed,
                signedIn = signedInProvider(),
            )
            val resolvedCached = cached.copy(isSubscribed = mergedSubscribed)
            onClearMoodCategory()
            _detailState.update {
                it.copy(
                    collectionBrowseId = null,
                    collectionTitle = null,
                    collectionTracks = emptyList(),
                    artistLoading = false,
                    artistPage = resolvedCached,
                )
            }
            statusMessageFlow.value = resolvedCached.name
            onPrefetchTracks(resolvedCached.popularTracks.take(2), 1_000L)
            return
        }

        val s = stringsProvider()
        val placeholderKey = canonicalArtistSubscriptionKey(cleanBrowseId)
        val placeholderSubscribed = placeholderKey.isNotBlank() &&
            placeholderKey in _libraryState.value.subscribedArtistIds
        artistJob?.cancel()
        artistJob = scope.launch(ioDispatcher) {
            onClearMoodCategory()
            _detailState.update {
                it.copy(
                    collectionBrowseId = null,
                    collectionTitle = null,
                    collectionTracks = emptyList(),
                    artistLoading = true,
                    artistPage = AndroidArtistPage(
                        id = cleanBrowseId,
                        channelId = canonicalBrowseId.takeIf { id -> id.startsWith("UC") },
                        isSubscribed = placeholderSubscribed,
                        name = rawName.ifBlank { s.artistDefault },
                        subtitle = "",
                        description = null,
                        subscribers = null,
                        monthlyListeners = null,
                        thumbnailUrl = null,
                        shufflePlaylistId = null,
                        radioPlaylistId = null,
                        latestRelease = null,
                        popularTracks = emptyList(),
                        releases = emptyList(),
                        relatedArtists = emptyList(),
                    ),
                )
            }
            statusMessageFlow.value = s.loadingNamedStatus(rawName.ifBlank { s.artistDefault })

            if (preferPersonalFirst) {
                val personalPage = runSuspendCatching { buildPersonalArtistPage(cleanBrowseId, rawName) }.getOrNull()
                if (personalPage != null) {
                    _detailState.update { it.copy(artistLoading = false, artistPage = personalPage) }
                    statusMessageFlow.value = personalPage.name
                    return@launch
                }
                if (isPersonalOnly || isPersonalArtistRequest) {
                    _detailState.update { it.copy(artistLoading = false, artistPage = null) }
                    return@launch
                }
            }

            // Disk SWR fast-path for Artist pages after app restart
            val providerKey = activeProviderKeyProvider()
            val signedInHint = signedInProvider()
            val langCode = currentLangCode()
            val diskLookupKey = canonicalBrowseId.takeIf(::isRemoteArtistId)
                ?: cleanBrowseId.takeIf(::isRemoteArtistId)
                ?: rawName.takeIf { it.isNotBlank() }?.let { "name:${it.lowercase()}" }
            val pageStore = HomeFeedSwrCache.storeOrNull()
            val artistStoreKey = diskLookupKey?.let { key ->
                PageCacheStore.buildKey(providerKey, signedInHint, langCode, PageCacheKind.ARTIST, key)
            }
            var renderedFromStaleCache = false
            if (pageStore != null && artistStoreKey != null) {
                val entry = pageStore.get(artistStoreKey, PageCacheKind.ARTIST)
                val cachedArtist = entry?.let { PageCacheCodecs.decodeArtistPage(it.payload) }
                if (cachedArtist != null) {
                    val cacheKey = canonicalArtistSubscriptionKey(cachedArtist.id, cachedArtist.channelId)
                    val mergedSubscribed = resolveProviderArtistSubscriptionState(
                        canonicalKey = cacheKey,
                        remoteIsSubscribed = cachedArtist.isSubscribed,
                        signedIn = signedInHint,
                    )
                    val resolvedCachedArtist = cachedArtist.copy(isSubscribed = mergedSubscribed)
                    if (resolvedCachedArtist.id.isNotBlank()) {
                        artistPageCache.put(resolvedCachedArtist.id.trim().lowercase(), resolvedCachedArtist)
                    }
                    if (resolvedCachedArtist.name.isNotBlank()) {
                        artistPageCache.put("name:${resolvedCachedArtist.name.trim().lowercase()}", resolvedCachedArtist)
                    }
                    _detailState.update { it.copy(artistLoading = false, artistPage = resolvedCachedArtist) }
                    statusMessageFlow.value = resolvedCachedArtist.name
                    if (entry?.freshness == CacheFreshness.FRESH) {
                        onPrefetchTracks(resolvedCachedArtist.popularTracks.take(2), 1_000L)
                        return@launch
                    }
                    renderedFromStaleCache = true
                }
            } else {
                val diskCached = diskLookupKey?.let { key ->
                    HomeFeedSwrCache.loadArtistPageSwr(cacheDirProvider?.invoke(), key, providerKey)
                }
                if (diskCached != null) {
                    val (savedAtMs, cachedArtist) = diskCached
                    val cacheKey = canonicalArtistSubscriptionKey(cachedArtist.id, cachedArtist.channelId)
                    val mergedSubscribed = resolveProviderArtistSubscriptionState(
                        canonicalKey = cacheKey,
                        remoteIsSubscribed = cachedArtist.isSubscribed,
                        signedIn = signedInHint,
                    )
                    val resolvedCachedArtist = cachedArtist.copy(isSubscribed = mergedSubscribed)
                    putCachedArtistPage(resolvedCachedArtist, rawName)
                    _detailState.update { it.copy(artistLoading = false, artistPage = resolvedCachedArtist) }
                    statusMessageFlow.value = resolvedCachedArtist.name
                    if ((System.currentTimeMillis() - savedAtMs) <= ARTIST_CACHE_TTL_MS) {
                        return@launch
                    }
                    renderedFromStaleCache = true
                }
            }

            val engine = catalogAuthProvider() ?: run {
                _detailState.update { it.copy(artistLoading = false) }
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            val signedIn = runCatching { engine.isSignedIn() }.getOrDefault(false)
            val coalesceKey = artistStoreKey ?: (canonicalBrowseId.ifBlank { rawName })
            val result = runSuspendCatching {
                artistCoalescer.getOrAwait(coalesceKey) {
                    if (isRemoteArtistId(canonicalBrowseId)) engine.fetchArtistPage(canonicalBrowseId)
                    else engine.fetchArtistByName(rawName)
                }
            }
            result
                .onSuccess { page ->
                    val key = canonicalArtistSubscriptionKey(page.id, page.channelId)
                    val resolvedSubscribed = resolveProviderArtistSubscriptionState(
                        canonicalKey = key,
                        remoteIsSubscribed = page.isSubscribed,
                        signedIn = signedIn,
                    )
                    val resolvedPage = page.copy(
                        channelId = page.channelId ?: key.takeIf { it.startsWith("UC") },
                        isSubscribed = resolvedSubscribed,
                    )
                    val nextSubscribedIds = if (signedIn && isRemoteArtistId(key)) {
                        if (resolvedSubscribed) _libraryState.value.subscribedArtistIds + key
                        else _libraryState.value.subscribedArtistIds - key
                    } else {
                        _libraryState.value.subscribedArtistIds
                    }
                    if (nextSubscribedIds != _libraryState.value.subscribedArtistIds) {
                        persistSubscribedArtists(nextSubscribedIds)
                    }
                    val artistChanged = putCachedArtistPageReturningChanged(resolvedPage, rawName)
                    _libraryState.update { it.copy(subscribedArtistIds = nextSubscribedIds) }
                    if (!renderedFromStaleCache || artistChanged) {
                        _detailState.update { it.copy(artistLoading = false, artistPage = resolvedPage) }
                        statusMessageFlow.value = resolvedPage.name
                        onPrefetchTracks(resolvedPage.popularTracks.take(2), 1_200L)
                    }
                }
                .onFailure { err ->
                    if (renderedFromStaleCache) {
                        _detailState.update { it.copy(artistLoading = false) }
                        return@onFailure
                    }
                    val personalFallback = runSuspendCatching { buildPersonalArtistPage(cleanBrowseId, rawName) }.getOrNull()
                    if (personalFallback != null) {
                        _detailState.update { it.copy(artistLoading = false, artistPage = personalFallback) }
                        statusMessageFlow.value = personalFallback.name
                    } else if (!isRemoteArtistId(cleanBrowseId) && rawName.isNotBlank()) {
                        _detailState.update { it.copy(artistLoading = false, artistPage = null) }
                        onSearchFallback(rawName)
                    } else {
                        _detailState.update { it.copy(artistLoading = false) }
                        statusMessageFlow.value = s.artistErrorStatus(err.message.orEmpty())
                    }
                }
        }
    }

    private suspend fun buildPersonalArtistPage(
        cleanBrowseId: String,
        cleanName: String,
    ): AndroidArtistPage? {
        val targetName = cleanName.ifBlank { cleanBrowseId.substringAfter(":artist:", "") }.trim()
        val preferredSrvId = if (cleanBrowseId.startsWith("smb:") ||
            cleanBrowseId.startsWith("jellyfin:") ||
            cleanBrowseId.startsWith("subsonic:") ||
            cleanBrowseId.startsWith("webdav:")
        ) {
            cleanBrowseId.substringAfter(':').substringBefore(':')
        } else {
            null
        }
        if (targetName.isBlank() && preferredSrvId.isNullOrBlank()) return null

        val srcStrings = sourcesStrings(preferences.state.value.appLanguage)
        val enabledServers = serversProvider()
            .filter { it.enabled }
            .sortedByDescending { it.id == preferredSrvId }
        val serverSnapshots = serverSourceSnapshotsProvider()

        var resolvedName = targetName
        var metaAvatar: String? = null
        var metaBio: String? = null
        var metaSubtitle: String? = null
        val collectedTracks = ArrayList<AndroidTrack>()
        val collectedAlbums = ArrayList<AndroidHomeCard>()
        val collectedRelated = ArrayList<AndroidHomeCard>()

        for (srv in enabledServers.filter { it.kind == AndroidServerKind.SMB }) {
            val profile = runSuspendCatching { SmbClient.fetchArtistProfile(srv, resolvedName) }.getOrNull() ?: continue
            if (resolvedName.isBlank()) resolvedName = profile.name
            if (metaAvatar == null) metaAvatar = profile.avatarUrl
            if (metaBio == null) metaBio = profile.bio
            if (metaSubtitle == null) metaSubtitle = profile.subtitle
            collectedAlbums.addAll(profile.albums)
            collectedTracks.addAll(profile.tracks)
            collectedRelated.addAll(profile.relatedArtists)
        }

        val otherServers = enabledServers.filter { it.kind != AndroidServerKind.SMB }
        if (otherServers.isNotEmpty()) {
            val catalogAuth = catalogAuthProvider()
            val serversGate = serversGatewayProvider()
            if (catalogAuth != null && cleanBrowseId.startsWith("webdav:")) {
                val webdavArtist = runSuspendCatching { catalogAuth.fetchArtistPage(cleanBrowseId) }.getOrNull()
                if (webdavArtist != null) {
                    if (resolvedName.isBlank()) resolvedName = webdavArtist.name
                    if (metaAvatar == null) metaAvatar = webdavArtist.thumbnailUrl
                    if (metaBio == null) metaBio = webdavArtist.description
                    if (metaSubtitle == null && webdavArtist.subtitle.isNotBlank()) metaSubtitle = webdavArtist.subtitle
                    collectedAlbums.addAll(webdavArtist.releases)
                    collectedTracks.addAll(webdavArtist.popularTracks)
                    collectedRelated.addAll(webdavArtist.relatedArtists)
                }
            }
            for (srv in otherServers) {
                if (catalogAuth != null && srv.kind == AndroidServerKind.WEB_DAV && resolvedName.isNotBlank()) {
                    val webdavId = "webdav:${srv.id}:artist:$resolvedName"
                    if (webdavId != cleanBrowseId) {
                        val webdavArtist = runSuspendCatching { catalogAuth.fetchArtistPage(webdavId) }.getOrNull()
                        if (webdavArtist != null) {
                            if (metaAvatar == null) metaAvatar = webdavArtist.thumbnailUrl
                            if (metaBio == null) metaBio = webdavArtist.description
                            if (metaSubtitle == null && webdavArtist.subtitle.isNotBlank()) metaSubtitle = webdavArtist.subtitle
                            collectedAlbums.addAll(webdavArtist.releases)
                            collectedTracks.addAll(webdavArtist.popularTracks)
                            collectedRelated.addAll(webdavArtist.relatedArtists)
                            continue
                        }
                    }
                }
                val snap = serverSnapshots[srv.id]
                if (snap != null) {
                    collectedTracks.addAll(snap.tracks.filter { it.artist.equals(resolvedName, ignoreCase = true) })
                    collectedAlbums.addAll(
                        snap.albums.filter {
                            it.subtitle.equals(resolvedName, ignoreCase = true) ||
                                it.title.equals(resolvedName, ignoreCase = true)
                        },
                    )
                    val matchedArtistCard = snap.artists.firstOrNull {
                        it.title.equals(resolvedName, ignoreCase = true) || it.id == cleanBrowseId
                    }
                    if (metaAvatar == null && !matchedArtistCard?.thumbnailUrl.isNullOrBlank()) {
                        metaAvatar = matchedArtistCard?.thumbnailUrl
                    }
                    collectedRelated.addAll(snap.artists.filterNot { it.title.equals(resolvedName, ignoreCase = true) })
                }
                if (serversGate != null && srv.id == preferredSrvId && cleanBrowseId.isNotBlank()) {
                    val directAlbums = runSuspendCatching {
                        serversGate.listServerAlbums(srv.id, null, cleanBrowseId)
                    }.getOrDefault(emptyList())
                    collectedAlbums.addAll(directAlbums)
                }
            }
        }

        if (preferences.state.value.localMusicEnabled) {
            val localLib = localMusicLibraryProvider()
            val localTracks = localLib.tracks
                .filter { it.artist.equals(resolvedName, ignoreCase = true) }
                .map { it.toAndroidTrack() }
            collectedTracks.addAll(localTracks)
            localLib.albums
                .filter {
                    it.artist.equals(resolvedName, ignoreCase = true) ||
                        it.tracks.any { tr -> tr.artist.equals(resolvedName, ignoreCase = true) }
                }
                .forEach { alb ->
                    collectedAlbums += AndroidHomeCard(
                        kind = AndroidHomeCardKind.ALBUM,
                        id = alb.id,
                        title = alb.title,
                        subtitle = alb.artist,
                        thumbnailUrl = alb.albumArtUri,
                        track = alb.tracks.firstOrNull()?.toAndroidTrack(),
                    )
                }
        }

        val distinctTracks = collectedTracks.distinctBy { it.id }
        val distinctAlbums = collectedAlbums.distinctBy { it.id }
        val distinctRelated = collectedRelated.distinctBy { it.title.lowercase() }.take(12)
        if (distinctTracks.isEmpty() && distinctAlbums.isEmpty() && metaAvatar == null && metaBio == null) {
            return null
        }

        val displayName = resolvedName.ifBlank { stringsProvider().artistDefault }
        val fallbackSubtitle = listOfNotNull(
            distinctAlbums.size.takeIf { it > 0 }?.let { stringsProvider().servers.serverAlbumsCount(it) },
            distinctTracks.size.takeIf { it > 0 }?.let { srcStrings.localTracksCount(it) },
        ).joinToString(" · ")
        val heroArt = metaAvatar
            ?: distinctAlbums.firstNotNullOfOrNull { it.thumbnailUrl }
            ?: distinctTracks.firstNotNullOfOrNull { it.thumbnailUrl }

        val personalId = cleanBrowseId.ifBlank { "personal:artist:$displayName" }
        val personalKey = canonicalArtistSubscriptionKey(personalId)
        return AndroidArtistPage(
            id = personalId,
            channelId = null,
            isSubscribed = personalKey in _libraryState.value.subscribedArtistIds,
            name = displayName,
            subtitle = metaSubtitle?.takeIf { it.isNotBlank() } ?: fallbackSubtitle,
            description = metaBio,
            subscribers = null,
            monthlyListeners = null,
            thumbnailUrl = heroArt,
            shufflePlaylistId = null,
            radioPlaylistId = null,
            latestRelease = distinctAlbums.firstOrNull(),
            popularTracks = distinctTracks,
            releases = distinctAlbums,
            relatedArtists = distinctRelated,
        )
    }

    fun openCard(card: AndroidHomeCard, shelfTracks: List<AndroidTrack> = emptyList()) {
        when (card.kind) {
            AndroidHomeCardKind.SONG, AndroidHomeCardKind.VIDEO -> {
                card.track?.let { track ->
                    val queueSource = shelfTracks.ifEmpty { listOf(track) }
                    onPlayTrack(track, queueSource, false, null, null, card.kind == AndroidHomeCardKind.VIDEO)
                }
            }
            AndroidHomeCardKind.MOOD -> onOpenMoodCategory(card.title, card.id, "")
            AndroidHomeCardKind.PLAYLIST, AndroidHomeCardKind.ALBUM -> {
                val s = stringsProvider()
                val kind = if (card.kind == AndroidHomeCardKind.ALBUM) s.albumLabel else s.playlistLabel
                val year = SonataViewModel.YEAR_REGEX.find(card.subtitle)?.value
                openCollectionById(
                    id = card.id,
                    title = card.title,
                    coverUrl = card.thumbnailUrl,
                    subtitle = card.subtitle.ifBlank { null },
                    kindLabel = kind,
                    year = year,
                )
            }
            AndroidHomeCardKind.ARTIST -> openArtist(card.id, card.title)
        }
    }

    fun openCollectionById(
        id: String,
        title: String,
        coverUrl: String? = null,
        subtitle: String? = null,
        kindLabel: String? = null,
        year: String? = null,
    ) {
        val s = stringsProvider()
        onCancelPrefetch()
        onClearMoodCategory()
        if (id == SonataViewModel.DISLIKED_PLAYLIST_ID) {
            val disliked = _libraryState.value.dislikedTracks
            val resolvedCover = coverUrl ?: disliked.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionBrowseId = id,
                    collectionTitle = s.dislikedSongs,
                    collectionCoverUrl = resolvedCover,
                    collectionSubtitle = s.tracksCount(disliked.size),
                    collectionKindLabel = s.playlistLabel,
                    collectionYear = null,
                    collectionTracks = disliked,
                    loading = false,
                )
            }
            statusMessageFlow.value = s.tracksInCollectionStatus(disliked.size, s.dislikedSongs)
            return
        }
        if (id == SonataViewModel.DOWNLOADS_PLAYLIST_ID) {
            val currentDownloads = downloadsProvider()
            val latestDownloadCover = currentDownloads.maxByOrNull { it.downloadedAtMs }?.coverUrl?.takeIf { it.isNotBlank() }
            val offlineTracks = applyCustomTrackOrder(
                currentDownloads.map(::downloadedRecordToTrack),
                storage.loadCustomPlaylistOrder(id),
            )
            val resolvedCover = coverUrl ?: latestDownloadCover ?: offlineTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl
            syncCollectionMetadataToSavedAndPinned(
                id = id,
                title = s.downloads,
                subtitle = s.offlineSongsCount(offlineTracks.size),
                coverUrl = resolvedCover,
            )
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionBrowseId = id,
                    collectionTitle = s.downloads,
                    collectionCoverUrl = resolvedCover,
                    collectionSubtitle = s.offlineSongsCount(offlineTracks.size),
                    collectionKindLabel = s.offlineLibrary,
                    collectionYear = null,
                    collectionTracks = offlineTracks,
                    loading = false,
                )
            }
            statusMessageFlow.value = s.downloadedSongsCount(offlineTracks.size)
            return
        }
        if (id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)) {
            val cachedPl = _libraryState.value.personalPlaylists.firstOrNull { it.id == id }
            if (cachedPl != null) {
                val pTracks = cachedPl.tracks
                val srcLabel = sourcesStrings(preferences.state.value.appLanguage).personalPlaylistsTitle
                _detailState.update {
                    it.copy(
                        artistPage = null,
                        artistLoading = false,
                        collectionBrowseId = id,
                        collectionTitle = cachedPl.name,
                        collectionCoverUrl = coverUrl ?: pTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                        collectionSubtitle = s.offlinePlaylistSongsCount(pTracks.size),
                        collectionKindLabel = kindLabel ?: srcLabel,
                        collectionYear = year,
                        collectionTracks = pTracks,
                        loading = false,
                    )
                }
                statusMessageFlow.value = s.tracksInCollectionStatus(pTracks.size, cachedPl.name)
                onReconcileSyncedCollection(id, pTracks)
                return
            }
        }
        if (id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX)) {
            val localTracks = getLocalPlaylistTracks(id)
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionBrowseId = id,
                    collectionTitle = title,
                    collectionCoverUrl = coverUrl ?: localTracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
                    collectionSubtitle = s.offlinePlaylistSongsCount(localTracks.size),
                    collectionKindLabel = kindLabel ?: s.offlinePlaylist,
                    collectionYear = year,
                    collectionTracks = localTracks,
                    loading = false,
                )
            }
            statusMessageFlow.value = s.tracksInCollectionStatus(localTracks.size, title)
            return
        }
        if (id.startsWith("local:album:")) {
            val localLib = localMusicLibraryProvider()
            val alb = localLib.albums.firstOrNull { it.id == id }
            val albTracks = alb?.tracks?.map { it.toAndroidTrack() }
                ?: localLib.tracks
                    .filter { it.toAndroidTrack().albumId == id }
                    .map { it.toAndroidTrack() }
            val resolvedTitle = alb?.title ?: title
            val resolvedCover = coverUrl ?: alb?.albumArtUri ?: albTracks.firstOrNull()?.thumbnailUrl
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionBrowseId = id,
                    collectionTitle = resolvedTitle,
                    collectionCoverUrl = resolvedCover,
                    collectionSubtitle = subtitle ?: alb?.artist ?: s.albumLabel,
                    collectionKindLabel = kindLabel ?: s.albumLabel,
                    collectionYear = year,
                    collectionTracks = albTracks,
                    loading = false,
                )
            }
            statusMessageFlow.value = s.tracksInCollectionStatus(albTracks.size, resolvedTitle)
            return
        }
        collectionJob?.cancel()
        val canUsePageCache = !id.startsWith("smb:") && !isSelfHostedId(id)
        val cacheKind = if (isRemoteAlbumCollection(id, kindLabel.orEmpty())) {
            PageCacheKind.ALBUM
        } else {
            PageCacheKind.PLAYLIST
        }
        val providerKey = activeProviderKeyProvider()
        val signedInHint = signedInProvider()
        val langCode = currentLangCode()
        val pageStore = HomeFeedSwrCache.storeOrNull()
        val collectionStoreKey = if (canUsePageCache) {
            PageCacheStore.buildKey(
                provider = providerKey,
                signedIn = signedInHint,
                langCode = langCode,
                kind = cacheKind,
                id = normalizeCollectionId(id).ifBlank { id.trim() },
            )
        } else {
            null
        }
        val storeEntry = collectionStoreKey?.let { key -> pageStore?.get(key, cacheKind) }
        val storeSnap = storeEntry?.let { PageCacheCodecs.decodeCollectionDetail(it.payload) }
            ?.takeIf { it.tracks.isNotEmpty() }

        val cachedCollection = autoPlaylistTracksCache[id]
        val hasRamCache = !cachedCollection.isNullOrEmpty()
        val hasCachedTracks = hasRamCache || storeSnap != null
        val fetchedAgeMs = SystemClock.elapsedRealtime() - (collectionFetchedAtMs[id] ?: 0L)
        if (hasCachedTracks) {
            val cachedTracks = if (hasRamCache) cachedCollection!! else storeSnap!!.tracks
            if (!hasRamCache && storeSnap != null) {
                putAutoPlaylistTracks(id, cachedTracks)
            }
            val firstCachedCover = cachedTracks.firstNotNullOfOrNull { resolveTrackCoverUrl(it) }
            val resolvedCover = coverUrl ?: storeSnap?.coverUrl ?: firstCachedCover
            val resolvedTitle = title.ifBlank { storeSnap?.title.orEmpty() }
            val resolvedSubtitle = subtitle ?: storeSnap?.subtitle?.takeIf { it.isNotBlank() }
            val resolvedKind = kindLabel ?: storeSnap?.kindLabel?.takeIf { it.isNotBlank() }
            val resolvedYear = year ?: storeSnap?.year
            _detailState.update {
                it.copy(
                    artistPage = null,
                    artistLoading = false,
                    collectionBrowseId = id,
                    collectionTitle = resolvedTitle,
                    collectionCoverUrl = resolvedCover,
                    collectionSubtitle = resolvedSubtitle,
                    collectionKindLabel = resolvedKind,
                    collectionYear = resolvedYear,
                    collectionTracks = cachedTracks,
                    loading = false,
                )
            }
            statusMessageFlow.value = s.tracksInCollectionStatus(cachedTracks.size, resolvedTitle)
            onPrefetchTracks(cachedTracks.take(2), 1_000L)
            if ((hasRamCache && fetchedAgeMs in 0..120_000L) || storeEntry?.freshness == CacheFreshness.FRESH) {
                return
            }
        }
        collectionJob = scope.launch(ioDispatcher) {
            if (id.startsWith("smb:")) {
                val srvId = id.removePrefix("smb:").substringBefore(':')
                val srv = serversProvider().firstOrNull { it.id == srvId }
                if (srv == null && serversGatewayProvider() == null) {
                    _detailState.update { it.copy(loading = false) }
                    statusMessageFlow.value = engineUnavailableMessage()
                    return@launch
                }
            } else if (isSelfHostedId(id)) {
                if (serversGatewayProvider() == null) {
                    _detailState.update { it.copy(loading = false) }
                    statusMessageFlow.value = engineUnavailableMessage()
                    return@launch
                }
            } else if (catalogAuthProvider() == null) {
                _detailState.update { it.copy(loading = false) }
                statusMessageFlow.value = engineUnavailableMessage()
                return@launch
            }
            if (!hasCachedTracks) {
                _detailState.update {
                    it.copy(
                        artistPage = null,
                        artistLoading = false,
                        collectionBrowseId = id,
                        collectionTitle = title,
                        collectionCoverUrl = coverUrl,
                        collectionSubtitle = subtitle,
                        collectionKindLabel = kindLabel,
                        collectionYear = year,
                        collectionTracks = emptyList(),
                        loading = true,
                    )
                }
                statusMessageFlow.value = s.loadingNamedStatus(title)
            }
            runSuspendCatching {
                if (id.startsWith("smb:")) {
                    val srvId = id.removePrefix("smb:").substringBefore(':')
                    val srv = serversProvider().firstOrNull { it.id == srvId }
                    if (srv != null) SmbClient.getAlbumTracks(srv, id)
                    else serversGatewayProvider()!!.getServerPlaylistTracks(id)
                } else if (isSelfHostedId(id)) {
                    serversGatewayProvider()!!.getServerPlaylistTracks(id)
                } else {
                    collectionCoalescer.getOrAwait(collectionStoreKey ?: id) {
                        catalogAuthProvider()!!.fetchCollectionTracks(id)
                    }
                }
            }.onSuccess { rawTracks ->
                collectionFetchedAtMs[id] = SystemClock.elapsedRealtime()
                val firstLiveTrackCover = rawTracks.firstNotNullOfOrNull { resolveTrackCoverUrl(it) }
                val fallbackCover = if (isLikedMusicPlaylistId(id)) {
                    firstLiveTrackCover ?: coverUrl
                } else {
                    coverUrl ?: firstLiveTrackCover
                }
                val rawBackfilled = SonataViewModel.backfillCollectionTracks(
                    rawTracks = rawTracks,
                    id = id,
                    title = title,
                    subtitle = subtitle,
                    coverUrl = fallbackCover,
                )
                val tracks = applyCustomTrackOrder(rawBackfilled, storage.loadCustomPlaylistOrder(id))
                val effectiveTracks = if (isLikedMusicPlaylistId(id)) {
                    val reconciled = reconcileRemoteLikedTracks(tracks)
                    updateLatestLikedCover(
                        reconciled.firstNotNullOfOrNull { resolveTrackCoverUrl(it) } ?: fallbackCover,
                        clearIfNull = reconciled.isEmpty(),
                    )
                    reconciled
                } else {
                    tracks
                }
                putAutoPlaylistTracks(id, effectiveTracks)
                effectiveTracks.forEach { t ->
                    if (t.id.isNotBlank()) {
                        putBounded(trackCollectionContext, t.id, id, MAX_TRACK_COLLECTION_CONTEXT_ENTRIES)
                    }
                }
                val resolvedHeaderCover = if (isLikedMusicPlaylistId(id)) {
                    fallbackCover ?: _detailState.value.collectionCoverUrl
                } else {
                    _detailState.value.collectionCoverUrl ?: fallbackCover
                }
                syncCollectionMetadataToSavedAndPinned(id, title, subtitle, resolvedHeaderCover)
                val collectionChanged = if (collectionStoreKey != null && effectiveTracks.isNotEmpty()) {
                    val payload = PageCacheCodecs.encodeCollectionDetail(
                        CollectionDetailCacheSnapshot(
                            id = id,
                            title = title,
                            subtitle = subtitle.orEmpty(),
                            coverUrl = resolvedHeaderCover,
                            kindLabel = kindLabel.orEmpty(),
                            year = year,
                            tracks = effectiveTracks,
                        ),
                    )
                    pageStore?.put(collectionStoreKey, cacheKind, providerKey, payload)?.changed ?: true
                } else {
                    true
                }
                if (!hasCachedTracks || collectionChanged || _detailState.value.collectionTracks != effectiveTracks) {
                    _detailState.update {
                        it.copy(
                            loading = false,
                            collectionBrowseId = id,
                            collectionTitle = title,
                            collectionCoverUrl = resolvedHeaderCover,
                            collectionTracks = effectiveTracks,
                        )
                    }
                    statusMessageFlow.value = s.tracksInCollectionStatus(effectiveTracks.size, title)
                    onPrefetchTracks(effectiveTracks.take(2), 1_500L)
                }
                onReconcileSyncedCollection(id, effectiveTracks)
            }.onFailure { err ->
                _detailState.update { it.copy(loading = false) }
                if (!hasCachedTracks) {
                    statusMessageFlow.value = s.collectionErrorStatus(err.message.orEmpty())
                }
            }
        }
    }

    override fun closeCollection() {
        _detailState.update {
            it.copy(
                collectionBrowseId = null,
                collectionTitle = null,
                collectionCoverUrl = null,
                collectionSubtitle = null,
                collectionKindLabel = null,
                collectionYear = null,
                collectionTracks = emptyList(),
                artistPage = null,
                artistLoading = false,
            )
        }
    }

    fun closeArtist() {
        _detailState.update { it.copy(artistPage = null, artistLoading = false) }
    }

    override fun clearSessionCachesAndState(isSignOut: Boolean) {
        artistPageCache.clear()
        resolvedArtistCardCache.clear()
        jioToYtmIdCache.clear()
        trackCollectionContext.clear()
        likedTracksCache = emptyList()
        pendingLikeOverrides.clear()
        pendingLikedTrackSnapshots.clear()
        pendingArtistSubscriptionOverrides.clear()
        pendingSavedPlaylistOverrides.clear()
        autoPlaylistTracksCache.clear()
        collectionFetchedAtMs.clear()
        albumBrowseIdCache.clear()
        HomeFeedSwrCache.storeOrNull()?.invalidateProvider(activeProviderKeyProvider())
        HomeFeedSwrCache.clearArtistsSwr(cacheDirProvider?.invoke())
        latestLikedCoverUrl = null
        synchronized(storage.pinnedSavedLock) {
            storage.cachedSavedExternalPlaylists = emptyList()
        }
        synchronized(storage.dislikedTracksLock) {
            storage.prefs.edit().remove(SonataViewModel.DISLIKED_TRACKS_PREFS_KEY).apply()
        }
        synchronized(storage.localLikedLock) {
            storage.prefs.edit().remove(SonataViewModel.LOCAL_LIKED_IDS_PREFS_KEY).apply()
        }
        storage.prefs.edit()
            .remove("last_liked_cover_url")
            .remove(SonataViewModel.SUBSCRIBED_ARTISTS_PREFS_KEY)
            .remove("saved_external_playlists_v1")
            .apply()
        if (isSignOut) {
            storage.clearAccountLastPlayedHistory(activeProviderKeyProvider())
        } else {
            storage.clearGuestLastPlayedHistory()
        }
        val visiblePinned = synchronized(storage.pinnedSavedLock) {
            filterPinnedForActiveProvider(storage.cachedPinnedCollections)
        }
        _lastPlayedTracks.value = emptyList()
        _libraryState.update {
            it.copy(
                likedTrackIds = emptySet(),
                subscribedArtistIds = emptySet(),
                dislikedTracks = emptyList(),
                dislikedTrackIds = emptySet(),
                pinnedCollections = visiblePinned,
                savedExternalPlaylistIds = emptySet(),
                ownedPlaylistIds = emptySet(),
                playlists = mergePlaylistsWithLocal(emptyList()),
                savedAlbums = emptyList(),
                followedArtists = emptyList(),
                lastPlayedTracks = emptyList(),
                recentArtistCards = emptyList(),
            )
        }
        _detailState.value = CollectionDetailUiState()
    }

    override fun onLanguageChanged() {
        artistPageCache.clear()
        resolvedArtistCardCache.clear()
        albumBrowseIdCache.clear()
        HomeFeedSwrCache.storeOrNull()?.invalidateKind(PageCacheKind.ARTIST)
        HomeFeedSwrCache.clearArtistsSwr(cacheDirProvider?.invoke())
    }

    fun onCleared() {
        listeningHistoryJob?.cancel()
        listeningHistoryJob = null
        artistJob?.cancel()
        artistJob = null
        collectionJob?.cancel()
        collectionJob = null
        playlistReorderWorkerJob?.cancel()
        playlistReorderWorkerJob = null
        playlistReorderChannel.close()
    }
}
