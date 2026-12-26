package dev.sonata.android.playback

import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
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
 * Peak-safe dual-deck overlap gains derived from [CrossfadePolicy.computeEqualPowerPair] so the
 * summed output of two loudness-mastered tracks never exceeds 1.0f (+0 dBFS) in Android AudioFlinger.
 */
internal fun computePeakSafeOverlapPair(
    elapsedMs: Long,
    durationMs: Long,
): Pair<Float, Float> {
    val (rawOut, rawIn) = CrossfadePolicy.computeEqualPowerPair(elapsedMs, durationMs)
    val sum = rawOut + rawIn
    if (sum <= 1.0f || !sum.isFinite()) return rawOut to rawIn
    val scale = 1.0f / sum
    return (rawOut * scale) to (rawIn * scale)
}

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
 * Active ExoPlayer + DSP processor pair managed as a single deck handle.
 */
@OptIn(UnstableApi::class)
internal data class DeckHandle(
    val player: ExoPlayer,
    val dsp: SonataDspAudioProcessor,
)

/**
 * Narrow deck lifecycle port connecting [DualDeckCrossfadeController] to `PlaybackService`.
 */
@OptIn(UnstableApi::class)
internal interface DeckPort {
    fun activeDeck(): DeckHandle?
    fun buildStandbyDeck(): DeckHandle
    fun promoteActiveDeck(newDeck: DeckHandle, outgoingPlayer: ExoPlayer?)
    fun onPromotedMediaItem(
        newPlayer: ExoPlayer,
        promotedItem: MediaItem,
        preserveActiveTempo: Boolean,
        cachedTags: ParsedReplayGainTags?,
    )

    fun onEndedTransitionTriggeredByFallback()
    fun postOnPlayer(block: () -> Unit)
    fun scheduleMonitor(runnable: Runnable, delayMs: Long?)
}

/**
 * Dual-deck ExoPlayer crossfade / Automix overlap and single-deck fade fallback controller.
 */
@OptIn(UnstableApi::class)
internal class DualDeckCrossfadeController(
    private val deckPort: DeckPort,
    private val coordinator: AudioPipelineCoordinator,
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
            if (deckPort.activeDeck() == null) return
            stepCrossfadeMonitor()
            if (deckPort.activeDeck() != null && shouldRunCrossfadeMonitor()) {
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
        deckPort.postOnPlayer {
            if (!crossfadeEnabledFlag || coordinator.engineConfig.value.videoModeActive) {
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
        dev.sonata.android.data.runCatchingUnit { standbyPlayer?.setPlaybackSpeed(clampedSpeed) }
    }

    fun applySkipSilence(effective: Boolean) {
        dev.sonata.android.data.runCatchingUnit { standbyPlayer?.skipSilenceEnabled = effective }
    }

    fun applyGapless(enabled: Boolean) {
        dev.sonata.android.data.runCatchingUnit { standbyPlayer?.pauseAtEndOfMediaItems = !enabled }
    }

    fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?) {
        deckPort.postOnPlayer {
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
        deckPort.postOnPlayer {
            cancelActiveOverlap()
            if (!pendingCrossfadeFadeIn && crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeAdvanceDispatchedToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
            }
        }
    }

    fun clearEndedTransitionSuppression() {
        deckPort.postOnPlayer {
            pendingCrossfadeFadeIn = false
            crossfadeFadeInDurationMs = 0L
            deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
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
        deckPort.postOnPlayer {
            if (outgoingPlayer != null) {
                dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.pause() }
                activeOverlapOutgoingPaused = true
                activeOverlapLastTickMs = 0L
            }
            if (standbyPlayer != null) {
                releaseStandbyDeck()
            }
        }
    }

    fun handleOverlapPlay() {
        deckPort.postOnPlayer {
            if (outgoingPlayer != null && activeOverlapOutgoingPaused) {
                dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.play() }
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
            deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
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
        deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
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
        if (!pendingCrossfadeFadeIn ||
            !crossfadeEnabledFlag ||
            coordinator.engineConfig.value.videoModeActive ||
            mediaItem == null
        ) {
            pendingCrossfadeFadeIn = false
            crossfadeFadeInDurationMs = 0L
            deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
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
                dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = SystemClock.elapsedRealtime()
            }
            maybeStartCrossfadeFadeIn()
            maybeScheduleCrossfadeMonitor()
        } else {
            if (outgoingPlayer != null && !activeOverlapOutgoingPaused) {
                dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.pause() }
                activeOverlapOutgoingPaused = true
                activeOverlapLastTickMs = 0L
            }
            if (!exoPlayer.playWhenReady && standbyPlayer != null) {
                releaseStandbyDeck()
            }
            if (outgoingPlayer == null && crossfadeFadeOutTriggeredToken != crossfadeActiveItemToken) {
                deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
            }
        }
    }

    fun onActivePlayWhenReadyChanged(exoPlayer: ExoPlayer, playWhenReady: Boolean) {
        if (!playWhenReady) {
            cancelCrossfadeMonitor()
            if (outgoingPlayer != null && !activeOverlapOutgoingPaused) {
                dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.pause() }
                activeOverlapOutgoingPaused = true
                activeOverlapLastTickMs = 0L
            }
            if (standbyPlayer != null) {
                releaseStandbyDeck()
            }
        } else {
            if (outgoingPlayer != null && activeOverlapOutgoingPaused && exoPlayer.isPlaying) {
                dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = SystemClock.elapsedRealtime()
            }
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun onSeekKeepStandby() {
        deckPort.postOnPlayer {
            if (outgoingPlayer != null) {
                releaseOutgoingDeck()
                deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
            }
            if (crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeAdvanceDispatchedToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
            }
            standbyFailedTrackId = null
            // Re-evaluate immediately so seeking near the end triggers standby prebuffer / Automix right away.
            stepCrossfadeMonitor()
            maybeScheduleCrossfadeMonitor()
        }
    }

    fun onActiveSeekDiscontinuity() {
        onSeekKeepStandby()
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
        val player = deckPort.activeDeck()?.player ?: return false
        return crossfadeEnabledFlag &&
            !coordinator.engineConfig.value.videoModeActive &&
            (player.isPlaying || pendingCrossfadeFadeIn || standbyPlayer != null) &&
            player.playbackState == Player.STATE_READY
    }

    private fun maybeScheduleCrossfadeMonitor() {
        if (shouldRunCrossfadeMonitor()) {
            scheduleCrossfadeMonitor()
        }
    }

    private fun scheduleCrossfadeMonitor() {
        if (deckPort.activeDeck() == null || crossfadeMonitorScheduled) return
        val intervalMs = if (outgoingPlayer != null || standbyPlayer != null || nearTriggerWindowActive) {
            CROSSFADE_OVERLAP_POLL_INTERVAL_MS
        } else {
            CROSSFADE_POLL_INTERVAL_MS
        }
        crossfadeMonitorScheduled = true
        deckPort.scheduleMonitor(crossfadeMonitorRunnable, intervalMs)
    }

    private fun cancelCrossfadeMonitor() {
        if (crossfadeMonitorScheduled) {
            deckPort.scheduleMonitor(crossfadeMonitorRunnable, null)
            crossfadeMonitorScheduled = false
        }
    }

    private fun maybeStartCrossfadeFadeIn() {
        if (!pendingCrossfadeFadeIn) return
        if (!crossfadeEnabledFlag || coordinator.engineConfig.value.videoModeActive) {
            pendingCrossfadeFadeIn = false
            deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
            return
        }
        if (crossfadeFadeInDurationMs <= 0L) {
            crossfadeFadeInStartMs = SystemClock.elapsedRealtime()
            crossfadeFadeInDurationMs = (crossfadeDurationMs / 2L).coerceIn(300L, 1_500L)
            deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(0f)
        }
    }

    private fun stepCrossfadeMonitor() {
        val activeDeck = deckPort.activeDeck() ?: return
        val player = activeDeck.player
        val cfg = coordinator.engineConfig.value
        if (!crossfadeEnabledFlag || cfg.videoModeActive) {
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
                    dev.sonata.android.data.runCatchingUnit { activeOutgoing.pause() }
                    activeOverlapOutgoingPaused = true
                    activeOverlapLastTickMs = 0L
                }
                return
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (activeOverlapOutgoingPaused) {
                dev.sonata.android.data.runCatchingUnit { activeOutgoing.play() }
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

            val overlapDuration = activeOverlapDurationMs.coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS)
            val (outGain, inGain) = computePeakSafeOverlapPair(
                elapsedMs = activeOverlapElapsedMs,
                durationMs = overlapDuration,
            )
            outgoingDspProcessor?.setCrossfadeMultiplier(outGain)
            activeDeck.dsp.setCrossfadeMultiplier(inGain)
            val progress = (activeOverlapElapsedMs.toFloat() / overlapDuration.toFloat()).coerceIn(0f, 1f)
            coordinator.updateMixingState(
                MixingVisualState(
                    active = true,
                    kind = activeOverlapKind,
                    outgoingTitle = activeOverlapOutgoingTitle,
                    incomingTitle = activeOverlapIncomingTitle,
                    progress = progress,
                    outBpm = activeOverlapOutBpm,
                    inBpm = activeOverlapInBpm,
                    tempoRatio = 1.0f,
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
                videoModeActive = cfg.videoModeActive,
            )
            activeDeck.dsp.setCrossfadeMultiplier(gain)
            if (elapsed >= crossfadeFadeInDurationMs.coerceAtLeast(1L)) {
                pendingCrossfadeFadeIn = false
                crossfadeFadeInDurationMs = 0L
                activeDeck.dsp.setCrossfadeMultiplier(1f)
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

        val staged = cfg.stagedCrossfadeNext

        // If staged track is explicitly bypassed (e.g. consecutive same album), let Media3 transition naturally.
        if (staged?.bypassed == true) {
            releaseStandbyDeck()
            if (crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken &&
                crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
            ) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                activeDeck.dsp.setCrossfadeMultiplier(1f)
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
            staged.overlapMs.coerceIn(
                CrossfadePolicy.MIN_OVERLAP_DURATION_MS,
                maxFractionWindowMs,
            )
        } else {
            plainWindowMs
        }
        val triggerThresholdPosMs = if (useAutomixCue) {
            staged.outCueMs.coerceIn(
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
                activeDeck.dsp.setCrossfadeMultiplier(1f)
            }
            return
        }

        val canAutoAdvance = coordinator.queueCallbacks.shouldAutoAdvanceOnEnd()
        if (position < triggerThresholdPosMs) {
            // Phase 1 pre-buffering: prepare standby player muted before triggerThresholdPosMs arrives.
            if (staged != null &&
                standbyFailedTrackId != staged.trackId &&
                canAutoAdvance
            ) {
                val currentStandby = standbyPlayer
                if (currentStandby == null || standbyPreparedTrackId != staged.trackId) {
                    prepareStandbyDeck(staged, playWhenReady = false)
                }
            }
            return
        }
        if (!canAutoAdvance) {
            releaseStandbyDeck()
            return
        }

        // Phase 2 dual-deck trigger / overlap path when next track is staged and not failed.
        if (staged != null && standbyFailedTrackId != staged.trackId) {
            val currentStandby = standbyPlayer
            if (currentStandby == null || standbyPreparedTrackId != staged.trackId) {
                prepareStandbyDeck(staged, playWhenReady = true)
                standbyTriggerWaitStartedMs = SystemClock.elapsedRealtime()
                activeDeck.dsp.setCrossfadeMultiplier(1f)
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
                    oldDeck = activeDeck,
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
                activeDeck.dsp.setCrossfadeMultiplier(1f)
                return
            }

            // Standby timed out after 3s: release it and fall back cleanly.
            Log.w(TAG, "Standby crossfade buffer timeout for track=${staged.trackId}; falling back")
            standbyFailedTrackId = staged.trackId
            releaseStandbyDeck()
        }

        // 4. Single-deck equal-power fallback when staged == null (or standby failed).
        stepSingleDeckCrossfadeFallback(activeDeck = activeDeck, remainingMs = remainingMs)
    }

    private fun prepareStandbyDeck(staged: StagedCrossfadeNext, playWhenReady: Boolean) {
        releaseStandbyDeck()
        val cfg = coordinator.engineConfig.value
        val (sbPlayer, sbProcessor) = deckPort.buildStandbyDeck()
        standbyPlayer = sbPlayer
        standbyDspProcessor = sbProcessor
        standbyPreparedTrackId = staged.trackId
        standbyPrepareStartedMs = SystemClock.elapsedRealtime()
        standbyTriggerWaitStartedMs = if (playWhenReady) standbyPrepareStartedMs else 0L
        standbyReplayGainTags = null

        sbProcessor.updateEqualizer(cfg.equalizerState)
        sbProcessor.updateNormalization(
            cfg.normalizationMode,
            1.0f,
        )
        sbProcessor.setSleepFadeMultiplier(cfg.sleepFadeMultiplier)
        sbProcessor.setCrossfadeMultiplier(0f)

        val baseSpeed = cfg.playbackSpeed.coerceIn(0.5f, 2.0f)
        if (baseSpeed != 1.0f) {
            dev.sonata.android.data.runCatchingUnit { sbPlayer.playbackParameters = PlaybackParameters(baseSpeed, 1.0f) }
        }
        sbPlayer.skipSilenceEnabled = if (cfg.videoModeActive) false else cfg.skipSilenceEnabled
        sbPlayer.repeatMode = Player.REPEAT_MODE_OFF
        sbPlayer.pauseAtEndOfMediaItems = !cfg.gaplessEnabled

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
        oldDeck: DeckHandle,
        newPlayer: ExoPlayer,
        staged: StagedCrossfadeNext,
        remainingMs: Long,
        windowMs: Long,
    ) {
        val newDsp = standbyDspProcessor ?: return
        val cachedTags = standbyReplayGainTags

        newPlayer.repeatMode = Player.REPEAT_MODE_OFF
        oldDeck.player.repeatMode = Player.REPEAT_MODE_OFF
        dev.sonata.android.data.runCatchingUnit { oldDeck.player.clearVideoSurface() }

        standbyPlayer = null
        standbyDspProcessor = null
        standbyPreparedTrackId = null
        standbyPrepareStartedMs = 0L
        standbyTriggerWaitStartedMs = 0L
        standbyFailedTrackId = null
        standbyReplayGainTags = null

        outgoingPlayer = oldDeck.player
        outgoingDspProcessor = oldDeck.dsp
        deckPort.promoteActiveDeck(DeckHandle(newPlayer, newDsp), oldDeck.player)

        crossfadeActiveItemToken += 1
        crossfadeFadeOutTriggeredToken = -1
        crossfadeAdvanceDispatchedToken = -1
        crossfadeFadeOutStartRemainingMs = 0L
        pendingCrossfadeFadeIn = false
        crossfadeFadeInDurationMs = 0L

        activeOverlapDurationMs = remainingMs
            .coerceIn(CrossfadePolicy.MIN_OVERLAP_DURATION_MS, windowMs.coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS))
        activeOverlapElapsedMs = 0L
        activeOverlapLastTickMs = SystemClock.elapsedRealtime()
        activeOverlapOutgoingPaused = false
        // Keep Media3 ExoPlayer off speech-oriented Sonic WSOLA during music mixes so overlapping
        // bass/percussion plays cleanly without warble, metallic flutter, or AudioTrack timestamp glitches.
        // DSP beat-looping is also not executed on Android, so report `beat_aligned_crossfade` honestly
        // instead of `loop_mix` while preserving real beat-aligned cue/overlap timestamps and BPMs.
        activeOverlapTempoRatio = 1.0f
        activeOverlapKind = when (staged.kind) {
            AndroidAutomixEngine.KIND_LOOP_MIX -> AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE
            "" -> if (staged.beatAligned) AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE else "crossfade"
            else -> staged.kind
        }
        activeOverlapOutgoingTitle = staged.outgoingTitle
        activeOverlapIncomingTitle = staged.incomingTitle
        activeOverlapOutBpm = staged.outBpm
        activeOverlapInBpm = staged.inBpm
        activeOverlapLoopBars = if (activeOverlapKind == AndroidAutomixEngine.KIND_LOOP_MIX) staged.loopBars else null

        coordinator.updateMixingState(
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

        oldDeck.dsp.setCrossfadeMultiplier(1f)
        newDsp.setCrossfadeMultiplier(0f)

        coordinator.clearStagedCrossfadeIfMatches(staged.trackId)

        val promotedItem = newPlayer.currentMediaItem ?: staged.mediaItem
        deckPort.onPromotedMediaItem(
            newPlayer = newPlayer,
            promotedItem = promotedItem,
            preserveActiveTempo = activeOverlapTempoRatio != 1.0f,
            cachedTags = cachedTags,
        )
        coordinator.queueCallbacks.onCrossfadeCommitted(staged.trackId)
    }

    private fun stepSingleDeckCrossfadeFallback(activeDeck: DeckHandle, remainingMs: Long) {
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
            videoModeActive = coordinator.engineConfig.value.videoModeActive,
        )
        activeDeck.dsp.setCrossfadeMultiplier(fadeOutGain)

        if ((remainingMs <= CROSSFADE_TAIL_MS || elapsedInWindow >= totalFadeOutMs) &&
            crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
        ) {
            crossfadeAdvanceDispatchedToken = crossfadeActiveItemToken
            pendingCrossfadeFadeIn = true
            crossfadeFadeInDurationMs = 0L
            deckPort.onEndedTransitionTriggeredByFallback()
            coordinator.queueCallbacks.onTrackEnded()
        }
    }

    private fun releaseStandbyDeck() {
        standbyPlayer?.let { sb ->
            dev.sonata.android.data.runCatchingUnit {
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
            dev.sonata.android.data.runCatchingUnit {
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
        if (activeOverlapTempoRatio != 1.0f) {
            activeOverlapTempoRatio = 1.0f
            dev.sonata.android.data.runCatchingUnit {
                deckPort.activeDeck()?.player?.playbackParameters = PlaybackParameters(
                    coordinator.engineConfig.value.playbackSpeed.coerceIn(0.5f, 2.0f),
                    1.0f,
                )
            }
        }
        coordinator.clearMixingState()
    }

    private fun finishActiveOverlap() {
        releaseOutgoingDeck()
        deckPort.activeDeck()?.dsp?.setCrossfadeMultiplier(1f)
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
