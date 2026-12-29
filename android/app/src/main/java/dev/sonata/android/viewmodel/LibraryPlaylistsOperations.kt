/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import android.util.Log
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX
import dev.sonata.android.ui.components.isRemoteEditablePlaylistFormat
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.sourcesStrings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

internal fun LibraryAndPlaylistsController.dismissAddToPlaylist() {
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

internal fun LibraryAndPlaylistsController.clearAddToPlaylistStatus() {
        _libraryState.update {
            if (it.addToPlaylistStatus != null || it.addToPlaylistStatusIsError) {
                it.copy(addToPlaylistStatus = null, addToPlaylistStatusIsError = false)
            } else {
                it
            }
        }
    }

internal fun LibraryAndPlaylistsController.addTracksToPlaylists(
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

internal fun LibraryAndPlaylistsController.createPlaylistWithTracks(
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

internal fun LibraryAndPlaylistsController.saveMixToLibrary(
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
            if (signedIn && nonPersonalTracks.isNotEmpty()) {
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

internal suspend fun LibraryAndPlaylistsController.syncSavedMixPlaylist(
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

internal fun LibraryAndPlaylistsController.addTracksToQueue(tracks: List<AndroidTrack>, statusMessage: String) {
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

internal fun LibraryAndPlaylistsController.deletePlaylist(playlistId: String, title: String = "") {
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

internal fun LibraryAndPlaylistsController.deletePersonalPlaylist(playlistId: String) {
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

internal fun LibraryAndPlaylistsController.removeTrackFromPersonalPlaylist(playlistId: String, trackId: String) {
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

internal suspend fun LibraryAndPlaylistsController.exportPlaylistContent(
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

internal fun LibraryAndPlaylistsController.importPersonalPlaylistContent(content: String, fallbackName: String) {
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

internal fun LibraryAndPlaylistsController.deduplicatePersonalPlaylist(playlistId: String) {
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

internal fun LibraryAndPlaylistsController.reportPlaylistImportError(err: Throwable?) {
        val s = stringsProvider()
        val msg = if (err is dev.sonata.android.data.PlaylistImportTooLargeException) {
            s.playlistImportTooLarge
        } else {
            s.playlistImportFailed(err?.message.orEmpty())
        }
        statusMessageFlow.value = msg
        _libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }

internal fun LibraryAndPlaylistsController.reportPlaylistExportWriteError(errorMessage: String?) {
        val msg = stringsProvider().playlistExportFailed(errorMessage.orEmpty())
        statusMessageFlow.value = msg
        _libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }

internal fun LibraryAndPlaylistsController.editPlaylist(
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
                val bytes = coverBytes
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

internal fun LibraryAndPlaylistsController.playCollectionShuffled(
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

internal fun LibraryAndPlaylistsController.enqueueCollectionNext(browseId: String) {
        enqueueCollectionTracks(browseId, asPlayNext = true)
    }

internal fun LibraryAndPlaylistsController.enqueueCollectionLater(browseId: String) {
        enqueueCollectionTracks(browseId, asPlayNext = false)
    }

internal fun LibraryAndPlaylistsController.downloadCollectionById(browseId: String) {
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
