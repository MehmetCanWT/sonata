package dev.sonata.android

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Process
import android.provider.OpenableColumns
import android.util.Log
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.sonata.android.data.AudioPipelineBus
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.SmbAwareDataSourceFactory
import dev.sonata.android.data.SmbDataSourceFactory
import dev.sonata.android.data.formatMeasuredAudioBadge
import dev.sonata.android.data.normalizeAudioCodecLabel
import dev.sonata.android.data.parseHttpContentLength
import dev.sonata.android.data.parseHttpContentRangeTotal
import dev.sonata.android.data.pcmEncodingToBitDepth
import dev.sonata.android.data.resolveMeasuredBitrateKbps
import dev.sonata.android.playback.CrossfadePolicy
import dev.sonata.android.playback.EndedStateTransitionGuard
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.SonataDspAudioProcessor
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.ecosystemStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.InterruptedIOException
import java.util.Locale
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

internal object PlaybackQueueBridge {
    private val defaultFalse: () -> Boolean = { false }
    private val defaultUnit: () -> Unit = {}
    private val defaultStringUnit: (String) -> Unit = {}

    @Volatile
    var canSkipNext: () -> Boolean = defaultFalse

    @Volatile
    var canSkipPrevious: () -> Boolean = defaultFalse

    @Volatile
    var shouldAutoAdvanceOnEnd: () -> Boolean = defaultFalse

    @Volatile
    var onSkipNext: () -> Unit = defaultUnit

    @Volatile
    var onSkipPrevious: () -> Unit = defaultUnit

    @Volatile
    var onPlayFromEmpty: () -> Unit = defaultUnit

    @Volatile
    var onTrackEnded: () -> Unit = defaultUnit

    @Volatile
    var onPlayMediaId: (String) -> Unit = defaultStringUnit

    @Volatile
    var onCrossfadeCommitted: (String) -> Unit = defaultStringUnit

    fun reset() {
        canSkipNext = defaultFalse
        canSkipPrevious = defaultFalse
        shouldAutoAdvanceOnEnd = defaultFalse
        onSkipNext = defaultUnit
        onSkipPrevious = defaultUnit
        onPlayFromEmpty = defaultUnit
        onTrackEnded = defaultUnit
        onPlayMediaId = defaultStringUnit
        onCrossfadeCommitted = defaultStringUnit
    }

    fun hasActiveCallbacks(): Boolean {
        return canSkipNext !== defaultFalse ||
            canSkipPrevious !== defaultFalse ||
            shouldAutoAdvanceOnEnd !== defaultFalse ||
            onSkipNext !== defaultUnit ||
            onSkipPrevious !== defaultUnit ||
            onPlayFromEmpty !== defaultUnit ||
            onTrackEnded !== defaultUnit ||
            onPlayMediaId !== defaultStringUnit ||
            onCrossfadeCommitted !== defaultStringUnit
    }
}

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
 * Next track staged by [SonataViewModel] for dual-deck overlap crossfade in [PlaybackService].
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
 * Computes a clip-safe linear ReplayGain multiplier for [mode] from track/album gain (dB)
 * and peak tags, clamped to `[0.125f, 4.0f]`. Returns `1.0f` when tags are unavailable or
 * [mode] is not a ReplayGain mode.
 */
fun computeReplayGainLinearGain(
    mode: NormalizationMode,
    trackGainDb: Float?,
    albumGainDb: Float?,
    trackPeak: Float?,
    albumPeak: Float?,
): Float {
    val selectedGainDb: Float?
    val selectedPeak: Float?
    when (mode) {
        NormalizationMode.REPLAYGAIN_TRACK -> {
            selectedGainDb = trackGainDb?.takeIf { it.isFinite() } ?: albumGainDb?.takeIf { it.isFinite() }
            selectedPeak = trackPeak?.takeIf { it.isFinite() && it > 0f } ?: albumPeak?.takeIf { it.isFinite() && it > 0f }
        }
        NormalizationMode.REPLAYGAIN_ALBUM -> {
            selectedGainDb = albumGainDb?.takeIf { it.isFinite() } ?: trackGainDb?.takeIf { it.isFinite() }
            selectedPeak = albumPeak?.takeIf { it.isFinite() && it > 0f } ?: trackPeak?.takeIf { it.isFinite() && it > 0f }
        }
        NormalizationMode.OFF,
        NormalizationMode.DYNAMIC,
        -> return 1.0f
    }
    val gainDb = selectedGainDb ?: return 1.0f
    var linear = 10.0.pow(gainDb.toDouble() / 20.0)
    if (!linear.isFinite() || linear <= 0.0) return 1.0f
    if (selectedPeak != null) {
        val maxNoClip = 1.0 / selectedPeak.toDouble()
        if (maxNoClip.isFinite() && maxNoClip > 0.0) {
            linear = minOf(linear, maxNoClip)
        }
    }
    return linear.toFloat().coerceIn(
        SonataDspAudioProcessor.MIN_REPLAYGAIN_LINEAR,
        SonataDspAudioProcessor.MAX_REPLAYGAIN_LINEAR,
    )
}

internal data class ParsedReplayGainTags(
    val trackGainDb: Float? = null,
    val albumGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumPeak: Float? = null,
) {
    val hasAny: Boolean
        get() = trackGainDb != null || albumGainDb != null || trackPeak != null || albumPeak != null
}

internal fun parseReplayGainDbTag(raw: String?): Float? {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty()) return null
    val numericPart = clean.replace("dB", "", ignoreCase = true)
        .trim()
        .replace(',', '.')
    return numericPart.toFloatOrNull()?.takeIf { it.isFinite() }
}

internal fun parseR128GainTag(raw: String?): Float? {
    val clean = raw?.trim().orEmpty()
    if (clean.isEmpty()) return null
    val q78 = clean.toIntOrNull() ?: return parseReplayGainDbTag(clean)
    return ((q78.toDouble() / 256.0) + 5.0).toFloat().takeIf { it.isFinite() }
}

internal fun parseReplayGainPeakTag(raw: String?): Float? {
    val clean = raw?.trim()?.replace(',', '.').orEmpty()
    if (clean.isEmpty()) return null
    return clean.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
}

internal fun extractReplayGainFromTagPairs(pairs: Iterable<Pair<String, String>>): ParsedReplayGainTags? {
    var trackGainDb: Float? = null
    var albumGainDb: Float? = null
    var trackPeak: Float? = null
    var albumPeak: Float? = null

    for ((rawKey, rawVal) in pairs) {
        val key = rawKey.trim().lowercase(Locale.ROOT)
            .removePrefix("----:com.apple.itunes:")
        when (key) {
            "replaygain_track_gain" -> if (trackGainDb == null) trackGainDb = parseReplayGainDbTag(rawVal)
            "replaygain_album_gain" -> if (albumGainDb == null) albumGainDb = parseReplayGainDbTag(rawVal)
            "replaygain_track_peak" -> if (trackPeak == null) trackPeak = parseReplayGainPeakTag(rawVal)
            "replaygain_album_peak" -> if (albumPeak == null) albumPeak = parseReplayGainPeakTag(rawVal)
            "r128_track_gain" -> if (trackGainDb == null) trackGainDb = parseR128GainTag(rawVal)
            "r128_album_gain" -> if (albumGainDb == null) albumGainDb = parseR128GainTag(rawVal)
        }
    }
    val parsed = ParsedReplayGainTags(
        trackGainDb = trackGainDb,
        albumGainDb = albumGainDb,
        trackPeak = trackPeak,
        albumPeak = albumPeak,
    )
    return parsed.takeIf { it.hasAny }
}

@OptIn(UnstableApi::class)
internal fun extractReplayGainFromMedia3Metadata(metadata: Metadata?): ParsedReplayGainTags? {
    if (metadata == null || metadata.length() == 0) return null
    val pairs = ArrayList<Pair<String, String>>(metadata.length())
    for (i in 0 until metadata.length()) {
        when (val entry = metadata.get(i)) {
            is TextInformationFrame -> {
                val value = entry.values.firstOrNull().orEmpty()
                val desc = entry.description.orEmpty()
                if (desc.isNotBlank() && value.isNotBlank()) {
                    pairs.add(desc to value)
                }
            }
            is VorbisComment -> {
                if (entry.key.isNotBlank() && entry.value.isNotBlank()) {
                    pairs.add(entry.key to entry.value)
                }
            }
            is MdtaMetadataEntry -> {
                if (entry.key.isNotBlank() && entry.typeIndicator == MdtaMetadataEntry.TYPE_INDICATOR_STRING) {
                    val text = String(entry.value, Charsets.UTF_8)
                    if (text.isNotBlank()) pairs.add(entry.key to text)
                }
            }
        }
    }
    if (pairs.isEmpty()) return null
    return extractReplayGainFromTagPairs(pairs)
}

/**
 * High-level category of the currently active Android audio output route.
 */
enum class OutputDeviceKind {
    BLUETOOTH,
    USB,
    WIRED,
    SPEAKER,
    OTHER,
}

/**
 * Lightweight snapshot of an Android [AudioDeviceInfo] output endpoint for pure classification.
 */
data class RawOutputDevice(
    val type: Int,
    val productName: String = "",
    val address: String = "",
)

/**
 * Classified active audio output device with a stable identifier for per-device EQ bindings.
 */
data class AudioOutputDeviceInfo(
    val id: String,
    val label: String,
    val kind: OutputDeviceKind,
)

private val BLUETOOTH_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

private val USB_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY,
)

private val WIRED_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL,
    AudioDeviceInfo.TYPE_AUX_LINE,
)

private val SPEAKER_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
)

private val OTHER_EXTERNAL_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_HDMI,
    AudioDeviceInfo.TYPE_HDMI_ARC,
    AudioDeviceInfo.TYPE_HDMI_EARC,
    AudioDeviceInfo.TYPE_DOCK,
    AudioDeviceInfo.TYPE_DOCK_ANALOG,
    AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
)

private fun sanitizeOutputDeviceSegment(raw: String): String {
    val normalized = raw.trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9_-]+"), "_")
        .trim('_')
    return normalized.ifEmpty { "default" }
}

/**
 * Classifies connected output devices in priority order:
 * Bluetooth A2DP/BLE > USB Headset/DAC > Wired Headset/Headphones > Built-in Speaker > default `"speaker"`.
 */
fun classifyActiveOutputDevice(devices: List<RawOutputDevice>): AudioOutputDeviceInfo {
    devices.firstOrNull { it.type in BLUETOOTH_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val rawAddr = dev.address.trim()
        val idPart = sanitizeOutputDeviceSegment(rawName.ifBlank { rawAddr })
        val label = rawName.ifBlank { rawAddr.ifBlank { "Bluetooth Audio" } }
        return AudioOutputDeviceInfo(
            id = "bt:$idPart",
            label = label,
            kind = OutputDeviceKind.BLUETOOTH,
        )
    }

    devices.firstOrNull { it.type in USB_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val rawAddr = dev.address.trim()
        val idPart = sanitizeOutputDeviceSegment(rawName.ifBlank { rawAddr })
        val label = rawName.ifBlank { rawAddr.ifBlank { "USB Audio" } }
        return AudioOutputDeviceInfo(
            id = "usb:$idPart",
            label = label,
            kind = OutputDeviceKind.USB,
        )
    }

    devices.firstOrNull { it.type in WIRED_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val label = rawName.ifBlank { "Wired Headphones" }
        return AudioOutputDeviceInfo(
            id = "wired",
            label = label,
            kind = OutputDeviceKind.WIRED,
        )
    }

    devices.firstOrNull { it.type in SPEAKER_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val label = rawName.ifBlank { "Speaker" }
        return AudioOutputDeviceInfo(
            id = "speaker",
            label = label,
            kind = OutputDeviceKind.SPEAKER,
        )
    }

    devices.firstOrNull { it.type in OTHER_EXTERNAL_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val rawAddr = dev.address.trim()
        val idPart = sanitizeOutputDeviceSegment(rawName.ifBlank { rawAddr.ifBlank { dev.type.toString() } })
        val label = rawName.ifBlank { "Audio Output" }
        return AudioOutputDeviceInfo(
            id = "other:$idPart",
            label = label,
            kind = OutputDeviceKind.OTHER,
        )
    }

    return AudioOutputDeviceInfo(
        id = "speaker",
        label = "Speaker",
        kind = OutputDeviceKind.SPEAKER,
    )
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
    private var eqEnabled: Boolean = false

    @Volatile
    private var eqBandsDb: List<Float> = listOf(0f, 0f, 0f, 0f, 0f)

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
            label = "Speaker",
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
        AudioPipelineBus.update { current ->
            if (current.outputPath == nextOutputPath) current else current.copy(outputPath = nextOutputPath)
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

    internal fun currentEqEnabled(): Boolean = eqEnabled

    internal fun currentEqBandsDb(): List<Float> = eqBandsDb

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

    fun applyEqualizer(enabled: Boolean, bandsDb: List<Float>) {
        val sanitized = List(SonataDspAudioProcessor.BAND_COUNT) { index ->
            val raw = bandsDb.getOrElse(index) { 0f }
            if (raw.isFinite()) {
                raw.coerceIn(SonataDspAudioProcessor.MIN_EQ_DB, SonataDspAudioProcessor.MAX_EQ_DB)
            } else {
                0f
            }
        }
        eqEnabled = enabled
        eqBandsDb = sanitized
        AudioPipelineBus.update { it.copy(eqActive = enabled) }
        activeService?.applyEqualizerInternal(enabled, sanitized)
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

    internal fun syncAllTo(service: PlaybackService) {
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
        if (playbackSpeed != 1.0f) {
            service.applyPlaybackSpeedInternal(playbackSpeed)
        }
        if (skipSilenceEnabled) {
            service.applySkipSilenceInternal(true)
        }
        service.applyEqualizerInternal(eqEnabled, eqBandsDb)
        service.applyNormalizationInternal(mode, linear)
        service.applyGaplessInternal(gaplessEnabled)
        service.applyCrossfadeInternal(crossfadeEnabled, crossfadeSeconds)
        service.applySleepFadeMultiplierInternal(sleepFadeMultiplier)
    }
}

class PlaybackService : MediaLibraryService() {
    private var mediaSession: MediaLibrarySession? = null
    private var exoPlayerInstance: ExoPlayer? = null
    private var outgoingPlayer: ExoPlayer? = null
    private var standbyPlayer: ExoPlayer? = null
    @OptIn(UnstableApi::class)
    private var videoSourceFactory: ProgressiveMediaSource.Factory? = null
    @OptIn(UnstableApi::class)
    private var cachedSimpleCache: SimpleCache? = null
    @OptIn(UnstableApi::class)
    private var sharedLoadControl: DefaultLoadControl? = null
    private var sharedMediaDataSourceFactory: DataSource.Factory? = null
    private var attachedTextureView: TextureView? = null
    private var playerHandler: Handler? = null
    private var dspProcessor: SonataDspAudioProcessor? = null
    private var outgoingDspProcessor: SonataDspAudioProcessor? = null
    private var standbyDspProcessor: SonataDspAudioProcessor? = null
    private var standbyPreparedTrackId: String? = null
    private var standbyPrepareStartedMs: Long = 0L
    private var standbyFailedTrackId: String? = null
    private var standbyReplayGainTags: ParsedReplayGainTags? = null
    private var activeOverlapDurationMs: Long = 0L
    private var activeOverlapElapsedMs: Long = 0L
    private var activeOverlapLastTickMs: Long = 0L
    private var activeOverlapOutgoingPaused: Boolean = false
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val musicAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    @Volatile
    private var gaplessEnabledFlag: Boolean = true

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

    private val crossfadeMonitorRunnable = object : Runnable {
        override fun run() {
            crossfadeMonitorScheduled = false
            if (isServiceDestroyed) return
            stepCrossfadeMonitor()
            if (!isServiceDestroyed && shouldRunCrossfadeMonitor()) {
                scheduleCrossfadeMonitor()
            }
        }
    }

    @Volatile
    private var videoModePlaybackActive: Boolean = false

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val endedTransitionGuard = EndedStateTransitionGuard()
    @Volatile
    private var lastCacheCheckKey: String? = null
    @Volatile
    private var lastCacheCheckResult: Boolean = false
    @Volatile
    private var isServiceDestroyed: Boolean = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        val chunkedHttpFactory = ChunkedDataSource.Factory(
            upstream = ClientAwareHttpDataSourceFactory(),
            chunkBytes = GOOGLEVIDEO_CHUNK_BYTES,
        )
        val upstreamFactory = DefaultDataSource.Factory(this, chunkedHttpFactory)
        videoSourceFactory = ProgressiveMediaSource.Factory(upstreamFactory)
        val simpleCache = getOrCreateCache(this)
        cachedSimpleCache = simpleCache
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory()
                    .setCache(simpleCache)
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        sharedLoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 350,
                /* bufferForPlaybackAfterRebufferMs = */ 800
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        sharedMediaDataSourceFactory = SmbAwareDataSourceFactory(
            smbFactory = SmbDataSourceFactory(),
            fallbackFactory = cacheDataSourceFactory,
        )

        val (exoPlayer, processor) = buildDeckPlayer(handleAudioFocus = true)
        dspProcessor = processor
        exoPlayerInstance = exoPlayer
        playerHandler = Handler(exoPlayer.applicationLooper)
        registerOutputDeviceCallback(playerHandler)
        PlaybackAudioBridge.activeService = this
        PlaybackAudioBridge.syncAllTo(this)

        val sessionPlayer = createSessionPlayer(exoPlayer)
        mediaSession = MediaLibrarySession.Builder(this, sessionPlayer, createLibrarySessionCallback())
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun createSessionPlayer(delegate: ExoPlayer): QueueAwarePlayer =
        QueueAwarePlayer(
            delegate = delegate,
            endedTransitionGuard = endedTransitionGuard,
            onPauseOverride = ::handleOverlapPause,
            onPlayOverride = ::handleOverlapPlay,
            onCancelOverlapOverride = ::cancelActiveOverlap,
        )

    @OptIn(UnstableApi::class)
    private fun buildDeckPlayer(handleAudioFocus: Boolean): Pair<ExoPlayer, SonataDspAudioProcessor> {
        val processor = SonataDspAudioProcessor()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(processor))
                    .build()
            }
        }
        val simpleCache = cachedSimpleCache ?: getOrCreateCache(this).also { cachedSimpleCache = it }
        val dataSourceFactory = requireNotNull(sharedMediaDataSourceFactory)
        val loadControl = requireNotNull(sharedLoadControl)
        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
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
            cancelActiveOverlap()
            crossfadeActiveItemToken += 1
            crossfadeFadeOutTriggeredToken = -1
            crossfadeAdvanceDispatchedToken = -1
            crossfadeFadeOutStartRemainingMs = 0L
            if (!pendingCrossfadeFadeIn || !crossfadeEnabledFlag || videoModePlaybackActive || mediaItem == null) {
                pendingCrossfadeFadeIn = false
                crossfadeFadeInDurationMs = 0L
                dspProcessor?.setCrossfadeMultiplier(1f)
            }
            resetPipelineForMediaItem(mediaItem)
            PlaybackAudioBridge.onMediaItemTransition(mediaItem?.mediaId)
            maybeScheduleCrossfadeMonitor()
        }

        override fun onMetadata(metadata: Metadata) {
            if (exoPlayer === standbyPlayer) {
                extractReplayGainFromMedia3Metadata(metadata)?.let { tags ->
                    standbyReplayGainTags = tags
                }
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
            if (exoPlayer === standbyPlayer) {
                val activeFormat = findSelectedAudioFormat(tracks)
                extractReplayGainFromMedia3Metadata(activeFormat?.metadata)?.let { tags ->
                    standbyReplayGainTags = tags
                }
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            val activeFormat = findSelectedAudioFormat(tracks)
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
            if (exoPlayer === standbyPlayer) {
                if (playbackState == Player.STATE_READY && exoPlayer.isPlaying) {
                    stepCrossfadeMonitor()
                    maybeScheduleCrossfadeMonitor()
                }
                return
            }
            if (exoPlayer === outgoingPlayer) {
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                    finishActiveOverlap()
                }
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            val pendingAutoAdvance = playbackState == Player.STATE_ENDED &&
                exoPlayer.repeatMode != Player.REPEAT_MODE_ONE &&
                PlaybackQueueBridge.shouldAutoAdvanceOnEnd()
            val alreadyDispatchedByCrossfade =
                crossfadeAdvanceDispatchedToken == crossfadeActiveItemToken
            val suppressed = endedTransitionGuard.onUnderlyingPlaybackStateChanged(
                rawState = playbackState,
                hasPendingNextTransition = pendingAutoAdvance,
            )
            if (suppressed && !alreadyDispatchedByCrossfade) {
                Log.i(TAG, "STATE_ENDED with pending next track; keeping foreground service alive during transition")
                PlaybackQueueBridge.onTrackEnded()
            }
            if (playbackState == Player.STATE_READY) {
                refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
            if (playbackState == Player.STATE_READY && exoPlayer.isPlaying) {
                maybeStartCrossfadeFadeIn()
                maybeScheduleCrossfadeMonitor()
            } else if (playbackState == Player.STATE_IDLE) {
                resetCrossfadeState()
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (exoPlayer === standbyPlayer) {
                if (isPlaying && exoPlayer.playbackState == Player.STATE_READY) {
                    stepCrossfadeMonitor()
                    maybeScheduleCrossfadeMonitor()
                }
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            if (isPlaying) {
                maybeStartCrossfadeFadeIn()
                maybeScheduleCrossfadeMonitor()
            } else if (outgoingPlayer == null && crossfadeFadeOutTriggeredToken != crossfadeActiveItemToken) {
                dspProcessor?.setCrossfadeMultiplier(1f)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            endedTransitionGuard.onPlayWhenReadyChanged(playWhenReady)
            if (!playWhenReady) {
                cancelCrossfadeMonitor()
            } else {
                maybeScheduleCrossfadeMonitor()
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                if (outgoingPlayer != null || standbyPlayer != null) {
                    cancelActiveOverlap()
                }
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            if (repeatMode == Player.REPEAT_MODE_ONE) {
                resetCrossfadeState()
            } else {
                maybeScheduleCrossfadeMonitor()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (exoPlayer === standbyPlayer) {
                standbyFailedTrackId = standbyPreparedTrackId
                releaseStandbyDeck()
                return
            }
            if (exoPlayer === outgoingPlayer) {
                finishActiveOverlap()
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            endedTransitionGuard.clear()
            resetCrossfadeState()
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
        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            val tracksFormat = findSelectedAudioFormat(exoPlayer.currentTracks)
            publishFormatTelemetry(
                exoPlayer = exoPlayer,
                simpleCache = simpleCache,
                tracksFormat = tracksFormat,
                decoderFormat = format,
            )
        }

        override fun onTracksChanged(
            eventTime: AnalyticsListener.EventTime,
            tracks: Tracks,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            val activeFormat = findSelectedAudioFormat(tracks)
            val decoderFormat = exoPlayer.audioFormat
            if (activeFormat != null || decoderFormat != null) {
                publishFormatTelemetry(
                    exoPlayer = exoPlayer,
                    simpleCache = simpleCache,
                    tracksFormat = activeFormat,
                    decoderFormat = decoderFormat,
                )
            } else {
                publishSourceOnly(exoPlayer, simpleCache)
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
                recordMeasuredContentBytes(uriString, totalBytes)
            }
            if (isFullRequest && loadEventInfo.bytesLoaded > 0L) {
                recordCompletedLoadBytes(uriString, loadEventInfo.bytesLoaded)
            }
            if (AudioPipelineBus.info.value.bitrateKbps <= 0) {
                refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
        }

        override fun onIsPlayingChanged(
            eventTime: AnalyticsListener.EventTime,
            isPlaying: Boolean,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            publishSourceOnly(exoPlayer, simpleCache)
            if (isPlaying && AudioPipelineBus.info.value.bitrateKbps <= 0) {
                refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
            dev.sonata.android.widget.SonataWidgetUpdater.pushPlaybackState(
                context = this@PlaybackService,
                isPlaying = isPlaying,
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                durationMs = exoPlayer.duration.coerceAtLeast(0L),
            )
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
    private fun findSelectedAudioFormat(tracks: Tracks): Format? {
        return tracks.groups
            .asSequence()
            .filter { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            .mapNotNull { group ->
                (0 until group.length)
                    .firstOrNull { group.isTrackSelected(it) }
                    ?.let { group.getTrackFormat(it) }
            }
            .firstOrNull()
    }

    @OptIn(UnstableApi::class)
    private fun resetPipelineForMediaItem(mediaItem: MediaItem?) {
        val nextMediaId = mediaItem?.mediaId.orEmpty()
        val uriString = mediaItem?.localConfiguration?.uri?.toString().orEmpty()
        val isOffline = uriString.startsWith("file://") || uriString.startsWith("content://")
        val sourceLabel = resolvePipelineSourceLabel(mediaItem)
        AudioPipelineBus.update { current ->
            if (current.mediaId == nextMediaId && current.mediaId.isNotBlank()) {
                current
            } else {
                current.copy(
                    sourceLabel = sourceLabel,
                    codec = "—",
                    bitrateKbps = 0,
                    sampleRateHz = 0,
                    channelCount = 0,
                    fromCache = false,
                    fromOfflineDownload = isOffline,
                    bitDepthBits = 0,
                    mediaId = nextMediaId,
                    measuredBadge = "",
                )
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun refreshFormatTelemetryIfPossible(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
    ) {
        val tracksFormat = findSelectedAudioFormat(exoPlayer.currentTracks)
        val decoderFormat = exoPlayer.audioFormat
        if (tracksFormat != null || decoderFormat != null) {
            publishFormatTelemetry(
                exoPlayer = exoPlayer,
                simpleCache = simpleCache,
                tracksFormat = tracksFormat,
                decoderFormat = decoderFormat,
            )
        }
    }

    @OptIn(UnstableApi::class)
    private fun queryCacheStatusAsync(
        simpleCache: SimpleCache,
        cacheKey: String?,
        isOffline: Boolean,
    ): Boolean {
        if (isOffline || cacheKey.isNullOrBlank()) return false
        if (cacheKey == lastCacheCheckKey) return lastCacheCheckResult
        serviceScope.launch {
            val cached = runCatching {
                simpleCache.getCachedBytes(cacheKey, 0L, 1L) > 0L
            }.getOrDefault(false)
            lastCacheCheckKey = cacheKey
            lastCacheCheckResult = cached
            AudioPipelineBus.update { current ->
                if (current.fromOfflineDownload || current.fromCache == cached) {
                    current
                } else {
                    current.copy(fromCache = cached)
                }
            }
        }
        return false
    }

    @OptIn(UnstableApi::class)
    private fun resolvePipelineSourceLabel(mediaItem: MediaItem?): String =
        Companion.resolvePipelineSourceLabel(
            mediaId = mediaItem?.mediaId.orEmpty(),
            uriString = mediaItem?.localConfiguration?.uri?.toString().orEmpty(),
        )

    @OptIn(UnstableApi::class)
    private fun publishFormatTelemetry(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
        tracksFormat: Format?,
        decoderFormat: Format?,
    ) {
        val mediaItem = exoPlayer.currentMediaItem
        val uri = mediaItem?.localConfiguration?.uri
        val uriString = uri?.toString().orEmpty()
        val isOffline = uriString.startsWith("file://") || uriString.startsWith("content://")
        val cacheKey = mediaItem?.localConfiguration?.customCacheKey
            ?: uriString.takeIf { it.isNotBlank() }
        val isCached = queryCacheStatusAsync(simpleCache, cacheKey, isOffline)
        val mediaId = mediaItem?.mediaId.orEmpty()
        val sourceLabel = resolvePipelineSourceLabel(mediaItem)

        val mime = tracksFormat?.sampleMimeType ?: decoderFormat?.sampleMimeType
        val codecs = tracksFormat?.codecs ?: decoderFormat?.codecs
        val codecLabel = normalizeAudioCodecLabel(mime, codecs).ifBlank { "PCM" }

        val sampleRateHz = decoderFormat?.sampleRate?.takeIf { it > 0 }
            ?: tracksFormat?.sampleRate?.takeIf { it > 0 }
            ?: 0
        val channelCount = decoderFormat?.channelCount?.takeIf { it > 0 }
            ?: tracksFormat?.channelCount?.takeIf { it > 0 }
            ?: 0
        val bitDepthBits = pcmEncodingToBitDepth(tracksFormat?.pcmEncoding ?: Format.NO_VALUE)
            .takeIf { it > 0 }
            ?: pcmEncodingToBitDepth(decoderFormat?.pcmEncoding ?: Format.NO_VALUE)

        val reportedAvgBps = tracksFormat?.averageBitrate?.takeIf { it > 0 }
            ?: decoderFormat?.averageBitrate?.takeIf { it > 0 }
            ?: Format.NO_VALUE
        val reportedPeakBps = tracksFormat?.bitrate?.takeIf { it > 0 }
            ?: decoderFormat?.bitrate?.takeIf { it > 0 }
            ?: Format.NO_VALUE

        val durationMs = exoPlayer.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
        val bufferedFullBytes = if (
            !isOffline &&
            !cacheKey.isNullOrBlank() &&
            durationMs > 0L &&
            exoPlayer.bufferedPosition >= durationMs - 500L
        ) {
            runCatching { simpleCache.getCachedBytes(cacheKey, 0L, Long.MAX_VALUE) }
                .getOrDefault(0L)
                .takeIf { it > 0L } ?: 0L
        } else {
            0L
        }

        val immediateContentBytes = when {
            uriString.isBlank() -> 0L
            else -> lookupMeasuredContentBytes(uriString)
                .takeIf { it > 0L }
                ?: uri?.getQueryParameter("clen")?.toLongOrNull()?.takeIf { it > 0L }
                ?: cacheKey?.let { key ->
                    runCatching { ContentMetadata.getContentLength(simpleCache.getContentMetadata(key)) }
                        .getOrDefault(0L)
                        .takeIf { it > 0L }
                }
                ?: lookupCompletedLoadBytes(uriString).takeIf { it > 0L }
                ?: bufferedFullBytes
        }

        val measuredBitrateKbps = resolveMeasuredBitrateKbps(
            reportedAverageBitrateBps = reportedAvgBps,
            reportedBitrateBps = reportedPeakBps,
            contentBytes = immediateContentBytes,
            durationMs = durationMs,
        )

        AudioPipelineBus.update { current ->
            val sameTrack = current.mediaId.isNotBlank() && current.mediaId == mediaId
            val effectiveCodec = if (codecLabel != "PCM" || !sameTrack || current.codec == "—") {
                codecLabel
            } else {
                current.codec
            }
            val effectiveBitrate = if (measuredBitrateKbps > 0) {
                measuredBitrateKbps
            } else if (sameTrack) {
                current.bitrateKbps
            } else {
                0
            }
            val effectiveSampleRate = if (sampleRateHz > 0) {
                sampleRateHz
            } else if (sameTrack) {
                current.sampleRateHz
            } else {
                0
            }
            val effectiveChannels = if (channelCount > 0) {
                channelCount
            } else if (sameTrack) {
                current.channelCount
            } else {
                0
            }
            val effectiveBitDepth = if (bitDepthBits > 0) {
                bitDepthBits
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
            val next = current.copy(
                sourceLabel = sourceLabel,
                codec = effectiveCodec,
                bitrateKbps = effectiveBitrate,
                sampleRateHz = effectiveSampleRate,
                channelCount = effectiveChannels,
                fromCache = isCached,
                fromOfflineDownload = isOffline,
                bitDepthBits = effectiveBitDepth,
                mediaId = mediaId,
                measuredBadge = badge,
            )
            if (next == current) current else next
        }

        // For local files / content URIs with missing container bitrate, measure file size off Main thread.
        if (measuredBitrateKbps <= 0 && isOffline && uri != null && durationMs > 0L) {
            serviceScope.launch {
                val localBytes = resolveLocalContentSizeBytes(uri)
                if (localBytes > 0L) {
                    recordMeasuredContentBytes(uriString, localBytes)
                    val computed = resolveMeasuredBitrateKbps(
                        reportedAverageBitrateBps = Format.NO_VALUE,
                        reportedBitrateBps = Format.NO_VALUE,
                        contentBytes = localBytes,
                        durationMs = durationMs,
                    )
                    if (computed > 0) {
                        AudioPipelineBus.update { current ->
                            if (current.mediaId != mediaId) return@update current
                            val effectiveBitrate = if (current.bitrateKbps > 0) current.bitrateKbps else computed
                            val badge = formatMeasuredAudioBadge(
                                codec = current.codec,
                                bitrateKbps = effectiveBitrate,
                                sampleRateHz = current.sampleRateHz,
                                bitDepthBits = current.bitDepthBits,
                            )
                            val next = current.copy(
                                bitrateKbps = effectiveBitrate,
                                measuredBadge = badge,
                            )
                            if (next == current) current else next
                        }
                    }
                }
            }
        }
    }

    private fun resolveLocalContentSizeBytes(uri: Uri): Long {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme == null || scheme == "file") {
            val path = uri.path ?: return 0L
            return runCatching { File(path).takeIf { it.isFile }?.length() ?: 0L }.getOrDefault(0L)
        }
        if (scheme == "content") {
            val afdLength = runCatching {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
            if (afdLength > 0L) return afdLength
            return runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    val col = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (col >= 0 && cursor.moveToFirst()) cursor.getLong(col) else 0L
                } ?: 0L
            }.getOrDefault(0L)
        }
        return 0L
    }

    @OptIn(UnstableApi::class)
    private fun publishSourceOnly(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
    ) {
        val mediaItem = exoPlayer.currentMediaItem
        val uriString = mediaItem?.localConfiguration?.uri?.toString().orEmpty()
        val isOffline = uriString.startsWith("file://") || uriString.startsWith("content://")
        val cacheKey = mediaItem?.localConfiguration?.customCacheKey
            ?: uriString.takeIf { it.isNotBlank() }
        val isCached = queryCacheStatusAsync(simpleCache, cacheKey, isOffline)
        val mediaId = mediaItem?.mediaId.orEmpty()
        val sourceLabel = resolvePipelineSourceLabel(mediaItem)
        AudioPipelineBus.update { current ->
            val next = current.copy(
                sourceLabel = sourceLabel,
                fromCache = isCached,
                fromOfflineDownload = isOffline,
                mediaId = mediaId.ifBlank { current.mediaId },
            )
            if (next == current) current else next
        }
    }

    internal fun togglePlayPauseFromWidget(): Boolean {
        val sessionPlayer = mediaSession?.player
        val player = sessionPlayer ?: exoPlayerInstance ?: return false
        if (player.mediaItemCount <= 0) return false
        if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
        return true
    }

    internal fun applyPlaybackSpeedInternal(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        postOnPlayer {
            runCatching { exoPlayerInstance?.setPlaybackSpeed(clamped) }
            runCatching { standbyPlayer?.setPlaybackSpeed(clamped) }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applySkipSilenceInternal(enabled: Boolean) {
        postOnPlayer {
            val effective = if (videoModePlaybackActive) false else enabled
            runCatching { exoPlayerInstance?.skipSilenceEnabled = effective }
            runCatching { standbyPlayer?.skipSilenceEnabled = effective }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun setVideoModePlaybackInternal(active: Boolean) {
        videoModePlaybackActive = active
        postOnPlayer {
            val player = exoPlayerInstance ?: return@postOnPlayer
            runCatching {
                player.skipSilenceEnabled = if (active) false else PlaybackAudioBridge.isSkipSilenceEnabled()
                if (active) {
                    // Music Video playback never applies audio crossfade ramps.
                    resetCrossfadeState()
                } else {
                    player.clearVideoSurface()
                    maybeScheduleCrossfadeMonitor()
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    internal fun applyGaplessInternal(enabled: Boolean) {
        gaplessEnabledFlag = enabled
        postOnPlayer {
            runCatching { exoPlayerInstance?.pauseAtEndOfMediaItems = !enabled }
            runCatching { standbyPlayer?.pauseAtEndOfMediaItems = !enabled }
        }
    }

    internal fun applyEqualizerInternal(enabled: Boolean, bandsDb: List<Float>) {
        dspProcessor?.updateEqualizer(enabled, bandsDb)
        outgoingDspProcessor?.updateEqualizer(enabled, bandsDb)
        standbyDspProcessor?.updateEqualizer(enabled, bandsDb)
    }

    private fun registerOutputDeviceCallback(handler: Handler?) {
        val am = runCatching { getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        audioManager = am
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refreshActiveOutputDevice(am)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refreshActiveOutputDevice(am)
            }
        }
        audioDeviceCallback = callback
        am.registerAudioDeviceCallback(callback, handler)
        refreshActiveOutputDevice(am)
    }

    private fun unregisterOutputDeviceCallback() {
        val cb = audioDeviceCallback ?: return
        runCatching { audioManager?.unregisterAudioDeviceCallback(cb) }
        audioDeviceCallback = null
        audioManager = null
    }

    private fun refreshActiveOutputDevice(am: AudioManager) {
        val rawDevices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device ->
            RawOutputDevice(
                type = device.type,
                productName = device.productName?.toString().orEmpty(),
                address = device.address.orEmpty(),
            )
        }
        PlaybackAudioBridge.updateOutputDevice(classifyActiveOutputDevice(rawDevices))
    }

    internal fun applyNormalizationInternal(mode: NormalizationMode, replayGainLinear: Float) {
        dspProcessor?.updateNormalization(mode, replayGainLinear)
    }

    internal fun currentNormalizationGainDb(): Float? = dspProcessor?.currentNormalizationGainDb()

    internal fun applyCrossfadeInternal(enabled: Boolean, seconds: Int) {
        val clamped = clampCrossfadeSeconds(seconds)
        crossfadeEnabledFlag = enabled && clamped > 0
        crossfadeDurationMs = clamped.coerceAtLeast(1) * 1_000L
        postOnPlayer {
            if (!crossfadeEnabledFlag || videoModePlaybackActive) {
                resetCrossfadeState()
            } else {
                maybeScheduleCrossfadeMonitor()
            }
        }
    }

    internal fun applySleepFadeMultiplierInternal(multiplier: Float) {
        dspProcessor?.setSleepFadeMultiplier(multiplier)
        outgoingDspProcessor?.setSleepFadeMultiplier(multiplier)
        standbyDspProcessor?.setSleepFadeMultiplier(multiplier)
    }

    internal fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?) {
        postOnPlayer {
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

    internal fun cancelActiveCrossfadeInternal() {
        postOnPlayer {
            cancelActiveOverlap()
            if (!pendingCrossfadeFadeIn && crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeAdvanceDispatchedToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                dspProcessor?.setCrossfadeMultiplier(1f)
            }
        }
    }

    private fun shouldRunCrossfadeMonitor(): Boolean {
        val player = exoPlayerInstance ?: return false
        return crossfadeEnabledFlag &&
            !videoModePlaybackActive &&
            (player.isPlaying || pendingCrossfadeFadeIn || standbyPlayer != null) &&
            player.playbackState == Player.STATE_READY
    }

    private fun maybeScheduleCrossfadeMonitor() {
        if (shouldRunCrossfadeMonitor()) {
            scheduleCrossfadeMonitor()
        }
    }

    private fun scheduleCrossfadeMonitor() {
        if (isServiceDestroyed || crossfadeMonitorScheduled) return
        val handler = playerHandler ?: return
        val intervalMs = if (outgoingPlayer != null || standbyPlayer != null) {
            CROSSFADE_OVERLAP_POLL_INTERVAL_MS
        } else {
            CROSSFADE_POLL_INTERVAL_MS
        }
        crossfadeMonitorScheduled = true
        handler.postDelayed(crossfadeMonitorRunnable, intervalMs)
    }

    private fun cancelCrossfadeMonitor() {
        if (crossfadeMonitorScheduled) {
            playerHandler?.removeCallbacks(crossfadeMonitorRunnable)
            crossfadeMonitorScheduled = false
        }
    }

    private fun handleOverlapPause() {
        postOnPlayer {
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

    private fun handleOverlapPlay() {
        postOnPlayer {
            if (outgoingPlayer != null && activeOverlapOutgoingPaused) {
                runCatching { outgoingPlayer?.play() }
                activeOverlapOutgoingPaused = false
                activeOverlapLastTickMs = android.os.SystemClock.elapsedRealtime()
            }
            maybeScheduleCrossfadeMonitor()
        }
    }

    private fun maybeStartCrossfadeFadeIn() {
        if (!pendingCrossfadeFadeIn) return
        if (!crossfadeEnabledFlag || videoModePlaybackActive) {
            pendingCrossfadeFadeIn = false
            dspProcessor?.setCrossfadeMultiplier(1f)
            return
        }
        if (crossfadeFadeInDurationMs <= 0L) {
            crossfadeFadeInStartMs = android.os.SystemClock.elapsedRealtime()
            crossfadeFadeInDurationMs = (crossfadeDurationMs / 2L).coerceIn(300L, 1_500L)
            dspProcessor?.setCrossfadeMultiplier(0f)
        }
    }

    private fun stepCrossfadeMonitor() {
        val player = exoPlayerInstance ?: return
        if (!crossfadeEnabledFlag || videoModePlaybackActive) {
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
            val nowMs = android.os.SystemClock.elapsedRealtime()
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
            dspProcessor?.setCrossfadeMultiplier(inGain)
            val progress = (activeOverlapElapsedMs.toFloat() / overlapDuration.toFloat()).coerceIn(0f, 1f)
            val rampedRatio = if (activeOverlapTempoRatio != 1.0f) {
                computeRaisedCosineTempoRatio(activeOverlapTempoRatio, 1.0f, progress)
            } else {
                1.0f
            }
            if (activeOverlapTempoRatio != 1.0f) {
                val targetSpeed = (PlaybackAudioBridge.currentPlaybackSpeed() * rampedRatio).coerceIn(0.5f, 2.0f)
                runCatching { player.playbackParameters = PlaybackParameters(targetSpeed, 1.0f) }
            }
            PlaybackAudioBridge.updateMixingState(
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
            val elapsed = (android.os.SystemClock.elapsedRealtime() - crossfadeFadeInStartMs).coerceAtLeast(0L)
            val gain = computeCrossfadeGain(
                phase = CrossfadePhase.FADE_IN,
                elapsedMs = elapsed,
                durationMs = crossfadeFadeInDurationMs.coerceAtLeast(1L),
                videoModeActive = videoModePlaybackActive,
            )
            dspProcessor?.setCrossfadeMultiplier(gain)
            if (elapsed >= crossfadeFadeInDurationMs.coerceAtLeast(1L)) {
                pendingCrossfadeFadeIn = false
                crossfadeFadeInDurationMs = 0L
                dspProcessor?.setCrossfadeMultiplier(1f)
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

        val staged = PlaybackAudioBridge.currentStagedCrossfadeNext()

        // If staged track is explicitly bypassed (e.g. consecutive same album), let Media3 transition naturally.
        if (staged?.bypassed == true) {
            releaseStandbyDeck()
            if (crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken &&
                crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
            ) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                dspProcessor?.setCrossfadeMultiplier(1f)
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

        // If user sought backward out of the crossfade window, restore full gain and release standby.
        if (position < triggerThresholdPosMs - 1_000L) {
            if (standbyPlayer != null) {
                releaseStandbyDeck()
            }
            if (crossfadeFadeOutTriggeredToken == crossfadeActiveItemToken &&
                crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
            ) {
                crossfadeFadeOutTriggeredToken = -1
                crossfadeFadeOutStartRemainingMs = 0L
                dspProcessor?.setCrossfadeMultiplier(1f)
            }
            return
        }

        if (position < triggerThresholdPosMs) return
        if (!PlaybackQueueBridge.shouldAutoAdvanceOnEnd()) {
            releaseStandbyDeck()
            return
        }

        // 3. Dual-deck overlap path when next track is staged and not failed.
        if (staged != null && standbyFailedTrackId != staged.trackId) {
            val currentStandby = standbyPlayer
            if (currentStandby == null || standbyPreparedTrackId != staged.trackId) {
                prepareStandbyDeck(staged)
                dspProcessor?.setCrossfadeMultiplier(1f)
                return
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

            val waitElapsedMs = (android.os.SystemClock.elapsedRealtime() - standbyPrepareStartedMs)
                .coerceAtLeast(0L)
            if (waitElapsedMs <= STANDBY_BUFFER_TIMEOUT_MS) {
                // Keep outgoing track at full 1f gain while standby buffers so zero silence occurs.
                dspProcessor?.setCrossfadeMultiplier(1f)
                return
            }

            // Standby timed out after 1.5s: release it and fall back cleanly.
            Log.w(TAG, "Standby crossfade buffer timeout for track=${staged.trackId}; falling back")
            standbyFailedTrackId = staged.trackId
            releaseStandbyDeck()
        }

        // 4. Single-deck equal-power fallback when staged == null (or standby failed).
        stepSingleDeckCrossfadeFallback(remainingMs = remainingMs)
    }

    @OptIn(UnstableApi::class)
    private fun prepareStandbyDeck(staged: StagedCrossfadeNext) {
        releaseStandbyDeck()
        val (sbPlayer, sbProcessor) = buildDeckPlayer(handleAudioFocus = false)
        standbyPlayer = sbPlayer
        standbyDspProcessor = sbProcessor
        standbyPreparedTrackId = staged.trackId
        standbyPrepareStartedMs = android.os.SystemClock.elapsedRealtime()
        standbyReplayGainTags = null

        sbProcessor.updateEqualizer(
            PlaybackAudioBridge.currentEqEnabled(),
            PlaybackAudioBridge.currentEqBandsDb(),
        )
        sbProcessor.updateNormalization(
            PlaybackAudioBridge.currentNormalizationMode(),
            1.0f,
        )
        sbProcessor.setSleepFadeMultiplier(PlaybackAudioBridge.currentSleepFadeMultiplier())
        sbProcessor.setCrossfadeMultiplier(0f)

        val baseSpeed = PlaybackAudioBridge.currentPlaybackSpeed()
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
        sbPlayer.skipSilenceEnabled = if (videoModePlaybackActive) false else PlaybackAudioBridge.isSkipSilenceEnabled()
        sbPlayer.repeatMode = exoPlayerInstance?.repeatMode ?: Player.REPEAT_MODE_OFF
        sbPlayer.pauseAtEndOfMediaItems = !gaplessEnabledFlag

        if (staged.inCueMs >= 50L) {
            sbPlayer.setMediaItem(staged.mediaItem, staged.inCueMs)
        } else {
            sbPlayer.setMediaItem(staged.mediaItem)
        }
        sbPlayer.prepare()
        sbPlayer.play()
    }

    @OptIn(UnstableApi::class)
    private fun promoteStandbyDeck(
        oldPlayer: ExoPlayer,
        newPlayer: ExoPlayer,
        staged: StagedCrossfadeNext,
        remainingMs: Long,
        windowMs: Long,
    ) {
        val oldDsp = dspProcessor
        val newDsp = standbyDspProcessor ?: return
        val cachedTags = standbyReplayGainTags

        // Transfer audio focus cleanly from outgoing deck to incoming deck.
        runCatching { oldPlayer.setAudioAttributes(musicAudioAttributes, false) }
        runCatching { newPlayer.setAudioAttributes(musicAudioAttributes, true) }

        newPlayer.repeatMode = oldPlayer.repeatMode
        oldPlayer.repeatMode = Player.REPEAT_MODE_OFF
        runCatching { oldPlayer.clearVideoSurface() }

        standbyPlayer = null
        standbyDspProcessor = null
        standbyPreparedTrackId = null
        standbyPrepareStartedMs = 0L
        standbyFailedTrackId = null
        standbyReplayGainTags = null

        outgoingPlayer = oldPlayer
        outgoingDspProcessor = oldDsp
        exoPlayerInstance = newPlayer
        dspProcessor = newDsp

        crossfadeActiveItemToken += 1
        crossfadeFadeOutTriggeredToken = -1
        crossfadeAdvanceDispatchedToken = -1
        crossfadeFadeOutStartRemainingMs = 0L
        pendingCrossfadeFadeIn = false
        crossfadeFadeInDurationMs = 0L
        endedTransitionGuard.clear()

        activeOverlapDurationMs = remainingMs
            .coerceIn(CrossfadePolicy.MIN_OVERLAP_DURATION_MS, windowMs.coerceAtLeast(CrossfadePolicy.MIN_OVERLAP_DURATION_MS))
        activeOverlapElapsedMs = 0L
        activeOverlapLastTickMs = android.os.SystemClock.elapsedRealtime()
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

        PlaybackAudioBridge.updateMixingState(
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

        PlaybackAudioBridge.clearStagedCrossfadeIfMatches(staged.trackId)

        mediaSession?.setPlayer(createSessionPlayer(newPlayer))

        val promotedItem = newPlayer.currentMediaItem ?: staged.mediaItem
        resetPipelineForMediaItem(promotedItem)
        PlaybackAudioBridge.onMediaItemTransition(promotedItem.mediaId)
        PlaybackAudioBridge.syncAllTo(this)

        cachedSimpleCache?.let { cache ->
            refreshFormatTelemetryIfPossible(newPlayer, cache)
        }
        val activeFormatTags = extractReplayGainFromMedia3Metadata(
            findSelectedAudioFormat(newPlayer.currentTracks)?.metadata,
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

        PlaybackQueueBridge.onCrossfadeCommitted(staged.trackId)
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
            videoModeActive = videoModePlaybackActive,
        )
        dspProcessor?.setCrossfadeMultiplier(fadeOutGain)

        if ((remainingMs <= CROSSFADE_TAIL_MS || elapsedInWindow >= totalFadeOutMs) &&
            crossfadeAdvanceDispatchedToken != crossfadeActiveItemToken
        ) {
            crossfadeAdvanceDispatchedToken = crossfadeActiveItemToken
            pendingCrossfadeFadeIn = true
            crossfadeFadeInDurationMs = 0L
            endedTransitionGuard.onUnderlyingPlaybackStateChanged(
                rawState = Player.STATE_ENDED,
                hasPendingNextTransition = true,
            )
            PlaybackQueueBridge.onTrackEnded()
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
                exoPlayerInstance?.playbackParameters = PlaybackParameters(
                    PlaybackAudioBridge.currentPlaybackSpeed().coerceIn(0.5f, 2.0f),
                    1.0f,
                )
            }
        }
        PlaybackAudioBridge.clearMixingState()
    }

    private fun finishActiveOverlap() {
        releaseOutgoingDeck()
        dspProcessor?.setCrossfadeMultiplier(1f)
    }

    private fun cancelActiveOverlap() {
        val hadOverlap = outgoingPlayer != null
        releaseOutgoingDeck()
        releaseStandbyDeck()
        standbyFailedTrackId = null
        if (hadOverlap) {
            dspProcessor?.setCrossfadeMultiplier(1f)
        }
    }

    private fun resetCrossfadeState() {
        cancelCrossfadeMonitor()
        releaseOutgoingDeck()
        releaseStandbyDeck()
        standbyFailedTrackId = null
        crossfadeFadeOutTriggeredToken = -1
        crossfadeAdvanceDispatchedToken = -1
        crossfadeFadeOutStartRemainingMs = 0L
        pendingCrossfadeFadeIn = false
        crossfadeFadeInDurationMs = 0L
        dspProcessor?.setCrossfadeMultiplier(1f)
    }

    internal fun clearEndedTransitionSuppressionInternal() {
        endedTransitionGuard.clear()
        postOnPlayer {
            pendingCrossfadeFadeIn = false
            crossfadeFadeInDurationMs = 0L
            dspProcessor?.setCrossfadeMultiplier(1f)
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
            resetCrossfadeState()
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

    @OptIn(UnstableApi::class)
    private fun createLibrarySessionCallback(): MediaLibrarySession.Callback =
        object : MediaLibrarySession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                val trusted = isTrustedMediaController(
                    controllerPackage = controller.packageName,
                    controllerUid = controller.uid,
                    ownPackage = packageName,
                    ownUid = Process.myUid(),
                    isNotificationController = session.isMediaNotificationController(controller),
                    isAutomotiveController = session.isAutomotiveController(controller),
                    isAutoCompanionController = session.isAutoCompanionController(controller),
                    isSystemTrustedForMediaControl = controller.isTrusted,
                )
                if (!trusted) {
                    Log.w(
                        TAG,
                        "Rejected untrusted media controller: ${controller.packageName} (uid=${controller.uid})",
                    )
                    return MediaSession.ConnectionResult.reject()
                }
                return super.onConnect(session, controller)
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<MediaItem>> {
                return Futures.immediateFuture(
                    LibraryResult.ofItem(PlaybackAudioBridge.autoBrowser.getRootItem(), params),
                )
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<com.google.common.collect.ImmutableList<MediaItem>>> {
                val children = PlaybackAudioBridge.autoBrowser.getChildren(parentId, page, pageSize)
                    ?: return Futures.immediateFuture(
                        LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
                    )
                return Futures.immediateFuture(
                    LibraryResult.ofItemList(children, params),
                )
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String,
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val item = PlaybackAudioBridge.autoBrowser.getItem(mediaId)
                    ?: return Futures.immediateFuture(
                        LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
                    )
                return Futures.immediateFuture(LibraryResult.ofItem(item, null))
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<Void>> {
                val results = PlaybackAudioBridge.autoBrowser.search(query)
                session.notifySearchResultChanged(browser, query, results.size, params)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?,
            ): ListenableFuture<LibraryResult<com.google.common.collect.ImmutableList<MediaItem>>> {
                val results = PlaybackAudioBridge.autoBrowser.search(query, page, pageSize)
                return Futures.immediateFuture(LibraryResult.ofItemList(results, params))
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
            ): ListenableFuture<MutableList<MediaItem>> {
                val isInternalController = controller.packageName == packageName
                if (!isInternalController) {
                    val firstMediaId = mediaItems.firstNotNullOfOrNull { item ->
                        item.mediaId.trim().takeIf { it.isNotEmpty() }
                    }
                    if (firstMediaId != null) {
                        PlaybackQueueBridge.onPlayMediaId(firstMediaId)
                    } else if (mediaItems.any { it.localConfiguration != null }) {
                        Log.w(TAG, "Rejected untrusted external URI addMediaItems from ${controller.packageName}")
                    }
                    return Futures.immediateFuture(mutableListOf())
                }
                val resolved = mediaItems.map { requested ->
                    if (requested.localConfiguration != null) {
                        requested
                    } else {
                        PlaybackAudioBridge.autoBrowser.getItem(requested.mediaId) ?: requested
                    }
                }.toMutableList()
                val firstNeedsResolution = resolved.firstOrNull()?.let {
                    it.localConfiguration == null && it.mediaId.isNotBlank()
                } == true
                if (firstNeedsResolution) {
                    PlaybackQueueBridge.onPlayMediaId(resolved.first().mediaId)
                }
                return Futures.immediateFuture(resolved)
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val isInternalController = controller.packageName == packageName
                if (!isInternalController) {
                    val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                    val mediaId = target?.mediaId?.trim().orEmpty()
                    if (mediaId.isNotBlank()) {
                        PlaybackQueueBridge.onPlayMediaId(mediaId)
                    } else if (mediaItems.any { it.localConfiguration != null }) {
                        Log.w(TAG, "Rejected untrusted external URI setMediaItems from ${controller.packageName}")
                    }
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(
                            emptyList(),
                            C.INDEX_UNSET,
                            C.TIME_UNSET,
                        ),
                    )
                }
                val hasExternalUri = mediaItems.any { it.localConfiguration != null }
                if (!hasExternalUri && mediaItems.isNotEmpty()) {
                    val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.first()
                    if (target.mediaId.isNotBlank()) {
                        PlaybackQueueBridge.onPlayMediaId(target.mediaId)
                        return Futures.immediateFuture(
                            MediaSession.MediaItemsWithStartPosition(
                                emptyList(),
                                C.INDEX_UNSET,
                                C.TIME_UNSET,
                            ),
                        )
                    }
                }
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
        }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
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

    override fun onDestroy() {
        isServiceDestroyed = true
        endedTransitionGuard.clear()
        cancelCrossfadeMonitor()
        releaseOutgoingDeck()
        releaseStandbyDeck()
        dspProcessor?.updateNormalization(NormalizationMode.OFF, 1.0f)
        dspProcessor?.setCrossfadeMultiplier(1f)
        dspProcessor?.setSleepFadeMultiplier(1f)
        dspProcessor = null
        serviceScope.cancel()
        if (PlaybackAudioBridge.activeService === this) {
            PlaybackAudioBridge.activeService = null
        }
        unregisterOutputDeviceCallback()
        playerHandler?.removeCallbacksAndMessages(null)
        playerHandler = null
        val activePlayer = exoPlayerInstance
        exoPlayerInstance = null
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

    @UnstableApi
    private class QueueAwarePlayer(
        delegate: ExoPlayer,
        private val endedTransitionGuard: EndedStateTransitionGuard,
        private val onPauseOverride: (() -> Unit)? = null,
        private val onPlayOverride: (() -> Unit)? = null,
        private val onCancelOverlapOverride: (() -> Unit)? = null,
    ) : ForwardingPlayer(delegate) {
        override fun getPlaybackState(): Int =
            endedTransitionGuard.effectivePlaybackState(super.getPlaybackState())

        override fun pause() {
            endedTransitionGuard.clear()
            super.pause()
            onPauseOverride?.invoke()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            super.setPlayWhenReady(playWhenReady)
            if (playWhenReady) {
                onPlayOverride?.invoke()
            } else {
                endedTransitionGuard.clear()
                onPauseOverride?.invoke()
            }
        }

        override fun stop() {
            endedTransitionGuard.clear()
            onCancelOverlapOverride?.invoke()
            super.stop()
        }

        override fun setMediaItem(mediaItem: MediaItem) {
            onCancelOverlapOverride?.invoke()
            super.setMediaItem(mediaItem)
        }

        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            onCancelOverlapOverride?.invoke()
            super.setMediaItem(mediaItem, startPositionMs)
        }

        override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
            onCancelOverlapOverride?.invoke()
            super.setMediaItem(mediaItem, resetPosition)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>) {
            onCancelOverlapOverride?.invoke()
            super.setMediaItems(mediaItems)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
            onCancelOverlapOverride?.invoke()
            super.setMediaItems(mediaItems, resetPosition)
        }

        override fun setMediaItems(
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ) {
            onCancelOverlapOverride?.invoke()
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }

        override fun clearMediaItems() {
            onCancelOverlapOverride?.invoke()
            super.clearMediaItems()
        }

        override fun getAvailableCommands(): Player.Commands {
            val builder = super.getAvailableCommands().buildUpon()
            if (mediaItemCount > 0 || PlaybackQueueBridge.canSkipNext()) {
                builder.add(COMMAND_SEEK_TO_NEXT)
                builder.add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            }
            if (mediaItemCount > 0 || PlaybackQueueBridge.canSkipPrevious()) {
                builder.add(COMMAND_SEEK_TO_PREVIOUS)
                builder.add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            }
            return builder.build()
        }

        override fun isCommandAvailable(command: Int): Boolean {
            return when (command) {
                COMMAND_SEEK_TO_NEXT,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ->
                    super.isCommandAvailable(command) || PlaybackQueueBridge.canSkipNext()
                COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                    super.isCommandAvailable(command) || PlaybackQueueBridge.canSkipPrevious()
                else -> super.isCommandAvailable(command)
            }
        }

        override fun hasNextMediaItem(): Boolean =
            super.hasNextMediaItem() || PlaybackQueueBridge.canSkipNext()

        override fun hasPreviousMediaItem(): Boolean =
            super.hasPreviousMediaItem() || PlaybackQueueBridge.canSkipPrevious()

        override fun seekToNext() {
            if (super.hasNextMediaItem()) {
                super.seekToNext()
            } else {
                PlaybackQueueBridge.onSkipNext()
            }
        }

        override fun seekToNextMediaItem() {
            if (super.hasNextMediaItem()) {
                super.seekToNextMediaItem()
            } else {
                PlaybackQueueBridge.onSkipNext()
            }
        }

        override fun seekToPrevious() {
            if (super.hasPreviousMediaItem()) {
                super.seekToPrevious()
            } else {
                PlaybackQueueBridge.onSkipPrevious()
            }
        }

        override fun seekToPreviousMediaItem() {
            if (super.hasPreviousMediaItem()) {
                super.seekToPreviousMediaItem()
            } else {
                PlaybackQueueBridge.onSkipPrevious()
            }
        }

        override fun play() {
            if (mediaItemCount == 0) {
                PlaybackQueueBridge.onPlayFromEmpty()
            } else {
                super.play()
                onPlayOverride?.invoke()
            }
        }
    }

    @UnstableApi
    private class ClientAwareHttpDataSourceFactory : DataSource.Factory {
        override fun createDataSource(): DataSource = ClientAwareHttpDataSource()
    }

    @UnstableApi
    private class ClientAwareHttpDataSource : DataSource {
        private val transferListeners = mutableListOf<TransferListener>()
        private var delegate: DefaultHttpDataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners += transferListener
            delegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val profile = resolveHttpProfile(dataSpec.uri)
            val registeredHeaders = PlaybackAudioBridge.headersForStreamUrl(dataSpec.uri.toString())
            val customUa = registeredHeaders.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                ?.value
            val effectiveUa = if (profile.isGooglevideo) profile.userAgent else (customUa ?: profile.userAgent)
            val factory = getOrCreateHttpFactory(effectiveUa)

            val httpSource = factory.createDataSource()
            transferListeners.forEach { httpSource.addTransferListener(it) }
            delegate = httpSource

            val resolvedSpec = if (profile.isGooglevideo) {
                val filteredHeaders = dataSpec.httpRequestHeaders
                    .filterKeys { key ->
                        !key.equals("Origin", ignoreCase = true) &&
                            !key.equals("Referer", ignoreCase = true) &&
                            !key.equals("User-Agent", ignoreCase = true)
                    }
                    .toMutableMap()
                profile.origin?.let { filteredHeaders["Origin"] = it }
                profile.referer?.let { filteredHeaders["Referer"] = it }
                dataSpec.buildUpon()
                    .setHttpRequestHeaders(filteredHeaders)
                    .build()
            } else if (registeredHeaders.isNotEmpty()) {
                val mergedHeaders = dataSpec.httpRequestHeaders.toMutableMap()
                registeredHeaders.forEach { (key, value) ->
                    if (!key.equals("User-Agent", ignoreCase = true)) {
                        mergedHeaders[key] = value
                    }
                }
                dataSpec.buildUpon()
                    .setHttpRequestHeaders(mergedHeaders)
                    .build()
            } else {
                dataSpec
            }
            val openedLength = httpSource.open(resolvedSpec)
            val contentRangeTotal = parseHttpContentRangeTotal(httpSource.responseHeaders)
            val clenParam = dataSpec.uri.getQueryParameter("clen")?.toLongOrNull()?.takeIf { it > 0L }
            val isFullRequest = dataSpec.position == 0L &&
                dataSpec.length == C.LENGTH_UNSET.toLong() &&
                !resolvedSpec.uri.toString().contains("range=", ignoreCase = true)
            val totalBytes = when {
                contentRangeTotal > 0L -> contentRangeTotal
                clenParam != null -> clenParam
                isFullRequest -> {
                    val headerLen = parseHttpContentLength(httpSource.responseHeaders)
                    when {
                        headerLen > 0L -> headerLen
                        openedLength > 0L -> openedLength
                        else -> 0L
                    }
                }
                else -> 0L
            }
            if (totalBytes > 0L) {
                recordMeasuredContentBytes(dataSpec.uri.toString(), totalBytes)
                httpSource.uri?.toString()?.let { finalUri ->
                    if (finalUri != dataSpec.uri.toString()) {
                        recordMeasuredContentBytes(finalUri, totalBytes)
                    }
                }
                if (AudioPipelineBus.info.value.bitrateKbps <= 0) {
                    PlaybackAudioBridge.activeService?.let { service ->
                        service.postOnPlayer {
                            val player = service.exoPlayerInstance
                            if (player != null) {
                                service.refreshFormatTelemetryIfPossible(
                                    exoPlayer = player,
                                    simpleCache = getOrCreateCache(service),
                                )
                            }
                        }
                    }
                }
            }
            return openedLength
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            return delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        override fun getUri(): Uri? = delegate?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            delegate?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                delegate?.close()
            } finally {
                delegate = null
            }
        }

        private data class HttpProfile(
            val isGooglevideo: Boolean,
            val userAgent: String,
            val origin: String? = null,
            val referer: String? = null,
        )

        private fun resolveHttpProfile(uri: Uri): HttpProfile {
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if (!host.endsWith("googlevideo.com")) {
                return HttpProfile(
                    isGooglevideo = false,
                    userAgent = DEFAULT_MOBILE_USER_AGENT,
                )
            }
            val client = uri.getQueryParameter("c")?.uppercase(Locale.ROOT).orEmpty()
            val cver = uri.getQueryParameter("cver")
            return when {
                client == "VISIONOS" -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = VISIONOS_USER_AGENT,
                )
                client.startsWith("IOS") -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = "com.google.ios.youtube/${cver ?: "20.10.4"} " +
                        "(iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)",
                )
                client == "ANDROID_VR" -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = "com.google.android.apps.youtube.vr.oculus/${cver ?: "1.65.10"} " +
                        "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                )
                client == "ANDROID_MUSIC" -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = "com.google.android.apps.youtube.music/${cver ?: "8.39.42"} " +
                        "(Linux; U; Android 15; en_US; Pixel 9 Pro; Build/AP4A.250205.002) gzip",
                )
                client.startsWith("ANDROID") -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = "com.google.android.youtube/${cver ?: "21.26.364"} " +
                        "(Linux; U; Android 15; en_US; Pixel 9 Pro; Build/AP4A.250205.002; Cronet/132.0.6834.79) gzip",
                )
                client == "WEB_REMIX" -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = WEB_USER_AGENT,
                    origin = "https://music.youtube.com",
                    referer = "https://music.youtube.com/",
                )
                client.startsWith("TVHTML5") -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
                    origin = "https://www.youtube.com",
                    referer = "https://www.youtube.com/",
                )
                client.startsWith("WEB") || client == "MWEB" -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = WEB_USER_AGENT,
                    origin = "https://www.youtube.com",
                    referer = "https://www.youtube.com/",
                )
                else -> HttpProfile(
                    isGooglevideo = true,
                    userAgent = "com.google.ios.youtube/${cver ?: "20.10.4"} " +
                        "(iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)",
                )
            }
        }
    }

    /**
     * Fetches progressive `googlevideo.com` streams as bounded 1 MiB ranges rather than a single
     * open-ended read, avoiding server-side rate throttling while keeping non-googlevideo
     * requests as a direct passthrough.
     */
    @UnstableApi
    private class ChunkedDataSource(
        private val upstream: DataSource,
        private val chunkBytes: Long,
    ) : DataSource {
        private var baseSpec: DataSpec? = null
        private var position = 0L
        private var bytesRemaining = 0L
        private var chunkRemaining = 0L
        private var chunkOpen = false
        private var passthrough = false
        private var effectiveChunkBytes = chunkBytes

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            baseSpec = dataSpec
            position = dataSpec.position

            val host = dataSpec.uri.host?.lowercase(Locale.ROOT).orEmpty()
            val total = dataSpec.uri.getQueryParameter("clen")?.toLongOrNull()
            if (!host.endsWith("googlevideo.com") || total == null) {
                passthrough = true
                chunkOpen = true
                return upstream.open(dataSpec)
            }

            passthrough = false
            val client = dataSpec.uri.getQueryParameter("c")?.uppercase(Locale.ROOT).orEmpty()
            effectiveChunkBytes = if (client == "ANDROID_VR" || client.startsWith("TVHTML5_SIMPLY")) {
                minOf(chunkBytes, NARROW_RANGE_BYTES)
            } else {
                chunkBytes
            }
            val end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                total
            } else {
                minOf(total, position + dataSpec.length)
            }
            bytesRemaining = (end - position).coerceAtLeast(0L)
            if (bytesRemaining > 0L) {
                openChunk()
            }
            return bytesRemaining
        }

        private fun openChunk() {
            val length = minOf(effectiveChunkBytes, bytesRemaining)
            val spec = requireNotNull(baseSpec).buildUpon()
                .setPosition(position)
                .setLength(length)
                .build()
            var lastError: Exception? = null
            for (attempt in 0..MAX_TRANSIENT_CHUNK_RETRIES) {
                try {
                    upstream.open(spec)
                    chunkRemaining = length
                    chunkOpen = true
                    return
                } catch (e: InterruptedIOException) {
                    throw e
                } catch (e: androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                    val code = e.responseCode
                    val client = spec.uri.getQueryParameter("c") ?: "unknown"
                    Log.w(TAG, "Chunk $position-${position + length - 1} HTTP $code for $client")
                    if (code !in 500..599 || attempt == MAX_TRANSIENT_CHUNK_RETRIES) {
                        throw e
                    }
                    lastError = e
                } catch (e: Exception) {
                    val client = spec.uri.getQueryParameter("c") ?: "unknown"
                    Log.w(TAG, "Chunk $position-${position + length - 1} attempt ${attempt + 1} failed for $client: ${e.message}")
                    if (attempt == MAX_TRANSIENT_CHUNK_RETRIES) {
                        throw e
                    }
                    lastError = e
                }
                runCatching { upstream.close() }
                try {
                    Thread.sleep(if (attempt == 0) 150L else 400L)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Interrupted during chunk retry").apply { initCause(ie) }
                }
            }
            throw (lastError ?: java.io.IOException("Failed to open chunk at $position"))
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (passthrough) return upstream.read(buffer, offset, length)
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

            repeat(MAX_EMPTY_RANGES) {
                if (chunkRemaining == 0L) {
                    closeChunk()
                    openChunk()
                }
                val toRead = minOf(length.toLong(), chunkRemaining).toInt()
                val read = upstream.read(buffer, offset, toRead)
                if (read != C.RESULT_END_OF_INPUT) {
                    position += read
                    chunkRemaining -= read
                    bytesRemaining -= read
                    return read
                }
                chunkRemaining = 0L
            }
            throw java.io.IOException("Stream truncated at $position ($bytesRemaining bytes remaining)")
        }

        private fun closeChunk() {
            if (chunkOpen) {
                try {
                    upstream.close()
                } finally {
                    chunkOpen = false
                }
            }
        }

        override fun getUri(): Uri? = upstream.uri ?: baseSpec?.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() {
            try {
                closeChunk()
            } finally {
                baseSpec = null
                bytesRemaining = 0L
                chunkRemaining = 0L
            }
        }

        class Factory(
            private val upstream: DataSource.Factory,
            private val chunkBytes: Long,
        ) : DataSource.Factory {
            override fun createDataSource(): DataSource =
                ChunkedDataSource(upstream.createDataSource(), chunkBytes)
        }
    }

    companion object {
        private const val TAG = "SonataPlayback"
        private const val MIN_CROSSFADE_TRACK_MS = CrossfadePolicy.MIN_CROSSFADE_TRACK_MS
        private const val CROSSFADE_POLL_INTERVAL_MS = 100L
        private const val CROSSFADE_OVERLAP_POLL_INTERVAL_MS = 40L
        private const val STANDBY_BUFFER_TIMEOUT_MS = 1_500L
        private const val CROSSFADE_TAIL_MS = 350L
        private const val MAX_EMPTY_RANGES = 5
        private const val MAX_TRANSIENT_CHUNK_RETRIES = 2
        private const val GOOGLEVIDEO_CHUNK_BYTES = 1024L * 1024L
        private const val NARROW_RANGE_BYTES = 512L * 1024L
        private const val EXO_CACHE_BYTES = 512L * 1024L * 1024L
        private const val MAX_CONTENT_BYTES_ENTRIES = 64

        private val contentBytesLock = Any()
        private val measuredContentBytesByUri = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_CONTENT_BYTES_ENTRIES
        }
        private val completedLoadBytesByUri = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_CONTENT_BYTES_ENTRIES
        }

        internal fun recordMeasuredContentBytes(uri: String, bytes: Long) {
            if (uri.isBlank() || bytes <= 0L) return
            synchronized(contentBytesLock) {
                measuredContentBytesByUri[uri] = bytes
            }
            if (AudioPipelineBus.info.value.bitrateKbps <= 0) {
                PlaybackAudioBridge.activeService?.let { service ->
                    service.postOnPlayer {
                        val player = service.exoPlayerInstance
                        if (player != null) {
                            service.refreshFormatTelemetryIfPossible(
                                exoPlayer = player,
                                simpleCache = getOrCreateCache(service),
                            )
                        }
                    }
                }
            }
        }

        internal fun resolvePipelineSourceLabel(mediaId: String, uriString: String): String {
            val isOffline = uriString.startsWith("file://") || uriString.startsWith("content://")
            return when {
                mediaId.startsWith("local:") -> "Local Music"
                mediaId.startsWith("smb:") -> "SMB"
                mediaId.startsWith("jellyfin:") -> "Jellyfin"
                mediaId.startsWith("subsonic:") -> "Subsonic"
                mediaId.startsWith("webdav:") -> "WebDAV"
                isOffline -> "Offline Download"
                uriString.contains("googlevideo.com", ignoreCase = true) -> "YouTube Music"
                uriString.isNotBlank() -> "Audio Stream"
                else -> "Idle"
            }
        }

        private fun lookupMeasuredContentBytes(uri: String): Long {
            if (uri.isBlank()) return 0L
            synchronized(contentBytesLock) {
                return measuredContentBytesByUri[uri] ?: 0L
            }
        }

        private fun recordCompletedLoadBytes(uri: String, bytes: Long) {
            if (uri.isBlank() || bytes <= 0L) return
            synchronized(contentBytesLock) {
                completedLoadBytesByUri[uri] = bytes
            }
        }

        private fun lookupCompletedLoadBytes(uri: String): Long {
            if (uri.isBlank()) return 0L
            synchronized(contentBytesLock) {
                return completedLoadBytesByUri[uri] ?: 0L
            }
        }
        private const val VISIONOS_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        private const val DEFAULT_MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"

        private const val MAX_HTTP_FACTORIES_BY_UA = 16
        private val httpFactoriesLock = Any()

        @OptIn(UnstableApi::class)
        private val httpFactoriesByUa = object : LinkedHashMap<String, DefaultHttpDataSource.Factory>(
            MAX_HTTP_FACTORIES_BY_UA,
            0.75f,
            true,
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, DefaultHttpDataSource.Factory>?,
            ): Boolean = size > MAX_HTTP_FACTORIES_BY_UA
        }

        @OptIn(UnstableApi::class)
        private fun getOrCreateHttpFactory(userAgent: String): DefaultHttpDataSource.Factory {
            synchronized(httpFactoriesLock) {
                return httpFactoriesByUa.getOrPut(userAgent) {
                    DefaultHttpDataSource.Factory()
                        .setAllowCrossProtocolRedirects(false)
                        .setConnectTimeoutMs(8_000)
                        .setReadTimeoutMs(15_000)
                        .setUserAgent(userAgent)
                }
            }
        }

        @OptIn(UnstableApi::class)
        @Volatile
        private var sharedCache: SimpleCache? = null

        @OptIn(UnstableApi::class)
        fun getOrCreateCache(context: Context): SimpleCache {
            sharedCache?.let { return it }
            return synchronized(this) {
                sharedCache ?: SimpleCache(
                    File(context.cacheDir, "exo_media").apply { mkdirs() },
                    LeastRecentlyUsedCacheEvictor(EXO_CACHE_BYTES),
                    StandaloneDatabaseProvider(context.applicationContext),
                ).also { sharedCache = it }
            }
        }

        @OptIn(UnstableApi::class)
        fun evictCacheKey(cacheKey: String) {
            val active = sharedCache ?: return
            runCatching { active.removeResource(cacheKey) }
        }

        @OptIn(UnstableApi::class)
        fun clearMediaCache(context: Context) {
            val active = sharedCache
            if (active != null) {
                active.keys.toList().forEach { key ->
                    runCatching { active.removeResource(key) }
                }
            } else {
                File(context.cacheDir, "exo_media").deleteRecursively()
            }
        }
    }
}

internal fun isTrustedMediaController(
    controllerPackage: String,
    controllerUid: Int,
    ownPackage: String,
    ownUid: Int,
    isNotificationController: Boolean,
    isAutomotiveController: Boolean,
    isAutoCompanionController: Boolean,
    isSystemTrustedForMediaControl: Boolean,
): Boolean {
    val cleanPkg = controllerPackage.trim()
    if (cleanPkg.isEmpty()) return false
    if (cleanPkg == ownPackage && controllerUid == ownUid) return true
    if (controllerUid == Process.SYSTEM_UID) return true
    return isNotificationController ||
        isAutomotiveController ||
        isAutoCompanionController ||
        isSystemTrustedForMediaControl
}
