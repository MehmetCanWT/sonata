/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import android.util.Log
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack

internal fun LibraryAndPlaylistsController.toggleArtistSubscription(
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
        val currentlySubscribed = (activeMatches && activePage.isSubscribed == true) ||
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

internal fun LibraryAndPlaylistsController.toggleDislikeTrack(track: AndroidTrack) {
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

internal fun LibraryAndPlaylistsController.openDislikedSongsPlaylist() {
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

internal fun LibraryAndPlaylistsController.reorderCollectionTrack(browseId: String, fromIndex: Int, toIndex: Int) {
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

internal fun LibraryAndPlaylistsController.canRemoveTrackFromCollection(browseId: String?): Boolean =
        !browseId.isNullOrBlank() && (
            browseId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) ||
                browseId.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) ||
                browseId == SonataViewModel.DISLIKED_PLAYLIST_ID ||
                isOwnedEditablePlaylist(browseId)
            )

internal fun LibraryAndPlaylistsController.removeTrackFromCollection(browseId: String, track: AndroidTrack) {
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

internal fun LibraryAndPlaylistsController.isPlaylistShuffleEnabled(browseId: String?): Boolean {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return false
        return norm in shuffledPlaylistIdsProvider()
    }

internal fun LibraryAndPlaylistsController.togglePlaylistShuffle(browseId: String?) {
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

internal fun LibraryAndPlaylistsController.playCollectionAll(tracks: List<AndroidTrack>, browseId: String?) {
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

internal fun LibraryAndPlaylistsController.playCollectionTrack(track: AndroidTrack, tracks: List<AndroidTrack>, browseId: String?) {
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

internal fun LibraryAndPlaylistsController.sanitizeUserErrorMessage(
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

internal fun LibraryAndPlaylistsController.computeKnownContainingPlaylistIds(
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

internal fun LibraryAndPlaylistsController.openAddToPlaylist(tracks: List<AndroidTrack>) {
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
