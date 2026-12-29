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
    internal val env: CoreControllerEnv,
    internal val slices: SharedStateSlices,
    internal val storage: PlaylistStorageAndHistory,
    internal val downloadsPort: DownloadsPort,
    internal val playbackActionsPort: PlaybackActionsPort,
    internal val searchExplorePort: SearchExplorePort,
    internal val ecosystemTelemetryPort: EcosystemTelemetryPort,
) : LibraryActionsPort, SessionLibraryTarget {
    internal val scope get() = env.scope
    internal val ioDispatcher get() = env.ioDispatcher
    internal val mainDispatcher get() = env.mainDispatcher
    internal val preferences get() = env.preferences
    internal val cacheDirProvider get() = env.cacheDirProvider
    internal val statusMessageFlow get() = env.statusMessage
    internal val _libraryState = MutableStateFlow(LibraryUiState())
    val libraryState: StateFlow<LibraryUiState> = _libraryState.asStateFlow()

    internal val _detailState = MutableStateFlow(CollectionDetailUiState())
    val detailState: StateFlow<CollectionDetailUiState> = _detailState.asStateFlow()

    internal val _lastPlayedTracks = MutableStateFlow<List<AndroidTrack>>(emptyList())
    val lastPlayedTracks: StateFlow<List<AndroidTrack>> = _lastPlayedTracks.asStateFlow()

    internal val artistPageCache = TimedBoundedCache<String, AndroidArtistPage>(
        maxEntries = MAX_ARTIST_PAGE_CACHE_ENTRIES,
        ttlMs = ARTIST_CACHE_TTL_MS,
    )
    internal val resolvedArtistCardCache = ConcurrentHashMap<String, AndroidHomeCard>()
    internal val inFlightArtistLookups = ConcurrentHashMap.newKeySet<String>()
    internal val pendingDownloadCollectionFetches = ConcurrentHashMap.newKeySet<String>()
    internal val jioToYtmIdCache = ConcurrentHashMap<String, String>()
    internal val trackCollectionContext = ConcurrentHashMap<String, String>()
    internal val autoPlaylistTracksCache = ConcurrentHashMap<String, List<AndroidTrack>>()
    internal val collectionFetchedAtMs = ConcurrentHashMap<String, Long>()
    internal val albumBrowseIdCache = ConcurrentHashMap<String, String>()

    internal val pendingLikeOverrides = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    internal val pendingLikedTrackSnapshots = ConcurrentHashMap<String, AndroidTrack>()
    internal val pendingArtistSubscriptionOverrides = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    internal val pendingSavedPlaylistOverrides = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    @Volatile internal var personalPlaylistsCache: List<AndroidPersonalPlaylist> = emptyList()
    @Volatile internal var likedTracksCache: List<AndroidTrack> = emptyList()
    @Volatile internal var latestLikedCoverUrl: String? = null

    internal val artistCoalescer = InFlightCoalescer<String, AndroidArtistPage>()
    internal val collectionCoalescer = InFlightCoalescer<String, List<AndroidTrack>>()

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

    override fun putAutoPlaylistTracks(playlistId: String, tracks: List<AndroidTrack>) {
        putBounded(autoPlaylistTracksCache, playlistId, tracks, MAX_AUTO_PLAYLIST_CACHE_ENTRIES)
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
                    if (entry.freshness == CacheFreshness.FRESH) {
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

}
