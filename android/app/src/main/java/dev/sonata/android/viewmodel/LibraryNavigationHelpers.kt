/*
 * Domain controller owning LibraryUiState, CollectionDetailUiState, liked/disliked/subscribed state,
 * pinned & saved collections, personal/local/YTM playlist mutations, FIFO track reordering,
 * listening history, and artist/collection browsing.
 */
package dev.sonata.android.viewmodel

import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.ui.i18n.sourcesStrings
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidTrack
import java.util.Locale

internal fun LibraryAndPlaylistsController.enqueueSingleTrack(track: AndroidTrack, isPlayNext: Boolean) {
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
    }

internal fun LibraryAndPlaylistsController.isRemoteAlbumCollection(id: String, kindLabel: String): Boolean {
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

internal suspend fun LibraryAndPlaylistsController.buildPersonalArtistPage(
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
                        metaAvatar = matchedArtistCard.thumbnailUrl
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
