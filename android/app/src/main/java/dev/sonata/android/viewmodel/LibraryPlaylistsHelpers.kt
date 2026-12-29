/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import dev.sonata.android.ui.components.normalizeCollectionId
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun LibraryAndPlaylistsController.purgeDeletedPlaylistFromLocalState(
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

internal fun LibraryAndPlaylistsController.enqueueCollectionTracks(browseId: String, asPlayNext: Boolean) {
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
        }
    }
