/*
 * SharedPreferences persistence, JSON serialization, FIFO reorder loop, reconciliation logic,
 * and playlist import/export/dedup helpers for LibraryAndPlaylistsController.
 */
package dev.sonata.android.viewmodel

import android.content.SharedPreferences
import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.SavedExternalPlaylist
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.MAX_PLAYLIST_IMPORT_BYTES
import dev.sonata.android.data.PlaylistExportFormat
import dev.sonata.android.data.PlaylistImportTooLargeException
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.isLocalTrackId
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.ui.components.PERSONAL_PLAYLIST_ID_PREFIX
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidDeduplicateResult
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

internal fun trackToJson(t: AndroidTrack): JSONObject = JSONObject().apply {
    put("id", t.id)
    put("title", t.title)
    put("artist", t.artist)
    put("album", t.album)
    put("durationSecs", t.durationSecs?.toLong() ?: 0L)
    put("thumbnailUrl", t.thumbnailUrl ?: "")
    put("liked", t.liked)
    put("albumId", t.albumId ?: "")
    put("isExplicit", t.isExplicit)
}

internal fun jsonToTrack(obj: JSONObject?): AndroidTrack? {
    obj ?: return null
    val id = obj.optString("id").trim()
    val title = obj.optString("title").trim()
    if (id.isBlank() || title.isBlank()) return null
    return AndroidTrack(
        id = id,
        title = title,
        artist = obj.optString("artist"),
        album = obj.optString("album"),
        durationSecs = obj.optLong("durationSecs", 0L).takeIf { it > 0L }?.toULong(),
        thumbnailUrl = obj.optString("thumbnailUrl").takeIf { it.isNotBlank() },
        liked = obj.optBoolean("liked", false),
        albumId = obj.optString("albumId").takeIf { it.isNotBlank() },
        isExplicit = obj.optBoolean("isExplicit", false),
    )
}

internal data class DismissedHistoryEntry(
    val id: String,
    val canonicalKey: String,
)

internal fun isDismissedHistoryTrack(
    track: AndroidTrack,
    dismissed: Set<Pair<String, String>>,
    dismissedIds: Set<String>,
    dismissedKeys: Set<String>,
): Boolean {
    if (dismissed.isEmpty()) return false
    val key = SonataViewModel.canonicalTrackKey(track)
    return (track.id.isNotBlank() && track.id in dismissedIds) ||
        (key.isNotBlank() && key in dismissedKeys)
}

internal fun nativePlaylistTrackId(provider: String, rawId: String): String? {
    if (provider != "deezer" && provider != "tidal" && provider != "qobuz") return null
    val id = rawId.trim()
    val prefix = "$provider:track:"
    if (!id.startsWith(prefix)) return null
    val number = id.removePrefix(prefix)
    return id.takeIf { number.isNotEmpty() && number.all { it in '0'..'9' } }
}

internal fun isTidalTrackId(trackId: String): Boolean =
    trackId.trim().startsWith("tidal:", ignoreCase = true)

internal fun isQobuzTrackId(trackId: String): Boolean =
    trackId.trim().startsWith("qobuz:", ignoreCase = true)

internal fun isDeezerTrackId(trackId: String): Boolean =
    trackId.trim().startsWith("deezer:", ignoreCase = true)

internal fun isExtensionTrackId(trackId: String): Boolean =
    trackId.trim().startsWith("ext:", ignoreCase = true)

/**
 * Strict 11-character YouTube Music video ID allowlist (`[A-Za-z0-9_-]{11}`).
 * Rejects all namespaced IDs (`tidal:`, `qobuz:`, `ext:`, `local:`, `jiosaavn:`, self-hosted).
 */
internal fun isYtmNativeTrackId(trackId: String): Boolean {
    val clean = trackId.trim()
    if (clean.length != 11) return false
    for (ch in clean) {
        val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '_'
        if (!ok) return false
    }
    return true
}

internal fun shouldSyncLikeToYtm(
    trackId: String,
    personalOnlyMode: Boolean,
    activeProviderKey: String = "ytm",
): Boolean {
    if (personalOnlyMode || activeProviderKey != "ytm") return false
    val raw = trackId.trim()
    if (raw.isBlank() ||
        isTidalTrackId(raw) ||
        isQobuzTrackId(raw) ||
        isDeezerTrackId(raw) ||
        isExtensionTrackId(raw) ||
        isPersonalTrackId(raw) ||
        isSelfHostedId(raw) ||
        isLocalTrackId(raw) ||
        raw.startsWith("personal:", ignoreCase = true) ||
        raw.startsWith("spotify:", ignoreCase = true)
    ) {
        return false
    }
    return raw.startsWith("jiosaavn:", ignoreCase = true) || !raw.contains(':')
}

internal fun shouldCreatePersonalPlaylist(
    forcePersonal: Boolean,
    hasPersonalTrack: Boolean,
    signedIn: Boolean,
): Boolean = forcePersonal || hasPersonalTrack || !signedIn

internal const val PENDING_SYNC_OVERRIDE_TTL_MS = 90_000L

internal fun prunePendingOverrides(
    overrides: MutableMap<String, Pair<Boolean, Long>>,
    nowMs: Long = System.currentTimeMillis(),
    ttlMs: Long = PENDING_SYNC_OVERRIDE_TTL_MS,
) {
    overrides.entries.removeIf { (_, entry) -> nowMs - entry.second > ttlMs }
}

internal fun reconcileRemotePlaylistsWithOverrides(
    remotePlaylists: List<AndroidPlaylist>,
    pendingOverrides: MutableMap<String, Pair<Boolean, Long>>,
    nowMs: Long = System.currentTimeMillis(),
    ttlMs: Long = PENDING_SYNC_OVERRIDE_TTL_MS,
): List<AndroidPlaylist> {
    prunePendingOverrides(pendingOverrides, nowMs, ttlMs)
    val pendingUnsaved = HashSet<String>()
    pendingOverrides.forEach { (id, entry) ->
        if (!entry.first) pendingUnsaved.add(id)
    }
    if (pendingUnsaved.isEmpty()) return remotePlaylists
    return remotePlaylists.filterNot { pl ->
        normalizeCollectionId(pl.id) in pendingUnsaved
    }
}

internal fun resolveArtistSubscriptionState(
    canonicalKey: String,
    remoteIsSubscribed: Boolean,
    signedIn: Boolean,
    localSubscribedIds: Set<String>,
    pendingOverrides: MutableMap<String, Pair<Boolean, Long>>,
    nowMs: Long = System.currentTimeMillis(),
    ttlMs: Long = PENDING_SYNC_OVERRIDE_TTL_MS,
): Boolean {
    prunePendingOverrides(pendingOverrides, nowMs, ttlMs)
    val pending = pendingOverrides[canonicalKey]
    if (pending != null) return pending.first
    return if (signedIn && canonicalKey.startsWith("UC")) {
        remoteIsSubscribed
    } else {
        remoteIsSubscribed || canonicalKey in localSubscribedIds
    }
}

internal data class ReconciledLikedState(
    val tracks: List<AndroidTrack>,
    val likedTrackIds: Set<String>,
)

internal fun reconcileLikedTracksState(
    rawLikedTracks: List<AndroidTrack>,
    currentLikedIds: Set<String>,
    existingLikedTracksCache: List<AndroidTrack>,
    pendingOverrides: MutableMap<String, Pair<Boolean, Long>>,
    pendingSnapshots: MutableMap<String, AndroidTrack>,
    jioToYtmIdMap: Map<String, String>,
    personalOnlyMode: Boolean,
    nowMs: Long = System.currentTimeMillis(),
    ttlMs: Long = PENDING_SYNC_OVERRIDE_TTL_MS,
): ReconciledLikedState {
    pendingOverrides.entries.removeIf { (id, entry) ->
        val expired = nowMs - entry.second > ttlMs
        if (expired) pendingSnapshots.remove(id)
        expired
    }
    val pendingUnliked = HashSet<String>()
    val pendingLiked = HashSet<String>()
    pendingOverrides.forEach { (id, entry) ->
        if (entry.first) {
            pendingLiked.add(id)
        } else {
            pendingUnliked.add(id)
            pendingSnapshots.remove(id)
        }
    }
    jioToYtmIdMap.forEach { (jioId, ytmId) ->
        if (jioId in pendingUnliked) pendingUnliked.add(ytmId)
        if (ytmId in pendingUnliked) pendingUnliked.add(jioId)
    }

    val filteredRemote = rawLikedTracks.filterNot { it.id in pendingUnliked }
    val remoteLikedIds = filteredRemote.mapNotNullTo(HashSet(filteredRemote.size)) { t ->
        t.id.takeIf { it.isNotBlank() }
    }

    val existingById = existingLikedTracksCache.associateBy { it.id }
    val pendingAddedTracks = ArrayList<AndroidTrack>()
    val seenTrackIds = HashSet(remoteLikedIds)
    for (id in pendingLiked) {
        if (id in seenTrackIds) {
            pendingSnapshots.remove(id)
            continue
        }
        val mappedYtm = jioToYtmIdMap[id]
        if (mappedYtm != null && mappedYtm in remoteLikedIds) {
            pendingSnapshots.remove(id)
            continue
        }
        val snap = pendingSnapshots[id] ?: existingById[id]
        if (snap != null && seenTrackIds.add(snap.id)) {
            pendingAddedTracks.add(snap)
        }
    }
    val mergedTracks = if (pendingAddedTracks.isEmpty()) {
        filteredRemote
    } else {
        pendingAddedTracks + filteredRemote
    }

    val localOnlyLiked = HashSet<String>()
    for (id in currentLikedIds) {
        if (id in pendingUnliked) continue
        when {
            !shouldSyncLikeToYtm(id, personalOnlyMode) -> localOnlyLiked.add(id)
            id.startsWith("jiosaavn:", ignoreCase = true) -> {
                val mappedYtm = jioToYtmIdMap[id]
                if (mappedYtm == null || mappedYtm in remoteLikedIds || mappedYtm in pendingLiked) {
                    localOnlyLiked.add(id)
                }
            }
        }
    }
    val mappedJioLiked = HashSet<String>()
    jioToYtmIdMap.forEach { (jioId, ytmId) ->
        if (ytmId in remoteLikedIds && jioId !in pendingUnliked && ytmId !in pendingUnliked) {
            mappedJioLiked.add(jioId)
        }
    }

    val reconciledIds = (remoteLikedIds + pendingLiked + localOnlyLiked + mappedJioLiked) - pendingUnliked
    return ReconciledLikedState(
        tracks = mergedTracks,
        likedTrackIds = reconciledIds,
    )
}

internal fun canonicalArtistSubscriptionKey(
    artistId: String,
    channelId: String? = null,
): String {
    val preferred = channelId?.trim().orEmpty().ifBlank { artistId.trim() }
    return if (preferred.startsWith("MPLAUC")) {
        preferred.removePrefix("MPLA")
    } else {
        preferred
    }
}

internal fun filterDislikedFromShelves(
    shelves: List<AndroidHomeShelf>,
    dislikedIds: Set<String>,
): List<AndroidHomeShelf> {
    if (dislikedIds.isEmpty() || shelves.isEmpty()) return shelves
    return shelves.map { shelf ->
        shelf.copy(
            tracks = shelf.tracks.filterNot { it.id in dislikedIds },
            cards = shelf.cards.filterNot { card -> card.track?.id in dislikedIds },
        )
    }
}

internal fun applyCustomTrackOrder(
    tracks: List<AndroidTrack>,
    orderedIds: List<String>,
): List<AndroidTrack> {
    if (tracks.size <= 1 || orderedIds.isEmpty()) return tracks
    val remaining = ArrayList(tracks)
    val ordered = ArrayList<AndroidTrack>(tracks.size)
    for (id in orderedIds) {
        val idx = remaining.indexOfFirst { it.id == id }
        if (idx >= 0) {
            ordered.add(remaining.removeAt(idx))
        }
    }
    ordered.addAll(remaining)
    return ordered
}

internal fun moveTrackInList(
    tracks: List<AndroidTrack>,
    fromIndex: Int,
    toIndex: Int,
): List<AndroidTrack> {
    if (fromIndex == toIndex || fromIndex !in tracks.indices || toIndex !in tracks.indices) {
        return tracks
    }
    val mutable = tracks.toMutableList()
    val moved = mutable.removeAt(fromIndex)
    mutable.add(toIndex, moved)
    return mutable
}

internal data class PlaylistReorderOp(
    val browseId: String,
    val fromIndex: Int,
    val toIndex: Int,
    val snapshot: List<AndroidTrack>,
    val generation: Long,
)

internal fun startFifoReorderLoop(
    scope: CoroutineScope,
    channel: Channel<PlaylistReorderOp>,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    executor: suspend (PlaylistReorderOp) -> Unit,
): Job = scope.launch(dispatcher) {
    for (op in channel) {
        executor(op)
    }
}

internal suspend fun exportPlaylistContentInternal(
    engine: PersonalStatsGateway,
    strings: SonataStrings,
    libraryState: MutableStateFlow<LibraryUiState>,
    statusMessage: MutableStateFlow<String>,
    name: String,
    tracks: List<AndroidTrack>,
    format: String,
): Result<String> {
    val parsedFormat = PlaylistExportFormat.parse(format)
    if (parsedFormat == null) {
        val msg = strings.playlistExportFailed(format)
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
        return Result.failure(IllegalArgumentException(format))
    }
    val cleanName = name.trim().ifEmpty { strings.playlistLabel }
    val result = runSuspendCatching {
        when (parsedFormat) {
            PlaylistExportFormat.M3U8 -> engine.exportPlaylistM3u8(cleanName, tracks)
            PlaylistExportFormat.JSON -> engine.exportPlaylistJson(cleanName, tracks)
        }
    }
    result.onSuccess {
        val msg = strings.playlistExported(cleanName, parsedFormat.displayLabel)
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }.onFailure { err ->
        val msg = strings.playlistExportFailed(err.message.orEmpty())
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }
    return result
}

internal suspend fun importPersonalPlaylistContentInternal(
    engine: PersonalStatsGateway,
    strings: SonataStrings,
    libraryState: MutableStateFlow<LibraryUiState>,
    statusMessage: MutableStateFlow<String>,
    content: String,
    fallbackName: String,
    currentPersonalCache: () -> List<AndroidPersonalPlaylist>,
    updatePersonalCache: (List<AndroidPersonalPlaylist>) -> Unit,
    mergePlaylists: (List<AndroidPlaylist>, List<AndroidPersonalPlaylist>) -> List<AndroidPlaylist>,
): Result<AndroidPersonalPlaylist> {
    if (content.toByteArray(Charsets.UTF_8).size > MAX_PLAYLIST_IMPORT_BYTES) {
        val msg = strings.playlistImportTooLarge
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
        return Result.failure(PlaylistImportTooLargeException())
    }
    if (content.isBlank()) {
        val msg = strings.playlistImportFailed("")
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
        return Result.failure(IllegalArgumentException("empty"))
    }
    val resolvedFallback = fallbackName.trim().ifEmpty { strings.importedPlaylistDefaultName }
    val result = runSuspendCatching { engine.importPersonalPlaylist(content, resolvedFallback) }
    result.onSuccess { imported ->
        val updatedPersonal = runSuspendCatching { engine.listPersonalPlaylists() }
            .getOrElse {
                val existing = currentPersonalCache()
                if (existing.any { it.id == imported.id }) existing else existing + imported
            }
            .also(updatePersonalCache)
        val msg = strings.playlistImported(imported.name, imported.tracks.size)
        statusMessage.value = msg
        libraryState.update { state ->
            val baseRemote = state.playlists.filterNot {
                it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
            }
            state.copy(
                personalPlaylists = updatedPersonal,
                playlists = mergePlaylists(baseRemote, updatedPersonal),
                addToPlaylistStatus = msg,
            )
        }
    }.onFailure { err ->
        val msg = if (err is PlaylistImportTooLargeException) {
            strings.playlistImportTooLarge
        } else {
            strings.playlistImportFailed(err.message.orEmpty())
        }
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }
    return result
}

internal suspend fun deduplicatePersonalPlaylistInternal(
    engine: PersonalStatsGateway,
    strings: SonataStrings,
    libraryState: MutableStateFlow<LibraryUiState>,
    detailState: MutableStateFlow<CollectionDetailUiState>,
    statusMessage: MutableStateFlow<String>,
    playlistId: String,
    currentPersonalCache: () -> List<AndroidPersonalPlaylist>,
    updatePersonalCache: (List<AndroidPersonalPlaylist>) -> Unit,
    mergePlaylists: (List<AndroidPlaylist>, List<AndroidPersonalPlaylist>) -> List<AndroidPlaylist>,
): Result<AndroidDeduplicateResult> {
    if (!playlistId.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)) {
        val msg = strings.playlistDedupPersonalOnly
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
        return Result.failure(IllegalArgumentException(playlistId))
    }
    val result = runSuspendCatching { engine.deduplicatePersonalPlaylist(playlistId) }
    result.onSuccess { dedup ->
        val updatedPersonal = runSuspendCatching { engine.listPersonalPlaylists() }
            .getOrElse {
                currentPersonalCache().map { if (it.id == dedup.playlist.id) dedup.playlist else it }
            }
            .also(updatePersonalCache)
        val removed = dedup.removedCount.toInt()
        val msg = if (removed > 0) strings.playlistDedupRemoved(removed) else strings.playlistDedupNone
        statusMessage.value = msg
        libraryState.update { state ->
            val baseRemote = state.playlists.filterNot {
                it.id.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) || it.id.startsWith(PERSONAL_PLAYLIST_ID_PREFIX)
            }
            state.copy(
                personalPlaylists = updatedPersonal,
                playlists = mergePlaylists(baseRemote, updatedPersonal),
                addToPlaylistStatus = msg,
            )
        }
        detailState.update { detail ->
            if (detail.collectionBrowseId == playlistId) {
                detail.copy(
                    collectionTracks = dedup.playlist.tracks,
                    collectionSubtitle = strings.offlinePlaylistSongsCount(dedup.playlist.tracks.size),
                )
            } else {
                detail
            }
        }
    }.onFailure { err ->
        val msg = err.message?.takeIf { it.isNotBlank() } ?: strings.failedUpdatePlaylist
        statusMessage.value = msg
        libraryState.update { it.copy(addToPlaylistStatus = msg) }
    }
    return result
}

internal class PlaylistStorageAndHistory(
    prefsDelegate: Lazy<SharedPreferences>,
    historyPrefsDelegate: Lazy<SharedPreferences>,
    localPlaylistsPrefsDelegate: Lazy<SharedPreferences>,
) {
    internal val prefs by prefsDelegate
    internal val historyPrefs by historyPrefsDelegate
    private val localPlaylistsPrefs by localPlaylistsPrefsDelegate

    internal val localPlaylistsLock = Any()
    internal val pinnedSavedLock = Any()
    internal val dislikedTracksLock = Any()
    internal val localLikedLock = Any()
    internal val customPlaylistOrderLock = Any()
    internal val historyLock = Any()

    internal var cachedPinnedCollections: List<PinnedCollectionEntry> = emptyList()
    internal var cachedSavedExternalPlaylists: List<SavedExternalPlaylist> = emptyList()
    internal var localHistoryCacheKey: String? = null
    internal var localHistoryCache: List<AndroidTrack>? = null

    fun loadLocalPlaylistsLocked(): MutableList<SonataViewModel.LocalPlaylistEntry> {
        val raw = localPlaylistsPrefs.getString(SonataViewModel.LOCAL_PLAYLISTS_KEY, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<SonataViewModel.LocalPlaylistEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                if (id.isBlank() || name.isBlank()) continue
                val trackArr = obj.optJSONArray("tracks")
                val tracks = buildList {
                    if (trackArr != null) {
                        for (j in 0 until trackArr.length()) {
                            jsonToTrack(trackArr.optJSONObject(j))?.let { add(it) }
                        }
                    }
                }
                out.add(SonataViewModel.LocalPlaylistEntry(id = id, name = name, tracks = tracks))
            }
            out
        }.getOrDefault(mutableListOf())
    }

    fun saveLocalPlaylistsLocked(entries: List<SonataViewModel.LocalPlaylistEntry>) {
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("name", entry.name)
                    put(
                        "tracks",
                        JSONArray().apply {
                            entry.tracks.forEach { put(trackToJson(it)) }
                        },
                    )
                },
            )
        }
        localPlaylistsPrefs.edit().putString(SonataViewModel.LOCAL_PLAYLISTS_KEY, arr.toString()).apply()
    }

    fun loadLocalPlaylistsAsAndroid(): List<AndroidPlaylist> = synchronized(localPlaylistsLock) {
        loadLocalPlaylistsLocked().map { entry ->
            AndroidPlaylist(
                id = entry.id,
                name = entry.name,
                thumbnailUrl = entry.tracks.firstOrNull { !it.thumbnailUrl.isNullOrBlank() }?.thumbnailUrl,
            )
        }
    }

    fun getLocalPlaylistTracks(playlistId: String): List<AndroidTrack> = synchronized(localPlaylistsLock) {
        loadLocalPlaylistsLocked()
            .firstOrNull { it.id == playlistId }
            ?.tracks
            .orEmpty()
    }

    fun appendTracksToLocalPlaylist(playlistId: String, tracks: List<AndroidTrack>): Boolean =
        synchronized(localPlaylistsLock) {
            val entries = loadLocalPlaylistsLocked()
            val idx = entries.indexOfFirst { it.id == playlistId }
            if (idx < 0) return false
            val existing = entries[idx]
            val merged = (existing.tracks + tracks).distinctBy { it.id }
            entries[idx] = existing.copy(tracks = merged)
            saveLocalPlaylistsLocked(entries)
            true
        }

    fun deleteLocalPlaylist(playlistId: String): Boolean =
        synchronized(localPlaylistsLock) {
            val entries = loadLocalPlaylistsLocked()
            val removed = entries.removeAll { it.id == playlistId }
            if (removed) {
                saveLocalPlaylistsLocked(entries)
            }
            removed
        }

    fun loadPinnedCollectionsLocked(): List<PinnedCollectionEntry> {
        val raw = prefs.getString("pinned_collections_v1", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val title = obj.optString("title").trim()
                    if (id.isBlank() || title.isBlank()) continue
                    add(
                        PinnedCollectionEntry(
                            id = id,
                            title = title,
                            subtitle = obj.optString("subtitle"),
                            coverUrl = obj.optString("coverUrl").takeIf { it.isNotBlank() },
                            kindLabel = obj.optString("kindLabel", "Playlist").ifBlank { "Playlist" },
                            isAlbum = obj.optBoolean("isAlbum", false),
                            pinnedAtMs = obj.optLong("pinnedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun savePinnedCollectionsLocked(entries: List<PinnedCollectionEntry>) {
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("title", entry.title)
                    put("subtitle", entry.subtitle)
                    put("coverUrl", entry.coverUrl ?: "")
                    put("kindLabel", entry.kindLabel)
                    put("isAlbum", entry.isAlbum)
                    put("pinnedAtMs", entry.pinnedAtMs)
                },
            )
        }
        prefs.edit().putString("pinned_collections_v1", arr.toString()).apply()
    }

    fun loadSavedExternalPlaylistsLocked(): List<SavedExternalPlaylist> {
        val raw = prefs.getString("saved_external_playlists_v1", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val title = obj.optString("title").trim()
                    if (id.isBlank() || title.isBlank()) continue
                    add(
                        SavedExternalPlaylist(
                            id = id,
                            title = title,
                            subtitle = obj.optString("subtitle"),
                            coverUrl = obj.optString("coverUrl").takeIf { it.isNotBlank() },
                            kindLabel = obj.optString("kindLabel", "Playlist").ifBlank { "Playlist" },
                            savedAtMs = obj.optLong("savedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveExternalPlaylistsLocked(entries: List<SavedExternalPlaylist>) {
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("title", entry.title)
                    put("subtitle", entry.subtitle)
                    put("coverUrl", entry.coverUrl ?: "")
                    put("kindLabel", entry.kindLabel)
                    put("savedAtMs", entry.savedAtMs)
                },
            )
        }
        prefs.edit().putString("saved_external_playlists_v1", arr.toString()).apply()
    }

    fun loadDislikedTracksLocked(): List<AndroidTrack> {
        val raw = prefs.getString(SonataViewModel.DISLIKED_TRACKS_PREFS_KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    jsonToTrack(obj)?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveDislikedTracksLocked(tracks: List<AndroidTrack>) {
        val arr = JSONArray()
        tracks.forEach { arr.put(trackToJson(it)) }
        prefs.edit().putString(SonataViewModel.DISLIKED_TRACKS_PREFS_KEY, arr.toString()).apply()
    }

    fun loadCustomPlaylistOrder(browseId: String): List<String> {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return emptyList()
        return synchronized(customPlaylistOrderLock) {
            val raw = prefs.getString(SonataViewModel.CUSTOM_PLAYLIST_ORDERS_PREFS_KEY, null) ?: return@synchronized emptyList()
            runCatching {
                val root = JSONObject(raw)
                val arr = root.optJSONArray(norm) ?: return@runCatching emptyList()
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i).trim()
                        if (id.isNotBlank()) add(id)
                    }
                }
            }.getOrDefault(emptyList())
        }
    }

    fun saveCustomPlaylistOrder(browseId: String, trackIds: List<String>) {
        val norm = normalizeCollectionId(browseId)
        if (norm.isBlank()) return
        synchronized(customPlaylistOrderLock) {
            val raw = prefs.getString(SonataViewModel.CUSTOM_PLAYLIST_ORDERS_PREFS_KEY, null)
            val root = runCatching { if (raw != null) JSONObject(raw) else JSONObject() }.getOrDefault(JSONObject())
            val arr = JSONArray()
            trackIds.forEach { if (it.isNotBlank()) arr.put(it) }
            root.put(norm, arr)
            prefs.edit().putString(SonataViewModel.CUSTOM_PLAYLIST_ORDERS_PREFS_KEY, root.toString()).apply()
        }
    }

    private fun normalizeProviderKey(providerKey: String): String =
        when (providerKey.trim().lowercase()) {
            "tidal" -> "tidal"
            "qobuz" -> "qobuz"
            "deezer" -> "deezer"
            else -> "ytm"
        }

    fun activeHistoryPrefKey(signedIn: Boolean, providerKey: String = "ytm"): String {
        if (!signedIn) return SonataViewModel.GUEST_LAST_PLAYED_KEY
        return when (normalizeProviderKey(providerKey)) {
            "tidal" -> "account_last_played_tidal_v1"
            "qobuz" -> "account_last_played_qobuz_v1"
            "deezer" -> "account_last_played_deezer_v1"
            else -> "account_last_played_ytm_v1"
        }
    }

    fun activeDismissedHistoryPrefKey(providerKey: String = "ytm"): String =
        when (normalizeProviderKey(providerKey)) {
            "tidal" -> "dismissed_last_played_tidal_v1"
            "qobuz" -> "dismissed_last_played_qobuz_v1"
            "deezer" -> "dismissed_last_played_deezer_v1"
            else -> SonataViewModel.DISMISSED_LAST_PLAYED_KEY
        }

    fun loadLocalLastPlayedHistory(
        signedIn: Boolean,
        providerKey: String = "ytm",
    ): List<AndroidTrack> = synchronized(historyLock) {
        val normProvider = normalizeProviderKey(providerKey)
        val key = activeHistoryPrefKey(signedIn, normProvider)
        if (localHistoryCacheKey == key) {
            localHistoryCache?.let { return it }
        }
        var raw = historyPrefs.getString(key, null)
        // One-time transparent migration from legacy single-provider account_last_played_v1 -> YTM bucket.
        if (raw == null && signedIn && normProvider == "ytm") {
            val legacy = historyPrefs.getString(SonataViewModel.ACCOUNT_LAST_PLAYED_KEY, null)
            if (legacy != null) {
                raw = legacy
                historyPrefs.edit().putString(key, legacy).apply()
            }
        }
        val loaded = if (raw == null) {
            emptyList()
        } else {
            runCatching {
                val arr = JSONArray(raw)
                val parsed = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        jsonToTrack(obj)?.let(::add)
                    }
                }
                SonataViewModel.deduplicateTracks(parsed).take(SonataViewModel.MAX_LAST_PLAYED_HISTORY)
            }.getOrDefault(emptyList())
        }
        localHistoryCacheKey = key
        localHistoryCache = loaded
        loaded
    }

    fun saveLocalLastPlayedHistory(
        tracks: List<AndroidTrack>,
        signedIn: Boolean,
        providerKey: String = "ytm",
    ) = synchronized(historyLock) {
        val key = activeHistoryPrefKey(signedIn, providerKey)
        val clean = SonataViewModel.deduplicateTracks(tracks).take(SonataViewModel.MAX_LAST_PLAYED_HISTORY)
        localHistoryCacheKey = key
        localHistoryCache = clean
        val arr = JSONArray()
        clean.forEach { arr.put(trackToJson(it)) }
        historyPrefs.edit().putString(key, arr.toString()).apply()
    }

    fun clearGuestLastPlayedHistory() = synchronized(historyLock) {
        if (localHistoryCacheKey == SonataViewModel.GUEST_LAST_PLAYED_KEY) {
            localHistoryCacheKey = null
            localHistoryCache = null
        }
        historyPrefs.edit()
            .remove(SonataViewModel.GUEST_LAST_PLAYED_KEY)
            .remove(SonataViewModel.LAST_PLAYED_KEY)
            .apply()
    }

    fun clearAccountLastPlayedHistory(providerKey: String = "ytm") = synchronized(historyLock) {
        val normProvider = normalizeProviderKey(providerKey)
        val key = activeHistoryPrefKey(signedIn = true, providerKey = normProvider)
        val dismissedKey = activeDismissedHistoryPrefKey(normProvider)
        if (localHistoryCacheKey == key) {
            localHistoryCacheKey = null
            localHistoryCache = null
        }
        val editor = historyPrefs.edit()
            .remove(key)
            .remove(dismissedKey)
        if (normProvider == "ytm") {
            editor
                .remove(SonataViewModel.ACCOUNT_LAST_PLAYED_KEY)
                .remove(SonataViewModel.LAST_PLAYED_KEY)
        }
        editor.apply()
    }

    fun parseDismissedEntries(raw: String?): List<DismissedHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val key = obj.optString("key").trim()
                    if (id.isNotBlank() || key.isNotBlank()) {
                        add(DismissedHistoryEntry(id = id, canonicalKey = key))
                    }
                }
            }.takeLast(SonataViewModel.MAX_DISMISSED_LAST_PLAYED)
        }.getOrDefault(emptyList())
    }

    fun encodeDismissedEntries(entries: List<DismissedHistoryEntry>): String {
        val arr = JSONArray()
        entries.takeLast(SonataViewModel.MAX_DISMISSED_LAST_PLAYED).forEach { entry ->
            arr.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("key", entry.canonicalKey)
                },
            )
        }
        return arr.toString()
    }
}
