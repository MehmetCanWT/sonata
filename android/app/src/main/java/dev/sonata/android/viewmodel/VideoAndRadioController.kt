/*
 * Domain controller owning Music Video mode switching/quality selection,
 * animated Canvas/Video candidate discovery, and Radio / Personal / Discovery station generators.
 */
package dev.sonata.android.viewmodel

import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.ServerSourceSummary
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.PlaybackGenerationCounter
import dev.sonata.android.playback.mapMusicToVideoMs
import dev.sonata.android.playback.mapVideoToMusicMs
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidVideoQualityStream

internal class VideoAndRadioController(
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    private val downloadsPort: DownloadsPort,
    private val playbackActionsPort: PlaybackActionsPort,
    private val streamCachePort: StreamCachePort,
    private val audioCoordinator: AudioPipelineCoordinator = AudioPipelineCoordinator.shared,
    private val personalMixesProvider: () -> List<uniffi.sonata_android.AndroidPersonalMix> = { emptyList() },
) : VideoModePort {
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val mainDispatcher get() = env.mainDispatcher
    private val preferences get() = env.preferences
    private val downloadManager get() = downloadsPort
    private val playbackGeneration get() = playbackActionsPort.playbackGeneration
    private val playbackClock get() = playbackActionsPort.playbackClock
    private suspend fun catalogAuthProvider(): CatalogAuthGateway? = env.engineAccess.requireCatalogAuthOrNull()
    private suspend fun mediaProvider(): MediaStreamGateway? = env.engineAccess.requireMediaStreamOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun statusEmitter(message: String) = env.emitStatus(message)
    private fun playbackStateProvider(): PlaybackUiState = slices.playbackState.value
    private fun controllerProvider(): MediaController? = playbackActionsPort.mediaController()
    private fun downloadsProvider(): List<DownloadedTrackRecord> = slices.downloads.value
    private fun downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack = downloadsPort.downloadedRecordToTrack(record)
    private fun localTracksProvider(): List<LocalAudioTrack> = slices.serversState.value.localMusicLibrary.tracks
    private fun personalPlaylistsProvider(): List<AndroidPersonalPlaylist> = slices.libraryState.value.personalPlaylists
    private fun serverSnapshotsProvider(): Map<String, ServerSourceSummary> = slices.serversState.value.serverSourceSnapshots
    private fun dislikedTrackIdsProvider(): Set<String> = slices.libraryState.value.dislikedTrackIds
    private fun likedTrackIdsProvider(): Set<String> = slices.libraryState.value.likedTrackIds
    private fun lastPlayedProvider(): List<AndroidTrack> = slices.lastPlayedTracks.value
    private fun shelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.shelves
    private fun exploreShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.exploreShelves
    private fun radioMixShelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.radioMixShelves
    private fun buildPreferredArtists(): List<String> = playbackActionsPort.buildPreferredArtists()
    private fun selectDistinctArtistIds(tracks: List<AndroidTrack>, maxCount: Int): List<String> =
        playbackActionsPort.selectDistinctArtistIds(tracks, maxCount)
    private fun isGenerationActive(generation: Long, trackId: String): Boolean =
        playbackActionsPort.isGenerationActive(generation, trackId)
    private fun applyAudioSettings(state: dev.sonata.android.data.SonataSettingsState) =
        playbackActionsPort.applyAudioSettings(state)
    private fun stageCrossfadeNextIfEligible() = playbackActionsPort.stageCrossfadeNextIfEligible()
    private fun cancelCrossfadeJobsAndAudio() = playbackActionsPort.cancelCrossfadeJobsAndAudio()
    private fun cancelUpgradeJob() = playbackActionsPort.cancelQualityUpgrade()
    private fun clearUpgradingQualityFlag() = playbackActionsPort.clearUpgradingQualityFlag()
    private fun updateStreamBadge(badge: String) = playbackActionsPort.updateStreamBadge(badge)
    private fun setBaseStreamBadge(trackId: String, badge: String) = playbackActionsPort.setBaseStreamBadge(trackId, badge)
    private fun resolveDisplayBadgeForTrack(trackId: String, initialBadge: String): String =
        playbackActionsPort.resolveDisplayBadgeForTrack(trackId, initialBadge)
    private fun getCachedStream(trackId: String): AndroidResolvedStream? = streamCachePort.getCachedStream(trackId)
    private fun putCachedStream(trackId: String, stream: AndroidResolvedStream) = streamCachePort.putCachedStream(trackId, stream)
    private fun buildMediaItem(track: AndroidTrack, stream: AndroidResolvedStream): MediaItem =
        playbackActionsPort.buildMediaItem(track, stream)
    private fun buildOfflineMediaItem(track: AndroidTrack, localUri: String): MediaItem =
        playbackActionsPort.buildOfflineMediaItem(track, localUri)
    private fun resolveReplayGainForOfflineUri(track: AndroidTrack, uriString: String, generation: Long) =
        playbackActionsPort.resolveReplayGainForOfflineUri(track, uriString, generation)
    private fun launchBackgroundQualityUpgrade(
        generation: Long,
        track: AndroidTrack,
        stream: AndroidResolvedStream,
    ) = playbackActionsPort.launchBackgroundQualityUpgrade(generation, track, stream)
    private fun ensureCanvasIfMissing(track: AndroidTrack, generation: Long) =
        playbackActionsPort.ensureCanvasIfMissing(track, generation)
    private fun onPlayTrack(track: AndroidTrack, queue: List<AndroidTrack>) =
        playbackActionsPort.playTrack(track, queue)
    private fun supportsMusicVideoProvider(): Boolean = slices.authState.value.capabilities.supportsMusicVideo

    private val _videoState = MutableStateFlow(VideoModeUiState())
    val videoState: StateFlow<VideoModeUiState> = _videoState.asStateFlow()

    internal val musicVideoCandidateCache = TimedBoundedCache<String, CandidateEntry>(
        maxEntries = MAX_VIDEO_CANDIDATE_CACHE_ENTRIES,
        ttlMs = ARTIST_CACHE_TTL_MS,
    )
    internal val resolvedMusicVideoCache = TimedBoundedCache<String, AndroidResolvedMusicVideo>(
        maxEntries = MAX_RESOLVED_VIDEO_CACHE_ENTRIES,
        ttlMs = STREAM_CACHE_TTL_MS,
    )

    internal data class CandidateEntry(val candidate: AndroidMusicVideoCandidate?)

    private var musicVideoProbeJob: Job? = null
    private var videoSwitchJob: Job? = null

    override fun cancelPendingVideoSwitch() {
        videoSwitchJob?.cancel()
        videoSwitchJob = null
    }

    override fun getCachedVideoCandidate(trackId: String): AndroidMusicVideoCandidate? =
        musicVideoCandidateCache.get(trackId)?.candidate

    override fun putCachedVideoCandidate(trackId: String, candidate: AndroidMusicVideoCandidate?) {
        musicVideoCandidateCache.put(trackId, CandidateEntry(candidate))
    }

    override fun clearVideoState() {
        musicVideoProbeJob?.cancel()
        videoSwitchJob?.cancel()
        _videoState.update { state ->
            if (!state.videoModeEnabled &&
                !state.videoFullscreen &&
                state.musicVideoCandidate == null &&
                state.availableVideoQualities.isEmpty() &&
                !state.videoLoading
            ) {
                state
            } else {
                VideoModeUiState()
            }
        }
    }

    override fun clearVideoCandidateOnPersonalOnly() {
        musicVideoProbeJob?.cancel()
        _videoState.update { it.copy(musicVideoCandidate = null, videoFullscreen = false) }
    }

    fun setVideoFullscreen(fullscreen: Boolean) {
        _videoState.update {
            if (it.videoModeEnabled) it.copy(videoFullscreen = fullscreen) else it.copy(videoFullscreen = false)
        }
    }

    override fun probeMusicVideoForTrack(
        track: AndroidTrack,
        generation: Long,
    ) {
        musicVideoProbeJob?.cancel()
        val trackId = track.id.trim()
        if (preferences.state.value.personalOnlyMode ||
            !supportsMusicVideoProvider() ||
            trackId.isBlank() ||
            !isYtmNativeTrackId(trackId)
        ) {
            _videoState.update { state ->
                if (isGenerationActive(generation, track.id)) state.copy(musicVideoCandidate = null) else state
            }
            return
        }
        val offlineVideo = downloadManager.localVideoFor(trackId)
        val offlineFallback = offlineVideo?.let {
            AndroidMusicVideoCandidate(
                videoId = trackId,
                title = track.title,
                thumbnailUrl = track.thumbnailUrl,
                durationSecs = track.durationSecs,
                syncSegments = it.syncSegments,
            )
        }
        if (offlineFallback != null) {
            _videoState.update { state ->
                if (isGenerationActive(generation, track.id)) state.copy(musicVideoCandidate = offlineFallback) else state
            }
        }
        val cached = musicVideoCandidateCache.get(trackId)
        if (cached != null) {
            val resolvedCandidate = cached.candidate?.let { cand ->
                if (cand.syncSegments.isEmpty() && offlineVideo?.syncSegments?.isNotEmpty() == true) {
                    cand.copy(syncSegments = offlineVideo.syncSegments)
                } else {
                    cand
                }
            } ?: offlineFallback
            _videoState.update { state ->
                if (isGenerationActive(generation, track.id)) state.copy(musicVideoCandidate = resolvedCandidate) else state
            }
            return
        }
        musicVideoProbeJob = scope.launch(ioDispatcher) {
            val media = mediaProvider() ?: return@launch
            val fetched = runSuspendCatching { media.resolveMusicVideoCandidate(track) }.getOrNull()
            val candidate = fetched?.let { cand ->
                if (cand.syncSegments.isEmpty() && offlineVideo?.syncSegments?.isNotEmpty() == true) {
                    cand.copy(syncSegments = offlineVideo.syncSegments)
                } else {
                    cand
                }
            }
            if (candidate != null || offlineFallback == null) {
                musicVideoCandidateCache.put(trackId, CandidateEntry(candidate))
            }
            val effectiveCandidate = candidate ?: offlineFallback
            if (isActive && isGenerationActive(generation, track.id)) {
                _videoState.update { state ->
                    if (isGenerationActive(generation, track.id)) state.copy(musicVideoCandidate = effectiveCandidate) else state
                }
            }
        }
    }

    override suspend fun resolveOrFetchMusicVideo(videoId: String): AndroidResolvedMusicVideo? {
        resolvedMusicVideoCache.get(videoId)?.let { return it }
        val media = mediaProvider() ?: return null
        val fetched = runSuspendCatching { media.resolveMusicVideoStreams(videoId) }.getOrNull()
            ?: return null
        if (fetched.qualities.isNotEmpty()) {
            resolvedMusicVideoCache.put(videoId, fetched)
        }
        return fetched
    }

    override fun startDirectVideoMode(
        track: AndroidTrack,
        generation: Long,
        onFallbackToAudio: () -> Unit,
    ) {
        musicVideoProbeJob?.cancel()
        videoSwitchJob?.cancel()
        cancelUpgradeJob()
        cancelCrossfadeJobsAndAudio()
        audioCoordinator.applyCrossfade(false, preferences.state.value.crossfadeSeconds)

        val offlineVideo = downloadManager.localVideoFor(track.id)
        val initialCandidate = AndroidMusicVideoCandidate(
            videoId = track.id,
            title = track.title,
            thumbnailUrl = track.thumbnailUrl,
            durationSecs = track.durationSecs,
            syncSegments = offlineVideo?.syncSegments.orEmpty(),
        )
        musicVideoCandidateCache.put(track.id, CandidateEntry(initialCandidate))
        _videoState.update {
            it.copy(
                musicVideoCandidate = initialCandidate,
                videoModeEnabled = true,
                videoLoading = true,
            )
        }
        clearUpgradingQualityFlag()
        statusEmitter(stringsProvider().loadingVideo)

        videoSwitchJob = scope.launch(ioDispatcher) {
            if (offlineVideo != null) {
                val offlineItem = buildOfflineMediaItem(track, offlineVideo.videoUri)
                val startedOffline = withContext(mainDispatcher) {
                    if (!isGenerationActive(generation, track.id)) false
                    else audioCoordinator.playVideoStream(
                        videoUrl = offlineVideo.videoUri,
                        audioUrl = offlineVideo.audioUri,
                        mediaItem = offlineItem,
                        startPositionMs = 0L,
                        playWhenReady = true,
                    )
                }
                if (startedOffline && isActive && isGenerationActive(generation, track.id)) {
                    val offlineHeight = offlineVideo.qualityHeight.takeIf { it > 0 } ?: 720
                    val cachedQualities = resolvedMusicVideoCache.get(track.id)?.qualities.orEmpty()
                    val qualities = if (cachedQualities.any { it.height.toInt() == offlineHeight }) {
                        cachedQualities
                    } else {
                        val syntheticOffline = AndroidVideoQualityStream(
                            qualityLabel = offlineVideo.qualityLabel,
                            height = offlineHeight.toUInt(),
                            fps = 30u,
                            videoUrl = offlineVideo.videoUri,
                            mimeType = "video/mp4",
                            bitrateBps = 0uL,
                            isMuxed = offlineVideo.audioUri == null,
                        )
                        (listOf(syntheticOffline) + cachedQualities).sortedByDescending { it.height.toInt() }
                    }
                    val offlineLabel = stringsProvider().offlineLabel
                    _videoState.update {
                        it.copy(
                            videoModeEnabled = true,
                            videoLoading = false,
                            availableVideoQualities = qualities,
                            activeVideoQualityLabel = offlineVideo.qualityLabel,
                            activeVideoQualityHeight = offlineHeight,
                        )
                    }
                    updateStreamBadge("$offlineLabel · ${offlineVideo.qualityLabel}")
                    statusEmitter("${stringsProvider().videoMode} · $offlineLabel · ${offlineVideo.qualityLabel}")
                    return@launch
                }
            }

            val resolved = resolveOrFetchMusicVideo(track.id)
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            val selected = resolved?.qualities?.takeIf { it.isNotEmpty() }?.let { qualities ->
                SonataViewModel.selectVideoQualityStream(
                    qualities = qualities,
                    preference = preferences.state.value.videoQuality,
                )
            }
            if (resolved == null || selected == null) {
                if (isGenerationActive(generation, track.id)) {
                    _videoState.update {
                        it.copy(videoLoading = false, videoModeEnabled = false, videoFullscreen = false)
                    }
                    audioCoordinator.setVideoModePlayback(false)
                    applyAudioSettings(preferences.state.value)
                    onFallbackToAudio()
                }
                return@launch
            }

            val mediaItem = buildMediaItem(
                track,
                AndroidResolvedStream(url = selected.videoUrl, badge = resolved.audioBadge, headers = resolved.headers),
            )
            val audioForVideo = if (selected.isMuxed) null else resolved.audioUrl
            val badgeLabel = "${selected.qualityLabel} · ${resolved.audioBadge}".trim(' ', '·')
            val started = withContext(mainDispatcher) {
                if (!isGenerationActive(generation, track.id)) false
                else audioCoordinator.playVideoStream(
                    videoUrl = selected.videoUrl,
                    audioUrl = audioForVideo,
                    mediaItem = mediaItem,
                    startPositionMs = 0L,
                    playWhenReady = true,
                )
            }
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            if (!started) {
                _videoState.update {
                    it.copy(videoLoading = false, videoModeEnabled = false, videoFullscreen = false)
                }
                audioCoordinator.setVideoModePlayback(false)
                applyAudioSettings(preferences.state.value)
                onFallbackToAudio()
                return@launch
            }
            _videoState.update {
                it.copy(
                    videoModeEnabled = true,
                    videoLoading = false,
                    availableVideoQualities = resolved.qualities,
                    activeVideoQualityLabel = selected.qualityLabel,
                    activeVideoQualityHeight = selected.height.toInt(),
                )
            }
            updateStreamBadge(badgeLabel)
            statusEmitter("${stringsProvider().videoMode} · ${selected.qualityLabel}")
        }
    }

    fun enableVideoMode() {
        val playbackState = playbackStateProvider()
        val track = playbackState.activeTrack ?: return
        val candidate = _videoState.value.musicVideoCandidate ?: return
        val generation = playbackGeneration.current
        videoSwitchJob?.cancel()
        cancelUpgradeJob()
        cancelCrossfadeJobsAndAudio()
        audioCoordinator.applyCrossfade(false, preferences.state.value.crossfadeSeconds)
        videoSwitchJob = scope.launch(ioDispatcher) {
            if (isGenerationActive(generation, track.id)) {
                _videoState.update { it.copy(videoLoading = true) }
                clearUpgradingQualityFlag()
                statusEmitter(stringsProvider().loadingVideo)
            }
            val offlineVideo = downloadManager.localVideoFor(track.id)
            val syncSegments = candidate.syncSegments.ifEmpty { offlineVideo?.syncSegments.orEmpty() }
            if (offlineVideo != null) {
                val activeMusicPosMs = withContext(mainDispatcher) {
                    controllerProvider()?.currentPosition?.coerceAtLeast(0L) ?: playbackClock.positionMs
                }
                val startVideoPosMs = mapMusicToVideoMs(activeMusicPosMs, syncSegments)
                val shouldPlay = withContext(mainDispatcher) {
                    controllerProvider()?.playWhenReady ?: playbackStateProvider().isPlaying
                }
                val offlineItem = buildOfflineMediaItem(track, offlineVideo.videoUri)
                val startedOffline = withContext(mainDispatcher) {
                    if (!isGenerationActive(generation, track.id)) false
                    else audioCoordinator.playVideoStream(
                        videoUrl = offlineVideo.videoUri,
                        audioUrl = offlineVideo.audioUri,
                        mediaItem = offlineItem,
                        startPositionMs = startVideoPosMs,
                        playWhenReady = shouldPlay,
                    )
                }
                if (startedOffline) {
                    val offlineHeight = offlineVideo.qualityHeight.takeIf { it > 0 } ?: 720
                    val cachedQualities = resolvedMusicVideoCache.get(candidate.videoId)?.qualities.orEmpty()
                    val qualities = if (cachedQualities.any { it.height.toInt() == offlineHeight }) {
                        cachedQualities
                    } else {
                        val syntheticOffline = AndroidVideoQualityStream(
                            qualityLabel = offlineVideo.qualityLabel,
                            height = offlineHeight.toUInt(),
                            fps = 30u,
                            videoUrl = offlineVideo.videoUri,
                            mimeType = "video/mp4",
                            bitrateBps = 0uL,
                            isMuxed = offlineVideo.audioUri == null,
                        )
                        (listOf(syntheticOffline) + cachedQualities).sortedByDescending { it.height.toInt() }
                    }
                    val offlineLabel = stringsProvider().offlineLabel
                    if (isGenerationActive(generation, track.id)) {
                        _videoState.update {
                            it.copy(
                                videoModeEnabled = true,
                                videoLoading = false,
                                availableVideoQualities = qualities,
                                activeVideoQualityLabel = offlineVideo.qualityLabel,
                                activeVideoQualityHeight = offlineHeight,
                            )
                        }
                        updateStreamBadge("$offlineLabel · ${offlineVideo.qualityLabel}")
                        statusEmitter("${stringsProvider().videoMode} · $offlineLabel · ${offlineVideo.qualityLabel}")
                    }
                    return@launch
                }
            }
            val resolved = resolveOrFetchMusicVideo(candidate.videoId)
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            if (resolved == null || resolved.qualities.isEmpty()) {
                handleVideoSwitchFallback(generation, track.id)
                return@launch
            }
            val selected = SonataViewModel.selectVideoQualityStream(
                qualities = resolved.qualities,
                preference = preferences.state.value.videoQuality,
            ) ?: run {
                handleVideoSwitchFallback(generation, track.id)
                return@launch
            }
            val activeMusicPosMs = withContext(mainDispatcher) {
                controllerProvider()?.currentPosition?.coerceAtLeast(0L) ?: playbackClock.positionMs
            }
            val startVideoPosMs = mapMusicToVideoMs(activeMusicPosMs, syncSegments)
            val shouldPlay = withContext(mainDispatcher) {
                controllerProvider()?.playWhenReady ?: playbackStateProvider().isPlaying
            }
            val mediaItem = buildMediaItem(
                track,
                AndroidResolvedStream(url = selected.videoUrl, badge = resolved.audioBadge, headers = resolved.headers),
            )
            val audioForVideo = if (selected.isMuxed) null else resolved.audioUrl
            val badgeLabel = "${selected.qualityLabel} · ${resolved.audioBadge}".trim(' ', '·')
            val started = withContext(mainDispatcher) {
                if (!isGenerationActive(generation, track.id)) false
                else audioCoordinator.playVideoStream(
                    videoUrl = selected.videoUrl,
                    audioUrl = audioForVideo,
                    mediaItem = mediaItem,
                    startPositionMs = startVideoPosMs,
                    playWhenReady = shouldPlay,
                )
            }
            if (!started) {
                if (isGenerationActive(generation, track.id)) {
                    _videoState.update { it.copy(videoLoading = false) }
                    statusEmitter(stringsProvider().videoUnavailableStatus)
                    audioCoordinator.setVideoModePlayback(false)
                    applyAudioSettings(preferences.state.value)
                    stageCrossfadeNextIfEligible()
                }
                return@launch
            }
            if (isGenerationActive(generation, track.id)) {
                _videoState.update {
                    it.copy(
                        videoModeEnabled = true,
                        videoLoading = false,
                        availableVideoQualities = resolved.qualities,
                        activeVideoQualityLabel = selected.qualityLabel,
                        activeVideoQualityHeight = selected.height.toInt(),
                    )
                }
                updateStreamBadge(badgeLabel)
                statusEmitter("${stringsProvider().videoMode} · ${selected.qualityLabel}")
            }
        }
    }

    private fun handleVideoSwitchFallback(generation: Long, trackId: String) {
        if (isGenerationActive(generation, trackId)) {
            _videoState.update {
                it.copy(videoLoading = false, videoModeEnabled = false, videoFullscreen = false)
            }
            statusEmitter(stringsProvider().videoUnavailableStatus)
            audioCoordinator.setVideoModePlayback(false)
            applyAudioSettings(preferences.state.value)
            stageCrossfadeNextIfEligible()
        }
    }

    fun selectVideoQuality(
        preference: VideoQualityPreference,
        explicitHeight: Int? = null,
    ) {
        preferences.update { it.copy(videoQuality = preference) }
        val vid = _videoState.value
        if (!vid.videoModeEnabled) return
        val track = playbackStateProvider().activeTrack ?: return
        val candidate = vid.musicVideoCandidate ?: return
        val generation = playbackGeneration.current
        videoSwitchJob?.cancel()
        videoSwitchJob = scope.launch(ioDispatcher) {
            _videoState.update { if (isGenerationActive(generation, track.id)) it.copy(videoLoading = true) else it }
            val offlineVideo = downloadManager.localVideoFor(track.id)
            val offlineMatches = offlineVideo != null &&
                (explicitHeight == null || (offlineVideo.qualityHeight > 0 && explicitHeight == offlineVideo.qualityHeight))
            if (offlineMatches) {
                val activePosMs = withContext(mainDispatcher) {
                    controllerProvider()?.currentPosition?.coerceAtLeast(0L) ?: playbackClock.positionMs
                }
                val shouldPlay = withContext(mainDispatcher) {
                    controllerProvider()?.playWhenReady ?: playbackStateProvider().isPlaying
                }
                val offlineItem = buildOfflineMediaItem(track, offlineVideo.videoUri)
                val switchedOffline = withContext(mainDispatcher) {
                    if (isGenerationActive(generation, track.id)) {
                        audioCoordinator.playVideoStream(
                            videoUrl = offlineVideo.videoUri,
                            audioUrl = offlineVideo.audioUri,
                            mediaItem = offlineItem,
                            startPositionMs = activePosMs,
                            playWhenReady = shouldPlay,
                        )
                    } else false
                }
                if (switchedOffline && isActive && isGenerationActive(generation, track.id)) {
                    val offlineLabel = stringsProvider().offlineLabel
                    _videoState.update {
                        it.copy(
                            videoLoading = false,
                            activeVideoQualityLabel = offlineVideo.qualityLabel,
                            activeVideoQualityHeight = offlineVideo.qualityHeight,
                        )
                    }
                    updateStreamBadge("$offlineLabel · ${offlineVideo.qualityLabel}")
                    statusEmitter("${stringsProvider().videoMode} · $offlineLabel · ${offlineVideo.qualityLabel}")
                    return@launch
                }
            }
            val resolved = resolveOrFetchMusicVideo(candidate.videoId) ?: run {
                _videoState.update { it.copy(videoLoading = false) }
                return@launch
            }
            val selected = SonataViewModel.selectVideoQualityStream(
                qualities = resolved.qualities,
                preference = preference,
                explicitHeight = explicitHeight,
            ) ?: run {
                _videoState.update { it.copy(videoLoading = false) }
                return@launch
            }
            val activePosMs = withContext(mainDispatcher) {
                controllerProvider()?.currentPosition?.coerceAtLeast(0L) ?: playbackClock.positionMs
            }
            val shouldPlay = withContext(mainDispatcher) {
                controllerProvider()?.playWhenReady ?: playbackStateProvider().isPlaying
            }
            val mediaItem = buildMediaItem(
                track,
                AndroidResolvedStream(url = selected.videoUrl, badge = resolved.audioBadge, headers = resolved.headers),
            )
            val audioForVideo = if (selected.isMuxed) null else resolved.audioUrl
            val badgeLabel = "${selected.qualityLabel} · ${resolved.audioBadge}".trim(' ', '·')
            withContext(mainDispatcher) {
                if (isGenerationActive(generation, track.id)) {
                    audioCoordinator.playVideoStream(
                        videoUrl = selected.videoUrl,
                        audioUrl = audioForVideo,
                        mediaItem = mediaItem,
                        startPositionMs = activePosMs,
                        playWhenReady = shouldPlay,
                    )
                }
            }
            if (isActive && isGenerationActive(generation, track.id)) {
                _videoState.update {
                    it.copy(
                        videoLoading = false,
                        availableVideoQualities = resolved.qualities,
                        activeVideoQualityLabel = selected.qualityLabel,
                        activeVideoQualityHeight = selected.height.toInt(),
                    )
                }
                updateStreamBadge(badgeLabel)
                statusEmitter("${stringsProvider().videoMode} · ${selected.qualityLabel}")
            }
        }
    }

    fun disableVideoMode() {
        val vid = _videoState.value
        val track = playbackStateProvider().activeTrack
        if (!vid.videoModeEnabled && !vid.videoFullscreen) return
        val generation = playbackGeneration.current
        val candidateSyncSegments = vid.musicVideoCandidate?.syncSegments.orEmpty()
        videoSwitchJob?.cancel()
        _videoState.update {
            it.copy(videoModeEnabled = false, videoFullscreen = false, videoLoading = track != null)
        }
        if (track == null) {
            audioCoordinator.setVideoModePlayback(false)
            applyAudioSettings(preferences.state.value)
            return
        }
        if (preferences.state.value.animatedArtwork) {
            ensureCanvasIfMissing(track, generation)
        }
        videoSwitchJob = scope.launch(ioDispatcher) {
            val (activeVideoPosMs, shouldPlay) = withContext(mainDispatcher) {
                val pos = controllerProvider()?.currentPosition?.coerceAtLeast(0L) ?: playbackClock.positionMs
                val play = controllerProvider()?.playWhenReady ?: playbackStateProvider().isPlaying
                pos to play
            }
            val offlineVideo = downloadManager.localVideoFor(track.id)
            val syncSegments = candidateSyncSegments.ifEmpty { offlineVideo?.syncSegments.orEmpty() }
            val mappedMusicPosMs = mapVideoToMusicMs(activeVideoPosMs, syncSegments)
            val offlineUri = downloadManager.localUriFor(track.id)
            if (offlineUri != null) {
                val offlineRecord = downloadsProvider().firstOrNull { it.videoId == track.id }
                val offlineLabel = stringsProvider().offlineLabel
                val offlineBadge = offlineRecord?.codec?.takeIf { it.isNotBlank() }?.let { "$offlineLabel · $it" } ?: offlineLabel
                setBaseStreamBadge(track.id, offlineBadge)
                val offlineItem = buildOfflineMediaItem(track, offlineUri)
                withContext(mainDispatcher) {
                    audioCoordinator.setVideoModePlayback(false)
                    applyAudioSettings(preferences.state.value)
                    if (isGenerationActive(generation, track.id)) {
                        controllerProvider()?.apply {
                            setMediaItem(offlineItem, mappedMusicPosMs)
                            prepare()
                            playWhenReady = shouldPlay
                        }
                    }
                }
                resolveReplayGainForOfflineUri(track, offlineUri, generation)
                stageCrossfadeNextIfEligible()
                val displayOfflineBadge = resolveDisplayBadgeForTrack(track.id, offlineBadge)
                if (isGenerationActive(generation, track.id)) {
                    _videoState.update { it.copy(videoLoading = false) }
                    updateStreamBadge(displayOfflineBadge)
                    statusEmitter(stringsProvider().playingTrackOfflineStatus(track.title))
                }
                return@launch
            }
            val media = mediaProvider()
            val stream = getCachedStream(track.id)
                ?: media?.let { eng ->
                    runSuspendCatching {
                        if (track.id.startsWith("jiosaavn:")) {
                            val js = eng.resolveJiosaavnById(track.id) ?: error(stringsProvider().jioSaavnStreamUnavailable)
                            AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                        } else {
                            eng.resolveStream(track)
                        }
                    }.onSuccess { putCachedStream(track.id, it) }.getOrNull()
                }
            if (!isActive || !isGenerationActive(generation, track.id) || stream == null) {
                audioCoordinator.setVideoModePlayback(false)
                if (isActive && isGenerationActive(generation, track.id)) {
                    applyAudioSettings(preferences.state.value)
                    stageCrossfadeNextIfEligible()
                }
                _videoState.update { it.copy(videoLoading = false) }
                if (media == null) statusEmitter(engineUnavailableMessage())
                return@launch
            }
            setBaseStreamBadge(track.id, stream.badge)
            val mediaItem = buildMediaItem(track, stream)
            withContext(mainDispatcher) {
                audioCoordinator.setVideoModePlayback(false)
                applyAudioSettings(preferences.state.value)
                if (isGenerationActive(generation, track.id)) {
                    controllerProvider()?.apply {
                        setMediaItem(mediaItem, mappedMusicPosMs)
                        prepare()
                        playWhenReady = shouldPlay
                    }
                }
            }
            val displayAudioBadge = resolveDisplayBadgeForTrack(track.id, stream.badge)
            stageCrossfadeNextIfEligible()
            if (isGenerationActive(generation, track.id)) {
                _videoState.update { it.copy(videoLoading = false) }
                updateStreamBadge(displayAudioBadge)
                statusEmitter(stringsProvider().playingTrackStatus(track.title))
            }
            if (media != null) {
                launchBackgroundQualityUpgrade(generation, track, stream)
            }
        }
    }

    internal fun collectPersonalRadioPool(): List<AndroidTrack> {
        val dislikedIds = dislikedTrackIdsProvider()
        val local = if (preferences.state.value.localMusicEnabled) {
            localTracksProvider().map { it.toAndroidTrack() }
        } else {
            emptyList()
        }
        val personalPlTracks = personalPlaylistsProvider().flatMap { it.tracks }
        val serverTracks = serverSnapshotsProvider().values.flatMap { it.tracks }
        return (local + personalPlTracks + serverTracks)
            .filterNot { it.id in dislikedIds }
            .distinctBy { it.id }
    }

    fun startQuickRadio(seedTrack: AndroidTrack?) {
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            val dislikedIds = dislikedTrackIdsProvider()
            statusEmitter(s.startingRadio)
            if (preferences.state.value.personalOnlyMode) {
                val pool = collectPersonalRadioPool().shuffled()
                val queue = if (seedTrack != null) {
                    (listOf(seedTrack) + pool.filterNot { it.id == seedTrack.id }).distinctBy { it.id }
                } else {
                    pool
                }
                if (queue.isNotEmpty()) onPlayTrack(queue.first(), queue)
                else statusEmitter(s.radioUnavailable)
                return@launch
            }
            val engine = catalogAuthProvider() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            val preferredArtists = buildPreferredArtists()
            if (seedTrack != null && !isPersonalTrackId(seedTrack.id)) {
                val radioExcludes = (listOf(seedTrack.id) + dislikedIds).distinct().take(160)
                val radioTracks = runSuspendCatching {
                    engine.fetchEndlessRadioQueue(
                        seedVideoIds = listOf(seedTrack.id),
                        playlistId = null,
                        excludeVideoIds = radioExcludes,
                        preferredArtists = preferredArtists,
                    )
                }.getOrDefault(emptyList()).ifEmpty {
                    runSuspendCatching { engine.fetchRadioQueue(seedTrack.id) }.getOrDefault(emptyList())
                }.filterNot { it.id in dislikedIds && it.id != seedTrack.id }
                val radioQueue = (listOf(seedTrack) + radioTracks).distinctBy { it.id }
                if (radioQueue.size > 1) {
                    onPlayTrack(radioQueue.first(), radioQueue)
                    return@launch
                }
                val query = listOf(seedTrack.artist, seedTrack.title, "mix").filter { it.isNotBlank() }.joinToString(" ")
                val results = runSuspendCatching { engine.searchSongs(query) }
                    .getOrDefault(emptyList())
                    .filterNot { it.id in dislikedIds && it.id != seedTrack.id }
                val fallbackQueue = (listOf(seedTrack) + results).distinctBy { it.id }
                if (fallbackQueue.isNotEmpty()) {
                    onPlayTrack(fallbackQueue.first(), fallbackQueue)
                    return@launch
                }
            }
            val shelves = shelvesProvider()
            val mixCard = shelves
                .firstOrNull { shelf ->
                    val title = shelf.title.lowercase()
                    title.contains("mix") || title.contains("radio") || title.contains("station")
                }
                ?.cards
                ?.firstOrNull { it.kind == AndroidHomeCardKind.PLAYLIST }
            if (mixCard != null) {
                val mixTracks = runSuspendCatching { engine.fetchCollectionTracks(mixCard.id) }
                    .getOrDefault(emptyList())
                    .filterNot { it.id in dislikedIds }
                if (mixTracks.isNotEmpty()) {
                    onPlayTrack(mixTracks.first(), mixTracks)
                    return@launch
                }
            }
            val fallbackTracks = shelves
                .flatMap { it.tracks }
                .ifEmpty { runSuspendCatching { engine.searchSongs("top hits radio mix") }.getOrDefault(emptyList()) }
                .filterNot { it.id in dislikedIds }
                .distinctBy { it.id }
            if (fallbackTracks.isNotEmpty()) onPlayTrack(fallbackTracks.first(), fallbackTracks)
            else statusEmitter(s.radioUnavailable)
        }
    }

    fun startPersonalStation() {
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            statusEmitter(s.startingPersonalMix)
            val dislikedIds = dislikedTrackIdsProvider()
            val mixEngineTracks = personalMixesProvider()
                .firstOrNull { it.isPersonalized && it.tracks.isNotEmpty() && (it.id == "on_repeat" || it.id == "daily_1") }
                ?.tracks?.map { it.track }
                ?: personalMixesProvider().firstOrNull { it.isPersonalized && it.tracks.isNotEmpty() }?.tracks?.map { it.track }
            if (!mixEngineTracks.isNullOrEmpty()) {
                val filtered = mixEngineTracks.filterNot { it.id in dislikedIds }
                if (filtered.isNotEmpty()) {
                    onPlayTrack(filtered.first(), filtered)
                    return@launch
                }
            }
            if (preferences.state.value.personalOnlyMode) {
                val pool = collectPersonalRadioPool().shuffled()
                if (pool.isNotEmpty()) onPlayTrack(pool.first(), pool)
                else statusEmitter(s.radioUnavailable)
                return@launch
            }
            val engine = catalogAuthProvider() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            val radioMixes = radioMixShelvesProvider()
            val supermixCard = radioMixes
                .flatMap { it.cards }
                .firstOrNull { card ->
                    val t = card.title.lowercase()
                    card.id.contains("RDTMAK") && ("supermix" in t || "süper" in t || "супер" in t)
                }
                ?: radioMixes.flatMap { it.cards }.firstOrNull { card ->
                    card.id.contains("RDTMAK") ||
                        card.id.startsWith("tidal:mix:") ||
                        card.id.startsWith("qobuz:playlist:") ||
                        card.id == "deezer:flow" ||
                        card.id.startsWith("deezer:mix:")
                }
            if (supermixCard != null) {
                val mixTracks = runSuspendCatching { engine.fetchCollectionTracks(supermixCard.id) }
                    .getOrDefault(emptyList())
                    .filterNot { it.id in dislikedIds }
                if (mixTracks.isNotEmpty()) {
                    onPlayTrack(mixTracks.first(), mixTracks)
                    return@launch
                }
            }
            val preferredArtists = buildPreferredArtists()
            val likedIds = likedTrackIdsProvider()
            val activeTrack = playbackStateProvider().activeTrack
            val seedCandidates = (lastPlayedProvider() +
                shelvesProvider().flatMap { it.tracks }.filter { it.id in likedIds })
                .filterNot { isPersonalTrackId(it.id) || it.id in dislikedIds }
                .distinctBy { it.id }
            val seeds = selectDistinctArtistIds(seedCandidates, 3)
                .ifEmpty { listOfNotNull(activeTrack?.id?.takeUnless { isPersonalTrackId(it) || it in dislikedIds }) }
            if (seeds.isNotEmpty()) {
                val stationTracks = runSuspendCatching {
                    engine.fetchEndlessRadioQueue(
                        seedVideoIds = seeds,
                        playlistId = null,
                        excludeVideoIds = dislikedIds.take(120),
                        preferredArtists = preferredArtists,
                    )
                }.getOrDefault(emptyList()).ifEmpty {
                    runSuspendCatching { engine.fetchRadioQueue(seeds.first()) }.getOrDefault(emptyList())
                }.filterNot { it.id in dislikedIds }
                if (stationTracks.isNotEmpty()) {
                    onPlayTrack(stationTracks.first(), stationTracks)
                    return@launch
                }
            }
            startQuickRadio(activeTrack)
        }
    }

    fun startDiscoveryStation() {
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            statusEmitter(s.startingDiscoveryMix)
            val dislikedIds = dislikedTrackIdsProvider()
            val discoveryMixTracks = personalMixesProvider()
                .firstOrNull { it.id == "discovery" && it.tracks.isNotEmpty() }
                ?.tracks?.map { it.track }
                ?.filterNot { it.id in dislikedIds }
            if (!discoveryMixTracks.isNullOrEmpty()) {
                onPlayTrack(discoveryMixTracks.first(), discoveryMixTracks)
                return@launch
            }
            val lastPlayed = lastPlayedProvider()
            if (preferences.state.value.personalOnlyMode) {
                val historyIds = lastPlayed.mapTo(HashSet()) { it.id }
                val pool = collectPersonalRadioPool()
                val fresh = pool.filterNot { it.id in historyIds }.ifEmpty { pool }.shuffled()
                if (fresh.isNotEmpty()) onPlayTrack(fresh.first(), fresh)
                else statusEmitter(s.radioUnavailable)
                return@launch
            }
            val engine = catalogAuthProvider() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            val discoverCard = radioMixShelvesProvider()
                .flatMap { it.cards }
                .firstOrNull { card ->
                    val t = card.title.lowercase()
                    "discover" in t || "keşif" in t || "открыт" in t
                }
            if (discoverCard != null) {
                val mixTracks = runSuspendCatching { engine.fetchCollectionTracks(discoverCard.id) }
                    .getOrDefault(emptyList())
                    .filterNot { it.id in dislikedIds }
                if (mixTracks.isNotEmpty()) {
                    onPlayTrack(mixTracks.first(), mixTracks)
                    return@launch
                }
            }
            val likedIds = likedTrackIdsProvider()
            val historyIds = lastPlayed.map { it.id }.toSet()
            val freshCandidates = (shelvesProvider() + exploreShelvesProvider()).flatMap { it.tracks }
                .filter {
                    it.id.isNotBlank() &&
                        !isPersonalTrackId(it.id) &&
                        it.id !in historyIds &&
                        it.id !in likedIds &&
                        it.id !in dislikedIds
                }
                .distinctBy { it.id }
            val activeTrack = playbackStateProvider().activeTrack
            val seeds = selectDistinctArtistIds(freshCandidates, 3)
                .ifEmpty {
                    selectDistinctArtistIds(
                        lastPlayed.filterNot { isPersonalTrackId(it.id) || it.id in dislikedIds },
                        2,
                    )
                }
                .ifEmpty { listOfNotNull(activeTrack?.id?.takeUnless { isPersonalTrackId(it) || it in dislikedIds }) }
            val excludeIds = (dislikedIds + historyIds + likedIds).take(160)
            if (seeds.isNotEmpty()) {
                val discoveryTracks = runSuspendCatching {
                    engine.fetchEndlessRadioQueue(
                        seedVideoIds = seeds,
                        playlistId = null,
                        excludeVideoIds = excludeIds,
                        preferredArtists = emptyList(),
                    )
                }.getOrDefault(emptyList()).ifEmpty {
                    runSuspendCatching { engine.fetchRadioQueue(seeds.first()) }.getOrDefault(emptyList())
                }.filterNot { it.id in dislikedIds }
                if (discoveryTracks.isNotEmpty()) {
                    onPlayTrack(discoveryTracks.first(), discoveryTracks)
                    return@launch
                }
            }
            startQuickRadio(activeTrack)
        }
    }

    fun onCleared() {
        musicVideoProbeJob?.cancel()
        musicVideoProbeJob = null
        videoSwitchJob?.cancel()
        videoSwitchJob = null
    }
}
