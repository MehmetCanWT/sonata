/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import dev.sonata.android.PinnedCollectionEntry
import dev.sonata.android.ServerSourceSummary
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.LocalMusicLibrary
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.PageCacheCodecs
import dev.sonata.android.data.PageCacheKind
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.resolveEffectiveLanguageCode
import dev.sonata.android.ui.components.normalizeCollectionId
import dev.sonata.android.ui.i18n.SonataStrings
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidTrack
import java.util.Locale

internal suspend fun LibraryAndPlaylistsController.catalogAuthProvider(): CatalogAuthGateway? =
    env.engineAccess.requireCatalogAuthOrNull()

internal suspend fun LibraryAndPlaylistsController.serversGatewayProvider(): ServersGateway? =
    env.engineAccess.requireServersOrNull()

internal suspend fun LibraryAndPlaylistsController.personalStatsProvider(): PersonalStatsGateway? =
    env.engineAccess.requirePersonalStatsOrNull()

internal fun LibraryAndPlaylistsController.engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()

internal fun LibraryAndPlaylistsController.stringsProvider(): SonataStrings = env.stringsProvider()

internal fun LibraryAndPlaylistsController.signedInProvider(): Boolean = slices.authState.value.signedIn

internal fun LibraryAndPlaylistsController.accountProfileProvider(): AndroidAccountProfile? = slices.authState.value.accountProfile

internal fun LibraryAndPlaylistsController.activeProviderKeyProvider(): String = slices.authState.value.activeProvider.toKey()

internal fun LibraryAndPlaylistsController.serversProvider(): List<AndroidServerProfile> = slices.serversState.value.servers

internal fun LibraryAndPlaylistsController.serverSourceSnapshotsProvider(): Map<String, ServerSourceSummary> = slices.serversState.value.serverSourceSnapshots

internal fun LibraryAndPlaylistsController.localMusicLibraryProvider(): LocalMusicLibrary = slices.serversState.value.localMusicLibrary

internal fun LibraryAndPlaylistsController.downloadsProvider(): List<DownloadedTrackRecord> = slices.downloads.value

internal fun LibraryAndPlaylistsController.downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack = downloadsPort.downloadedRecordToTrack(record)

internal fun LibraryAndPlaylistsController.isDownloadedProvider(id: String): Boolean = downloadsPort.isDownloaded(id)

internal fun LibraryAndPlaylistsController.shelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.shelves

internal fun LibraryAndPlaylistsController.exploreShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.exploreShelves

internal fun LibraryAndPlaylistsController.radioMixShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.radioMixShelves

internal fun LibraryAndPlaylistsController.moodCategoryShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.moodCategoryShelves

internal fun LibraryAndPlaylistsController.searchTracksProvider(): List<AndroidTrack> = slices.searchState.value.tracks

internal fun LibraryAndPlaylistsController.activeTrackProvider(): AndroidTrack? = slices.playbackState.value.activeTrack

internal fun LibraryAndPlaylistsController.queueProvider(): List<AndroidTrack> = slices.playbackState.value.queue

internal fun LibraryAndPlaylistsController.originalQueueProvider(): List<AndroidTrack> = slices.playbackState.value.originalQueue

internal fun LibraryAndPlaylistsController.queueIndexProvider(): Int = slices.playbackState.value.queueIndex

internal fun LibraryAndPlaylistsController.isPlayingProvider(): Boolean = slices.playbackState.value.isPlaying

internal fun LibraryAndPlaylistsController.shuffleEnabledProvider(): Boolean = slices.playbackState.value.shuffleEnabled

internal fun LibraryAndPlaylistsController.shuffledPlaylistIdsProvider(): Set<String> = slices.playbackState.value.shuffledPlaylistIds

internal fun LibraryAndPlaylistsController.activeQueuePlaylistIdProvider(): String? = playbackActionsPort.activeQueuePlaylistId

internal fun LibraryAndPlaylistsController.onUpdatePlaybackShuffleAndQueue(
        shuffleEnabled: Boolean,
        queue: List<AndroidTrack>?,
        originalQueue: List<AndroidTrack>?,
        queueIndex: Int?,
        shuffledPlaylistIds: Set<String>?,
    ) = playbackActionsPort.updateShuffleAndQueueFromLibrary(shuffleEnabled, queue, originalQueue, queueIndex, shuffledPlaylistIds)

internal fun LibraryAndPlaylistsController.onPlayTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>?,
        preserveOrder: Boolean,
        explicitQueueIndex: Int?,
        originalQueueOverride: List<AndroidTrack>?,
        startInVideoMode: Boolean,
    ) = playbackActionsPort.playTrack(track, queueList, preserveOrder, explicitQueueIndex, originalQueueOverride, startInVideoMode)

internal fun LibraryAndPlaylistsController.onToggleGlobalShuffle() = playbackActionsPort.toggleShuffle()

internal fun LibraryAndPlaylistsController.onStageCrossfadeNextIfEligible() = playbackActionsPort.stageCrossfadeNextIfEligible()

internal fun LibraryAndPlaylistsController.onDownloadTrack(track: AndroidTrack) = downloadsPort.downloadTrack(track)

internal fun LibraryAndPlaylistsController.onDownloadCollection(tracks: List<AndroidTrack>, id: String) = downloadsPort.downloadCollection(tracks, id)

internal fun LibraryAndPlaylistsController.isCollectionSyncedProvider(id: String): Boolean = downloadsPort.isCollectionSynced(id)

internal fun LibraryAndPlaylistsController.onCollectionTracksAdded(collectionId: String, tracks: List<AndroidTrack>) =
        downloadsPort.onTracksAddedToCollection(collectionId, tracks)

internal fun LibraryAndPlaylistsController.onCollectionTrackRemoved(collectionId: String, trackId: String) =
        downloadsPort.onTrackRemovedFromCollection(collectionId, trackId)

internal fun LibraryAndPlaylistsController.onReconcileSyncedCollection(collectionId: String, tracks: List<AndroidTrack>) =
        downloadsPort.reconcileSyncedCollection(collectionId, tracks)

internal fun LibraryAndPlaylistsController.onAutoDownloadLikedTrack(track: AndroidTrack) =
        downloadsPort.downloadTrack(track, collectionId = SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)

internal fun LibraryAndPlaylistsController.onDetachLikedAutoDownload(trackId: String) = downloadsPort.detachLikedTrackAndPruneIfOrphaned(trackId)

internal fun LibraryAndPlaylistsController.onSyncLikedAutoDownloads(tracks: List<AndroidTrack>, pruneRemoved: Boolean) =
        downloadsPort.syncLikedMusicAutoDownloads(tracks, pruneRemoved)

internal fun LibraryAndPlaylistsController.onTriggerSmartOfflineSync(manual: Boolean) = downloadsPort.triggerSmartOfflineSync(manual)

internal fun LibraryAndPlaylistsController.onOpenMoodCategory(title: String, browseId: String, params: String) =
        searchExplorePort.openMoodCategory(title, browseId, params)

internal fun LibraryAndPlaylistsController.onClearMoodCategory() = searchExplorePort.clearMoodStateForOverlay()

internal fun LibraryAndPlaylistsController.onSearchFallback(query: String) = searchExplorePort.search(query)

internal fun LibraryAndPlaylistsController.onPrefetchTracks(tracks: List<AndroidTrack>, delayMs: Long) = playbackActionsPort.prefetchStreams(tracks, delayMs)

internal fun LibraryAndPlaylistsController.onCancelPrefetch() = playbackActionsPort.cancelPrefetch()

internal fun LibraryAndPlaylistsController.onFilterHomeShelvesDisliked(dislikedIds: Set<String>) = searchExplorePort.filterDislikedShelves(dislikedIds)

internal fun LibraryAndPlaylistsController.onRateLimitError(err: Throwable) = searchExplorePort.handleRateLimitIfNeeded(err)

internal fun LibraryAndPlaylistsController.currentLangCode(): String =
        resolveEffectiveLanguageCode(preferences.state.value.appLanguage).trim().lowercase(Locale.ROOT).ifEmpty { "en" }

internal fun LibraryAndPlaylistsController.invalidatePlaylistCache(playlistId: String) {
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

internal fun LibraryAndPlaylistsController.filterPinnedForActiveProvider(
        entries: List<PinnedCollectionEntry>,
        providerKey: String = activeProviderKeyProvider(),
    ): List<PinnedCollectionEntry> =
        entries.filter { belongsToActiveProviderOrPersonal(it.id, providerKey) }

internal fun LibraryAndPlaylistsController.resolveProviderArtistSubscriptionState(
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

    internal data class ReconciledFollowedArtists(
        val artists: List<AndroidHomeCard>,
        val followedKeys: Set<String>,
        val pendingUnfollowed: Set<String>,
    )

internal fun LibraryAndPlaylistsController.reconcileRemoteFollowedArtists(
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

internal fun LibraryAndPlaylistsController.putCachedArtistPageReturningChanged(page: AndroidArtistPage, queryName: String = ""): Boolean {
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

internal fun LibraryAndPlaylistsController.seedArtistCardsFromShelves(shelves: List<AndroidHomeShelf>) {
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
