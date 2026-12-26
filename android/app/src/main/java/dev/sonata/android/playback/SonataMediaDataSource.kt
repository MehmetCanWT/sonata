package dev.sonata.android.playback

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.normalizeAudioCodecLabel
import dev.sonata.android.data.parseHttpContentLength
import dev.sonata.android.data.parseHttpContentRangeTotal
import dev.sonata.android.data.parseSourceBitDepthFromFormat
import dev.sonata.android.data.resolveMeasuredBitrateKbps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import kotlin.math.pow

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

/**
 * Shared LRU-bounded ExoPlayer media cache and measured byte/telemetry store.
 */
@OptIn(UnstableApi::class)
internal object MediaPipelineStore {
    private const val MIN_EXO_CACHE_BYTES = 256L * 1024L * 1024L
    private const val DEFAULT_EXO_CACHE_BYTES = 512L * 1024L * 1024L
    private const val MAX_EXO_CACHE_BYTES = 2048L * 1024L * 1024L
    internal const val LOSSLESS_PREWARM_MAX_BYTES = 3L * 1024L * 1024L
    internal const val LOSSY_PREWARM_MAX_BYTES = 2L * 1024L * 1024L
    internal const val PREWARM_SKIP_THRESHOLD_BYTES = 1536L * 1024L
    private const val MAX_CONTENT_BYTES_ENTRIES = 64
    private const val MAX_HTTP_FACTORIES_BY_UA = 16

    private val sharedOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .build()
    }

    private val contentBytesLock = Any()
    private val measuredContentBytesByUri = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_CONTENT_BYTES_ENTRIES
    }
    private val completedLoadBytesByUri = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_CONTENT_BYTES_ENTRIES
    }

    private val httpFactoriesLock = Any()
    private val httpFactoriesByUa = object : LinkedHashMap<String, HttpDataSource.Factory>(
        MAX_HTTP_FACTORIES_BY_UA,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, HttpDataSource.Factory>?,
        ): Boolean = size > MAX_HTTP_FACTORIES_BY_UA
    }

    @Volatile
    private var sharedCache: SimpleCache? = null

    fun getOrCreateHttpFactory(userAgent: String): HttpDataSource.Factory {
        synchronized(httpFactoriesLock) {
            return httpFactoriesByUa.getOrPut(userAgent) {
                OkHttpDataSource.Factory(sharedOkHttpClient)
                    .setUserAgent(userAgent)
            }
        }
    }

    fun isLosslessQualityBadge(badge: String): Boolean {
        val lower = badge.lowercase(Locale.ROOT)
        return lower.contains("flac") ||
            lower.contains("alac") ||
            lower.contains("hi-res") ||
            lower.contains("hires") ||
            lower.contains("24-bit") ||
            lower.contains("24bit") ||
            lower.contains("32-bit") ||
            lower.contains("32bit") ||
            lower.contains("lossless") ||
            lower.contains("wav") ||
            lower.contains("dsd")
    }

    fun stableStreamCacheKey(trackId: String, badge: String): String {
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) return ""
        val tier = if (isLosslessQualityBadge(badge)) "lossless" else "lossy"
        return "$cleanId:$tier"
    }

    fun prewarmMaxBytesForBadge(badge: String): Long =
        if (isLosslessQualityBadge(badge)) LOSSLESS_PREWARM_MAX_BYTES else LOSSY_PREWARM_MAX_BYTES

    @Volatile
    private var maxExoCacheBytes: Long = DEFAULT_EXO_CACHE_BYTES

    fun configureCacheMaxBytes(bytes: Long) {
        maxExoCacheBytes = bytes.coerceIn(MIN_EXO_CACHE_BYTES, MAX_EXO_CACHE_BYTES)
    }

    fun getOrCreateCache(context: Context): SimpleCache {
        sharedCache?.let { return it }
        return synchronized(this) {
            sharedCache ?: SimpleCache(
                File(context.cacheDir, "exo_media").apply { mkdirs() },
                LeastRecentlyUsedCacheEvictor(maxExoCacheBytes),
                StandaloneDatabaseProvider(context.applicationContext),
            ).also { sharedCache = it }
        }
    }

    fun evictCacheKey(cacheKey: String) {
        val active = sharedCache ?: return
        dev.sonata.android.data.runCatchingUnit { active.removeResource(cacheKey) }
    }

    /**
     * Pre-warms Media3's shared [SimpleCache] for [url] under [cacheKey] so the next track
     * (or replayed FLAC track) starts immediately from disk without waiting on upstream gateways.
     */
    @OptIn(UnstableApi::class)
    fun prewarmStreamCache(
        context: Context,
        url: String,
        cacheKey: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = LOSSY_PREWARM_MAX_BYTES,
    ) {
        if (!url.startsWith("http", ignoreCase = true) || cacheKey.isBlank() || maxBytes <= 0L) return
        dev.sonata.android.data.runCatchingUnit {
            val cache = getOrCreateCache(context)
            val alreadyCached = cache.getCachedBytes(cacheKey, 0L, maxBytes)
            if (alreadyCached >= minOf(PREWARM_SKIP_THRESHOLD_BYTES, maxBytes)) return
            val upstreamFactory = ChunkedDataSource.Factory(
                upstream = ClientAwareHttpDataSourceFactory(
                    headersProvider = { headers },
                    onContentBytesMeasured = { _, _ -> },
                ),
            )
            val cacheDataSource = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val spec = DataSpec.Builder()
                .setUri(Uri.parse(url))
                .setKey(cacheKey)
                .setPosition(0L)
                .setLength(maxBytes)
                .build()
            val writer = CacheWriter(
                cacheDataSource,
                spec,
                ByteArray(64 * 1024),
                null,
            )
            writer.cache()
        }
    }

    fun clearMediaCache(context: Context) {
        val active = sharedCache
        if (active != null) {
            active.keys.toList().forEach { key ->
                dev.sonata.android.data.runCatchingUnit { active.removeResource(key) }
            }
        } else {
            File(context.cacheDir, "exo_media").deleteRecursively()
        }
    }

    fun recordMeasuredContentBytes(
        uri: String,
        bytes: Long,
        currentBitrateKbps: Int = 0,
        onNeedBitrateRefresh: (() -> Unit)? = null,
    ) {
        if (uri.isBlank() || bytes <= 0L) return
        synchronized(contentBytesLock) {
            measuredContentBytesByUri[uri] = bytes
        }
        if (currentBitrateKbps <= 0) {
            onNeedBitrateRefresh?.invoke()
        }
    }

    fun lookupMeasuredContentBytes(uri: String): Long {
        if (uri.isBlank()) return 0L
        synchronized(contentBytesLock) {
            return measuredContentBytesByUri[uri] ?: 0L
        }
    }

    fun recordCompletedLoadBytes(uri: String, bytes: Long) {
        if (uri.isBlank() || bytes <= 0L) return
        synchronized(contentBytesLock) {
            completedLoadBytesByUri[uri] = bytes
        }
    }

    fun lookupCompletedLoadBytes(uri: String): Long {
        if (uri.isBlank()) return 0L
        synchronized(contentBytesLock) {
            return completedLoadBytesByUri[uri] ?: 0L
        }
    }

    fun resolvePipelineSourceLabel(mediaId: String, uriString: String): String {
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
}

/**
 * Thin Media3 `AnalyticsListener` adapter translating ExoPlayer format, decoder, AudioTrack,
 * and cache callbacks into [AudioPipelineEvent]s dispatched to [AudioPipelineCoordinator].
 */
@OptIn(UnstableApi::class)
internal class MediaPipelineTelemetry(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val coordinator: AudioPipelineCoordinator = AudioPipelineCoordinator.shared,
) {
    @Volatile
    private var lastCacheCheckKey: String? = null

    @Volatile
    private var lastCacheCheckResult: Boolean = false

    fun createAnalyticsListener(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
        isActivePlayer: () -> Boolean,
        onContentBytesMeasured: (String, Long) -> Unit,
        onAudioInputFormatReady: () -> Unit,
        onAudioSessionIdReady: () -> Unit,
    ): AnalyticsListener = object : AnalyticsListener {
        override fun onAudioDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (!isActivePlayer()) return
            publishDecoderInitialized(exoPlayer, decoderName)
        }

        override fun onAudioTrackInitialized(
            eventTime: AnalyticsListener.EventTime,
            audioTrackConfig: AudioSink.AudioTrackConfig,
        ) {
            if (!isActivePlayer()) return
            publishAudioTrackInitialized(exoPlayer, audioTrackConfig)
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            if (!isActivePlayer()) return
            publishFormatTelemetry(
                exoPlayer = exoPlayer,
                simpleCache = simpleCache,
                tracksFormat = findSelectedAudioFormat(exoPlayer.currentTracks),
                decoderFormat = format,
            )
            onAudioInputFormatReady()
        }

        override fun onTracksChanged(
            eventTime: AnalyticsListener.EventTime,
            tracks: Tracks,
        ) {
            if (!isActivePlayer()) return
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
            if (!isActivePlayer()) return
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
                onContentBytesMeasured(uriString, totalBytes)
            }
            if (isFullRequest && loadEventInfo.bytesLoaded > 0L) {
                MediaPipelineStore.recordCompletedLoadBytes(uriString, loadEventInfo.bytesLoaded)
            }
            if (coordinator.pipelineInfo.value.bitrateKbps <= 0) {
                refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
        }

        override fun onIsPlayingChanged(
            eventTime: AnalyticsListener.EventTime,
            isPlaying: Boolean,
        ) {
            if (!isActivePlayer()) return
            publishSourceOnly(exoPlayer, simpleCache)
            if (isPlaying && coordinator.pipelineInfo.value.bitrateKbps <= 0) {
                refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
        }

        override fun onAudioSessionIdChanged(
            eventTime: AnalyticsListener.EventTime,
            audioSessionId: Int,
        ) {
            if (!isActivePlayer()) return
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET && audioSessionId > 0) {
                onAudioSessionIdReady()
            }
        }
    }

    fun findSelectedAudioFormat(tracks: Tracks): Format? {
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

    fun refreshFormatTelemetryIfPossible(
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

    fun publishSourceOnly(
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
        coordinator.dispatch(
            AudioPipelineEvent.SourceUpdated(
                mediaId = mediaId,
                sourceLabel = sourceLabel,
                fromCache = isCached,
                fromOfflineDownload = isOffline,
            ),
        )
    }

    fun publishFormatTelemetry(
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
        val bitDepthBits = tracksFormat?.let {
            parseSourceBitDepthFromFormat(it.sampleMimeType, it.codecs, it.pcmEncoding, it.initializationData)
        }?.takeIf { it > 0 }
            ?: decoderFormat?.let {
                parseSourceBitDepthFromFormat(it.sampleMimeType, it.codecs, it.pcmEncoding, it.initializationData)
            }
            ?: 0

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
            else -> MediaPipelineStore.lookupMeasuredContentBytes(uriString)
                .takeIf { it > 0L }
                ?: uri?.getQueryParameter("clen")?.toLongOrNull()?.takeIf { it > 0L }
                ?: cacheKey?.let { key ->
                    runCatching { ContentMetadata.getContentLength(simpleCache.getContentMetadata(key)) }
                        .getOrDefault(0L)
                        .takeIf { it > 0L }
                }
                ?: MediaPipelineStore.lookupCompletedLoadBytes(uriString).takeIf { it > 0L }
                ?: bufferedFullBytes
        }

        val measuredBitrateKbps = resolveMeasuredBitrateKbps(
            reportedAverageBitrateBps = reportedAvgBps,
            reportedBitrateBps = reportedPeakBps,
            contentBytes = immediateContentBytes,
            durationMs = durationMs,
        )

        coordinator.dispatch(
            AudioPipelineEvent.FormatMeasured(
                mediaId = mediaId,
                sourceLabel = sourceLabel,
                codec = codecLabel,
                bitrateKbps = measuredBitrateKbps,
                sampleRateHz = sampleRateHz,
                channelCount = channelCount,
                bitDepthBits = bitDepthBits,
                fromCache = isCached,
                fromOfflineDownload = isOffline,
            ),
        )

        // For local files / content URIs with missing container bitrate, measure file size off Main thread.
        if (measuredBitrateKbps <= 0 && isOffline && uri != null && durationMs > 0L) {
            serviceScope.launch {
                val localBytes = resolveLocalContentSizeBytes(uri)
                if (localBytes > 0L) {
                    MediaPipelineStore.recordMeasuredContentBytes(uriString, localBytes)
                    val computed = resolveMeasuredBitrateKbps(
                        reportedAverageBitrateBps = Format.NO_VALUE,
                        reportedBitrateBps = Format.NO_VALUE,
                        contentBytes = localBytes,
                        durationMs = durationMs,
                    )
                    if (computed > 0) {
                        coordinator.dispatch(
                            AudioPipelineEvent.LocalBitrateMeasured(
                                mediaId = mediaId,
                                bitrateKbps = computed,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun publishDecoderInitialized(
        exoPlayer: ExoPlayer,
        decoderName: String,
    ) {
        val cleanName = decoderName.trim()
        if (cleanName.isEmpty()) return
        val mediaId = exoPlayer.currentMediaItem?.mediaId.orEmpty()
        coordinator.dispatch(
            AudioPipelineEvent.DecoderInitialized(
                mediaId = mediaId,
                decoderName = cleanName,
            ),
        )
    }

    fun publishAudioTrackInitialized(
        exoPlayer: ExoPlayer,
        audioTrackConfig: AudioSink.AudioTrackConfig,
    ) {
        val mediaId = exoPlayer.currentMediaItem?.mediaId.orEmpty()
        coordinator.dispatch(
            AudioPipelineEvent.AudioTrackInitialized(
                mediaId = mediaId,
                encoding = audioTrackConfig.encoding,
                sampleRateHz = audioTrackConfig.sampleRate,
            ),
        )
    }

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
            coordinator.dispatch(AudioPipelineEvent.CacheStatusResolved(fromCache = cached))
        }
        return false
    }

    private fun resolvePipelineSourceLabel(mediaItem: MediaItem?): String =
        MediaPipelineStore.resolvePipelineSourceLabel(
            mediaId = mediaItem?.mediaId.orEmpty(),
            uriString = mediaItem?.localConfiguration?.uri?.toString().orEmpty(),
        )

    private fun resolveLocalContentSizeBytes(uri: Uri): Long {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme == null || scheme == "file") {
            val path = uri.path ?: return 0L
            return runCatching { File(path).takeIf { it.isFile }?.length() ?: 0L }.getOrDefault(0L)
        }
        if (scheme == "content") {
            val afdLength = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
            if (afdLength > 0L) return afdLength
            return runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    val col = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (col >= 0 && cursor.moveToFirst()) cursor.getLong(col) else 0L
                } ?: 0L
            }.getOrDefault(0L)
        }
        return 0L
    }
}

@UnstableApi
internal class ClientAwareHttpDataSourceFactory(
    private val headersProvider: (String) -> Map<String, String>,
    private val onContentBytesMeasured: (String, Long) -> Unit,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = ClientAwareHttpDataSource(
        headersProvider = headersProvider,
        onContentBytesMeasured = onContentBytesMeasured,
    )
}

@UnstableApi
internal class ClientAwareHttpDataSource(
    private val headersProvider: (String) -> Map<String, String>,
    private val onContentBytesMeasured: (String, Long) -> Unit,
) : DataSource {
    private val transferListeners = mutableListOf<TransferListener>()
    private var delegate: HttpDataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        transferListeners += transferListener
        delegate?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val profile = resolveHttpProfile(dataSpec.uri)
        val registeredHeaders = headersProvider(dataSpec.uri.toString())
        val customUa = registeredHeaders.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
        val effectiveUa = if (profile.isGooglevideo) profile.userAgent else (customUa ?: profile.userAgent)
        val factory = MediaPipelineStore.getOrCreateHttpFactory(effectiveUa)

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
            onContentBytesMeasured(dataSpec.uri.toString(), totalBytes)
            httpSource.uri?.toString()?.let { finalUri ->
                if (finalUri != dataSpec.uri.toString()) {
                    onContentBytesMeasured(finalUri, totalBytes)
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

    private companion object {
        const val VISIONOS_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        const val DEFAULT_MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

/**
 * Fetches progressive `googlevideo.com` streams as bounded 1 MiB ranges rather than a single
 * open-ended read, avoiding server-side rate throttling while keeping non-googlevideo
 * requests as a direct passthrough.
 */
@UnstableApi
internal class ChunkedDataSource(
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
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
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
            dev.sonata.android.data.runCatchingUnit { upstream.close() }
            try {
                Thread.sleep(if (attempt == 0) 150L else 400L)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted during chunk retry").apply { initCause(ie) }
            }
        }
        throw (lastError ?: IOException("Failed to open chunk at $position"))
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
        throw IOException("Stream truncated at $position ($bytesRemaining bytes remaining)")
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
        private val chunkBytes: Long = GOOGLEVIDEO_CHUNK_BYTES,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedDataSource(upstream.createDataSource(), chunkBytes)
    }

    private companion object {
        const val TAG = "SonataPlayback"
        const val MAX_EMPTY_RANGES = 5
        const val MAX_TRANSIENT_CHUNK_RETRIES = 2
        const val GOOGLEVIDEO_CHUNK_BYTES = 1024L * 1024L
        const val NARROW_RANGE_BYTES = 512L * 1024L
    }
}
