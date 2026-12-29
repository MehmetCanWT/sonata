/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import android.util.Log
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.SavedExternalPlaylist
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.resolveYtmFallbackCoverUrl
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.components.isRemoteEditablePlaylistFormat
import dev.sonata.android.ui.components.normalizeCollectionId
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

internal fun LibraryAndPlaylistsController.currentLikedTracksSnapshot(): List<AndroidTrack> = likedTracksCache

internal fun LibraryAndPlaylistsController.currentPersonalPlaylistsSnapshot(): List<AndroidPersonalPlaylist> = personalPlaylistsCache

internal fun LibraryAndPlaylistsController.initSavedLikedCoverUrl(url: String?) {
        latestLikedCoverUrl = url?.takeIf { it.isNotBlank() }
    }

internal fun LibraryAndPlaylistsController.getAutoPlaylistTracks(playlistId: String): List<AndroidTrack> =
        autoPlaylistTracksCache[playlistId].orEmpty()

internal fun LibraryAndPlaylistsController.getLocalPlaylistTracks(playlistId: String): List<AndroidTrack> =
        storage.getLocalPlaylistTracks(playlistId)

internal fun LibraryAndPlaylistsController.isLikedMusicPlaylistId(id: String): Boolean = isAnyLikedCollectionId(id)

internal fun LibraryAndPlaylistsController.resolveTrackCoverUrl(track: AndroidTrack): String? =
        track.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: resolveYtmFallbackCoverUrl(
                trackId = track.id,
                personalOnlyMode = preferences.state.value.personalOnlyMode,
            )

internal fun LibraryAndPlaylistsController.applyLatestLikedCover(playlists: List<AndroidPlaylist>): List<AndroidPlaylist> {
        val likedCover = latestLikedCoverUrl?.takeIf { it.isNotBlank() } ?: return playlists
        return playlists.map { pl ->
            if (isLikedMusicPlaylistId(pl.id)) pl.copy(thumbnailUrl = likedCover) else pl
        }
    }

internal fun LibraryAndPlaylistsController.updateLatestLikedCover(coverUrl: String?, clearIfNull: Boolean = false) {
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

internal fun LibraryAndPlaylistsController.computeOwnedPlaylistIds(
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

internal fun LibraryAndPlaylistsController.mergePlaylistsWithLocal(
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

internal fun LibraryAndPlaylistsController.initPinnedAndSavedFromPrefs(providerKeyOverride: String? = null) {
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

internal fun LibraryAndPlaylistsController.initDislikedTracksFromPrefs() {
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

internal fun LibraryAndPlaylistsController.initSubscribedArtistsFromPrefs() {
        val loaded = storage.prefs
            .getStringSet(SonataViewModel.SUBSCRIBED_ARTISTS_PREFS_KEY, emptySet())
            .orEmpty()
            .map { canonicalArtistSubscriptionKey(it) }
            .filter { it.isNotBlank() }
            .toSet()
        _libraryState.update { it.copy(subscribedArtistIds = loaded) }
    }

internal fun LibraryAndPlaylistsController.initLocalLikedIdsFromPrefs(signedIn: Boolean, personalOnlyMode: Boolean) {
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

internal fun LibraryAndPlaylistsController.applyInitialBootstrapLibrary(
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

internal fun LibraryAndPlaylistsController.refreshFollowedArtists() {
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

internal fun LibraryAndPlaylistsController.syncCollectionMetadataToSavedAndPinned(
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

internal fun LibraryAndPlaylistsController.getCachedArtistPage(key: String): AndroidArtistPage? =
        key.trim().lowercase().takeIf { it.isNotBlank() }?.let { artistPageCache.get(it) }

internal fun LibraryAndPlaylistsController.putCachedArtistPage(page: AndroidArtistPage, queryName: String = "") {
        putCachedArtistPageReturningChanged(page, queryName)
    }

internal fun LibraryAndPlaylistsController.buildRecentArtistCards(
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

internal fun LibraryAndPlaylistsController.removeFromLastPlayed(track: AndroidTrack) {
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

internal fun LibraryAndPlaylistsController.reconcileRemoteLikedTracks(rawLikedTracks: List<AndroidTrack>): List<AndroidTrack> {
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
