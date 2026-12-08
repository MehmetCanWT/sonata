package dev.sonata.android.playback

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dev.sonata.android.data.NormalizationMode
import kotlin.math.cos
import kotlin.math.sin

/**
 * Live dual-deck Automix / crossfade mixing telemetry published to UI consumers.
 */
@Immutable
data class MixingVisualState(
    val active: Boolean = false,
    val kind: String = "",
    val outgoingTitle: String = "",
    val incomingTitle: String = "",
    val progress: Float = 0f,
    val outBpm: Float? = null,
    val inBpm: Float? = null,
    val tempoRatio: Float = 1f,
    val loopBars: Int? = null,
)

/**
 * Computes a raised-cosine S-curve tempo ratio at normalized [progress] (`0f..1f`),
 * clamped to `[0.92f, 1.08f]`.
 */
fun computeRaisedCosineTempoRatio(
    startRatio: Float,
    endRatio: Float,
    progress: Float,
): Float {
    val start = if (startRatio.isFinite()) startRatio.coerceIn(0.92f, 1.08f) else 1.0f
    val end = if (endRatio.isFinite()) endRatio.coerceIn(0.92f, 1.08f) else 1.0f
    val p = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)
    val sCurve = (0.5 - 0.5 * cos(Math.PI * p.toDouble())).toFloat()
    return (start + (end - start) * sCurve).coerceIn(0.92f, 1.08f)
}

/**
 * Next track staged by `SonataViewModel` for dual-deck overlap crossfade in `PlaybackService`.
 */
data class StagedCrossfadeNext(
    val trackId: String,
    val mediaItem: MediaItem,
    val bypassed: Boolean,
    val outCueMs: Long? = null,
    val inCueMs: Long = 0L,
    val overlapMs: Long? = null,
    val tempoRatio: Float = 1.0f,
    val beatAligned: Boolean = false,
    val kind: String = "",
    val outgoingTitle: String = "",
    val incomingTitle: String = "",
    val outBpm: Float? = null,
    val inBpm: Float? = null,
    val tempoRampStartRatio: Float = 1.0f,
    val loopBars: Int? = null,
    val loopStartMs: Long? = null,
    val loopEndMs: Long? = null,
)

enum class CrossfadePhase {
    FADE_OUT,
    FADE_IN,
}

/**
 * Clamps crossfade duration in seconds to the supported `0..12` range (`0` = disabled).
 */
fun clampCrossfadeSeconds(seconds: Int): Int = seconds.coerceIn(0, 12)

/**
 * Computes an equal-power crossfade DSP gain multiplier in `0f..1f` for [phase].
 * Returns `1f` when crossfade is disabled (`durationMs <= 0L`) or when [videoModeActive] is true.
 */
fun computeCrossfadeGain(
    phase: CrossfadePhase,
    elapsedMs: Long,
    durationMs: Long,
    videoModeActive: Boolean = false,
): Float {
    if (videoModeActive || durationMs <= 0L) return 1f
    val progress = (elapsedMs.coerceAtLeast(0L).toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0)
    val gain = when (phase) {
        CrossfadePhase.FADE_OUT -> cos(progress * (Math.PI / 2.0))
        CrossfadePhase.FADE_IN -> sin(progress * (Math.PI / 2.0))
    }
    return gain.toFloat().coerceIn(0f, 1f)
}

/**
 * Host callbacks connecting [DualDeckCrossfadeController] to `PlaybackService` deck lifecycle
 * and audio bridge state.
 */
internal interface DualDeckHost {
    fun getActivePlayer(): ExoPlayer?
    fun getActiveDsp(): SonataDspAudioProcessor?
    fun promoteActiveDeck(newPlayer: ExoPlayer, newDsp: SonataDspAudioProcessor)
    fun buildStandbyDeck(): Pair<ExoPlayer, SonataDspAudioProcessor>
    fun getPlayerHandler(): Handler?
    fun postOnPlayer(block: () -> Unit)
    fun isDestroyed(): Boolean
    fun isVideoModeActive(): Boolean
    fun isGaplessEnabled(): Boolean
    fun getMusicAudioAttributes(): AudioAttributes
    fun currentPlaybackSpeed(): Float
    fun isSkipSilenceEnabled(): Boolean
    fun currentEqEnabled(): Boolean
    fun currentEqBandsDb(): List<Float>
    fun currentEqualizerState(): EqualizerState
    fun currentNormalizationMode(): NormalizationMode
    fun currentSleepFadeMultiplier(): Float
    fun currentStagedNext(): StagedCrossfadeNext?
    fun clearStagedIfMatches(trackId: String)
    fun shouldAutoAdvanceOnEnd(): Boolean
    fun onTrackEndedFallback()
    fun onCrossfadeCommitted(trackId: String)
    fun onMixingStateChanged(state: MixingVisualState)
    fun clearMixingState()
    fun onEndedTransitionTriggeredByFallback()
    fun clearEndedTransitionGuard()
    fun onPromotedMediaItem(newPlayer: ExoPlayer, promotedItem: MediaItem, preserveActiveTempo: Boolean, cachedTags: ParsedReplayGainTags?)
}

/**
 * Dual-deck ExoPlayer crossfade / Automix overlap and single-deck fade fallback controller.
 */
@OptIn(UnstableApi::class)
internal class DualDeckCrossfadeController(
    private val host: DualDeckHost,
    private val findSelectedAudioFormat: (Tracks) -> androidx.media3.common.Format?,
) {
    private var outgoingPlayer: ExoPlayer? = null
    private var standbyPlayer: ExoPlayer? = null
    private var outgoingDspProcessor: SonataDspAudioProcessor? = null
    private var standbyDspProcessor: SonataDspAudioProcessor? = null
    private var standbyPreparedTrackId: String? = null
    private var standbyPrepareStartedMs: Long = 0L
    private var standbyTriggerWaitStartedMs: Long = 0L
    private var standbyFailedTrackId: String? = null
    private var nearTriggerWindowActive: Boolean = false
    private var standbyReplayGainTags: ParsedReplayGainTags? = null

    private var activeOverlapDurationMs: Long = 0L
    private var activeOverlapElapsedMs: Long = 0L
    private var activeOverlapLastTickMs: Long = 0L
    private var activeOverlapOutgoingPaused: Boolean = false
    private var activeOverlapTempoRatio: Float = 1.0f
    private var activeOverlapKind: String = ""
    private var activeOverlapOutgoingTitle: String = ""
    private var activeOverlapIncomingTitle: String = ""
    private var activeOverlapOutBpm: Float? = null
    private var activeOverlapInBpm: Float? = null
    private var activeOverlapLoopBars: Int? = null
    private var activeOverlapLoopStartMs: Long? = null
    private var activeOverlapLoopEndMs: Long? = null
    private var activeOverlapLastLoopSeekAtMs: Long = 0L

    @Volatile
    private var crossfadeEnabledFlag: Boolean = false

    @Volatile
    private var crossfadeDurationMs: Long = 4_000L

    private var crossfadeActiveItemToken: Int = 0
    private var crossfadeFadeOutTriggeredToken: Int = -1
    private var crossfadeAdvanceDispatchedToken: Int = -1
    private var crossfadeFadeOutStartRemainingMs: Long = 0L
    private var pendingCrossfadeFadeIn: Boolean = false
    private var crossfadeFadeInStartMs: Long = 0L
    private var crossfadeFadeInDurationMs: Long = 0L
    private var crossfadeMonitorScheduled: Boolean = false

    private val crossfadeMonitorRunnable = object : Runnable {
        override fun run() {
            crossfadeMonitorScheduled = false
            if (host.isDestroyed()) return
            stepCrossfadeMonitor()
            if (!host.isDestroyed() && shouldRunCrossfadeMonitor()) {
                scheduleCrossfadeMonitor()
            }
        }
    }

    fun isStandbyPlayer(player: ExoPlayer): Boolean = player === standbyPlayer

    fun isOutgoingPlayer(player: ExoPlayer): Boolean = player === outgoingPlayer

    fun hasDispatchedCrossfadeAdvance(): Boolean =
        crossfadeAdvanceDispatchedToken == crossfadeActiveItemToken

    fun applyCrossfade(enabled: Boolean, seconds: Int) {
        val clamped = clampCrossfadeSeconds(seconds)
        crossfadeEnabledFlag = enabled && clamped > 0
        crossfadeDurationMs = clamped.coerceAtLeast(1) * 1_000L
        host.postOnPlayer {
            if (!crossfadeEnabledFlag || host.isVideoModeActive()) {
                resetCrossfadeState()
            } else {
                maybeScheduleCrossfadeMonitor()
            }
        }
    }

    fun applyEqualizer(enabled: Boolean, bandsDb: List<Float>) {
        outgoingDspProcessor?.updateEqualizer(enabled, bandsDb)
        standbyDspProcessor?.updateEqualizer(enabled, bandsDb)
    }

    fun applyEqualizer(state: EqualizerState) {
        outgoingDspProcessor?.updateEqualizer(state)
        standbyDspProcessor?.updateEqualizer(state)
    }

    fun applySleepFadeMultiplier(multiplier: Float) {
        outgoingDspProcessor?.setSleepFadeMultiplier(multiplier)
        standbyDspProcessor?.setSleepFadeMultiplier(multiplier)
    }

    fun applyPlaybackSpeed(clampedSpeed: Float) {
        runCatching { standbyPlayer?.setPlaybackSpeed(clampedSpeed) }
    }

    fun applySkipSilence(effective: Boolean) {
        runCatching { standbyPlayer?.skipSilenceEnabled = effective }
    }

    fun applyGapless(enabled: Boolean) {
        runCatching { standbyPlayer?.pauseAtEndOfMediaItems = !enabled }
    }

    fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?) {
        host.postOnPlayer {
            val sbTrackId = standbyPreparedTrackId
            if (sbTrackId != null && (next == null || next.bypassed || next.trackId != sbTrackId)) {
                releaseStandbyDeck()
            }
            if (next == null || next.bypassed) {
                standbyFailedTrackId = null
            } else if (standbyFailedTrackId != null && standbyFailedTrackId != next.trackId) {
                standbyFailedTrackId = null
            }
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun cancelActiveCrossfade() {
        host.postOnPlayer {
            cancelActiveOverlap()
            if (!pendingCrossfadeFadeIn && crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeAdvanceDispatchedToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
            }
        }
    }

    fun clearEndedTransitionSuppression() {
        host.postOnPlayer {
            pendingCrossfadeFadeIn = false
            crossfadeFadeInDurationMs = 0L
            host.getActiveDsp()?.setCrossfadeMultiplier(1f)
        }
    }

    fun onVideoModeChanged(active: Boolean) {
        if (active) {
            resetCrossfadeState()
        } else {
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun handleOverlapPause() {
        host.postOnPlayer {
            if (outgoingPlayer != null) {
                runCatching { outgoingPlayer?.pause() }
                activeOverlapOutgoingPaused = true
                activeOverlapLastTickMs = 0L
            }
            if (standbyPlayer != null) {
                releaseStandbyDeck()
            }
        }
    }

    fun handleOverlapPlay() {
        host.postOnPlayer {
            if (outgoingPlayer != null && activeOverlapOutgoingPaused) {
                runCatching { outgoingPlayer?.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = SystemClock.elapsedRealtime()
            }
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun cancelActiveOverlap() {
        val hadOverlap = outgoingPlayer != null
        releaseOutgoingDeck()
        releaseStandbyDeck()
        standbyFailedTrackId = null
        if (hadOverlap) {
            host.getActiveDsp()?.setCrossfadeMultiplier(1f)
        }
    }

    fun resetCrossfadeState() {
        cancelCrossfadeMonitor()
        releaseOutgoingDeck()
        releaseStandbyDeck()
        standbyFailedTrackId = null
        crossfadeFadeOutTriggeredToken = -1
        crossfadeAdvanceDispatchedToken = -1
        crossfadeFadeOutStartRemainingMs = 0L
        pendingCrossfadeFadeIn = false
        crossfadeFadeInDurationMs = 0L
        host.getActiveDsp()?.setCrossfadeMultiplier(1f)
    }

    fun releaseOnDestroy() {
        cancelCrossfadeMonitor()
        releaseOutgoingDeck()
        releaseStandbyDeck()
    }

    fun onActiveMediaItemTransition(mediaItem: MediaItem?) {
        cancelActiveOverlap()
        crossfadeActiveItemToken += 1
        crossfadeFadeOutTriggeredToken = -1
        crossfadeAdvanceDispatchedToken = -1
        crossfadeFadeOutStartRemainingMs = 0L
        if (!pendingCrossfadeFadeIn || !crossfadeEnabledFlag || host.isVideoModeActive() || mediaItem == null) {
            pendingCrossfadeFadeIn = false
            crossfadeFadeInDurationMs = 0L
            host.getActiveDsp()?.setCrossfadeMultiplier(1f)
        }
    }

    fun onAfterPipelineTransition() {
        maybeScheduleCrossfadeMonitor()
    }

    fun onStandbyMetadata(metadata: Metadata) {
        extractReplayGainFromMedia3Metadata(metadata)?.let { tags ->
            standbyReplayGainTags = tags
        }
    }

    fun onStandbyTracksChanged(tracks: Tracks) {
        val activeFormat = findSelectedAudioFormat(tracks)
        extractReplayGainFromMedia3Metadata(activeFormat?.metadata)?.let { tags ->
            standbyReplayGainTags = tags
        }
    }

    fun onStandbyPlaybackStateChanged(exoPlayer: ExoPlayer, playbackState: Int) {
        if (playbackState == Player.STATE_READY && exoPlayer.isPlaying) {
            stepCrossfadeMonitor()
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun onOutgoingPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
            finishActiveOverlap()
        }
    }

    fun onActivePlaybackStateChanged(exoPlayer: ExoPlayer, playbackState: Int) {
        if (playbackState == Player.STATE_READY && exoPlayer.isPlaying) {
            maybeStartCrossfadeFadeIn()
            maybeScheduleCrossfadeMonitor()
        } else if (playbackState == Player.STATE_IDLE) {
            resetCrossfadeState()
        }
    }

    fun onStandbyIsPlayingChanged(exoPlayer: ExoPlayer, isPlaying: Boolean) {
        if (isPlaying && exoPlayer.playbackState == Player.STATE_READY) {
            stepCrossfadeMonitor()
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun onActiveIsPlayingChanged(exoPlayer: ExoPlayer, isPlaying: Boolean) {
        if (isPlaying) {
            if (outgoingPlayer != null && activeOverlapOutgoingPaused) {
                runCatching { outgoingPlayer?.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = SystemClock.elapsedRealtime()
            }
            maybeStartCrossfadeFadeIn()
            maybeScheduleCrossfadeMonitor()
        } else {
            if (outgoingPlayer != null && !activeOverlapOutgoingPaused) {
                runCatching { outgoingPlayer?.pause() }
                activeOverlapOutgoingPaused = true
                activeOverlapLastTickMs = 0L
            }
            if (!exoPlayer.playWhenReady && standbyPlayer != null) {
                releaseStandbyDeck()
            }
            if (outgoingPlayer == null && crossfadeFadeOutTriggeredToken != crossfadeActiveItemToken) {
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
            }
        }
    }

    fun onActivePlayWhenReadyChanged(exoPlayer: ExoPlayer, playWhenReady: Boolean) {
        if (!playWhenReady) {
            cancelCrossfadeMonitor()
            if (outgoingPlayer != null && !activeOverlapOutgoingPaused) {
                runCatching { outgoingPlayer?.pause() }
                activeOverlapOutgoingPaused = true
                activeOverlapLastTickMs = 0L
            }
            if (standbyPlayer != null) {
                releaseStandbyDeck()
            }
        } else {
            if (outgoingPlayer != null && activeOverlapOutgoingPaused && exoPlayer.isPlaying) {
                runCatching { outgoingPlayer?.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = SystemClock.elapsedRealtime()
            }
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun onActiveSeekDiscontinuity() {
        if (outgoingPlayer != null || standbyPlayer != null) {
            cancelActiveOverlap()
        }
    }

    fun onActiveRepeatModeChanged(repeatMode: Int) {
        if (repeatMode == Player.REPEAT_MODE_ONE) {
            resetCrossfadeState()
        } else {
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun onStandbyPlayerError(@Suppress("UNUSED_PARAMETER") error: PlaybackException) {
        standbyFailedTrackId = standbyPreparedTrackId
        releaseStandbyDeck()
    }

    fun onOutgoingPlayerError(@Suppress("UNUSED_PARAMETER") error: PlaybackException) {
        finishActiveOverlap()
    }

    private fun shouldRunCrossfadeMonitor(): Boolean {
        val player = host.getActivePlayer() ?: return false
        return crossfadeEnabledFlag &&
            !host.isVideoModeActive() &&
            (player.isPlaying || pendingCrossfadeFadeIn || standbyPlayer != null) &&
            player.playbackState == Player.STATE_READY
    }

    private fun maybeScheduleCrossfadeMonitor() {
        if (shouldRunCrossfadeMonitor()) {
            scheduleCrossfadeMonitor()
        }
    }

    private fun scheduleCrossfadeMonitor() {
        if (host.isDestroyed() || crossfadeMonitorScheduled) return
        val handler = host.getPlayerHandler() ?: return
        val intervalMs = if (outgoingPlayer != null || standbyPlayer != null || nearTriggerWindowActive) {
            CROSSFADE_OVERLAP_POLL_INTERVAL_MS
        } else {
            CROSSFADE_POLL_INTERVAL_MS
        }
        crossfadeMonitorScheduled = true
        handler.postDelayed(crossfadeMonitorRunnable, intervalMs)
    }

    private fun cancelCrossfadeMonitor() {
        if (crossfadeMonitorScheduled) {
            host.getPlayerHandler()?.removeCallbacks(crossfadeMonitorRunnable)
            crossfadeMonitorScheduled = false
        }
    }

    private fun maybeStartCrossfadeFadeIn() {
        if (!pendingCrossfadeFadeIn) return
        if (!crossfadeEnabledFlag || host.isVideoModeActive()) {
            pendingCrossfadeFadeIn = false
            host.getActiveDsp()?.setCrossfadeMultiplier(1f)
            return
        }
        if (crossfadeFadeInDurationMs <= 0L) {
            crossfadeFadeInStartMs = SystemClock.elapsedRealtime()
            crossfadeFadeInDurationMs = (crossfadeDurationMs / 2L).coerceIn(300L, 1_500L)
            host.getActiveDsp()?.setCrossfadeMultiplier(0f)
        }
    }

    private fun stepCrossfadeMonitor() {
        val player = host.getActivePlayer() ?: return
        if (!crossfadeEnabledFlag || host.isVideoModeActive()) {
            resetCrossfadeState()
            return
        }

        // 1. Active dual-deck equal-power overlap ramp.
        val activeOutgoing = outgoingPlayer
        if (activeOutgoing != null) {
            if (activeOutgoing.playbackState == Player.STATE_ENDED ||
                activeOutgoing.playbackState == Player.STATE_IDLE
            ) {
                finishActiveOverlap()
                return
            }
            if (!player.isPlaying || player.playbackState != Player.STATE_READY) {
                if (!activeOverlapOutgoingPaused) {
                    runCatching { activeOutgoing.pause() }
                    activeOverlapOutgoingPaused = true
                    activeOverlapLastTickMs = 0L
                }
                return
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (activeOverlapOutgoingPaused) {
                runCatching { activeOutgoing.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = nowMs
            }
            val deltaMs = if (activeOverlapLastTickMs > 0L) {
                (nowMs - activeOverlapLastTickMs).coerceIn(0L, 250L)
            } else {
                0L
            }
            activeOverlapLastTickMs = nowMs
            activeOverlapElapsedMs += deltaMs

            val loopStartMs = activeOverlapLoopStartMs
            val loopEndMs = activeOverlapLoopEndMs
            if (loopStartMs != null && loopEndMs != null && loopEndMs > loopStartMs) {
                val outPosMs = activeOutgoing.currentPosition
                if (outPosMs >= loopEndMs - 25L && (nowMs - activeOverlapLastLoopSeekAtMs) >= 120L) {
                    runCatching { activeOutgoing.seekTo(loopStartMs) }
                    activeOverlapLastLoopSeekAtMs = nowMs
                }
            }

            val overlapDuration = activeOverlapDurationMs.coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS)
            val (outGain, inGain) = CrossfadePolicy.computeEqualPowerPair(
                elapsedMs = activeOverlapElapsedMs,
                durationMs = overlapDuration,
            )
            outgoingDspProcessor?.setCrossfadeMultiplier(outGain)
            host.getActiveDsp()?.setCrossfadeMultiplier(inGain)
            val progress = (activeOverlapElapsedMs.toFloat() / overlapDuration.toFloat()).coerceIn(0f, 1f)
            val rampedRatio = if (activeOverlapTempoRatio != 1.0f) {
                computeRaisedCosineTempoRatio(activeOverlapTempoRatio, 1.0f, progress)
            } else {
                1.0f
            }
            if (activeOverlapTempoRatio != 1.0f) {
                val targetSpeed = (host.currentPlaybackSpeed() * rampedRatio).coerceIn(0.5f, 2.0f)
                runCatching { player.playbackParameters = PlaybackParameters(targetSpeed, 1.0f) }
            }
            host.onMixingStateChanged(
                MixingVisualState(
                    active = true,
                    kind = activeOverlapKind,
                    outgoingTitle = activeOverlapOutgoingTitle,
                    incomingTitle = activeOverlapIncomingTitle,
                    progress = progress,
                    outBpm = activeOverlapOutBpm,
                    inBpm = activeOverlapInBpm,
                    tempoRatio = rampedRatio,
                    loopBars = activeOverlapLoopBars,
                ),
            )
            if (activeOverlapElapsedMs >= overlapDuration) {
                finishActiveOverlap()
            }
            return
        }

        // 2. Single-deck fade-in fallback (only when next track wasn't staged).
        if (pendingCrossfadeFadeIn && player.playbackState == Player.STATE_READY && player.isPlaying) {
            maybeStartCrossfadeFadeIn()
            val elapsed = (SystemClock.elapsedRealtime() - crossfadeFadeInStartMs).coerceAtLeast(0L)
            val gain = computeCrossfadeGain(
                phase = CrossfadePhase.FADE_IN,
                elapsedMs = elapsed,
                durationMs = crossfadeFadeInDurationMs.coerceAtLeast(1L),
                videoModeActive = host.isVideoModeActive(),
            )
            host.getActiveDsp()?.setCrossfadeMultiplier(gain)
            if (elapsed >= crossfadeFadeInDurationMs.coerceAtLeast(1L)) {
                pendingCrossfadeFadeIn = false
                crossfadeFadeInDurationMs = 0L
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
            }
        }

        if (!player.isPlaying || player.playbackState != Player.STATE_READY) return
        if (player.repeatMode == Player.REPEAT_MODE_ONE) {
            releaseStandbyDeck()
            return
        }

        val duration = player.duration
        val position = player.currentPosition
        if (duration == C.TIME_UNSET || duration < MIN_CROSSFADE_TRACK_MS || position < 0L) return

        val remainingMs = (duration - position).coerceAtLeast(0L)
        val plainWindowMs = crossfadeDurationMs
            .coerceAtMost((duration * CrossfadePolicy.MAX_TRACK_OVERLAP_FRACTION).toLong())
            .coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS)

        val staged = host.currentStagedNext()

        // If staged track is explicitly bypassed (e.g. consecutive same album), let Media3 transition naturally.
        if (staged?.bypassed == true) {
            releaseStandbyDeck()
            if (crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken &&
                crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
            ) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
            }
            return
        }

        val maxFractionWindowMs = (duration * CrossfadePolicy.MAX_TRACK_OVERLAP_FRACTION).toLong()
            .coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS)
        val useAutomixCue = staged != null &&
            staged.beatAligned &&
            staged.outCueMs != null &&
            staged.overlapMs != null
        val windowMs = if (useAutomixCue) {
            staged!!.overlapMs!!.coerceIn(
                CrossfadePolicy.MIN_OVERLAP_DURATION_MS,
                maxFractionWindowMs,
            )
        } else {
            plainWindowMs
        }
        val triggerThresholdPosMs = if (useAutomixCue) {
            staged!!.outCueMs!!.coerceIn(
                0L,
                (duration - CrossfadePolicy.MIN_OVERLAP_DURATION_MS).coerceAtLeast(0L),
            )
        } else {
            (duration - windowMs).coerceAtLeast(0L)
        }

        nearTriggerWindowActive = position >= triggerThresholdPosMs - CROSSFADE_NEAR_TRIGGER_WINDOW_MS

        // If user sought backward before the prebuffer lead window, release standby and restore gain.
        if (position < triggerThresholdPosMs - PREBUFFER_LEAD_MS) {
            if (standbyPlayer != null) {
                releaseStandbyDeck()
            }
            if (crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken &&
                crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
            ) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
            }
            return
        }

        if (position < triggerThresholdPosMs) {
            // Phase 1 pre-buffering: prepare standby player muted before triggerThresholdPosMs arrives.
            if (staged != null &&
                standbyFailedTrackId != staged.trackId &&
                host.shouldAutoAdvanceOnEnd()
            ) {
                val currentStandby = standbyPlayer
                if (currentStandby == null || standbyPreparedTrackId != staged.trackId) {
                    prepareStandbyDeck(staged, playWhenReady = false)
                }
            }
            return
        }
        if (!host.shouldAutoAdvanceOnEnd()) {
            releaseStandbyDeck()
            return
        }

        // Phase 2 dual-deck trigger / overlap path when next track is staged and not failed.
        if (staged != null && standbyFailedTrackId != staged.trackId) {
            val currentStandby = standbyPlayer
            if (currentStandby == null || standbyPreparedTrackId != staged.trackId) {
                prepareStandbyDeck(staged, playWhenReady = true)
                standbyTriggerWaitStartedMs = SystemClock.elapsedRealtime()
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
                return
            }

            if (!currentStandby.playWhenReady) {
                standbyTriggerWaitStartedMs = SystemClock.elapsedRealtime()
                currentStandby.play()
            } else if (standbyTriggerWaitStartedMs == 0L) {
                standbyTriggerWaitStartedMs = SystemClock.elapsedRealtime()
            }

            if (currentStandby.playbackState == Player.STATE_READY && currentStandby.isPlaying) {
                promoteStandbyDeck(
                    oldPlayer = player,
                    newPlayer = currentStandby,
                    staged = staged,
                    remainingMs = remainingMs,
                    windowMs = windowMs,
                )
                return
            }

            val waitRefMs = if (standbyTriggerWaitStartedMs > 0L) {
                standbyTriggerWaitStartedMs
            } else {
                standbyPrepareStartedMs
            }
            val waitElapsedMs = (SystemClock.elapsedRealtime() - waitRefMs).coerceAtLeast(0L)
            if (waitElapsedMs <= STANDBY_BUFFER_TIMEOUT_MS) {
                // Keep outgoing track at full 1f gain while standby finishes buffering so zero silence occurs.
                host.getActiveDsp()?.setCrossfadeMultiplier(1f)
                return
            }

            // Standby timed out after 3s: release it and fall back cleanly.
            Log.w(TAG, "Standby crossfade buffer timeout for track=${staged.trackId}; falling back")
            standbyFailedTrackId = staged.trackId
            releaseStandbyDeck()
        }

        // 4. Single-deck equal-power fallback when staged == null (or standby failed).
        stepSingleDeckCrossfadeFallback(remainingMs = remainingMs)
    }

    private fun prepareStandbyDeck(staged: StagedCrossfadeNext, playWhenReady: Boolean) {
        releaseStandbyDeck()
        val (sbPlayer, sbProcessor) = host.buildStandbyDeck()
        standbyPlayer = sbPlayer
        standbyDspProcessor = sbProcessor
        standbyPreparedTrackId = staged.trackId
        standbyPrepareStartedMs = SystemClock.elapsedRealtime()
        standbyTriggerWaitStartedMs = if (playWhenReady) standbyPrepareStartedMs else 0L
        standbyReplayGainTags = null

        sbProcessor.updateEqualizer(host.currentEqualizerState())
        sbProcessor.updateNormalization(
            host.currentNormalizationMode(),
            1.0f,
        )
        sbProcessor.setSleepFadeMultiplier(host.currentSleepFadeMultiplier())
        sbProcessor.setCrossfadeMultiplier(0f)

        val baseSpeed = host.currentPlaybackSpeed()
        val startRatio = if (staged.beatAligned) {
            (if (staged.tempoRampStartRatio != 1.0f) staged.tempoRampStartRatio else staged.tempoRatio)
                .coerceIn(0.92f, 1.08f)
        } else {
            1.0f
        }
        val effectiveSpeed = if (startRatio != 1.0f) {
            (baseSpeed * startRatio).coerceIn(0.5f, 2.0f)
        } else {
            baseSpeed
        }
        if (effectiveSpeed != 1.0f || startRatio != 1.0f) {
            runCatching { sbPlayer.playbackParameters = PlaybackParameters(effectiveSpeed, 1.0f) }
        }
        sbPlayer.skipSilenceEnabled = if (host.isVideoModeActive()) false else host.isSkipSilenceEnabled()
        sbPlayer.repeatMode = Player.REPEAT_MODE_OFF
        sbPlayer.pauseAtEndOfMediaItems = !host.isGaplessEnabled()

        if (staged.inCueMs >= 50L) {
            sbPlayer.setMediaItem(staged.mediaItem, staged.inCueMs)
        } else {
            sbPlayer.setMediaItem(staged.mediaItem)
        }
        sbPlayer.prepare()
        if (playWhenReady) {
            sbPlayer.play()
        } else {
            sbPlayer.playWhenReady = false
        }
    }

    private fun promoteStandbyDeck(
        oldPlayer: ExoPlayer,
        newPlayer: ExoPlayer,
        staged: StagedCrossfadeNext,
        remainingMs: Long,
        windowMs: Long,
    ) {
        val oldDsp = host.getActiveDsp()
        val newDsp = standbyDspProcessor ?: return
        val cachedTags = standbyReplayGainTags
        val musicAttrs = host.getMusicAudioAttributes()

        // Transfer audio focus cleanly from outgoing deck to incoming deck.
        runCatching { oldPlayer.setAudioAttributes(musicAttrs, false) }
        runCatching { newPlayer.setAudioAttributes(musicAttrs, true) }

        newPlayer.repeatMode = Player.REPEAT_MODE_OFF
        oldPlayer.repeatMode = Player.REPEAT_MODE_OFF
        runCatching { oldPlayer.clearVideoSurface() }

        standbyPlayer = null
        standbyDspProcessor = null
        standbyPreparedTrackId = null
        standbyPrepareStartedMs = 0L
        standbyTriggerWaitStartedMs = 0L
        standbyFailedTrackId = null
        standbyReplayGainTags = null

        outgoingPlayer = oldPlayer
        outgoingDspProcessor = oldDsp
        host.promoteActiveDeck(newPlayer, newDsp)

        crossfadeActiveItemToken += 1
        crossfadeFadeOutTriggeredToken = -1
        crossfadeAdvanceDispatchedToken = -1
        crossfadeFadeOutStartRemainingMs = 0L
        pendingCrossfadeFadeIn = false
        crossfadeFadeInDurationMs = 0L
        host.clearEndedTransitionGuard()

        activeOverlapDurationMs = remainingMs
            .coerceIn(CrossfadePolicy.MIN_OVERLAP_DURATION_MS, windowMs.coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS))
        activeOverlapElapsedMs = 0L
        activeOverlapLastTickMs = SystemClock.elapsedRealtime()
        activeOverlapOutgoingPaused = false
        activeOverlapTempoRatio = if (staged.beatAligned) {
            (if (staged.tempoRampStartRatio != 1.0f) staged.tempoRampStartRatio else staged.tempoRatio)
                .coerceIn(0.92f, 1.08f)
        } else {
            1.0f
        }
        activeOverlapKind = staged.kind.ifBlank {
            if (staged.beatAligned) "beat_aligned_crossfade" else "crossfade"
        }
        activeOverlapOutgoingTitle = staged.outgoingTitle
        activeOverlapIncomingTitle = staged.incomingTitle
        activeOverlapOutBpm = staged.outBpm
        activeOverlapInBpm = staged.inBpm
        activeOverlapLoopBars = staged.loopBars
        activeOverlapLoopStartMs = staged.loopStartMs
        activeOverlapLoopEndMs = staged.loopEndMs
        activeOverlapLastLoopSeekAtMs = 0L

        host.onMixingStateChanged(
            MixingVisualState(
                active = true,
                kind = activeOverlapKind,
                outgoingTitle = activeOverlapOutgoingTitle,
                incomingTitle = activeOverlapIncomingTitle,
                progress = 0f,
                outBpm = activeOverlapOutBpm,
                inBpm = activeOverlapInBpm,
                tempoRatio = activeOverlapTempoRatio,
                loopBars = activeOverlapLoopBars,
            ),
        )

        oldDsp?.setCrossfadeMultiplier(1f)
        newDsp.setCrossfadeMultiplier(0f)

        host.clearStagedIfMatches(staged.trackId)

        val promotedItem = newPlayer.currentMediaItem ?: staged.mediaItem
        host.onPromotedMediaItem(
            newPlayer = newPlayer,
            promotedItem = promotedItem,
            preserveActiveTempo = activeOverlapTempoRatio != 1.0f,
            cachedTags = cachedTags,
        )
        host.onCrossfadeCommitted(staged.trackId)
    }

    private fun stepSingleDeckCrossfadeFallback(remainingMs: Long) {
        if (crossfadeFadeOutTriggeredToken != crossfadeActiveItemToken) {
            crossfadeFadeOutTriggeredToken = crossfadeActiveItemToken
            crossfadeFadeOutStartRemainingMs = remainingMs.coerceAtLeast(300L)
        }

        val totalFadeOutMs = (crossfadeFadeOutStartRemainingMs - CROSSFADE_TAIL_MS).coerceAtLeast(250L)
        val elapsedInWindow = (crossfadeFadeOutStartRemainingMs - remainingMs).coerceAtLeast(0L)
        val fadeOutGain = computeCrossfadeGain(
            phase = CrossfadePhase.FADE_OUT,
            elapsedMs = elapsedInWindow,
            durationMs = totalFadeOutMs,
            videoModeActive = host.isVideoModeActive(),
        )
        host.getActiveDsp()?.setCrossfadeMultiplier(fadeOutGain)

        if ((remainingMs <= CROSSFADE_TAIL_MS || elapsedInWindow >= totalFadeOutMs) &&
            crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
        ) {
            crossfadeAdvanceDispatchedToken = crossfadeActiveItemToken
            pendingCrossfadeFadeIn = true
            crossfadeFadeInDurationMs = 0L
            host.onEndedTransitionTriggeredByFallback()
            host.onTrackEndedFallback()
        }
    }

    private fun releaseStandbyDeck() {
        standbyPlayer?.let { sb ->
            runCatching {
                sb.stop()
                sb.release()
            }
        }
        standbyPlayer = null
        standbyDspProcessor = null
        standbyPreparedTrackId = null
        standbyPrepareStartedMs = 0L
        standbyTriggerWaitStartedMs = 0L
        standbyReplayGainTags = null
    }

    private fun releaseOutgoingDeck() {
        outgoingPlayer?.let { out ->
            runCatching {
                out.stop()
                out.release()
            }
        }
        outgoingPlayer = null
        outgoingDspProcessor = null
        activeOverlapDurationMs = 0L
        activeOverlapElapsedMs = 0L
        activeOverlapLastTickMs = 0L
        activeOverlapOutgoingPaused = false
        activeOverlapKind = ""
        activeOverlapOutgoingTitle = ""
        activeOverlapIncomingTitle = ""
        activeOverlapOutBpm = null
        activeOverlapInBpm = null
        activeOverlapLoopBars = null
        activeOverlapLoopStartMs = null
        activeOverlapLoopEndMs = null
        activeOverlapLastLoopSeekAtMs = 0L
        if (activeOverlapTempoRatio != 1.0f) {
            activeOverlapTempoRatio = 1.0f
            runCatching {
                host.getActivePlayer()?.playbackParameters = PlaybackParameters(
                    host.currentPlaybackSpeed().coerceIn(0.5f, 2.0f),
                    1.0f,
                )
            }
        }
        host.clearMixingState()
    }

    private fun finishActiveOverlap() {
        releaseOutgoingDeck()
        host.getActiveDsp()?.setCrossfadeMultiplier(1f)
    }

    private companion object {
        const val TAG = "SonataPlayback"
        const val MIN_CROSSFADE_TRACK_MS = CrossfadePolicy.MIN_CROSSFADE_TRACK_MS
        const val CROSSFADE_POLL_INTERVAL_MS = 100L
        const val CROSSFADE_OVERLAP_POLL_INTERVAL_MS = 20L
        const val CROSSFADE_NEAR_TRIGGER_WINDOW_MS = 3_000L
        const val PREBUFFER_LEAD_MS = 10_000L
        const val STANDBY_BUFFER_TIMEOUT_MS = 3_000L
        const val CROSSFADE_TAIL_MS = 350L
    }
}
