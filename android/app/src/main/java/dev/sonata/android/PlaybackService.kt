package dev.sonata.android

import dev.sonata.android.widget.WidgetControl
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.util.Log
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import dev.sonata.android.data.AudioPipelineBus
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.SmbAwareDataSourceFactory
import dev.sonata.android.data.SmbDataSourceFactory
import dev.sonata.android.data.parseHttpContentLength
import dev.sonata.android.data.parseHttpContentRangeTotal
import dev.sonata.android.playback.AudioOutputDeviceRouter
import dev.sonata.android.playback.UsbBitPerfectController
import dev.sonata.android.playback.UsbBitPerfectTelemetry
import dev.sonata.android.playback.evaluateAndroidBitPerfectState
import dev.sonata.android.playback.ChunkedDataSource
import dev.sonata.android.playback.ClientAwareHttpDataSourceFactory
import dev.sonata.android.playback.DualDeckCrossfadeController
import dev.sonata.android.playback.DualDeckHost
import dev.sonata.android.playback.EndedStateTransitionGuard
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.MediaPipelineStore
import dev.sonata.android.playback.migrateOrSanitizeBands
import dev.sonata.android.playback.MediaPipelineTelemetry
import dev.sonata.android.playback.ParsedReplayGainTags
import dev.sonata.android.playback.PlaybackSessionStore
import dev.sonata.android.playback.QueueAwarePlayer
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.SonataDspAudioProcessor
import dev.sonata.android.playback.SonataMediaSessionController
import dev.sonata.android.playback.extractReplayGainFromMedia3Metadata
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.SonataStringsResolver
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.log10

typealias MixingVisualState = dev.sonata.android.playback.MixingVisualState
typealias StagedCrossfadeNext = dev.sonata.android.playback.StagedCrossfadeNext
typealias CrossfadePhase = dev.sonata.android.playback.CrossfadePhase
typealias OutputDeviceKind = dev.sonata.android.playback.OutputDeviceKind
typealias RawOutputDevice = dev.sonata.android.playback.RawOutputDevice
typealias AudioOutputDeviceInfo = dev.sonata.android.playback.AudioOutputDeviceInfo

fun computeRaisedCosineTempoRatio(
    startRatio: Float,
    endRatio: Float,
    progress: Float,
): Float = dev.sonata.android.playback.computeRaisedCosineTempoRatio(startRatio, endRatio, progress)

fun clampCrossfadeSeconds(seconds: Int): Int =
    dev.sonata.android.playback.clampCrossfadeSeconds(seconds)

fun computeCrossfadeGain(
    phase: CrossfadePhase,
    elapsedMs: Long,
    durationMs: Long,
    videoModeActive: Boolean = false,
): Float = dev.sonata.android.playback.computeCrossfadeGain(phase, elapsedMs, durationMs, videoModeActive)

fun computeReplayGainLinearGain(
    mode: NormalizationMode,
    trackGainDb: Float?,
    albumGainDb: Float?,
    trackPeak: Float?,
    albumPeak: Float?,
): Float = dev.sonata.android.playback.computeReplayGainLinearGain(mode, trackGainDb, albumGainDb, trackPeak, albumPeak)

internal fun extractReplayGainFromTagPairs(
    pairs: Iterable<Pair<String, String>>,
) = dev.sonata.android.playback.extractReplayGainFromTagPairs(pairs)

fun classifyActiveOutputDevice(
    devices: List<RawOutputDevice>,
    strings: SonataStrings = SonataStringsResolver.current(),
): AudioOutputDeviceInfo = dev.sonata.android.playback.classifyActiveOutputDevice(devices, strings)

internal fun isTrustedMediaController(
    controllerPackage: String,
    controllerUid: Int,
    ownPackage: String,
    ownUid: Int,
    isNotificationController: Boolean,
    isAutomotiveController: Boolean,
    isAutoCompanionController: Boolean,
    isSystemTrustedForMediaControl: Boolean,
): Boolean = dev.sonata.android.playback.isTrustedMediaController(
    controllerPackage = controllerPackage,
    controllerUid = controllerUid,
    ownPackage = ownPackage,
    ownUid = ownUid,
    isNotificationController = isNotificationController,
    isAutomotiveController = isAutomotiveController,
    isAutoCompanionController = isAutoCompanionController,
    isSystemTrustedForMediaControl = isSystemTrustedForMediaControl,
)

internal object PlaybackQueueBridge {
    private val defaultFalse: () -> Boolean = { false }
    private val defaultRepeatOff: () -> Int = { Player.REPEAT_MODE_OFF }
    private val defaultUnit: () -> Unit = {}
    private val defaultStringUnit: (String) -> Unit = {}
    private val defaultLongUnit: (Long) -> Unit = {}
    private val defaultIntUnit: (Int) -> Unit = {}
    private val defaultBooleanUnit: (Boolean) -> Unit = {}

    @Volatile
    var canSkipNext: () -> Boolean = defaultFalse

    @Volatile
    var canSkipPrevious: () -> Boolean = defaultFalse

    @Volatile
    var shouldAutoAdvanceOnEnd: () -> Boolean = defaultFalse

    @Volatile
    var currentRepeatMode: () -> Int = defaultRepeatOff

    @Volatile
    var isSleepAtEndOfTrack: () -> Boolean = defaultFalse

    @Volatile
    var onRepeatModeChangedExternally: (Int) -> Unit = defaultIntUnit

    @Volatile
    var onSkipNext: () -> Unit = defaultUnit

    @Volatile
    var onSkipPrevious: () -> Unit = defaultUnit

    @Volatile
    var onTogglePlayPause: () -> Unit = defaultUnit

    @Volatile
    var onPlayFromEmpty: () -> Unit = defaultUnit

    @Volatile
    var onTrackEnded: () -> Unit = defaultUnit

    @Volatile
    var onPlayMediaId: (String) -> Unit = defaultStringUnit

    @Volatile
    var onCrossfadeCommitted: (String) -> Unit = defaultStringUnit

    @Volatile
    var onExternalSeek: (Long) -> Unit = defaultLongUnit

    @Volatile
    var onSetCurrentTrackLiked: (Boolean) -> Unit = defaultBooleanUnit

    @Volatile
    var onWidgetTrackAction: ((WidgetControl, String) -> Unit)? = null

    @Volatile
    var onFlushPlaybackSession: ((String, Long) -> Unit)? = null

    fun reset() {
        canSkipNext = defaultFalse
        canSkipPrevious = defaultFalse
        shouldAutoAdvanceOnEnd = defaultFalse
        currentRepeatMode = defaultRepeatOff
        isSleepAtEndOfTrack = defaultFalse
        onRepeatModeChangedExternally = defaultIntUnit
        onSkipNext = defaultUnit
        onSkipPrevious = defaultUnit
        onTogglePlayPause = defaultUnit
        onPlayFromEmpty = defaultUnit
        onTrackEnded = defaultUnit
        onPlayMediaId = defaultStringUnit
        onCrossfadeCommitted = defaultStringUnit
        onExternalSeek = defaultLongUnit
        onSetCurrentTrackLiked = defaultBooleanUnit
        onWidgetTrackAction = null
        onFlushPlaybackSession = null
    }

    fun hasActiveCallbacks(): Boolean {
        return canSkipNext !== defaultFalse ||
            canSkipPrevious !== defaultFalse ||
            shouldAutoAdvanceOnEnd !== defaultFalse ||
            currentRepeatMode !== defaultRepeatOff ||
            isSleepAtEndOfTrack !== defaultFalse ||
            onRepeatModeChangedExternally !== defaultIntUnit ||
            onSkipNext !== defaultUnit ||
            onSkipPrevious !== defaultUnit ||
            onTogglePlayPause !== defaultUnit ||
            onPlayFromEmpty !== defaultUnit ||
            onTrackEnded !== defaultUnit ||
            onPlayMediaId !== defaultStringUnit ||
            onCrossfadeCommitted !== defaultStringUnit ||
            onExternalSeek !== defaultLongUnit ||
            onSetCurrentTrackLiked !== defaultBooleanUnit
    }
}

/**
 * Thread-safe bridge for applying live playback settings (speed, skip silence, EQ,
 * loudness normalization, crossfade, and sleep fade gain) onto the active [PlaybackService].
 */
object PlaybackAudioBridge {
    @Volatile
    internal var activeService: PlaybackService? = null

    @Volatile
    private var playbackSpeed: Float = 1.0f

    @Volatile
    private var skipSilenceEnabled: Boolean = false

    @Volatile
    private var usbBitPerfectEnabled: Boolean = false

    @Volatile
    private var eqEnabled: Boolean = false

    @Volatile
    private var eqBandsDb: List<Float> = List(EqDefaults.BAND_COUNT) { 0f }

    @Volatile
    private var equalizerState: EqualizerState = EqualizerState()

    @Volatile
    private var normalizationMode: NormalizationMode = NormalizationMode.OFF

    @Volatile
    private var trackReplayGainDb: Float? = null

    @Volatile
    private var albumReplayGainDb: Float? = null

    @Volatile
    private var trackReplayPeak: Float? = null

    @Volatile
    private var albumReplayPeak: Float? = null

    @Volatile
    private var replayGainMediaId: String? = null

    @Volatile
    private var gaplessEnabled: Boolean = true

    @Volatile
    private var crossfadeEnabled: Boolean = false

    @Volatile
    private var crossfadeSeconds: Int = 4

    @Volatile
    private var sleepFadeMultiplier: Float = 1.0f

    @Volatile
    private var stagedCrossfadeNext: StagedCrossfadeNext? = null

    @Volatile
    var stopMusicOnClose: Boolean = false

    internal val autoBrowser = SonataAutoBrowser()

    fun registerAutoDataProvider(provider: SonataAutoBrowser.AutoDataProvider) {
        autoBrowser.dataProvider = provider
    }

    fun registerAutoStringsProvider(provider: () -> EcosystemStrings) {
        autoBrowser.stringsProvider = provider
        if (activeService == null) {
            SonataStringsResolver.registerProvider {
                when (provider().autoLikedMusic) {
                    "Beğenilen Müzikler" -> TurkishSonataStrings
                    "Понравившиеся" -> RussianSonataStrings
                    else -> EnglishSonataStrings
                }
            }
        }
    }

    fun clearAutoProviders() {
        autoBrowser.clearProviders()
    }

    private val _videoAspectRatio = MutableStateFlow(16f / 9f)
    val videoAspectRatio: StateFlow<Float> = _videoAspectRatio.asStateFlow()

    private val _mixingState = MutableStateFlow(MixingVisualState())
    val mixingState: StateFlow<MixingVisualState> = _mixingState.asStateFlow()

    internal fun updateMixingState(state: MixingVisualState) {
        if (_mixingState.value != state) {
            _mixingState.value = state
        }
    }

    internal fun clearMixingState() {
        val current = _mixingState.value
        if (current.active || current != MixingVisualState()) {
            _mixingState.value = MixingVisualState()
        }
    }

    private val _activeOutputDevice = MutableStateFlow(
        AudioOutputDeviceInfo(
            id = "speaker",
            label = SonataStringsResolver.current().eqDeviceKindSpeaker,
            kind = OutputDeviceKind.SPEAKER,
        ),
    )
    val activeOutputDevice: StateFlow<AudioOutputDeviceInfo> = _activeOutputDevice.asStateFlow()

    internal fun updateOutputDevice(info: AudioOutputDeviceInfo) {
        if (_activeOutputDevice.value != info) {
            _activeOutputDevice.value = info
        }
        val nextOutputPath = if (info.id != "speaker" && info.label.isNotBlank()) {
            "Media3 AudioTrack · ${info.label}"
        } else {
            "Media3 AudioTrack"
        }
        val nextTransport = if (info.transportLabel.isNotBlank() && info.label.isNotBlank() &&
            !info.transportLabel.equals(info.label, ignoreCase = true)
        ) {
            "${info.transportLabel} · ${info.label}"
        } else {
            info.transportLabel.ifBlank { info.label }
        }
        val nextHwProfile = info.hardwareProfileLabel
        AudioPipelineBus.update { current ->
            if (current.outputPath == nextOutputPath &&
                current.outputTransport == nextTransport &&
                current.outputHardwareProfile == nextHwProfile
            ) {
                current
            } else {
                current.copy(
                    outputPath = nextOutputPath,
                    outputTransport = nextTransport,
                    outputHardwareProfile = nextHwProfile,
                )
            }
        }
    }

    internal fun updateVideoAspectRatio(ratio: Float) {
        if (ratio.isFinite() && ratio > 0.1f) {
            _videoAspectRatio.value = ratio
        }
    }

    fun attachVideoTextureView(textureView: TextureView) {
        activeService?.attachVideoTextureViewInternal(textureView)
    }

    fun clearVideoTextureView(textureView: TextureView) {
        activeService?.clearVideoTextureViewInternal(textureView)
    }

    fun playVideoStream(
        videoUrl: String,
        audioUrl: String?,
        mediaItem: MediaItem,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ): Boolean = activeService?.playVideoStreamInternal(
        videoUrl = videoUrl,
        audioUrl = audioUrl,
        mediaItem = mediaItem,
        startPositionMs = startPositionMs,
        playWhenReady = playWhenReady,
    ) ?: false

    fun setVideoModePlayback(active: Boolean) {
        activeService?.setVideoModePlaybackInternal(active)
    }

    internal fun isSkipSilenceEnabled(): Boolean = skipSilenceEnabled

    internal fun currentPlaybackSpeed(): Float = playbackSpeed

    internal fun currentEqEnabled(): Boolean = equalizerState.enabled

    internal fun currentEqBandsDb(): List<Float> = equalizerState.bandsDb()

    internal fun currentEqualizerState(): EqualizerState = equalizerState

    internal fun currentNormalizationMode(): NormalizationMode = normalizationMode

    internal fun currentSleepFadeMultiplier(): Float = sleepFadeMultiplier

    fun applyPlaybackSpeed(speed: Float) {
        val clamped = if (speed.isFinite()) speed.coerceIn(0.5f, 2.0f) else 1.0f
        playbackSpeed = clamped
        AudioPipelineBus.update { it.copy(playbackSpeed = clamped) }
        activeService?.applyPlaybackSpeedInternal(clamped)
    }

    fun applySkipSilence(enabled: Boolean) {
        skipSilenceEnabled = enabled
        AudioPipelineBus.update { it.copy(skipSilenceActive = enabled) }
        activeService?.applySkipSilenceInternal(enabled)
    }

    fun applyUsbBitPerfect(enabled: Boolean) {
        usbBitPerfectEnabled = enabled
        AudioPipelineBus.update { it.copy(usbBitPerfectRequested = enabled) }
        activeService?.applyUsbBitPerfectInternal(enabled)
    }

    internal fun isUsbBitPerfectEnabled(): Boolean = usbBitPerfectEnabled

    fun applyEqualizer(enabled: Boolean, bandsDb: List<Float>) {
        val sanitized = migrateOrSanitizeBands(bandsDb)
        val next = equalizerState.copy(enabled = enabled).withBandGains(sanitized)
        applyEqualizer(next)
    }

    fun applyEqualizer(state: EqualizerState) {
        val clean = state.sanitized()
        equalizerState = clean
        eqEnabled = clean.enabled
        eqBandsDb = clean.bandsDb()
        AudioPipelineBus.update { it.copy(eqActive = clean.enabled) }
        activeService?.applyEqualizerInternal(clean)
    }

    fun setEqSpectrumEnabled(enabled: Boolean) {
        activeService?.setEqSpectrumEnabledInternal(enabled)
    }

    fun copyEqSpectrum(outBands: FloatArray) {
        val service = activeService
        if (service != null) {
            service.copyEqSpectrumInternal(outBands)
        } else {
            outBands.fill(0f)
        }
    }

    fun applyNormalizationMode(mode: NormalizationMode) {
        normalizationMode = mode
        val linear = computeReplayGainLinearGain(
            mode = mode,
            trackGainDb = trackReplayGainDb,
            albumGainDb = albumReplayGainDb,
            trackPeak = trackReplayPeak,
            albumPeak = albumReplayPeak,
        )
        val gainDb = computeReportedNormalizationGainDb(mode, linear)
        AudioPipelineBus.update {
            it.copy(
                loudnessNormActive = mode != NormalizationMode.OFF,
                normalizationMode = mode,
                normalizationGainDb = gainDb,
            )
        }
        activeService?.applyNormalizationInternal(mode, linear)
    }

    fun applyTrackReplayGain(
        trackGainDb: Float?,
        albumGainDb: Float?,
        trackPeak: Float?,
        albumPeak: Float?,
        mediaId: String? = null,
    ) {
        replayGainMediaId = mediaId
        trackReplayGainDb = trackGainDb?.takeIf { it.isFinite() }
        albumReplayGainDb = albumGainDb?.takeIf { it.isFinite() }
        trackReplayPeak = trackPeak?.takeIf { it.isFinite() && it > 0f }
        albumReplayPeak = albumPeak?.takeIf { it.isFinite() && it > 0f }
        val mode = normalizationMode
        val linear = computeReplayGainLinearGain(
            mode = mode,
            trackGainDb = trackReplayGainDb,
            albumGainDb = albumReplayGainDb,
            trackPeak = trackReplayPeak,
            albumPeak = albumReplayPeak,
        )
        val gainDb = computeReportedNormalizationGainDb(mode, linear)
        AudioPipelineBus.update {
            it.copy(
                loudnessNormActive = mode != NormalizationMode.OFF,
                normalizationMode = mode,
                normalizationGainDb = gainDb,
            )
        }
        activeService?.applyNormalizationInternal(mode, linear)
    }

    internal fun onMediaItemTransition(mediaId: String?) {
        if (mediaId != null && mediaId == replayGainMediaId) {
            return
        }
        replayGainMediaId = mediaId
        trackReplayGainDb = null
        albumReplayGainDb = null
        trackReplayPeak = null
        albumReplayPeak = null
        val mode = normalizationMode
        val gainDb = computeReportedNormalizationGainDb(mode, 1.0f)
        AudioPipelineBus.update {
            it.copy(
                loudnessNormActive = mode != NormalizationMode.OFF,
                normalizationMode = mode,
                normalizationGainDb = gainDb,
            )
        }
        activeService?.applyNormalizationInternal(mode, 1.0f)
    }

    internal fun refreshDynamicNormalizationGainDb() {
        if (normalizationMode != NormalizationMode.DYNAMIC) return
        val db = activeService?.currentNormalizationGainDb() ?: return
        AudioPipelineBus.update { current ->
            if (current.normalizationMode == NormalizationMode.DYNAMIC && current.normalizationGainDb != db) {
                current.copy(normalizationGainDb = db)
            } else {
                current
            }
        }
    }

    private fun computeReportedNormalizationGainDb(mode: NormalizationMode, linearGain: Float): Float? {
        return when (mode) {
            NormalizationMode.OFF -> null
            NormalizationMode.REPLAYGAIN_TRACK,
            NormalizationMode.REPLAYGAIN_ALBUM,
            -> {
                val hasTag = when (mode) {
                    NormalizationMode.REPLAYGAIN_TRACK -> trackReplayGainDb != null || albumReplayGainDb != null
                    NormalizationMode.REPLAYGAIN_ALBUM -> albumReplayGainDb != null || trackReplayGainDb != null
                    else -> false
                }
                if (!hasTag) {
                    null
                } else {
                    (20.0 * log10(linearGain.toDouble().coerceAtLeast(1e-4))).toFloat()
                        .takeIf { it.isFinite() }
                }
            }
            NormalizationMode.DYNAMIC -> activeService?.currentNormalizationGainDb()
        }
    }

    fun applyGapless(enabled: Boolean) {
        gaplessEnabled = enabled
        activeService?.applyGaplessInternal(enabled)
    }

    fun isGaplessEnabled(): Boolean = gaplessEnabled

    fun applyCrossfade(seconds: Int) {
        val clamped = clampCrossfadeSeconds(seconds)
        applyCrossfade(enabled = clamped > 0, seconds = clamped)
    }

    fun applyCrossfade(enabled: Boolean, seconds: Int) {
        val clamped = clampCrossfadeSeconds(seconds)
        val effectiveEnabled = enabled && clamped > 0
        val storedSeconds = if (clamped > 0) clamped else crossfadeSeconds.coerceIn(1, 12)
        crossfadeEnabled = effectiveEnabled
        crossfadeSeconds = storedSeconds
        AudioPipelineBus.update {
            it.copy(crossfadeSeconds = if (effectiveEnabled) storedSeconds else 0)
        }
        activeService?.applyCrossfadeInternal(effectiveEnabled, storedSeconds)
    }

    fun applySleepFadeMultiplier(multiplier: Float) {
        val clamped = if (multiplier.isFinite()) multiplier.coerceIn(0f, 1f) else 1f
        sleepFadeMultiplier = clamped
        activeService?.applySleepFadeMultiplierInternal(clamped)
    }

    fun stageCrossfadeNext(
        trackId: String?,
        mediaItem: MediaItem?,
        bypassed: Boolean,
        outCueMs: Long? = null,
        inCueMs: Long = 0L,
        overlapMs: Long? = null,
        tempoRatio: Float = 1.0f,
        beatAligned: Boolean = false,
        kind: String = "",
        outgoingTitle: String = "",
        incomingTitle: String = "",
        outBpm: Float? = null,
        inBpm: Float? = null,
        tempoRampStartRatio: Float = 1.0f,
        loopBars: Int? = null,
        loopStartMs: Long? = null,
        loopEndMs: Long? = null,
    ) {
        val cleanId = trackId?.trim()?.takeIf { it.isNotEmpty() }
        val safeTempoRatio = if (tempoRatio.isFinite()) tempoRatio.coerceIn(0.92f, 1.08f) else 1.0f
        val safeRampStart = if (tempoRampStartRatio.isFinite()) {
            tempoRampStartRatio.coerceIn(0.92f, 1.08f)
        } else {
            safeTempoRatio
        }
        val safeLoopStart = loopStartMs?.takeIf { it >= 0L }
        val safeLoopEnd = loopEndMs?.takeIf { safeLoopStart != null && it > safeLoopStart }
        val next = if (cleanId != null && mediaItem != null) {
            StagedCrossfadeNext(
                trackId = cleanId,
                mediaItem = mediaItem,
                bypassed = bypassed,
                outCueMs = outCueMs,
                inCueMs = inCueMs.coerceAtLeast(0L),
                overlapMs = overlapMs,
                tempoRatio = safeTempoRatio,
                beatAligned = beatAligned,
                kind = kind.trim(),
                outgoingTitle = outgoingTitle.trim(),
                incomingTitle = incomingTitle.trim(),
                outBpm = outBpm?.takeIf { it.isFinite() && it > 0f },
                inBpm = inBpm?.takeIf { it.isFinite() && it > 0f },
                tempoRampStartRatio = safeRampStart,
                loopBars = loopBars?.takeIf { it > 0 },
                loopStartMs = if (safeLoopEnd != null) safeLoopStart else null,
                loopEndMs = safeLoopEnd,
            )
        } else {
            null
        }
        stagedCrossfadeNext = next
        activeService?.onStagedCrossfadeNextUpdated(next)
    }

    internal fun currentStagedCrossfadeNext(): StagedCrossfadeNext? = stagedCrossfadeNext

    internal fun clearStagedCrossfadeIfMatches(trackId: String) {
        val current = stagedCrossfadeNext ?: return
        if (current.trackId == trackId) {
            stagedCrossfadeNext = null
        }
    }

    internal fun cancelActiveCrossfade() {
        activeService?.cancelActiveCrossfadeInternal()
    }

    internal fun clearEndedTransitionSuppression() {
        activeService?.clearEndedTransitionSuppressionInternal()
    }

    internal fun syncSingleItemRepeatMode() {
        activeService?.syncSingleItemRepeatModeInternal()
    }

    internal fun dispatchWidgetAction(action: String): Boolean {
        val service = activeService ?: return false
        return service.handleWidgetActionInternal(action)
    }

    private const val MAX_REGISTERED_STREAM_HEADERS = 64
    private val streamHeadersLock = Any()
    private val streamHeadersByUrl = object : LinkedHashMap<String, Map<String, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean {
            return size > MAX_REGISTERED_STREAM_HEADERS
        }
    }

    fun registerStreamHeaders(url: String, headers: Map<String, String>) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        val cleanHeaders = headers.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() }
            .associate { (k, v) -> k.trim() to v }
        synchronized(streamHeadersLock) {
            if (cleanHeaders.isEmpty()) {
                streamHeadersByUrl.remove(cleanUrl)
            } else {
                streamHeadersByUrl[cleanUrl] = cleanHeaders
            }
        }
    }

    fun headersForStreamUrl(url: String): Map<String, String> {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return emptyMap()
        synchronized(streamHeadersLock) {
            return streamHeadersByUrl[cleanUrl]?.toMap().orEmpty()
        }
    }

    fun clearStreamHeaders() {
        synchronized(streamHeadersLock) {
            streamHeadersByUrl.clear()
        }
    }

    internal fun syncAllTo(
        service: PlaybackService,
        preserveActiveTempo: Boolean = false,
    ) {
        val mode = normalizationMode
        val linear = computeReplayGainLinearGain(
            mode = mode,
            trackGainDb = trackReplayGainDb,
            albumGainDb = albumReplayGainDb,
            trackPeak = trackReplayPeak,
            albumPeak = albumReplayPeak,
        )
        val gainDb = computeReportedNormalizationGainDb(mode, linear)
        AudioPipelineBus.update { current ->
            val next = current.copy(
                playbackSpeed = playbackSpeed,
                skipSilenceActive = skipSilenceEnabled,
                eqActive = eqEnabled,
                loudnessNormActive = mode != NormalizationMode.OFF,
                normalizationMode = mode,
                normalizationGainDb = gainDb,
                crossfadeSeconds = if (crossfadeEnabled) crossfadeSeconds else 0,
            )
            if (next == current) current else next
        }
        if (!preserveActiveTempo && playbackSpeed != 1.0f) {
            service.applyPlaybackSpeedInternal(playbackSpeed)
        }
        if (skipSilenceEnabled) {
            service.applySkipSilenceInternal(true)
        }
        service.applyEqualizerInternal(equalizerState)
        service.applyNormalizationInternal(mode, linear)
        service.applyGaplessInternal(gaplessEnabled)
        service.applyCrossfadeInternal(crossfadeEnabled, crossfadeSeconds)
        service.applySleepFadeMultiplierInternal(sleepFadeMultiplier)
        service.applyUsbBitPerfectInternal(usbBitPerfectEnabled)
        service.refreshOutputDeviceInternal()
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {
    private var mediaSession: MediaLibrarySession? = null
    private var activeSessionPlayer: QueueAwarePlayer? = null
    private var exoPlayerInstance: ExoPlayer? = null
    private var videoSourceFactory: ProgressiveMediaSource.Factory? = null
    private var cachedSimpleCache: SimpleCache? = null
    private var sharedMediaDataSourceFactory: DataSource.Factory? = null
    private var attachedTextureView: TextureView? = null
    private var playerHandler: Handler? = null
    private var dspProcessor: SonataDspAudioProcessor? = null
    private var outputDeviceRouter: AudioOutputDeviceRouter? = null
    private var usbBitPerfectController: UsbBitPerfectController? = null
    private var activeUsbAudioDevice: android.media.AudioDeviceInfo? = null
    @Volatile
    private var usbBitPerfectEnabledFlag: Boolean = false
    @OptIn(UnstableApi::class)
    private var pipelineTelemetry: MediaPipelineTelemetry? = null
    @OptIn(UnstableApi::class)
    private var crossfadeController: DualDeckCrossfadeController? = null

    private val musicAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    @Volatile
    private var gaplessEnabledFlag: Boolean = true

    @Volatile
    private var videoModePlaybackActive: Boolean = false

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val endedTransitionGuard = EndedStateTransitionGuard()

    @Volatile
    private var isServiceDestroyed: Boolean = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        SonataStringsResolver.registerProvider { resolveAppSonataStrings(applicationContext) }
        pipelineTelemetry = MediaPipelineTelemetry(applicationContext, serviceScope)

        val chunkedHttpFactory = ChunkedDataSource.Factory(
            upstream = ClientAwareHttpDataSourceFactory(
                headersProvider = PlaybackAudioBridge::headersForStreamUrl,
                onContentBytesMeasured = ::onStreamContentBytesMeasured,
            ),
        )
        val upstreamFactory = DefaultDataSource.Factory(this, chunkedHttpFactory)
        videoSourceFactory = ProgressiveMediaSource.Factory(upstreamFactory)
        val simpleCache = getOrCreateCache(this)
        cachedSimpleCache = simpleCache
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory().setCache(simpleCache),
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        sharedMediaDataSourceFactory = SmbAwareDataSourceFactory(
            smbFactory = SmbDataSourceFactory(),
            fallbackFactory = cacheDataSourceFactory,
        )

        crossfadeController = DualDeckCrossfadeController(
            host = deckHost,
            findSelectedAudioFormat = { tracks ->
                pipelineTelemetry?.findSelectedAudioFormat(tracks)
            },
        )

        val (exoPlayer, processor) = buildDeckPlayer(handleAudioFocus = true)
        dspProcessor = processor
        exoPlayerInstance = exoPlayer
        playerHandler = Handler(exoPlayer.applicationLooper)

        usbBitPerfectController = UsbBitPerfectController(
            context = applicationContext,
            onTelemetryChanged = ::onUsbBitPerfectTelemetryChanged,
        ).also { controller ->
            controller.register(playerHandler)
        }

        outputDeviceRouter = AudioOutputDeviceRouter(
            context = applicationContext,
            onDeviceChanged = PlaybackAudioBridge::updateOutputDevice,
            onUsbDeviceChanged = ::onUsbAudioDeviceChanged,
        ).also { router ->
            router.register(playerHandler)
        }

        PlaybackAudioBridge.activeService = this
        PlaybackAudioBridge.syncAllTo(this)

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .build()
                .apply { setSmallIcon(NOTIFICATION_SMALL_ICON_RES) },
        )

        val sessionController = SonataMediaSessionController(
            ownPackage = packageName,
            autoBrowser = PlaybackAudioBridge.autoBrowser,
            onPlayMediaId = { mediaId -> PlaybackQueueBridge.onPlayMediaId(mediaId) },
            onSetCurrentTrackLiked = { liked -> PlaybackQueueBridge.onSetCurrentTrackLiked(liked) },
        )
        val sessionPlayer = createSessionPlayer(exoPlayer)
        activeSessionPlayer = sessionPlayer
        sessionPlayer.syncEngineRepeatMode()
        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            SESSION_ACTIVITY_REQUEST_CODE,
            buildSessionActivityIntent(this),
            SESSION_ACTIVITY_PENDING_INTENT_FLAGS,
        )
        mediaSession = MediaLibrarySession.Builder(this, sessionPlayer, sessionController.createCallback())
            .setSessionActivity(sessionActivityIntent)
            .build()
    }

    @OptIn(UnstableApi::class)
    private val deckHost by lazy { createCrossfadeHost() }

    /** Prepare off the active deck so a slow or unseekable source cannot rewind playback. */
    @OptIn(UnstableApi::class)
    internal suspend fun upgradePlayingItem(item: MediaItem, stillCurrent: () -> Boolean): Long? {
        val old = exoPlayerInstance ?: return null
        val original = old.currentMediaItem ?: return null
        fun eligible() = !isServiceDestroyed && !videoModePlaybackActive &&
            old === exoPlayerInstance && old.currentMediaItem == original &&
            original.mediaId == item.mediaId && old.playbackState != Player.STATE_ENDED &&
            !PlaybackAudioBridge.mixingState.value.active && stillCurrent()
        if (!eligible()) return null

        val (next, processor) = buildDeckPlayer(handleAudioFocus = false)
        val prepared = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) prepared.complete(true)
                if (playbackState == Player.STATE_ENDED) prepared.complete(false)
            }

            override fun onPlayerError(error: PlaybackException) {
                prepared.complete(false)
            }
        }
        next.addListener(listener)
        try {
            val initialPos = old.currentPosition.coerceAtLeast(0L)
            next.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
            next.setMediaItem(item, initialPos)
            next.prepare()
            if (kotlinx.coroutines.withTimeoutOrNull(15_000L) { prepared.await() } != true ||
                !eligible() || next.playerError != null || !next.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
            ) return null
            val position = old.currentPosition.coerceAtLeast(0L)
            if (position > 0 && !next.isCurrentMediaItemSeekable) return null
            if (next.duration != C.TIME_UNSET && position >= next.duration) return null

            // Sample again after buffering, including any user seek or pause during preparation,
            // and wait for the seek to land before promoting so FLAC never starts from 0:00.
            if (position > 0L && kotlin.math.abs(next.currentPosition - position) > 350L) {
                val seekReady = kotlinx.coroutines.CompletableDeferred<Boolean>()
                val seekListener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) seekReady.complete(true)
                        if (playbackState == Player.STATE_ENDED) seekReady.complete(false)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        seekReady.complete(false)
                    }
                }
                next.addListener(seekListener)
                try {
                    next.seekTo(position)
                    val settled = if (next.playbackState == Player.STATE_READY &&
                        kotlin.math.abs(next.currentPosition - position) <= 500L
                    ) {
                        true
                    } else {
                        kotlinx.coroutines.withTimeoutOrNull(8_000L) { seekReady.await() } == true
                    }
                    if (!settled || !eligible() || next.playerError != null) return null
                } finally {
                    next.removeListener(seekListener)
                }
            }

            val finalTarget = old.currentPosition.coerceAtLeast(0L)
            val landedPos = next.currentPosition.coerceAtLeast(0L)
            if (finalTarget > 2_500L && landedPos < finalTarget - 3_500L) {
                Log.w(
                    TAG,
                    "Skipping quality upgrade promotion to prevent rewind (target=${finalTarget}ms landed=${landedPos}ms seekable=${next.isCurrentMediaItemSeekable})",
                )
                return null
            }
            val committedPosition = if (finalTarget > 0L &&
                kotlin.math.abs(landedPos - finalTarget) in 1_201L..3_500L &&
                next.isCurrentMediaItemSeekable &&
                (next.duration == C.TIME_UNSET || finalTarget < next.duration)
            ) {
                next.seekTo(finalTarget)
                finalTarget
            } else {
                landedPos
            }

            val play = old.playWhenReady
            crossfadeController?.cancelActiveOverlap()
            val host = deckHost
            old.setAudioAttributes(musicAudioAttributes, false)
            next.setAudioAttributes(musicAudioAttributes, true)
            host.promoteActiveDeck(next, processor)
            try {
                old.pause()
                endedTransitionGuard.clear()
                crossfadeController?.onActiveMediaItemTransition(item)
                host.onPromotedMediaItem(next, item, false, null)
                next.playWhenReady = play
                crossfadeController?.onAfterPipelineTransition()
            } finally {
                old.release()
            }
            return committedPosition
        } finally {
            next.removeListener(listener)
            if (exoPlayerInstance !== next) next.release()
        }
    }

    @OptIn(UnstableApi::class)
    private fun createCrossfadeHost(): DualDeckHost = object : DualDeckHost {
        override fun getActivePlayer(): ExoPlayer? = exoPlayerInstance
        override fun getActiveDsp(): SonataDspAudioProcessor? = dspProcessor
        override fun promoteActiveDeck(newPlayer: ExoPlayer, newDsp: SonataDspAudioProcessor) {
            exoPlayerInstance = newPlayer
            dspProcessor = newDsp
        }
        override fun buildStandbyDeck(): Pair<ExoPlayer, SonataDspAudioProcessor> =
            buildDeckPlayer(handleAudioFocus = false)
        override fun getPlayerHandler(): Handler? = playerHandler
        override fun postOnPlayer(block: () -> Unit) = this@PlaybackService.postOnPlayer(block)
        override fun isDestroyed(): Boolean = isServiceDestroyed
        override fun isVideoModeActive(): Boolean = videoModePlaybackActive
        override fun isGaplessEnabled(): Boolean = gaplessEnabledFlag
        override fun getMusicAudioAttributes(): AudioAttributes = musicAudioAttributes
        override fun currentPlaybackSpeed(): Float = PlaybackAudioBridge.currentPlaybackSpeed()
        override fun isSkipSilenceEnabled(): Boolean = PlaybackAudioBridge.isSkipSilenceEnabled()
        override fun currentEqEnabled(): Boolean = PlaybackAudioBridge.currentEqEnabled()
        override fun currentEqBandsDb(): List<Float> = PlaybackAudioBridge.currentEqBandsDb()
        override fun currentEqualizerState(): EqualizerState = PlaybackAudioBridge.currentEqualizerState()
        override fun currentNormalizationMode(): NormalizationMode = PlaybackAudioBridge.currentNormalizationMode()
        override fun currentSleepFadeMultiplier(): Float = PlaybackAudioBridge.currentSleepFadeMultiplier()
        override fun currentStagedNext(): StagedCrossfadeNext? = PlaybackAudioBridge.currentStagedCrossfadeNext()
        override fun clearStagedIfMatches(trackId: String) = PlaybackAudioBridge.clearStagedCrossfadeIfMatches(trackId)
        override fun shouldAutoAdvanceOnEnd(): Boolean = PlaybackQueueBridge.shouldAutoAdvanceOnEnd()
        override fun onTrackEndedFallback() = PlaybackQueueBridge.onTrackEnded()
        override fun onCrossfadeCommitted(trackId: String) = PlaybackQueueBridge.onCrossfadeCommitted(trackId)
        override fun onMixingStateChanged(state: MixingVisualState) = PlaybackAudioBridge.updateMixingState(state)
        override fun clearMixingState() = PlaybackAudioBridge.clearMixingState()
        override fun onEndedTransitionTriggeredByFallback() {
            endedTransitionGuard.onUnderlyingPlaybackStateChanged(
                rawState = Player.STATE_ENDED,
                hasPendingNextTransition = true,
            )
        }
        override fun clearEndedTransitionGuard() = endedTransitionGuard.clear()
        override fun onPromotedMediaItem(
            newPlayer: ExoPlayer,
            promotedItem: MediaItem,
            preserveActiveTempo: Boolean,
            cachedTags: ParsedReplayGainTags?,
        ) {
            val sessionPlayer = createSessionPlayer(newPlayer)
            activeSessionPlayer = sessionPlayer
            sessionPlayer.syncEngineRepeatMode()
            mediaSession?.setPlayer(sessionPlayer)
            pipelineTelemetry?.resetPipelineForMediaItem(promotedItem)
            PlaybackAudioBridge.onMediaItemTransition(promotedItem.mediaId)
            PlaybackAudioBridge.syncAllTo(
                service = this@PlaybackService,
                preserveActiveTempo = preserveActiveTempo,
            )
            cachedSimpleCache?.let { cache ->
                pipelineTelemetry?.refreshFormatTelemetryIfPossible(newPlayer, cache)
            }
            val activeFormatTags = extractReplayGainFromMedia3Metadata(
                pipelineTelemetry?.findSelectedAudioFormat(newPlayer.currentTracks)?.metadata,
            )
            val effectiveTags = cachedTags ?: activeFormatTags
            if (effectiveTags != null) {
                PlaybackAudioBridge.applyTrackReplayGain(
                    trackGainDb = effectiveTags.trackGainDb,
                    albumGainDb = effectiveTags.albumGainDb,
                    trackPeak = effectiveTags.trackPeak,
                    albumPeak = effectiveTags.albumPeak,
                    mediaId = promotedItem.mediaId,
                )
            }
            dev.sonata.android.widget.SonataWidgetUpdater.onServicePlaybackChanged(
                applicationContext,
                newPlayer,
                movedPosition = true,
            )
        }
    }

    @OptIn(UnstableApi::class)
    private fun createSessionPlayer(delegate: ExoPlayer): QueueAwarePlayer =
        QueueAwarePlayer(
            delegate = delegate,
            endedTransitionGuard = endedTransitionGuard,
            canSkipNext = { PlaybackQueueBridge.canSkipNext() },
            canSkipPrevious = { PlaybackQueueBridge.canSkipPrevious() },
            onSkipNext = { PlaybackQueueBridge.onSkipNext() },
            onSkipPrevious = { PlaybackQueueBridge.onSkipPrevious() },
            onPlayFromEmpty = { PlaybackQueueBridge.onPlayFromEmpty() },
            initialRepeatMode = PlaybackQueueBridge.currentRepeatMode(),
            isSleepAtEndOfTrack = { PlaybackQueueBridge.isSleepAtEndOfTrack() },
            onLogicalRepeatModeChanged = { mode -> PlaybackQueueBridge.onRepeatModeChangedExternally(mode) },
            onPauseOverride = { crossfadeController?.handleOverlapPause() },
            onPlayOverride = { crossfadeController?.handleOverlapPlay() },
            onCancelOverlapOverride = { crossfadeController?.cancelActiveOverlap() },
            onSeekOverride = { positionMs ->
                crossfadeController?.onSeekKeepStandby()
                PlaybackQueueBridge.onExternalSeek(positionMs)
            },
        )

    @OptIn(UnstableApi::class)
    private fun createDeckLoadControl(): DefaultLoadControl =
        // Each ExoPlayer uses its own internal playback thread; Media3 forbids sharing a LoadControl across players.
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 350,
                /* bufferForPlaybackAfterRebufferMs = */ 800,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

    @OptIn(UnstableApi::class)
    private fun buildDeckPlayer(handleAudioFocus: Boolean): Pair<ExoPlayer, SonataDspAudioProcessor> {
        val processor = SonataDspAudioProcessor().apply {
            setBitPerfectBypass(usbBitPerfectEnabledFlag && activeUsbAudioDevice != null)
        }
        val preferIntegerPcmForBitPerfect = usbBitPerfectEnabledFlag && activeUsbAudioDevice != null
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(!preferIntegerPcmForBitPerfect)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(processor))
                    .build()
            }
        }.setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder,
            )
            if (mimeType.equals(MimeTypes.AUDIO_FLAC, ignoreCase = true) && codecs.size > 1) {
                codecs.sortedBy { info ->
                    when {
                        info.name.equals("c2.android.flac.decoder", ignoreCase = true) -> 0
                        info.name.startsWith("c2.android.", ignoreCase = true) -> 1
                        info.name.startsWith("OMX.google.", ignoreCase = true) -> 2
                        else -> 3
                    }
                }
            } else {
                codecs
            }
        }
        val simpleCache = cachedSimpleCache ?: getOrCreateCache(this).also { cachedSimpleCache = it }
        val dataSourceFactory = requireNotNull(sharedMediaDataSourceFactory)
        val extractorsFactory = androidx.media3.extractor.DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val loadControl = createDeckLoadControl()
        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(musicAudioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
        exoPlayer.pauseAtEndOfMediaItems = !gaplessEnabledFlag
        exoPlayer.addAnalyticsListener(createPipelineAnalyticsListener(exoPlayer, simpleCache))
        exoPlayer.addListener(createDeckPlayerListener(exoPlayer, simpleCache))
        return exoPlayer to processor
    }

    @OptIn(UnstableApi::class)
    private fun createDeckPlayerListener(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
    ): Player.Listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            crossfadeController?.onActiveMediaItemTransition(mediaItem)
            pipelineTelemetry?.resetPipelineForMediaItem(mediaItem)
            PlaybackAudioBridge.onMediaItemTransition(mediaItem?.mediaId)
            crossfadeController?.onAfterPipelineTransition()
        }

        override fun onMetadata(metadata: Metadata) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyMetadata(metadata)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            extractReplayGainFromMedia3Metadata(metadata)?.let { tags ->
                PlaybackAudioBridge.applyTrackReplayGain(
                    trackGainDb = tags.trackGainDb,
                    albumGainDb = tags.albumGainDb,
                    trackPeak = tags.trackPeak,
                    albumPeak = tags.albumPeak,
                    mediaId = exoPlayer.currentMediaItem?.mediaId,
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyTracksChanged(tracks)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            val activeFormat = pipelineTelemetry?.findSelectedAudioFormat(tracks)
            extractReplayGainFromMedia3Metadata(activeFormat?.metadata)?.let { tags ->
                PlaybackAudioBridge.applyTrackReplayGain(
                    trackGainDb = tags.trackGainDb,
                    albumGainDb = tags.albumGainDb,
                    trackPeak = tags.trackPeak,
                    albumPeak = tags.albumPeak,
                    mediaId = exoPlayer.currentMediaItem?.mediaId,
                )
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyPlaybackStateChanged(exoPlayer, playbackState)
                return
            }
            if (xf?.isOutgoingPlayer(exoPlayer) == true) {
                xf.onOutgoingPlaybackStateChanged(playbackState)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            val pendingAutoAdvance = playbackState == Player.STATE_ENDED &&
                exoPlayer.repeatMode != Player.REPEAT_MODE_ONE &&
                PlaybackQueueBridge.shouldAutoAdvanceOnEnd()
            val alreadyDispatchedByCrossfade = xf?.hasDispatchedCrossfadeAdvance() == true
            val suppressed = endedTransitionGuard.onUnderlyingPlaybackStateChanged(
                rawState = playbackState,
                hasPendingNextTransition = pendingAutoAdvance,
            )
            if (suppressed && !alreadyDispatchedByCrossfade) {
                Log.i(TAG, "STATE_ENDED with pending next track; keeping foreground service alive during transition")
                PlaybackQueueBridge.onTrackEnded()
            }
            if (playbackState == Player.STATE_READY) {
                pipelineTelemetry?.refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
            xf?.onActivePlaybackStateChanged(exoPlayer, playbackState)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyIsPlayingChanged(exoPlayer, isPlaying)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            xf?.onActiveIsPlayingChanged(exoPlayer, isPlaying)
        }

        private var widgetPositionMoved = false

        override fun onEvents(player: Player, events: Player.Events) {
            if (exoPlayer !== exoPlayerInstance) return
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                )
            ) {
                dev.sonata.android.widget.SonataWidgetUpdater.onServicePlaybackChanged(
                    applicationContext, player, movedPosition = widgetPositionMoved,
                )
                widgetPositionMoved = false
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            endedTransitionGuard.onPlayWhenReadyChanged(playWhenReady)
            crossfadeController?.onActivePlayWhenReadyChanged(exoPlayer, playWhenReady)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            widgetPositionMoved = widgetPositionMoved ||
                reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT ||
                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                crossfadeController?.onActiveSeekDiscontinuity()
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            crossfadeController?.onActiveRepeatModeChanged(repeatMode)
        }

        override fun onPlayerError(error: PlaybackException) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyPlayerError(error)
                return
            }
            if (xf?.isOutgoingPlayer(exoPlayer) == true) {
                xf.onOutgoingPlayerError(error)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            endedTransitionGuard.clear()
            xf?.resetCrossfadeState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (exoPlayer !== exoPlayerInstance) return
            if (videoSize.width > 0 && videoSize.height > 0) {
                val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                    videoSize.height.toFloat()
                PlaybackAudioBridge.updateVideoAspectRatio(ratio)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun createPipelineAnalyticsListener(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
    ): AnalyticsListener = object : AnalyticsListener {
        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            pipelineTelemetry?.publishDecoderInitialized(exoPlayer, decoderName)
        }

        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            pipelineTelemetry?.publishAudioTrackInitialized(exoPlayer, audioTrackConfig)
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            val telemetry = pipelineTelemetry ?: return
            telemetry.publishFormatTelemetry(
                exoPlayer = exoPlayer,
                simpleCache = simpleCache,
                tracksFormat = telemetry.findSelectedAudioFormat(exoPlayer.currentTracks),
                decoderFormat = format,
            )
            renegotiateUsbBitPerfect()
        }

        override fun onTracksChanged(
            eventTime: AnalyticsListener.EventTime,
            tracks: Tracks,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            val telemetry = pipelineTelemetry ?: return
            val activeFormat = telemetry.findSelectedAudioFormat(tracks)
            val decoderFormat = exoPlayer.audioFormat
            if (activeFormat != null || decoderFormat != null) {
                telemetry.publishFormatTelemetry(
                    exoPlayer = exoPlayer,
                    simpleCache = simpleCache,
                    tracksFormat = activeFormat,
                    decoderFormat = decoderFormat,
                )
            } else {
                telemetry.publishSourceOnly(exoPlayer, simpleCache)
            }
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            if (mediaLoadData.dataType != C.DATA_TYPE_MEDIA) return
            val uriString = exoPlayer.currentMediaItem?.localConfiguration?.uri?.toString()
                ?: loadEventInfo.uri.toString()
            if (uriString.isBlank()) return
            val rangeTotal = parseHttpContentRangeTotal(loadEventInfo.responseHeaders)
            val spec = loadEventInfo.dataSpec
            val isFullRequest = spec.position == 0L &&
                spec.length == C.LENGTH_UNSET.toLong() &&
                !spec.uri.toString().contains("range=", ignoreCase = true)
            val headerLength = if (isFullRequest) {
                parseHttpContentLength(loadEventInfo.responseHeaders)
            } else {
                0L
            }
            val totalBytes = when {
                rangeTotal > 0L -> rangeTotal
                headerLength > 0L -> headerLength
                else -> 0L
            }
            if (totalBytes > 0L) {
                onStreamContentBytesMeasured(uriString, totalBytes)
            }
            if (isFullRequest && loadEventInfo.bytesLoaded > 0L) {
                MediaPipelineStore.recordCompletedLoadBytes(uriString, loadEventInfo.bytesLoaded)
            }
            if (AudioPipelineBus.info.value.bitrateKbps <= 0) {
                pipelineTelemetry?.refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
        }

        override fun onIsPlayingChanged(
            eventTime: AnalyticsListener.EventTime,
            isPlaying: Boolean,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            pipelineTelemetry?.publishSourceOnly(exoPlayer, simpleCache)
            if (isPlaying && AudioPipelineBus.info.value.bitrateKbps <= 0) {
                pipelineTelemetry?.refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
        }

        override fun onAudioSessionIdChanged(
            eventTime: AnalyticsListener.EventTime,
            audioSessionId: Int,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET && audioSessionId > 0) {
                PlaybackAudioBridge.syncAllTo(this@PlaybackService)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun refreshBitrateIfMissing() {
        postOnPlayer {
            val player = exoPlayerInstance ?: return@postOnPlayer
            pipelineTelemetry?.refreshFormatTelemetryIfPossible(player, getOrCreateCache(this))
        }
    }

    @OptIn(UnstableApi::class)
    private fun onStreamContentBytesMeasured(uri: String, bytes: Long) {
        MediaPipelineStore.recordMeasuredContentBytes(uri, bytes) {
            refreshBitrateIfMissing()
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applyPlaybackSpeedInternal(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        postOnPlayer {
            runCatching { exoPlayerInstance?.setPlaybackSpeed(clamped) }
            crossfadeController?.applyPlaybackSpeed(clamped)
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applySkipSilenceInternal(enabled: Boolean) {
        postOnPlayer {
            val effective = if (videoModePlaybackActive) false else enabled
            runCatching { exoPlayerInstance?.skipSilenceEnabled = effective }
            crossfadeController?.applySkipSilence(effective)
        }
    }

    @OptIn(UnstableApi::class)
    internal fun setVideoModePlaybackInternal(active: Boolean) {
        videoModePlaybackActive = active
        postOnPlayer {
            val player = exoPlayerInstance ?: return@postOnPlayer
            runCatching {
                player.skipSilenceEnabled = if (active) false else PlaybackAudioBridge.isSkipSilenceEnabled()
                if (!active) {
                    player.clearVideoSurface()
                }
                crossfadeController?.onVideoModeChanged(active)
            }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applyGaplessInternal(enabled: Boolean) {
        gaplessEnabledFlag = enabled
        postOnPlayer {
            runCatching { exoPlayerInstance?.pauseAtEndOfMediaItems = !enabled }
            crossfadeController?.applyGapless(enabled)
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applyEqualizerInternal(state: EqualizerState) {
        dspProcessor?.updateEqualizer(state)
        crossfadeController?.applyEqualizer(state)
    }

    @OptIn(UnstableApi::class)
    internal fun applyEqualizerInternal(enabled: Boolean, bandsDb: List<Float>) {
        dspProcessor?.updateEqualizer(enabled, bandsDb)
        crossfadeController?.applyEqualizer(enabled, bandsDb)
    }

    @OptIn(UnstableApi::class)
    internal fun setEqSpectrumEnabledInternal(enabled: Boolean) {
        dspProcessor?.setSpectrumEnabled(enabled)
    }

    @OptIn(UnstableApi::class)
    internal fun copyEqSpectrumInternal(outBands: FloatArray) {
        val proc = dspProcessor
        if (proc != null) {
            proc.copySpectrum(outBands)
        } else {
            outBands.fill(0f)
        }
    }

    internal fun applyNormalizationInternal(mode: NormalizationMode, replayGainLinear: Float) {
        dspProcessor?.updateNormalization(mode, replayGainLinear)
    }

    internal fun refreshOutputDeviceInternal() {
        outputDeviceRouter?.refreshCurrent()
    }

    @OptIn(UnstableApi::class)
    internal fun applyUsbBitPerfectInternal(enabled: Boolean) {
        usbBitPerfectEnabledFlag = enabled
        postOnPlayer {
            val usbDev = activeUsbAudioDevice
            val bypassDsp = enabled && usbDev != null
            dspProcessor?.setBitPerfectBypass(bypassDsp)
            val player = exoPlayerInstance
            if (player != null) {
                runCatching {
                    player.setPreferredAudioDevice(if (enabled) usbDev else null)
                }
                if (bypassDsp) {
                    runCatching {
                        player.skipSilenceEnabled = false
                        player.setPlaybackSpeed(1.0f)
                    }
                } else {
                    runCatching {
                        player.skipSilenceEnabled = PlaybackAudioBridge.isSkipSilenceEnabled()
                        player.setPlaybackSpeed(PlaybackAudioBridge.currentPlaybackSpeed())
                    }
                }
            }
            renegotiateUsbBitPerfect()
        }
    }

    @OptIn(UnstableApi::class)
    private fun onUsbAudioDeviceChanged(usbDevice: android.media.AudioDeviceInfo?) {
        val hadUsb = activeUsbAudioDevice != null
        activeUsbAudioDevice = usbDevice
        val player = exoPlayerInstance
        if (hadUsb && usbDevice == null && usbBitPerfectEnabledFlag && player?.isPlaying == true) {
            // Unplug safety: pause playback so headphone/DAC volume never blasts phone speakers.
            runCatching { player.pause() }
        }
        if (player != null) {
            runCatching {
                player.setPreferredAudioDevice(if (usbBitPerfectEnabledFlag) usbDevice else null)
            }
        }
        dspProcessor?.setBitPerfectBypass(usbBitPerfectEnabledFlag && usbDevice != null)
        renegotiateUsbBitPerfect()
    }

    private fun renegotiateUsbBitPerfect() {
        val controller = usbBitPerfectController ?: return
        val pipeline = AudioPipelineBus.info.value
        controller.negotiate(
            usbDevice = activeUsbAudioDevice,
            enabled = usbBitPerfectEnabledFlag,
            sampleRateHz = pipeline.sampleRateHz,
            bitDepthBits = pipeline.bitDepthBits,
            channelCount = pipeline.channelCount,
        )
    }

    private fun onUsbBitPerfectTelemetryChanged(telemetry: UsbBitPerfectTelemetry) {
        AudioPipelineBus.update { current ->
            val outputRate = telemetry.negotiatedSampleRateHz.takeIf { it > 0 }
                ?: current.audioTrackSampleRateHz.takeIf { it > 0 }
                ?: current.sampleRateHz
            val nextState = evaluateAndroidBitPerfectState(
                bitPerfectRequested = telemetry.requested,
                apiLevel = android.os.Build.VERSION.SDK_INT,
                usbDacConnected = telemetry.usbDacConnected,
                negotiatedBitPerfect = telemetry.negotiatedBitPerfect,
                bitTransparentDsp = current.isBitTransparentDsp || (telemetry.requested && telemetry.usbDacConnected),
                sourceSampleRateHz = current.sampleRateHz,
                outputSampleRateHz = outputRate,
            )
            current.copy(
                usbBitPerfectRequested = telemetry.requested,
                usbBitPerfectActive = telemetry.negotiatedBitPerfect,
                usbDacConnected = telemetry.usbDacConnected,
                bitPerfectState = nextState,
                negotiatedMixerSampleRateHz = telemetry.negotiatedSampleRateHz,
            )
        }
    }

    internal fun currentNormalizationGainDb(): Float? = dspProcessor?.currentNormalizationGainDb()

    @OptIn(UnstableApi::class)
    internal fun applyCrossfadeInternal(enabled: Boolean, seconds: Int) {
        crossfadeController?.applyCrossfade(enabled, seconds)
    }

    @OptIn(UnstableApi::class)
    internal fun applySleepFadeMultiplierInternal(multiplier: Float) {
        dspProcessor?.setSleepFadeMultiplier(multiplier)
        crossfadeController?.applySleepFadeMultiplier(multiplier)
    }

    @OptIn(UnstableApi::class)
    internal fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?) {
        crossfadeController?.onStagedCrossfadeNextUpdated(next)
    }

    @OptIn(UnstableApi::class)
    internal fun cancelActiveCrossfadeInternal() {
        crossfadeController?.cancelActiveCrossfade()
    }

    @OptIn(UnstableApi::class)
    internal fun clearEndedTransitionSuppressionInternal() {
        endedTransitionGuard.clear()
        crossfadeController?.clearEndedTransitionSuppression()
    }

    @OptIn(UnstableApi::class)
    internal fun syncSingleItemRepeatModeInternal() {
        postOnPlayer {
            activeSessionPlayer?.syncEngineRepeatMode()
        }
    }

    internal fun attachVideoTextureViewInternal(textureView: TextureView) {
        attachedTextureView = textureView
        postOnPlayer {
            exoPlayerInstance?.setVideoTextureView(textureView)
        }
    }

    internal fun clearVideoTextureViewInternal(textureView: TextureView) {
        if (attachedTextureView === textureView) {
            attachedTextureView = null
        }
        postOnPlayer {
            exoPlayerInstance?.clearVideoTextureView(textureView)
        }
    }

    @OptIn(UnstableApi::class)
    internal fun playVideoStreamInternal(
        videoUrl: String,
        audioUrl: String?,
        mediaItem: MediaItem,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ): Boolean {
        val player = exoPlayerInstance ?: return false
        val factory = videoSourceFactory ?: return false
        videoModePlaybackActive = true
        postOnPlayer {
            crossfadeController?.resetCrossfadeState()
            player.skipSilenceEnabled = false
            val videoItem = mediaItem.buildUpon()
                .setUri(videoUrl)
                .build()
            val videoSource = factory.createMediaSource(videoItem)
            val combinedSource = if (!audioUrl.isNullOrBlank()) {
                val audioSource = factory.createMediaSource(MediaItem.fromUri(audioUrl))
                MergingMediaSource(true, videoSource, audioSource)
            } else {
                videoSource
            }
            attachedTextureView?.let { tv ->
                player.setVideoTextureView(tv)
            }
            player.setMediaSource(combinedSource, startPositionMs.coerceAtLeast(0L))
            player.prepare()
            player.playWhenReady = playWhenReady
        }
        return true
    }

    @OptIn(UnstableApi::class)
    internal fun handleWidgetActionInternal(action: String): Boolean {
        if (isServiceDestroyed) return false
        val sessionPlayer = activeSessionPlayer ?: return false
        postOnPlayer {
            when (action) {
                dev.sonata.android.widget.SonataWidgetActionReceiver.ACTION_PLAY_PAUSE -> {
                    if (sessionPlayer.isPlaying) {
                        sessionPlayer.pause()
                    } else {
                        if (sessionPlayer.playbackState == Player.STATE_ENDED) {
                            sessionPlayer.seekTo(0L)
                        }
                        sessionPlayer.play()
                    }
                }
                dev.sonata.android.widget.SonataWidgetActionReceiver.ACTION_NEXT -> {
                    if (sessionPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) ||
                        PlaybackQueueBridge.canSkipNext()
                    ) {
                        sessionPlayer.seekToNext()
                    }
                }
                dev.sonata.android.widget.SonataWidgetActionReceiver.ACTION_PREVIOUS -> {
                    if (sessionPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) ||
                        PlaybackQueueBridge.canSkipPrevious()
                    ) {
                        sessionPlayer.seekToPrevious()
                    }
                }
            }
        }
        return true
    }

    private fun postOnPlayer(block: () -> Unit) {
        if (isServiceDestroyed) return
        val handler = playerHandler ?: return
        if (handler.looper.isCurrentThread) {
            if (!isServiceDestroyed && exoPlayerInstance != null) {
                runCatching { block() }
            }
        } else {
            handler.post {
                if (!isServiceDestroyed && exoPlayerInstance != null) {
                    runCatching { block() }
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        val activeMediaId = player?.currentMediaItem?.mediaId.orEmpty()
        val positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        if (activeMediaId.isNotBlank()) {
            val flush = PlaybackQueueBridge.onFlushPlaybackSession
            if (flush != null) {
                flush(activeMediaId, positionMs)
            } else {
                val appFilesDir = applicationContext.filesDir
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    PlaybackSessionStore.updateSavedPosition(
                        PlaybackSessionStore.sessionFile(appFilesDir),
                        activeMediaId,
                        positionMs,
                    )
                }
            }
        }
        if (PlaybackAudioBridge.stopMusicOnClose) {
            runCatching {
                player?.pause()
                player?.stop()
            }
            stopSelf()
            return
        }
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    @OptIn(UnstableApi::class)
    override fun onDestroy() {
        isServiceDestroyed = true
        endedTransitionGuard.clear()
        crossfadeController?.releaseOnDestroy()
        crossfadeController = null
        dspProcessor?.updateNormalization(NormalizationMode.OFF, 1.0f)
        dspProcessor?.setCrossfadeMultiplier(1f)
        dspProcessor?.setSleepFadeMultiplier(1f)
        dspProcessor = null
        serviceScope.cancel()
        if (PlaybackAudioBridge.activeService === this) {
            PlaybackAudioBridge.activeService = null
        }
        dev.sonata.android.widget.SonataWidgetUpdater.onServicePlaybackChanged(applicationContext, null)
        SonataStringsResolver.clearProvider()
        outputDeviceRouter?.unregister()
        outputDeviceRouter = null
        usbBitPerfectController?.release()
        usbBitPerfectController = null
        activeUsbAudioDevice = null
        pipelineTelemetry = null
        playerHandler?.removeCallbacksAndMessages(null)
        playerHandler = null
        val activePlayer = exoPlayerInstance
        exoPlayerInstance = null
        activeSessionPlayer = null
        mediaSession?.run {
            runCatching { release() }
        }
        mediaSession = null
        runCatching {
            activePlayer?.stop()
            activePlayer?.release()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SonataPlayback"
        internal const val SESSION_ACTIVITY_REQUEST_CODE = 1001
        internal const val SESSION_ACTIVITY_INTENT_FLAGS =
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        internal const val SESSION_ACTIVITY_PENDING_INTENT_FLAGS =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        internal val NOTIFICATION_SMALL_ICON_RES: Int = R.drawable.ic_sonata_moon

        internal fun buildSessionActivityIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = SESSION_ACTIVITY_INTENT_FLAGS
            }

        internal fun recordMeasuredContentBytes(uri: String, bytes: Long) {
            MediaPipelineStore.recordMeasuredContentBytes(uri, bytes) {
                PlaybackAudioBridge.activeService?.refreshBitrateIfMissing()
            }
        }

        internal fun resolvePipelineSourceLabel(mediaId: String, uriString: String): String =
            MediaPipelineStore.resolvePipelineSourceLabel(mediaId, uriString)

        @OptIn(UnstableApi::class)
        fun getOrCreateCache(context: Context): SimpleCache =
            MediaPipelineStore.getOrCreateCache(context)

        @OptIn(UnstableApi::class)
        fun evictCacheKey(cacheKey: String) {
            MediaPipelineStore.evictCacheKey(cacheKey)
        }

        @OptIn(UnstableApi::class)
        fun clearMediaCache(context: Context) {
            MediaPipelineStore.clearMediaCache(context)
        }
    }
}
