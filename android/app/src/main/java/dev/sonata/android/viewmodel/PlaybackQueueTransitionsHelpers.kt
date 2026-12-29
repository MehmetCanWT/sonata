/*
 * Domain controller owning PlaybackUiState, LyricsUiState, MediaController lifecycle,
 * playback generation/recovery/atomic-swap contracts, crossfade/automix staging,
 * lyrics & canvas resolution, sleep timer, and position polling.
 */
package dev.sonata.android.viewmodel

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import dev.sonata.android.clampCrossfadeSeconds
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.SonataAudioSourceResolver
import kotlinx.coroutines.flow.update
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack

internal fun PlaybackQueueController.onTrackEnded(endedGeneration: Long = playbackGeneration.current) {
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

internal suspend fun PlaybackQueueController.stageResolvedCrossfadeTarget(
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
                clapEnabled = settingsSnapshot.clapEnabled,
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
