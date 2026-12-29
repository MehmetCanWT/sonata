/*
 * Domain controller owning PlaybackUiState, LyricsUiState, MediaController lifecycle,
 * playback generation/recovery/atomic-swap contracts, crossfade/automix staging,
 * lyrics & canvas resolution, sleep timer, and position polling.
 */
package dev.sonata.android.viewmodel

import dev.sonata.android.widget.WidgetControl
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import dev.sonata.android.clampCrossfadeSeconds
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.formatMeasuredAudioBadge
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.mergeStreamBadgeWithMeasurement
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.PlaybackSessionStore
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.playback.StreamSwapPlayer
import dev.sonata.android.playback.sanitizeRepeatMode
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricsProviderResult
import uniffi.sonata_android.AndroidLyricsSyncKind
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack

internal fun PlaybackQueueController.effectiveTransitionConfig(state: SonataSettingsState): Pair<Boolean, Int> {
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

internal fun PlaybackQueueController.observeAudioPipelineTelemetry() {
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

internal fun PlaybackQueueController.schedulePersistPlaybackSession(overridePositionMs: Long? = null) {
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

internal fun PlaybackQueueController.maybePersistPositionTick(activeId: String, positionMs: Long, nowElapsedMs: Long) {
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

    @OptIn(UnstableApi::class)
internal fun PlaybackQueueController.controllerSwapAdapter(ctrl: MediaController?): StreamSwapPlayer? {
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

internal fun PlaybackQueueController.applySelectedLyricsProvider(target: LyricsProviderResult) {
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
    }

internal suspend fun PlaybackQueueController.fetchAllLyricsCandidates(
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

internal suspend fun PlaybackQueueController.fetchEngineMultiOrSingleLyrics(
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

internal fun PlaybackQueueController.resolveLyricsSourceBadge(lines: List<AndroidLyricLine>, strings: SonataStrings): String {
        val isSynced = hasSyncedTimestamps(lines)
        return when {
            isSynced && lines.any { it.words.isNotEmpty() } -> strings.wordSynced
            isSynced -> strings.syncedLabel
            lines.isNotEmpty() -> strings.lyrics
            else -> strings.unavailableLabel
        }
    }

internal fun PlaybackQueueController.registerQueueBridge() {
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
                    playbackClock.onSeek(positionMs.coerceAtLeast(0L))
                    onNotifyDiscordSeek()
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

internal fun PlaybackQueueController.scheduleDeferredCipherWarmupAndPrefetch(candidates: List<AndroidTrack>) {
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
                runSuspendCatching { catalogAuth.warmCipherSolver() }
            }
            delay(1_800L)
            val media = mediaProvider() ?: return@launch
            resolvePrefetchList(media, candidates.distinctBy { it.id }.take(2))
        }
    }

internal fun PlaybackQueueController.createPlayerListener(ctrl: MediaController): Player.Listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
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
                        triggerBackgroundClapAnalysis(trackWithDuration, playbackGeneration.current)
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
