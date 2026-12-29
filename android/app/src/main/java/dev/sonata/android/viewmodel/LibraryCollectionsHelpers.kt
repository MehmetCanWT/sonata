/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import android.util.Log
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.PageCacheCodecs
import dev.sonata.android.data.PageCacheKind
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX
import dev.sonata.android.ui.components.normalizeCollectionId
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidTrack

internal fun LibraryAndPlaylistsController.ensureArtistCardEnriched(rawArtist: String) {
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

internal suspend fun LibraryAndPlaylistsController.resolvePlaylistTrackIds(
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

internal fun LibraryAndPlaylistsController.persistLocalLikedIdChange(trackId: String, nowLiked: Boolean) {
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

internal fun LibraryAndPlaylistsController.updateCachedArtistSubscription(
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

internal fun LibraryAndPlaylistsController.persistSubscribedArtists(ids: Set<String>) {
        storage.prefs.edit()
            .putStringSet(SonataViewModel.SUBSCRIBED_ARTISTS_PREFS_KEY, HashSet(ids))
            .apply()
    }

internal fun LibraryAndPlaylistsController.ensurePlaylistReorderWorkerStarted() {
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

internal suspend fun LibraryAndPlaylistsController.executePlaylistReorderOp(op: PlaylistReorderOp) {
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

internal fun LibraryAndPlaylistsController.playlistContainsTrack(target: AndroidTrack, existing: List<AndroidTrack>): Boolean {
        if (existing.isEmpty()) return false
        if (existing.any { it.id == target.id }) return true
        val targetKey = SonataViewModel.canonicalTrackKey(target)
        return targetKey.isNotBlank() && existing.any { SonataViewModel.canonicalTrackKey(it) == targetKey }
    }

internal fun LibraryAndPlaylistsController.playlistTracksIfKnown(playlistId: String, state: LibraryUiState): List<AndroidTrack>? {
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
