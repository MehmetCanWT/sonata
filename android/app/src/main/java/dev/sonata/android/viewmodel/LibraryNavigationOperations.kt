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
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.CacheFreshness
import dev.sonata.android.data.CollectionDetailCacheSnapshot
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.PageCacheCodecs
import dev.sonata.android.data.PageCacheKind
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX
import dev.sonata.android.ui.components.isDeletableUserPlaylist
import dev.sonata.android.ui.components.isEditableUserPlaylist
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.sourcesStrings
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

internal fun LibraryAndPlaylistsController.playNext(track: AndroidTrack) {
        enqueueSingleTrack(track, isPlayNext = true)
    }

internal fun LibraryAndPlaylistsController.addToQueue(track: AndroidTrack) {
        enqueueSingleTrack(track, isPlayNext = false)
    }

internal fun LibraryAndPlaylistsController.toggleShuffleAndPlay(tracks: List<AndroidTrack>) {
        if (tracks.isEmpty()) return
        val shuffled = PlaybackQueueShuffler.shuffleForPlay(tracks, startIndex = null)
        preferences.update { it.copy(shuffleEnabled = true) }
        onUpdatePlaybackShuffleAndQueue(true, null, shuffled.originalQueue, null, null)
        val start = shuffled.queue.firstOrNull() ?: return
        onPlayTrack(start, shuffled.queue, true, 0, shuffled.originalQueue, false)
    }

internal fun LibraryAndPlaylistsController.isCollectionPinned(browseId: String?): Boolean {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return false
        return _libraryState.value.pinnedCollections.any { normalizeCollectionId(it.id) == norm }
    }

internal fun LibraryAndPlaylistsController.isPlaylistSavedToLibrary(browseId: String?): Boolean {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return false
        val state = _libraryState.value
        if (state.savedAlbums.any { normalizeCollectionId(it.id) == norm }) return true
        if (norm in state.savedExternalPlaylistIds) return true
        if (norm in state.ownedPlaylistIds) return false
        return state.playlists.any { normalizeCollectionId(it.id) == norm }
    }

internal fun LibraryAndPlaylistsController.isOwnedEditablePlaylist(browseId: String?): Boolean {
        if (browseId?.startsWith(PERSONAL_PLAYLIST_ID_PREFIX) == true) return true
        val state = _libraryState.value
        return isEditableUserPlaylist(
            browseId = browseId,
            signedIn = signedInProvider(),
            ownedPlaylistIds = state.ownedPlaylistIds,
            savedExternalPlaylistIds = state.savedExternalPlaylistIds,
        )
    }

internal fun LibraryAndPlaylistsController.isDeletablePlaylist(browseId: String?): Boolean {
        val state = _libraryState.value
        return isDeletableUserPlaylist(
            browseId = browseId,
            signedIn = signedInProvider(),
            ownedPlaylistIds = state.ownedPlaylistIds,
            savedExternalPlaylistIds = state.savedExternalPlaylistIds,
        )
    }

internal fun LibraryAndPlaylistsController.togglePinCollection(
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

internal fun LibraryAndPlaylistsController.toggleSaveExternalPlaylist(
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

internal fun LibraryAndPlaylistsController.openPinnedCollection(entry: PinnedCollectionEntry) {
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

internal fun LibraryAndPlaylistsController.openPlaylist(playlist: AndroidPlaylist) {
        val s = stringsProvider()
        openCollectionById(
            id = playlist.id,
            title = playlist.name,
            coverUrl = playlist.thumbnailUrl,
            subtitle = if (playlist.isOwned) (accountProfileProvider()?.name ?: s.playlistLabel) else s.playlistLabel,
            kindLabel = s.playlistLabel,
        )
    }

internal fun LibraryAndPlaylistsController.openDownloadsPlaylist() {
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

internal fun LibraryAndPlaylistsController.openAlbumOrPlaylist(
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

internal fun LibraryAndPlaylistsController.openAlbum(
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

internal fun LibraryAndPlaylistsController.openCard(card: AndroidHomeCard, shelfTracks: List<AndroidTrack> = emptyList()) {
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

internal fun LibraryAndPlaylistsController.openCollectionById(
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
            val cachedTracks = if (hasRamCache) cachedCollection else storeSnap!!.tracks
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

internal fun LibraryAndPlaylistsController.closeArtist() {
        _detailState.update { it.copy(artistPage = null, artistLoading = false) }
    }

internal fun LibraryAndPlaylistsController.onCleared() {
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
