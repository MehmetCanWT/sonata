/*
 * Compile-time lazy port adapters breaking circular `by lazy` initialization between
 * sibling SonataViewModel controllers without reflection or controller constructor churn.
 */
package dev.sonata.android.viewmodel

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.OfflineVideoMedia
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.PlaybackGenerationCounter
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack

internal class LazyStreamCachePort(
    private val provider: () -> StreamCachePort,
) : StreamCachePort {
    override fun getCachedStream(trackId: String): AndroidResolvedStream? = provider().getCachedStream(trackId)
    override fun putCachedStream(trackId: String, stream: AndroidResolvedStream) = provider().putCachedStream(trackId, stream)
    override fun removeCachedStream(trackId: String): AndroidResolvedStream? = provider().removeCachedStream(trackId)
    override fun clearStreamCache() = provider().clearStreamCache()
    override fun clearSelfHostedStreamCaches() = provider().clearSelfHostedStreamCaches()
    override fun clearServerStreamCaches(serverId: String) = provider().clearServerStreamCaches(serverId)
    override fun removeActiveCacheKey(trackId: String): String? = provider().removeActiveCacheKey(trackId)
    override fun activeTrackBadge(trackId: String): String? = provider().activeTrackBadge(trackId)
    override fun clearLyricsFetchedMarker() = provider().clearLyricsFetchedMarker()
}

internal class LazyDownloadsPort(
    private val provider: () -> DownloadsPort,
) : DownloadsPort {
    override fun isDownloaded(videoId: String): Boolean = provider().isDownloaded(videoId)
    override fun isCollectionSynced(collectionId: String): Boolean = provider().isCollectionSynced(collectionId)
    override fun localUriFor(videoId: String): String? = provider().localUriFor(videoId)
    override fun localVideoFor(videoId: String): OfflineVideoMedia? = provider().localVideoFor(videoId)
    override fun isLegacyAmazonAudio(record: DownloadedTrackRecord, uri: Uri): Boolean = provider().isLegacyAmazonAudio(record, uri)
    override fun downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack = provider().downloadedRecordToTrack(record)
    override fun downloadTrack(track: AndroidTrack, collectionId: String?) = provider().downloadTrack(track, collectionId)
    override fun downloadCollection(tracks: List<AndroidTrack>, collectionId: String) = provider().downloadCollection(tracks, collectionId)
    override fun onTracksAddedToCollection(collectionId: String, tracks: List<AndroidTrack>) = provider().onTracksAddedToCollection(collectionId, tracks)
    override fun onTrackRemovedFromCollection(collectionId: String, trackId: String) = provider().onTrackRemovedFromCollection(collectionId, trackId)
    override fun reconcileSyncedCollection(collectionId: String, currentTracks: List<AndroidTrack>) = provider().reconcileSyncedCollection(collectionId, currentTracks)
    override fun detachLikedTrackAndPruneIfOrphaned(trackId: String) = provider().detachLikedTrackAndPruneIfOrphaned(trackId)
    override fun syncLikedMusicAutoDownloads(likedTracks: List<AndroidTrack>, pruneRemoved: Boolean) = provider().syncLikedMusicAutoDownloads(likedTracks, pruneRemoved)
    override fun triggerSmartOfflineSync(manual: Boolean) = provider().triggerSmartOfflineSync(manual)
}

internal class LazyVideoModePort(
    private val provider: () -> VideoModePort,
) : VideoModePort {
    override fun getCachedVideoCandidate(trackId: String): AndroidMusicVideoCandidate? = provider().getCachedVideoCandidate(trackId)
    override fun putCachedVideoCandidate(trackId: String, candidate: AndroidMusicVideoCandidate?) = provider().putCachedVideoCandidate(trackId, candidate)
    override suspend fun resolveOrFetchMusicVideo(videoId: String): AndroidResolvedMusicVideo? = provider().resolveOrFetchMusicVideo(videoId)
    override fun clearVideoState() = provider().clearVideoState()
    override fun clearVideoCandidateOnPersonalOnly() = provider().clearVideoCandidateOnPersonalOnly()
    override fun cancelPendingVideoSwitch() = provider().cancelPendingVideoSwitch()
    override fun probeMusicVideoForTrack(track: AndroidTrack, generation: Long) = provider().probeMusicVideoForTrack(track, generation)
    override fun startDirectVideoMode(track: AndroidTrack, generation: Long, onFallbackToAudio: () -> Unit) = provider().startDirectVideoMode(track, generation, onFallbackToAudio)
}

internal class LazyConnectTelemetryPort(
    private val provider: () -> ConnectTelemetryPort,
) : ConnectTelemetryPort {
    override fun autoDataProvider(): LiveAutoDataProvider = provider().autoDataProvider()
    override fun playAutoMediaId(mediaId: String) = provider().playAutoMediaId(mediaId)
    override fun isRemoteConnectActive(): Boolean = provider().isRemoteConnectActive()
    override fun isRemotePlaying(): Boolean = provider().isRemotePlaying()
    override fun remotePeerName(): String = provider().remotePeerName()
    override suspend fun transferQueue(tracks: List<AndroidTrack>, startIndex: Int) = provider().transferQueue(tracks, startIndex)
    override suspend fun remoteNext() = provider().remoteNext()
    override suspend fun remotePrev() = provider().remotePrev()
    override suspend fun remoteTogglePlayPause(currentPlaying: Boolean) = provider().remoteTogglePlayPause(currentPlaying)
    override suspend fun remoteSeekTo(positionMs: Long) = provider().remoteSeekTo(positionMs)
    override suspend fun remotePause() = provider().remotePause()
    override fun markPendingRemoteTransfer(trackId: String) = provider().markPendingRemoteTransfer(trackId)
    override fun syncRemoteQueueIfConnected(updatedQueue: List<AndroidTrack>, queueIndex: Int, playWhenReady: Boolean) =
        provider().syncRemoteQueueIfConnected(updatedQueue, queueIndex, playWhenReady)
    override fun notifyDiscordSeek() = provider().notifyDiscordSeek()
    override fun dispatchScrobbleNowPlaying(track: AndroidTrack) = provider().dispatchScrobbleNowPlaying(track)
    override fun dispatchScrobbleSubmit(track: AndroidTrack, timestampUnix: ULong) = provider().dispatchScrobbleSubmit(track, timestampUnix)
    override fun dispatchRecordListeningStat(track: AndroidTrack, sourceTag: String, playedSecs: ULong, playedAtUnix: ULong?) =
        provider().dispatchRecordListeningStat(track, sourceTag, playedSecs, playedAtUnix)
}

internal class LazyPlaybackActionsPort(
    private val provider: () -> PlaybackActionsPort,
) : PlaybackActionsPort {
    override val playbackGeneration: PlaybackGenerationCounter get() = provider().playbackGeneration
    override val playbackClock: PlaybackClockState get() = provider().playbackClock
    override val activeQueuePlaylistId: String? get() = provider().activeQueuePlaylistId
    override fun mediaController(): MediaController? = provider().mediaController()
    override fun playTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>?,
        preserveOrder: Boolean,
        explicitQueueIndex: Int?,
        originalQueueOverride: List<AndroidTrack>?,
        startInVideoMode: Boolean,
    ) = provider().playTrack(track, queueList, preserveOrder, explicitQueueIndex, originalQueueOverride, startInVideoMode)
    override fun toggleShuffle() = provider().toggleShuffle()
    override fun updateShuffleAndQueueFromLibrary(
        shuffleEnabled: Boolean,
        queue: List<AndroidTrack>?,
        originalQueue: List<AndroidTrack>?,
        queueIndex: Int?,
        shuffledPlaylistIds: Set<String>?,
    ) = provider().updateShuffleAndQueueFromLibrary(shuffleEnabled, queue, originalQueue, queueIndex, shuffledPlaylistIds)
    override fun stageCrossfadeNextIfEligible() = provider().stageCrossfadeNextIfEligible()
    override fun cancelCrossfadeJobsAndAudio() = provider().cancelCrossfadeJobsAndAudio()
    override fun cancelQualityUpgrade() = provider().cancelQualityUpgrade()
    override fun clearUpgradingQualityFlag() = provider().clearUpgradingQualityFlag()
    override fun updateStreamBadge(badge: String) = provider().updateStreamBadge(badge)
    override fun setBaseStreamBadge(trackId: String, badge: String) = provider().setBaseStreamBadge(trackId, badge)
    override fun resolveDisplayBadgeForTrack(trackId: String, initialBadge: String): String =
        provider().resolveDisplayBadgeForTrack(trackId, initialBadge)
    override fun buildMediaItem(track: AndroidTrack, stream: AndroidResolvedStream): MediaItem =
        provider().buildMediaItem(track, stream)
    override fun buildOfflineMediaItem(track: AndroidTrack, localUri: String): MediaItem =
        provider().buildOfflineMediaItem(track, localUri)
    override fun resolveReplayGainForOfflineUri(track: AndroidTrack, uriString: String, generation: Long) =
        provider().resolveReplayGainForOfflineUri(track, uriString, generation)
    override fun launchBackgroundQualityUpgrade(generation: Long, effectiveTrack: AndroidTrack, currentStream: AndroidResolvedStream) =
        provider().launchBackgroundQualityUpgrade(generation, effectiveTrack, currentStream)
    override fun ensureCanvasIfMissing(track: AndroidTrack, generation: Long) = provider().ensureCanvasIfMissing(track, generation)
    override fun isGenerationActive(generation: Long, trackId: String?): Boolean = provider().isGenerationActive(generation, trackId)
    override fun applyAudioSettings(state: SonataSettingsState) = provider().applyAudioSettings(state)
    override fun buildPreferredArtists(): List<String> = provider().buildPreferredArtists()
    override fun selectDistinctArtistIds(tracks: List<AndroidTrack>, maxCount: Int): List<String> =
        provider().selectDistinctArtistIds(tracks, maxCount)
    override fun prefetchStreams(tracks: List<AndroidTrack>, delayMs: Long) = provider().prefetchStreams(tracks, delayMs)
    override fun cancelPrefetch() = provider().cancelPrefetch()
    override fun hideLyricsOnTabSwitch() = provider().hideLyricsOnTabSwitch()
    override fun ensureFallbackActiveTrackFromHome(firstTracks: List<AndroidTrack>) = provider().ensureFallbackActiveTrackFromHome(firstTracks)
    override fun scheduleWarmupAndPrefetchFromHome(displayShelves: List<AndroidHomeShelf>) = provider().scheduleWarmupAndPrefetchFromHome(displayShelves)
    override fun fetchLyricsInBackground(track: AndroidTrack) = provider().fetchLyricsInBackground(track)
    override fun pauseLocalPlaybackForConnect() = provider().pauseLocalPlaybackForConnect()
    override fun applyRemoteMirroredState(
        isRemoteConnectActive: Boolean,
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        isPlaying: Boolean,
        streamBadge: String,
    ) = provider().applyRemoteMirroredState(isRemoteConnectActive, activeTrack, queue, queueIndex, isPlaying, streamBadge)
    override fun applyLocalRestoredState(
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        streamBadge: String,
    ) = provider().applyLocalRestoredState(activeTrack, queue, queueIndex, streamBadge)
}

internal class LazyLibraryActionsPort(
    private val provider: () -> LibraryActionsPort,
) : LibraryActionsPort {
    override fun setAddToPlaylistStatus(msg: String?) = provider().setAddToPlaylistStatus(msg)
    override fun closeCollection() = provider().closeCollection()
    override fun openArtist(browseId: String, name: String) = provider().openArtist(browseId, name)
    override fun openServerAlbumById(
        albumId: String,
        albumTitle: String,
        artistName: String,
        coverUrl: String?,
        year: String?,
    ) = provider().openServerAlbumById(albumId, albumTitle, artistName, coverUrl, year)
    override fun refreshOpenDownloadsCollectionIfVisible() = provider().refreshOpenDownloadsCollectionIfVisible()
    override fun recordLastPlayed(track: AndroidTrack) = provider().recordLastPlayed(track)
    override fun mergeYtmListeningHistory(ytmHistory: List<AndroidTrack>) = provider().mergeYtmListeningHistory(ytmHistory)
    override suspend fun resolveYtmVideoIdForTrack(catalogAuth: CatalogAuthGateway, track: AndroidTrack): String? =
        provider().resolveYtmVideoIdForTrack(catalogAuth, track)
    override fun toggleStarTrack(trackId: String) = provider().toggleStarTrack(trackId)
    override fun resolveTrackCollectionContext(trackId: String): String? = provider().resolveTrackCollectionContext(trackId)
    override fun clearTrackCollectionContext(trackId: String) = provider().clearTrackCollectionContext(trackId)
    override suspend fun fetchTracksForCollectionAction(browseId: String): List<AndroidTrack> =
        provider().fetchTracksForCollectionAction(browseId)
    override fun putAutoPlaylistTracks(playlistId: String, tracks: List<AndroidTrack>) = provider().putAutoPlaylistTracks(playlistId, tracks)
    override fun applyFetchedRemotePlaylists(remotePlaylists: List<AndroidPlaylist>?) = provider().applyFetchedRemotePlaylists(remotePlaylists)
    override fun reconcileAndApplyHomeLikedTracks(likedTracks: List<AndroidTrack>) = provider().reconcileAndApplyHomeLikedTracks(likedTracks)
    override fun applyFetchedSavedAlbumsAndFollowedArtists(albums: List<AndroidHomeCard>, artists: List<AndroidHomeCard>) =
        provider().applyFetchedSavedAlbumsAndFollowedArtists(albums, artists)
    override fun refreshRecentArtistCardsForShelves(shelves: List<AndroidHomeShelf>) = provider().refreshRecentArtistCardsForShelves(shelves)
    override fun resetRemotePlaylistsToLocalOnly() = provider().resetRemotePlaylistsToLocalOnly()
    override fun clearArtistPageCache() = provider().clearArtistPageCache()
}

internal class LazySearchExplorePort(
    private val provider: () -> SearchExplorePort,
) : SearchExplorePort {
    override fun openMoodCategory(title: String, browseId: String, params: String) = provider().openMoodCategory(title, browseId, params)
    override fun clearMoodStateForOverlay() = provider().clearMoodStateForOverlay()
    override fun search(overrideQuery: String?) = provider().search(overrideQuery)
    override fun filterDislikedShelves(dislikedIds: Set<String>) = provider().filterDislikedShelves(dislikedIds)
    override fun handleRateLimitIfNeeded(err: Throwable) = provider().handleRateLimitIfNeeded(err)
}

internal class LazySourcesPort(
    private val provider: () -> SourcesPort,
) : SourcesPort {
    override fun scanLocalMusic() = provider().scanLocalMusic()
    override fun resolveLocalContentUri(trackId: String): String? = provider().resolveLocalContentUri(trackId)
    override fun resolveLocalInitialBadge(trackId: String): String = provider().resolveLocalInitialBadge(trackId)
}
