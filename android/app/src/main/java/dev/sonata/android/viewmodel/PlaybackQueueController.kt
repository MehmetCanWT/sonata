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
import dev.sonata.android.PlaybackAudioBridge
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.PlaybackQueueBridge
import dev.sonata.android.PlaybackService
import dev.sonata.android.SonataViewModel
import dev.sonata.android.clampCrossfadeSeconds
import dev.sonata.android.data.AudioPipelineBus
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.CanvasMedia
import dev.sonata.android.data.CanvasResolver
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.isAllowedInPersonalMode
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataEngineGateway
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
import dev.sonata.android.playback.CrossfadePolicy
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.PlaybackGenerationCounter
import dev.sonata.android.playback.PlaybackQueueShuffler
import dev.sonata.android.playback.PlaybackSessionStore
import dev.sonata.android.playback.RecoveryBudget
import dev.sonata.android.playback.RestoredPlaybackSession
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.StreamSwapPlayer
import dev.sonata.android.playback.performAtomicStreamSwap
import dev.sonata.android.playback.sanitizeRepeatMode
import dev.sonata.android.ui.i18n.SonataStrings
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
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class PlaybackQueueController(
    private val application: Application,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val preferences: SonataPreferences,
    private val prefs: SharedPreferences,
    private val downloadManager: SonataDownloadManager,
    private val scrobbleAndStatsTracker: ScrobbleAndStatsTracker,
    private val engineProvider: suspend () -> SonataEngineGateway?,
    private val engineUnavailableMessage: () -> String,
    private val stringsProvider: () -> SonataStrings,
    private val statusEmitter: (String) -> Unit,
    private val signedInProvider: () -> Boolean,
    private val serversProvider: () -> List<AndroidServerProfile>,
    private val downloadsProvider: () -> List<DownloadedTrackRecord>,
    private val collectionBrowseIdProvider: () -> String?,
    private val collectionTracksProvider: () -> List<AndroidTrack>,
    private val shelvesProvider: () -> List<AndroidHomeShelf>,
    private val likedTrackIdsProvider: () -> Set<String>,
    private val dislikedTrackIdsProvider: () -> Set<String>,
    private val dislikedTracksProvider: () -> List<AndroidTrack>,
    private val lastPlayedProvider: () -> List<AndroidTrack>,
    private val trackCollectionContextMap: ConcurrentHashMap<String, String>,
    private val resolveLocalContentUri: (String) -> String?,
    private val resolveLocalInitialBadge: (String) -> String,
    private val resolveYtmVideoIdForTrack: suspend (SonataEngineGateway, AndroidTrack) -> String?,
    private val onRecordLastPlayed: (AndroidTrack) -> Unit,
    private val onMergeYtmHistory: (List<AndroidTrack>) -> Unit,
    private val onRateLimitError: (Throwable) -> Unit,
    private val autoDataProviderProvider: () -> LiveAutoDataProvider,
    private val onPlayAutoMediaId: (String) -> Unit,
    private val isRemoteConnectActive: () -> Boolean,
    private val isRemotePlaying: () -> Boolean,
    private val remotePeerNameProvider: () -> String,
    private val onRemoteTransferQueue: suspend (List<AndroidTrack>, Int) -> Unit,
    private val onRemoteNext: suspend () -> Unit,
    private val onRemotePrev: suspend () -> Unit,
    private val onRemoteTogglePlayPause: suspend (Boolean) -> Unit,
    private val onRemoteSeekTo: suspend (Long) -> Unit,
    private val onRemotePause: suspend () -> Unit,
    private val onMarkPendingRemoteTransfer: (String) -> Unit,
    private val onSyncRemoteQueueIfConnected: (List<AndroidTrack>, Int, Boolean) -> Unit,
    private val onNotifyDiscordSeek: () -> Unit,
    private val onDispatchScrobbleNowPlaying: (AndroidTrack) -> Unit,
    private val onDispatchScrobbleSubmit: (AndroidTrack, ULong) -> Unit,
    private val onDispatchRecordListeningStat: (AndroidTrack, String, ULong, ULong?) -> Unit,
    private val videoModeEnabledProvider: () -> Boolean,
    private val videoCandidateNullProvider: () -> Boolean,
    private val onClearVideoState: () -> Unit,
    private val onClearVideoCandidateOnPersonalOnly: () -> Unit,
    private val onProbeMusicVideoForTrack: (AndroidTrack, Long) -> Unit,
    private val onStartDirectVideoMode: (AndroidTrack, Long, () -> Unit) -> Unit = { _, _, onFallback -> onFallback() },
    private val onToggleLikeTrack: (String) -> Unit = {},
    private val onExtensionVerificationRequired: (String, String, AndroidTrack) -> Unit = { _, _, _ -> },
    private val onAutoDownloadFlacTrack: (AndroidTrack) -> Unit = {},
    private val activeProviderKeyProvider: () -> String = { "ytm" },
) {
    internal val _playbackState = MutableStateFlow(PlaybackUiState())
    val playbackState: StateFlow<PlaybackUiState> = _playbackState.asStateFlow()

    internal val _lyricsState = MutableStateFlow(LyricsUiState())
    val lyricsState: StateFlow<LyricsUiState> = _lyricsState.asStateFlow()

    val playbackClock = PlaybackClockState()

    internal val _currentCanvas = MutableStateFlow<CanvasMedia?>(null)
    val currentCanvas: StateFlow<CanvasMedia?> = _currentCanvas.asStateFlow()

    internal val _sleepTimerRemainingMinutes = MutableStateFlow<Int?>(null)
    val sleepTimerRemainingMinutes: StateFlow<Int?> = _sleepTimerRemainingMinutes.asStateFlow()

    private val _activeLyricsSource = MutableStateFlow("")
    val activeLyricsSource: StateFlow<String> = _activeLyricsSource.asStateFlow()

    internal val playbackGeneration = PlaybackGenerationCounter()
    private val recoveryBudget = RecoveryBudget(MAX_RECOVERY_ATTEMPTS)
    @Volatile private var lastHandledEndedGeneration: Long = 0L

    internal var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    @Volatile private var isCleared: Boolean = false

    internal val streamCache = TimedBoundedCache<String, AndroidResolvedStream>(
        maxEntries = MAX_STREAM_CACHE_ENTRIES,
        ttlMs = STREAM_CACHE_TTL_MS,
    )
    private val inFlightStreamResolutions = ConcurrentHashMap<String, CompletableDeferred<AndroidResolvedStream?>>()
    private val upgradedStreamQualityByTrackId = ConcurrentHashMap<String, String>()
    @Volatile private var currentOutgoingResolvedStream: Pair<String, AndroidResolvedStream>? = null
    internal val baseStreamBadges = ConcurrentHashMap<String, String>()
    internal val activeCacheKeysByTrackId = ConcurrentHashMap<String, String>()

    internal var playJob: Job? = null
    internal var upgradeJob: Job? = null
    internal var lyricsJob: Job? = null
    internal var canvasJob: Job? = null
    internal var replayGainJob: Job? = null
    internal var sleepTimerJob: Job? = null
    internal var speculativePrefetchJob: Job? = null
    internal var crossfadeStageJob: Job? = null
    private var recoveryJob: Job? = null
    internal var autoplayJob: Job? = null
    internal var autoplayPrefetchJob: Job? = null

    private var lyricsFetchedForTrackId: String? = null
    @Volatile internal var activeQueuePlaylistId: String? = null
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

    fun getCachedStream(trackId: String): AndroidResolvedStream? = streamCache.get(trackId)

    fun putCachedStream(trackId: String, stream: AndroidResolvedStream) {
        streamCache.put(trackId, stream)
    }

    fun removeCachedStream(trackId: String): AndroidResolvedStream? {
        upgradedStreamQualityByTrackId.remove(trackId)
        return streamCache.remove(trackId)
    }

    fun clearStreamCache() {
        upgradedStreamQualityByTrackId.clear()
        streamCache.clear()
    }

    fun clearSelfHostedStreamCaches() {
        streamCache.removeKeysIf { isSelfHostedId(it) }
    }

    fun clearServerStreamCaches(serverId: String) {
        streamCache.removeKeysIf { it.contains(":$serverId:") || it.startsWith("smb:$serverId:") }
    }

    fun removeActiveCacheKey(trackId: String): String? = activeCacheKeysByTrackId.remove(trackId)

    fun setBaseStreamBadge(trackId: String, badge: String) {
        putBounded(baseStreamBadges, trackId, badge, MAX_BASE_STREAM_BADGE_ENTRIES)
    }

    fun updateStreamBadge(badge: String) {
        _playbackState.update { it.copy(streamBadge = badge) }
    }

    fun clearUpgradingQualityFlag() {
        _playbackState.update { it.copy(isUpgradingQuality = false) }
    }

    fun clearLyricsFetchedMarker() {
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

    fun ensureFallbackActiveTrackFromHome(firstTracks: List<AndroidTrack>) {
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

    fun scheduleWarmupAndPrefetchFromHome(displayShelves: List<AndroidHomeShelf>) {
        val fromTracks = displayShelves.flatMap { it.tracks }
        val fromCards = displayShelves.flatMap { it.cards }.mapNotNull { it.track }
        val candidates = (fromTracks + fromCards).distinctBy { it.id }.take(2)
        val warmList = (listOfNotNull(_playbackState.value.activeTrack) + candidates)
            .distinctBy { it.id }
            .take(2)
        scheduleDeferredCipherWarmupAndPrefetch(warmList)
    }

    fun syncPreferences(prefsState: SonataSettingsState, previous: SonataSettingsState?) {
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
        scope.launch(mainDispatcher) {
            runCatching {
                val ctrl = controller ?: return@runCatching
                if (ctrl.repeatMode != prefsState.repeatMode) {
                    ctrl.repeatMode = prefsState.repeatMode
                }
            }
        }
        if (!prefsState.animatedArtwork) {
            canvasJob?.cancel()
            _currentCanvas.value = null
        } else if (_currentCanvas.value == null) {
            _playbackState.value.activeTrack?.let { resolveCanvasForTrack(it) }
        }
        val qualityTierChanged = previous == null || previous.audioQuality != prefsState.audioQuality
        val qualityPrefChanged = previous != null && (
            previous.audioQuality != prefsState.audioQuality ||
                previous.preferHighQuality != prefsState.preferHighQuality ||
                previous.jioSaavnEnabled != prefsState.jioSaavnEnabled
            )
        if (qualityPrefChanged) {
            upgradeJob?.cancel()
            clearStreamCache()
            cancelPrefetch()
        }
        if (qualityTierChanged || qualityPrefChanged) {
            val targetTier = prefsState.audioQuality.toAndroidAudioQualityTier()
            scope.launch(ioDispatcher) {
                if (qualityTierChanged) {
                    runSuspendCatching { engineProvider()?.setAudioQuality(targetTier) }
                }
                if (qualityPrefChanged) {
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
        if (previous == null ||
            previous.playbackSpeed != prefsState.playbackSpeed ||
            previous.skipSilenceEnabled != prefsState.skipSilenceEnabled ||
            previous.eqEnabled != prefsState.eqEnabled ||
            previous.eqBandsDb != prefsState.eqBandsDb ||
            previous.eqStateJson != prefsState.eqStateJson ||
            previous.normalizationMode != prefsState.normalizationMode ||
            previous.gaplessEnabled != prefsState.gaplessEnabled ||
            previous.crossfadeEnabled != prefsState.crossfadeEnabled ||
            previous.crossfadeSeconds != prefsState.crossfadeSeconds ||
            previous.automixEnabled != prefsState.automixEnabled ||
            previous.stopMusicOnClose != prefsState.stopMusicOnClose
        ) {
            applyAudioSettings(prefsState)
            if (previous == null ||
                previous.crossfadeEnabled != prefsState.crossfadeEnabled ||
                previous.crossfadeSeconds != prefsState.crossfadeSeconds ||
                previous.automixEnabled != prefsState.automixEnabled
            ) {
                stageCrossfadeNextIfEligible()
            }
            if (previous != null &&
                previous.normalizationMode != prefsState.normalizationMode &&
                (prefsState.normalizationMode == NormalizationMode.REPLAYGAIN_TRACK ||
                    prefsState.normalizationMode == NormalizationMode.REPLAYGAIN_ALBUM)
            ) {
                _playbackState.value.activeTrack?.let { active ->
                    val offlineUri = downloadManager.localUriFor(active.id) ?: resolveLocalContentUri(active.id)
                    if (offlineUri != null) {
                        resolveReplayGainForOfflineUri(active, offlineUri, playbackGeneration.current)
                    }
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

    fun applyAudioSettings(state: SonataSettingsState) {
        PlaybackAudioBridge.applyPlaybackSpeed(state.playbackSpeed)
        PlaybackAudioBridge.applySkipSilence(state.skipSilenceEnabled)
        PlaybackAudioBridge.applyUsbBitPerfect(state.usbBitPerfectEnabled)
        PlaybackAudioBridge.applyEqualizer(state.toEqualizerState())
        PlaybackAudioBridge.applyNormalizationMode(state.normalizationMode)
        PlaybackAudioBridge.applyGapless(state.gaplessEnabled)
        val (effectiveCrossfade, effectiveSeconds) = effectiveTransitionConfig(state)
        PlaybackAudioBridge.applyCrossfade(effectiveCrossfade, effectiveSeconds)
        PlaybackAudioBridge.stopMusicOnClose = state.stopMusicOnClose
    }

    fun pauseLocalPlaybackForConnect() {
        playJob?.cancel()
        upgradeJob?.cancel()
        recoveryJob?.cancel()
        autoplayJob?.cancel()
        autoplayPrefetchJob?.cancel()
        speculativePrefetchJob?.cancel()
        replayGainJob?.cancel()
        cancelCrossfadeJobsAndAudio()
        runCatching { controller?.pause() }
    }

    fun cancelCrossfadeJobsAndAudio() {
        crossfadeStageJob?.cancel()
        crossfadeStageJob = null
        crossfadeStagedTargetKey = null
        clearPendingRepeatReshuffle()
        PlaybackAudioBridge.cancelActiveCrossfade()
        PlaybackAudioBridge.stageCrossfadeNext(null, null, false)
    }

    fun applyRemoteMirroredState(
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

    fun applyLocalRestoredState(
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

    fun updateShuffleAndQueueFromLibrary(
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

    fun onPersonalOnlyModeActivated() {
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
            playbackGeneration.next()
            playJob?.cancel()
            lyricsJob?.cancel()
            upgradeJob?.cancel()
            cancelCrossfadeJobsAndAudio()
            PlaybackAudioBridge.clearEndedTransitionSuppression()
            PlaybackAudioBridge.setVideoModePlayback(false)
            AudioPipelineBus.reset()
            scope.launch(mainDispatcher) {
                runCatching {
                    controller?.stop()
                    controller?.clearMediaItems()
                }
            }
        } else if (!keepActiveTrack) {
            playbackGeneration.next()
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

    fun handleAuthChangeDropGuestPlayback(isSignOut: Boolean) {
        upgradedStreamQualityByTrackId.clear()
        streamCache.clear()
        baseStreamBadges.clear()
        activeCacheKeysByTrackId.clear()
        cipherWarmupScheduled = false
        if (!isSignOut) {
            val guestActive = _playbackState.value.activeTrack
            val dropGuestTrack = guestActive != null && !isPersonalTrackId(guestActive.id)
            if (dropGuestTrack) {
                playbackGeneration.next()
                playJob?.cancel()
                lyricsJob?.cancel()
                canvasJob?.cancel()
                upgradeJob?.cancel()
                cancelCrossfadeJobsAndAudio()
                PlaybackAudioBridge.clearEndedTransitionSuppression()
                AudioPipelineBus.reset()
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

    fun isGenerationActive(generation: Long, trackId: String? = null): Boolean {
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

    fun resolveDisplayBadgeForTrack(trackId: String, initialBadge: String): String {
        val cleanInitial = stripServerLabelsFromBadge(initialBadge)
        val pipeline = AudioPipelineBus.info.value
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
            AudioPipelineBus.info.collect { pipeline ->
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
                lyricsUnavailable = target.lines.isEmpty(),
            )
        }
        schedulePersistPlaybackSession()
    }

    fun fetchLyricsInBackground(
        track: AndroidTrack,
        generation: Long = playbackGeneration.current,
    ) {
        lyricsJob?.cancel()
        lyricsFetchedForTrackId = track.id
        lyricsJob = scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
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
                        lyricsProviders = if (sameTrack) it.lyricsProviders else emptyList(),
                        activeLyricsProviderId = if (sameTrack) it.activeLyricsProviderId else null,
                    )
                } else {
                    it
                }
            }
            val s = stringsProvider()
            val rawCandidates = fetchAllLyricsCandidates(engine, track, s)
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
                        lyricsProviders = providers,
                        activeLyricsProviderId = selected?.providerId,
                        isLoadingLyricsProviders = false,
                    )
                }
                pendingRestoredResumePosition = null
                schedulePersistPlaybackSession()
            }
        }
    }

    private suspend fun fetchAllLyricsCandidates(
        engine: SonataEngineGateway,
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
        engine: SonataEngineGateway,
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
            val engine = engineProvider() ?: return@launch
            val resolved = runSuspendCatching {
                CanvasResolver.resolve(
                    videoId = trackId,
                    title = track.title,
                    artist = track.artist,
                    album = track.album.ifBlank { null },
                    gateway = engine,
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

    fun ensureCanvasIfMissing(track: AndroidTrack, generation: Long) {
        if (preferences.state.value.animatedArtwork && _currentCanvas.value == null) {
            resolveCanvasForTrack(track, generation)
        }
    }

    private fun registerQueueBridge() {
        PlaybackAudioBridge.registerAutoDataProvider(autoDataProviderProvider())
        PlaybackAudioBridge.registerAutoStringsProvider {
            dev.sonata.android.ui.i18n.ecosystemStrings(preferences.state.value.appLanguage)
        }
        PlaybackQueueBridge.canSkipNext = { _playbackState.value.hasNext }
        PlaybackQueueBridge.canSkipPrevious = { _playbackState.value.hasPrevious(playbackClock.positionMs) }
        PlaybackQueueBridge.currentRepeatMode = { _playbackState.value.repeatMode }
        PlaybackQueueBridge.isSleepAtEndOfTrack = { sleepAtEndOfTrack }
        PlaybackQueueBridge.onRepeatModeChangedExternally = { mode ->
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
        }
        PlaybackQueueBridge.shouldAutoAdvanceOnEnd = {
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
        }
        PlaybackQueueBridge.onSkipNext = { scope.launch { nextTrack() } }
        PlaybackQueueBridge.onSkipPrevious = { scope.launch { prevTrack() } }
        PlaybackQueueBridge.onTogglePlayPause = { scope.launch { togglePlayPause() } }
        PlaybackQueueBridge.onPlayFromEmpty = { scope.launch { togglePlayPause() } }
        PlaybackQueueBridge.onPlayMediaId = { mediaId -> onPlayAutoMediaId(mediaId) }
        PlaybackQueueBridge.onTrackEnded = {
            val gen = playbackGeneration.current
            scope.launch { onTrackEnded(gen) }
        }
        PlaybackQueueBridge.onCrossfadeCommitted = { trackId -> handleCrossfadeCommitted(trackId) }
        PlaybackQueueBridge.onExternalSeek = { positionMs ->
            if (!isRemoteConnectActive()) {
                playbackClock.onSeek(positionMs.coerceAtLeast(0L))
                onNotifyDiscordSeek()
            }
        }
        PlaybackQueueBridge.onFlushPlaybackSession = { trackId, positionMs ->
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
        }
        PlaybackQueueBridge.onWidgetTrackAction = { action, trackId ->
            scope.launch(mainDispatcher) {
                if (_playbackState.value.activeTrack?.id != trackId) return@launch
                when (action) {
                    WidgetControl.LIKE -> onToggleLikeTrack(trackId)
                    WidgetControl.SHUFFLE -> toggleShuffle()
                    WidgetControl.REPEAT -> toggleRepeatMode()
                    else -> Unit
                }
            }
        }
        PlaybackQueueBridge.onSetCurrentTrackLiked = { desiredLiked ->
            scope.launch(mainDispatcher) {
                val active = _playbackState.value.activeTrack ?: return@launch
                val currentlyLiked = active.id in likedTrackIdsProvider() || active.liked
                if (currentlyLiked != desiredLiked) {
                    onToggleLikeTrack(active.id)
                }
            }
        }
    }

    private fun scheduleDeferredCipherWarmupAndPrefetch(candidates: List<AndroidTrack>) {
        speculativePrefetchJob?.cancel()
        speculativePrefetchJob = scope.launch(prefetchDispatcher) {
            val engine = engineProvider() ?: return@launch
            val ytmActiveAndSignedIn = signedInProvider() &&
                runCatching {
                    engine.getActiveProviderState().activeProvider == uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC
                }.getOrDefault(false)
            if (!cipherWarmupScheduled && ytmActiveAndSignedIn) {
                cipherWarmupScheduled = true
                delay(300L)
                runSuspendCatching { engine.warmCipherSolver() }
            }
            delay(1_800L)
            resolvePrefetchList(engine, candidates.distinctBy { it.id }.take(2))
        }
    }

    fun connectMediaController() {
        if (isCleared) return
        val token = SessionToken(application, ComponentName(application, PlaybackService::class.java))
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
                PlaybackAudioBridge.clearEndedTransitionSuppression()
                _playbackState.update { it.copy(isPlaying = false, isBuffering = false) }
                statusEmitter(stringsProvider().offlinePlaybackError(error.message.orEmpty()))
                return
            }
            val attempt = recoveryBudget.consumeAttempt(generation)
            if (attempt == null) {
                PlaybackAudioBridge.clearEndedTransitionSuppression()
                _playbackState.update { it.copy(isPlaying = false, isBuffering = false) }
                statusEmitter(stringsProvider().playbackStoppedStatus(error.message.orEmpty()))
                return
            }
            val resumePositionMs = ctrl.currentPosition.coerceAtLeast(0L)
            val resumePlayIntent = ctrl.isPlaying || ctrl.playWhenReady || _playbackState.value.isPlaying
            val oldBadge = _playbackState.value.streamBadge
            val rawCacheKey = activeCacheKeysByTrackId.remove(active.id)
            Log.w(
                "SonataStream",
                "Recovering track=${active.id} gen=$generation attempt=$attempt posMs=$resumePositionMs cause=${error.errorCodeName}",
            )
            recoveryJob?.cancel()
            upgradeJob?.cancel()
            recoveryJob = scope.launch(ioDispatcher) {
                val engine = engineProvider() ?: run {
                    if (isGenerationActive(generation, active.id)) {
                        _playbackState.update { it.copy(isBuffering = false) }
                        statusEmitter(engineUnavailableMessage())
                    }
                    return@launch
                }
                upgradedStreamQualityByTrackId.remove(active.id)
                streamCache.remove(active.id)
                if (rawCacheKey != null) PlaybackService.evictCacheKey(rawCacheKey)
                if (oldBadge.isNotBlank()) PlaybackService.evictCacheKey("${active.id}:$oldBadge")
                if (isGenerationActive(generation, active.id)) {
                    _playbackState.update { it.copy(isBuffering = true) }
                    statusEmitter(stringsProvider().recoveringStreamStatus)
                }
                val recoveryResult = if (active.id.startsWith("smb:")) {
                    val parsedSmb = SmbClient.parseTrackId(active.id)
                    if (parsedSmb == null) {
                        Result.failure(IllegalArgumentException("Invalid SMB track ID"))
                    } else {
                        serversProvider().firstOrNull { it.id == parsedSmb.first }?.let { SmbProfileRegistry.put(it) }
                        Result.success(
                            AndroidResolvedStream(
                                url = SmbClient.buildStreamUri(parsedSmb.first, parsedSmb.second),
                                badge = SmbClient.initialBadgeForTrack(parsedSmb.first, parsedSmb.second),
                                headers = emptyList(),
                            ),
                        )
                    }
                } else {
                    runSuspendCatching { engine.resolveRecovery(active) }
                }
                recoveryResult
                    .onSuccess { recovered ->
                        if (!isActive || !isGenerationActive(generation, active.id)) return@onSuccess
                        val swap = withContext(mainDispatcher) {
                            runCatching {
                                performAtomicStreamSwap(
                                    player = controllerSwapAdapter(ctrl),
                                    track = active,
                                    stream = recovered,
                                    overridePositionMs = resumePositionMs,
                                    overridePlayIntent = resumePlayIntent,
                                    isStillCurrent = { isActive && isGenerationActive(generation, active.id) },
                                    onCommitted = { _, _ ->
                                        putCachedStream(active.id, recovered)
                                        setBaseStreamBadge(active.id, recovered.badge)
                                        val displayBadge = resolveDisplayBadgeForTrack(active.id, recovered.badge)
                                        _playbackState.update { it.copy(streamBadge = displayBadge) }
                                        statusEmitter(stringsProvider().playingTrackStatus(active.title))
                                    },
                                )
                            }.onFailure { swapErr ->
                                Log.w("SonataStream", "Recovery swap failed: ${swapErr.message}")
                            }.getOrNull()
                        }
                        if (swap?.applied == true) {
                            val finalBadge = _playbackState.value.takeIf { it.activeTrack?.id == active.id }?.streamBadge
                                ?: recovered.badge
                            saveActiveTrackToPrefs(active, finalBadge)
                        }
                    }
                    .onFailure { recErr ->
                        if (!isActive || !isGenerationActive(generation, active.id)) return@onFailure
                        PlaybackAudioBridge.clearEndedTransitionSuppression()
                        Log.w("SonataStream", "Stream recovery failed: ${recErr.message}")
                        _playbackState.update { it.copy(isPlaying = false, isBuffering = false) }
                        statusEmitter(stringsProvider().playbackErrorStatus(recErr.message.orEmpty()))
                    }
            }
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
                            playbackClock.sync(
                                positionMs = ctrl.currentPosition.coerceAtLeast(0L),
                                durationMs = ctrl.duration.coerceAtLeast(0L),
                            )
                            PlaybackAudioBridge.refreshDynamicNormalizationGainDb()
                            val gen = playbackGeneration.current
                            scrobbleAndStatsTracker.consumeNowPlaying(gen)?.let { startedTrack ->
                                onDispatchScrobbleNowPlaying(startedTrack)
                            }
                            val outcome = scrobbleAndStatsTracker.advance(gen, deltaMs)
                            val scrobbleTs = outcome.scrobbleTriggerTimestampUnix
                            val playedSecs = outcome.statsPlayedSecs
                            val triggeredTrack = outcome.track
                            if (triggeredTrack != null && scrobbleTs != null) {
                                onDispatchScrobbleSubmit(triggeredTrack, scrobbleTs.toULong())
                            }
                            if (triggeredTrack != null && playedSecs != null) {
                                onDispatchRecordListeningStat(
                                    triggeredTrack,
                                    outcome.sourceTag,
                                    playedSecs.toULong(),
                                    scrobbleTs?.toULong(),
                                )
                            }
                            maybePersistPositionTick(activeId, ctrl.currentPosition.coerceAtLeast(0L), nowMs)
                        }
                        delay(200L)
                    }
                }
        }
    }

    fun prefetchStreams(
        tracks: List<AndroidTrack>,
        delayMs: Long = 1_500L,
        cancelPrevious: Boolean = true,
        expectedGeneration: Long? = null,
    ) {
        val candidates = tracks.distinctBy { it.id }.take(2)
        if (candidates.isEmpty()) return
        if (cancelPrevious) speculativePrefetchJob?.cancel()
        val job = scope.launch(prefetchDispatcher) {
            if (delayMs > 0L) delay(delayMs)
            if (expectedGeneration != null && !playbackGeneration.isCurrent(expectedGeneration)) return@launch
            val engine = engineProvider() ?: return@launch
            resolvePrefetchList(engine, candidates, expectedGeneration)
        }
        if (cancelPrevious) speculativePrefetchJob = job
    }

    fun cancelPrefetch() {
        speculativePrefetchJob?.cancel()
    }

    private suspend fun resolveOrAwaitTrackStream(
        engine: SonataEngineGateway,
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
                    val js = engine.resolveJiosaavnById(track.id) ?: error("JioSaavn stream unavailable")
                    AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                }.getOrNull()
            } else {
                val res = runSuspendCatching { engine.resolveStream(track) }
                res.onFailure { err ->
                    Log.w("SonataExtPlay", "resolveStream failed id=${track.id}: ${err.message}", err)
                    val msg = err.message.orEmpty().lowercase()
                    if (msg.contains("verify_required") || msg.contains("verification_required") || msg.contains("verification required")) {
                        val pendingRaw = runSuspendCatching { engine.extensionsPendingVerificationJson(null) }.getOrNull()
                        val pendingObj = pendingRaw?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                        val extId = pendingObj?.optString("extensionId").orEmpty()
                        val authUrl = pendingObj?.optString("authUrl").orEmpty()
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
        engine: SonataEngineGateway,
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
        engine: SonataEngineGateway,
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
                val cacheKey = "${track.id}:${bestStream.badge}"
                dev.sonata.android.playback.MediaPipelineStore.prewarmStreamCache(
                    context = application,
                    url = bestStream.url,
                    cacheKey = cacheKey,
                    headers = headersMap,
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
            trackCollectionContextMap.remove(track.id)
            return null
        }
        return trackCollectionContextMap[track.id]
    }

    private fun reportTrackPlaybackToYtm(track: AndroidTrack, playlistId: String?) {
        val currentSettings = preferences.state.value
        if (currentSettings.personalOnlyMode || track.id.isBlank()) return
        val activeProvider = activeProviderKeyProvider()
        if (activeProvider == "deezer" && isDeezerTrackId(track.id)) {
            scope.launch(ioDispatcher) {
                val engine = engineProvider() ?: return@launch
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
            val engine = engineProvider() ?: return@launch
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
        playJob?.cancel()
        upgradeJob?.cancel()
        recoveryJob?.cancel()
        autoplayJob?.cancel()
        autoplayPrefetchJob?.cancel()
        speculativePrefetchJob?.cancel()
        lyricsJob?.cancel()
        canvasJob?.cancel()
        replayGainJob?.cancel()
        cancelCrossfadeJobsAndAudio()
        val generation = playbackGeneration.next()
        scrobbleAndStatsTracker.onTrackStarted(
            generation = generation,
            track = track,
            sourceTag = ScrobbleAndStatsTracker.inferSourceTag(track.id),
            startedAtUnixSecs = System.currentTimeMillis() / 1000L,
        )
        if (videoModeEnabledProvider()) {
            PlaybackAudioBridge.setVideoModePlayback(false)
            val (enabled, secs) = effectiveTransitionConfig(preferences.state.value)
            PlaybackAudioBridge.applyCrossfade(enabled, secs)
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
        playJob = scope.launch(ioDispatcher) {
            onRecordLastPlayed(track)
            val playbackPlaylistId = resolvePlaybackPlaylistId(track, scopedQueueList)
            if (isNewExplicitQueue) activeQueuePlaylistId = playbackPlaylistId
            if (!personalOnly) maybePrefetchEndlessAutoplay(updatedQueue, updatedIndex, generation)

            val localMediaUri = resolveLocalContentUri(track.id)
            val offlineUri = downloadManager.localUriFor(track.id) ?: localMediaUri
            if (offlineUri != null) {
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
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
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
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
                    val engine = engineProvider()
                    if (engine != null) {
                        launchBackgroundQualityUpgrade(
                            generation = generation,
                            engine = engine,
                            effectiveTrack = track,
                            currentStream = AndroidResolvedStream(url = offlineUri, badge = offlineBadge, headers = emptyList()),
                        )
                    }
                }
                return@launch
            }

            val engine = engineProvider() ?: run {
                if (isGenerationActive(generation, track.id)) {
                    _playbackState.update { it.copy(isBuffering = false, isPlaying = false) }
                    statusEmitter(engineUnavailableMessage())
                }
                return@launch
            }
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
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
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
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

            val (effectiveTrack, effectiveQueue, streamResult) = resolvePlayableStream(
                engine = engine,
                track = track,
                updatedQueue = updatedQueue,
                updatedIndex = updatedIndex,
                cachedStream = cachedStream,
                generation = generation,
            )
            if (!isActive || !isGenerationActive(generation, effectiveTrack.id)) return@launch

            streamResult
                .onSuccess { stream ->
                    if (!isActive || !isGenerationActive(generation, effectiveTrack.id)) return@onSuccess
                    currentOutgoingResolvedStream = effectiveTrack.id to stream
                    val itag = ITAG_REGEX.find(stream.url)?.groupValues?.getOrNull(1) ?: "unknown"
                    Log.i(
                        "SonataStream",
                        "Playing track='${effectiveTrack.title}' artist='${effectiveTrack.artist}' gen=$generation explicit=${effectiveTrack.isExplicit} itag=$itag badge='${stream.badge}'",
                    )
                    val swap = withContext(mainDispatcher) {
                        runCatching {
                            performAtomicStreamSwap(
                                player = controllerSwapAdapter(controller),
                                track = effectiveTrack,
                                stream = stream,
                                overridePositionMs = initialPositionMs.coerceAtLeast(0L),
                                overridePlayIntent = true,
                                isStillCurrent = { isActive && isGenerationActive(generation, effectiveTrack.id) },
                                onCommitted = { _, _ ->
                                    val cleanBadge = stripServerLabelsFromBadge(stream.badge)
                                    setBaseStreamBadge(effectiveTrack.id, cleanBadge)
                                    val displayBadge = resolveDisplayBadgeForTrack(effectiveTrack.id, cleanBadge)
                                    _playbackState.update { it.copy(streamBadge = displayBadge) }
                                    statusEmitter(stringsProvider().playingTrackStatus(effectiveTrack.title))
                                },
                            )
                        }.onFailure { err ->
                            Log.w("SonataStream", "Controller setMediaItem failed: ${err.message}")
                        }.getOrNull()
                    }
                    if (swap?.applied != true) {
                        PlaybackAudioBridge.clearEndedTransitionSuppression()
                        return@onSuccess
                    }
                    val committedBadge = _playbackState.value.takeIf { it.activeTrack?.id == effectiveTrack.id }?.streamBadge
                        ?: stream.badge
                    saveActiveTrackToPrefs(effectiveTrack, committedBadge)
                    schedulePersistPlaybackSession(overridePositionMs = initialPositionMs.coerceAtLeast(0L))
                    reportTrackPlaybackToYtm(effectiveTrack, playbackPlaylistId)
                    stageCrossfadeNextIfEligible()

                    val adjacent = selectPrecacheTracks(
                        queue = effectiveQueue,
                        currentIndex = updatedIndex,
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
                    if (!isPersonalTrackId(effectiveTrack.id)) {
                        launchBackgroundQualityUpgrade(generation, engine, effectiveTrack, stream)
                    }
                    maybeAutoDownloadPlayedFlac(effectiveTrack, committedBadge)
                }
                .onFailure { err ->
                    if (!isActive || !isGenerationActive(generation, effectiveTrack.id)) return@onFailure
                    PlaybackAudioBridge.clearEndedTransitionSuppression()
                    val s = stringsProvider()
                    _playbackState.update {
                        it.copy(isBuffering = false, isUpgradingQuality = false, streamBadge = s.streamBadgeError)
                    }
                    statusEmitter(s.playFailedStatus(err.message.orEmpty()))
                }
        }
    }

    private suspend fun resolvePlayableStream(
        engine: SonataEngineGateway,
        track: AndroidTrack,
        updatedQueue: List<AndroidTrack>,
        updatedIndex: Int,
        cachedStream: AndroidResolvedStream?,
        generation: Long,
    ): Triple<AndroidTrack, List<AndroidTrack>, Result<AndroidResolvedStream>> {
        if (track.id.startsWith("jiosaavn:")) {
            val resolved = if (cachedStream != null) {
                Result.success(cachedStream)
            } else {
                runSuspendCatching {
                    val js = engine.resolveJiosaavnById(track.id) ?: error("JioSaavn stream unavailable")
                    AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                }.onSuccess { putCachedStream(track.id, it) }
            }
            return Triple(track, updatedQueue, resolved)
        }
        if (track.id.startsWith("smb:")) {
            val parsed = SmbClient.parseTrackId(track.id)
            val resolved = if (parsed == null) {
                Result.failure(IllegalArgumentException("Invalid SMB track ID"))
            } else {
                val (srvId, relPath) = parsed
                serversProvider().firstOrNull { it.id == srvId }?.let { SmbProfileRegistry.put(it) }
                Result.success(
                    AndroidResolvedStream(
                        url = SmbClient.buildStreamUri(srvId, relPath),
                        badge = SmbClient.initialBadgeForTrack(srvId, relPath),
                        headers = emptyList(),
                    ),
                )
            }
            return Triple(track, updatedQueue, resolved)
        }
        if (isSelfHostedId(track.id)) {
            val resolved = if (cachedStream != null) {
                Result.success(cachedStream)
            } else {
                runSuspendCatching { engine.resolveStream(track) }.onSuccess { putCachedStream(track.id, it) }
            }
            return Triple(track, updatedQueue, resolved)
        }
        return coroutineScope {
            val baseStreamDeferred = async {
                if (cachedStream != null) {
                    Result.success(cachedStream)
                } else {
                    val res = runSuspendCatching { engine.resolveStream(track) }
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
                            val pendingRaw = runSuspendCatching { engine.extensionsPendingVerificationJson(extIdHint) }.getOrNull()
                            val pendingObj = pendingRaw?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
                            val extId = pendingObj?.optString("extensionId").orEmpty().ifBlank { extIdHint.orEmpty() }
                            val authUrl = pendingObj?.optString("authUrl").orEmpty()
                            if (extId.isNotBlank() && authUrl.isNotBlank()) {
                                onExtensionVerificationRequired(extId, authUrl, track)
                            }
                        }
                    }
                    res
                }
            }
            val explicitCounterpartDeferred = if (!track.isExplicit && !track.id.startsWith("ext:") && track.title.isNotBlank()) {
                async {
                    withTimeoutOrNull(1_200L) {
                        runSuspendCatching { engine.resolveExplicitCounterpart(track) }.getOrNull()
                    }
                }
            } else {
                null
            }
            val explicitMatch = explicitCounterpartDeferred?.await()?.takeIf { it.id != track.id }
            if (explicitMatch != null) {
                baseStreamDeferred.cancel()
                if (!isActive || !playbackGeneration.isCurrent(generation)) {
                    return@coroutineScope Triple(track, updatedQueue, Result.failure<AndroidResolvedStream>(IllegalStateException("Stale generation")))
                }
                Log.i(
                    "SonataStream",
                    "Preferring explicit track id=${explicitMatch.id} title='${explicitMatch.title}' over id=${track.id}",
                )
                val upgradedQueue = updatedQueue.toMutableList().apply {
                    if (updatedIndex in indices) set(updatedIndex, explicitMatch)
                }
                onRecordLastPlayed(explicitMatch)
                resolveCanvasForTrack(explicitMatch, generation)
                onProbeMusicVideoForTrack(explicitMatch, generation)
                _playbackState.update { state ->
                    if (isGenerationActive(generation, track.id)) {
                        state.copy(activeTrack = explicitMatch, queue = upgradedQueue)
                    } else state
                }
                schedulePersistPlaybackSession()
                val explicitCached = getCachedStream(explicitMatch.id)
                val explicitStream = if (explicitCached != null) {
                    Result.success(explicitCached)
                } else {
                    runSuspendCatching { engine.resolveStream(explicitMatch) }.onSuccess { putCachedStream(explicitMatch.id, it) }
                }
                Triple(explicitMatch, upgradedQueue, explicitStream)
            } else if (!isActive || !playbackGeneration.isCurrent(generation)) {
                baseStreamDeferred.cancel()
                Triple(track, updatedQueue, Result.failure<AndroidResolvedStream>(IllegalStateException("Stale generation")))
            } else {
                Triple(track, updatedQueue, baseStreamDeferred.await())
            }
        }
    }

    fun resolveReplayGainForTrack(
        track: AndroidTrack,
        generation: Long = playbackGeneration.current,
    ) {
        val offlineUri = downloadManager.localUriFor(track.id) ?: resolveLocalContentUri(track.id)
        if (offlineUri != null) resolveReplayGainForOfflineUri(track, offlineUri, generation)
    }

    fun resolveReplayGainForOfflineUri(
        track: AndroidTrack,
        uriString: String,
        generation: Long,
    ) {
        val mode = preferences.state.value.normalizationMode
        if (mode != NormalizationMode.REPLAYGAIN_TRACK && mode != NormalizationMode.REPLAYGAIN_ALBUM) return
        replayGainJob?.cancel()
        replayGainJob = scope.launch(ioDispatcher) {
            val filePath = resolveLocalFilePathForUri(uriString) ?: return@launch
            val engine = engineProvider() ?: return@launch
            val tags = engine.readReplayGainTags(filePath) ?: return@launch
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            PlaybackAudioBridge.applyTrackReplayGain(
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
    fun buildOfflineMediaItem(track: AndroidTrack, localUri: String): MediaItem {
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
                        track.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) }
                    }
                    .build(),
            )
            .build()
    }

    @OptIn(UnstableApi::class)
    fun buildMediaItem(track: AndroidTrack, stream: AndroidResolvedStream, publishCacheKey: Boolean = true): MediaItem {
        if (stream.headers.isNotEmpty()) {
            PlaybackAudioBridge.registerStreamHeaders(
                url = stream.url,
                headers = stream.headers.associate { it.name to it.value },
            )
        }
        val isSmbStream = stream.url.startsWith("${SmbClient.STREAM_SCHEME}://", ignoreCase = true)
        val uri = if (stream.url.contains("://")) Uri.parse(stream.url) else Uri.fromFile(File(stream.url))
        val cacheKey = "${track.id}:${stream.badge}"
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
                        track.thumbnailUrl?.let { setArtworkUri(Uri.parse(it)) }
                    }
                    .build(),
            )
            .build()
    }

    fun retryLosslessPlayback(engine: SonataEngineGateway) {
        if (preferences.state.value.audioQuality != AudioQualityTier.LOSSLESS) return
        val state = _playbackState.value
        val track = state.activeTrack ?: return
        if (!state.isPlaying || videoModeEnabledProvider()) return
        val stream = currentOutgoingResolvedStream?.takeIf { it.first == track.id }?.second
            ?: downloadsProvider().firstOrNull { it.videoId == track.id }?.let {
                AndroidResolvedStream(it.localUri, it.codec.orEmpty(), emptyList())
            } ?: return
        launchBackgroundQualityUpgrade(playbackGeneration.current, engine, track, stream)
    }

    fun launchBackgroundQualityUpgrade(
        generation: Long,
        engine: SonataEngineGateway,
        effectiveTrack: AndroidTrack,
        currentStream: AndroidResolvedStream,
    ) {
        if (videoModeEnabledProvider()) return
        val settings = preferences.state.value
        val qualitySig = qualityUpgradeSignature(settings)
        if (settings.personalOnlyMode || isPersonalTrackId(effectiveTrack.id)) return
        val qualityTier = settings.audioQuality
        if (!_playbackState.value.preferHighQuality || qualityTier == AudioQualityTier.LOW) return

        val lowerBadge = currentStream.badge.lowercase()
        if (isLosslessBadge(lowerBadge)) {
            upgradedStreamQualityByTrackId[effectiveTrack.id] = qualitySig
            return
        }

        upgradeJob?.cancel()
        _playbackState.update {
            if (isGenerationActive(generation, effectiveTrack.id)) it.copy(isUpgradingQuality = true) else it
        }
        upgradeJob = scope.launch(ioDispatcher) {
            try {
                val cachedLossless = getCachedStream(effectiveTrack.id)?.takeIf {
                    qualityTier == AudioQualityTier.LOSSLESS && it.url != currentStream.url &&
                        isLosslessBadge(it.badge)
                }
                val targetUpgrade = cachedLossless
                    ?: resolveQualityUpgradeForTrack(engine, effectiveTrack, currentStream, settings)
                Log.i(
                    "SonataStream",
                    "Hi-Fi upgrade check track=${effectiveTrack.id} title=\"${effectiveTrack.title}\" tier=$qualityTier from=\"${currentStream.badge}\" to=\"${targetUpgrade?.badge}\"",
                )
                if (targetUpgrade != null && isActive && isGenerationActive(generation, effectiveTrack.id)) {
                    val applied = withContext(mainDispatcher) {
                        if (!isActive || !isGenerationActive(generation, effectiveTrack.id)) return@withContext false
                        val service = PlaybackAudioBridge.activeService ?: return@withContext false
                        val position = runSuspendCatching {
                            val item = buildMediaItem(effectiveTrack, targetUpgrade, publishCacheKey = false)
                            service.upgradePlayingItem(item) {
                                isActive && isGenerationActive(generation, effectiveTrack.id) &&
                                    qualityUpgradeSignature(preferences.state.value) == qualitySig
                            }
                        }.onFailure { Log.w("SonataStream", "Audio upgrade unavailable", it) }
                            .getOrNull() ?: return@withContext false
                        currentOutgoingResolvedStream = effectiveTrack.id to targetUpgrade
                        putCachedStream(effectiveTrack.id, targetUpgrade)
                        putBounded(activeCacheKeysByTrackId, effectiveTrack.id, "${effectiveTrack.id}:${targetUpgrade.badge}", MAX_ACTIVE_CACHE_KEY_ENTRIES)
                        upgradedStreamQualityByTrackId[effectiveTrack.id] = qualitySig
                        setBaseStreamBadge(effectiveTrack.id, targetUpgrade.badge)
                        playbackClock.onSeek(position)
                        schedulePersistPlaybackSession(overridePositionMs = position)
                        val badge = resolveDisplayBadgeForTrack(effectiveTrack.id, targetUpgrade.badge)
                        _playbackState.update { it.copy(streamBadge = badge) }
                        true
                    }
                    if (applied && isActive && isGenerationActive(generation, effectiveTrack.id)) {
                        val finalBadge = _playbackState.value.takeIf { it.activeTrack?.id == effectiveTrack.id }?.streamBadge
                            ?: targetUpgrade.badge
                        saveActiveTrackToPrefs(effectiveTrack, finalBadge)
                        maybeAutoDownloadPlayedFlac(effectiveTrack, finalBadge)
                    }
                }
            } finally {
                if (isGenerationActive(generation, effectiveTrack.id)) {
                    _playbackState.update { it.copy(isUpgradingQuality = false) }
                }
            }
        }
    }

    private fun queuesSharePrefix(candidate: List<AndroidTrack>, existing: List<AndroidTrack>): Boolean {
        if (existing.isEmpty() || candidate.size < existing.size) return false
        for (i in existing.indices) {
            if (candidate[i].id != existing[i].id) return false
        }
        return true
    }

    fun selectDistinctArtistIds(tracks: List<AndroidTrack>, maxCount: Int): List<String> {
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

    fun buildPreferredArtists(): List<String> {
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
        // Apple Music Infinity-style sliding vibe window: anchor on current + most recent tracks.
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
        val engine = engineProvider() ?: return emptyList()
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
                PlaybackAudioBridge.clearEndedTransitionSuppression()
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
            sleepAtEndOfTrack = false
            _sleepTimerRemainingMinutes.value = null
            cancelCrossfadeJobsAndAudio()
            PlaybackAudioBridge.clearEndedTransitionSuppression()
            controller?.pause()
            playbackClock.onSeek(0L)
            _playbackState.update { it.copy(isPlaying = false) }
            statusEmitter(stringsProvider().sleepTimerPaused)
            return
        }
        val personalOnly = preferences.state.value.personalOnlyMode
        val state = _playbackState.value
        if (state.repeatMode == Player.REPEAT_MODE_ONE) {
            if (personalOnly && state.activeTrack != null && !isPersonalTrackId(state.activeTrack.id)) {
                PlaybackAudioBridge.clearEndedTransitionSuppression()
                playbackClock.onSeek(0L)
                _playbackState.update { it.copy(isPlaying = false) }
                return
            }
            PlaybackAudioBridge.clearEndedTransitionSuppression()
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
            cancelCrossfadeJobsAndAudio()
            PlaybackAudioBridge.clearEndedTransitionSuppression()
            playbackClock.onSeek(0L)
            _playbackState.update { it.copy(isPlaying = false) }
        }
    }

    @OptIn(UnstableApi::class)
    fun stageCrossfadeNextIfEligible() {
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
            PlaybackAudioBridge.stageCrossfadeNext(null, null, false)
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
            PlaybackAudioBridge.stageCrossfadeNext(nextTrack.id, placeholder, bypassed = true)
            return
        }

        val cachedTargetUrlHash = getCachedStream(nextTrack.id)?.url?.hashCode() ?: 0
        val readyKey = "$generation:${nextTrack.id}:${currentSettings.automixEnabled}:$cachedTargetUrlHash:ready"
        val alreadyStaged = PlaybackAudioBridge.currentStagedCrossfadeNext()
        if (crossfadeStagedTargetKey == readyKey &&
            alreadyStaged?.trackId == nextTrack.id &&
            !alreadyStaged.bypassed
        ) {
            return
        }
        if (alreadyStaged != null && alreadyStaged.trackId != nextTrack.id) {
            PlaybackAudioBridge.stageCrossfadeNext(null, null, false)
        }
        val resolvingKey = "$generation:${nextTrack.id}:${currentSettings.automixEnabled}:$cachedTargetUrlHash:resolving"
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
            val engine = engineProvider() ?: return@launch
            val resolved = resolveOrAwaitTrackStream(engine, targetTrack)
            if (resolved != null && isActive && playbackGeneration.isCurrent(generation)) {
                val resolvedReadyKey = "$generation:${targetTrack.id}:${settingsSnapshot.automixEnabled}:${resolved.url.hashCode()}:ready"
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
            PlaybackAudioBridge.stageCrossfadeNext(
                trackId = incomingTrack.id,
                mediaItem = incomingItem,
                bypassed = false,
                kind = "crossfade",
                outgoingTitle = outgoingTrack.title,
                incomingTitle = incomingTrack.title,
            )
            return
        }
        val engine = engineProvider() ?: return
        val outgoingLocalUri = downloadManager.localUriFor(outgoingTrack.id) ?: resolveLocalContentUri(outgoingTrack.id)
        val outgoingStream = if (outgoingLocalUri == null) {
            currentOutgoingResolvedStream?.takeIf { it.first == outgoingTrack.id }?.second
                ?: getCachedStream(outgoingTrack.id)
        } else {
            null
        }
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

        val plan = AndroidAutomixEngine(engine).planTransition(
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
            outgoingLocalUri = outgoingLocalUri?.let(Uri::parse),
            incomingLocalUri = incomingLocalUri?.let(Uri::parse),
            outgoingLocalPath = outgoingLocalUri,
            incomingLocalPath = incomingLocalUri,
            outgoingStreamUrl = outgoingStream?.url,
            incomingStreamUrl = incomingStream?.url,
            outgoingHeaders = outgoingStream?.headers?.associate { it.name to it.value }.orEmpty(),
            incomingHeaders = incomingStream?.headers?.associate { it.name to it.value }.orEmpty(),
        )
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
                PlaybackAudioBridge.stageCrossfadeNext(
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
                PlaybackAudioBridge.stageCrossfadeNext(incomingTrack.id, incomingItem, bypassed = true)
            }
            else -> {
                PlaybackAudioBridge.stageCrossfadeNext(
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

            playJob?.cancel()
            upgradeJob?.cancel()
            recoveryJob?.cancel()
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

            val generation = playbackGeneration.next()
            playedTrackIdsInCurrentQueue.add(committedTrack.id)
            scrobbleAndStatsTracker.onTrackStarted(
                generation = generation,
                track = committedTrack,
                sourceTag = ScrobbleAndStatsTracker.inferSourceTag(committedTrack.id),
                startedAtUnixSecs = System.currentTimeMillis() / 1000L,
            )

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
                val engine = engineProvider()
                if (engine != null && cachedStream != null && !isPersonalTrackId(committedTrack.id)) {
                    launchBackgroundQualityUpgrade(generation, engine, committedTrack, cachedStream)
                }
            }
            stageCrossfadeNextIfEligible()
        }
    }

    fun toggleRepeatMode() {
        val next = when (_playbackState.value.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        runCatching { controller?.repeatMode = next }
        _playbackState.update { it.copy(repeatMode = next) }
        preferences.update { it.copy(repeatMode = next) }
        stageCrossfadeNextIfEligible()
        val s = stringsProvider()
        statusEmitter(
            when (next) {
                Player.REPEAT_MODE_ALL -> s.repeatAll
                Player.REPEAT_MODE_ONE -> s.repeatOne
                else -> s.repeatOff
            },
        )
    }

    fun toggleShuffle() {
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

    fun toggleLyrics() {
        _lyricsState.update { it.copy(showLyrics = !it.showLyrics) }
    }

    fun hideLyricsOnTabSwitch() {
        _lyricsState.update { if (it.showLyrics) it.copy(showLyrics = false) else it }
    }

    fun setSleepTimer(minutes: Int?) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        PlaybackAudioBridge.applySleepFadeMultiplier(1f)
        if (minutes == null) {
            sleepAtEndOfTrack = false
            _sleepTimerRemainingMinutes.value = null
            PlaybackAudioBridge.syncSingleItemRepeatMode()
            stageCrossfadeNextIfEligible()
            return
        }
        if (minutes <= 0) {
            sleepAtEndOfTrack = true
            _sleepTimerRemainingMinutes.value = 0
            PlaybackAudioBridge.syncSingleItemRepeatMode()
            stageCrossfadeNextIfEligible()
            return
        }
        sleepAtEndOfTrack = false
        _sleepTimerRemainingMinutes.value = minutes
        PlaybackAudioBridge.syncSingleItemRepeatMode()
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
                            PlaybackAudioBridge.applySleepFadeMultiplier(vol)
                            delay(500L)
                        }
                    } else {
                        delay(60_000L)
                    }
                }
                if (isActive) {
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
                    PlaybackAudioBridge.applySleepFadeMultiplier(1f)
                }
            }
        }
    }

    fun onCleared() {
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
        PlaybackAudioBridge.cancelActiveCrossfade()
        PlaybackAudioBridge.stageCrossfadeNext(null, null, false)
        PlaybackQueueBridge.reset()
        PlaybackAudioBridge.clearEndedTransitionSuppression()
        speculativePrefetchJob?.cancel()
        speculativePrefetchJob = null
        playJob?.cancel()
        playJob = null
        upgradeJob?.cancel()
        upgradeJob = null
        recoveryJob?.cancel()
        recoveryJob = null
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
        PlaybackAudioBridge.applySleepFadeMultiplier(1f)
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
