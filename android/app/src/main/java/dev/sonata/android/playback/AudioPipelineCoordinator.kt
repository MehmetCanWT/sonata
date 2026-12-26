package dev.sonata.android.playback

import android.os.Build
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.formatMeasuredAudioBadge
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.SonataStringsResolver
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.widget.WidgetControl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.log10

/**
 * Immutable per-track ReplayGain tag snapshot used by [AudioEngineConfig] and [AudioPipelineReducer].
 */
@Immutable
data class ReplayGainState(
    val mediaId: String? = null,
    val trackGainDb: Float? = null,
    val albumGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumPeak: Float? = null,
) {
    fun linearGainFor(mode: NormalizationMode): Float = computeReplayGainLinearGain(
        mode = mode,
        trackGainDb = trackGainDb,
        albumGainDb = albumGainDb,
        trackPeak = trackPeak,
        albumPeak = albumPeak,
    )

    fun hasTagsFor(mode: NormalizationMode): Boolean = when (mode) {
        NormalizationMode.REPLAYGAIN_TRACK -> trackGainDb != null || albumGainDb != null
        NormalizationMode.REPLAYGAIN_ALBUM -> albumGainDb != null || trackGainDb != null
        NormalizationMode.OFF,
        NormalizationMode.DYNAMIC,
        -> false
    }
}

/**
 * Immutable atomic configuration snapshot replacing scattered volatile playback bridge fields.
 */
@Immutable
data class AudioEngineConfig(
    val playbackSpeed: Float = 1.0f,
    val skipSilenceEnabled: Boolean = false,
    val usbBitPerfectEnabled: Boolean = false,
    val equalizerState: EqualizerState = EqualizerState(),
    val normalizationMode: NormalizationMode = NormalizationMode.OFF,
    val replayGain: ReplayGainState = ReplayGainState(),
    val gaplessEnabled: Boolean = true,
    val crossfadeEnabled: Boolean = false,
    val crossfadeSeconds: Int = 4,
    val sleepFadeMultiplier: Float = 1.0f,
    val stagedCrossfadeNext: StagedCrossfadeNext? = null,
    val stopMusicOnClose: Boolean = false,
    val videoModeActive: Boolean = false,
) {
    val effectiveCrossfadeSeconds: Int
        get() = if (crossfadeEnabled) crossfadeSeconds else 0
}

/**
 * Atomic immutable bundle of queue/session callbacks shared between the ViewModel queue controller,
 * MediaSession/Auto controllers, widgets, and [PlaybackService].
 */
@OptIn(UnstableApi::class)
internal data class QueueCallbacks(
    val canSkipNext: () -> Boolean = DEFAULT_FALSE,
    val canSkipPrevious: () -> Boolean = DEFAULT_FALSE,
    val shouldAutoAdvanceOnEnd: () -> Boolean = DEFAULT_FALSE,
    val currentRepeatMode: () -> Int = DEFAULT_REPEAT_OFF,
    val isSleepAtEndOfTrack: () -> Boolean = DEFAULT_FALSE,
    val onRepeatModeChangedExternally: (Int) -> Unit = DEFAULT_INT_UNIT,
    val onSkipNext: () -> Unit = DEFAULT_UNIT,
    val onSkipPrevious: () -> Unit = DEFAULT_UNIT,
    val onTogglePlayPause: () -> Unit = DEFAULT_UNIT,
    val onPlayFromEmpty: () -> Unit = DEFAULT_UNIT,
    val onTrackEnded: () -> Unit = DEFAULT_UNIT,
    val onPlayMediaId: (String) -> Unit = DEFAULT_STRING_UNIT,
    val onCrossfadeCommitted: (String) -> Unit = DEFAULT_STRING_UNIT,
    val onExternalSeek: (Long) -> Unit = DEFAULT_LONG_UNIT,
    val onSetCurrentTrackLiked: (Boolean) -> Unit = DEFAULT_BOOLEAN_UNIT,
    val onToggleShuffle: () -> Unit = DEFAULT_UNIT,
    val onCycleRepeat: () -> Unit = DEFAULT_UNIT,
    val onStartRadio: () -> Unit = DEFAULT_UNIT,
    val onDislikeCurrentTrack: () -> Unit = DEFAULT_UNIT,
    val onPlayAutoAction: ((mediaId: String, asDjSet: Boolean) -> Unit)? = null,
    val onVoiceSearch: (suspend (VoiceRequest, String?) -> VoiceSearchOutcome)? = null,
    val onToggleCarLyrics: ((carEnabled: Boolean, phoneEnabled: Boolean) -> Unit)? = null,
    val carPreferences: dev.sonata.android.data.SonataPreferences? = null,
    val activeTrack: () -> uniffi.sonata_android.AndroidTrack? = { null },
    val currentLyrics: (String) -> List<uniffi.sonata_android.AndroidLyricLine> = { emptyList() },
    val lyricOffsetMs: (String) -> Long = { 0L },
    val onWidgetTrackAction: ((WidgetControl, String) -> Unit)? = null,
    val onFlushPlaybackSession: ((String, Long) -> Unit)? = null,
    val onPlaybackResumption: (suspend (isForPlayback: Boolean) -> androidx.media3.session.MediaSession.MediaItemsWithStartPosition?)? = null,
) {
    val isActive: Boolean
        get() = this != EMPTY

    companion object {
        private val DEFAULT_FALSE: () -> Boolean = { false }
        private val DEFAULT_REPEAT_OFF: () -> Int = { Player.REPEAT_MODE_OFF }
        private val DEFAULT_UNIT: () -> Unit = {}
        private val DEFAULT_STRING_UNIT: (String) -> Unit = {}
        private val DEFAULT_LONG_UNIT: (Long) -> Unit = {}
        private val DEFAULT_INT_UNIT: (Int) -> Unit = {}
        private val DEFAULT_BOOLEAN_UNIT: (Boolean) -> Unit = {}

        val EMPTY: QueueCallbacks = QueueCallbacks()
    }
}

/**
 * Attachment seam implemented by `PlaybackService` so [AudioPipelineCoordinator] pushes
 * engine config changes and invokes service-owned ExoPlayer/AudioTrack operations cleanly.
 */
@OptIn(UnstableApi::class)
interface AudioServicePort {
    fun carPlaybackPositionMs(trackId: String): Long? = null
    fun attachVideoTextureViewInternal(textureView: TextureView)
    fun clearVideoTextureViewInternal(textureView: TextureView)
    fun playVideoStreamInternal(
        videoUrl: String,
        audioUrl: String?,
        mediaItem: MediaItem,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ): Boolean

    fun setVideoModePlaybackInternal(active: Boolean)
    fun applyPlaybackSpeedInternal(speed: Float)
    fun applySkipSilenceInternal(enabled: Boolean)
    fun applyUsbBitPerfectInternal(enabled: Boolean)
    fun applyEqualizerInternal(state: EqualizerState)
    fun setEqSpectrumEnabledInternal(enabled: Boolean)
    fun copyEqSpectrumInternal(outBands: FloatArray)
    fun applyNormalizationInternal(mode: NormalizationMode, replayGainLinear: Float)
    fun currentNormalizationGainDb(): Float?
    fun applyGaplessInternal(enabled: Boolean)
    fun applyCrossfadeInternal(enabled: Boolean, seconds: Int)
    fun applySleepFadeMultiplierInternal(multiplier: Float)
    fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?)
    fun cancelActiveCrossfadeInternal()
    fun clearEndedTransitionSuppressionInternal()
    fun syncSingleItemRepeatModeInternal()
    fun handleWidgetActionInternal(action: String): Boolean
    fun refreshOutputDeviceInternal()
    fun refreshBitrateIfMissing()
    suspend fun upgradePlayingItem(item: MediaItem, stillCurrent: () -> Boolean): Long?
}

/**
 * Closed set of state transitions for [AudioPipelineReducer].
 */
@OptIn(UnstableApi::class)
sealed interface AudioPipelineEvent {
    data class ConfigUpdated(
        val dynamicNormalizationGainDb: Float? = null,
    ) : AudioPipelineEvent

    data class OutputDeviceChanged(
        val device: AudioOutputDeviceInfo,
    ) : AudioPipelineEvent

    data class MediaItemTransition(
        val mediaId: String?,
        val sourceLabel: String,
        val fromOfflineDownload: Boolean,
    ) : AudioPipelineEvent

    data class SourceUpdated(
        val mediaId: String,
        val sourceLabel: String,
        val fromCache: Boolean,
        val fromOfflineDownload: Boolean,
    ) : AudioPipelineEvent

    data class FormatMeasured(
        val mediaId: String,
        val sourceLabel: String,
        val codec: String,
        val bitrateKbps: Int,
        val sampleRateHz: Int,
        val channelCount: Int,
        val bitDepthBits: Int,
        val fromCache: Boolean,
        val fromOfflineDownload: Boolean,
    ) : AudioPipelineEvent

    data class LocalBitrateMeasured(
        val mediaId: String,
        val bitrateKbps: Int,
    ) : AudioPipelineEvent

    data class CacheStatusResolved(
        val fromCache: Boolean,
    ) : AudioPipelineEvent

    data class DecoderInitialized(
        val mediaId: String,
        val decoderName: String,
    ) : AudioPipelineEvent

    data class AudioTrackInitialized(
        val mediaId: String,
        val encoding: Int,
        val sampleRateHz: Int,
    ) : AudioPipelineEvent

    data class UsbBitPerfectTelemetryChanged(
        val telemetry: UsbBitPerfectTelemetry,
    ) : AudioPipelineEvent

    data class DynamicNormalizationGainUpdated(
        val gainDb: Float?,
    ) : AudioPipelineEvent

    data class DiagnosticsUpdated(
        val mixerCapabilityLabel: String? = null,
        val dspActiveBandCount: Int? = null,
        val dspPreampDb: Float? = null,
    ) : AudioPipelineEvent

    data object Reset : AudioPipelineEvent
}

/**
 * Pure reducer computing [AudioPipelineInfo] and recomputing all bit-perfect, DSP,
 * normalization, and output path invariants on every state transition.
 */
@OptIn(UnstableApi::class)
object AudioPipelineReducer {
    fun reduce(
        current: AudioPipelineInfo,
        config: AudioEngineConfig,
        event: AudioPipelineEvent,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ): AudioPipelineInfo {
        var dynamicGainOverride: Float? = when {
            config.normalizationMode != NormalizationMode.DYNAMIC -> null
            else -> current.normalizationGainDb
        }

        val candidate: AudioPipelineInfo = when (event) {
            is AudioPipelineEvent.ConfigUpdated -> {
                if (config.normalizationMode == NormalizationMode.DYNAMIC) {
                    dynamicGainOverride = event.dynamicNormalizationGainDb ?: current.normalizationGainDb
                }
                if (config.usbBitPerfectEnabled) {
                    current.copy(usbBitPerfectRequested = true)
                } else {
                    current.copy(
                        usbBitPerfectRequested = false,
                        negotiatedMixerBitPerfect = false,
                        negotiatedMixerSampleRateHz = 0,
                    )
                }
            }

            is AudioPipelineEvent.OutputDeviceChanged -> {
                val info = event.device
                val nextOutputPath = if (info.id != "speaker" && info.label.isNotBlank()) {
                    "Media3 AudioTrack · ${info.label}"
                } else {
                    "Media3 AudioTrack"
                }
                val nextTransport = if (info.transportLabel.isNotBlank() &&
                    info.label.isNotBlank() &&
                    !info.transportLabel.equals(info.label, ignoreCase = true)
                ) {
                    "${info.transportLabel} · ${info.label}"
                } else {
                    info.transportLabel.ifBlank { info.label }
                }
                current.copy(
                    outputPath = nextOutputPath,
                    outputTransport = nextTransport,
                    outputHardwareProfile = info.hardwareProfileLabel,
                )
            }

            is AudioPipelineEvent.MediaItemTransition -> {
                val nextMediaId = event.mediaId.orEmpty()
                if (current.mediaId == nextMediaId && current.mediaId.isNotBlank()) {
                    current
                } else {
                    dynamicGainOverride = null
                    current.copy(
                        sourceLabel = event.sourceLabel,
                        codec = "—",
                        bitrateKbps = 0,
                        sampleRateHz = 0,
                        channelCount = 0,
                        fromCache = false,
                        fromOfflineDownload = event.fromOfflineDownload,
                        bitDepthBits = 0,
                        mediaId = nextMediaId,
                        measuredBadge = "",
                        decoderName = "",
                        decoderOutputEncoding = C.ENCODING_INVALID,
                        audioTrackSampleRateHz = 0,
                    )
                }
            }

            is AudioPipelineEvent.SourceUpdated -> {
                current.copy(
                    sourceLabel = event.sourceLabel,
                    fromCache = event.fromCache,
                    fromOfflineDownload = event.fromOfflineDownload,
                    mediaId = event.mediaId.ifBlank { current.mediaId },
                )
            }

            is AudioPipelineEvent.FormatMeasured -> {
                val sameTrack = current.mediaId.isNotBlank() && current.mediaId == event.mediaId
                val effectiveCodec = if (event.codec != "PCM" || !sameTrack || current.codec == "—") {
                    event.codec
                } else {
                    current.codec
                }
                val effectiveBitrate = if (event.bitrateKbps > 0) {
                    event.bitrateKbps
                } else if (sameTrack) {
                    current.bitrateKbps
                } else {
                    0
                }
                val effectiveSampleRate = if (event.sampleRateHz > 0) {
                    event.sampleRateHz
                } else if (sameTrack) {
                    current.sampleRateHz
                } else {
                    0
                }
                val effectiveChannels = if (event.channelCount > 0) {
                    event.channelCount
                } else if (sameTrack) {
                    current.channelCount
                } else {
                    0
                }
                val effectiveBitDepth = if (event.bitDepthBits > 0) {
                    event.bitDepthBits
                } else if (sameTrack) {
                    current.bitDepthBits
                } else {
                    0
                }
                val badge = formatMeasuredAudioBadge(
                    codec = effectiveCodec,
                    bitrateKbps = effectiveBitrate,
                    sampleRateHz = effectiveSampleRate,
                    bitDepthBits = effectiveBitDepth,
                )
                current.copy(
                    sourceLabel = event.sourceLabel,
                    codec = effectiveCodec,
                    bitrateKbps = effectiveBitrate,
                    sampleRateHz = effectiveSampleRate,
                    channelCount = effectiveChannels,
                    fromCache = event.fromCache,
                    fromOfflineDownload = event.fromOfflineDownload,
                    bitDepthBits = effectiveBitDepth,
                    mediaId = event.mediaId,
                    measuredBadge = badge,
                    decoderName = if (sameTrack) current.decoderName else "",
                    decoderOutputEncoding = if (sameTrack) current.decoderOutputEncoding else C.ENCODING_INVALID,
                    audioTrackSampleRateHz = if (sameTrack) current.audioTrackSampleRateHz else 0,
                )
            }

            is AudioPipelineEvent.LocalBitrateMeasured -> {
                if (current.mediaId != event.mediaId || event.bitrateKbps <= 0) {
                    current
                } else {
                    val effectiveBitrate = if (current.bitrateKbps > 0) current.bitrateKbps else event.bitrateKbps
                    val badge = formatMeasuredAudioBadge(
                        codec = current.codec,
                        bitrateKbps = effectiveBitrate,
                        sampleRateHz = current.sampleRateHz,
                        bitDepthBits = current.bitDepthBits,
                    )
                    current.copy(
                        bitrateKbps = effectiveBitrate,
                        measuredBadge = badge,
                    )
                }
            }

            is AudioPipelineEvent.CacheStatusResolved -> {
                if (current.fromOfflineDownload || current.fromCache == event.fromCache) {
                    current
                } else {
                    current.copy(fromCache = event.fromCache)
                }
            }

            is AudioPipelineEvent.DecoderInitialized -> {
                val cleanName = event.decoderName.trim()
                if (cleanName.isEmpty() ||
                    (event.mediaId.isNotBlank() && current.mediaId.isNotBlank() && current.mediaId != event.mediaId)
                ) {
                    current
                } else {
                    current.copy(
                        decoderName = cleanName,
                        mediaId = event.mediaId.ifBlank { current.mediaId },
                    )
                }
            }

            is AudioPipelineEvent.AudioTrackInitialized -> {
                if (event.mediaId.isNotBlank() && current.mediaId.isNotBlank() && current.mediaId != event.mediaId) {
                    current
                } else {
                    val nextRate = event.sampleRateHz.takeIf { it > 0 } ?: current.audioTrackSampleRateHz
                    current.copy(
                        decoderOutputEncoding = event.encoding,
                        audioTrackSampleRateHz = nextRate,
                        mediaId = event.mediaId.ifBlank { current.mediaId },
                    )
                }
            }

            is AudioPipelineEvent.UsbBitPerfectTelemetryChanged -> {
                val telemetry = event.telemetry
                current.copy(
                    usbBitPerfectRequested = telemetry.requested,
                    usbDacConnected = telemetry.usbDacConnected,
                    negotiatedMixerBitPerfect = telemetry.negotiatedBitPerfect,
                    negotiatedMixerSampleRateHz = telemetry.negotiatedSampleRateHz,
                )
            }

            is AudioPipelineEvent.DynamicNormalizationGainUpdated -> {
                if (config.normalizationMode == NormalizationMode.DYNAMIC) {
                    dynamicGainOverride = event.gainDb
                }
                current
            }

            is AudioPipelineEvent.DiagnosticsUpdated -> {
                current.copy(
                    mixerCapabilityLabel = event.mixerCapabilityLabel?.trim() ?: current.mixerCapabilityLabel,
                    dspActiveBandCount = event.dspActiveBandCount?.coerceAtLeast(0) ?: current.dspActiveBandCount,
                    dspPreampDb = event.dspPreampDb?.takeIf { it.isFinite() } ?: current.dspPreampDb,
                )
            }

            AudioPipelineEvent.Reset -> {
                dynamicGainOverride = null
                AudioPipelineInfo(
                    outputPath = current.outputPath,
                    outputTransport = current.outputTransport,
                    outputHardwareProfile = current.outputHardwareProfile,
                    usbBitPerfectRequested = config.usbBitPerfectEnabled,
                    usbDacConnected = current.usbDacConnected,
                    negotiatedMixerBitPerfect = current.negotiatedMixerBitPerfect,
                    negotiatedMixerSampleRateHz = current.negotiatedMixerSampleRateHz,
                    mixerCapabilityLabel = current.mixerCapabilityLabel,
                )
            }
        }

        return recomputeInvariants(
            candidate = candidate,
            config = config,
            dynamicNormalizationGainDb = dynamicGainOverride,
            apiLevel = apiLevel,
        )
    }

    internal const val DEFAULT_TARGET_LUFS: Double = -14.0

    internal fun computeLufsFallbackGainDb(
        loudnessRmsDb: Double,
        targetLufs: Double = DEFAULT_TARGET_LUFS,
    ): Float? {
        if (!loudnessRmsDb.isFinite() || !targetLufs.isFinite()) return null
        if (loudnessRmsDb < -45.0 || loudnessRmsDb > -1.0) return null
        return (targetLufs - loudnessRmsDb).coerceIn(-12.0, 9.0).toFloat()
    }

    internal fun computeReportedNormalizationGainDb(
        mode: NormalizationMode,
        replayGain: ReplayGainState,
        dynamicGainDb: Float?,
    ): Float? = when (mode) {
        NormalizationMode.OFF -> null
        NormalizationMode.REPLAYGAIN_TRACK,
        NormalizationMode.REPLAYGAIN_ALBUM,
        -> {
            if (!replayGain.hasTagsFor(mode)) {
                null
            } else {
                val linearGain = replayGain.linearGainFor(mode)
                (20.0 * log10(linearGain.toDouble().coerceAtLeast(1e-4))).toFloat()
                    .takeIf { it.isFinite() }
            }
        }
        NormalizationMode.DYNAMIC -> dynamicGainDb?.takeIf { it.isFinite() }
    }

    private fun recomputeInvariants(
        candidate: AudioPipelineInfo,
        config: AudioEngineConfig,
        dynamicNormalizationGainDb: Float?,
        apiLevel: Int,
    ): AudioPipelineInfo {
        val reportedGainDb = computeReportedNormalizationGainDb(
            mode = config.normalizationMode,
            replayGain = config.replayGain,
            dynamicGainDb = dynamicNormalizationGainDb,
        )
        val projected = candidate.copy(
            playbackSpeed = config.playbackSpeed,
            skipSilenceActive = config.skipSilenceEnabled,
            eqActive = config.equalizerState.enabled,
            loudnessNormActive = config.normalizationMode != NormalizationMode.OFF,
            normalizationMode = config.normalizationMode,
            normalizationGainDb = reportedGainDb,
            crossfadeSeconds = config.effectiveCrossfadeSeconds,
        )

        val sourceRate = projected.sampleRateHz
        val trackRate = projected.audioTrackSampleRateHz
        val mixerRate = projected.negotiatedMixerSampleRateHz
        val effectiveOutputRate = when {
            sourceRate > 0 && trackRate > 0 && trackRate != sourceRate -> trackRate
            mixerRate > 0 -> mixerRate
            trackRate > 0 -> trackRate
            else -> sourceRate
        }

        val bitPerfectState = evaluateAndroidBitPerfectState(
            bitPerfectRequested = projected.usbBitPerfectRequested,
            apiLevel = apiLevel,
            usbDacConnected = projected.usbDacConnected,
            negotiatedBitPerfect = projected.negotiatedMixerBitPerfect,
            bitTransparentDsp = projected.isBitTransparentDsp,
            sourceSampleRateHz = sourceRate,
            outputSampleRateHz = effectiveOutputRate,
        )
        val usbBitPerfectActive = bitPerfectState == AndroidBitPerfectState.ACTIVE

        return projected.copy(
            bitPerfectState = bitPerfectState,
            usbBitPerfectActive = usbBitPerfectActive,
        )
    }
}

/**
 * Single-owner coordinator for Android's audio engine configuration, live pipeline telemetry,
 * queue/widget/Auto callbacks, and [AudioServicePort] attachment.
 *
 * Production callers use [AudioPipelineCoordinator.shared]; JVM unit tests instantiate
 * isolated [AudioPipelineCoordinator] instances without shared mutable globals.
 */
@OptIn(UnstableApi::class)
class AudioPipelineCoordinator(
    private val apiLevel: Int = Build.VERSION.SDK_INT,
) {
    private val stateLock = Any()

    @Volatile
    private var attachedService: AudioServicePort? = null

    private val _engineConfig = MutableStateFlow(AudioEngineConfig())
    val engineConfig: StateFlow<AudioEngineConfig> = _engineConfig.asStateFlow()

    private val _pipelineInfo = MutableStateFlow(AudioPipelineInfo())
    val pipelineInfo: StateFlow<AudioPipelineInfo> = _pipelineInfo.asStateFlow()

    private val _videoAspectRatio = MutableStateFlow(16f / 9f)
    val videoAspectRatio: StateFlow<Float> = _videoAspectRatio.asStateFlow()

    private val _mixingState = MutableStateFlow(MixingVisualState())
    val mixingState: StateFlow<MixingVisualState> = _mixingState.asStateFlow()

    private val _activeOutputDevice = MutableStateFlow(
        AudioOutputDeviceInfo(
            id = "speaker",
            label = SonataStringsResolver.current().eqDeviceKindSpeaker,
            kind = OutputDeviceKind.SPEAKER,
        ),
    )
    val activeOutputDevice: StateFlow<AudioOutputDeviceInfo> = _activeOutputDevice.asStateFlow()

    private val queueCallbacksRef = AtomicReference(QueueCallbacks.EMPTY)
    internal val queueCallbacks: QueueCallbacks
        get() = queueCallbacksRef.get()

    val autoBrowser: SonataAutoBrowser = SonataAutoBrowser()

    @Volatile
    var onNotifyAutoChildrenChanged: ((parentId: String, itemCount: Int) -> Unit)? = null

    fun notifyAutoChildrenChanged(parentId: String) {
        val count = autoBrowser.countOfFolder(parentId)
        onNotifyAutoChildrenChanged?.invoke(parentId, count)
    }

    @Volatile
    var onRefreshCarSessionButtons: (() -> Unit)? = null

    fun refreshCarSessionButtons() {
        onRefreshCarSessionButtons?.invoke()
    }

    @Volatile
    var onRefreshCarSessionExtras: (() -> Unit)? = null

    fun refreshCarSessionExtras() {
        onRefreshCarSessionExtras?.invoke()
    }

    @Volatile
    var onRefreshCarLyrics: (() -> Unit)? = null

    fun refreshCarLyrics() {
        onRefreshCarLyrics?.invoke()
    }

    private val streamHeadersLock = Any()
    private val streamHeadersByUrl = object : LinkedHashMap<String, Map<String, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
            size > MAX_REGISTERED_STREAM_HEADERS
    }

    var stopMusicOnClose: Boolean
        get() = _engineConfig.value.stopMusicOnClose
        set(value) {
            updateConfigOnly { it.copy(stopMusicOnClose = value) }
        }

    fun attachService(service: AudioServicePort) {
        attachedService = service
        syncAllTo(service)
    }

    fun detachService(service: AudioServicePort) {
        if (attachedService === service) {
            attachedService = null
        }
    }

    internal fun setQueueCallbacks(callbacks: QueueCallbacks) {
        queueCallbacksRef.set(callbacks)
    }

    internal fun updateQueueCallbacks(transform: (QueueCallbacks) -> QueueCallbacks) {
        queueCallbacksRef.updateAndGet(transform)
    }

    internal fun clearQueueCallbacks() {
        queueCallbacksRef.set(QueueCallbacks.EMPTY)
    }

    internal fun hasActiveQueueCallbacks(): Boolean = queueCallbacksRef.get().isActive

    fun registerAutoDataProvider(provider: SonataAutoBrowser.AutoDataProvider) {
        autoBrowser.dataProvider = provider
    }

    fun registerAutoStringsProvider(provider: () -> EcosystemStrings) {
        autoBrowser.stringsProvider = provider
        if (attachedService == null) {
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

    fun dispatch(event: AudioPipelineEvent): AudioPipelineInfo {
        synchronized(stateLock) {
            val next = AudioPipelineReducer.reduce(
                current = _pipelineInfo.value,
                config = _engineConfig.value,
                event = event,
                apiLevel = apiLevel,
            )
            if (next != _pipelineInfo.value) {
                _pipelineInfo.value = next
            }
            return next
        }
    }

    fun resetPipeline() {
        dispatch(AudioPipelineEvent.Reset)
    }

    fun updateDiagnostics(
        mixerCapabilityLabel: String? = null,
        dspActiveBandCount: Int? = null,
        dspPreampDb: Float? = null,
    ): AudioPipelineInfo = dispatch(
        AudioPipelineEvent.DiagnosticsUpdated(
            mixerCapabilityLabel = mixerCapabilityLabel,
            dspActiveBandCount = dspActiveBandCount,
            dspPreampDb = dspPreampDb,
        ),
    )

    fun updateOutputDevice(info: AudioOutputDeviceInfo) {
        if (_activeOutputDevice.value != info) {
            _activeOutputDevice.value = info
        }
        dispatch(AudioPipelineEvent.OutputDeviceChanged(info))
    }

    fun updateMixingState(state: MixingVisualState) {
        if (_mixingState.value != state) {
            _mixingState.value = state
        }
    }

    fun clearMixingState() {
        val current = _mixingState.value
        if (current.active || current != MixingVisualState()) {
            _mixingState.value = MixingVisualState()
        }
    }

    fun updateVideoAspectRatio(ratio: Float) {
        if (ratio.isFinite() && ratio > 0.1f) {
            _videoAspectRatio.value = ratio
        }
    }

    fun attachVideoTextureView(textureView: TextureView) {
        attachedService?.attachVideoTextureViewInternal(textureView)
    }

    fun clearVideoTextureView(textureView: TextureView) {
        attachedService?.clearVideoTextureViewInternal(textureView)
    }

    fun playVideoStream(
        videoUrl: String,
        audioUrl: String?,
        mediaItem: MediaItem,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ): Boolean {
        val service = attachedService ?: return false
        val started = service.playVideoStreamInternal(
            videoUrl = videoUrl,
            audioUrl = audioUrl,
            mediaItem = mediaItem,
            startPositionMs = startPositionMs,
            playWhenReady = playWhenReady,
        )
        if (started) {
            updateConfigOnly { it.copy(videoModeActive = true) }
        }
        return started
    }

    fun setVideoModePlayback(active: Boolean) {
        updateConfigOnly { it.copy(videoModeActive = active) }
        attachedService?.setVideoModePlaybackInternal(active)
    }

    fun applyPlaybackSpeed(speed: Float) {
        val clamped = if (speed.isFinite()) speed.coerceIn(0.5f, 2.0f) else 1.0f
        updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { it.copy(playbackSpeed = clamped) }
        attachedService?.applyPlaybackSpeedInternal(clamped)
    }

    fun applySkipSilence(enabled: Boolean) {
        updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { it.copy(skipSilenceEnabled = enabled) }
        attachedService?.applySkipSilenceInternal(enabled)
    }

    fun applyUsbBitPerfect(enabled: Boolean) {
        updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { it.copy(usbBitPerfectEnabled = enabled) }
        attachedService?.applyUsbBitPerfectInternal(enabled)
    }

    fun applyEqualizer(enabled: Boolean, bandsDb: List<Float>) {
        val sanitized = migrateOrSanitizeBands(bandsDb)
        val next = _engineConfig.value.equalizerState.copy(enabled = enabled).withBandGains(sanitized)
        applyEqualizer(next)
    }

    fun applyEqualizer(state: EqualizerState) {
        val clean = state.sanitized()
        updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { it.copy(equalizerState = clean) }
        attachedService?.applyEqualizerInternal(clean)
    }

    fun setEqSpectrumEnabled(enabled: Boolean) {
        attachedService?.setEqSpectrumEnabledInternal(enabled)
    }

    fun copyEqSpectrum(outBands: FloatArray) {
        val service = attachedService
        if (service != null) {
            service.copyEqSpectrumInternal(outBands)
        } else {
            outBands.fill(0f)
        }
    }

    fun applyNormalizationMode(mode: NormalizationMode) {
        val updated = updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { it.copy(normalizationMode = mode) }
        val linear = updated.replayGain.linearGainFor(mode)
        attachedService?.applyNormalizationInternal(mode, linear)
    }

    fun applyTrackReplayGain(
        trackGainDb: Float?,
        albumGainDb: Float?,
        trackPeak: Float?,
        albumPeak: Float?,
        mediaId: String? = null,
    ) {
        val nextReplayGain = ReplayGainState(
            mediaId = mediaId,
            trackGainDb = trackGainDb?.takeIf { it.isFinite() },
            albumGainDb = albumGainDb?.takeIf { it.isFinite() },
            trackPeak = trackPeak?.takeIf { it.isFinite() && it > 0f },
            albumPeak = albumPeak?.takeIf { it.isFinite() && it > 0f },
        )
        val updated = updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { it.copy(replayGain = nextReplayGain) }
        val linear = nextReplayGain.linearGainFor(updated.normalizationMode)
        attachedService?.applyNormalizationInternal(updated.normalizationMode, linear)
    }

    fun onMediaItemTransition(mediaItem: MediaItem?) {
        val nextMediaId = mediaItem?.mediaId
        val uriString = mediaItem?.localConfiguration?.uri?.toString().orEmpty()
        val isOffline = uriString.startsWith("file://") || uriString.startsWith("content://")
        val sourceLabel = MediaPipelineStore.resolvePipelineSourceLabel(
            mediaId = nextMediaId.orEmpty(),
            uriString = uriString,
        )
        var replayGainCleared = false
        val updatedConfig = synchronized(stateLock) {
            val currentConfig = _engineConfig.value
            val nextConfig = if (nextMediaId != null && nextMediaId == currentConfig.replayGain.mediaId) {
                currentConfig
            } else {
                replayGainCleared = true
                currentConfig.copy(replayGain = ReplayGainState(mediaId = nextMediaId))
            }
            if (nextConfig != currentConfig) {
                _engineConfig.value = nextConfig
            }
            val nextInfo = AudioPipelineReducer.reduce(
                current = _pipelineInfo.value,
                config = nextConfig,
                event = AudioPipelineEvent.MediaItemTransition(
                    mediaId = nextMediaId,
                    sourceLabel = sourceLabel,
                    fromOfflineDownload = isOffline,
                ),
                apiLevel = apiLevel,
            )
            if (nextInfo != _pipelineInfo.value) {
                _pipelineInfo.value = nextInfo
            }
            nextConfig
        }
        if (replayGainCleared) {
            attachedService?.applyNormalizationInternal(updatedConfig.normalizationMode, 1.0f)
        }
    }

    fun carPlaybackPositionMs(trackId: String): Long? =
        attachedService?.carPlaybackPositionMs(trackId)

    fun refreshDynamicNormalizationGainDb() {
        if (_engineConfig.value.normalizationMode != NormalizationMode.DYNAMIC) return
        val db = attachedService?.currentNormalizationGainDb() ?: return
        dispatch(AudioPipelineEvent.DynamicNormalizationGainUpdated(db))
    }

    fun applyGapless(enabled: Boolean) {
        updateConfigOnly { it.copy(gaplessEnabled = enabled) }
        attachedService?.applyGaplessInternal(enabled)
    }

    fun isGaplessEnabled(): Boolean = _engineConfig.value.gaplessEnabled

    fun applyCrossfade(seconds: Int) {
        val clamped = clampCrossfadeSeconds(seconds)
        applyCrossfade(enabled = clamped > 0, seconds = clamped)
    }

    fun applyCrossfade(enabled: Boolean, seconds: Int) {
        val clamped = clampCrossfadeSeconds(seconds)
        val effectiveEnabled = enabled && clamped > 0
        val updated = updateConfigAndReduce(
            eventFactory = { AudioPipelineEvent.ConfigUpdated(attachedService?.currentNormalizationGainDb()) },
        ) { current ->
            val storedSeconds = if (clamped > 0) clamped else current.crossfadeSeconds.coerceIn(1, 12)
            current.copy(
                crossfadeEnabled = effectiveEnabled,
                crossfadeSeconds = storedSeconds,
            )
        }
        attachedService?.applyCrossfadeInternal(updated.crossfadeEnabled, updated.crossfadeSeconds)
    }

    fun applySleepFadeMultiplier(multiplier: Float) {
        val clamped = if (multiplier.isFinite()) multiplier.coerceIn(0f, 1f) else 1f
        updateConfigOnly { it.copy(sleepFadeMultiplier = clamped) }
        attachedService?.applySleepFadeMultiplierInternal(clamped)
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
        updateConfigOnly { it.copy(stagedCrossfadeNext = next) }
        attachedService?.onStagedCrossfadeNextUpdated(next)
    }

    fun currentStagedCrossfadeNext(): StagedCrossfadeNext? = _engineConfig.value.stagedCrossfadeNext

    fun clearStagedCrossfadeIfMatches(trackId: String) {
        updateConfigOnly { current ->
            val staged = current.stagedCrossfadeNext
            if (staged != null && staged.trackId == trackId) {
                current.copy(stagedCrossfadeNext = null)
            } else {
                current
            }
        }
    }

    fun cancelActiveCrossfade() {
        attachedService?.cancelActiveCrossfadeInternal()
    }

    fun clearEndedTransitionSuppression() {
        attachedService?.clearEndedTransitionSuppressionInternal()
    }

    fun syncSingleItemRepeatMode() {
        attachedService?.syncSingleItemRepeatModeInternal()
    }

    fun dispatchWidgetAction(action: String): Boolean {
        return attachedService?.handleWidgetActionInternal(action) ?: false
    }

    fun refreshBitrateIfMissing() {
        attachedService?.refreshBitrateIfMissing()
    }

    suspend fun upgradePlayingItem(item: MediaItem, stillCurrent: () -> Boolean): Long? {
        return attachedService?.upgradePlayingItem(item, stillCurrent)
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

    fun syncAllTo(
        service: AudioServicePort,
        preserveActiveTempo: Boolean = false,
    ) {
        val cfg = synchronized(stateLock) {
            val currentConfig = _engineConfig.value
            val nextInfo = AudioPipelineReducer.reduce(
                current = _pipelineInfo.value,
                config = currentConfig,
                event = AudioPipelineEvent.ConfigUpdated(service.currentNormalizationGainDb()),
                apiLevel = apiLevel,
            )
            if (nextInfo != _pipelineInfo.value) {
                _pipelineInfo.value = nextInfo
            }
            currentConfig
        }
        if (!preserveActiveTempo && cfg.playbackSpeed != 1.0f) {
            service.applyPlaybackSpeedInternal(cfg.playbackSpeed)
        }
        if (cfg.skipSilenceEnabled) {
            service.applySkipSilenceInternal(true)
        }
        service.applyEqualizerInternal(cfg.equalizerState)
        service.applyNormalizationInternal(
            cfg.normalizationMode,
            cfg.replayGain.linearGainFor(cfg.normalizationMode),
        )
        service.applyGaplessInternal(cfg.gaplessEnabled)
        service.applyCrossfadeInternal(cfg.crossfadeEnabled, cfg.crossfadeSeconds)
        service.applySleepFadeMultiplierInternal(cfg.sleepFadeMultiplier)
        service.applyUsbBitPerfectInternal(cfg.usbBitPerfectEnabled)
        service.refreshOutputDeviceInternal()
    }

    private fun updateConfigOnly(transform: (AudioEngineConfig) -> AudioEngineConfig): AudioEngineConfig {
        synchronized(stateLock) {
            val next = transform(_engineConfig.value)
            if (next != _engineConfig.value) {
                _engineConfig.value = next
            }
            return next
        }
    }

    private fun updateConfigAndReduce(
        eventFactory: () -> AudioPipelineEvent,
        transform: (AudioEngineConfig) -> AudioEngineConfig,
    ): AudioEngineConfig {
        synchronized(stateLock) {
            val nextConfig = transform(_engineConfig.value)
            if (nextConfig != _engineConfig.value) {
                _engineConfig.value = nextConfig
            }
            val nextInfo = AudioPipelineReducer.reduce(
                current = _pipelineInfo.value,
                config = nextConfig,
                event = eventFactory(),
                apiLevel = apiLevel,
            )
            if (nextInfo != _pipelineInfo.value) {
                _pipelineInfo.value = nextInfo
            }
            return nextConfig
        }
    }

    companion object {
        private const val MAX_REGISTERED_STREAM_HEADERS = 64

        val shared: AudioPipelineCoordinator = AudioPipelineCoordinator()
    }
}
