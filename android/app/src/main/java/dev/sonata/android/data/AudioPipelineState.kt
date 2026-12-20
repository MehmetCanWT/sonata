package dev.sonata.android.data

import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import dev.sonata.android.playback.AndroidBitPerfectState
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Snapshot of Sonata Android's live audio signal chain for the "Stats for Nerds" modal
 * and Now Playing quality badges.
 */
@OptIn(UnstableApi::class)
@Immutable
data class AudioPipelineInfo(
    val sourceLabel: String = "Idle",
    val codec: String = "—",
    val bitrateKbps: Int = 0,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val outputPath: String = "Media3 AudioTrack",
    val outputTransport: String = "",
    val outputHardwareProfile: String = "",
    val skipSilenceActive: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val eqActive: Boolean = false,
    val loudnessNormActive: Boolean = false,
    val normalizationMode: NormalizationMode = NormalizationMode.OFF,
    val normalizationGainDb: Float? = null,
    val crossfadeSeconds: Int = 0,
    val fromCache: Boolean = false,
    val fromOfflineDownload: Boolean = false,
    val bitDepthBits: Int = 0,
    val mediaId: String = "",
    val measuredBadge: String = "",
    val decoderName: String = "",
    val decoderOutputEncoding: Int = C.ENCODING_INVALID,
    val audioTrackSampleRateHz: Int = 0,
    val usbBitPerfectRequested: Boolean = false,
    val usbBitPerfectActive: Boolean = false,
    val usbDacConnected: Boolean = false,
    val bitPerfectState: AndroidBitPerfectState = AndroidBitPerfectState.DISABLED,
    val negotiatedMixerSampleRateHz: Int = 0,
    val negotiatedMixerBitPerfect: Boolean = false,
    val mixerCapabilityLabel: String = "",
    val dspActiveBandCount: Int = 0,
    val dspPreampDb: Float = 0f,
) {
    val isBitTransparentDsp: Boolean
        get() = (usbBitPerfectRequested && usbDacConnected) || (
            !skipSilenceActive &&
                playbackSpeed == 1.0f &&
                !eqActive &&
                normalizationMode == NormalizationMode.OFF &&
                !loudnessNormActive &&
                crossfadeSeconds <= 0
            )

    val channelLabel: String
        get() = when (channelCount) {
            0 -> "—"
            1 -> "Mono"
            2 -> "Stereo"
            6 -> "5.1 Surround"
            8 -> "7.1 Surround"
            else -> "$channelCount ch"
        }

    val sampleRateLabel: String
        get() = when {
            sampleRateHz <= 0 -> "—"
            sampleRateHz % 1000 == 0 -> "${sampleRateHz / 1000} kHz"
            else -> String.format(Locale.US, "%.1f kHz", sampleRateHz / 1000.0)
        }

    val bitDepthLabel: String
        get() = if (bitDepthBits > 0) "${bitDepthBits}-bit" else ""

    val formattedBadge: String
        get() = measuredBadge.ifBlank {
            formatMeasuredAudioBadge(
                codec = codec,
                bitrateKbps = bitrateKbps,
                sampleRateHz = sampleRateHz,
                bitDepthBits = bitDepthBits,
            )
        }
}

private val BADGE_KBPS_REGEX = Regex("(\\d{2,5})\\s*kbps", RegexOption.IGNORE_CASE)
private val BADGE_SAMPLE_SPEC_REGEX = Regex("(?:\\d+-bit|\\d+(?:\\.\\d+)?\\s*kHz)", RegexOption.IGNORE_CASE)

private val LOSSLESS_CODECS = setOf(
    "FLAC",
    "ALAC",
    "WAV",
    "PCM",
    "AIFF",
    "APE",
    "WV",
    "DSD",
)

private val SERVER_PROTOCOL_TAGS = setOf(
    "smb",
    "jellyfin",
    "subsonic",
    "webdav",
)

private val PRESERVED_QUALITY_AND_SOURCE_TAGS = mapOf(
    "hi-res" to "Hi-Res",
    "hi-fi" to "Hi-Fi",
    "hifi" to "Hi-Fi",
    "extreme" to "Extreme",
    "hq" to "HQ",
    "standard" to "Standard",
    "jiosaavn" to "JioSaavn",
    "tidal" to "Tidal",
    "qobuz" to "Qobuz",
    "deezer" to "Deezer",
    "cached" to "Cached",
)

/**
 * Removes server protocol names (`SMB`, `Jellyfin`, `Subsonic`, `WebDAV`) from quality badges
 * so users only see technical audio quality metrics (`FLAC · 880 kbps · 16-bit/44.1kHz`).
 */
fun stripServerLabelsFromBadge(badge: String): String {
    val clean = badge.trim()
    if (clean.isEmpty()) return ""
    val filtered = clean.split('·')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.lowercase(Locale.ROOT) !in SERVER_PROTOCOL_TAGS }
    return filtered.joinToString(" · ")
}

/**
 * Maps a Media3 [C.PcmEncoding] constant to integer bit depth (`8`, `16`, `24`, `32`),
 * or `0` when unknown/unset.
 */
@OptIn(UnstableApi::class)
fun pcmEncodingToBitDepth(pcmEncoding: Int): Int = when (pcmEncoding) {
    C.ENCODING_PCM_8BIT -> 8
    C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
    C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
    else -> 0
}

private val ALAC_VALID_BIT_DEPTHS = setOf(16, 20, 24, 32)

/**
 * Parses source bits-per-sample (`8..32`) from FLAC CSD (`initializationData`), supporting:
 * - raw 42+ byte `fLaC` STREAMINFO headers (`fLaC` + block header + 34-byte STREAMINFO),
 * - 38+ byte `dfLa` / fMP4 metadata block headers (4-byte block header + 34-byte STREAMINFO),
 * - 42+ byte `dfLa` fullbox headers (4-byte version/flags + 4-byte block header + 34-byte STREAMINFO),
 * - bare 34-byte `STREAMINFO` payloads.
 */
fun parseFlacBitDepthFromInitializationData(initializationData: List<ByteArray>): Int {
    for (bytes in initializationData) {
        val streamInfoOffset = when {
            bytes.size >= 42 &&
                bytes[0] == 0x66.toByte() &&
                bytes[1] == 0x4C.toByte() &&
                bytes[2] == 0x61.toByte() &&
                bytes[3] == 0x43.toByte() &&
                (bytes[4].toInt() and 0x7F) == 0 -> {
                val blockLen = ((bytes[5].toInt() and 0xFF) shl 16) or
                    ((bytes[6].toInt() and 0xFF) shl 8) or
                    (bytes[7].toInt() and 0xFF)
                if (blockLen >= 34) 8 else -1
            }
            bytes.size >= 42 &&
                bytes[0].toInt() == 0 &&
                bytes[1].toInt() == 0 &&
                bytes[2].toInt() == 0 &&
                bytes[3].toInt() == 0 &&
                (bytes[4].toInt() and 0x7F) == 0 -> {
                val blockLen = ((bytes[5].toInt() and 0xFF) shl 16) or
                    ((bytes[6].toInt() and 0xFF) shl 8) or
                    (bytes[7].toInt() and 0xFF)
                if (blockLen == 34) 8 else -1
            }
            bytes.size >= 38 && (bytes[0].toInt() and 0x7F) == 0 -> {
                val blockLen = ((bytes[1].toInt() and 0xFF) shl 16) or
                    ((bytes[2].toInt() and 0xFF) shl 8) or
                    (bytes[3].toInt() and 0xFF)
                if (blockLen == 34) 4 else -1
            }
            bytes.size == 34 -> 0
            else -> -1
        }
        if (streamInfoOffset >= 0 && streamInfoOffset + 13 < bytes.size) {
            val b0 = bytes[streamInfoOffset + 10].toInt() and 0xFF
            val b1 = bytes[streamInfoOffset + 11].toInt() and 0xFF
            val b2 = bytes[streamInfoOffset + 12].toInt() and 0xFF
            val b3 = bytes[streamInfoOffset + 13].toInt() and 0xFF
            val sampleRate = (b0 shl 12) or (b1 shl 4) or (b2 ushr 4)
            val bits = (((b2 and 0x01) shl 4) or (b3 ushr 4)) + 1
            if (sampleRate in 8_000..768_000 && bits in 8..32) {
                return bits
            }
        }
    }
    return 0
}

/**
 * Parses ALAC source bit depth from Media3 `audio/alac` magic cookie (`initializationData`).
 */
fun parseAlacBitDepthFromInitializationData(initializationData: List<ByteArray>): Int {
    for (bytes in initializationData) {
        val bitDepth = when {
            bytes.size >= 36 && (
                (
                    bytes[4] == 0x61.toByte() &&
                        bytes[5] == 0x6C.toByte() &&
                        bytes[6] == 0x61.toByte() &&
                        bytes[7] == 0x63.toByte()
                    ) ||
                    (bytes.size == 36 && bytes[16].toInt() == 0)
                ) -> bytes[17].toInt() and 0xFF
            bytes.size == 24 && bytes[4].toInt() == 0 -> bytes[5].toInt() and 0xFF
            else -> 0
        }
        if (bitDepth in ALAC_VALID_BIT_DEPTHS) {
            return bitDepth
        }
    }
    return 0
}

/**
 * Resolves the true lossless source bit depth from a Media3 [androidx.media3.common.Format],
 * reading FLAC/ALAC codec initialization headers before falling back to [pcmEncoding].
 * Lossy codecs (`OPUS`, `AAC`, `MP3`, `VORBIS`) return `0`.
 */
fun parseSourceBitDepthFromFormat(
    sampleMimeType: String?,
    codecs: String?,
    pcmEncoding: Int,
    initializationData: List<ByteArray>,
): Int = when (normalizeAudioCodecLabel(sampleMimeType, codecs)) {
    "FLAC" -> parseFlacBitDepthFromInitializationData(initializationData)
        .takeIf { it > 0 }
        ?: pcmEncodingToBitDepth(pcmEncoding)
    "ALAC" -> parseAlacBitDepthFromInitializationData(initializationData)
        .takeIf { it > 0 }
        ?: pcmEncodingToBitDepth(pcmEncoding)
    "WAV", "PCM", "AIFF" -> pcmEncodingToBitDepth(pcmEncoding)
    else -> 0
}

/** Formats a Media3 PCM encoding constant for decoder/AudioTrack pipeline diagnostics. */
@OptIn(UnstableApi::class)
fun formatPcmEncodingLabel(pcmEncoding: Int): String = when (pcmEncoding) {
    C.ENCODING_PCM_FLOAT -> "32-bit Float PCM"
    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> "32-bit PCM"
    C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> "24-bit PCM"
    C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> "16-bit PCM"
    C.ENCODING_PCM_8BIT -> "8-bit PCM"
    else -> ""
}

/**
 * Normalizes a Media3 MIME type and/or RFC 6381 codec tag into a concise uppercase codec badge label.
 */
fun normalizeAudioCodecLabel(sampleMimeType: String?, codecs: String? = null): String {
    val mime = sampleMimeType.orEmpty().trim().lowercase(Locale.ROOT)
    val codecStr = codecs.orEmpty().trim().lowercase(Locale.ROOT)
    return when {
        mime == "audio/opus" || "opus" in codecStr -> "OPUS"
        mime == "audio/flac" || mime == "audio/x-flac" || "flac" in codecStr -> "FLAC"
        mime == "audio/alac" || "alac" in codecStr -> "ALAC"
        mime == "audio/wav" || mime == "audio/x-wav" || mime == "audio/vnd.wave" -> "WAV"
        mime == "audio/raw" || mime == "audio/l16" || mime == "audio/l24" -> "PCM"
        mime == "audio/aiff" || mime == "audio/x-aiff" -> "AIFF"
        mime == "audio/mp4a-latm" || mime == "audio/aac" || "mp4a" in codecStr || "aac" in codecStr -> "AAC"
        mime == "audio/mpeg" || mime == "audio/mp3" || "mp3" in codecStr -> "MP3"
        mime == "audio/vorbis" || "vorbis" in codecStr -> "VORBIS"
        mime.startsWith("audio/") -> mime.removePrefix("audio/").removePrefix("x-").uppercase(Locale.ROOT)
        codecStr.isNotBlank() && codecStr != "—" -> codecStr.uppercase(Locale.ROOT)
        else -> ""
    }
}

/** Returns true when [codec] represents an uncompressed or lossless audio format. */
fun isLosslessAudioCodec(codec: String): Boolean =
    codec.trim().uppercase(Locale.ROOT) in LOSSLESS_CODECS

/** Formats sample rate in Hz for compact badges (e.g. `44.1kHz`, `48kHz`, `96kHz`). */
fun formatBadgeSampleRate(sampleRateHz: Int): String = when {
    sampleRateHz <= 0 -> ""
    sampleRateHz % 1000 == 0 -> "${sampleRateHz / 1000}kHz"
    else -> String.format(Locale.US, "%.1fkHz", sampleRateHz / 1000.0)
}

/**
 * Computes exact measured bitrate in kbps from media size in bytes and duration in milliseconds.
 */
fun computeMeasuredBitrateKbps(contentBytes: Long, durationMs: Long): Int {
    if (contentBytes <= 0L || durationMs <= 0L) return 0
    return ((contentBytes.toDouble() * 8.0) / durationMs.toDouble()).roundToInt().coerceAtLeast(0)
}

/**
 * Computes exact measured bitrate in kbps from a local [File] and track duration in seconds.
 */
fun computeLocalFileBitrateKbps(file: File, durationSecs: Long): Int {
    if (durationSecs <= 0L || !file.isFile) return 0
    val lengthBytes = runCatching { file.length() }.getOrDefault(0L)
    if (lengthBytes <= 0L) return 0
    return computeMeasuredBitrateKbps(contentBytes = lengthBytes, durationMs = durationSecs * 1_000L)
}

/**
 * Resolves measured bitrate in kbps, preferring ExoPlayer's reported `averageBitrate`/`bitrate`
 * when positive and falling back to `(contentBytes * 8) / durationMs` when ExoPlayer reports
 * `Format.NO_VALUE` or `<= 0`.
 */
fun resolveMeasuredBitrateKbps(
    reportedAverageBitrateBps: Int,
    reportedBitrateBps: Int,
    contentBytes: Long = 0L,
    durationMs: Long = 0L,
): Int {
    if (reportedAverageBitrateBps > 0) {
        val avgKbps = (reportedAverageBitrateBps / 1000.0).roundToInt()
        if (avgKbps > 0) return avgKbps
    }
    if (reportedBitrateBps > 0) {
        val peakKbps = (reportedBitrateBps / 1000.0).roundToInt()
        if (peakKbps > 0) return peakKbps
    }
    return computeMeasuredBitrateKbps(contentBytes = contentBytes, durationMs = durationMs)
}

/**
 * Parses total entity length in bytes from an HTTP `Content-Range` header (e.g. `bytes 0-1023/22000000`).
 */
fun parseHttpContentRangeTotal(responseHeaders: Map<String, List<String>>): Long {
    val header = responseHeaders.entries
        .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
        ?.value
        ?.firstOrNull()
        ?.trim()
        ?: return 0L
    val total = header.substringAfter('/', "").trim().toLongOrNull() ?: return 0L
    return total.takeIf { it > 0L } ?: 0L
}

/**
 * Parses `Content-Length` in bytes from HTTP response headers.
 */
fun parseHttpContentLength(responseHeaders: Map<String, List<String>>): Long {
    val header = responseHeaders.entries
        .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
        ?.value
        ?.firstOrNull()
        ?.trim()
        ?.toLongOrNull()
        ?: return 0L
    return header.takeIf { it > 0L } ?: 0L
}

/**
 * Extracts total entity size in bytes from HTTP response headers, preferring `Content-Range`
 * total length over `Content-Length` so 206 partial-range chunks do not mask the full stream size.
 */
fun parseHttpContentBytes(responseHeaders: Map<String, List<String>>): Long {
    val rangeTotal = parseHttpContentRangeTotal(responseHeaders)
    if (rangeTotal > 0L) return rangeTotal
    return parseHttpContentLength(responseHeaders)
}

/**
 * Formats a clean live audio quality badge from measured track telemetry, e.g.:
 * - `FLAC · 880 kbps · 16-bit/44.1kHz`
 * - `FLAC · 2480 kbps · 24-bit/96kHz`
 * - `OPUS · 256 kbps`
 * - `AAC · 320 kbps`
 */
fun formatMeasuredAudioBadge(
    codec: String,
    bitrateKbps: Int = 0,
    sampleRateHz: Int = 0,
    bitDepthBits: Int = 0,
    fallbackBadge: String = "",
): String {
    val rawCodec = codec.trim()
    val normalizedCodec = when {
        rawCodec.isBlank() || rawCodec == "—" -> ""
        rawCodec.startsWith("audio/", ignoreCase = true) -> normalizeAudioCodecLabel(rawCodec)
        else -> rawCodec.uppercase(Locale.ROOT)
    }

    val lossless = normalizedCodec.isNotEmpty() && isLosslessAudioCodec(normalizedCodec)
    val depthText = if (bitDepthBits > 0) "${bitDepthBits}-bit" else ""
    val rateText = formatBadgeSampleRate(sampleRateHz)
    val pcmSpec = when {
        depthText.isNotEmpty() && rateText.isNotEmpty() -> "$depthText/$rateText"
        depthText.isNotEmpty() -> depthText
        rateText.isNotEmpty() -> rateText
        else -> ""
    }

    if (normalizedCodec.isEmpty()) {
        val parts = buildList {
            if (bitrateKbps > 0) add("$bitrateKbps kbps")
            if (pcmSpec.isNotEmpty()) add(pcmSpec)
        }
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else fallbackBadge.trim()
    }

    if (bitrateKbps <= 0 && (!lossless || pcmSpec.isEmpty())) {
        return if (fallbackBadge.isNotBlank()) {
            fallbackBadge.trim()
        } else if (rateText.isNotEmpty()) {
            "$normalizedCodec · $rateText"
        } else {
            normalizedCodec
        }
    }

    val parts = buildList {
        add(normalizedCodec)
        if (bitrateKbps > 0) add("$bitrateKbps kbps")
        if (lossless && pcmSpec.isNotEmpty()) add(pcmSpec)
    }
    return parts.joinToString(" · ")
}

/**
 * Combines an initial resolved stream badge (preserving Server/Hi-Fi/Offline/Cached facts) with
 * ExoPlayer's live [measuredBadge].
 */
fun mergeStreamBadgeWithMeasurement(
    initialBadge: String,
    measuredBadge: String,
    sourceLabel: String = "",
    measuredBitrateKbps: Int = 0,
): String {
    val cleanInitial = stripServerLabelsFromBadge(initialBadge)
    val cleanMeasured = stripServerLabelsFromBadge(measuredBadge)
    if (cleanMeasured.isBlank()) return cleanInitial

    val hasMeasuredBitrate = measuredBitrateKbps > 0 || BADGE_KBPS_REGEX.containsMatchIn(cleanMeasured)
    val hasMeasuredSampleSpec = BADGE_SAMPLE_SPEC_REGEX.containsMatchIn(cleanMeasured)

    if (!hasMeasuredBitrate && !hasMeasuredSampleSpec) {
        return cleanInitial.ifBlank { cleanMeasured }
    }
    if (!hasMeasuredBitrate && BADGE_KBPS_REGEX.containsMatchIn(cleanInitial)) {
        return cleanInitial
    }

    val initialTokens = cleanInitial.split('·').map { it.trim() }.filter { it.isNotEmpty() }
    val isOffline = initialTokens.any { it.equals("Offline", ignoreCase = true) }

    val trailingFacts = LinkedHashSet<String>()
    for (token in initialTokens) {
        if (token.equals("Offline", ignoreCase = true)) continue
        val canonical = PRESERVED_QUALITY_AND_SOURCE_TAGS[token.lowercase(Locale.ROOT)] ?: continue
        if (canonical == "Cached" && isOffline) continue
        trailingFacts.add(canonical)
    }

    val parts = ArrayList<String>(4)
    if (isOffline) parts.add("Offline")
    parts.add(cleanMeasured)
    for (fact in trailingFacts) {
        if (!cleanMeasured.contains(fact, ignoreCase = true)) {
            parts.add(fact)
        }
    }
    return parts.joinToString(" · ")
}

private val VIDEO_HEIGHT_TOKEN_REGEX = Regex("(?i)\\b(2160p|1440p|1080p|720p|480p|360p|240p)\\b")

/**
 * Formats a concise, user-facing quality pill label such as `FLAC · Qobuz`, `FLAC · Tidal`,
 * `OPUS · YT Music`, or `AAC · YT Music` without verbose bitrate / kHz / bit-depth noise.
 */
fun formatCompactQualityBadge(rawBadge: String, fallbackBaseBadge: String = ""): String {
    val trimmed = rawBadge.replace(Regex("\\s+"), " ").trim()
    if (trimmed.isBlank()) return ""
    val combined = if (fallbackBaseBadge.isNotBlank()) "$fallbackBaseBadge · $trimmed" else trimmed
    val lower = combined.lowercase(Locale.ROOT)

    val isOffline = lower.contains("offline") ||
        lower.contains("çevrimdışı") ||
        lower.contains("cevrimdisi") ||
        lower.contains("офлайн")
    val videoHeight = VIDEO_HEIGHT_TOKEN_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)
    val provider = when {
        lower.contains("qobuz") -> "Qobuz"
        lower.contains("tidal") -> "Tidal"
        lower.contains("amazon") -> "Amazon"
        lower.contains("deezer") -> "Deezer"
        lower.contains("apple") -> "Apple"
        lower.contains("soundcloud") -> "SoundCloud"
        lower.contains("beatport") -> "Beatport"
        lower.contains("jiosaavn") -> "JioSaavn"
        lower.contains("local") -> "Local"
        lower.contains("ext ·") -> {
            combined.split('·')
                .map { it.trim() }
                .dropWhile { !it.equals("ext", ignoreCase = true) }
                .getOrNull(1)
                ?.removeSuffix(" Music")
                ?.removeSuffix(" Web")
                ?.take(14)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
        else -> null
    }

    val format = when {
        lower.contains("flac") || lower.contains("hi-res") || lower.contains("hires") || lower.contains("24-bit") -> "FLAC"
        lower.contains("alac") -> "ALAC"
        lower.contains("lossless") -> "Lossless"
        lower.contains("atmos") -> "Atmos"
        lower.contains("opus") -> "OPUS"
        lower.contains("aac") || lower.contains("m4a") || lower.contains("mp4a") -> "AAC"
        lower.contains("mp3") -> "MP3"
        lower.contains("vorbis") || lower.contains("ogg") -> "OGG"
        lower.contains("wav") || lower.contains("pcm") -> "WAV"
        else -> {
            if (videoHeight != null) return videoHeight
            val compactFallback = trimmed
                .split('·')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase(Locale.ROOT) }
                .take(2)
                .joinToString(" · ")
            return if (compactFallback.length <= 24) {
                compactFallback
            } else {
                compactFallback.take(23).trimEnd() + "…"
            }
        }
    }

    if (videoHeight != null) {
        return "$videoHeight · $format"
    }

    val effectiveProvider = provider ?: if (format == "OPUS" || format == "AAC") "YT Music" else null
    val parts = buildList {
        if (isOffline) add("Offline")
        add(format)
        if (!effectiveProvider.isNullOrBlank()) add(effectiveProvider)
    }
    return parts.joinToString(" · ")
}

/**
 * Formats the centered hero headline for the Audio Pipeline ("Ses Hattı") modal, e.g.:
 * - `"FLAC · 24-bit / 88.2 kHz"`
 * - `"OPUS · 160 kbps"`
 * - `"AAC · 256 kbps"`
 * - `"—"` when idle.
 */
fun formatPipelineHeroHeadline(info: AudioPipelineInfo): String {
    val codec = info.codec.trim()
        .takeIf { it.isNotBlank() && it != "—" }
        ?.uppercase(Locale.ROOT)
        ?: return "—"
    val rateText = info.sampleRateLabel.takeIf { it != "—" }
    val depthText = if (info.bitDepthBits > 0) "${info.bitDepthBits}-bit" else null

    return if (isLosslessAudioCodec(codec)) {
        when {
            depthText != null && rateText != null -> "$codec · $depthText / $rateText"
            rateText != null -> "$codec · $rateText"
            depthText != null -> "$codec · $depthText"
            info.bitrateKbps > 0 -> "$codec · ${info.bitrateKbps} kbps"
            else -> codec
        }
    } else {
        when {
            info.bitrateKbps > 0 -> "$codec · ${info.bitrateKbps} kbps"
            rateText != null -> "$codec · $rateText"
            else -> codec
        }
    }
}

/**
 * Pure JVM-testable summary of active software DSP stages for the Audio Pipeline modal.
 */
fun formatDspSummaryText(
    info: AudioPipelineInfo,
    bypassedLabel: String,
    cleanLabel: String,
    eqLabel: String,
    bandsSuffix: (Int) -> String,
    loudnessNormLabel: String,
    crossfadeLabel: String,
    skipSilenceLabel: String,
    speedLabel: ((String) -> String)? = null,
): String {
    if ((info.usbBitPerfectRequested && info.usbDacConnected) ||
        info.usbBitPerfectActive ||
        info.bitPerfectState == AndroidBitPerfectState.ACTIVE
    ) {
        return bypassedLabel
    }

    val effects = buildList {
        if (info.eqActive) {
            val eqDetails = buildList {
                if (info.dspActiveBandCount > 0) {
                    add(bandsSuffix(info.dspActiveBandCount))
                }
                if (info.dspPreampDb.isFinite() && kotlin.math.abs(info.dspPreampDb) >= 0.05f) {
                    add(String.format(Locale.US, "%+.1f dB", info.dspPreampDb))
                }
            }
            if (eqDetails.isNotEmpty()) {
                add("$eqLabel (${eqDetails.joinToString(", ")})")
            } else {
                add(eqLabel)
            }
        }
        if (info.normalizationMode != NormalizationMode.OFF || info.loudnessNormActive) {
            val gainDb = info.normalizationGainDb
            if (gainDb != null && gainDb.isFinite()) {
                add("$loudnessNormLabel (${String.format(Locale.US, "%+.1f dB", gainDb)})")
            } else {
                add(loudnessNormLabel)
            }
        }
        if (info.crossfadeSeconds > 0) {
            add("$crossfadeLabel (${info.crossfadeSeconds}s)")
        }
        if (info.skipSilenceActive) {
            add(skipSilenceLabel)
        }
        if (info.playbackSpeed.isFinite() && kotlin.math.abs(info.playbackSpeed - 1.0f) > 0.005f) {
            val formattedSpeed = String.format(Locale.US, "%.2fx", info.playbackSpeed)
            add(speedLabel?.invoke(formattedSpeed) ?: formattedSpeed)
        }
    }

    return if (effects.isEmpty()) cleanLabel else effects.joinToString(" · ")
}

/**
 * Pure JVM-testable summary of the OS mixer / USB DAC capability for the Audio Pipeline modal.
 */
fun formatMixerSummaryText(
    info: AudioPipelineInfo,
    noUsbLabel: String,
    bitPerfectReadyLabel: String,
    bitPerfectActiveLabel: String,
    rateMatchedLabel: String,
    halLimitLabel: String,
): String {
    val customLabel = info.mixerCapabilityLabel.trim()
    if (customLabel.isNotEmpty()) return customLabel
    return when {
        info.bitPerfectState == AndroidBitPerfectState.ACTIVE || info.usbBitPerfectActive -> bitPerfectActiveLabel
        !info.usbDacConnected -> noUsbLabel
        info.bitPerfectState == AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS -> halLimitLabel
        info.negotiatedMixerBitPerfect -> bitPerfectReadyLabel
        info.bitPerfectState == AndroidBitPerfectState.RATE_MATCHED_SHARED -> rateMatchedLabel
        info.usbBitPerfectRequested -> halLimitLabel
        else -> rateMatchedLabel
    }
}
