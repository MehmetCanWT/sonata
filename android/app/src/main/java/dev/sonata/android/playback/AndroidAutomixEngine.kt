package dev.sonata.android.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.pureKotlinCanonicalTrackKey
import dev.sonata.android.data.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import dev.sonata.android.data.SonataHttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import uniffi.sonata_android.AndroidClapAnalysis
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import uniffi.sonata_android.AndroidTransitionPlan
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal fun FloatArray.toLittleEndianBytes(): ByteArray {
    val buf = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
    buf.asFloatBuffer().put(this)
    return buf.array()
}

internal fun ByteArray.asLittleEndianFloatBuffer(): FloatBuffer =
    ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

internal fun ByteArray.toLittleEndianFloatArray(): FloatArray {
    val fb = asLittleEndianFloatBuffer()
    val out = FloatArray(fb.remaining())
    fb.get(out)
    return out
}

/**
 * Decoded bounded PCM window ready for CLAP Audio / Beat This! small0 / Silero VAD analysis.
 */
data class DecodedAutomixPcmWindow(
    val mono22050: FloatArray,
    val windowStartSecs: Double,
    val windowDurationSecs: Double,
    val fullDurationSecs: Double,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedAutomixPcmWindow) return false
        return mono22050.contentEquals(other.mono22050) &&
            windowStartSecs == other.windowStartSecs &&
            windowDurationSecs == other.windowDurationSecs &&
            fullDurationSecs == other.fullDurationSecs
    }

    override fun hashCode(): Int {
        var result = mono22050.contentHashCode()
        result = 31 * result + windowStartSecs.hashCode()
        result = 31 * result + windowDurationSecs.hashCode()
        result = 31 * result + fullDurationSecs.hashCode()
        return result
    }
}

/**
 * Abstraction over Android MediaExtractor + MediaCodec PCM decoding for testability.
 */
interface AutomixPcmDecoder {
    suspend fun decodeWindow(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String? = mediaUri?.toString(),
        isOutro: Boolean,
        knownDurationSecs: Double?,
    ): DecodedAutomixPcmWindow?

    suspend fun decodeWindow(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String? = mediaUri?.toString(),
        isOutro: Boolean,
        knownDurationSecs: Double?,
        headers: Map<String, String>,
    ): DecodedAutomixPcmWindow? = decodeWindow(
        context = context,
        mediaUri = mediaUri,
        mediaPath = mediaPath,
        isOutro = isOutro,
        knownDurationSecs = knownDurationSecs,
    )
}

/**
 * Decodes a bounded (`<= 45s`) PCM window from local/offline audio URIs via [MediaExtractor]
 * and [MediaCodec], resampling to `22,050 Hz` mono and `44,100 Hz` stereo float arrays.
 */
class MediaCodecAutomixPcmDecoder : AutomixPcmDecoder {
    override suspend fun decodeWindow(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String?,
        isOutro: Boolean,
        knownDurationSecs: Double?,
    ): DecodedAutomixPcmWindow? = decodeWindow(
        context = context,
        mediaUri = mediaUri,
        mediaPath = mediaPath,
        isOutro = isOutro,
        knownDurationSecs = knownDurationSecs,
        headers = emptyMap(),
    )

    override suspend fun decodeWindow(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String?,
        isOutro: Boolean,
        knownDurationSecs: Double?,
        headers: Map<String, String>,
    ): DecodedAutomixPcmWindow? {
        val rawLocation = mediaPath?.takeIf { it.isNotBlank() } ?: mediaUri?.toString()
        if (rawLocation.isNullOrBlank()) return null
        val singleflightKey = "$rawLocation|$isOutro|$SONATA_MEL_SAMPLE_RATE"
        getRecentWindow(singleflightKey)?.let { return it }
        val deferred = inFlightWindows.computeIfAbsent(singleflightKey) {
            singleflightScope.async {
                val decoded = decodeWindowInternal(
                    context = context,
                    mediaUri = mediaUri,
                    mediaPath = mediaPath,
                    isOutro = isOutro,
                    knownDurationSecs = knownDurationSecs,
                    headers = headers,
                )
                if (decoded != null) {
                    putRecentWindow(singleflightKey, decoded)
                }
                decoded
            }.also { task ->
                task.invokeOnCompletion {
                    inFlightWindows.remove(singleflightKey, task)
                }
            }
        }
        return deferred.await()
    }

    private suspend fun decodeWindowInternal(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String?,
        isOutro: Boolean,
        knownDurationSecs: Double?,
        headers: Map<String, String>,
    ): DecodedAutomixPcmWindow? = withContext(Dispatchers.IO) {
        val rawLocation = mediaPath?.takeIf { it.isNotBlank() } ?: mediaUri?.toString()
        val scheme = mediaUri?.scheme?.lowercase()
            ?: rawLocation?.substringBefore("://", missingDelimiterValue = "")?.lowercase()?.takeIf { it.isNotEmpty() }
        val isHttp = scheme == "http" || scheme == "https"
        if (scheme != null && scheme != "file" && scheme != "content" && !isHttp) {
            return@withContext null
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var tempDownloadFile: File? = null
        try {
            if (isHttp) {
                val httpUrl = rawLocation ?: return@withContext null
                val cleanHeaders = sanitizeRequestHeaders(headers)
                val directOk = runCatching {
                    extractor.setDataSource(httpUrl, cleanHeaders.ifEmpty { null })
                }.isSuccess
                if (!directOk) {
                    val downloaded = downloadHttpAudioToPrivateTemp(
                        context = context,
                        urlStr = httpUrl,
                        headers = cleanHeaders,
                        isOutro = isOutro,
                    ) ?: return@withContext null
                    tempDownloadFile = downloaded
                    extractor.setDataSource(downloaded.absolutePath)
                }
            } else if (scheme == "content") {
                if (context == null || mediaUri == null) return@withContext null
                extractor.setDataSource(context, mediaUri, null)
            } else {
                val rawPath = mediaUri?.path ?: mediaPath?.removePrefix("file://") ?: return@withContext null
                if (!File(rawPath).isFile) return@withContext null
                extractor.setDataSource(rawPath)
            }

            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (idx in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(idx)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = idx
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) {
                return@withContext null
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            var srcSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            } else {
                44_100
            }
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                2
            }
            var isFloatPcm = trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

            val extractedDurationSecs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
            } else {
                0.0
            }
            val fullDurationSecs = when {
                extractedDurationSecs.isFinite() && extractedDurationSecs > 0.0 -> extractedDurationSecs
                knownDurationSecs != null && knownDurationSecs.isFinite() && knownDurationSecs > 0.0 ->
                    knownDurationSecs
                else -> MAX_WINDOW_SECS
            }

            val windowDurationSecs = min(fullDurationSecs, MAX_WINDOW_SECS).coerceAtLeast(1.0)
            val windowStartSecs = if (isOutro && fullDurationSecs > windowDurationSecs) {
                (fullDurationSecs - windowDurationSecs).coerceAtLeast(0.0)
            } else {
                0.0
            }

            if (windowStartSecs >= 0.05) {
                extractor.seekTo(
                    (windowStartSecs * 1_000_000.0).toLong(),
                    MediaExtractor.SEEK_TO_PREVIOUS_SYNC,
                )
            }

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }

            var maxWindowFrames = ((windowDurationSecs + 0.5) * srcSampleRate.toDouble())
                .roundToInt()
                .coerceAtLeast(1)
            val pcmChunks = ArrayList<FloatArray>()
            var totalDecodedFrames = 0
            var inputDone = false
            var outputDone = false
            var consecutiveEosDrainTimeouts = 0
            val bufferInfo = MediaCodec.BufferInfo()
            val windowEndUs = ((windowStartSecs + windowDurationSecs) * 1_000_000.0).toLong()
            val windowStartUs = (windowStartSecs * 1_000_000.0).toLong()
            var actualStartSecs: Double? = null

            while (!outputDone && totalDecodedFrames < maxWindowFrames) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        val sampleSize = if (inBuf != null) {
                            extractor.readSampleData(inBuf, 0)
                        } else {
                            -1
                        }
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime
                            val pastWindow = ptsUs > windowEndUs + 500_000L
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                sampleSize,
                                ptsUs,
                                if (pastWindow) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                            )
                            if (pastWindow) {
                                inputDone = true
                            } else {
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        consecutiveEosDrainTimeouts = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                            maxWindowFrames = ((windowDurationSecs + 0.5) * srcSampleRate.toDouble())
                                .roundToInt()
                                .coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        isFloatPcm = outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            consecutiveEosDrainTimeouts += 1
                            if (consecutiveEosDrainTimeouts >= MAX_EOS_DRAIN_RETRIES) {
                                outputDone = true
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        consecutiveEosDrainTimeouts = 0
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val ptsUs = bufferInfo.presentationTimeUs
                            if (ptsUs + 100_000L >= windowStartUs) {
                                if (actualStartSecs == null) {
                                    actualStartSecs = max(0.0, ptsUs / 1_000_000.0)
                                }
                                val samples = decodePcmBuffer(outBuf, isFloatPcm)
                                val framesInChunk = samples.size / srcChannels
                                if (framesInChunk > 0) {
                                    val remainingFrames = maxWindowFrames - totalDecodedFrames
                                    if (framesInChunk <= remainingFrames) {
                                        pcmChunks.add(samples)
                                        totalDecodedFrames += framesInChunk
                                    } else {
                                        pcmChunks.add(samples.copyOf(remainingFrames * srcChannels))
                                        totalDecodedFrames += remainingFrames
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (totalDecodedFrames == 0) {
                return@withContext null
            }

            val interleaved = FloatArray(totalDecodedFrames * srcChannels)
            var cursor = 0
            for (chunk in pcmChunks) {
                val len = min(chunk.size, interleaved.size - cursor)
                if (len <= 0) break
                System.arraycopy(chunk, 0, interleaved, cursor, len)
                cursor += len
            }

            val mono22050 = AndroidAutomixEngine.downmixAndResampleMono(
                pcm = interleaved,
                srcRate = srcSampleRate,
                srcChannels = srcChannels,
                dstRate = SONATA_MEL_SAMPLE_RATE,
            )

            DecodedAutomixPcmWindow(
                mono22050 = mono22050,
                windowStartSecs = actualStartSecs ?: windowStartSecs,
                windowDurationSecs = totalDecodedFrames.toDouble() / srcSampleRate.toDouble(),
                fullDurationSecs = fullDurationSecs,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val safeTarget = mediaUri?.let { uri ->
                val seg = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "<unknown>"
                "${uri.scheme ?: "file"}://.../$seg"
            } ?: "<local>"
            Log.w(TAG, "MediaCodec Automix PCM decode failed for $safeTarget: ${t.message}")
            null
        } finally {
            dev.sonata.android.data.runCatchingUnit { codec?.stop() }
            dev.sonata.android.data.runCatchingUnit { codec?.release() }
            dev.sonata.android.data.runCatchingUnit { extractor.release() }
            dev.sonata.android.data.runCatchingUnit { tempDownloadFile?.delete() }
        }
    }

    /**
     * Decodes up to [maxSecs] (default 300s = 5 min) directly from MediaCodec into 16 kHz mono
     * PCM for Silero VAD analysis without truncating at 45s.
     */
    suspend fun decodeMono16kFullTrack(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String? = mediaUri?.toString(),
        maxSecs: Double = 300.0,
        headers: Map<String, String> = emptyMap(),
    ): FloatArray? {
        val rawLocation = mediaPath?.takeIf { it.isNotBlank() } ?: mediaUri?.toString()
        if (rawLocation.isNullOrBlank()) return null
        val safeMaxSecs = maxSecs.coerceIn(5.0, MAX_FULL_TRACK_SECS)
        val singleflightKey = "$rawLocation|full|${safeMaxSecs.roundToInt()}|$VAD_SAMPLE_RATE"
        val deferred = inFlightFullTracks.computeIfAbsent(singleflightKey) {
            singleflightScope.async {
                decodeMono16kFullTrackInternal(
                    context = context,
                    mediaUri = mediaUri,
                    mediaPath = mediaPath,
                    maxSecs = safeMaxSecs,
                    headers = headers,
                )
            }.also { task ->
                task.invokeOnCompletion {
                    inFlightFullTracks.remove(singleflightKey, task)
                }
            }
        }
        return deferred.await()
    }

    private suspend fun decodeMono16kFullTrackInternal(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String? = mediaUri?.toString(),
        maxSecs: Double = 300.0,
        headers: Map<String, String> = emptyMap(),
    ): FloatArray? = withContext(Dispatchers.IO) {
        val rawLocation = mediaPath?.takeIf { it.isNotBlank() } ?: mediaUri?.toString()
        val scheme = mediaUri?.scheme?.lowercase()
            ?: rawLocation?.substringBefore("://", missingDelimiterValue = "")?.lowercase()?.takeIf { it.isNotEmpty() }
        val isHttp = scheme == "http" || scheme == "https"
        if (scheme != null && scheme != "file" && scheme != "content" && !isHttp) {
            return@withContext null
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var tempDownloadFile: File? = null
        try {
            if (isHttp) {
                val httpUrl = rawLocation ?: return@withContext null
                val cleanHeaders = sanitizeRequestHeaders(headers)
                val directOk = runCatching {
                    extractor.setDataSource(httpUrl, cleanHeaders.ifEmpty { null })
                }.isSuccess
                if (!directOk) {
                    val downloaded = downloadHttpAudioToPrivateTemp(
                        context = context,
                        urlStr = httpUrl,
                        headers = cleanHeaders,
                        isOutro = false,
                    ) ?: return@withContext null
                    tempDownloadFile = downloaded
                    extractor.setDataSource(downloaded.absolutePath)
                }
            } else if (scheme == "content") {
                if (context == null || mediaUri == null) return@withContext null
                extractor.setDataSource(context, mediaUri, null)
            } else {
                val rawPath = mediaUri?.path ?: mediaPath?.removePrefix("file://") ?: return@withContext null
                if (!File(rawPath).isFile) return@withContext null
                extractor.setDataSource(rawPath)
            }

            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (idx in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(idx)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = idx
                    trackFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || trackFormat == null) return@withContext null
            extractor.selectTrack(audioTrackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            var srcSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            } else {
                44_100
            }
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            } else {
                2
            }
            var isFloatPcm = trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            val safeMaxSecs = maxSecs.coerceIn(5.0, 600.0)
            var maxSrcFrames = ((safeMaxSecs + 0.5) * srcSampleRate.toDouble()).roundToInt().coerceAtLeast(1)
            val maxUs = (safeMaxSecs * 1_000_000.0).toLong()

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(trackFormat, null, null, 0)
                start()
            }
            val monoChunks = ArrayList<FloatArray>()
            var totalOutSamples = 0
            var inputDone = false
            var outputDone = false
            var consecutiveEosDrainTimeouts = 0
            val bufferInfo = MediaCodec.BufferInfo()
            var totalSrcFrames = 0

            while (!outputDone && totalSrcFrames < maxSrcFrames) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime
                            val pastMax = ptsUs > maxUs + 500_000L
                            codec.queueInputBuffer(
                                inIndex,
                                0,
                                sampleSize,
                                ptsUs,
                                if (pastMax) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                            )
                            if (pastMax) inputDone = true else extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        consecutiveEosDrainTimeouts = 0
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                            maxSrcFrames = ((safeMaxSecs + 0.5) * srcSampleRate.toDouble()).roundToInt().coerceAtLeast(1)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        isFloatPcm = outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            consecutiveEosDrainTimeouts += 1
                            if (consecutiveEosDrainTimeouts >= MAX_EOS_DRAIN_RETRIES) outputDone = true
                        }
                    }
                    outIndex >= 0 -> {
                        consecutiveEosDrainTimeouts = 0
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val samples = decodePcmBuffer(outBuf, isFloatPcm)
                            val framesInChunk = samples.size / srcChannels
                            if (framesInChunk > 0) {
                                val remaining = maxSrcFrames - totalSrcFrames
                                val usableFrames = min(framesInChunk, remaining)
                                val trimmed = if (usableFrames == framesInChunk) samples else samples.copyOf(usableFrames * srcChannels)
                                val mono16k = AndroidAutomixEngine.downmixAndResampleMono(
                                    pcm = trimmed,
                                    srcRate = srcSampleRate,
                                    srcChannels = srcChannels,
                                    dstRate = VAD_SAMPLE_RATE,
                                )
                                if (mono16k.isNotEmpty()) {
                                    monoChunks.add(mono16k)
                                    totalOutSamples += mono16k.size
                                }
                                totalSrcFrames += usableFrames
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            if (totalOutSamples == 0) return@withContext null
            val merged = FloatArray(totalOutSamples)
            var cursor = 0
            for (chunk in monoChunks) {
                System.arraycopy(chunk, 0, merged, cursor, chunk.size)
                cursor += chunk.size
            }
            merged
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "MediaCodec full 16k PCM decode failed: ${t.message}")
            null
        } finally {
            dev.sonata.android.data.runCatchingUnit { codec?.stop() }
            dev.sonata.android.data.runCatchingUnit { codec?.release() }
            dev.sonata.android.data.runCatchingUnit { extractor.release() }
            dev.sonata.android.data.runCatchingUnit { tempDownloadFile?.delete() }
        }
    }

    suspend fun decodeMono16kWindow(
        context: Context?,
        mediaUri: Uri?,
        mediaPath: String? = mediaUri?.toString(),
        knownDurationSecs: Double? = null,
        headers: Map<String, String> = emptyMap(),
    ): FloatArray? = decodeMono16kFullTrack(
        context = context,
        mediaUri = mediaUri,
        mediaPath = mediaPath,
        maxSecs = knownDurationSecs?.takeIf { it.isFinite() && it > 0.0 }?.coerceIn(30.0, MAX_FULL_TRACK_SECS)
            ?: 300.0,
        headers = headers,
    )

    private fun sanitizeRequestHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            val cleanKey = k.replace("\r", "").replace("\n", "").trim()
            val cleanVal = v.replace("\r", "").replace("\n", "").trim()
            if (cleanKey.isNotEmpty()) {
                out[cleanKey] = cleanVal
            }
        }
        return out
    }

    private fun downloadHttpAudioToPrivateTemp(
        context: Context?,
        urlStr: String,
        headers: Map<String, String>,
        isOutro: Boolean,
    ): File? {
        val cacheRoot = context?.cacheDir ?: return null
        val tmpDir = File(cacheRoot, AUTOMIX_TMP_DIR_NAME)
        if (!tmpDir.exists() && !tmpDir.mkdirs()) {
            return null
        }
        dev.sonata.android.data.runCatchingUnit {
            Files.setPosixFilePermissions(
                tmpDir.toPath(),
                PosixFilePermissions.fromString("rwx------"),
            )
        }
        val tmpFile = runCatching {
            Files.createTempFile(
                tmpDir.toPath(),
                "amx_",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            ).toFile()
        }.getOrElse {
            return null
        }

        val httpClient = SonataHttpClient.derived(httpsOnly = false) {
            followRedirects(false)
            followSslRedirects(false)
            connectTimeout(HTTP_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            readTimeout(HTTP_READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        }
        var response: Response? = null
        return try {
            var currentUrl = URL(urlStr)
            var activeHeaders = headers
            var code = -1
            var redirects = 0
            while (true) {
                val reqBuilder = Request.Builder().url(currentUrl.toString())
                for ((k, v) in activeHeaders) {
                    reqBuilder.header(k, v)
                }
                response = httpClient.newCall(reqBuilder.build()).execute()
                code = response.code
                if (code !in HTTP_REDIRECT_CODES) {
                    break
                }
                if (redirects >= MAX_HTTP_REDIRECTS) {
                    dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                    return null
                }
                val location = response.header("Location")?.trim().orEmpty()
                response.close()
                response = null
                if (location.isEmpty()) {
                    dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                    return null
                }
                val nextUrl = URL(currentUrl, location)
                val nextScheme = nextUrl.protocol.lowercase()
                if (nextScheme != "http" && nextScheme != "https") {
                    dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                    return null
                }
                val originChanged = !nextUrl.protocol.equals(currentUrl.protocol, ignoreCase = true) ||
                    !nextUrl.host.equals(currentUrl.host, ignoreCase = true)
                if (originChanged && activeHeaders.isNotEmpty()) {
                    activeHeaders = activeHeaders.filterKeys { k ->
                        k.lowercase() !in SENSITIVE_REDIRECT_HEADERS
                    }
                }
                currentUrl = nextUrl
                redirects += 1
            }

            val activeResponse = requireNotNull(response)
            if (code !in 200..299) {
                dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                return null
            }
            val contentLength = activeResponse.body.contentLength()
            var totalBytes = 0L
            var truncated = false
            activeResponse.body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (totalBytes < MAX_HTTP_PREFETCH_BYTES) {
                        val toRead = min(buf.size.toLong(), MAX_HTTP_PREFETCH_BYTES - totalBytes).toInt()
                        val read = input.read(buf, 0, toRead)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        totalBytes += read
                    }
                    if (totalBytes >= MAX_HTTP_PREFETCH_BYTES && input.read() >= 0) {
                        truncated = true
                    }
                }
            }
            if (truncated && isOutro) {
                dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                activeResponse.close()
                response = null
                return downloadHttpTailRangeToPrivateTemp(
                    context = context,
                    urlStr = currentUrl.toString(),
                    headers = activeHeaders,
                    knownContentLength = contentLength,
                )
            }
            if (totalBytes <= 0L) {
                dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                null
            } else {
                tmpFile
            }
        } catch (t: Throwable) {
            dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
            if (t is CancellationException) throw t
            null
        } finally {
            response?.close()
        }
    }

    private fun downloadHttpTailRangeToPrivateTemp(
        context: Context?,
        urlStr: String,
        headers: Map<String, String>,
        knownContentLength: Long,
    ): File? {
        val tmpFile = if (context != null) {
            SonataAudioSourceResolver.createPrivateTempFile(context, "amx_tail_")
        } else {
            null
        } ?: return null
        val rangeHeader = if (knownContentLength > HTTP_OUTRO_TAIL_BYTES) {
            "bytes=${knownContentLength - HTTP_OUTRO_TAIL_BYTES}-"
        } else {
            "bytes=-$HTTP_OUTRO_TAIL_BYTES"
        }
        val httpClient = SonataHttpClient.derived(httpsOnly = false) {
            followRedirects(false)
            followSslRedirects(false)
            connectTimeout(HTTP_CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            readTimeout(HTTP_READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        }
        var response: Response? = null
        return try {
            var currentUrl = URL(urlStr)
            var activeHeaders = headers.toMutableMap().apply { put("Range", rangeHeader) }
            var code = -1
            var redirects = 0
            while (true) {
                val reqBuilder = Request.Builder().url(currentUrl.toString())
                for ((k, v) in activeHeaders) {
                    reqBuilder.header(k, v)
                }
                response = httpClient.newCall(reqBuilder.build()).execute()
                code = response.code
                if (code !in HTTP_REDIRECT_CODES) break
                if (redirects >= MAX_HTTP_REDIRECTS) {
                    dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                    return null
                }
                val location = response.header("Location")?.trim().orEmpty()
                response.close()
                response = null
                if (location.isEmpty()) {
                    dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                    return null
                }
                val nextUrl = URL(currentUrl, location)
                val nextScheme = nextUrl.protocol.lowercase()
                if (nextScheme != "http" && nextScheme != "https") {
                    dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                    return null
                }
                val originChanged = !nextUrl.protocol.equals(currentUrl.protocol, ignoreCase = true) ||
                    !nextUrl.host.equals(currentUrl.host, ignoreCase = true)
                if (originChanged && activeHeaders.isNotEmpty()) {
                    activeHeaders = activeHeaders.filterKeys { k ->
                        k.lowercase() !in SENSITIVE_REDIRECT_HEADERS
                    }.toMutableMap()
                }
                currentUrl = nextUrl
                redirects += 1
            }
            val activeResponse = requireNotNull(response)
            if (code != 206) {
                dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                return null
            }
            var totalBytes = 0L
            activeResponse.body.byteStream().use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (totalBytes < HTTP_OUTRO_TAIL_BYTES) {
                        val toRead = min(buf.size.toLong(), HTTP_OUTRO_TAIL_BYTES - totalBytes).toInt()
                        val read = input.read(buf, 0, toRead)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        totalBytes += read
                    }
                }
            }
            if (totalBytes <= 0L) {
                dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
                null
            } else {
                tmpFile
            }
        } catch (t: Throwable) {
            dev.sonata.android.data.runCatchingUnit { tmpFile.delete() }
            if (t is CancellationException) throw t
            null
        } finally {
            response?.close()
        }
    }

    private fun decodePcmBuffer(buffer: java.nio.ByteBuffer, isFloatPcm: Boolean): FloatArray {
        val dup = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        return if (isFloatPcm) {
            val fb = dup.asFloatBuffer()
            FloatArray(fb.remaining()) {
                val s = fb.get()
                if (s.isFinite()) s.coerceIn(-1f, 1f) else 0f
            }
        } else {
            val sb = dup.asShortBuffer()
            FloatArray(sb.remaining()) {
                sb.get().toFloat() / 32768f
            }
        }
    }

    companion object {
        private const val TAG = "AndroidAutomixDecoder"
        private const val MAX_WINDOW_SECS = 45.0
        private const val MAX_FULL_TRACK_SECS = 600.0
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val MAX_EOS_DRAIN_RETRIES = 50
        private const val SONATA_MEL_SAMPLE_RATE = 22_050
        private const val VAD_SAMPLE_RATE = 16_000
        private const val AUTOMIX_TMP_DIR_NAME = "automix_tmp"
        private const val HTTP_CONNECT_TIMEOUT_MS = 8_000
        private const val HTTP_READ_TIMEOUT_MS = 8_000
        private const val MAX_HTTP_PREFETCH_BYTES = 24L * 1024L * 1024L
        private const val HTTP_OUTRO_TAIL_BYTES = 8L * 1024L * 1024L
        private const val MAX_HTTP_REDIRECTS = 5
        private const val MAX_RECENT_WINDOWS = 2
        private const val RECENT_WINDOW_TTL_MS = 10_000L
        private val HTTP_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SENSITIVE_REDIRECT_HEADERS = setOf(
            "authorization",
            "cookie",
            "x-emby-token",
            "x-mediabrowser-token",
        )

        private data class CachedDecodedWindow(
            val window: DecodedAutomixPcmWindow,
            val storedAtMs: Long,
        )

        private val singleflightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val inFlightWindows = ConcurrentHashMap<String, Deferred<DecodedAutomixPcmWindow?>>()
        private val inFlightFullTracks = ConcurrentHashMap<String, Deferred<FloatArray?>>()
        private val recentWindowsLock = Any()
        private val recentWindows = object : LinkedHashMap<String, CachedDecodedWindow>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDecodedWindow>?): Boolean =
                size > MAX_RECENT_WINDOWS
        }

        private fun getRecentWindow(key: String): DecodedAutomixPcmWindow? = synchronized(recentWindowsLock) {
            val entry = recentWindows[key] ?: return null
            if (System.currentTimeMillis() - entry.storedAtMs > RECENT_WINDOW_TTL_MS) {
                recentWindows.remove(key)
                return null
            }
            entry.window
        }

        private fun putRecentWindow(key: String, window: DecodedAutomixPcmWindow) = synchronized(recentWindowsLock) {
            recentWindows[key] = CachedDecodedWindow(window = window, storedAtMs = System.currentTimeMillis())
        }
    }
}

/**
 * Coordinates Android on-device Automix ONNX analysis, SQLite `track_analysis` caching,
 * and beat-aligned transition cue selection with guaranteed plain-crossfade fallback.
 */
class AndroidAutomixEngine(
    private val gateway: AutomixGateway,
    private val modelsRunner: SonataModelsRunner = SonataOnnxModelOwner.shared,
    private val pcmDecoder: AutomixPcmDecoder = MediaCodecAutomixPcmDecoder(),
    private val onAnalysisSaved: ((String) -> Unit)? = null,
    private val modelsDirOverride: File? = null,
) {
    /**
     * Plans the transition between [currentTrack] and [nextTrack].
     *
     * Falls back cleanly to [KIND_PLAIN_CROSSFADE_FALLBACK] (or bypass) whenever Automix is
     * disabled, ONNX models are missing, tracks are remote-only without local/offline URIs,
     * or ONNX Runtime / MediaCodec inference fails.
     */
    suspend fun planTransition(
        context: Context?,
        automixEnabled: Boolean,
        configuredCrossfadeSecs: Int,
        videoMode: Boolean,
        audioExclusive: Boolean = false,
        repeatMode: Int,
        shuffle: Boolean,
        currentIndex: Int?,
        nextIndex: Int?,
        currentTrack: AndroidTrack?,
        nextTrack: AndroidTrack?,
        outgoingDurationSecs: Double,
        incomingDurationSecs: Double?,
        outgoingLocalUri: Uri?,
        incomingLocalUri: Uri?,
        outgoingLocalPath: String? = outgoingLocalUri?.toString(),
        incomingLocalPath: String? = incomingLocalUri?.toString(),
        outgoingStreamUrl: String? = null,
        incomingStreamUrl: String? = null,
        outgoingHeaders: Map<String, String> = emptyMap(),
        incomingHeaders: Map<String, String> = emptyMap(),
        clapEnabled: Boolean = true,
    ): AndroidTransitionPlan {
        val rawCrossfade = configuredCrossfadeSecs.coerceIn(0, 12)
        val effectiveCrossfade = if (rawCrossfade > 0) {
            rawCrossfade
        } else if (automixEnabled) {
            DEFAULT_AUTOMIX_OVERLAP_SECS
        } else {
            0
        }
        val clampedCrossfade = effectiveCrossfade.coerceIn(0, 12).toUByte()
        val safeRepeat = repeatMode.coerceIn(0, 2).toUByte()

        if (!automixEnabled || videoMode || effectiveCrossfade <= 0 || currentTrack == null || nextTrack == null) {
            return planWithFallback(
                automixEnabled = false,
                configuredCrossfadeSecs = clampedCrossfade,
                videoMode = videoMode,
                audioExclusive = audioExclusive,
                repeatMode = safeRepeat,
                shuffle = shuffle,
                currentIndex = currentIndex,
                nextIndex = nextIndex,
                currentTrack = currentTrack,
                nextTrack = nextTrack,
                outgoingDurationSecs = outgoingDurationSecs,
                incomingDurationSecs = incomingDurationSecs,
                outgoingAnalysis = null,
                incomingAnalysis = null,
            )
        }

        if (!outgoingDurationSecs.isFinite() || outgoingDurationSecs <= 0.0) {
            return AndroidTransitionPlan(
                kind = KIND_BYPASS,
                outCueSecs = 0.0,
                inCueSecs = 0.0,
                overlapSecs = 0.0,
                tempoRatio = 1.0,
                tempoRampStartRatio = 1.0,
                vocalClashAvoided = false,
                outBpm = null,
                inBpm = null,
                loopMixBars = null,
                loopStartSecs = null,
                loopEndSecs = null,
                outCamelotKey = null,
                inCamelotKey = null,
                harmonicCompatible = null,
                reason = REASON_AWAITING_DURATION,
            )
        }

        val modelsStatus = runSuspendCatching { gateway.getHfModelsStatus(verifyHashes = false) }.getOrDefault(emptyList())
        val resolvedModelsDir = modelsDirOverride ?: context?.let(::hfModelsDir)
        val outAnalysis = resolveOrAnalyzeTrack(
            context = context,
            modelsDir = resolvedModelsDir,
            track = currentTrack,
            localUri = outgoingLocalUri,
            localPath = outgoingLocalPath,
            streamUrl = outgoingStreamUrl,
            headers = outgoingHeaders,
            isOutro = true,
            knownDurationSecs = outgoingDurationSecs,
            modelsStatus = modelsStatus,
            clapEnabled = clapEnabled,
        )
        val inAnalysis = resolveOrAnalyzeTrack(
            context = context,
            modelsDir = resolvedModelsDir,
            track = nextTrack,
            localUri = incomingLocalUri,
            localPath = incomingLocalPath,
            streamUrl = incomingStreamUrl,
            headers = incomingHeaders,
            isOutro = false,
            knownDurationSecs = incomingDurationSecs,
            modelsStatus = modelsStatus,
            clapEnabled = clapEnabled,
        )

        return planWithFallback(
            automixEnabled = true,
            configuredCrossfadeSecs = clampedCrossfade,
            videoMode = videoMode,
            audioExclusive = audioExclusive,
            repeatMode = safeRepeat,
            shuffle = shuffle,
            currentIndex = currentIndex,
            nextIndex = nextIndex,
            currentTrack = currentTrack,
            nextTrack = nextTrack,
            outgoingDurationSecs = outgoingDurationSecs,
            incomingDurationSecs = incomingDurationSecs,
            outgoingAnalysis = outAnalysis,
            incomingAnalysis = inAnalysis,
        )
    }

    /**
     * Computes & caches a track's CLAP Audio 512-D embedding and optional anchor tags
     * independently of Automix whenever [clapEnabled] is true.
     */
    suspend fun analyzeTrackClapIfNeeded(
        context: Context?,
        track: AndroidTrack,
        localUri: Uri?,
        localPath: String? = localUri?.toString(),
        streamUrl: String? = null,
        headers: Map<String, String> = emptyMap(),
        clapEnabled: Boolean,
    ): Boolean {
        if (!clapEnabled || track.id.isBlank()) return false
        val existing = runSuspendCatching { gateway.getClapEmbedding(track.id) }.getOrNull()
        if (existing != null && existing.modelVersion == CLAP_MODEL_VERSION) return false
        val resolvedModelsDir = modelsDirOverride ?: context?.let(::hfModelsDir) ?: run {
            Log.w(TAG, "CLAP skipped track=${track.id}: modelsDir unavailable (context is null)")
            return false
        }
        val status = runSuspendCatching { gateway.getHfModelsStatus(verifyHashes = false) }.getOrDefault(emptyList())
        val clapFile = status.verifiedFileFor(resolvedModelsDir, HF_KIND_CLAP_AUDIO) ?: run {
            Log.w(TAG, "CLAP skipped track=${track.id}: clap_audio model unavailable in dir=${resolvedModelsDir.absolutePath}")
            return false
        }
        val effectivePath = localPath?.takeIf { it.isNotBlank() } ?: streamUrl?.takeIf { it.isNotBlank() }
        val effectiveUri = localUri ?: effectivePath?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (effectiveUri == null && effectivePath.isNullOrBlank()) {
            Log.w(TAG, "CLAP skipped track=${track.id}: empty audio source")
            return false
        }
        val decoded = pcmDecoder.decodeWindow(
            context = context,
            mediaUri = effectiveUri,
            mediaPath = effectivePath,
            isOutro = false,
            knownDurationSecs = track.durationSecs?.toDouble(),
            headers = headers,
        ) ?: run {
            Log.w(TAG, "CLAP skipped track=${track.id}: PCM decode returned null (pathEmpty=${effectivePath.isNullOrBlank()}, uriEmpty=${effectiveUri == null})")
            return false
        }
        return runClapAndSave(
            track = track,
            clapFile = clapFile,
            modelsDir = resolvedModelsDir,
            mono22050 = decoded.mono22050,
            canonKey = gateway.canonicalTrackKey(track.title, track.artist),
        )
    }

    private suspend fun runClapAndSave(
        track: AndroidTrack,
        clapFile: File,
        modelsDir: File?,
        mono22050: FloatArray,
        canonKey: String,
    ): Boolean = runSuspendCatching {
        val mel = gateway.computeClapMelFeatures(
            pcmMono = mono22050.toList(),
            sampleRate = 22_050u,
        )
        if (mel.frames == 0u || mel.nMels == 0u) return@runSuspendCatching false
        val embedding = modelsRunner.runClapAudio(
            modelFile = clapFile,
            inputFeatures = mel.data.toLittleEndianFloatArray(),
            frames = mel.frames.toInt(),
            nMels = mel.nMels.toInt(),
        )
        val topAnchors = SonataOnnxModelOwner.shared.scoreClapAnchors(
            modelsDir = modelsDir,
            embedding = embedding,
            topK = 12,
        )
        gateway.saveClapEmbedding(
            trackId = track.id,
            canonicalKey = canonKey,
            analysis = AndroidClapAnalysis(
                modelVersion = CLAP_MODEL_VERSION,
                embedding = embedding.toList(),
                topAnchors = topAnchors,
            ),
        )
        Log.i(TAG, "CLAP saved track=${track.id} dim=${embedding.size} anchors=${topAnchors.size}")
        onAnalysisSaved?.invoke(HF_KIND_CLAP_AUDIO)
        true
    }.getOrElse { err ->
        Log.w(TAG, "CLAP Audio analysis skipped for track=${track.id}: ${err.message}")
        false
    }

    internal suspend fun resolveOrAnalyzeTrack(
        context: Context?,
        modelsDir: File?,
        track: AndroidTrack,
        localUri: Uri?,
        localPath: String?,
        streamUrl: String?,
        headers: Map<String, String>,
        isOutro: Boolean,
        knownDurationSecs: Double?,
        modelsStatus: List<AndroidHfModelStatus>,
        clapEnabled: Boolean = true,
    ): AndroidTrackAnalysis? {
        val cached = runSuspendCatching {
            gateway.getCachedTrackAnalysis(track.id)
        }.getOrNull()

        val durationEstimate = knownDurationSecs
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: track.durationSecs?.toDouble()?.takeIf { it > 0.0 }
            ?: cached?.durationSecs
            ?: 0.0

        val effectivePath = localPath?.takeIf { it.isNotBlank() } ?: streamUrl?.takeIf { it.isNotBlank() }
        val effectiveUri = localUri ?: effectivePath?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val hasAudioSource = effectiveUri != null || !effectivePath.isNullOrBlank()
        val beatThisFile = modelsDir?.let { modelsStatus.verifiedFileFor(it, HF_KIND_BEAT_THIS) }
        val sileroFile = modelsDir?.let { modelsStatus.verifiedFileFor(it, HF_KIND_SILERO_VAD) }
        val clapFile = modelsDir?.let { modelsStatus.verifiedFileFor(it, HF_KIND_CLAP_AUDIO) }

        val beatThisCovers = cached != null && cachedCoversWindow(cached, isOutro, durationEstimate)
        val needsClap = clapEnabled && clapFile != null && hasAudioSource &&
            runSuspendCatching { gateway.getClapEmbedding(track.id) }
                .getOrNull()
                ?.let { it.modelVersion == CLAP_MODEL_VERSION } != true

        if (beatThisCovers) {
            if (needsClap) {
                runSuspendCatching {
                    val decoded = pcmDecoder.decodeWindow(
                        context = context,
                        mediaUri = effectiveUri,
                        mediaPath = effectivePath,
                        isOutro = isOutro,
                        knownDurationSecs = knownDurationSecs ?: track.durationSecs?.toDouble(),
                        headers = headers,
                    ) ?: return@runSuspendCatching
                    val canonKey = gateway.canonicalTrackKey(track.title, track.artist)
                    runClapAndSave(
                        track = track,
                        clapFile = clapFile,
                        modelsDir = modelsDir,
                        mono22050 = decoded.mono22050,
                        canonKey = canonKey,
                    )
                }.onFailure { err ->
                    Log.w(TAG, "Opportunistic CLAP Audio analysis skipped for track=${track.id}: ${err.message}")
                }
            }
            return cached
        }

        if (!hasAudioSource || (beatThisFile == null && !needsClap)) {
            return cached
        }

        val decoded = pcmDecoder.decodeWindow(
            context = context,
            mediaUri = effectiveUri,
            mediaPath = effectivePath,
            isOutro = isOutro,
            knownDurationSecs = knownDurationSecs ?: track.durationSecs?.toDouble(),
            headers = headers,
        ) ?: return cached

        val monoLe = decoded.mono22050.toLittleEndianBytes()
        val canonKey = gateway.canonicalTrackKey(track.title, track.artist)

        // Run CLAP Audio and Beat This! + Silero VAD independently so failure in one never drops the other.
        if (needsClap) {
            runClapAndSave(
                track = track,
                clapFile = clapFile,
                modelsDir = modelsDir,
                mono22050 = decoded.mono22050,
                canonKey = canonKey,
            )
        }

        val fresh = if (beatThisFile != null) {
            runSuspendCatching {
                val mel = gateway.computeSonataMel(monoLe)
                if (mel.frames == 0u || mel.nMels == 0u) return@runSuspendCatching null
                val melFloats = mel.data.toLittleEndianFloatArray()
                val beatOut = modelsRunner.runBeatThis(
                    modelFile = beatThisFile,
                    mel = melFloats,
                    frames = mel.frames.toInt(),
                    nMels = mel.nMels.toInt(),
                )
                val vadProbs = if (sileroFile != null) {
                    runSuspendCatching {
                        val mono16k = downmixAndResampleMono(
                            pcm = decoded.mono22050,
                            srcRate = 22_050,
                            srcChannels = 1,
                            dstRate = SILERO_SAMPLE_RATE.toInt(),
                        )
                        modelsRunner.runSileroVad(sileroFile, mono16k).toList()
                    }.onFailure { err ->
                        Log.w(TAG, "Silero VAD skipped for track=${track.id}: ${err.message}")
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }

                val finished = gateway.finishBeatThisAndVadAnalysis(
                    monoPcm22050Le = monoLe,
                    beatLogits = beatOut.beatLogits,
                    downbeatLogits = beatOut.downbeatLogits,
                    vadProbs = vadProbs,
                    durationSecs = decoded.windowDurationSecs,
                )
                val rawAnalysis = AndroidTrackAnalysis(
                    trackId = track.id,
                    analysisVersion = AUTOMIX_ANALYSIS_VERSION,
                    durationSecs = decoded.fullDurationSecs,
                    bpm = finished.bpm,
                    beatsSecs = finished.beatsSecs,
                    downbeatsSecs = finished.downbeatsSecs,
                    vocalActivity = finished.vocalActivity,
                    introEndSecs = finished.introEndSecs,
                    outroStartSecs = finished.outroStartSecs,
                    loudnessRmsDb = finished.loudnessRmsDb,
                    camelotKey = finished.camelotKey,
                    modelVersion = BEAT_THIS_MODEL_VERSION,
                    analyzedAt = System.currentTimeMillis() / 1000L,
                )
                val rebased = rebaseWindowAnalysis(
                    analysis = rawAnalysis,
                    windowStartSecs = decoded.windowStartSecs,
                    fullDurationSecs = decoded.fullDurationSecs,
                )
                val finalAnalysis = if (
                    cached != null &&
                    cached.analysisVersion == AUTOMIX_ANALYSIS_VERSION &&
                    cached.modelVersion == BEAT_THIS_MODEL_VERSION
                ) {
                    mergeTrackAnalyses(existing = cached, incoming = rebased, isOutro = isOutro)
                } else {
                    rebased
                }
                gateway.saveTrackAnalysisWithKey(finalAnalysis, canonKey)
                onAnalysisSaved?.invoke(HF_KIND_BEAT_THIS)
                if (vadProbs.isNotEmpty()) {
                    onAnalysisSaved?.invoke(HF_KIND_SILERO_VAD)
                }
                finalAnalysis
            }.getOrElse { err ->
                Log.w(TAG, "Beat This! / Silero VAD analysis skipped for track=${track.id}: ${err.message}")
                null
            }
        } else {
            null
        }

        return fresh ?: cached
    }

    private suspend fun planWithFallback(
        automixEnabled: Boolean,
        configuredCrossfadeSecs: UByte,
        videoMode: Boolean,
        audioExclusive: Boolean,
        repeatMode: UByte,
        shuffle: Boolean,
        currentIndex: Int?,
        nextIndex: Int?,
        currentTrack: AndroidTrack?,
        nextTrack: AndroidTrack?,
        outgoingDurationSecs: Double,
        incomingDurationSecs: Double?,
        outgoingAnalysis: AndroidTrackAnalysis?,
        incomingAnalysis: AndroidTrackAnalysis?,
    ): AndroidTransitionPlan {
        return runSuspendCatching {
            gateway.planAutomixTransition(
                automixEnabled = automixEnabled,
                configuredCrossfadeSecs = configuredCrossfadeSecs,
                videoMode = videoMode,
                audioExclusive = audioExclusive,
                repeatMode = repeatMode,
                shuffle = shuffle,
                currentIndex = currentIndex?.takeIf { it >= 0 }?.toUInt(),
                nextIndex = nextIndex?.takeIf { it >= 0 }?.toUInt(),
                currentTrack = currentTrack,
                nextTrack = nextTrack,
                outgoingDurationSecs = outgoingDurationSecs,
                incomingDurationSecs = incomingDurationSecs,
                outgoingAnalysis = outgoingAnalysis,
                incomingAnalysis = incomingAnalysis,
            )
        }.getOrElse {
            val safeDur = if (outgoingDurationSecs.isFinite()) outgoingDurationSecs.coerceAtLeast(0.0) else 0.0
            val overlap = min(configuredCrossfadeSecs.toDouble(), safeDur).coerceAtLeast(0.0)
            AndroidTransitionPlan(
                kind = KIND_PLAIN_CROSSFADE_FALLBACK,
                outCueSecs = (safeDur - overlap).coerceAtLeast(0.0),
                inCueSecs = 0.0,
                overlapSecs = overlap,
                tempoRatio = 1.0,
                tempoRampStartRatio = 1.0,
                vocalClashAvoided = false,
                outBpm = null,
                inBpm = null,
                loopMixBars = null,
                loopStartSecs = null,
                loopEndSecs = null,
                outCamelotKey = null,
                inCamelotKey = null,
                harmonicCompatible = null,
                reason = "gateway_unavailable_fallback",
            )
        }
    }

    companion object {
        private const val TAG = "AndroidAutomixEngine"
        const val DEFAULT_AUTOMIX_OVERLAP_SECS = 8
        const val REASON_AWAITING_DURATION = "awaiting_duration"
        const val KIND_BEAT_ALIGNED_CROSSFADE = "beat_aligned_crossfade"
        const val KIND_LOOP_MIX = "loop_mix"
        const val KIND_PLAIN_CROSSFADE_FALLBACK = "plain_crossfade_fallback"
        const val KIND_BYPASS = "bypass"

        private const val AUTOMIX_ANALYSIS_VERSION = 1u
        private const val AUTOMIX_DECODE_WINDOW_SECS = 45.0
        private const val VOCAL_ACTIVITY_HOP_SECS = 1.0

        internal fun cachedCoversWindow(
            analysis: AndroidTrackAnalysis,
            isOutro: Boolean,
            durationSecs: Double,
        ): Boolean {
            if (
                analysis.analysisVersion != AUTOMIX_ANALYSIS_VERSION ||
                analysis.modelVersion != BEAT_THIS_MODEL_VERSION ||
                analysis.beatsSecs.size < 2
            ) {
                return false
            }
            if (!durationSecs.isFinite() || durationSecs <= AUTOMIX_DECODE_WINDOW_SECS) {
                return true
            }
            return if (isOutro) {
                val last = analysis.beatsSecs.lastOrNull() ?: return false
                last >= (durationSecs - 25.0).coerceAtLeast(0.0)
            } else {
                val first = analysis.beatsSecs.firstOrNull() ?: return false
                first <= 20.0
            }
        }

        internal fun rebaseWindowAnalysis(
            analysis: AndroidTrackAnalysis,
            windowStartSecs: Double,
            fullDurationSecs: Double,
        ): AndroidTrackAnalysis {
            if (windowStartSecs <= 0.0) {
                return if (fullDurationSecs.isFinite() && fullDurationSecs > 0.0) {
                    analysis.copy(durationSecs = fullDurationSecs)
                } else {
                    analysis
                }
            }
            val prefixBins = (windowStartSecs / VOCAL_ACTIVITY_HOP_SECS).roundToInt().coerceAtLeast(0)
            val rebasedVocals = if (prefixBins > 0) {
                List(prefixBins) { 0f } + analysis.vocalActivity
            } else {
                analysis.vocalActivity
            }
            return analysis.copy(
                durationSecs = if (fullDurationSecs.isFinite() && fullDurationSecs > 0.0) {
                    fullDurationSecs
                } else {
                    analysis.durationSecs
                },
                beatsSecs = analysis.beatsSecs.map { it + windowStartSecs },
                downbeatsSecs = analysis.downbeatsSecs.map { it + windowStartSecs },
                vocalActivity = rebasedVocals,
                introEndSecs = null,
                outroStartSecs = analysis.outroStartSecs?.plus(windowStartSecs),
            )
        }

        internal fun mergeTrackAnalyses(
            existing: AndroidTrackAnalysis,
            incoming: AndroidTrackAnalysis,
            isOutro: Boolean,
        ): AndroidTrackAnalysis {
            if (existing.modelVersion != BEAT_THIS_MODEL_VERSION && incoming.modelVersion == BEAT_THIS_MODEL_VERSION) {
                return incoming
            }
            val mergedDuration = max(existing.durationSecs, incoming.durationSecs)
            val mergedBpm = existing.bpm ?: incoming.bpm
            val mergedLoudness = if (existing.loudnessRmsDb.isFinite() && incoming.loudnessRmsDb.isFinite()) {
                0.5 * (existing.loudnessRmsDb + incoming.loudnessRmsDb)
            } else if (incoming.loudnessRmsDb.isFinite()) {
                incoming.loudnessRmsDb
            } else {
                existing.loudnessRmsDb
            }
            return if (isOutro) {
                val cutoff = incoming.beatsSecs.firstOrNull() ?: Double.MAX_VALUE
                val beats = existing.beatsSecs.filter { it < cutoff - 0.05 } + incoming.beatsSecs
                val dbCutoff = incoming.downbeatsSecs.firstOrNull() ?: Double.MAX_VALUE
                val downbeats = existing.downbeatsSecs.filter { it < dbCutoff - 0.05 } + incoming.downbeatsSecs
                val vocals = if (incoming.vocalActivity.size > existing.vocalActivity.size) {
                    existing.vocalActivity + incoming.vocalActivity.drop(existing.vocalActivity.size)
                } else {
                    val spliceStart = if (cutoff.isFinite()) {
                        (cutoff / VOCAL_ACTIVITY_HOP_SECS).toInt().coerceAtLeast(0)
                    } else {
                        incoming.vocalActivity.size
                    }
                    if (spliceStart < incoming.vocalActivity.size) {
                        existing.vocalActivity.take(spliceStart) + incoming.vocalActivity.drop(spliceStart)
                    } else {
                        existing.vocalActivity
                    }
                }
                existing.copy(
                    analysisVersion = AUTOMIX_ANALYSIS_VERSION,
                    durationSecs = mergedDuration,
                    bpm = mergedBpm,
                    beatsSecs = beats,
                    downbeatsSecs = downbeats,
                    vocalActivity = vocals,
                    outroStartSecs = incoming.outroStartSecs ?: existing.outroStartSecs,
                    loudnessRmsDb = mergedLoudness,
                    camelotKey = existing.camelotKey ?: incoming.camelotKey,
                    modelVersion = incoming.modelVersion ?: existing.modelVersion,
                    analyzedAt = incoming.analyzedAt,
                )
            } else {
                val cutoff = incoming.beatsSecs.lastOrNull() ?: 0.0
                val beats = incoming.beatsSecs + existing.beatsSecs.filter { it > cutoff + 0.05 }
                val dbCutoff = incoming.downbeatsSecs.lastOrNull() ?: 0.0
                val downbeats = incoming.downbeatsSecs + existing.downbeatsSecs.filter { it > dbCutoff + 0.05 }
                val mergedVocals = MutableList(max(existing.vocalActivity.size, incoming.vocalActivity.size)) { idx ->
                    when {
                        idx < incoming.vocalActivity.size -> incoming.vocalActivity[idx]
                        else -> existing.vocalActivity[idx]
                    }
                }
                existing.copy(
                    analysisVersion = AUTOMIX_ANALYSIS_VERSION,
                    durationSecs = mergedDuration,
                    bpm = mergedBpm,
                    beatsSecs = beats,
                    downbeatsSecs = downbeats,
                    vocalActivity = mergedVocals,
                    introEndSecs = incoming.introEndSecs ?: existing.introEndSecs,
                    loudnessRmsDb = mergedLoudness,
                    camelotKey = existing.camelotKey ?: incoming.camelotKey,
                    modelVersion = incoming.modelVersion ?: existing.modelVersion,
                    analyzedAt = incoming.analyzedAt,
                )
            }
        }

        internal fun canonicalTrackKey(title: String, artist: String): String =
            pureKotlinCanonicalTrackKey(title, artist)

        internal fun downmixAndResampleMono(
            pcm: FloatArray,
            srcRate: Int,
            srcChannels: Int,
            dstRate: Int,
        ): FloatArray {
            val ch = srcChannels.coerceAtLeast(1)
            val frames = pcm.size / ch
            if (frames == 0 || srcRate <= 0 || dstRate <= 0) return FloatArray(0)
            val mono = FloatArray(frames) { frameIdx ->
                val base = frameIdx * ch
                var sum = 0f
                for (c in 0 until ch) {
                    sum += pcm[base + c]
                }
                sum / ch.toFloat()
            }
            if (srcRate == dstRate) return mono
            return resampleMonoLinear(mono, srcRate, dstRate)
        }

        internal fun convertAndResampleStereo(
            pcm: FloatArray,
            srcRate: Int,
            srcChannels: Int,
            dstRate: Int,
        ): FloatArray {
            val ch = srcChannels.coerceAtLeast(1)
            val frames = pcm.size / ch
            if (frames == 0 || srcRate <= 0 || dstRate <= 0) return FloatArray(0)
            if (ch == 2 && srcRate == dstRate) {
                return if (pcm.size == frames * 2) pcm else pcm.copyOf(frames * 2)
            }
            val left = FloatArray(frames)
            val right = FloatArray(frames)
            for (i in 0 until frames) {
                val base = i * ch
                left[i] = pcm[base]
                right[i] = if (ch == 1) pcm[base] else pcm[base + 1]
            }
            val lRes = if (srcRate == dstRate) left else resampleMonoLinear(left, srcRate, dstRate)
            val rRes = if (srcRate == dstRate) right else resampleMonoLinear(right, srcRate, dstRate)
            val outFrames = min(lRes.size, rRes.size)
            val interleaved = FloatArray(outFrames * 2)
            for (i in 0 until outFrames) {
                interleaved[i * 2] = lRes[i]
                interleaved[i * 2 + 1] = rRes[i]
            }
            return interleaved
        }

        private fun resampleMonoLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
            if (input.isEmpty() || srcRate <= 0 || dstRate <= 0) return FloatArray(0)
            val outLen = ((input.size.toDouble() * dstRate.toDouble()) / srcRate.toDouble())
                .roundToInt()
                .coerceAtLeast(1)
            val ratio = srcRate.toDouble() / dstRate.toDouble()
            return FloatArray(outLen) { i ->
                val srcPos = i.toDouble() * ratio
                val lo = srcPos.toInt().coerceIn(0, input.size - 1)
                val hi = (lo + 1).coerceAtMost(input.size - 1)
                val frac = (srcPos - lo.toDouble()).toFloat()
                input[lo] * (1f - frac) + input[hi] * frac
            }
        }
    }
}
