/*
 * Domain controller owning PlaybackUiState, LyricsUiState, MediaController lifecycle,
 * playback generation/recovery/atomic-swap contracts, crossfade/automix staging,
 * lyrics & canvas resolution, sleep timer, and position polling.
 */
package dev.sonata.android.viewmodel

import dev.sonata.android.widget.WidgetControl
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.PlaybackService
import dev.sonata.android.SonataViewModel
import dev.sonata.android.clampCrossfadeSeconds
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.data.AnimatedArtworkReaction
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.CanvasResolver
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.SettingsReactions
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.isAllowedInPersonalMode
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.toEqualizerState
import dev.sonata.android.data.formatMeasuredAudioBadge
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.mergeStreamBadgeWithMeasurement
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.data.stripServerLabelsFromBadge
import dev.sonata.android.data.toAndroidAudioQualityTier
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.CrossfadePolicy
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.PlaybackGenerationCounter
import dev.sonata.android.playback.PlaybackOrchestrationController
import dev.sonata.android.playback.PlaybackOrchestratorCallbacks
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.playback.PlaybackSessionStore
import dev.sonata.android.playback.PlaybackStreamDelegate
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.playback.RecoveryBudget
import dev.sonata.android.playback.RestoredPlaybackSession
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.SonataAudioSourceResolver
import dev.sonata.android.playback.StreamSwapPlayer
import dev.sonata.android.playback.StreamSwapResult
import dev.sonata.android.playback.sanitizeRepeatMode
import dev.sonata.android.playback.verifiedFileFor
import dev.sonata.android.ui.i18n.SonataStrings
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricsProviderResult
import uniffi.sonata_android.AndroidLyricsSyncKind
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidSonataModelKind
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class PlaybackQueueController(
    private val application: Application,
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    prefsDelegate: Lazy<SharedPreferences>,
    private val downloadsPort: DownloadsPort,
    private val scrobbleAndStatsTracker: ScrobbleAndStatsTracker,
    private val sourcesPort: SourcesPort,
    private val libraryActionsPort: LibraryActionsPort,
    private val searchExplorePort: SearchExplorePort,
    private val connectTelemetryPort: ConnectTelemetryPort,
    private val videoModePort: VideoModePort,
    private val navigationPort: NavigationUiPort,
    private val autoDataProviderProvider: () -> LiveAutoDataProvider,
    private val audioCoordinator: AudioPipelineCoordinator = AudioPipelineCoordinator.shared,
) : PlaybackActionsPort, StreamCachePort, SessionPlaybackTarget {
    private val prefs by prefsDelegate
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val mainDispatcher get() = env.mainDispatcher
    private val preferences get() = env.preferences
    private val downloadManager get() = downloadsPort
    private suspend fun catalogAuthProvider(): CatalogAuthGateway? = env.engineAccess.requireCatalogAuthOrNull()
    private suspend fun mediaProvider(): MediaStreamGateway? = env.engineAccess.requireMediaStreamOrNull()
    private suspend fun automixProvider(): AutomixGateway? = env.engineAccess.requireAutomixOrNull()
    private suspend fun extensionsProvider(): ExtensionsGateway? = env.engineAccess.requireExtensionsOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun statusEmitter(message: String) = env.emitStatus(message)
    private fun signedInProvider(): Boolean = slices.authState.value.signedIn
    private fun serversProvider(): List<AndroidServerProfile> = slices.serversState.value.servers
    private fun downloadsProvider(): List<DownloadedTrackRecord> = slices.downloads.value
    private fun collectionBrowseIdProvider(): String? = slices.detailState.value.collectionBrowseId
    private fun collectionTracksProvider(): List<AndroidTrack> = slices.detailState.value.collectionTracks
    private fun shelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.shelves
    private fun likedTrackIdsProvider(): Set<String> = slices.libraryState.value.likedTrackIds
    private fun dislikedTrackIdsProvider(): Set<String> = slices.libraryState.value.dislikedTrackIds
    private fun dislikedTracksProvider(): List<AndroidTrack> = slices.libraryState.value.dislikedTracks
    private fun lastPlayedProvider(): List<AndroidTrack> = slices.lastPlayedTracks.value
    private fun resolveLocalContentUri(trackId: String): String? = sourcesPort.resolveLocalContentUri(trackId)
    private fun resolveLocalInitialBadge(trackId: String): String = sourcesPort.resolveLocalInitialBadge(trackId)
    private suspend fun resolveYtmVideoIdForTrack(catalogAuth: CatalogAuthGateway, track: AndroidTrack): String? =
        libraryActionsPort.resolveYtmVideoIdForTrack(catalogAuth, track)
    private fun onRecordLastPlayed(track: AndroidTrack) = libraryActionsPort.recordLastPlayed(track)
    private fun onMergeYtmHistory(history: List<AndroidTrack>) = libraryActionsPort.mergeYtmListeningHistory(history)
    private fun onRateLimitError(err: Throwable) = searchExplorePort.handleRateLimitIfNeeded(err)
    private fun onPlayAutoMediaId(mediaId: String) {
        if (!mediaId.startsWith(SonataAutoBrowser.ROW_PREFIX)) {
            connectTelemetryPort.playAutoMediaId(mediaId)
            return
        }
        val selection = audioCoordinator.autoBrowser.resolveSelection(mediaId) ?: return
        scope.launch {
            playTrack(
                selection.tracks[selection.index],
                selection.tracks,
                preserveOrder = true,
                explicitQueueIndex = selection.index,
                originalQueueOverride = selection.tracks,
            )
        }
    }
    private fun isRemoteConnectActive(): Boolean = connectTelemetryPort.isRemoteConnectActive()
    private fun isRemotePlaying(): Boolean = connectTelemetryPort.isRemotePlaying()
    private fun remotePeerNameProvider(): String = connectTelemetryPort.remotePeerName()
    private suspend fun onRemoteTransferQueue(queue: List<AndroidTrack>, index: Int) =
        connectTelemetryPort.transferQueue(queue, index)
    private suspend fun onRemoteNext() = connectTelemetryPort.remoteNext()
    private suspend fun onRemotePrev() = connectTelemetryPort.remotePrev()
    private suspend fun onRemoteTogglePlayPause(current: Boolean) = connectTelemetryPort.remoteTogglePlayPause(current)
    private suspend fun onRemoteSeekTo(pos: Long) = connectTelemetryPort.remoteSeekTo(pos)
    private suspend fun onRemotePause() = connectTelemetryPort.remotePause()
    private fun onMarkPendingRemoteTransfer(trackId: String) = connectTelemetryPort.markPendingRemoteTransfer(trackId)
    private fun onSyncRemoteQueueIfConnected(queue: List<AndroidTrack>, index: Int, play: Boolean) =
        connectTelemetryPort.syncRemoteQueueIfConnected(queue, index, play)
    private fun onNotifyDiscordSeek() = connectTelemetryPort.notifyDiscordSeek()
    private fun onDispatchScrobbleNowPlaying(track: AndroidTrack) = connectTelemetryPort.dispatchScrobbleNowPlaying(track)
    private fun onDispatchScrobbleSubmit(track: AndroidTrack, ts: ULong) =
        connectTelemetryPort.dispatchScrobbleSubmit(track, ts)
    internal var onDispatchPlayOutcome: ((AndroidTrack, String, ULong, ULong?, Boolean) -> Unit)? = null
    internal var onAnalysisSaved: ((AndroidSonataModelKind) -> Unit)? = null
    private var motifAnalysisJob: Job? = null
    private var verseAlignJob: Job? = null

    private fun onDispatchRecordListeningStat(
        track: AndroidTrack,
        src: String,
        secs: ULong,
        at: ULong?,
        manualSelect: Boolean = false,
    ) {
        val outcomeHandler = onDispatchPlayOutcome
        if (outcomeHandler != null) {
            outcomeHandler(track, src, secs, at, manualSelect)
        } else {
            connectTelemetryPort.dispatchRecordListeningStat(track, src, secs, at)
        }
    }

    private fun dispatchFinalizedOutcome(fin: ScrobbleAndStatsTracker.FinalizedPlayOutcome) {
        onDispatchRecordListeningStat(
            track = fin.track,
            src = fin.sourceTag,
            secs = fin.playedSecs.toULong(),
            at = fin.startedAtUnixSecs.toULong(),
            manualSelect = fin.manualSelect,
        )
    }

    internal fun triggerBackgroundMotifAnalysisForActiveTrack() {
        val active = _playbackState.value.activeTrack ?: return
        triggerBackgroundMotifAnalysis(active, playbackGeneration.current)
    }

    private fun triggerBackgroundMotifAnalysis(track: AndroidTrack, generation: Long) {
        if (!preferences.state.value.motifEnabled || track.id.isBlank()) return
        motifAnalysisJob?.cancel()
        motifAnalysisJob = scope.launch(ioDispatcher) {
            delay(2_500L)
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            if (!preferences.state.value.motifEnabled) return@launch
            val automix = automixProvider() ?: return@launch
            val activeStream = currentOutgoingResolvedStream?.takeIf { it.first == track.id }?.second
            val cachedStream = getCachedStream(track.id)
            SonataAudioSourceResolver.resolve(
                context = application,
                trackId = track.id,
                offlineDownloadUri = downloadManager.localUriFor(track.id),
                localContentUri = resolveLocalContentUri(track.id),
                activeStream = activeStream,
                cachedStream = cachedStream,
                servers = serversProvider(),
            )?.use { source ->
                dev.sonata.android.playback.AndroidAutomixEngine(
                    gateway = automix,
                    onAnalysisSaved = onAnalysisSaved,
                ).analyzeTrackMotifIfNeeded(
                    context = application,
                    track = track,
                    localUri = source.uri,
                    localPath = source.path,
                    streamUrl = source.path.takeIf { it.startsWith("http", ignoreCase = true) },
                    headers = source.headers,
                    motifEnabled = true,
                )
            }
        }
    }
    private fun videoModeEnabledProvider(): Boolean = slices.videoState.value.videoModeEnabled
    private fun videoCandidateNullProvider(): Boolean = slices.videoState.value.musicVideoCandidate == null
    private fun onClearVideoState() = videoModePort.clearVideoState()
    private fun onClearVideoCandidateOnPersonalOnly() = videoModePort.clearVideoCandidateOnPersonalOnly()
    private fun onProbeMusicVideoForTrack(track: AndroidTrack, gen: Long) =
        videoModePort.probeMusicVideoForTrack(track, gen)
    private fun onStartDirectVideoMode(track: AndroidTrack, gen: Long, onFallback: () -> Unit) =
        videoModePort.startDirectVideoMode(track, gen, onFallback)
    private fun onToggleLikeTrack(trackId: String) = libraryActionsPort.toggleStarTrack(trackId)
    private fun onExtensionVerificationRequired(extId: String, authUrl: String, retryTrack: AndroidTrack) {
        navigationPort.requestExtensionVerification(
            extensionId = extId,
            authUrl = authUrl,
            retryTrack = retryTrack.takeIf { _playbackState.value.activeTrack?.id == it.id },
            playbackGeneration = playbackGeneration.current,
        )
    }
    private fun onAutoDownloadFlacTrack(track: AndroidTrack) = downloadsPort.downloadTrack(track)
    private fun activeProviderKeyProvider(): String = slices.authState.value.activeProvider.toKey()

    private val _playbackState = MutableStateFlow(PlaybackUiState())
    val playbackState: StateFlow<PlaybackUiState> = _playbackState.asStateFlow()

    private val _lyricsState = MutableStateFlow(LyricsUiState())
    val lyricsState: StateFlow<LyricsUiState> = _lyricsState.asStateFlow()

    override val playbackClock = PlaybackClockState()

    private val _currentCanvas = MutableStateFlow<CanvasMedia?>(null)
    val currentCanvas: StateFlow<CanvasMedia?> = _currentCanvas.asStateFlow()

    private val _sleepTimerRemainingMinutes = MutableStateFlow<Int?>(null)
    val sleepTimerRemainingMinutes: StateFlow<Int?> = _sleepTimerRemainingMinutes.asStateFlow()

    private val _activeLyricsSource = MutableStateFlow("")
    val activeLyricsSource: StateFlow<String> = _activeLyricsSource.asStateFlow()

    @Volatile private var pendingPlaybackPlaylistId: String? = null
    @Volatile private var pendingRecoveryOldBadge: String = ""
    @Volatile private var pendingRecoveryRawCacheKey: String? = null

    internal val orchestrator: PlaybackOrchestrationController by lazy {
        PlaybackOrchestrationController(
            scope = scope,
            catalogAuthProvider = ::catalogAuthProvider,
            mediaProvider = ::mediaProvider,
            playerProvider = { controllerSwapAdapter(controller) },
            ioDispatcher = ioDispatcher,
            mainDispatcher = mainDispatcher,
            stringsProvider = ::stringsProvider,
            streamDelegate = object : PlaybackStreamDelegate {
                override suspend fun resolveBaseStream(
                    media: MediaStreamGateway,
                    track: AndroidTrack,
                    cachedStream: AndroidResolvedStream?,
                ): Result<AndroidResolvedStream> {
                    if (cachedStream != null) return Result.success(cachedStream)
                    if (track.id.startsWith("jiosaavn:")) {
                        return runSuspendCatching {
                            val js = media.resolveJiosaavnById(track.id) ?: error("JioSaavn stream unavailable")
                            AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                        }.onSuccess { putCachedStream(track.id, it) }
                    }
                    if (track.id.startsWith("smb:")) {
                        val parsed = SmbClient.parseTrackId(track.id)
                            ?: return Result.failure(IllegalArgumentException("Invalid SMB track ID"))
                        val (srvId, relPath) = parsed
                        serversProvider().firstOrNull { it.id == srvId }?.let { SmbProfileRegistry.put(it) }
                        return Result.success(
                            AndroidResolvedStream(
                                url = SmbClient.buildStreamUri(srvId, relPath),
                                badge = SmbClient.initialBadgeForTrack(srvId, relPath),
                                headers = emptyList(),
                            ),
                        )
                    }
                    if (isSelfHostedId(track.id)) {
                        return runSuspendCatching { media.resolveStream(track) }
                            .onSuccess { putCachedStream(track.id, it) }
                    }
                    val res = runSuspendCatching { media.resolveStream(track) }
                    res.onSuccess { putCachedStream(track.id, it) }
                    res.onFailure { err ->
                        Log.w("SonataExtPlay", "playTrack resolveStream failed id=${track.id}: ${err.message}", err)
                        val msg = err.message.orEmpty().lowercase()
                        if (msg.contains("verify_required") || msg.contains("verification_required") || msg.contains("verification required")) {
                            val extIdHint = if (track.id.startsWith("ext:")) {
                                track.id.removePrefix("ext:").substringBefore(':').takeIf { it.isNotBlank() }
                            } else {
                                null
                            }
                            val pending = extensionsProvider()?.let { ext ->
                                runSuspendCatching { ext.extensionsPendingVerification(extIdHint) }.getOrNull()
                            }
                            val extId = pending?.extensionId.orEmpty().ifBlank { extIdHint.orEmpty() }
                            val authUrl = pending?.authUrl.orEmpty()
                            if (extId.isNotBlank() && authUrl.isNotBlank()) {
                                onExtensionVerificationRequired(extId, authUrl, track)
                            }
                        }
                    }
                    return res
                }

                override suspend fun resolveUpgradeStream(
                    media: MediaStreamGateway,
                    track: AndroidTrack,
                    currentStream: AndroidResolvedStream,
                ): AndroidResolvedStream? {
                    val settings = preferences.state.value
                    val qualityTier = settings.audioQuality
                    val cachedLossless = getCachedStream(track.id)?.takeIf {
                        qualityTier == AudioQualityTier.LOSSLESS && it.url != currentStream.url &&
                            isLosslessBadge(it.badge)
                    }
                    val targetUpgrade = cachedLossless
                        ?: resolveQualityUpgradeForTrack(media, track, currentStream, settings)
                    Log.i(
                        "SonataStream",
                        "Hi-Fi upgrade check track=${track.id} title=\"${track.title}\" tier=$qualityTier from=\"${currentStream.badge}\" to=\"${targetUpgrade?.badge}\"",
                    )
                    return targetUpgrade
                }

                override suspend fun resolveRecoveryStream(
                    media: MediaStreamGateway,
                    track: AndroidTrack,
                ): Result<AndroidResolvedStream> {
                    if (track.id.startsWith("smb:")) {
                        val parsedSmb = SmbClient.parseTrackId(track.id)
                            ?: return Result.failure(IllegalArgumentException("Invalid SMB track ID"))
                        serversProvider().firstOrNull { it.id == parsedSmb.first }?.let { SmbProfileRegistry.put(it) }
                        return Result.success(
                            AndroidResolvedStream(
                                url = SmbClient.buildStreamUri(parsedSmb.first, parsedSmb.second),
                                badge = SmbClient.initialBadgeForTrack(parsedSmb.first, parsedSmb.second),
                                headers = emptyList(),
                            ),
                        )
                    }
                    return runSuspendCatching { media.resolveRecovery(track) }
                }
            },
            callbacks = object : PlaybackOrchestratorCallbacks {
                override fun canAttemptQualityUpgrade(
                    track: AndroidTrack,
                    currentStream: AndroidResolvedStream,
                ): Boolean {
                    if (videoModeEnabledProvider()) return false
                    val settings = preferences.state.value
                    val qualitySig = qualityUpgradeSignature(settings)
                    if (settings.personalOnlyMode || isPersonalTrackId(track.id)) return false
                    val qualityTier = settings.audioQuality
                    if (!_playbackState.value.preferHighQuality || qualityTier == AudioQualityTier.LOW) return false
                    if (isLosslessBadge(currentStream.badge)) {
                        upgradedStreamQualityByTrackId[track.id] = qualitySig
                        return false
                    }
                    return true
                }

                override fun onEngineUnavailable(generation: Long, track: AndroidTrack) {
                    if (isGenerationActive(generation, track.id)) {
                        _playbackState.update { it.copy(isBuffering = false, isPlaying = false) }
                        statusEmitter(engineUnavailableMessage())
                    }
                }

                override fun onExplicitCounterpartMatched(
                    generation: Long,
                    originalTrack: AndroidTrack,
                    explicitTrack: AndroidTrack,
                    upgradedQueue: List<AndroidTrack>,
                ) {
                    Log.i(
                        "SonataStream",
                        "Preferring explicit track id=${explicitTrack.id} title='${explicitTrack.title}' over id=${originalTrack.id}",
                    )
                    onRecordLastPlayed(explicitTrack)
                    resolveCanvasForTrack(explicitTrack, generation)
                    onProbeMusicVideoForTrack(explicitTrack, generation)
                    _playbackState.update { state ->
                        if (isGenerationActive(generation, originalTrack.id)) {
                            state.copy(activeTrack = explicitTrack, queue = upgradedQueue)
                        } else {
                            state
                        }
                    }
                    schedulePersistPlaybackSession()
                }

                override fun onStreamSwapCommitted(
                    generation: Long,
                    track: AndroidTrack,
                    stream: AndroidResolvedStream,
                    queue: List<AndroidTrack>,
                    queueIndex: Int,
                    positionMs: Long,
                    playIntent: Boolean,
                ) {
                    val cleanBadge = stripServerLabelsFromBadge(stream.badge)
                    setBaseStreamBadge(track.id, cleanBadge)
                    val displayBadge = resolveDisplayBadgeForTrack(track.id, cleanBadge)
                    _playbackState.update { it.copy(streamBadge = displayBadge) }
                    statusEmitter(stringsProvider().playingTrackStatus(track.title))
                    saveActiveTrackToPrefs(track, displayBadge)
                    schedulePersistPlaybackSession(overridePositionMs = positionMs)
                    reportTrackPlaybackToYtm(track, pendingPlaybackPlaylistId)
                    stageCrossfadeNextIfEligible()
                    val adjacent = selectPrecacheTracks(
                        queue = queue,
                        currentIndex = queueIndex,
                        repeatMode = _playbackState.value.repeatMode,
                        shuffleEnabled = _playbackState.value.shuffleEnabled,
                    )
                    if (adjacent.isNotEmpty()) {
                        prefetchStreams(
                            tracks = adjacent,
                            delayMs = 500L,
                            cancelPrevious = true,
                            expectedGeneration = generation,
                        )
                    }
                    maybeAutoDownloadPlayedFlac(track, displayBadge)
                }

                override fun onStreamSwapSkipped(generation: Long, track: AndroidTrack) {
                    audioCoordinator.clearEndedTransitionSuppression()
                }

                override fun onStreamPlaybackFailed(generation: Long, track: AndroidTrack, error: Throwable) {
                    audioCoordinator.clearEndedTransitionSuppression()
                    val s = stringsProvider()
                    _playbackState.update {
                        it.copy(isBuffering = false, isUpgradingQuality = false, streamBadge = s.streamBadgeError)
                    }
                    statusEmitter(s.playFailedStatus(error.message.orEmpty()))
                }

                override fun onUpgradeStateChanged(generation: Long, track: AndroidTrack, upgrading: Boolean) {
                    _playbackState.update {
                        if (isGenerationActive(generation, track.id)) it.copy(isUpgradingQuality = upgrading) else it
                    }
                }

                override fun onUpgradeSwapCommitted(
                    generation: Long,
                    track: AndroidTrack,
                    upgradedStream: AndroidResolvedStream,
                    positionMs: Long,
                    playIntent: Boolean,
                ) {
                    val qualitySig = qualityUpgradeSignature(preferences.state.value)
                    currentOutgoingResolvedStream = track.id to upgradedStream
                    putCachedStream(track.id, upgradedStream)
                    putBounded(
                        activeCacheKeysByTrackId,
                        track.id,
                        dev.sonata.android.playback.MediaPipelineStore.stableStreamCacheKey(track.id, upgradedStream.badge),
                        MAX_ACTIVE_CACHE_KEY_ENTRIES,
                    )
                    upgradedStreamQualityByTrackId[track.id] = qualitySig
                    setBaseStreamBadge(track.id, upgradedStream.badge)
                    playbackClock.onSeek(positionMs)
                    schedulePersistPlaybackSession(overridePositionMs = positionMs)
                    val badge = resolveDisplayBadgeForTrack(track.id, upgradedStream.badge)
                    _playbackState.update { it.copy(streamBadge = badge) }
                    saveActiveTrackToPrefs(track, badge)
                    maybeAutoDownloadPlayedFlac(track, badge)
                }

                override fun onRecoveryAttemptStarted(generation: Long, track: AndroidTrack, attempt: Int) {
                    upgradedStreamQualityByTrackId.remove(track.id)
                    streamCache.remove(track.id)
                    pendingRecoveryRawCacheKey?.let { PlaybackService.evictCacheKey(it) }
                    pendingRecoveryRawCacheKey = null
                    val oldBadge = pendingRecoveryOldBadge
                    pendingRecoveryOldBadge = ""
                    if (oldBadge.isNotBlank()) {
                        PlaybackService.evictCacheKey(
                            dev.sonata.android.playback.MediaPipelineStore.stableStreamCacheKey(track.id, oldBadge),
                        )
                    }
                    if (isGenerationActive(generation, track.id)) {
                        _playbackState.update { it.copy(isBuffering = true) }
                        statusEmitter(stringsProvider().recoveringStreamStatus)
                    }
                }

                override fun onRecoverySwapCommitted(
                    generation: Long,
                    track: AndroidTrack,
                    recoveredStream: AndroidResolvedStream,
                    positionMs: Long,
                    playIntent: Boolean,
                ) {
                    putCachedStream(track.id, recoveredStream)
                    setBaseStreamBadge(track.id, recoveredStream.badge)
                    val displayBadge = resolveDisplayBadgeForTrack(track.id, recoveredStream.badge)
                    _playbackState.update { it.copy(streamBadge = displayBadge) }
                    statusEmitter(stringsProvider().playingTrackStatus(track.title))
                    saveActiveTrackToPrefs(track, displayBadge)
                }

                override fun onRecoveryFailed(
                    generation: Long,
                    track: AndroidTrack,
                    error: Throwable,
                    exhausted: Boolean,
                ) {
                    audioCoordinator.clearEndedTransitionSuppression()
                    _playbackState.update { it.copy(isPlaying = false, isBuffering = false) }
                    val s = stringsProvider()
                    if (exhausted) {
                        statusEmitter(s.playbackStoppedStatus(error.message.orEmpty()))
                    } else {
                        Log.w("SonataStream", "Stream recovery failed: ${error.message}")
                        statusEmitter(s.playbackErrorStatus(error.message.orEmpty()))
                    }
                }
            },
            upgradeSwapper = { track, upgraded, stillCurrent ->
                val expectedQualitySig = qualityUpgradeSignature(preferences.state.value)
                val position = runSuspendCatching {
                    val item = buildMediaItem(track, upgraded, publishCacheKey = false)
                    audioCoordinator.upgradePlayingItem(item) {
                        stillCurrent() && qualityUpgradeSignature(preferences.state.value) == expectedQualitySig
                    }
                }.onFailure { Log.w("SonataStream", "Audio upgrade unavailable", it) }
                    .getOrNull() ?: return@PlaybackOrchestrationController null
                val playIntent = controller?.let { it.isPlaying || it.playWhenReady } ?: _playbackState.value.isPlaying
                StreamSwapResult(applied = true, positionMs = position, playIntent = playIntent)
            },
            recoveryMaxAttempts = MAX_RECOVERY_ATTEMPTS,
        )
    }

    override val playbackGeneration: PlaybackGenerationCounter
        get() = orchestrator.generationCounter

    @Volatile private var lastHandledEndedGeneration: Long = 0L

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    @Volatile private var isCleared: Boolean = false

    override fun mediaController(): MediaController? = controller

    internal val streamCache = TimedBoundedCache<String, AndroidResolvedStream>(
        maxEntries = MAX_STREAM_CACHE_ENTRIES,
        ttlMs = STREAM_CACHE_TTL_MS,
    )
    private val inFlightStreamResolutions = ConcurrentHashMap<String, CompletableDeferred<AndroidResolvedStream?>>()
    private val upgradedStreamQualityByTrackId = ConcurrentHashMap<String, String>()
    @Volatile private var currentOutgoingResolvedStream: Pair<String, AndroidResolvedStream>? = null
    internal val baseStreamBadges = ConcurrentHashMap<String, String>()
    internal val activeCacheKeysByTrackId = ConcurrentHashMap<String, String>()

    internal var lyricsJob: Job? = null
    internal var canvasJob: Job? = null
    internal var replayGainJob: Job? = null
    internal var sleepTimerJob: Job? = null
    internal var speculativePrefetchJob: Job? = null
    internal var crossfadeStageJob: Job? = null
    internal var autoplayJob: Job? = null
    internal var autoplayPrefetchJob: Job? = null

    private var lyricsFetchedForTrackId: String? = null
    @Volatile override var activeQueuePlaylistId: String? = null
        internal set
    private val playedTrackIdsInCurrentQueue = linkedSetOf<String>()
    @Volatile private var crossfadeStagedTargetKey: String? = null
    @Volatile private var pendingRepeatReshuffleKey: String? = null
    @Volatile private var pendingRepeatReshuffleQueue: List<AndroidTrack>? = null
    @Volatile internal var prefetchedAutoplaySeedKey: String? = null
    @Volatile internal var prefetchedAutoplayTracks: List<AndroidTrack> = emptyList()
    @Volatile internal var sleepAtEndOfTrack: Boolean = false
    @Volatile private var cipherWarmupScheduled: Boolean = false
    @Volatile internal var requestedCanvasTrackId: String? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    private val prefetchDispatcher = Dispatchers.IO.limitedParallelism(1)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val sessionPersistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    @Volatile private var pendingRestoredResumePosition: Pair<String, Long>? = null
    @Volatile private var lastPersistedSessionTrackId: String? = null
    @Volatile private var lastPersistedSessionAtElapsedMs: Long = 0L

    fun initInitialPlaybackFlags(settings: SonataSettingsState) {
        _playbackState.update {
            it.copy(
                repeatMode = settings.repeatMode,
                shuffleEnabled = settings.shuffleEnabled,
                shuffledPlaylistIds = settings.shuffledPlaylistIds,
                preferHighQuality = settings.preferHighQuality,
                animatedArtwork = settings.animatedArtwork,
                gaplessEnabled = settings.gaplessEnabled,
                crossfadeEnabled = settings.crossfadeEnabled,
                crossfadeSeconds = settings.crossfadeSeconds,
                automixEnabled = settings.automixEnabled,
            )
        }
        applyAudioSettings(settings)
    }

    fun startObservers() {
        observeAudioPipelineTelemetry()
        registerQueueBridge()
        startPositionPoller()
    }

    override fun getCachedStream(trackId: String): AndroidResolvedStream? = streamCache.get(trackId)

    override fun putCachedStream(trackId: String, stream: AndroidResolvedStream) {
        streamCache.put(trackId, stream)
    }

    override fun removeCachedStream(trackId: String): AndroidResolvedStream? {
        upgradedStreamQualityByTrackId.remove(trackId)
        return streamCache.remove(trackId)
    }

    override fun clearStreamCache() {
        upgradedStreamQualityByTrackId.clear()
        streamCache.clear()
    }

    override fun clearSelfHostedStreamCaches() {
        streamCache.removeKeysIf { isSelfHostedId(it) }
    }

    override fun clearServerStreamCaches(serverId: String) {
        streamCache.removeKeysIf { it.contains(":$serverId:") || it.startsWith("smb:$serverId:") }
    }

    override fun removeActiveCacheKey(trackId: String): String? = activeCacheKeysByTrackId.remove(trackId)

    override fun activeTrackBadge(trackId: String): String? =
        _playbackState.value.takeIf { it.activeTrack?.id == trackId }?.streamBadge

    override fun setBaseStreamBadge(trackId: String, badge: String) {
        putBounded(baseStreamBadges, trackId, badge, MAX_BASE_STREAM_BADGE_ENTRIES)
    }

    override fun updateStreamBadge(badge: String) {
        _playbackState.update { it.copy(streamBadge = badge) }
    }

    override fun cancelQualityUpgrade() {
        orchestrator.cancelQualityUpgrade()
    }

    override fun clearUpgradingQualityFlag() {
        _playbackState.update { it.copy(isUpgradingQuality = false) }
    }

    override fun clearLyricsFetchedMarker() {
        lyricsFetchedForTrackId = null
    }

    suspend fun loadSavedPlaybackSession(personalOnly: Boolean): RestoredPlaybackSession? =
        withContext(ioDispatcher) {
            PlaybackSessionStore.load(PlaybackSessionStore.sessionFile(application.filesDir), personalOnly)
        }

    fun restoreSavedSessionIfQueueEmpty(
        session: RestoredPlaybackSession?,
        fallbackTrack: AndroidTrack?,
        savedBadge: String,
        personalOnly: Boolean,
    ) {
        val sessionQueue = session?.queue?.filter { !personalOnly || isPersonalTrackId(it.id) }.orEmpty()
        val restoredTrack = sessionQueue.getOrNull(session?.queueIndex ?: -1)
            ?: sessionQueue.firstOrNull()
            ?: fallbackTrack?.takeIf { !personalOnly || isPersonalTrackId(it.id) }
        val restoredQueue = if (sessionQueue.isNotEmpty()) sessionQueue else listOfNotNull(restoredTrack)
        val restoredOriginal = session?.originalQueue
            ?.filter { !personalOnly || isPersonalTrackId(it.id) }
            ?.takeIf { it.isNotEmpty() }
            ?: restoredQueue
        val restoredIndex = if (restoredTrack != null) {
            session?.queueIndex?.takeIf { it in restoredQueue.indices && restoredQueue[it].id == restoredTrack.id }
                ?: restoredQueue.indexOfFirst { it.id == restoredTrack.id }.coerceAtLeast(0)
        } else {
            -1
        }
        val restoredDurationMs = (restoredTrack?.durationSecs?.toLong() ?: 0L) * 1_000L
        val restoredPositionMs = if (session != null && restoredTrack?.id == session.queue.getOrNull(session.queueIndex)?.id) {
            PlaybackSessionStore.sanitizeResumePositionMs(session.positionMs, restoredDurationMs)
        } else {
            0L
        }
        val effectiveBadge = session?.streamBadge?.ifBlank { savedBadge } ?: savedBadge

        var applied = false
        _playbackState.update {
            if (it.queue.isNotEmpty() || it.activeTrack != null) {
                it
            } else {
                applied = true
                it.copy(
                    queue = restoredQueue,
                    originalQueue = restoredOriginal,
                    queueIndex = restoredIndex,
                    activeTrack = restoredTrack,
                    streamBadge = if (it.streamBadge.isEmpty()) effectiveBadge else it.streamBadge,
                    shuffleEnabled = session?.shuffleEnabled ?: it.shuffleEnabled,
                )
            }
        }
        if (!applied) return

        if (session != null) {
            activeQueuePlaylistId = session.activeQueuePlaylistId
            playedTrackIdsInCurrentQueue.clear()
            playedTrackIdsInCurrentQueue.addAll(session.playedTrackIds)
            if (preferences.state.value.shuffleEnabled != session.shuffleEnabled) {
                preferences.update { it.copy(shuffleEnabled = session.shuffleEnabled) }
            }
            lastPersistedSessionTrackId = restoredTrack?.id
            lastPersistedSessionAtElapsedMs = SystemClock.elapsedRealtime()
        }
        if (restoredTrack != null) {
            playbackClock.resetForTrack(restoredDurationMs)
            if (restoredPositionMs > 0L) {
                playbackClock.sync(positionMs = restoredPositionMs, durationMs = restoredDurationMs)
                pendingRestoredResumePosition = restoredTrack.id to restoredPositionMs
            } else {
                pendingRestoredResumePosition = null
            }
            if (!personalOnly) {
                resolveCanvasForTrack(restoredTrack)
                onProbeMusicVideoForTrack(restoredTrack, playbackGeneration.current)
            }
        }
    }

    fun fetchLyricsIfRestored(restoredTrack: AndroidTrack?) {
        if (restoredTrack != null && lyricsFetchedForTrackId != restoredTrack.id) {
            fetchLyricsInBackground(restoredTrack)
        }
    }

    override fun ensureFallbackActiveTrackFromHome(firstTracks: List<AndroidTrack>) {
        val currentActive = _playbackState.value.activeTrack
        val fallbackActive = currentActive ?: firstTracks.firstOrNull()
        if (currentActive == null && fallbackActive != null) {
            saveActiveTrackToPrefs(fallbackActive)
            playbackClock.resetForTrack((fallbackActive.durationSecs?.toLong() ?: 0L) * 1000L)
            fetchLyricsInBackground(fallbackActive)
            onProbeMusicVideoForTrack(fallbackActive, playbackGeneration.current)
        }
        _playbackState.update {
            it.copy(
                queue = if (it.queue.isEmpty()) firstTracks else it.queue,
                queueIndex = if (it.queueIndex < 0 && fallbackActive != null) 0 else it.queueIndex,
                activeTrack = it.activeTrack ?: fallbackActive,
            )
        }
    }

    override fun scheduleWarmupAndPrefetchFromHome(displayShelves: List<AndroidHomeShelf>) {
        val fromTracks = displayShelves.flatMap { it.tracks }
        val fromCards = displayShelves.flatMap { it.cards }.mapNotNull { it.track }
        val candidates = (fromTracks + fromCards).distinctBy { it.id }.take(2)
        val warmList = (listOfNotNull(_playbackState.value.activeTrack) + candidates)
            .distinctBy { it.id }
            .take(2)
        scheduleDeferredCipherWarmupAndPrefetch(warmList)
    }

    fun syncPreferences(prefsState: SonataSettingsState, reactions: SettingsReactions) {
        if (reactions.syncPlaybackUiFlags) {
            _playbackState.update { ui ->
                if (ui.preferHighQuality == prefsState.preferHighQuality &&
                    ui.animatedArtwork == prefsState.animatedArtwork &&
                    ui.gaplessEnabled == prefsState.gaplessEnabled &&
                    ui.crossfadeEnabled == prefsState.crossfadeEnabled &&
                    ui.crossfadeSeconds == prefsState.crossfadeSeconds &&
                    ui.automixEnabled == prefsState.automixEnabled &&
                    ui.repeatMode == prefsState.repeatMode &&
                    ui.shuffleEnabled == prefsState.shuffleEnabled &&
                    ui.shuffledPlaylistIds == prefsState.shuffledPlaylistIds
                ) {
                    ui
                } else {
                    ui.copy(
                        preferHighQuality = prefsState.preferHighQuality,
                        animatedArtwork = prefsState.animatedArtwork,
                        gaplessEnabled = prefsState.gaplessEnabled,
                        crossfadeEnabled = prefsState.crossfadeEnabled,
                        crossfadeSeconds = prefsState.crossfadeSeconds,
                        automixEnabled = prefsState.automixEnabled,
                        repeatMode = prefsState.repeatMode,
                        shuffleEnabled = prefsState.shuffleEnabled,
                        shuffledPlaylistIds = prefsState.shuffledPlaylistIds,
                    )
                }
            }
        }
        if (reactions.syncMediaControllerRepeatMode) {
            scope.launch(mainDispatcher) {
                runCatching {
                    val ctrl = controller ?: return@runCatching
                    if (ctrl.repeatMode != prefsState.repeatMode) {
                        ctrl.repeatMode = prefsState.repeatMode
                    }
                }
            }
        }
        when (reactions.animatedArtworkAction) {
            AnimatedArtworkReaction.CLEAR -> {
                canvasJob?.cancel()
                _currentCanvas.value = null
            }
            AnimatedArtworkReaction.RESOLVE_IF_MISSING -> {
                if (_currentCanvas.value == null) {
                    _playbackState.value.activeTrack?.let { resolveCanvasForTrack(it) }
                }
            }
            AnimatedArtworkReaction.NONE -> Unit
        }
        if (reactions.invalidateStreamCacheAndPrefetch) {
            orchestrator.cancelQualityUpgrade()
            clearStreamCache()
            cancelPrefetch()
        }
        if (reactions.syncEngineAudioQuality || reactions.invalidateStreamCacheAndPrefetch) {
            val targetTier = prefsState.audioQuality.toAndroidAudioQualityTier()
            scope.launch(ioDispatcher) {
                if (reactions.syncEngineAudioQuality) {
                    runSuspendCatching { catalogAuthProvider()?.setAudioQuality(targetTier) }
                }
                if (reactions.invalidateStreamCacheAndPrefetch) {
                    val curState = _playbackState.value
                    val adj = selectPrecacheTracks(
                        queue = curState.queue,
                        currentIndex = curState.queueIndex,
                        repeatMode = curState.repeatMode,
                        shuffleEnabled = curState.shuffleEnabled,
                    )
                    if (adj.isNotEmpty()) {
                        prefetchStreams(
                            tracks = adj,
                            delayMs = 250L,
                            cancelPrevious = true,
                            expectedGeneration = playbackGeneration.current,
                        )
                    }
                }
            }
        }
        if (reactions.applyAudioSettings) {
            applyAudioSettings(prefsState)
        }
        if (reactions.stageCrossfadeNext) {
            stageCrossfadeNextIfEligible()
        }
        if (reactions.resolveReplayGainForActiveTrack) {
            _playbackState.value.activeTrack?.let { active ->
                val offlineUri = downloadManager.localUriFor(active.id) ?: resolveLocalContentUri(active.id)
                if (offlineUri != null) {
                    resolveReplayGainForOfflineUri(active, offlineUri, playbackGeneration.current)
                }
            }
        }
    }

    private fun effectiveTransitionConfig(state: SonataSettingsState): Pair<Boolean, Int> {
        val rawCrossfade = if (state.crossfadeEnabled) clampCrossfadeSeconds(state.crossfadeSeconds) else 0
        val effectiveSeconds = if (rawCrossfade > 0) {
            rawCrossfade
        } else if (state.automixEnabled) {
            AndroidAutomixEngine.DEFAULT_AUTOMIX_OVERLAP_SECS
        } else {
            0
        }
        val enabled = effectiveSeconds > 0 && !videoModeEnabledProvider()
        return enabled to effectiveSeconds
    }

    override fun applyAudioSettings(state: SonataSettingsState) {
        audioCoordinator.applyPlaybackSpeed(state.playbackSpeed)
        audioCoordinator.applySkipSilence(state.skipSilenceEnabled)
        audioCoordinator.applyUsbBitPerfect(state.usbBitPerfectEnabled)
        audioCoordinator.applyEqualizer(state.toEqualizerState())
        audioCoordinator.applyNormalizationMode(state.normalizationMode)
        audioCoordinator.applyGapless(state.gaplessEnabled)
        val (effectiveCrossfade, effectiveSeconds) = effectiveTransitionConfig(state)
        audioCoordinator.applyCrossfade(effectiveCrossfade, effectiveSeconds)
        audioCoordinator.stopMusicOnClose = state.stopMusicOnClose
    }

    override fun pauseLocalPlaybackForConnect() {
        orchestrator.cancelPlaybackExecutionJobs()
        autoplayJob?.cancel()
        autoplayPrefetchJob?.cancel()
        speculativePrefetchJob?.cancel()
        replayGainJob?.cancel()
        cancelCrossfadeJobsAndAudio()
        videoModePort.cancelPendingVideoSwitch()
        runCatching { controller?.pause() }
    }

    override fun cancelCrossfadeJobsAndAudio() {
        crossfadeStageJob?.cancel()
        crossfadeStageJob = null
        crossfadeStagedTargetKey = null
        clearPendingRepeatReshuffle()
        audioCoordinator.cancelActiveCrossfade()
        audioCoordinator.stageCrossfadeNext(null, null, false)
    }

    override fun applyRemoteMirroredState(
        isRemoteConnectActive: Boolean,
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        isPlaying: Boolean,
        streamBadge: String,
    ) {
        _playbackState.update {
            it.copy(
                isRemoteConnectActive = isRemoteConnectActive,
                activeTrack = activeTrack,
                queue = queue,
                queueIndex = queueIndex,
                isPlaying = isPlaying,
                isBuffering = false,
                isUpgradingQuality = false,
                streamBadge = streamBadge,
            )
        }
    }

    override fun applyLocalRestoredState(
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        streamBadge: String,
    ) {
        _playbackState.update {
            it.copy(
                isRemoteConnectActive = false,
                activeTrack = activeTrack,
                queue = queue,
                queueIndex = queueIndex,
                streamBadge = streamBadge,
                isPlaying = false,
                isBuffering = false,
                isUpgradingQuality = false,
            )
        }
        schedulePersistPlaybackSession()
    }

    override fun updateShuffleAndQueueFromLibrary(
        shuffleEnabled: Boolean,
        queue: List<AndroidTrack>?,
        originalQueue: List<AndroidTrack>?,
        queueIndex: Int?,
        shuffledPlaylistIds: Set<String>?,
    ) {
        _playbackState.update { state ->
            state.copy(
                shuffleEnabled = shuffleEnabled,
                queue = queue ?: state.queue,
                originalQueue = originalQueue ?: state.originalQueue,
                queueIndex = queueIndex ?: state.queueIndex,
                shuffledPlaylistIds = shuffledPlaylistIds ?: state.shuffledPlaylistIds,
            )
        }
        schedulePersistPlaybackSession()
    }

    override fun onPersonalOnlyModeActivated() {
        autoplayJob?.cancel()
        autoplayPrefetchJob?.cancel()
        prefetchedAutoplaySeedKey = null
        prefetchedAutoplayTracks = emptyList()

        val currentState = _playbackState.value
        val activeTrack = currentState.activeTrack
        val keepActiveTrack = activeTrack != null && isPersonalTrackId(activeTrack.id)
        val personalQueue = currentState.queue.filter { isPersonalTrackId(it.id) }
        canvasJob?.cancel()
        requestedCanvasTrackId = null
        _currentCanvas.value = null
        if (activeTrack != null && !keepActiveTrack) {
            orchestrator.advanceAndInvalidateGeneration()
            lyricsJob?.cancel()
            cancelCrossfadeJobsAndAudio()
            audioCoordinator.clearEndedTransitionSuppression()
            audioCoordinator.setVideoModePlayback(false)
            audioCoordinator.resetPipeline()
            scope.launch(mainDispatcher) {
                runCatching {
                    controller?.stop()
                    controller?.clearMediaItems()
                }
            }
        } else if (!keepActiveTrack) {
            orchestrator.advanceAndInvalidateGeneration()
        }

        val resolvedIndex = if (keepActiveTrack) {
            personalQueue.indexOfFirst { it.id == activeTrack.id }.coerceAtLeast(0)
        } else {
            -1
        }
        _playbackState.update {
            val filteredOriginal = if (keepActiveTrack) {
                it.originalQueue.filter { t -> isPersonalTrackId(t.id) }.ifEmpty { personalQueue }
            } else {
                emptyList()
            }
            it.copy(
                activeTrack = if (keepActiveTrack) activeTrack else null,
                queue = if (keepActiveTrack) personalQueue else emptyList(),
                originalQueue = filteredOriginal,
                queueIndex = resolvedIndex,
                isPlaying = if (keepActiveTrack) it.isPlaying else false,
                isBuffering = if (keepActiveTrack) it.isBuffering else false,
                streamBadge = if (keepActiveTrack) it.streamBadge else "",
            )
        }
        if (!keepActiveTrack) {
            _lyricsState.update {
                it.copy(
                    lyrics = emptyList(),
                    lyricsProviders = emptyList(),
                    activeLyricsProviderId = null,
                    isLoadingLyricsProviders = false,
                )
            }
            onClearVideoState()
        } else {
            onClearVideoCandidateOnPersonalOnly()
        }
        stageCrossfadeNextIfEligible()
        pendingRestoredResumePosition = null
        schedulePersistPlaybackSession()
    }

    override fun handleAuthChangeDropGuestPlayback(isSignOut: Boolean) {
        upgradedStreamQualityByTrackId.clear()
        streamCache.clear()
        baseStreamBadges.clear()
        activeCacheKeysByTrackId.clear()
        cipherWarmupScheduled = false
        if (!isSignOut) {
            val guestActive = _playbackState.value.activeTrack
            val dropGuestTrack = guestActive != null && !isPersonalTrackId(guestActive.id)
            if (dropGuestTrack) {
                orchestrator.advanceAndInvalidateGeneration()
                lyricsJob?.cancel()
                canvasJob?.cancel()
                cancelCrossfadeJobsAndAudio()
                audioCoordinator.clearEndedTransitionSuppression()
                audioCoordinator.resetPipeline()
                onClearVideoState()
                scope.launch(mainDispatcher) {
                    runCatching {
                        controller?.stop()
                        controller?.clearMediaItems()
                    }
                }
                _playbackState.update {
                    it.copy(
                        activeTrack = null,
                        queue = emptyList(),
                        originalQueue = emptyList(),
                        queueIndex = -1,
                        isPlaying = false,
                        isBuffering = false,
                        streamBadge = "",
                    )
                }
                pendingRestoredResumePosition = null
                schedulePersistPlaybackSession()
            }
        }
    }

    override fun isGenerationActive(generation: Long, trackId: String?): Boolean {
        val activeTrackId = _playbackState.value.activeTrack?.id
        if (generation == 0L) {
            return trackId == null || activeTrackId == trackId
        }
        return PlaybackEligibility.canAcceptGenerationResult(
            expectedGeneration = generation,
            currentGeneration = playbackGeneration.current,
            expectedTrackId = trackId,
            activeTrackId = activeTrackId,
        )
    }

    override fun resolveDisplayBadgeForTrack(trackId: String, initialBadge: String): String {
        val cleanInitial = stripServerLabelsFromBadge(initialBadge)
        val pipeline = audioCoordinator.pipelineInfo.value
        if (pipeline.mediaId != trackId) return dev.sonata.android.data.formatCompactQualityBadge(cleanInitial)
        val measured = pipeline.measuredBadge.ifBlank {
            formatMeasuredAudioBadge(
                codec = pipeline.codec,
                bitrateKbps = pipeline.bitrateKbps,
                sampleRateHz = pipeline.sampleRateHz,
                bitDepthBits = pipeline.bitDepthBits,
            )
        }
        if (measured.isBlank()) return dev.sonata.android.data.formatCompactQualityBadge(cleanInitial)
        val merged = mergeStreamBadgeWithMeasurement(
            initialBadge = cleanInitial,
            measuredBadge = measured,
            sourceLabel = pipeline.sourceLabel,
            measuredBitrateKbps = pipeline.bitrateKbps,
        )
        return dev.sonata.android.data.formatCompactQualityBadge(merged, cleanInitial)
    }

    private fun observeAudioPipelineTelemetry() {
        scope.launch {
            audioCoordinator.pipelineInfo.collect { pipeline ->
                val currentState = _playbackState.value
                val activeTrack = currentState.activeTrack ?: return@collect
                if (videoModeEnabledProvider()) return@collect
                if (pipeline.mediaId.isNotBlank() && pipeline.mediaId != activeTrack.id) return@collect
                val measured = pipeline.measuredBadge.ifBlank {
                    formatMeasuredAudioBadge(
                        codec = pipeline.codec,
                        bitrateKbps = pipeline.bitrateKbps,
                        sampleRateHz = pipeline.sampleRateHz,
                        bitDepthBits = pipeline.bitDepthBits,
                    )
                }
                if (measured.isBlank()) return@collect
                val baseBadge = baseStreamBadges[activeTrack.id] ?: currentState.streamBadge
                val merged = dev.sonata.android.data.formatCompactQualityBadge(
                    mergeStreamBadgeWithMeasurement(
                        initialBadge = baseBadge,
                        measuredBadge = measured,
                        sourceLabel = pipeline.sourceLabel,
                        measuredBitrateKbps = pipeline.bitrateKbps,
                    ),
                    baseBadge,
                )
                if (merged.isNotBlank() && merged != currentState.streamBadge) {
                    var updated = false
                    _playbackState.update { state ->
                        if (state.activeTrack?.id == activeTrack.id && !videoModeEnabledProvider() && state.streamBadge != merged) {
                            updated = true
                            state.copy(streamBadge = merged)
                        } else {
                            state
                        }
                    }
                    if (updated) {
                        withContext(ioDispatcher) { saveActiveTrackToPrefs(activeTrack, merged) }
                    }
                }
            }
        }
    }

    private fun schedulePersistPlaybackSession(overridePositionMs: Long? = null) {
        val state = _playbackState.value
        val activeTrack = state.activeTrack
        val queueSnapshot = state.queue.toList()
        val originalQueueSnapshot = state.originalQueue.toList()
        val queueIndexSnapshot = state.queueIndex
        val playlistIdSnapshot = activeQueuePlaylistId
        val playedIdsSnapshot = playedTrackIdsInCurrentQueue.toSet()
        val badgeSnapshot = state.streamBadge
        val shuffleSnapshot = state.shuffleEnabled
        val rawPositionMs = overridePositionMs
            ?: pendingRestoredResumePosition?.takeIf { it.first == activeTrack?.id }?.second
            ?: playbackClock.positionMs
        val sessionFile = PlaybackSessionStore.sessionFile(application.filesDir)
        lastPersistedSessionAtElapsedMs = SystemClock.elapsedRealtime()
        lastPersistedSessionTrackId = if (queueSnapshot.isEmpty()) null else activeTrack?.id
        sessionPersistScope.launch {
            if (queueSnapshot.isEmpty()) {
                PlaybackSessionStore.clear(sessionFile)
            } else {
                PlaybackSessionStore.save(
                    file = sessionFile,
                    queue = queueSnapshot,
                    originalQueue = originalQueueSnapshot,
                    queueIndex = queueIndexSnapshot,
                    positionMs = rawPositionMs,
                    activeQueuePlaylistId = playlistIdSnapshot,
                    playedTrackIds = playedIdsSnapshot,
                    streamBadge = badgeSnapshot,
                    shuffleEnabled = shuffleSnapshot,
                )
            }
        }
    }

    private fun maybePersistPositionTick(activeId: String, positionMs: Long, nowElapsedMs: Long) {
        if (nowElapsedMs - lastPersistedSessionAtElapsedMs < 5_000L) return
        if (lastPersistedSessionTrackId != activeId) {
            schedulePersistPlaybackSession(overridePositionMs = positionMs)
            return
        }
        lastPersistedSessionAtElapsedMs = nowElapsedMs
        val sessionFile = PlaybackSessionStore.sessionFile(application.filesDir)
        sessionPersistScope.launch {
            PlaybackSessionStore.updateSavedPosition(sessionFile, activeId, positionMs)
        }
    }

    fun saveActiveTrackToPrefs(track: AndroidTrack, badge: String = "") {
        prefs.edit()
            .putString("last_track_id", track.id)
            .putString("last_track_title", track.title)
            .putString("last_track_artist", track.artist)
            .putString("last_track_album", track.album)
            .putLong("last_track_duration_secs", track.durationSecs?.toLong() ?: 0L)
            .putString("last_track_thumb", track.thumbnailUrl)
            .putString("last_track_album_id", track.albumId)
            .putBoolean("last_track_explicit", track.isExplicit)
            .apply {
                if (badge.isNotBlank()) putString("last_track_badge", badge)
            }
            .apply()
    }

    fun loadSavedActiveTrack(fallbackTracks: List<AndroidTrack>): AndroidTrack? {
        val id = prefs.getString("last_track_id", null)?.takeIf { it.isNotBlank() }
            ?: return fallbackTracks.firstOrNull()
        val title = prefs.getString("last_track_title", null).orEmpty()
        if (title.isBlank()) return fallbackTracks.firstOrNull()
        val artist = prefs.getString("last_track_artist", null).orEmpty()
        val album = prefs.getString("last_track_album", null).orEmpty()
        val dur = prefs.getLong("last_track_duration_secs", 0L).takeIf { it > 0L }?.toULong()
        val thumb = prefs.getString("last_track_thumb", null)
        val albumId = prefs.getString("last_track_album_id", null)?.takeIf { it.isNotBlank() }
        val isExplicit = prefs.getBoolean("last_track_explicit", false)
        return AndroidTrack(
            id = id,
            title = title,
            artist = artist,
            album = album,
            durationSecs = dur,
            thumbnailUrl = thumb,
            liked = false,
            albumId = albumId,
            isExplicit = isExplicit,
        )
    }

    @OptIn(UnstableApi::class)
    private fun controllerSwapAdapter(ctrl: MediaController?): StreamSwapPlayer? {
        val activeCtrl = ctrl ?: return null
        return object : StreamSwapPlayer {
            override val currentPositionMs: Long get() = activeCtrl.currentPosition.coerceAtLeast(0L)
            override val isPlaying: Boolean get() = activeCtrl.isPlaying
            override val playWhenReady: Boolean get() = activeCtrl.playWhenReady
            override fun replaceMediaItem(track: AndroidTrack, stream: AndroidResolvedStream, positionMs: Long) {
                activeCtrl.setMediaItem(buildMediaItem(track, stream), positionMs)
            }
            override fun prepare() = activeCtrl.prepare()
            override fun play() = activeCtrl.play()
            override fun pause() = activeCtrl.pause()
        }
    }

    fun selectLyricsProvider(providerId: String) {
        val current = _lyricsState.value
        val target = current.lyricsProviders.firstOrNull {
            it.providerId.equals(providerId.trim(), ignoreCase = true)
        } ?: return
        applySelectedLyricsProvider(target)
    }

    fun updateLyricsProviderOrder(newOrder: List<String>) {
        val sanitized = SonataPreferences.sanitizeLyricsProviderOrder(newOrder)
        preferences.update { it.copy(lyricsProviderOrder = sanitized) }
        val current = _lyricsState.value
        val best = selectLyricsProviderByOrder(current.lyricsProviders, sanitized)
        if (best != null) {
            applySelectedLyricsProvider(best)
        }
    }

    private fun applySelectedLyricsProvider(target: LyricsProviderResult) {
        _activeLyricsSource.value = target.providerName.ifBlank {
            resolveLyricsSourceBadge(target.lines, stringsProvider())
        }
        _lyricsState.update { state ->
            state.copy(
                lyrics = target.lines,
                activeLyricsProviderId = target.providerId,
                lyricsAlignedByVerse = false,
                lyricsUnavailable = target.lines.isEmpty(),
            )
        }
        schedulePersistPlaybackSession()
        alignCurrentLyricsWithVerseIfNeeded()
    }

    fun alignCurrentLyricsWithVerseIfNeeded() {
        val track = _playbackState.value.activeTrack ?: return
        val lines = _lyricsState.value.lyrics
        if (lines.isEmpty() || !lines.all { it.timeSecs < 0.0 }) return
        if (!preferences.state.value.verseEnabled) return
        val generation = playbackGeneration.current
        verseAlignJob?.cancel()
        verseAlignJob = scope.launch(ioDispatcher) {
            alignLyricsWithVerseIfNeeded(track = track, generation = generation, activeLines = lines)
        }
    }

    private suspend fun alignLyricsWithVerseIfNeeded(
        track: AndroidTrack,
        generation: Long,
        activeLines: List<AndroidLyricLine>,
    ) {
        if (!preferences.state.value.verseEnabled) return
        val plainLines = activeLines.map { it.text }.filter { it.isNotBlank() }
        val isPlainOnly = activeLines.isNotEmpty() && activeLines.all { it.timeSecs < 0.0 }
        if (!isPlainOnly || plainLines.isEmpty()) return
        val automix = automixProvider() ?: return
        val cachedAligned = runSuspendCatching {
            automix.getCachedVerseAlignment(track.id, plainLines)
        }.getOrNull()
        val aligned = if (!cachedAligned.isNullOrEmpty()) {
            cachedAligned
        } else {
            val models = runSuspendCatching {
                automix.sonataModelsStatus(verifyHashes = false)
            }.getOrNull()
            val verseFile = models?.verifiedFileFor(AndroidSonataModelKind.VERSE) ?: return
            val activeStream = currentOutgoingResolvedStream?.takeIf { it.first == track.id }?.second
            val cachedStream = getCachedStream(track.id)
            val resolvedMaxSecs = (track.durationSecs?.toDouble() ?: 300.0).coerceIn(30.0, 600.0)
            val source = SonataAudioSourceResolver.resolve(
                context = application,
                trackId = track.id,
                offlineDownloadUri = downloadManager.localUriFor(track.id),
                localContentUri = resolveLocalContentUri(track.id),
                activeStream = activeStream,
                cachedStream = cachedStream,
                servers = serversProvider(),
            ) ?: return
            source.use { src ->
                val pcm16k = dev.sonata.android.playback.MediaCodecAutomixPcmDecoder()
                    .decodeMono16kFullTrack(
                        context = application,
                        mediaUri = src.uri,
                        mediaPath = src.path,
                        maxSecs = resolvedMaxSecs,
                        headers = src.headers,
                    )
                if (pcm16k == null || pcm16k.isEmpty() || !currentCoroutineContext().isActive || !isGenerationActive(generation, track.id)) {
                    return@use null
                }
                val mel16k = runSuspendCatching {
                    val bytes = java.nio.ByteBuffer.allocate(pcm16k.size * 4)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .apply { asFloatBuffer().put(pcm16k) }
                        .array()
                    automix.computeVerseMel16k(bytes)
                }.getOrNull()
                if (mel16k == null || mel16k.frames == 0u || !currentCoroutineContext().isActive || !isGenerationActive(generation, track.id)) {
                    return@use null
                }
                val inferred = runSuspendCatching {
                    dev.sonata.android.playback.SonataOnnxModelOwner.shared
                        .runVerseChunked(verseFile, mel16k)
                }.getOrNull()
                if (inferred == null || inferred.outFrames <= 0 || !currentCoroutineContext().isActive || !isGenerationActive(generation, track.id)) {
                    return@use null
                }
                runSuspendCatching {
                    automix.alignAndCacheVerseLyrics(
                        trackId = track.id,
                        plainLines = plainLines,
                        logProbs = inferred.logProbs,
                        frames = inferred.outFrames.toUInt(),
                        offsetSecs = 0.0,
                    )
                }.onSuccess { result ->
                    if (result.isNotEmpty()) {
                        onAnalysisSaved?.invoke(AndroidSonataModelKind.VERSE)
                    }
                }.getOrNull()
            }
        }
        if (!aligned.isNullOrEmpty() && currentCoroutineContext().isActive && isGenerationActive(generation, track.id)) {
            _lyricsState.update { state ->
                if (state.trackId == track.id && state.lyrics.all { it.timeSecs < 0.0 }) {
                    state.copy(lyrics = aligned, lyricsAlignedByVerse = true)
                } else {
                    state
                }
            }
        }
    }

    override fun fetchLyricsInBackground(track: AndroidTrack) {
        fetchLyricsInBackground(track, playbackGeneration.current)
    }

    fun fetchLyricsInBackground(
        track: AndroidTrack,
        generation: Long = playbackGeneration.current,
    ) {
        lyricsJob?.cancel()
        lyricsFetchedForTrackId = track.id
        lyricsJob = scope.launch(ioDispatcher) {
            val media = mediaProvider() ?: run {
                _lyricsState.update {
                    if (isGenerationActive(generation, track.id)) {
                        it.copy(lyricsLoading = false, isLoadingLyricsProviders = false)
                    } else {
                        it
                    }
                }
                return@launch
            }
            _lyricsState.update {
                if (isGenerationActive(generation, track.id)) {
                    val sameTrack = it.trackId == track.id
                    it.copy(
                        trackId = track.id,
                        lyricsLoading = true,
                        isLoadingLyricsProviders = true,
                        lyricsUnavailable = false,
                        lyricsAlignedByVerse = false,
                        lyricsProviders = if (sameTrack) it.lyricsProviders else emptyList(),
                        activeLyricsProviderId = if (sameTrack) it.activeLyricsProviderId else null,
                    )
                } else {
                    it
                }
            }
            val s = stringsProvider()
            val rawCandidates = fetchAllLyricsCandidates(media, track, s)
            val providers = normalizeLyricsProviderResults(rawCandidates)
            val providerOrder = preferences.state.value.lyricsProviderOrder
            val selected = selectLyricsProviderByOrder(providers, providerOrder)
            val activeLines = selected?.lines.orEmpty()
            if (isActive && isGenerationActive(generation, track.id)) {
                _activeLyricsSource.value = selected?.providerName?.takeIf { it.isNotBlank() }
                    ?: resolveLyricsSourceBadge(activeLines, s)
                _lyricsState.update {
                    it.copy(
                        lyrics = activeLines,
                        trackId = track.id,
                        lyricsLoading = false,
                        lyricsUnavailable = activeLines.isEmpty(),
                        lyricsAlignedByVerse = false,
                        lyricsProviders = providers,
                        activeLyricsProviderId = selected?.providerId,
                        isLoadingLyricsProviders = false,
                    )
                }
                pendingRestoredResumePosition = null
                schedulePersistPlaybackSession()

                // Run Sonata Verse v1 forced alignment ONLY for plain/untimed lyrics when enabled;
                // never overwrite trusted LRC/TTML timestamps. User lyric offset is applied
                // at display time after alignment.
                alignLyricsWithVerseIfNeeded(
                    track = track,
                    generation = generation,
                    activeLines = activeLines,
                )
            }
        }
    }

    private suspend fun fetchAllLyricsCandidates(
        engine: MediaStreamGateway,
        track: AndroidTrack,
        strings: SonataStrings,
    ): List<LyricsProviderResult> = coroutineScope {
        val personalOnly = preferences.state.value.personalOnlyMode
        if (track.id.startsWith("smb:")) {
            val parsed = SmbClient.parseTrackId(track.id)
            val smbProfile = parsed?.let { (srvId, _) ->
                SmbProfileRegistry.get(srvId) ?: serversProvider().firstOrNull { it.id == srvId }
            }
            val smbDeferred = async {
                if (parsed != null && smbProfile != null) {
                    runSuspendCatching { SmbClient.fetchLyrics(smbProfile, parsed.second) }
                        .getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            }
            val remoteDeferred = if (!personalOnly) {
                async { fetchEngineMultiOrSingleLyrics(engine, track, strings) }
            } else {
                null
            }
            val smbLines = smbDeferred.await()
            val remoteResults = remoteDeferred?.await().orEmpty()
            buildList {
                if (smbLines.isNotEmpty()) {
                    add(
                        LyricsProviderResult(
                            providerId = "smb",
                            providerName = smbProfile?.name?.ifBlank { "SMB" } ?: "SMB",
                            lines = smbLines,
                            isSynced = hasSyncedTimestamps(smbLines),
                            isWordSynced = hasWordSyncTimestamps(smbLines),
                        ),
                    )
                }
                addAll(remoteResults)
            }
        } else if (track.id.startsWith("webdav:") || track.id.startsWith("jellyfin:")) {
            if (personalOnly) {
                val lines = runSuspendCatching { engine.fetchServerLyrics(track) }.getOrDefault(emptyList())
                if (lines.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        LyricsProviderResult(
                            providerId = "server",
                            providerName = resolveLyricsSourceBadge(lines, strings),
                            lines = lines,
                            isSynced = hasSyncedTimestamps(lines),
                            isWordSynced = hasWordSyncTimestamps(lines),
                        ),
                    )
                }
            } else {
                fetchEngineMultiOrSingleLyrics(engine, track, strings)
            }
        } else if (personalOnly && isPersonalTrackId(track.id)) {
            emptyList()
        } else {
            fetchEngineMultiOrSingleLyrics(engine, track, strings)
        }
    }

    private suspend fun fetchEngineMultiOrSingleLyrics(
        engine: MediaStreamGateway,
        track: AndroidTrack,
        strings: SonataStrings,
    ): List<LyricsProviderResult> {
        val multi = runSuspendCatching { engine.fetchAllLyrics(track) }.getOrDefault(emptyList())
        if (multi.isNotEmpty()) {
            return multi.map { it.toProviderResult() }
        }
        val fallback = runSuspendCatching { engine.fetchLyrics(track) }.getOrDefault(emptyList())
        if (fallback.isEmpty()) return emptyList()
        return listOf(
            LyricsProviderResult(
                providerId = "default",
                providerName = resolveLyricsSourceBadge(fallback, strings),
                lines = fallback,
                isSynced = hasSyncedTimestamps(fallback),
                isWordSynced = hasWordSyncTimestamps(fallback),
            ),
        )
    }

    private fun AndroidLyricsProviderResult.toProviderResult(): LyricsProviderResult {
        val resolvedLines = if (lines.isNotEmpty()) {
            lines
        } else {
            plainLyrics.map { text ->
                AndroidLyricLine(timeSecs = -1.0, text = text, words = emptyList(), isCounterVoice = false)
            }
        }
        val synced = isSynced || syncKind != AndroidLyricsSyncKind.PLAIN || hasSyncedTimestamps(resolvedLines)
        val wordSynced = isWordSynced || syncKind == AndroidLyricsSyncKind.WORD_SYNCED || hasWordSyncTimestamps(resolvedLines)
        return LyricsProviderResult(
            providerId = providerId,
            providerName = providerName,
            lines = resolvedLines,
            isSynced = synced,
            isWordSynced = wordSynced,
        )
    }

    private fun resolveLyricsSourceBadge(lines: List<AndroidLyricLine>, strings: SonataStrings): String {
        val isSynced = hasSyncedTimestamps(lines)
        return when {
            isSynced && lines.any { it.words.isNotEmpty() } -> strings.wordSynced
            isSynced -> strings.syncedLabel
            lines.isNotEmpty() -> strings.lyrics
            else -> strings.unavailableLabel
        }
    }

    fun resolveCanvasForTrack(
        track: AndroidTrack,
        generation: Long = playbackGeneration.current,
    ) {
        canvasJob?.cancel()
        val trackId = track.id
        requestedCanvasTrackId = trackId
        _currentCanvas.value = null
        val settings = preferences.state.value
        if (settings.personalOnlyMode || !settings.animatedArtwork) return
        if (!settings.animatedArtworkCellular) {
            val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm?.isActiveNetworkMetered == true) return
        }
        canvasJob = scope.launch(ioDispatcher) {
            val media = mediaProvider() ?: return@launch
            val resolved = runSuspendCatching {
                CanvasResolver.resolve(
                    videoId = trackId,
                    title = track.title,
                    artist = track.artist,
                    album = track.album.ifBlank { null },
                    gateway = media,
                )
            }.getOrNull()
            if (isActive &&
                !preferences.state.value.personalOnlyMode &&
                preferences.state.value.animatedArtwork &&
                requestedCanvasTrackId == trackId &&
                isGenerationActive(generation, trackId)
            ) {
                _currentCanvas.value = resolved
            }
        }
    }

    override fun ensureCanvasIfMissing(track: AndroidTrack, generation: Long) {
        if (preferences.state.value.animatedArtwork && _currentCanvas.value == null) {
            resolveCanvasForTrack(track, generation)
        }
    }

    private fun registerQueueBridge() {
        audioCoordinator.registerAutoDataProvider(autoDataProviderProvider())
        audioCoordinator.registerAutoStringsProvider {
            dev.sonata.android.ui.i18n.ecosystemStrings(preferences.state.value.appLanguage)
        }
        audioCoordinator.setQueueCallbacks(
            QueueCallbacks(
                canSkipNext = { _playbackState.value.hasNext },
                canSkipPrevious = { _playbackState.value.hasPrevious(playbackClock.positionMs) },
                currentRepeatMode = { _playbackState.value.repeatMode },
                isSleepAtEndOfTrack = { sleepAtEndOfTrack },
                onRepeatModeChangedExternally = { mode ->
                    val sanitized = sanitizeRepeatMode(mode)
                    scope.launch(mainDispatcher) {
                        if (_playbackState.value.repeatMode != sanitized) {
                            _playbackState.update { it.copy(repeatMode = sanitized) }
                        }
                        if (preferences.state.value.repeatMode != sanitized) {
                            preferences.update { it.copy(repeatMode = sanitized) }
                        }
                        stageCrossfadeNextIfEligible()
                    }
                },
                shouldAutoAdvanceOnEnd = {
                    val state = _playbackState.value
                    val hasPlayableNext = PlaybackEligibility.resolveNextIndex(
                        queueSize = state.queue.size,
                        queueIndex = state.queueIndex,
                        repeatMode = state.repeatMode,
                        shuffleEnabled = state.shuffleEnabled,
                        isAutoAdvance = true,
                    ) != null
                    PlaybackEligibility.shouldAutoAdvanceOnEnd(
                        hasNext = hasPlayableNext,
                        repeatMode = state.repeatMode,
                        autoplayEnabled = preferences.state.value.autoplayEnabled,
                        hasActiveTrack = state.activeTrack != null,
                        sleepAtEndOfTrack = sleepAtEndOfTrack,
                    )
                },
                onSkipNext = { scope.launch { nextTrack() } },
                onSkipPrevious = { scope.launch { prevTrack() } },
                onTogglePlayPause = { scope.launch { togglePlayPause() } },
                onPlayFromEmpty = { scope.launch { togglePlayPause() } },
                onPlayMediaId = { mediaId -> onPlayAutoMediaId(mediaId) },
                onTrackEnded = {
                    val gen = playbackGeneration.current
                    scope.launch { onTrackEnded(gen) }
                },
                onCrossfadeCommitted = { trackId -> handleCrossfadeCommitted(trackId) },
                onExternalSeek = { positionMs ->
                    if (!isRemoteConnectActive()) {
                        playbackClock.onSeek(positionMs.coerceAtLeast(0L))
                        onNotifyDiscordSeek()
                    }
                },
                onFlushPlaybackSession = { trackId, positionMs ->
                    val activeId = _playbackState.value.activeTrack?.id
                    if (activeId == trackId) {
                        playbackClock.sync(positionMs = positionMs, durationMs = playbackClock.durationMs)
                        schedulePersistPlaybackSession(overridePositionMs = positionMs)
                    } else {
                        val file = PlaybackSessionStore.sessionFile(application.filesDir)
                        sessionPersistScope.launch {
                            PlaybackSessionStore.updateSavedPosition(file, trackId, positionMs)
                        }
                    }
                },
                onWidgetTrackAction = { action, trackId ->
                    scope.launch(mainDispatcher) {
                        if (_playbackState.value.activeTrack?.id != trackId) return@launch
                        when (action) {
                            WidgetControl.LIKE -> onToggleLikeTrack(trackId)
                            WidgetControl.SHUFFLE -> toggleShuffle()
                            WidgetControl.REPEAT -> toggleRepeatMode()
                            else -> Unit
                        }
                    }
                },
                onSetCurrentTrackLiked = { desiredLiked ->
                    scope.launch(mainDispatcher) {
                        val active = _playbackState.value.activeTrack ?: return@launch
                        val currentlyLiked = active.id in likedTrackIdsProvider() || active.liked
                        if (currentlyLiked != desiredLiked) {
                            onToggleLikeTrack(active.id)
                        }
                    }
                },
            ),
        )
    }

    private fun scheduleDeferredCipherWarmupAndPrefetch(candidates: List<AndroidTrack>) {
        speculativePrefetchJob?.cancel()
        speculativePrefetchJob = scope.launch(prefetchDispatcher) {
            val catalogAuth = catalogAuthProvider()
            val ytmActiveAndSignedIn = signedInProvider() && catalogAuth != null &&
                runCatching {
                    catalogAuth.getActiveProviderState().activeProvider == uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC
                }.getOrDefault(false)
            if (!cipherWarmupScheduled && ytmActiveAndSignedIn) {
                cipherWarmupScheduled = true
                delay(300L)
                runSuspendCatching { catalogAuth!!.warmCipherSolver() }
            }
            delay(1_800L)
            val media = mediaProvider() ?: return@launch
            resolvePrefetchList(media, candidates.distinctBy { it.id }.take(2))
        }
    }

    @OptIn(UnstableApi::class)
    suspend fun resolvePlaybackResumption(
        isForPlayback: Boolean,
    ): androidx.media3.session.MediaSession.MediaItemsWithStartPosition? {
        val loadedSettings = withContext(ioDispatcher) { preferences.ensureLoadedState() }
        val personalOnly = loadedSettings.personalOnlyMode
        val session = withContext(ioDispatcher) {
            PlaybackSessionStore.load(PlaybackSessionStore.sessionFile(application.filesDir), personalOnly)
        }
        if (session == null && _playbackState.value.activeTrack == null) return null
        if (session != null && _playbackState.value.queue.isEmpty() && _playbackState.value.activeTrack == null) {
            withContext(mainDispatcher) {
                restoreSavedSessionIfQueueEmpty(
                    session = session,
                    fallbackTrack = null,
                    savedBadge = session.streamBadge,
                    personalOnly = personalOnly,
                )
            }
        }
        val stateNow = _playbackState.value
        val targetTrack = stateNow.activeTrack
            ?: session?.let { s -> s.queue.getOrNull(s.queueIndex) ?: s.queue.firstOrNull() }
            ?: return null
        val durationMs = (targetTrack.durationSecs?.toLong() ?: 0L) * 1_000L
        val resumePosMs = when {
            pendingRestoredResumePosition?.first == targetTrack.id ->
                PlaybackSessionStore.sanitizeResumePositionMs(pendingRestoredResumePosition!!.second, durationMs)
            session != null && targetTrack.id == session.queue.getOrNull(session.queueIndex)?.id ->
                PlaybackSessionStore.sanitizeResumePositionMs(session.positionMs, durationMs)
            else ->
                PlaybackSessionStore.sanitizeResumePositionMs(playbackClock.positionMs, durationMs)
        }

        fun buildMetadata(track: AndroidTrack, durMs: Long): MediaMetadata =
            MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setSubtitle(track.artist)
                .setAlbumTitle(track.album)
                .setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setUserRating(HeartRating(track.liked || track.id in likedTrackIdsProvider()))
                .apply {
                    if (durMs > 0L) setDurationMs(durMs)
                    SonataAutoBrowser.defaultArtworkUri(
                        SonataThumbnailInterceptor.effectiveCoverUrl(track),
                        SonataAutoBrowser.ICON_PLAYLIST,
                    )?.let { setArtworkUri(it) }
                }
                .build()

        fun toPlayableUri(raw: String): Uri =
            if (raw.startsWith("content://") || raw.startsWith("file://")) Uri.parse(raw)
            else Uri.fromFile(File(raw))

        val offlineUri = downloadManager.localUriFor(targetTrack.id) ?: resolveLocalContentUri(targetTrack.id)
        if (!isForPlayback) {
            val item = MediaItem.Builder()
                .setMediaId(targetTrack.id)
                .setMediaMetadata(buildMetadata(targetTrack, durationMs))
                .apply {
                    if (offlineUri != null) setUri(toPlayableUri(offlineUri))
                }
                .build()
            return androidx.media3.session.MediaSession.MediaItemsWithStartPosition(listOf(item), 0, resumePosMs)
        }

        if (offlineUri != null) {
            val item = MediaItem.Builder()
                .setMediaId(targetTrack.id)
                .setUri(toPlayableUri(offlineUri))
                .setMediaMetadata(buildMetadata(targetTrack, durationMs))
                .build()
            withContext(mainDispatcher) {
                playbackClock.sync(positionMs = resumePosMs, durationMs = durationMs)
            }
            fetchLyricsIfRestored(targetTrack)
            return androidx.media3.session.MediaSession.MediaItemsWithStartPosition(listOf(item), 0, resumePosMs)
        }

        val resolved = if (targetTrack.id.startsWith("smb:")) {
            SmbClient.parseTrackId(targetTrack.id)?.let { (srvId, relPath) ->
                serversProvider().firstOrNull { it.id == srvId }?.let { SmbProfileRegistry.put(it) }
                AndroidResolvedStream(
                    url = SmbClient.buildStreamUri(srvId, relPath),
                    badge = SmbClient.initialBadgeForTrack(srvId, relPath),
                    headers = emptyList(),
                )
            }
        } else {
            val media = withTimeoutOrNull(6_000L) { mediaProvider() }
            if (media != null) {
                resolveOrAwaitTrackStream(media, targetTrack)
            } else {
                null
            }
        }

        if (resolved != null) {
            if (resolved.headers.isNotEmpty()) {
                audioCoordinator.registerStreamHeaders(
                    url = resolved.url,
                    headers = resolved.headers.associate { it.name to it.value },
                )
            }
            val isSmbStream = resolved.url.startsWith("${SmbClient.STREAM_SCHEME}://", ignoreCase = true)
            val streamUri = if (resolved.url.contains("://")) Uri.parse(resolved.url) else Uri.fromFile(File(resolved.url))
            val cacheKey = dev.sonata.android.playback.MediaPipelineStore.stableStreamCacheKey(targetTrack.id, resolved.badge)
            if (!isSmbStream) {
                putBounded(activeCacheKeysByTrackId, targetTrack.id, cacheKey, MAX_ACTIVE_CACHE_KEY_ENTRIES)
            }
            setBaseStreamBadge(targetTrack.id, resolved.badge)
            currentOutgoingResolvedStream = targetTrack.id to resolved
            val item = MediaItem.Builder()
                .setMediaId(targetTrack.id)
                .apply { if (!isSmbStream) setCustomCacheKey(cacheKey) }
                .setUri(streamUri)
                .setMediaMetadata(buildMetadata(targetTrack, durationMs))
                .build()
            withContext(mainDispatcher) {
                playbackClock.sync(positionMs = resumePosMs, durationMs = durationMs)
            }
            fetchLyricsIfRestored(targetTrack)
            return androidx.media3.session.MediaSession.MediaItemsWithStartPosition(listOf(item), 0, resumePosMs)
        }

        val queueNow = _playbackState.value.queue.ifEmpty { session?.queue.orEmpty() }
        for ((idx, candidate) in queueNow.withIndex()) {
            val fallbackUri = downloadManager.localUriFor(candidate.id) ?: resolveLocalContentUri(candidate.id)
                ?: continue
            val fallbackDurationMs = (candidate.durationSecs?.toLong() ?: 0L) * 1_000L
            val fallbackItem = MediaItem.Builder()
                .setMediaId(candidate.id)
                .setUri(toPlayableUri(fallbackUri))
                .setMediaMetadata(buildMetadata(candidate, fallbackDurationMs))
                .build()
            _playbackState.update { ui ->
                ui.copy(
                    queue = if (ui.queue.isEmpty()) queueNow else ui.queue,
                    queueIndex = idx,
                    activeTrack = candidate,
                )
            }
            withContext(mainDispatcher) {
                playbackClock.sync(positionMs = 0L, durationMs = fallbackDurationMs)
            }
            fetchLyricsIfRestored(candidate)
            return androidx.media3.session.MediaSession.MediaItemsWithStartPosition(listOf(fallbackItem), 0, 0L)
        }
        return null
    }

    fun connectMediaController() {
        if (isCleared) return
        val targetService = dev.sonata.android.playback.PlaybackServices.target(
            application,
            preferences.state.value.designTheme,
        )
        val token = SessionToken(application, ComponentName(application, targetService))
        controllerFuture?.let { prev -> runCatching { MediaController.releaseFuture(prev) } }
        val future = MediaController.Builder(application, token).buildAsync()
        controllerFuture = future
        future.addListener({
            if (isCleared) {
                runCatching { MediaController.releaseFuture(future) }
                return@addListener
            }
            runCatching {
                val ctrl = future.get()
                if (isCleared) {
                    runCatching { ctrl.release() }
                    return@addListener
                }
                controller = ctrl
                ctrl.repeatMode = _playbackState.value.repeatMode
                val currentItem = ctrl.currentMediaItem
                if (currentItem != null && currentItem.mediaId.isNotBlank()) {
                    if (preferences.state.value.personalOnlyMode && !isAllowedInPersonalMode(currentItem.mediaId)) {
                        runCatching {
                            ctrl.stop()
                            ctrl.clearMediaItems()
                        }
                    } else {
                        val meta = currentItem.mediaMetadata
                        val liveTrack = _playbackState.value.activeTrack?.takeIf { it.id == currentItem.mediaId }
                            ?: AndroidTrack(
                                id = currentItem.mediaId,
                                title = meta.title?.toString().orEmpty().ifBlank { stringsProvider().trackLabel },
                                artist = meta.artist?.toString().orEmpty(),
                                album = meta.albumTitle?.toString().orEmpty(),
                                durationSecs = (ctrl.duration.coerceAtLeast(0L) / 1000L).takeIf { it > 0L }?.toULong(),
                                thumbnailUrl = meta.artworkUri?.toString(),
                                liked = false,
                            )
                        playbackClock.sync(
                            positionMs = ctrl.currentPosition.coerceAtLeast(0L),
                            durationMs = ctrl.duration.coerceAtLeast(0L),
                        )
                        pendingRestoredResumePosition = null
                        _playbackState.update {
                            val matchedIndex = it.queue.indexOfFirst { t -> t.id == liveTrack.id }
                                .takeIf { idx -> idx >= 0 }
                                ?: it.queueIndex
                            it.copy(
                                activeTrack = liveTrack,
                                queueIndex = matchedIndex,
                                isPlaying = ctrl.isPlaying,
                                isBuffering = ctrl.playbackState == Player.STATE_BUFFERING,
                            )
                        }
                        schedulePersistPlaybackSession(overridePositionMs = ctrl.currentPosition.coerceAtLeast(0L))
                        if (_lyricsState.value.lyrics.isEmpty()) {
                            fetchLyricsInBackground(liveTrack)
                        }
                        if (_currentCanvas.value == null && !preferences.state.value.personalOnlyMode) {
                            resolveCanvasForTrack(liveTrack)
                        }
                        if (videoCandidateNullProvider() && !preferences.state.value.personalOnlyMode) {
                            onProbeMusicVideoForTrack(liveTrack, playbackGeneration.current)
                        }
                    }
                }
                ctrl.addListener(createPlayerListener(ctrl))
            }
        }, ContextCompat.getMainExecutor(application))
    }

    private fun createPlayerListener(ctrl: MediaController): Player.Listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isRemoteConnectActive()) return
            val state = _playbackState.value
            val activeId = state.activeTrack?.id
            val matchesActive = activeId != null && ctrl.currentMediaItem?.mediaId == activeId
            if (matchesActive) {
                playbackClock.sync(
                    positionMs = ctrl.currentPosition.coerceAtLeast(0L),
                    durationMs = ctrl.duration.coerceAtLeast(0L),
                )
                val buffering = ctrl.playbackState == Player.STATE_BUFFERING
                if (state.isPlaying != isPlaying || state.isBuffering != buffering) {
                    _playbackState.update { it.copy(isPlaying = isPlaying, isBuffering = buffering) }
                }
                if (!isPlaying && !buffering) {
                    schedulePersistPlaybackSession(overridePositionMs = ctrl.currentPosition.coerceAtLeast(0L))
                }
            } else if (!isPlaying && state.isPlaying) {
                _playbackState.update { it.copy(isPlaying = false) }
                schedulePersistPlaybackSession()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (isRemoteConnectActive()) return
            val state = _playbackState.value
            val activeTrack = state.activeTrack
            val activeId = activeTrack?.id
            val matchesActive = activeId != null && ctrl.currentMediaItem?.mediaId == activeId
            if (matchesActive) {
                val readyDurationMs = ctrl.duration.coerceAtLeast(0L)
                val readyDurationSecs = (readyDurationMs / 1000L).takeIf { it > 0L }?.toULong()
                val prevDurationSecs = activeTrack.durationSecs
                val durationShifted = readyDurationSecs != null && (
                    prevDurationSecs == null ||
                        prevDurationSecs == 0uL ||
                        kotlin.math.abs(readyDurationSecs.toLong() - prevDurationSecs.toLong()) > 3L
                    )
                val trackWithDuration = if (playbackState == Player.STATE_READY && durationShifted) {
                    activeTrack.copy(durationSecs = readyDurationSecs)
                } else {
                    activeTrack
                }
                playbackClock.sync(
                    positionMs = ctrl.currentPosition.coerceAtLeast(0L),
                    durationMs = readyDurationMs,
                )
                val nextPlaying = ctrl.isPlaying && playbackState == Player.STATE_READY
                val nextBuffering = playbackState == Player.STATE_BUFFERING
                if (state.activeTrack != trackWithDuration ||
                    state.isPlaying != nextPlaying ||
                    state.isBuffering != nextBuffering
                ) {
                    _playbackState.update {
                        it.copy(
                            activeTrack = trackWithDuration,
                            isPlaying = nextPlaying,
                            isBuffering = nextBuffering,
                        )
                    }
                }
                if (playbackState == Player.STATE_READY) {
                    if (trackWithDuration !== activeTrack) {
                        val badgeSnapshot = _playbackState.value.streamBadge
                        scope.launch(ioDispatcher) { saveActiveTrackToPrefs(trackWithDuration, badgeSnapshot) }
                        schedulePersistPlaybackSession()
                    }
                    if (lyricsFetchedForTrackId != activeId || durationShifted) {
                        fetchLyricsInBackground(trackWithDuration)
                        triggerBackgroundMotifAnalysis(trackWithDuration, playbackGeneration.current)
                    }
                    val transitionsEnabled = effectiveTransitionConfig(preferences.state.value).first
                    if (readyDurationMs > 0L && transitionsEnabled && (crossfadeStagedTargetKey == null || durationShifted)) {
                        stageCrossfadeNextIfEligible()
                    }
                }
                if (playbackState == Player.STATE_ENDED &&
                    (sleepAtEndOfTrack || _playbackState.value.repeatMode != Player.REPEAT_MODE_ONE)
                ) {
                    onTrackEnded(playbackGeneration.current)
                }
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (_playbackState.value.repeatMode != repeatMode) {
                _playbackState.update { it.copy(repeatMode = repeatMode) }
            }
            if (preferences.state.value.repeatMode != repeatMode) {
                preferences.update { it.copy(repeatMode = repeatMode) }
            }
            stageCrossfadeNextIfEligible()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (isRemoteConnectActive()) return
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                val activeId = _playbackState.value.activeTrack?.id
                if (activeId != null && ctrl.currentMediaItem?.mediaId == activeId) {
                    val seekPos = newPosition.positionMs.coerceAtLeast(0L)
                    playbackClock.onSeek(seekPos)
                    onNotifyDiscordSeek()
                    schedulePersistPlaybackSession(overridePositionMs = seekPos)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val active = _playbackState.value.activeTrack ?: return
            val generation = playbackGeneration.current
            if (downloadManager.localUriFor(active.id) != null) {
                audioCoordinator.clearEndedTransitionSuppression()
                _playbackState.update { it.copy(isPlaying = false, isBuffering = false) }
                statusEmitter(stringsProvider().offlinePlaybackError(error.message.orEmpty()))
                return
            }
            val resumePositionMs = ctrl.currentPosition.coerceAtLeast(0L)
            val resumePlayIntent = ctrl.isPlaying || ctrl.playWhenReady || _playbackState.value.isPlaying
            pendingRecoveryOldBadge = _playbackState.value.streamBadge
            pendingRecoveryRawCacheKey = activeCacheKeysByTrackId.remove(active.id)
            Log.w(
                "SonataStream",
                "Recovering track=${active.id} gen=$generation posMs=$resumePositionMs cause=${error.errorCodeName}",
            )
            orchestrator.recoverActiveTrack(
                track = active,
                generation = generation,
                reason = error.message.orEmpty(),
                fallbackIsPlaying = _playbackState.value.isPlaying,
                overridePositionMs = resumePositionMs,
                overridePlayIntent = resumePlayIntent,
            )
        }
    }

    private fun startPositionPoller() {
        scope.launch {
            _playbackState
                .map { it.isPlaying && !it.isBuffering && it.activeTrack != null }
                .distinctUntilChanged()
                .collectLatest { activelyPlaying ->
                    if (!activelyPlaying) return@collectLatest
                    var lastTickMs = SystemClock.elapsedRealtime()
                    while (isActive) {
                        val ctrl = controller
                        val activeTrack = _playbackState.value.activeTrack
                        val activeId = activeTrack?.id
                        val nowMs = SystemClock.elapsedRealtime()
                        val deltaMs = (nowMs - lastTickMs).coerceIn(0L, 1_000L)
                        lastTickMs = nowMs
                        if (isRemoteConnectActive()) {
                            if (isRemotePlaying()) {
                                val dur = playbackClock.durationMs
                                val nextPos = (playbackClock.positionMs + deltaMs).let { pos ->
                                    if (dur > 0L) pos.coerceAtMost(dur) else pos
                                }
                                playbackClock.sync(positionMs = nextPos, durationMs = dur)
                            }
                            delay(200L)
                            continue
                        }
                        if (ctrl != null &&
                            activeTrack != null &&
                            activeId != null &&
                            ctrl.currentMediaItem?.mediaId == activeId &&
                            ctrl.playbackState == Player.STATE_READY &&
                            ctrl.isPlaying
                        ) {
                            // During projection the phone and car must sample the same player clock.
                            val positionMs = audioCoordinator.carPlaybackPositionMs(activeId)
                                ?: ctrl.currentPosition.coerceAtLeast(0L)
                            playbackClock.sync(
                                positionMs = positionMs,
                                durationMs = ctrl.duration.coerceAtLeast(0L),
                            )
                            audioCoordinator.refreshDynamicNormalizationGainDb()
                            val gen = playbackGeneration.current
                            scrobbleAndStatsTracker.consumeNowPlaying(gen)?.let { startedTrack ->
                                onDispatchScrobbleNowPlaying(startedTrack)
                            }
                            val outcome = scrobbleAndStatsTracker.advance(gen, deltaMs)
                            val scrobbleTs = outcome.scrobbleTriggerTimestampUnix
                            val triggeredTrack = outcome.track
                            if (triggeredTrack != null && scrobbleTs != null) {
                                onDispatchScrobbleSubmit(triggeredTrack, scrobbleTs.toULong())
                            }
                            // Only finalize stats early when the track crosses 80% completion;
                            // partial listens and early skips are finalized with exact played seconds on track switch.
                            val activeTrackRef = _playbackState.value.activeTrack
                            val durSecs = activeTrackRef?.durationSecs?.toLong()?.takeIf { it > 0L }
                                ?: triggeredTrack?.durationSecs?.toLong()?.takeIf { it > 0L }
                                ?: (ctrl.duration / 1_000L).takeIf { it > 0L }
                            if (activeTrackRef != null && durSecs != null) {
                                val posSecs = positionMs / 1_000L
                                if (posSecs * 100L >= durSecs * 80L) {
                                    scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { fin ->
                                        dispatchFinalizedOutcome(fin)
                                    }
                                }
                            }
                            maybePersistPositionTick(activeId, positionMs, nowMs)
                        }
                        delay(200L)
                    }
                }
        }
    }

    override fun prefetchStreams(tracks: List<AndroidTrack>, delayMs: Long) {
        prefetchStreams(tracks = tracks, delayMs = delayMs, cancelPrevious = true, expectedGeneration = null)
    }

    fun prefetchStreams(
        tracks: List<AndroidTrack>,
        delayMs: Long = 1_500L,
        cancelPrevious: Boolean = true,
        expectedGeneration: Long? = null,
    ) {
        val candidates = tracks.distinctBy { it.id }.take(3)
        if (candidates.isEmpty()) return
        if (cancelPrevious) speculativePrefetchJob?.cancel()
        val job = scope.launch(prefetchDispatcher) {
            if (delayMs > 0L) delay(delayMs)
            if (expectedGeneration != null && !playbackGeneration.isCurrent(expectedGeneration)) return@launch
            val media = mediaProvider() ?: return@launch
            resolvePrefetchList(media, candidates, expectedGeneration)
        }
        if (cancelPrevious) speculativePrefetchJob = job
    }

    override fun cancelPrefetch() {
        speculativePrefetchJob?.cancel()
    }

    private suspend fun resolveOrAwaitTrackStream(
        media: MediaStreamGateway,
        track: AndroidTrack,
    ): AndroidResolvedStream? {
        getCachedStream(track.id)?.let { return it }
        if (isPersonalTrackId(track.id)) return null
        val newDeferred = CompletableDeferred<AndroidResolvedStream?>()
        val existing = inFlightStreamResolutions.putIfAbsent(track.id, newDeferred)
        if (existing != null) {
            return existing.await()
        }
        return try {
            val resolved = if (track.id.startsWith("jiosaavn:")) {
                runSuspendCatching {
                    val js = media.resolveJiosaavnById(track.id) ?: error("JioSaavn stream unavailable")
                    AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                }.getOrNull()
            } else {
                val res = runSuspendCatching { media.resolveStream(track) }
                res.onFailure { err ->
                    Log.w("SonataExtPlay", "resolveStream failed id=${track.id}: ${err.message}", err)
                    val msg = err.message.orEmpty().lowercase()
                    if (msg.contains("verify_required") || msg.contains("verification_required") || msg.contains("verification required")) {
                        val pending = extensionsProvider()?.let { ext ->
                            runSuspendCatching { ext.extensionsPendingVerification(null) }.getOrNull()
                        }
                        val extId = pending?.extensionId.orEmpty()
                        val authUrl = pending?.authUrl.orEmpty()
                        if (extId.isNotBlank() && authUrl.isNotBlank()) {
                            onExtensionVerificationRequired(extId, authUrl, track)
                        }
                    }
                }
                res.getOrNull()
            }
            if (resolved != null) {
                putCachedStream(track.id, resolved)
            }
            newDeferred.complete(resolved)
            resolved
        } catch (t: Throwable) {
            newDeferred.complete(null)
            throw t
        } finally {
            inFlightStreamResolutions.remove(track.id, newDeferred)
        }
    }

    private fun qualityUpgradeSignature(settings: SonataSettingsState): String =
        "${settings.audioQuality.name}|${settings.preferHighQuality}|${settings.effectiveJioSaavnEnabled()}"

    private fun selectPrecacheTracks(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        repeatMode: Int,
        shuffleEnabled: Boolean,
    ): List<AndroidTrack> {
        if (queue.isEmpty() || currentIndex !in queue.indices) return emptyList()
        val adjacent = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = queue,
            currentIndex = currentIndex,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = repeatMode,
        )
        val wrappingShuffledRepeatAll = shuffleEnabled &&
            repeatMode == Player.REPEAT_MODE_ALL &&
            queue.size > 1 &&
            currentIndex == queue.lastIndex
        if (!wrappingShuffledRepeatAll) return adjacent
        val nextCycleFirst = resolveOrPrepareRepeatReshuffle(queue, queue.getOrNull(currentIndex)).firstOrNull()
        return buildList {
            if (nextCycleFirst != null && nextCycleFirst.id != queue[currentIndex].id) add(nextCycleFirst)
            adjacent.forEach(::add)
        }.distinctBy { it.id }
    }

    private suspend fun resolveQualityUpgradeForTrack(
        engine: MediaStreamGateway,
        track: AndroidTrack,
        currentStream: AndroidResolvedStream,
        settings: SonataSettingsState,
    ): AndroidResolvedStream? {
        if (settings.personalOnlyMode || isPersonalTrackId(track.id)) return null
        val qualityTier = settings.audioQuality
        if (!settings.preferHighQuality || qualityTier == AudioQualityTier.LOW) return null

        val lowerBadge = currentStream.badge.lowercase()
        val initialIsLossless = lowerBadge.contains("flac") ||
            lowerBadge.contains("lossless") ||
            lowerBadge.contains("alac")
        if (initialIsLossless) return null

        if (dev.sonata.android.data.isExtensionTrackId(track.id)) {
            if (qualityTier != AudioQualityTier.LOSSLESS) return null
            return runSuspendCatching { engine.resolveHifiUpgrade(track, currentStream) }
                .getOrNull()?.takeIf { isLosslessBadge(it.badge) }
        }

        val isOfflinePlayback = currentStream.url.startsWith("file:") || currentStream.url.startsWith("content:") ||
            lowerBadge.startsWith("offline")
        val rawKbps = SonataViewModel.parseBitrateKbps(currentStream.badge)
        val baselineKbps = if (rawKbps > 0) rawKbps else if (isOfflinePlayback) 160 else 0
        val ceilingKbps = when (qualityTier) {
            AudioQualityTier.LOW -> 96
            AudioQualityTier.MEDIUM -> 160
            AudioQualityTier.HIGH -> 320
            AudioQualityTier.LOSSLESS -> Int.MAX_VALUE
        }
        if (baselineKbps >= ceilingKbps) return null

        val signedIn = signedInProvider()
        val allowYtmUpgrade = !track.id.startsWith("jiosaavn:") && when (qualityTier) {
            AudioQualityTier.LOW -> false
            AudioQualityTier.MEDIUM -> baselineKbps in 1..135
            AudioQualityTier.HIGH -> baselineKbps < 240 || (!isOfflinePlayback && SonataViewModel.shouldUpgradeStreamBadge(currentStream.badge, signedIn))
            AudioQualityTier.LOSSLESS -> true
        }
        val allowJioSaavnUpgrade = settings.effectiveJioSaavnEnabled() &&
            !track.id.startsWith("jiosaavn:") &&
            (qualityTier == AudioQualityTier.HIGH || qualityTier == AudioQualityTier.LOSSLESS) &&
            baselineKbps < 320
        if (!allowYtmUpgrade && !allowJioSaavnUpgrade) return null

        var upgraded: AndroidResolvedStream? = if (allowYtmUpgrade) {
            val probeStream = if (isOfflinePlayback) {
                currentStream.copy(url = "https://offline.local", badge = "AAC ${baselineKbps}kbps · Cached")
            } else {
                currentStream
            }
            runSuspendCatching { engine.resolveHifiUpgrade(track, probeStream) }
                .getOrNull()
                ?.takeIf { cand ->
                    val candKbps = SonataViewModel.parseBitrateKbps(cand.badge)
                    val candLossless = isLosslessBadge(cand.badge)
                    val fitsTier = qualityTier == AudioQualityTier.LOSSLESS || (!candLossless && (candKbps == 0 || candKbps <= ceilingKbps))
                    val improves = (candLossless && qualityTier == AudioQualityTier.LOSSLESS) || candKbps > baselineKbps
                    fitsTier && improves
                }
        } else {
            null
        }

        if (allowJioSaavnUpgrade) {
            val bestSoFar = upgraded ?: currentStream
            val bestIsLossless = bestSoFar.badge.contains("FLAC", ignoreCase = true) ||
                bestSoFar.badge.contains("Lossless", ignoreCase = true)
            val bestKbps = SonataViewModel.parseBitrateKbps(bestSoFar.badge).let { if (it > 0) it else baselineKbps }
            if (!bestIsLossless && bestKbps < 320) {
                val jioMatch = runSuspendCatching {
                    engine.findJiosaavnUpgrade(track, bestKbps.coerceAtLeast(0).toUInt())
                }.getOrNull()
                val jioKbps = jioMatch?.bitrateKbps?.toInt() ?: 0
                if (jioMatch != null && jioKbps > bestKbps && jioKbps <= ceilingKbps) {
                    Log.i(
                        "SonataStream",
                        "JioSaavn quality upgrade for '${track.title}': ${bestKbps}kbps -> ${jioKbps}kbps",
                    )
                    upgraded = AndroidResolvedStream(
                        url = jioMatch.url,
                        badge = jioMatch.badge,
                        headers = emptyList(),
                    )
                }
            }
        }
        return upgraded
    }

    private suspend fun resolvePrefetchList(
        engine: MediaStreamGateway,
        candidates: List<AndroidTrack>,
        expectedGeneration: Long? = null,
    ) {
        val currentSettings = preferences.state.value
        val qualitySig = qualityUpgradeSignature(currentSettings)
        for (track in candidates) {
            kotlin.coroutines.coroutineContext.ensureActive()
            if (expectedGeneration != null && !playbackGeneration.isCurrent(expectedGeneration)) return
            if (isPersonalTrackId(track.id)) continue
            val existingCached = getCachedStream(track.id)
            val baseStream = existingCached ?: resolveOrAwaitTrackStream(engine, track)
            if (baseStream != null && existingCached == null) {
                val itagMatch = ITAG_REGEX.find(baseStream.url)?.groupValues?.getOrNull(1) ?: "local"
                Log.i(
                    "SonataStream",
                    "prefetched track=${track.id} title=\"${track.title}\" itag=$itagMatch badge=\"${baseStream.badge}\"",
                )
                val generationStillValid = expectedGeneration == null || playbackGeneration.isCurrent(expectedGeneration)
                if (generationStillValid &&
                    _playbackState.value.activeTrack?.id == track.id &&
                    !_playbackState.value.isPlaying
                ) {
                    setBaseStreamBadge(track.id, baseStream.badge)
                    val compactBadge = dev.sonata.android.data.formatCompactQualityBadge(baseStream.badge)
                    saveActiveTrackToPrefs(track, compactBadge)
                    _playbackState.update { it.copy(streamBadge = compactBadge) }
                }
                stageCrossfadeNextIfEligible()
            }
            if (baseStream != null && upgradedStreamQualityByTrackId[track.id] != qualitySig) {
                kotlin.coroutines.coroutineContext.ensureActive()
                if (expectedGeneration != null && !playbackGeneration.isCurrent(expectedGeneration)) return
                val upgraded = resolveQualityUpgradeForTrack(engine, track, baseStream, currentSettings)
                if (upgraded != null) {
                    upgradedStreamQualityByTrackId[track.id] = qualitySig
                    putCachedStream(track.id, upgraded)
                    Log.i(
                        "SonataStream",
                        "pre-upgraded cached track=${track.id} title=\"${track.title}\" badge=\"${upgraded.badge}\"",
                    )
                    stageCrossfadeNextIfEligible()
                }
            }
            val bestStream = getCachedStream(track.id) ?: baseStream
            if (bestStream != null && bestStream.url.startsWith("http", ignoreCase = true)) {
                val headersMap = bestStream.headers.associate { it.name to it.value }
                val cacheKey = dev.sonata.android.playback.MediaPipelineStore.stableStreamCacheKey(track.id, bestStream.badge)
                dev.sonata.android.playback.MediaPipelineStore.prewarmStreamCache(
                    context = application,
                    url = bestStream.url,
                    cacheKey = cacheKey,
                    headers = headersMap,
                    maxBytes = dev.sonata.android.playback.MediaPipelineStore.prewarmMaxBytesForBadge(bestStream.badge),
                )
            }
        }
    }

    private fun isLosslessBadge(badge: String): Boolean {
        val lower = badge.lowercase()
        return lower.contains("flac") ||
            lower.contains("lossless") ||
            lower.contains("hi-res") ||
            lower.contains("hires") ||
            lower.contains("24-bit") ||
            lower.contains("alac")
    }

    private fun maybeAutoDownloadPlayedFlac(track: AndroidTrack, badge: String) {
        if (!preferences.state.value.autoDownloadPlayedFlac) return
        if (dev.sonata.android.data.isLocalTrackId(track.id) || track.id.isBlank()) return
        if (!isLosslessBadge(badge)) return
        if (downloadManager.isDownloaded(track.id)) return
        onAutoDownloadFlacTrack(track)
    }

    fun jumpToQueueIndex(index: Int) {
        val queue = _playbackState.value.queue
        if (index in queue.indices) {
            playTrack(
                track = queue[index],
                queueList = queue,
                preserveOrder = true,
                explicitQueueIndex = index,
            )
        }
    }

    private fun resolvePlaybackPlaylistId(
        track: AndroidTrack,
        queueList: List<AndroidTrack>?,
    ): String? {
        val activeCollection = collectionBrowseIdProvider()?.takeIf {
            !it.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) && it != SonataViewModel.DOWNLOADS_PLAYLIST_ID
        }
        if (activeCollection != null && collectionTracksProvider().any { it.id == track.id }) {
            return activeCollection
        }
        if (queueList != null) {
            libraryActionsPort.clearTrackCollectionContext(track.id)
            return null
        }
        return libraryActionsPort.resolveTrackCollectionContext(track.id)
    }

    private fun reportTrackPlaybackToYtm(track: AndroidTrack, playlistId: String?) {
        val currentSettings = preferences.state.value
        if (currentSettings.personalOnlyMode || track.id.isBlank()) return
        val activeProvider = activeProviderKeyProvider()
        if (activeProvider == "deezer" && isDeezerTrackId(track.id)) {
            scope.launch(ioDispatcher) {
                val engine = catalogAuthProvider() ?: return@launch
                if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
                runSuspendCatching {
                    engine.reportPlayback(
                        videoId = track.id,
                        playlistId = playlistId,
                        durationSecs = track.durationSecs,
                    )
                }.onFailure { err ->
                    Log.w("SonataTelemetry", "Deezer playback report failed for '${track.id}': ${err.message}")
                }
                delay(3_500L)
                runSuspendCatching { engine.fetchListeningHistory() }
                    .onSuccess { history -> onMergeYtmHistory(history) }
            }
            return
        }
        // Hard isolation barrier: ONLY report to YouTube Music when YTM is active AND track is YTM-eligible.
        if (activeProvider != "ytm") return
        if (isTidalTrackId(track.id) || isQobuzTrackId(track.id) || isDeezerTrackId(track.id) || isExtensionTrackId(track.id)) {
            return
        }
        // Local and personal tracks always stay strictly local and are never sent to YouTube Music.
        if (isPersonalTrackId(track.id)) {
            return
        }
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            val ytmVideoId = resolveYtmVideoIdForTrack(engine, track) ?: return@launch
            runSuspendCatching {
                engine.reportPlayback(
                    videoId = ytmVideoId,
                    playlistId = null,
                    durationSecs = track.durationSecs,
                )
            }.onFailure { err ->
                Log.w("SonataTelemetry", "YTM playback report failed for '$ytmVideoId': ${err.message}")
            }
            delay(3_500L)
            runSuspendCatching { engine.fetchListeningHistory() }
                .onSuccess { history -> onMergeYtmHistory(history) }
                .onFailure { onRateLimitError(it) }
        }
    }

    override fun playTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>?,
        preserveOrder: Boolean,
        explicitQueueIndex: Int?,
        originalQueueOverride: List<AndroidTrack>?,
        startInVideoMode: Boolean,
    ) {
        playTrack(
            track = track,
            queueList = queueList,
            preserveOrder = preserveOrder,
            explicitQueueIndex = explicitQueueIndex,
            originalQueueOverride = originalQueueOverride,
            startInVideoMode = startInVideoMode,
            initialPositionMs = 0L,
        )
    }

    @OptIn(UnstableApi::class)
    fun playTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>? = null,
        preserveOrder: Boolean = false,
        explicitQueueIndex: Int? = null,
        originalQueueOverride: List<AndroidTrack>? = null,
        startInVideoMode: Boolean = false,
        initialPositionMs: Long = 0L,
    ) {
        val personalOnly = preferences.state.value.personalOnlyMode
        if (personalOnly && !isAllowedInPersonalMode(track.id)) return
        pendingRestoredResumePosition = null
        val scopedQueueList = if (personalOnly) {
            queueList?.filter { isAllowedInPersonalMode(it.id) }
        } else {
            queueList
        }
        orchestrator.cancelPlaybackExecutionJobs()
        autoplayJob?.cancel()
        autoplayPrefetchJob?.cancel()
        speculativePrefetchJob?.cancel()
        lyricsJob?.cancel()
        canvasJob?.cancel()
        replayGainJob?.cancel()
        cancelCrossfadeJobsAndAudio()
        if (videoModeEnabledProvider()) {
            audioCoordinator.setVideoModePlayback(false)
            val (enabled, secs) = effectiveTransitionConfig(preferences.state.value)
            audioCoordinator.applyCrossfade(enabled, secs)
        }
        onClearVideoState()

        val currentState = _playbackState.value
        val previousQueue = currentState.queue.let { prev ->
            if (personalOnly) prev.filter { isPersonalTrackId(it.id) } else prev
        }
        val isNewExplicitQueue = !preserveOrder &&
            !scopedQueueList.isNullOrEmpty() &&
            !queuesSharePrefix(scopedQueueList, previousQueue)
        if (isNewExplicitQueue) {
            playedTrackIdsInCurrentQueue.clear()
            prefetchedAutoplaySeedKey = null
            prefetchedAutoplayTracks = emptyList()
        }
        val rawQueue = when {
            !scopedQueueList.isNullOrEmpty() -> {
                if (scopedQueueList.any { it.id == track.id }) scopedQueueList else listOf(track) + scopedQueueList
            }
            previousQueue.any { it.id == track.id } -> previousQueue
            else -> listOf(track)
        }
        val updatedQueue: List<AndroidTrack>
        val updatedOriginalQueue: List<AndroidTrack>
        val updatedIndex: Int
        if (isNewExplicitQueue && currentState.shuffleEnabled && rawQueue.size > 1) {
            val startIdx = rawQueue.indexOfFirst { it.id == track.id }.takeIf { it >= 0 }
            val shuffled = PlaybackQueueShuffler.shuffleForPlay(rawQueue, startIndex = startIdx)
            updatedQueue = shuffled.queue
            updatedOriginalQueue = originalQueueOverride ?: shuffled.originalQueue
            updatedIndex = shuffled.queueIndex
        } else {
            updatedQueue = rawQueue
            updatedOriginalQueue = when {
                originalQueueOverride != null -> originalQueueOverride
                isNewExplicitQueue -> rawQueue
                currentState.originalQueue.isNotEmpty() -> currentState.originalQueue
                else -> rawQueue
            }
            updatedIndex = explicitQueueIndex?.takeIf { it in updatedQueue.indices && updatedQueue[it].id == track.id }
                ?: updatedQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        }
        val updatedQueueIds = updatedQueue.mapTo(HashSet(updatedQueue.size)) { it.id }
        playedTrackIdsInCurrentQueue.retainAll(updatedQueueIds)
        playedTrackIdsInCurrentQueue.add(track.id)

        val generation = orchestrator.prepareNewGeneration(
            activeTrack = track,
            queue = updatedQueue,
            queueIndex = updatedIndex,
            streamBadge = currentState.streamBadge,
        )
        scrobbleAndStatsTracker.onTrackStarted(
            generation = generation,
            track = track,
            sourceTag = ScrobbleAndStatsTracker.inferSourceTag(track.id),
            startedAtUnixSecs = System.currentTimeMillis() / 1000L,
            manualSelect = true,
        )?.let { prev ->
            dispatchFinalizedOutcome(prev)
        }

        if (isRemoteConnectActive()) {
            pauseLocalPlaybackForConnect()
            onMarkPendingRemoteTransfer(track.id)
            val peerName = remotePeerNameProvider()
            _playbackState.update {
                it.copy(
                    queue = updatedQueue,
                    originalQueue = updatedOriginalQueue,
                    queueIndex = updatedIndex,
                    activeTrack = track,
                    isRemoteConnectActive = true,
                    isPlaying = true,
                    isBuffering = true,
                    isUpgradingQuality = false,
                    streamBadge = peerName,
                )
            }
            _lyricsState.update {
                it.copy(
                    lyrics = emptyList(),
                    lyricsLoading = true,
                    lyricsUnavailable = false,
                    trackId = track.id,
                    lyricsProviders = emptyList(),
                    activeLyricsProviderId = null,
                    isLoadingLyricsProviders = true,
                )
            }
            val remoteDurMs = (track.durationSecs?.toLong() ?: 0L) * 1000L
            playbackClock.resetForTrack(remoteDurMs)
            if (initialPositionMs > 0L) playbackClock.sync(positionMs = initialPositionMs, durationMs = remoteDurMs)
            schedulePersistPlaybackSession(overridePositionMs = initialPositionMs)
            fetchLyricsInBackground(track, generation)
            scope.launch(ioDispatcher) {
                onRecordLastPlayed(track)
                onRemoteTransferQueue(updatedQueue, updatedIndex)
            }
            return
        }

        _playbackState.update {
            it.copy(
                queue = updatedQueue,
                originalQueue = updatedOriginalQueue,
                queueIndex = updatedIndex,
                activeTrack = track,
                isPlaying = false,
                isBuffering = true,
                isUpgradingQuality = false,
            )
        }
        _lyricsState.update {
            it.copy(
                lyrics = emptyList(),
                lyricsLoading = true,
                lyricsUnavailable = false,
                trackId = track.id,
                lyricsProviders = emptyList(),
                activeLyricsProviderId = null,
                isLoadingLyricsProviders = true,
            )
        }
        val localDurMs = (track.durationSecs?.toLong() ?: 0L) * 1000L
        playbackClock.resetForTrack(localDurMs)
        val clampedInitialPos = initialPositionMs.coerceAtLeast(0L)
        if (clampedInitialPos > 0L) playbackClock.sync(positionMs = clampedInitialPos, durationMs = localDurMs)
        schedulePersistPlaybackSession(overridePositionMs = clampedInitialPos)
        if (startInVideoMode && !personalOnly) {
            lyricsFetchedForTrackId = null
            if ((track.durationSecs ?: 0uL) > 0uL || track.id.startsWith("smb:") || track.id.startsWith("local:")) {
                fetchLyricsInBackground(track, generation)
            }
            scope.launch(ioDispatcher) {
                onRecordLastPlayed(track)
                val playbackPlaylistId = resolvePlaybackPlaylistId(track, scopedQueueList)
                if (isNewExplicitQueue) activeQueuePlaylistId = playbackPlaylistId
                maybePrefetchEndlessAutoplay(updatedQueue, updatedIndex, generation)
            }
            onStartDirectVideoMode(track, generation) {
                if (isGenerationActive(generation, track.id)) {
                    resolveCanvasForTrack(track, generation)
                    onProbeMusicVideoForTrack(track, generation)
                    launchAudioPlaybackForTrack(
                        track = track,
                        generation = generation,
                        updatedQueue = updatedQueue,
                        updatedIndex = updatedIndex,
                        scopedQueueList = scopedQueueList,
                        isNewExplicitQueue = isNewExplicitQueue,
                        initialPositionMs = clampedInitialPos,
                    )
                }
            }
            return
        }
        if (!personalOnly) {
            resolveCanvasForTrack(track, generation)
            onProbeMusicVideoForTrack(track, generation)
        }

        launchAudioPlaybackForTrack(
            track = track,
            generation = generation,
            updatedQueue = updatedQueue,
            updatedIndex = updatedIndex,
            scopedQueueList = scopedQueueList,
            isNewExplicitQueue = isNewExplicitQueue,
            initialPositionMs = clampedInitialPos,
        )
    }

    @OptIn(UnstableApi::class)
    private fun launchAudioPlaybackForTrack(
        track: AndroidTrack,
        generation: Long,
        updatedQueue: List<AndroidTrack>,
        updatedIndex: Int,
        scopedQueueList: List<AndroidTrack>?,
        isNewExplicitQueue: Boolean,
        initialPositionMs: Long = 0L,
    ) {
        val personalOnly = preferences.state.value.personalOnlyMode
        orchestrator.launchPlayWork {
            onRecordLastPlayed(track)
            val playbackPlaylistId = resolvePlaybackPlaylistId(track, scopedQueueList)
            pendingPlaybackPlaylistId = playbackPlaylistId
            if (isNewExplicitQueue) activeQueuePlaylistId = playbackPlaylistId
            if (!personalOnly) maybePrefetchEndlessAutoplay(updatedQueue, updatedIndex, generation)

            val localMediaUri = resolveLocalContentUri(track.id)
            val offlineUri = downloadManager.localUriFor(track.id) ?: localMediaUri
            if (offlineUri != null) {
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
                val offlineRecord = if (localMediaUri == null) {
                    downloadsProvider().firstOrNull { it.videoId == track.id }
                } else {
                    null
                }
                val offlineBadge = if (localMediaUri != null) {
                    resolveLocalInitialBadge(track.id)
                } else {
                    val offlineLabel = stringsProvider().offlineLabel
                    val legacy = offlineRecord != null && downloadManager.isLegacyAmazonAudio(offlineRecord, Uri.parse(offlineUri))
                    if (legacy) offlineLabel else offlineRecord?.codec?.takeIf { it.isNotBlank() }
                        ?.let { "$offlineLabel · $it" } ?: offlineLabel
                }
                setBaseStreamBadge(track.id, offlineBadge)
                val compactOfflineBadge = dev.sonata.android.data.formatCompactQualityBadge(offlineBadge)
                saveActiveTrackToPrefs(track, compactOfflineBadge)
                withContext(mainDispatcher) {
                    if (playbackGeneration.isCurrent(generation)) runCatching { controller?.pause() }
                }
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
                _playbackState.update {
                    it.copy(
                        queue = updatedQueue,
                        queueIndex = updatedIndex,
                        activeTrack = track,
                        streamBadge = compactOfflineBadge,
                        isPlaying = false,
                        isBuffering = true,
                        isUpgradingQuality = false,
                    )
                }
                _lyricsState.update {
                    it.copy(
                        lyrics = emptyList(),
                        lyricsLoading = true,
                        lyricsUnavailable = false,
                        trackId = track.id,
                        lyricsProviders = emptyList(),
                        activeLyricsProviderId = null,
                        isLoadingLyricsProviders = true,
                    )
                }
                statusEmitter(stringsProvider().playingTrackOfflineStatus(track.title))
                lyricsFetchedForTrackId = null
                if ((track.durationSecs ?: 0uL) > 0uL) fetchLyricsInBackground(track, generation)

                currentOutgoingResolvedStream = null
                val offlineItem = buildOfflineMediaItem(track, offlineUri)
                withContext(mainDispatcher) {
                    if (!isActive || !isGenerationActive(generation, track.id)) return@withContext
                    controller?.apply {
                        setMediaItem(offlineItem, initialPositionMs.coerceAtLeast(0L))
                        prepare()
                        play()
                    }
                }
                resolveReplayGainForOfflineUri(track, offlineUri, generation)
                reportTrackPlaybackToYtm(track, playbackPlaylistId)
                stageCrossfadeNextIfEligible()
                if (localMediaUri == null) {
                    orchestrator.launchQualityUpgrade(
                        generation = generation,
                        track = track,
                        baseStream = AndroidResolvedStream(url = offlineUri, badge = offlineBadge, headers = emptyList()),
                    )
                }
                return@launchPlayWork
            }

            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
            val cachedStream = getCachedStream(track.id)
            val compactCachedBadge = cachedStream?.badge?.let {
                dev.sonata.android.data.formatCompactQualityBadge(it)
            }
            if (cachedStream != null) setBaseStreamBadge(track.id, cachedStream.badge)
            else baseStreamBadges.remove(track.id)
            saveActiveTrackToPrefs(track, compactCachedBadge.orEmpty())
            withContext(mainDispatcher) {
                if (playbackGeneration.isCurrent(generation)) controller?.pause()
            }
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
            _playbackState.update {
                it.copy(
                    queue = updatedQueue,
                    queueIndex = updatedIndex,
                    activeTrack = track,
                    streamBadge = compactCachedBadge ?: stringsProvider().resolving,
                    isPlaying = false,
                    isBuffering = true,
                    isUpgradingQuality = false,
                )
            }
            _lyricsState.update {
                it.copy(
                    lyrics = emptyList(),
                    lyricsLoading = true,
                    lyricsUnavailable = false,
                    trackId = track.id,
                    lyricsProviders = emptyList(),
                    activeLyricsProviderId = null,
                    isLoadingLyricsProviders = true,
                )
            }
            statusEmitter(
                if (cachedStream != null) stringsProvider().playingTrackStatus(track.title)
                else stringsProvider().resolvingTrackStatus(track.title),
            )
            lyricsFetchedForTrackId = null
            if ((track.durationSecs ?: 0uL) > 0uL || track.id.startsWith("smb:") || track.id.startsWith("local:")) {
                fetchLyricsInBackground(track, generation)
            }

            orchestrator.executeOnlineStreamPlaybackSuspending(
                generation = generation,
                track = track,
                queue = updatedQueue,
                queueIndex = updatedIndex,
                cachedStream = cachedStream,
                initialPositionMs = initialPositionMs.coerceAtLeast(0L),
                attemptHifiUpgrade = true,
                onBeforeSwapSuccess = { effectiveTrack, stream ->
                    currentOutgoingResolvedStream = effectiveTrack.id to stream
                    val itag = ITAG_REGEX.find(stream.url)?.groupValues?.getOrNull(1) ?: "unknown"
                    Log.i(
                        "SonataStream",
                        "Playing track='${effectiveTrack.title}' artist='${effectiveTrack.artist}' gen=$generation explicit=${effectiveTrack.isExplicit} itag=$itag badge='${stream.badge}'",
                    )
                },
            )
        }
    }

    fun resolveReplayGainForTrack(
        track: AndroidTrack,
        generation: Long = playbackGeneration.current,
    ) {
        val offlineUri = downloadManager.localUriFor(track.id) ?: resolveLocalContentUri(track.id)
        if (offlineUri != null) resolveReplayGainForOfflineUri(track, offlineUri, generation)
    }

    override fun resolveReplayGainForOfflineUri(
        track: AndroidTrack,
        uriString: String,
        generation: Long,
    ) {
        val mode = preferences.state.value.normalizationMode
        if (mode != NormalizationMode.REPLAYGAIN_TRACK && mode != NormalizationMode.REPLAYGAIN_ALBUM) return
        replayGainJob?.cancel()
        replayGainJob = scope.launch(ioDispatcher) {
            val filePath = resolveLocalFilePathForUri(uriString) ?: return@launch
            val media = mediaProvider() ?: return@launch
            val tags = media.readReplayGainTags(filePath) ?: return@launch
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            audioCoordinator.applyTrackReplayGain(
                trackGainDb = tags.trackGainDb,
                albumGainDb = tags.albumGainDb,
                trackPeak = tags.trackPeak,
                albumPeak = tags.albumPeak,
                mediaId = track.id,
            )
        }
    }

    private fun resolveLocalFilePathForUri(uriString: String): String? {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("file://", ignoreCase = true)) {
            val path = Uri.parse(trimmed).path ?: return null
            return File(path).takeIf { it.isFile && it.canRead() }?.absolutePath
        }
        if (!trimmed.contains("://")) {
            return File(trimmed).takeIf { it.isFile && it.canRead() }?.absolutePath
        }
        if (trimmed.startsWith("content://", ignoreCase = true)) {
            val resolver = application.contentResolver
            val queried = runCatching {
                resolver.query(Uri.parse(trimmed), arrayOf("_data"), null, null, null)?.use { cursor ->
                    val col = cursor.getColumnIndex("_data")
                    if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) {
                return File(queried).takeIf { it.isFile && it.canRead() }?.absolutePath
            }
        }
        return null
    }

    @OptIn(UnstableApi::class)
    override fun buildOfflineMediaItem(track: AndroidTrack, localUri: String): MediaItem {
        val uri = if (localUri.startsWith("content://") || localUri.startsWith("file://")) {
            Uri.parse(localUri)
        } else {
            Uri.fromFile(File(localUri))
        }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .setIsPlayable(true)
                    .setUserRating(HeartRating(track.liked || track.id in likedTrackIdsProvider()))
                    .apply {
                        track.durationSecs?.takeIf { it > 0uL }?.let { setDurationMs(it.toLong() * 1000L) }
                        SonataThumbnailInterceptor.effectiveCoverUrl(track)?.let { url ->
                            setArtworkUri(Uri.parse(url))
                        }
                    }
                    .build(),
            )
            .build()
    }

    override fun buildMediaItem(track: AndroidTrack, stream: AndroidResolvedStream): MediaItem =
        buildMediaItem(track, stream, publishCacheKey = true)

    @OptIn(UnstableApi::class)
    fun buildMediaItem(track: AndroidTrack, stream: AndroidResolvedStream, publishCacheKey: Boolean = true): MediaItem {
        if (stream.headers.isNotEmpty()) {
            audioCoordinator.registerStreamHeaders(
                url = stream.url,
                headers = stream.headers.associate { it.name to it.value },
            )
        }
        val isSmbStream = stream.url.startsWith("${SmbClient.STREAM_SCHEME}://", ignoreCase = true)
        val uri = if (stream.url.contains("://")) Uri.parse(stream.url) else Uri.fromFile(File(stream.url))
        val cacheKey = dev.sonata.android.playback.MediaPipelineStore.stableStreamCacheKey(track.id, stream.badge)
        if (!isSmbStream && publishCacheKey) {
            putBounded(activeCacheKeysByTrackId, track.id, cacheKey, MAX_ACTIVE_CACHE_KEY_ENTRIES)
        }
        return MediaItem.Builder()
            .setMediaId(track.id)
            .apply { if (!isSmbStream) setCustomCacheKey(cacheKey) }
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.album)
                    .setIsPlayable(true)
                    .setUserRating(HeartRating(track.liked || track.id in likedTrackIdsProvider()))
                    .apply {
                        track.durationSecs?.takeIf { it > 0uL }?.let { setDurationMs(it.toLong() * 1000L) }
                        SonataThumbnailInterceptor.effectiveCoverUrl(track)?.let { url ->
                            setArtworkUri(Uri.parse(url))
                        }
                    }
                    .build(),
            )
            .build()
    }

    fun retryLosslessPlayback() {
        if (preferences.state.value.audioQuality != AudioQualityTier.LOSSLESS) return
        val state = _playbackState.value
        val track = state.activeTrack ?: return
        if (!state.isPlaying || videoModeEnabledProvider()) return
        val stream = currentOutgoingResolvedStream?.takeIf { it.first == track.id }?.second
            ?: downloadsProvider().firstOrNull { it.videoId == track.id }?.let {
                AndroidResolvedStream(it.localUri, it.codec.orEmpty(), emptyList())
            } ?: return
        launchBackgroundQualityUpgrade(playbackGeneration.current, track, stream)
    }

    override fun launchBackgroundQualityUpgrade(
        generation: Long,
        effectiveTrack: AndroidTrack,
        currentStream: AndroidResolvedStream,
    ) {
        orchestrator.launchQualityUpgrade(
            generation = generation,
            track = effectiveTrack,
            baseStream = currentStream,
        )
    }

    private fun queuesSharePrefix(candidate: List<AndroidTrack>, existing: List<AndroidTrack>): Boolean {
        if (existing.isEmpty() || candidate.size < existing.size) return false
        for (i in existing.indices) {
            if (candidate[i].id != existing[i].id) return false
        }
        return true
    }

    override fun selectDistinctArtistIds(tracks: List<AndroidTrack>, maxCount: Int): List<String> {
        val out = ArrayList<String>(maxCount)
        val seenArtists = HashSet<String>()
        for (t in tracks) {
            if (t.id.isBlank() || t.id.startsWith("local:")) continue
            val normArtist = t.artist.trim().lowercase()
            if (normArtist.isBlank() || seenArtists.add(normArtist)) {
                out.add(t.id)
                if (out.size >= maxCount) break
            }
        }
        return out
    }

    override fun buildPreferredArtists(): List<String> {
        val dislikedIds = dislikedTrackIdsProvider()
        val likedIds = likedTrackIdsProvider()
        val shelves = shelvesProvider()
        val queue = _playbackState.value.queue
        val scores = LinkedHashMap<String, Int>()
        val displayNames = HashMap<String, String>()
        lastPlayedProvider().take(30).forEachIndexed { idx, track ->
            if (track.id in dislikedIds) return@forEachIndexed
            val name = track.artist.trim()
            if (name.isNotBlank()) {
                val key = name.lowercase()
                displayNames.putIfAbsent(key, name)
                scores[key] = (scores[key] ?: 0) + (30 - idx).coerceAtLeast(2)
            }
        }
        (shelves.flatMap { it.tracks } + collectionTracksProvider())
            .filter { it.id in likedIds && it.id !in dislikedIds }
            .forEach { track ->
                val name = track.artist.trim()
                if (name.isNotBlank()) {
                    val key = name.lowercase()
                    displayNames.putIfAbsent(key, name)
                    scores[key] = (scores[key] ?: 0) + 12
                }
            }
        queue.forEach { track ->
            if (track.id in dislikedIds) return@forEach
            val name = track.artist.trim()
            if (name.isNotBlank()) {
                val key = name.lowercase()
                displayNames.putIfAbsent(key, name)
                scores[key] = (scores[key] ?: 0) + 4
            }
        }
        dislikedTracksProvider().forEach { track ->
            val name = track.artist.trim()
            if (name.isNotBlank()) {
                val key = name.lowercase()
                scores[key] = (scores[key] ?: 0) - 25
            }
        }
        return scores.entries
            .filter { it.value > 0 }
            .sortedByDescending { it.value }
            .take(12)
            .mapNotNull { displayNames[it.key] }
    }

    private fun repeatReshuffleCacheKey(queue: List<AndroidTrack>, lastTrack: AndroidTrack?): String =
        "${queue.size}|${queue.firstOrNull()?.id.orEmpty()}|${queue.lastOrNull()?.id.orEmpty()}|${lastTrack?.id.orEmpty()}"

    private fun clearPendingRepeatReshuffle() {
        pendingRepeatReshuffleKey = null
        pendingRepeatReshuffleQueue = null
    }

    private fun resolveOrPrepareRepeatReshuffle(
        activeQueue: List<AndroidTrack>,
        lastTrack: AndroidTrack?,
    ): List<AndroidTrack> {
        val key = repeatReshuffleCacheKey(activeQueue, lastTrack)
        val cached = pendingRepeatReshuffleQueue
        if (pendingRepeatReshuffleKey == key && cached != null && cached.size == activeQueue.size) {
            return cached
        }
        val reshuffled = PlaybackQueueShuffler.reshuffleForRepeatCycle(activeQueue, lastTrack = lastTrack)
        pendingRepeatReshuffleKey = key
        pendingRepeatReshuffleQueue = reshuffled
        return reshuffled
    }

    private fun buildEndlessSeeds(queue: List<AndroidTrack>, currentIndex: Int): List<String> {
        val out = ArrayList<String>(3)
        val seenArtists = HashSet<String>()
        val anchorTrack = queue.getOrNull(currentIndex.coerceIn(0, (queue.lastIndex).coerceAtLeast(0)))
        val targetOrigin = when {
            anchorTrack != null && isTidalTrackId(anchorTrack.id) -> "tidal"
            anchorTrack != null && isQobuzTrackId(anchorTrack.id) -> "qobuz"
            anchorTrack != null && isDeezerTrackId(anchorTrack.id) -> "deezer"
            anchorTrack != null && isYtmNativeTrackId(anchorTrack.id) -> "ytm"
            else -> "ytm"
        }
        fun isCompatibleSeed(t: AndroidTrack): Boolean = when (targetOrigin) {
            "tidal" -> isTidalTrackId(t.id)
            "qobuz" -> isQobuzTrackId(t.id)
            "deezer" -> isDeezerTrackId(t.id)
            else -> isYtmNativeTrackId(t.id)
        }
        fun tryAdd(track: AndroidTrack, requireDistinctArtist: Boolean) {
            if (out.size >= 3 || !isCompatibleSeed(track) || out.contains(track.id)) return
            val artist = track.artist.trim().lowercase()
            if (requireDistinctArtist && artist.isNotEmpty() && artist in seenArtists) return
            out.add(track.id)
            if (artist.isNotEmpty()) seenArtists.add(artist)
        }
        // Sonata sliding autoplay seed window: anchor on current + most recent tracks.
        if (queue.isNotEmpty()) {
            val anchor = currentIndex.coerceIn(0, queue.lastIndex)
            tryAdd(queue[anchor], requireDistinctArtist = false)
            for (i in (anchor - 1) downTo 0) {
                tryAdd(queue[i], requireDistinctArtist = true)
                if (out.size >= 3) break
            }
            if (out.size < 2) {
                for (i in (anchor - 1) downTo 0) {
                    tryAdd(queue[i], requireDistinctArtist = false)
                    if (out.size >= 2) break
                }
            }
        }
        if (out.isEmpty()) {
            lastPlayedProvider().firstOrNull(::isCompatibleSeed)?.let { out.add(it.id) }
        }
        return out
    }

    private fun buildExcludeIds(queue: List<AndroidTrack>): List<String> {
        val excludes = LinkedHashSet<String>()
        dislikedTrackIdsProvider().forEach { if (it.isNotBlank()) excludes.add(it) }
        queue.forEach { if (it.id.isNotBlank()) excludes.add(it.id) }
        excludes.addAll(playedTrackIdsInCurrentQueue)
        lastPlayedProvider().take(40).forEach { if (it.id.isNotBlank()) excludes.add(it.id) }
        return excludes.take(160)
    }

    private suspend fun fetchEndlessContinuation(
        queue: List<AndroidTrack>,
        currentIndex: Int,
    ): List<AndroidTrack> {
        if (preferences.state.value.personalOnlyMode) return emptyList()
        val seeds = buildEndlessSeeds(queue, currentIndex)
        if (seeds.isEmpty()) return emptyList()
        val existingIds = queue.mapTo(HashSet(queue.size)) { it.id }
        val seedKey = "${seeds.joinToString(",")}|${activeQueuePlaylistId.orEmpty()}"
        if (prefetchedAutoplaySeedKey == seedKey && prefetchedAutoplayTracks.isNotEmpty()) {
            val cached = prefetchedAutoplayTracks.filter { it.id !in existingIds }
            if (cached.isNotEmpty()) return cached
        }
        val engine = catalogAuthProvider() ?: return emptyList()
        val excludes = buildExcludeIds(queue)
        val preferredArtists = buildPreferredArtists()
        val dislikedIds = dislikedTrackIdsProvider()
        val fetched = runSuspendCatching {
            engine.fetchEndlessRadioQueue(
                seedVideoIds = seeds,
                playlistId = activeQueuePlaylistId,
                excludeVideoIds = excludes,
                preferredArtists = preferredArtists,
            )
        }.getOrDefault(emptyList()).ifEmpty {
            runSuspendCatching { engine.fetchRadioQueue(seeds.first()) }.getOrDefault(emptyList())
        }.filter { it.id !in existingIds && it.id !in dislikedIds }
        if (fetched.isNotEmpty()) {
            prefetchedAutoplaySeedKey = seedKey
            prefetchedAutoplayTracks = fetched
        }
        return fetched
    }

    private fun maybePrefetchEndlessAutoplay(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        generation: Long,
    ) {
        if (preferences.state.value.personalOnlyMode ||
            !preferences.state.value.autoplayEnabled ||
            _playbackState.value.repeatMode != Player.REPEAT_MODE_OFF
        ) return
        if (queue.isEmpty()) return
        val remainingUnplayed = (queue.lastIndex - currentIndex).coerceAtLeast(0)
        if (remainingUnplayed > 2) return
        val seeds = buildEndlessSeeds(queue, currentIndex)
        if (seeds.isEmpty()) return
        val seedKey = "${seeds.joinToString(",")}|${activeQueuePlaylistId.orEmpty()}"
        if (prefetchedAutoplaySeedKey == seedKey && prefetchedAutoplayTracks.isNotEmpty()) return
        autoplayPrefetchJob?.cancel()
        autoplayPrefetchJob = scope.launch(ioDispatcher) {
            delay(1_200L)
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
            fetchEndlessContinuation(queue, currentIndex)
            if (isActive && playbackGeneration.isCurrent(generation)) stageCrossfadeNextIfEligible()
        }
    }

    private fun triggerEndlessContinuation(
        state: PlaybackUiState,
        expectedGeneration: Long,
        stopWhenEmpty: Boolean,
    ) {
        val seed = state.activeTrack ?: return
        autoplayJob?.cancel()
        autoplayJob = scope.launch(ioDispatcher) {
            val radio = fetchEndlessContinuation(state.queue, state.queueIndex)
            if (!isActive || !isGenerationActive(expectedGeneration, seed.id)) return@launch
            if (radio.isNotEmpty()) {
                val orderedRadio = if (state.shuffleEnabled) {
                    PlaybackQueueShuffler.smartShuffle(radio, leadOutTrack = seed)
                } else {
                    radio
                }
                val extended = state.queue + orderedRadio
                activeQueuePlaylistId = null
                prefetchedAutoplaySeedKey = null
                prefetchedAutoplayTracks = emptyList()
                playTrack(orderedRadio.first(), extended, preserveOrder = true, explicitQueueIndex = state.queue.size)
            } else if (stopWhenEmpty) {
                audioCoordinator.clearEndedTransitionSuppression()
                playbackClock.onSeek(0L)
                _playbackState.update { it.copy(isPlaying = false) }
            }
        }
    }

    fun nextTrack() {
        if (isRemoteConnectActive()) {
            scope.launch(ioDispatcher) { onRemoteNext() }
            return
        }
        val personalOnly = preferences.state.value.personalOnlyMode
        val state = _playbackState.value
        val activeQueue = if (personalOnly) state.queue.filter { isPersonalTrackId(it.id) } else state.queue
        val activeIdx = if (personalOnly) {
            activeQueue.indexOfFirst { it.id == state.activeTrack?.id }
        } else {
            state.queueIndex
        }
        val wrappingShuffledRepeatAll = state.shuffleEnabled &&
            state.repeatMode == Player.REPEAT_MODE_ALL &&
            activeQueue.size > 1 &&
            activeIdx == activeQueue.lastIndex
        if (wrappingShuffledRepeatAll) {
            val nextCycle = resolveOrPrepareRepeatReshuffle(activeQueue, activeQueue.getOrNull(activeIdx))
            clearPendingRepeatReshuffle()
            playTrack(
                track = nextCycle[0],
                queueList = nextCycle,
                preserveOrder = true,
                explicitQueueIndex = 0,
                originalQueueOverride = state.originalQueue.ifEmpty { activeQueue },
            )
            return
        }
        val nextIndex = PlaybackEligibility.resolveNextIndex(
            queueSize = activeQueue.size,
            queueIndex = activeIdx,
            repeatMode = state.repeatMode,
            shuffleEnabled = state.shuffleEnabled,
            isAutoAdvance = false,
        )
        if (nextIndex != null && nextIndex in activeQueue.indices) {
            playTrack(
                track = activeQueue[nextIndex],
                queueList = activeQueue,
                preserveOrder = true,
                explicitQueueIndex = nextIndex,
            )
        } else if (!personalOnly &&
            preferences.state.value.autoplayEnabled &&
            state.repeatMode == Player.REPEAT_MODE_OFF &&
            state.activeTrack != null
        ) {
            triggerEndlessContinuation(state, playbackGeneration.current, stopWhenEmpty = false)
        }
    }

    fun prevTrack() {
        if (isRemoteConnectActive()) {
            scope.launch(ioDispatcher) { onRemotePrev() }
            return
        }
        val personalOnly = preferences.state.value.personalOnlyMode
        val state = _playbackState.value
        val activeQueue = if (personalOnly) state.queue.filter { isPersonalTrackId(it.id) } else state.queue
        val activeIdx = if (personalOnly) {
            activeQueue.indexOfFirst { it.id == state.activeTrack?.id }
        } else {
            state.queueIndex
        }
        val currentPos = controller?.takeIf { it.currentMediaItem != null }?.currentPosition ?: playbackClock.positionMs
        val prevIndex = PlaybackEligibility.resolvePreviousIndex(
            queueSize = activeQueue.size,
            queueIndex = activeIdx,
            repeatMode = state.repeatMode,
            currentPositionMs = currentPos,
        )
        if (prevIndex == null || prevIndex !in activeQueue.indices) {
            seekTo(0L)
            return
        }
        playTrack(
            track = activeQueue[prevIndex],
            queueList = activeQueue,
            preserveOrder = true,
            explicitQueueIndex = prevIndex,
        )
    }

    private fun onTrackEnded(endedGeneration: Long = playbackGeneration.current) {
        if (endedGeneration > 0L) {
            if (!playbackGeneration.isCurrent(endedGeneration)) return
            if (lastHandledEndedGeneration == endedGeneration) return
            lastHandledEndedGeneration = endedGeneration
        }
        if (sleepAtEndOfTrack) {
            scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { dispatchFinalizedOutcome(it) }
            sleepAtEndOfTrack = false
            _sleepTimerRemainingMinutes.value = null
            cancelCrossfadeJobsAndAudio()
            audioCoordinator.clearEndedTransitionSuppression()
            controller?.pause()
            playbackClock.onSeek(0L)
            _playbackState.update { it.copy(isPlaying = false) }
            statusEmitter(stringsProvider().sleepTimerPaused)
            return
        }
        val personalOnly = preferences.state.value.personalOnlyMode
        val state = _playbackState.value
        if (state.repeatMode == Player.REPEAT_MODE_ONE) {
            scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { dispatchFinalizedOutcome(it) }
            if (personalOnly && state.activeTrack != null && !isPersonalTrackId(state.activeTrack.id)) {
                audioCoordinator.clearEndedTransitionSuppression()
                playbackClock.onSeek(0L)
                _playbackState.update { it.copy(isPlaying = false) }
                return
            }
            val repeatTrack = state.activeTrack
            if (repeatTrack != null) {
                scrobbleAndStatsTracker.onTrackStarted(
                    generation = playbackGeneration.current,
                    track = repeatTrack,
                    sourceTag = ScrobbleAndStatsTracker.inferSourceTag(repeatTrack.id),
                    startedAtUnixSecs = System.currentTimeMillis() / 1000L,
                    manualSelect = false,
                )
            }
            audioCoordinator.clearEndedTransitionSuppression()
            seekTo(0L)
            controller?.play()
            return
        }
        val activeQueue = if (personalOnly) state.queue.filter { isPersonalTrackId(it.id) } else state.queue
        val activeIdx = if (personalOnly) {
            activeQueue.indexOfFirst { it.id == state.activeTrack?.id }
        } else {
            state.queueIndex
        }
        val hasPlayableNext = PlaybackEligibility.resolveNextIndex(
            queueSize = activeQueue.size,
            queueIndex = activeIdx,
            repeatMode = state.repeatMode,
            shuffleEnabled = state.shuffleEnabled,
            isAutoAdvance = true,
        ) != null
        if (hasPlayableNext) {
            nextTrack()
        } else if (!personalOnly &&
            preferences.state.value.autoplayEnabled &&
            state.repeatMode == Player.REPEAT_MODE_OFF &&
            state.activeTrack != null
        ) {
            triggerEndlessContinuation(state, endedGeneration, stopWhenEmpty = true)
        } else {
            scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { dispatchFinalizedOutcome(it) }
            cancelCrossfadeJobsAndAudio()
            audioCoordinator.clearEndedTransitionSuppression()
            playbackClock.onSeek(0L)
            _playbackState.update { it.copy(isPlaying = false) }
        }
    }

    @OptIn(UnstableApi::class)
    override fun stageCrossfadeNextIfEligible() {
        val currentSettings = preferences.state.value
        val state = _playbackState.value
        val activeTrack = state.activeTrack
        val (transitionsEnabled, _) = effectiveTransitionConfig(currentSettings)
        if (isRemoteConnectActive() ||
            !transitionsEnabled ||
            state.repeatMode == Player.REPEAT_MODE_ONE ||
            activeTrack == null ||
            sleepAtEndOfTrack
        ) {
            cancelCrossfadeJobsAndAudio()
            return
        }

        val personalOnly = currentSettings.personalOnlyMode
        val activeQueue = if (personalOnly) state.queue.filter { isPersonalTrackId(it.id) } else state.queue
        val activeIdx = if (personalOnly) {
            activeQueue.indexOfFirst { it.id == activeTrack.id }
        } else {
            state.queueIndex
        }
        val generation = playbackGeneration.current
        var fromAutoplay = false
        var nextIndex: Int? = null
        var nextTrack: AndroidTrack? = null

        val wrappingShuffledRepeatAll = state.shuffleEnabled &&
            state.repeatMode == Player.REPEAT_MODE_ALL &&
            activeQueue.size > 1 &&
            activeIdx == activeQueue.lastIndex
        if (wrappingShuffledRepeatAll) {
            val nextCycle = resolveOrPrepareRepeatReshuffle(activeQueue, activeTrack)
            nextIndex = 0
            nextTrack = nextCycle[0]
        } else {
            clearPendingRepeatReshuffle()
            val resolvedIdx = PlaybackEligibility.resolveNextIndex(
                queueSize = activeQueue.size,
                queueIndex = activeIdx,
                repeatMode = state.repeatMode,
                shuffleEnabled = state.shuffleEnabled,
                isAutoAdvance = true,
            )
            if (resolvedIdx != null && resolvedIdx in activeQueue.indices) {
                nextIndex = resolvedIdx
                nextTrack = activeQueue[resolvedIdx]
            }
        }

        if (nextTrack == null &&
            !personalOnly &&
            currentSettings.autoplayEnabled &&
            state.repeatMode == Player.REPEAT_MODE_OFF
        ) {
            val existingIds = activeQueue.mapTo(HashSet(activeQueue.size)) { it.id }
            val candidate = prefetchedAutoplayTracks.firstOrNull {
                it.id.isNotBlank() && it.id !in existingIds && it.id != activeTrack.id
            }
            if (candidate != null) {
                fromAutoplay = true
                nextTrack = candidate
                nextIndex = activeQueue.size
            }
        }

        if (nextTrack == null ||
            (nextTrack.id == activeTrack.id && activeQueue.size <= 1) ||
            (personalOnly && !isPersonalTrackId(nextTrack.id))
        ) {
            crossfadeStageJob?.cancel()
            crossfadeStageJob = null
            crossfadeStagedTargetKey = null
            audioCoordinator.stageCrossfadeNext(null, null, false)
            return
        }

        val sameAlbum = CrossfadePolicy.isConsecutiveSameAlbum(
            currentTrackId = activeTrack.id,
            currentAlbum = activeTrack.album,
            currentAlbumId = activeTrack.albumId,
            nextTrackId = nextTrack.id,
            nextAlbum = nextTrack.album,
            nextAlbumId = nextTrack.albumId,
            currentIndex = activeIdx,
            nextIndex = if (fromAutoplay) -1 else (nextIndex ?: -1),
            shuffleEnabled = state.shuffleEnabled,
        )
        if (sameAlbum) {
            crossfadeStageJob?.cancel()
            crossfadeStageJob = null
            crossfadeStagedTargetKey = "$generation:${nextTrack.id}:bypassed"
            val placeholder = MediaItem.Builder().setMediaId(nextTrack.id).build()
            audioCoordinator.stageCrossfadeNext(nextTrack.id, placeholder, bypassed = true)
            return
        }

        val cachedTargetUrlHash = getCachedStream(nextTrack.id)?.url?.hashCode() ?: 0
        val outgoingStreamUrlHash = currentOutgoingResolvedStream?.takeIf { it.first == activeTrack.id }?.second?.url?.hashCode() ?: 0
        val outgoingDurationRounded = (
            playbackClock.durationMs
                .takeIf { it > 0L }
                ?.let { it.toDouble() / 1_000.0 }
                ?: activeTrack.durationSecs?.toDouble()
                ?: 0.0
            ).roundToInt()
        val readyKey = "$generation:${nextTrack.id}:${currentSettings.automixEnabled}:$cachedTargetUrlHash:$outgoingStreamUrlHash:$outgoingDurationRounded:ready"
        val alreadyStaged = audioCoordinator.currentStagedCrossfadeNext()
        if (crossfadeStagedTargetKey == readyKey &&
            alreadyStaged?.trackId == nextTrack.id &&
            !alreadyStaged.bypassed
        ) {
            return
        }
        if (alreadyStaged != null && alreadyStaged.trackId != nextTrack.id) {
            audioCoordinator.stageCrossfadeNext(null, null, false)
        }
        val resolvingKey = "$generation:${nextTrack.id}:${currentSettings.automixEnabled}:$cachedTargetUrlHash:$outgoingStreamUrlHash:$outgoingDurationRounded:resolving"
        if (crossfadeStagedTargetKey == resolvingKey && crossfadeStageJob?.isActive == true) {
            return
        }
        crossfadeStageJob?.cancel()
        crossfadeStagedTargetKey = resolvingKey

        val targetTrack = nextTrack
        val targetIndex = nextIndex
        val outgoingIndex = activeIdx
        val currentSnapshot = state
        val settingsSnapshot = currentSettings
        val videoActive = videoModeEnabledProvider()
        crossfadeStageJob = scope.launch(ioDispatcher) {
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch

            val localMediaUri = resolveLocalContentUri(targetTrack.id)
            val offlineUri = downloadManager.localUriFor(targetTrack.id) ?: localMediaUri
            if (offlineUri != null) {
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
                val offlineItem = buildOfflineMediaItem(targetTrack, offlineUri)
                stageResolvedCrossfadeTarget(
                    generation, readyKey, activeTrack, targetTrack, offlineItem,
                    offlineUri, null, outgoingIndex, targetIndex, currentSnapshot, settingsSnapshot, videoActive,
                )
                return@launch
            }
            if (targetTrack.id.startsWith("smb:")) {
                val parsed = SmbClient.parseTrackId(targetTrack.id) ?: return@launch
                serversProvider().firstOrNull { it.id == parsed.first }?.let { SmbProfileRegistry.put(it) }
                val smbStream = AndroidResolvedStream(
                    url = SmbClient.buildStreamUri(parsed.first, parsed.second),
                    badge = SmbClient.initialBadgeForTrack(parsed.first, parsed.second),
                    headers = emptyList(),
                )
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
                val item = buildMediaItem(targetTrack, smbStream)
                stageResolvedCrossfadeTarget(
                    generation, readyKey, activeTrack, targetTrack, item,
                    null, smbStream, outgoingIndex, targetIndex, currentSnapshot, settingsSnapshot, videoActive,
                )
                return@launch
            }
            val cached = getCachedStream(targetTrack.id)
            if (cached != null) {
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
                val item = buildMediaItem(targetTrack, cached)
                stageResolvedCrossfadeTarget(
                    generation, readyKey, activeTrack, targetTrack, item,
                    null, cached, outgoingIndex, targetIndex, currentSnapshot, settingsSnapshot, videoActive,
                )
                return@launch
            }
            val media = mediaProvider() ?: return@launch
            val resolved = resolveOrAwaitTrackStream(media, targetTrack)
            if (resolved != null && isActive && playbackGeneration.isCurrent(generation)) {
                val resolvedReadyKey = "$generation:${targetTrack.id}:${settingsSnapshot.automixEnabled}:${resolved.url.hashCode()}:$outgoingStreamUrlHash:$outgoingDurationRounded:ready"
                val item = buildMediaItem(targetTrack, resolved)
                stageResolvedCrossfadeTarget(
                    generation, resolvedReadyKey, activeTrack, targetTrack, item,
                    null, resolved, outgoingIndex, targetIndex, currentSnapshot, settingsSnapshot, videoActive,
                )
            }
        }
    }

    private suspend fun stageResolvedCrossfadeTarget(
        generation: Long,
        readyKey: String,
        outgoingTrack: AndroidTrack,
        incomingTrack: AndroidTrack,
        incomingItem: MediaItem,
        incomingLocalUri: String?,
        incomingStream: AndroidResolvedStream?,
        outgoingIndex: Int,
        incomingIndex: Int?,
        uiSnapshot: PlaybackUiState,
        settingsSnapshot: SonataSettingsState,
        videoMode: Boolean,
    ) {
        if (!playbackGeneration.isCurrent(generation)) return
        if (!settingsSnapshot.automixEnabled) {
            crossfadeStagedTargetKey = readyKey
            audioCoordinator.stageCrossfadeNext(
                trackId = incomingTrack.id,
                mediaItem = incomingItem,
                bypassed = false,
                kind = "crossfade",
                outgoingTitle = outgoingTrack.title,
                incomingTitle = incomingTrack.title,
            )
            return
        }
        val automix = automixProvider() ?: return
        val outgoingActiveStream = currentOutgoingResolvedStream?.takeIf { it.first == outgoingTrack.id }?.second
        val outgoingCachedStream = getCachedStream(outgoingTrack.id)
        val outgoingDurationSecs = playbackClock.durationMs
            .takeIf { it > 0L }
            ?.let { it.toDouble() / 1_000.0 }
            ?: outgoingTrack.durationSecs?.toDouble()
            ?: 0.0
        val incomingDurationSecs = incomingTrack.durationSecs?.toDouble()
        val configuredCrossfade = if (settingsSnapshot.crossfadeEnabled) {
            clampCrossfadeSeconds(settingsSnapshot.crossfadeSeconds)
        } else {
            0
        }
        val serversSnapshot = serversProvider()
        val outgoingSource = SonataAudioSourceResolver.resolve(
            context = application,
            trackId = outgoingTrack.id,
            offlineDownloadUri = downloadManager.localUriFor(outgoingTrack.id),
            localContentUri = resolveLocalContentUri(outgoingTrack.id),
            activeStream = outgoingActiveStream,
            cachedStream = outgoingCachedStream,
            servers = serversSnapshot,
        )
        val incomingSource = SonataAudioSourceResolver.resolve(
            context = application,
            trackId = incomingTrack.id,
            offlineDownloadUri = incomingLocalUri,
            localContentUri = null,
            activeStream = incomingStream,
            cachedStream = getCachedStream(incomingTrack.id),
            servers = serversSnapshot,
        )
        val plan = try {
            AndroidAutomixEngine(
                gateway = automix,
                onAnalysisSaved = onAnalysisSaved,
            ).planTransition(
                context = application,
                automixEnabled = true,
                configuredCrossfadeSecs = configuredCrossfade,
                videoMode = videoMode,
                audioExclusive = false,
                repeatMode = uiSnapshot.repeatMode,
                shuffle = uiSnapshot.shuffleEnabled,
                currentIndex = outgoingIndex.takeIf { it >= 0 },
                nextIndex = incomingIndex,
                currentTrack = outgoingTrack,
                nextTrack = incomingTrack,
                outgoingDurationSecs = outgoingDurationSecs,
                incomingDurationSecs = incomingDurationSecs,
                outgoingLocalUri = outgoingSource?.uri,
                incomingLocalUri = incomingSource?.uri,
                outgoingLocalPath = outgoingSource?.path,
                incomingLocalPath = incomingSource?.path,
                outgoingStreamUrl = outgoingSource?.path?.takeIf { it.startsWith("http", ignoreCase = true) },
                incomingStreamUrl = incomingSource?.path?.takeIf { it.startsWith("http", ignoreCase = true) },
                outgoingHeaders = outgoingSource?.headers.orEmpty(),
                incomingHeaders = incomingSource?.headers.orEmpty(),
                motifEnabled = settingsSnapshot.motifEnabled,
            )
        } finally {
            outgoingSource?.close()
            incomingSource?.close()
        }
        if (!playbackGeneration.isCurrent(generation)) return
        if (plan.kind == AndroidAutomixEngine.KIND_BYPASS && plan.reason == AndroidAutomixEngine.REASON_AWAITING_DURATION) {
            crossfadeStagedTargetKey = null
            return
        }
        crossfadeStagedTargetKey = readyKey
        when (plan.kind) {
            AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE,
            AndroidAutomixEngine.KIND_LOOP_MIX,
            -> {
                audioCoordinator.stageCrossfadeNext(
                    trackId = incomingTrack.id,
                    mediaItem = incomingItem,
                    bypassed = false,
                    outCueMs = (plan.outCueSecs * 1_000.0).toLong(),
                    inCueMs = (plan.inCueSecs * 1_000.0).toLong().coerceAtLeast(0L),
                    overlapMs = (plan.overlapSecs * 1_000.0).toLong(),
                    tempoRatio = plan.tempoRatio.toFloat(),
                    beatAligned = true,
                    kind = plan.kind,
                    outgoingTitle = outgoingTrack.title,
                    incomingTitle = incomingTrack.title,
                    outBpm = plan.outBpm?.toFloat(),
                    inBpm = plan.inBpm?.toFloat(),
                    tempoRampStartRatio = plan.tempoRampStartRatio.toFloat(),
                    loopBars = plan.loopMixBars?.toInt(),
                    loopStartMs = plan.loopStartSecs?.let { (it * 1_000.0).toLong().coerceAtLeast(0L) },
                    loopEndMs = plan.loopEndSecs?.let { (it * 1_000.0).toLong().coerceAtLeast(0L) },
                )
            }
            AndroidAutomixEngine.KIND_BYPASS -> {
                audioCoordinator.stageCrossfadeNext(incomingTrack.id, incomingItem, bypassed = true)
            }
            else -> {
                audioCoordinator.stageCrossfadeNext(
                    trackId = incomingTrack.id,
                    mediaItem = incomingItem,
                    bypassed = false,
                    kind = plan.kind,
                    outgoingTitle = outgoingTrack.title,
                    incomingTitle = incomingTrack.title,
                    outBpm = plan.outBpm?.toFloat(),
                    inBpm = plan.inBpm?.toFloat(),
                )
            }
        }
    }

    fun handleCrossfadeCommitted(trackId: String) {
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) return
        scope.launch(Dispatchers.Main.immediate) {
            val personalOnly = preferences.state.value.personalOnlyMode
            val state = _playbackState.value
            val activeQueue = if (personalOnly) state.queue.filter { isPersonalTrackId(it.id) } else state.queue
            val currentIdx = if (personalOnly) {
                activeQueue.indexOfFirst { it.id == state.activeTrack?.id }
            } else {
                state.queueIndex
            }
            val expectedNextIdx = PlaybackEligibility.resolveNextIndex(
                queueSize = activeQueue.size,
                queueIndex = currentIdx,
                repeatMode = state.repeatMode,
                shuffleEnabled = state.shuffleEnabled,
                isAutoAdvance = true,
            )
            var committedQueue = activeQueue
            var committedIndex: Int
            var committedTrack: AndroidTrack?
            val wrappingShuffledRepeatAll = state.shuffleEnabled &&
                state.repeatMode == Player.REPEAT_MODE_ALL &&
                activeQueue.size > 1 &&
                currentIdx == activeQueue.lastIndex
            val stagedReshuffle = pendingRepeatReshuffleQueue
            if (wrappingShuffledRepeatAll &&
                stagedReshuffle != null &&
                stagedReshuffle.size == activeQueue.size &&
                stagedReshuffle.firstOrNull()?.id == cleanId
            ) {
                committedQueue = stagedReshuffle
                committedIndex = 0
                committedTrack = stagedReshuffle[0]
            } else {
                committedIndex = when {
                    expectedNextIdx != null &&
                        expectedNextIdx in activeQueue.indices &&
                        activeQueue[expectedNextIdx].id == cleanId -> expectedNextIdx
                    else -> activeQueue.indexOfFirst { it.id == cleanId }
                }
                committedTrack = activeQueue.getOrNull(committedIndex)
            }

            if (committedTrack == null && !personalOnly && preferences.state.value.autoplayEnabled) {
                val autoplayIdx = prefetchedAutoplayTracks.indexOfFirst { it.id == cleanId }
                if (autoplayIdx >= 0) {
                    val extension = prefetchedAutoplayTracks
                    val extended = activeQueue + extension
                    committedQueue = extended
                    committedIndex = activeQueue.size + autoplayIdx
                    committedTrack = extended[committedIndex]
                    activeQueuePlaylistId = null
                    prefetchedAutoplaySeedKey = null
                    prefetchedAutoplayTracks = emptyList()
                }
            }
            if (committedTrack == null || committedIndex !in committedQueue.indices) {
                Log.w("SonataStream", "Crossfade commit ignored for unknown track=$cleanId")
                return@launch
            }

            orchestrator.cancelPlaybackExecutionJobs()
            autoplayJob?.cancel()
            autoplayPrefetchJob?.cancel()
            speculativePrefetchJob?.cancel()
            lyricsJob?.cancel()
            canvasJob?.cancel()
            replayGainJob?.cancel()
            crossfadeStageJob?.cancel()
            crossfadeStageJob = null
            crossfadeStagedTargetKey = null
            clearPendingRepeatReshuffle()
            onClearVideoState()

            val generation = orchestrator.prepareNewGeneration(
                activeTrack = committedTrack,
                queue = committedQueue,
                queueIndex = committedIndex,
            )
            playedTrackIdsInCurrentQueue.add(committedTrack.id)
            scrobbleAndStatsTracker.onTrackStarted(
                generation = generation,
                track = committedTrack,
                sourceTag = ScrobbleAndStatsTracker.inferSourceTag(committedTrack.id),
                startedAtUnixSecs = System.currentTimeMillis() / 1000L,
                manualSelect = false,
            )?.let { prev ->
                dispatchFinalizedOutcome(prev)
            }

            val localMediaUri = resolveLocalContentUri(committedTrack.id)
            val cachedStream = getCachedStream(committedTrack.id)
            currentOutgoingResolvedStream = cachedStream?.let { committedTrack.id to it }
            val offlineRecord = if (localMediaUri == null) {
                downloadsProvider().firstOrNull { it.videoId == committedTrack.id }
            } else {
                null
            }
            val initialRawBadge = when {
                localMediaUri != null -> resolveLocalInitialBadge(committedTrack.id)
                offlineRecord != null -> {
                    val offlineLabel = stringsProvider().offlineLabel
                    offlineRecord.codec?.takeIf { it.isNotBlank() }?.let { "$offlineLabel · $it" } ?: offlineLabel
                }
                cachedStream != null -> stripServerLabelsFromBadge(cachedStream.badge)
                committedTrack.id.startsWith("smb:") -> {
                    val parsed = SmbClient.parseTrackId(committedTrack.id)
                    if (parsed != null) SmbClient.initialBadgeForTrack(parsed.first, parsed.second) else ""
                }
                else -> ""
            }
            if (initialRawBadge.isNotBlank()) setBaseStreamBadge(committedTrack.id, initialRawBadge)
            else baseStreamBadges.remove(committedTrack.id)
            val displayBadge = resolveDisplayBadgeForTrack(committedTrack.id, initialRawBadge)

            playbackClock.resetForTrack((committedTrack.durationSecs?.toLong() ?: 0L) * 1000L)
            controller?.let { ctrl ->
                if (ctrl.currentMediaItem?.mediaId == committedTrack.id) {
                    playbackClock.sync(
                        positionMs = ctrl.currentPosition.coerceAtLeast(0L),
                        durationMs = ctrl.duration.coerceAtLeast(0L),
                    )
                }
            }

            _playbackState.update {
                it.copy(
                    queue = committedQueue,
                    queueIndex = committedIndex,
                    activeTrack = committedTrack,
                    streamBadge = displayBadge,
                    isPlaying = true,
                    isBuffering = false,
                    isUpgradingQuality = false,
                )
            }
            _lyricsState.update {
                it.copy(
                    lyrics = emptyList(),
                    lyricsLoading = true,
                    lyricsUnavailable = false,
                    trackId = committedTrack.id,
                    lyricsProviders = emptyList(),
                    activeLyricsProviderId = null,
                    isLoadingLyricsProviders = true,
                )
            }
            statusEmitter(stringsProvider().playingTrackStatus(committedTrack.title))

            lyricsFetchedForTrackId = null
            if ((committedTrack.durationSecs ?: 0uL) > 0uL ||
                committedTrack.id.startsWith("smb:") ||
                committedTrack.id.startsWith("local:")
            ) {
                fetchLyricsInBackground(committedTrack, generation)
            }
            triggerBackgroundMotifAnalysis(committedTrack, generation)
            if (!personalOnly) {
                resolveCanvasForTrack(committedTrack, generation)
                onProbeMusicVideoForTrack(committedTrack, generation)
            }

            val playbackPlaylistId = resolvePlaybackPlaylistId(committedTrack, null)
            saveActiveTrackToPrefs(committedTrack, displayBadge)
            schedulePersistPlaybackSession()
            scope.launch(ioDispatcher) {
                onRecordLastPlayed(committedTrack)
                if (!personalOnly) maybePrefetchEndlessAutoplay(committedQueue, committedIndex, generation)
                resolveReplayGainForTrack(committedTrack, generation)
                reportTrackPlaybackToYtm(committedTrack, playbackPlaylistId)

                val adjacent = selectPrecacheTracks(
                    queue = committedQueue,
                    currentIndex = committedIndex,
                    repeatMode = _playbackState.value.repeatMode,
                    shuffleEnabled = _playbackState.value.shuffleEnabled,
                )
                if (adjacent.isNotEmpty()) {
                    prefetchStreams(
                        tracks = adjacent,
                        delayMs = 500L,
                        cancelPrevious = true,
                        expectedGeneration = generation,
                    )
                }
                if (cachedStream != null && !isPersonalTrackId(committedTrack.id)) {
                    launchBackgroundQualityUpgrade(generation, committedTrack, cachedStream)
                }
            }
            stageCrossfadeNextIfEligible()
        }
    }

    fun toggleRepeatMode() {
        val currentRepeat = _playbackState.value.repeatMode
        val currentAutoplay = preferences.state.value.autoplayEnabled
        val (nextRepeat, nextAutoplay) = when {
            currentRepeat == Player.REPEAT_MODE_OFF && !currentAutoplay ->
                Player.REPEAT_MODE_ALL to false
            currentRepeat == Player.REPEAT_MODE_ALL ->
                Player.REPEAT_MODE_OFF to true
            currentRepeat == Player.REPEAT_MODE_OFF && currentAutoplay ->
                Player.REPEAT_MODE_ONE to false
            else ->
                Player.REPEAT_MODE_OFF to false
        }
        runCatching { controller?.repeatMode = nextRepeat }
        _playbackState.update { it.copy(repeatMode = nextRepeat) }
        preferences.update { it.copy(repeatMode = nextRepeat, autoplayEnabled = nextAutoplay) }
        stageCrossfadeNextIfEligible()
        val s = stringsProvider()
        statusEmitter(
            when {
                nextRepeat == Player.REPEAT_MODE_ALL -> s.repeatAll
                nextRepeat == Player.REPEAT_MODE_ONE -> s.repeatOne
                nextAutoplay -> s.autoplay
                else -> s.repeatOff
            },
        )
    }

    override fun toggleShuffle() {
        val current = _playbackState.value
        val next = !current.shuffleEnabled
        val mutated = if (next) {
            PlaybackQueueShuffler.enableShuffle(
                queue = current.queue,
                originalQueue = current.originalQueue.ifEmpty { current.queue },
                queueIndex = current.queueIndex,
            )
        } else {
            PlaybackQueueShuffler.disableShuffle(
                currentQueue = current.queue,
                originalQueue = current.originalQueue.ifEmpty { current.queue },
                queueIndex = current.queueIndex,
            )
        }
        _playbackState.update {
            it.copy(
                queue = mutated.queue,
                originalQueue = mutated.originalQueue,
                queueIndex = mutated.queueIndex,
                shuffleEnabled = next,
            )
        }
        preferences.update { it.copy(shuffleEnabled = next) }
        clearPendingRepeatReshuffle()
        schedulePersistPlaybackSession()
        stageCrossfadeNextIfEligible()
        if (mutated.queue.isNotEmpty() && mutated.queueIndex in mutated.queue.indices) {
            onSyncRemoteQueueIfConnected(mutated.queue, mutated.queueIndex, current.isPlaying)
        }
    }

    fun toggleAutoplay() {
        val next = !preferences.state.value.autoplayEnabled
        preferences.update { it.copy(autoplayEnabled = next) }
        val s = stringsProvider()
        statusEmitter(if (next) s.autoplayOn else s.autoplayOff)
    }

    fun togglePlayPause() {
        if (isRemoteConnectActive()) {
            val currentPlaying = isRemotePlaying()
            _playbackState.update { it.copy(isPlaying = !currentPlaying) }
            scope.launch(ioDispatcher) { onRemoteTogglePlayPause(currentPlaying) }
            return
        }
        val ctrl = controller
        val state = _playbackState.value
        val active = state.activeTrack
        val hasItem = runCatching { ctrl?.currentMediaItem != null }.getOrDefault(false)
        if (ctrl == null || !hasItem) {
            if (active != null) {
                val resumePos = pendingRestoredResumePosition?.takeIf { it.first == active.id }?.second ?: 0L
                playTrack(
                    track = active,
                    queueList = state.queue,
                    preserveOrder = true,
                    explicitQueueIndex = state.queueIndex.takeIf { it in state.queue.indices },
                    originalQueueOverride = state.originalQueue.takeIf { it.isNotEmpty() },
                    initialPositionMs = resumePos,
                )
            }
            return
        }
        runCatching {
            if (ctrl.isPlaying) {
                ctrl.pause()
            } else {
                if (ctrl.playbackState == Player.STATE_ENDED) ctrl.seekTo(0L)
                ctrl.play()
            }
        }.onFailure { err -> Log.w("SonataStream", "togglePlayPause failed: ${err.message}") }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        if (isRemoteConnectActive()) {
            playbackClock.onSeek(clamped)
            scope.launch(ioDispatcher) { onRemoteSeekTo(clamped) }
            return
        }
        runCatching { controller?.seekTo(clamped) }
        playbackClock.onSeek(clamped)
        onNotifyDiscordSeek()
        val ctrl = controller
        val activeId = _playbackState.value.activeTrack?.id
        if (activeId != null && (ctrl == null || ctrl.currentMediaItem == null)) {
            pendingRestoredResumePosition = activeId to clamped
            schedulePersistPlaybackSession(overridePositionMs = clamped)
        } else {
            schedulePersistPlaybackSession(overridePositionMs = clamped)
        }
    }

    fun seekToFraction(fraction: Float) {
        val duration = playbackClock.durationMs
        if (duration > 0L) seekTo((fraction.coerceIn(0f, 1f) * duration).toLong())
    }

    fun setScrubbingModeEnabled(enabled: Boolean) {
        PlaybackService.setScrubbingModeEnabled(enabled)
    }

    fun toggleLyrics() {
        _lyricsState.update { it.copy(showLyrics = !it.showLyrics) }
    }

    override fun hideLyricsOnTabSwitch() {
        _lyricsState.update { if (it.showLyrics) it.copy(showLyrics = false) else it }
    }

    fun setSleepTimer(minutes: Int?) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        audioCoordinator.applySleepFadeMultiplier(1f)
        if (minutes == null) {
            sleepAtEndOfTrack = false
            _sleepTimerRemainingMinutes.value = null
            audioCoordinator.syncSingleItemRepeatMode()
            stageCrossfadeNextIfEligible()
            return
        }
        if (minutes <= 0) {
            sleepAtEndOfTrack = true
            _sleepTimerRemainingMinutes.value = 0
            audioCoordinator.syncSingleItemRepeatMode()
            stageCrossfadeNextIfEligible()
            return
        }
        sleepAtEndOfTrack = false
        _sleepTimerRemainingMinutes.value = minutes
        audioCoordinator.syncSingleItemRepeatMode()
        stageCrossfadeNextIfEligible()
        sleepTimerJob = scope.launch {
            var pausedByTimer = false
            try {
                var remaining = minutes
                while (remaining > 1 && isActive) {
                    delay(60_000L)
                    remaining -= 1
                    _sleepTimerRemainingMinutes.value = remaining
                }
                if (isActive) {
                    if (preferences.state.value.sleepTimerFadeOut && !isRemoteConnectActive()) {
                        delay(50_000L)
                        val steps = 20
                        for (step in 1..steps) {
                            if (!isActive) break
                            val vol = (1f - step.toFloat() / steps.toFloat()).coerceAtLeast(0.04f)
                            audioCoordinator.applySleepFadeMultiplier(vol)
                            delay(500L)
                        }
                    } else {
                        delay(60_000L)
                    }
                }
                if (isActive) {
                    scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { dispatchFinalizedOutcome(it) }
                    if (isRemoteConnectActive()) {
                        withContext(ioDispatcher) { onRemotePause() }
                        _playbackState.update { it.copy(isPlaying = false) }
                    } else {
                        withContext(mainDispatcher) { controller?.pause() }
                        pausedByTimer = true
                    }
                    _sleepTimerRemainingMinutes.value = null
                    statusEmitter(stringsProvider().sleepTimerPaused)
                }
            } finally {
                withContext(NonCancellable) {
                    if (pausedByTimer) {
                        var waitedMs = 0L
                        while (waitedMs < 300L) {
                            val stillPlaying = withContext(mainDispatcher) {
                                runCatching { controller?.isPlaying == true }.getOrDefault(false)
                            }
                            if (!stillPlaying) break
                            delay(30L)
                            waitedMs += 30L
                        }
                        delay(120L)
                    }
                    audioCoordinator.applySleepFadeMultiplier(1f)
                }
            }
        }
    }

    fun onCleared() {
        scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { dispatchFinalizedOutcome(it) }
        motifAnalysisJob?.cancel()
        motifAnalysisJob = null
        verseAlignJob?.cancel()
        verseAlignJob = null
        val activeCtrl = controller
        val activeId = _playbackState.value.activeTrack?.id
        val finalPos = if (activeCtrl != null && activeId != null && activeCtrl.currentMediaItem?.mediaId == activeId) {
            activeCtrl.currentPosition.coerceAtLeast(0L)
        } else {
            null
        }
        schedulePersistPlaybackSession(overridePositionMs = finalPos)
        isCleared = true
        crossfadeStageJob?.cancel()
        crossfadeStageJob = null
        crossfadeStagedTargetKey = null
        clearPendingRepeatReshuffle()
        audioCoordinator.cancelActiveCrossfade()
        audioCoordinator.stageCrossfadeNext(null, null, false)
        audioCoordinator.clearQueueCallbacks()
        audioCoordinator.clearEndedTransitionSuppression()
        speculativePrefetchJob?.cancel()
        speculativePrefetchJob = null
        orchestrator.onCleared()
        autoplayJob?.cancel()
        autoplayJob = null
        autoplayPrefetchJob?.cancel()
        autoplayPrefetchJob = null
        lyricsJob?.cancel()
        lyricsJob = null
        canvasJob?.cancel()
        canvasJob = null
        replayGainJob?.cancel()
        replayGainJob = null
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        audioCoordinator.applySleepFadeMultiplier(1f)
        controllerFuture?.let { future ->
            runCatching { MediaController.releaseFuture(future) }
        } ?: runCatching { controller?.release() }
        controllerFuture = null
        controller = null
    }

    companion object {
        private const val MAX_RECOVERY_ATTEMPTS = 2
        private const val PREF_KEY_PREFERRED_LYRICS_PROVIDER = "preferred_lyrics_provider_id"
        private val ITAG_REGEX = Regex("[?&]itag=(\\d+)")
    }
}
