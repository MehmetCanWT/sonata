/*
 * Shared controller environment, read-only StateFlow slices, and narrow domain ports
 * collapsing the 240+ closure constructor wiring web across SonataViewModel controllers.
 */
package dev.sonata.android.viewmodel

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.OfflineVideoMedia
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.PlaybackGenerationCounter
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack
import java.io.File

internal interface EngineAccess {
    val engineInitFailed: Boolean
    suspend fun requireCatalogAuthOrNull(): CatalogAuthGateway?
    suspend fun requireMediaStreamOrNull(): MediaStreamGateway?
    suspend fun requireServersOrNull(): ServersGateway?
    suspend fun requirePersonalStatsOrNull(): PersonalStatsGateway?
    suspend fun requireAutomixOrNull(): AutomixGateway?
    suspend fun requireExtensionsOrNull(): ExtensionsGateway?
    fun engineUnavailableMessage(): String
    fun ensureBootstrapIfNeeded()
}

internal class CoreControllerEnv(
    val scope: CoroutineScope,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    val preferences: SonataPreferences,
    val engineAccess: EngineAccess,
    val stringsProvider: () -> SonataStrings,
    val statusMessage: MutableStateFlow<String>,
    val cacheDirProvider: (() -> File)? = null,
) {
    fun emitStatus(message: String) {
        statusMessage.value = message
    }
}

internal interface SharedStateSlices {
    val authState: StateFlow<AuthUiState>
    val playbackState: StateFlow<PlaybackUiState>
    val libraryState: StateFlow<LibraryUiState>
    val detailState: StateFlow<CollectionDetailUiState>
    val lastPlayedTracks: StateFlow<List<AndroidTrack>>
    val homeExploreState: StateFlow<HomeExploreUiState>
    val searchState: StateFlow<SearchUiState>
    val serversState: StateFlow<ServersSourcesUiState>
    val videoState: StateFlow<VideoModeUiState>
    val downloads: StateFlow<List<DownloadedTrackRecord>>
}

internal interface NavigationUiPort {
    fun dismissLoginSheet()
    fun setShowServersSheet(visible: Boolean)
    fun setShowStatsScreen(visible: Boolean)
    fun setShowConnectSheet(visible: Boolean)
    fun navigateToSearchTab()
    fun requestExtensionVerification(
        extensionId: String,
        authUrl: String,
        retryTrack: AndroidTrack? = null,
        retrySearch: Boolean = false,
        playbackGeneration: Long? = null,
    )
}

internal interface StreamCachePort {
    fun getCachedStream(trackId: String): AndroidResolvedStream?
    fun putCachedStream(trackId: String, stream: AndroidResolvedStream)
    fun removeCachedStream(trackId: String): AndroidResolvedStream?
    fun clearStreamCache()
    fun clearSelfHostedStreamCaches()
    fun clearServerStreamCaches(serverId: String)
    fun removeActiveCacheKey(trackId: String): String?
    fun activeTrackBadge(trackId: String): String?
    fun clearLyricsFetchedMarker()
}

internal interface DownloadsPort {
    fun isDownloaded(videoId: String): Boolean
    fun isCollectionSynced(collectionId: String): Boolean
    fun localUriFor(videoId: String): String?
    fun localVideoFor(videoId: String): OfflineVideoMedia?
    fun isLegacyAmazonAudio(record: DownloadedTrackRecord, uri: Uri): Boolean
    fun downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack
    fun downloadTrack(track: AndroidTrack, collectionId: String? = null)
    fun downloadCollection(tracks: List<AndroidTrack>, collectionId: String)
    fun onTracksAddedToCollection(collectionId: String, tracks: List<AndroidTrack>)
    fun onTrackRemovedFromCollection(collectionId: String, trackId: String)
    fun reconcileSyncedCollection(collectionId: String, currentTracks: List<AndroidTrack>)
    fun detachLikedTrackAndPruneIfOrphaned(trackId: String)
    fun syncLikedMusicAutoDownloads(likedTracks: List<AndroidTrack>, pruneRemoved: Boolean)
    fun triggerSmartOfflineSync(manual: Boolean = true)
}

internal interface VideoModePort {
    fun getCachedVideoCandidate(trackId: String): AndroidMusicVideoCandidate?
    fun putCachedVideoCandidate(trackId: String, candidate: AndroidMusicVideoCandidate?)
    suspend fun resolveOrFetchMusicVideo(videoId: String): AndroidResolvedMusicVideo?
    fun clearVideoState()
    fun clearVideoCandidateOnPersonalOnly()
    fun cancelPendingVideoSwitch()
    fun probeMusicVideoForTrack(track: AndroidTrack, generation: Long)
    fun startDirectVideoMode(track: AndroidTrack, generation: Long, onFallbackToAudio: () -> Unit)
}

internal interface ConnectTelemetryPort {
    fun autoDataProvider(): LiveAutoDataProvider
    fun playAutoMediaId(mediaId: String)
    fun isRemoteConnectActive(): Boolean
    fun isRemotePlaying(): Boolean
    fun remotePeerName(): String
    suspend fun transferQueue(tracks: List<AndroidTrack>, startIndex: Int)
    suspend fun remoteNext()
    suspend fun remotePrev()
    suspend fun remoteTogglePlayPause(currentPlaying: Boolean)
    suspend fun remoteSeekTo(positionMs: Long)
    suspend fun remotePause()
    fun markPendingRemoteTransfer(trackId: String)
    fun syncRemoteQueueIfConnected(updatedQueue: List<AndroidTrack>, queueIndex: Int, playWhenReady: Boolean)
    fun notifyDiscordSeek()
    fun dispatchScrobbleNowPlaying(track: AndroidTrack)
    fun dispatchScrobbleSubmit(track: AndroidTrack, timestampUnix: ULong)
    fun dispatchRecordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    )
}

internal interface PlaybackActionsPort {
    val playbackGeneration: PlaybackGenerationCounter
    val playbackClock: PlaybackClockState
    val activeQueuePlaylistId: String?
    fun mediaController(): MediaController?
    fun playTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>? = null,
        preserveOrder: Boolean = false,
        explicitQueueIndex: Int? = null,
        originalQueueOverride: List<AndroidTrack>? = null,
        startInVideoMode: Boolean = false,
    )
    fun toggleShuffle()
    fun updateShuffleAndQueueFromLibrary(
        shuffleEnabled: Boolean,
        queue: List<AndroidTrack>?,
        originalQueue: List<AndroidTrack>?,
        queueIndex: Int?,
        shuffledPlaylistIds: Set<String>?,
    )
    fun stageCrossfadeNextIfEligible()
    fun cancelCrossfadeJobsAndAudio()
    fun cancelQualityUpgrade()
    fun clearUpgradingQualityFlag()
    fun updateStreamBadge(badge: String)
    fun setBaseStreamBadge(trackId: String, badge: String)
    fun resolveDisplayBadgeForTrack(trackId: String, initialBadge: String): String
    fun buildMediaItem(track: AndroidTrack, stream: AndroidResolvedStream): MediaItem
    fun buildOfflineMediaItem(track: AndroidTrack, localUri: String): MediaItem
    fun resolveReplayGainForOfflineUri(track: AndroidTrack, uriString: String, generation: Long)
    fun launchBackgroundQualityUpgrade(
        generation: Long,
        effectiveTrack: AndroidTrack,
        currentStream: AndroidResolvedStream,
    )
    fun ensureCanvasIfMissing(track: AndroidTrack, generation: Long)
    fun isGenerationActive(generation: Long, trackId: String? = null): Boolean
    fun applyAudioSettings(state: SonataSettingsState)
    fun buildPreferredArtists(): List<String>
    fun selectDistinctArtistIds(tracks: List<AndroidTrack>, maxCount: Int): List<String>
    fun prefetchStreams(tracks: List<AndroidTrack>, delayMs: Long = 1_500L)
    fun cancelPrefetch()
    fun hideLyricsOnTabSwitch()
    fun ensureFallbackActiveTrackFromHome(firstTracks: List<AndroidTrack>)
    fun scheduleWarmupAndPrefetchFromHome(displayShelves: List<AndroidHomeShelf>)
    fun fetchLyricsInBackground(track: AndroidTrack)
    fun pauseLocalPlaybackForConnect()
    fun applyRemoteMirroredState(
        isRemoteConnectActive: Boolean,
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        isPlaying: Boolean,
        streamBadge: String,
    )
    fun applyLocalRestoredState(
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        streamBadge: String,
    )
}

internal interface LibraryActionsPort {
    fun setAddToPlaylistStatus(msg: String?)
    fun closeCollection()
    fun openArtist(browseId: String, name: String = "")
    fun openServerAlbumById(
        albumId: String,
        albumTitle: String,
        artistName: String,
        coverUrl: String?,
        year: String?,
    )
    fun refreshOpenDownloadsCollectionIfVisible()
    fun recordLastPlayed(track: AndroidTrack)
    fun mergeYtmListeningHistory(ytmHistory: List<AndroidTrack>)
    suspend fun resolveYtmVideoIdForTrack(catalogAuth: CatalogAuthGateway, track: AndroidTrack): String?
    fun toggleStarTrack(trackId: String)
    fun resolveTrackCollectionContext(trackId: String): String?
    fun clearTrackCollectionContext(trackId: String)
    suspend fun fetchTracksForCollectionAction(browseId: String): List<AndroidTrack>
    fun putAutoPlaylistTracks(playlistId: String, tracks: List<AndroidTrack>)
    fun applyFetchedRemotePlaylists(remotePlaylists: List<AndroidPlaylist>?)
    fun reconcileAndApplyHomeLikedTracks(likedTracks: List<AndroidTrack>)
    fun applyFetchedSavedAlbumsAndFollowedArtists(albums: List<AndroidHomeCard>, artists: List<AndroidHomeCard>)
    fun refreshRecentArtistCardsForShelves(shelves: List<AndroidHomeShelf>)
    fun resetRemotePlaylistsToLocalOnly()
    fun clearArtistPageCache()
}

internal interface SearchExplorePort {
    fun openMoodCategory(title: String, browseId: String = "", params: String = "")
    fun clearMoodStateForOverlay()
    fun search(overrideQuery: String? = null)
    fun filterDislikedShelves(dislikedIds: Set<String>)
    fun handleRateLimitIfNeeded(err: Throwable)
}

internal interface SourcesPort {
    fun scanLocalMusic()
    fun resolveLocalContentUri(trackId: String): String?
    fun resolveLocalInitialBadge(trackId: String): String
}
