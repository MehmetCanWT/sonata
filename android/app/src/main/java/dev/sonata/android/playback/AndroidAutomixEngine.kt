package dev.sonata.android.playback

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import dev.sonata.android.data.SonataEngineGateway
import dev.sonata.android.data.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidBeatThisMel
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import uniffi.sonata_android.AndroidTransitionPlan
import uniffi.sonata_android.AndroidUmxhqStft
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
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

/**
 * Decoded bounded PCM window ready for Beat This (`22,050 Hz` mono) and UMX-HQ (`44,100 Hz` stereo).
 */
data class DecodedAutomixPcmWindow(
    val mono22050: FloatArray,
    val stereo44100: FloatArray,
    val windowStartSecs: Double,
    val windowDurationSecs: Double,
    val fullDurationSecs: Double,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedAutomixPcmWindow) return false
        return mono22050.contentEquals(other.mono22050) &&
            stereo44100.contentEquals(other.stereo44100) &&
            windowStartSecs == other.windowStartSecs &&
            windowDurationSecs == other.windowDurationSecs &&
            fullDurationSecs == other.fullDurationSecs
    }

    override fun hashCode(): Int {
        var result = mono22050.contentHashCode()
        result = 31 * result + stereo44100.contentHashCode()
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
 * Abstraction over ONNX Runtime inference so unit tests can exercise fallback/caching cleanly.
 */
interface OrtAutomixRunner {
    fun runBeatThis(modelFile: File, mel: AndroidBeatThisMel): Pair<List<Float>, List<Float>>
    fun runUmxhqVocals(modelFile: File, stft: AndroidUmxhqStft): ByteArray
}

/**
 * Production ONNX Runtime Mobile runner that creates and immediately closes each `OrtSession`
 * inside `.use {}` blocks so native model weights do not linger in RAM between track analyses.
 */
class DefaultOrtAutomixRunner : OrtAutomixRunner {
    override fun runBeatThis(
        modelFile: File,
        mel: AndroidBeatThisMel,
    ): Pair<List<Float>, List<Float>> {
        if (!modelFile.isFile) {
            error("Missing Beat This ONNX model: ${modelFile.name}")
        }
        val env = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(ORT_INTRA_THREADS)
            env.createSession(modelFile.absolutePath, opts).use { session ->
                val shape = longArrayOf(1L, mel.frames.toLong(), mel.nMels.toLong())
                val buffer = mel.data.asLittleEndianFloatBuffer()
                OnnxTensor.createTensor(env, buffer, shape).use { inputTensor ->
                    val inputName = session.inputNames.firstOrNull() ?: "mel"
                    session.run(mapOf(inputName to inputTensor)).use { results ->
                        val beat = extractFloatTensor(results, "beat", 0)
                        val downbeat = extractFloatTensor(results, "downbeat", 1)
                        return beat to downbeat
                    }
                }
            }
        }
    }

    override fun runUmxhqVocals(modelFile: File, stft: AndroidUmxhqStft): ByteArray {
        if (!modelFile.isFile) {
            error("Missing UMX-HQ ONNX model: ${modelFile.name}")
        }
        val env = OrtEnvironment.getEnvironment()
        OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(ORT_INTRA_THREADS)
            env.createSession(modelFile.absolutePath, opts).use { session ->
                val shape = longArrayOf(
                    1L,
                    stft.frames.toLong(),
                    stft.channels.toLong(),
                    stft.freqBins.toLong(),
                )
                val buffer = stft.data.asLittleEndianFloatBuffer()
                OnnxTensor.createTensor(env, buffer, shape).use { inputTensor ->
                    val inputName = session.inputNames.firstOrNull() ?: "mag"
                    session.run(mapOf(inputName to inputTensor)).use { results ->
                        return extractFloatTensorLeBytes(results, "vocals_mag", 0)
                    }
                }
            }
        }
    }

    private fun extractFloatTensor(
        results: OrtSession.Result,
        preferredName: String,
        fallbackIndex: Int,
    ): List<Float> {
        val optional = results.get(preferredName)
        val value = if (optional.isPresent) {
            optional.get()
        } else {
            results[fallbackIndex]
        }
        val tensor = (value as? OnnxTensor)
            ?: error("ONNX output '$preferredName' is not a float tensor")
        val floatBuffer = tensor.floatBuffer
        val out = FloatArray(floatBuffer.remaining())
        floatBuffer.get(out)
        return out.toList()
    }

    private fun extractFloatTensorLeBytes(
        results: OrtSession.Result,
        preferredName: String,
        fallbackIndex: Int,
    ): ByteArray {
        val optional = results.get(preferredName)
        val value = if (optional.isPresent) {
            optional.get()
        } else {
            results[fallbackIndex]
        }
        val tensor = (value as? OnnxTensor)
            ?: error("ONNX output '$preferredName' is not a float tensor")
        val floatBuffer = tensor.floatBuffer
        val bytes = ByteBuffer.allocate(floatBuffer.remaining() * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(floatBuffer)
        return bytes.array()
    }

    companion object {
        private const val ORT_INTRA_THREADS = 2
    }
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
                dstRate = BEAT_THIS_SAMPLE_RATE,
            )
            val stereo44100 = AndroidAutomixEngine.convertAndResampleStereo(
                pcm = interleaved,
                srcRate = srcSampleRate,
                srcChannels = srcChannels,
                dstRate = UMXHQ_SAMPLE_RATE,
            )

            DecodedAutomixPcmWindow(
                mono22050 = mono22050,
                stereo44100 = stereo44100,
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
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { tempDownloadFile?.delete() }
        }
    }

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
        runCatching {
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

        var conn: HttpURLConnection? = null
        return try {
            var currentUrl = URL(urlStr)
            var activeHeaders = headers
            var code = -1
            var redirects = 0
            while (true) {
                conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                    readTimeout = HTTP_READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    for ((k, v) in activeHeaders) {
                        setRequestProperty(k, v)
                    }
                }
                code = conn.responseCode
                if (code !in HTTP_REDIRECT_CODES) {
                    break
                }
                if (redirects >= MAX_HTTP_REDIRECTS) {
                    runCatching { tmpFile.delete() }
                    return null
                }
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                runCatching { conn.disconnect() }
                conn = null
                if (location.isEmpty()) {
                    runCatching { tmpFile.delete() }
                    return null
                }
                val nextUrl = URL(currentUrl, location)
                val nextScheme = nextUrl.protocol.lowercase()
                if (nextScheme != "http" && nextScheme != "https") {
                    runCatching { tmpFile.delete() }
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

            val activeConn = conn ?: run {
                runCatching { tmpFile.delete() }
                return null
            }
            if (code !in 200..299) {
                runCatching { tmpFile.delete() }
                return null
            }
            var totalBytes = 0L
            var truncated = false
            activeConn.inputStream.use { input ->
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
            if (totalBytes <= 0L || (truncated && isOutro)) {
                runCatching { tmpFile.delete() }
                null
            } else {
                tmpFile
            }
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            if (t is CancellationException) throw t
            null
        } finally {
            runCatching { conn?.disconnect() }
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
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val MAX_EOS_DRAIN_RETRIES = 50
        private const val BEAT_THIS_SAMPLE_RATE = 22_050
        private const val UMXHQ_SAMPLE_RATE = 44_100
        private const val AUTOMIX_TMP_DIR_NAME = "automix_tmp"
        private const val HTTP_CONNECT_TIMEOUT_MS = 8_000
        private const val HTTP_READ_TIMEOUT_MS = 8_000
        private const val MAX_HTTP_PREFETCH_BYTES = 24L * 1024L * 1024L
        private const val MAX_HTTP_REDIRECTS = 5
        private val HTTP_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val SENSITIVE_REDIRECT_HEADERS = setOf(
            "authorization",
            "cookie",
            "x-emby-token",
            "x-mediabrowser-token",
        )
    }
}

/**
 * Coordinates Android on-device Automix ONNX analysis, SQLite `track_analysis` caching,
 * and beat-aligned transition cue selection with guaranteed plain-crossfade fallback.
 */
class AndroidAutomixEngine(
    private val gateway: SonataEngineGateway,
    private val ortRunner: OrtAutomixRunner = DefaultOrtAutomixRunner(),
    private val pcmDecoder: AutomixPcmDecoder = MediaCodecAutomixPcmDecoder(),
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
                reason = REASON_AWAITING_DURATION,
            )
        }

        val modelsStatus = runSuspendCatching { gateway.automixModelsStatus() }.getOrNull()
        val outAnalysis = resolveOrAnalyzeTrack(
            context = context,
            track = currentTrack,
            localUri = outgoingLocalUri,
            localPath = outgoingLocalPath,
            streamUrl = outgoingStreamUrl,
            headers = outgoingHeaders,
            isOutro = true,
            knownDurationSecs = outgoingDurationSecs,
            modelsStatus = modelsStatus,
        )
        val inAnalysis = resolveOrAnalyzeTrack(
            context = context,
            track = nextTrack,
            localUri = incomingLocalUri,
            localPath = incomingLocalPath,
            streamUrl = incomingStreamUrl,
            headers = incomingHeaders,
            isOutro = false,
            knownDurationSecs = incomingDurationSecs,
            modelsStatus = modelsStatus,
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

    private suspend fun resolveOrAnalyzeTrack(
        context: Context?,
        track: AndroidTrack,
        localUri: Uri?,
        localPath: String?,
        streamUrl: String?,
        headers: Map<String, String>,
        isOutro: Boolean,
        knownDurationSecs: Double?,
        modelsStatus: uniffi.sonata_android.AndroidAutomixModelsStatus?,
    ): AndroidTrackAnalysis? {
        val cached = runSuspendCatching {
            gateway.getCachedTrackAnalysis(track.id)
        }.getOrNull()

        val durationEstimate = knownDurationSecs
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: track.durationSecs?.toDouble()?.takeIf { it > 0.0 }
            ?: cached?.durationSecs
            ?: 0.0

        if (cached != null && cachedCoversWindow(cached, isOutro, durationEstimate)) {
            return cached
        }

        val effectivePath = localPath?.takeIf { it.isNotBlank() } ?: streamUrl?.takeIf { it.isNotBlank() }
        val effectiveUri = localUri ?: effectivePath?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val hasAudioSource = effectiveUri != null || !effectivePath.isNullOrBlank()
        if (modelsStatus == null || !modelsStatus.ready || !hasAudioSource) {
            return cached
        }

        val modelsDir = File(modelsStatus.modelsDir)
        val beatThisFile = File(modelsDir, BEAT_THIS_MODEL_FILENAME)
        val umxhqFile = File(modelsDir, UMXHQ_VOCALS_MODEL_FILENAME)
        if (!beatThisFile.isFile || !umxhqFile.isFile) {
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

        val fresh = runSuspendCatching {
            val monoLe = decoded.mono22050.toLittleEndianBytes()
            val mel = gateway.computeBeatThisMel(monoLe)
            if (mel.frames == 0u) error("Empty Beat This Mel spectrogram")

            val (beatLogits, downbeatLogits) = withContext(Dispatchers.Default) {
                ortRunner.runBeatThis(beatThisFile, mel)
            }
            val decodedBeats = gateway.decodeBeatThisActivations(beatLogits, downbeatLogits)

            val stereoLe = decoded.stereo44100.toLittleEndianBytes()
            val stft = gateway.computeUmxhqStftMag(stereoLe)
            if (stft.frames == 0u) error("Empty UMX-HQ STFT")

            val vocalsMag = withContext(Dispatchers.Default) {
                ortRunner.runUmxhqVocals(umxhqFile, stft)
            }
            val vocalActivity = gateway.computeVocalActivityEnvelope(
                mixMagLe = stft.data,
                vocalsMagLe = vocalsMag,
                frames = stft.frames,
                channels = stft.channels,
                freqBins = stft.freqBins,
                hopSecs = VOCAL_ACTIVITY_HOP_SECS,
            )
            val boundsAndRms = gateway.computeIntroOutroAndRms(
                monoPcm22050Le = monoLe,
                vocalActivity = vocalActivity,
                durationSecs = decoded.windowDurationSecs,
            )

            val rawAnalysis = AndroidTrackAnalysis(
                trackId = track.id,
                analysisVersion = AUTOMIX_ANALYSIS_VERSION,
                durationSecs = decoded.fullDurationSecs,
                bpm = decodedBeats.bpm,
                beatsSecs = decodedBeats.beatsSecs,
                downbeatsSecs = decodedBeats.downbeatsSecs,
                vocalActivity = vocalActivity,
                introEndSecs = boundsAndRms.introEndSecs,
                outroStartSecs = boundsAndRms.outroStartSecs,
                loudnessRmsDb = boundsAndRms.loudnessRmsDb,
                analyzedAt = System.currentTimeMillis() / 1000L,
            )
            val rebased = rebaseWindowAnalysis(
                analysis = rawAnalysis,
                windowStartSecs = decoded.windowStartSecs,
                fullDurationSecs = decoded.fullDurationSecs,
            )
            val finalAnalysis = if (cached != null && cached.analysisVersion == AUTOMIX_ANALYSIS_VERSION) {
                mergeTrackAnalyses(existing = cached, incoming = rebased, isOutro = isOutro)
            } else {
                rebased
            }
            gateway.saveTrackAnalysis(finalAnalysis)
            finalAnalysis
        }.getOrElse { err ->
            Log.w(TAG, "Automix analysis skipped for track=${track.id}: ${err.message}")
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
        private const val BEAT_THIS_MODEL_FILENAME = "beat_this_final0_q8.onnx"
        private const val UMXHQ_VOCALS_MODEL_FILENAME = "vocals_umxhq_int8.onnx"

        internal fun cachedCoversWindow(
            analysis: AndroidTrackAnalysis,
            isOutro: Boolean,
            durationSecs: Double,
        ): Boolean {
            if (analysis.analysisVersion != AUTOMIX_ANALYSIS_VERSION || analysis.beatsSecs.size < 2) {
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
                introEndSecs = analysis.introEndSecs?.plus(windowStartSecs),
                outroStartSecs = analysis.outroStartSecs?.plus(windowStartSecs),
            )
        }

        internal fun mergeTrackAnalyses(
            existing: AndroidTrackAnalysis,
            incoming: AndroidTrackAnalysis,
            isOutro: Boolean,
        ): AndroidTrackAnalysis {
            val mergedDuration = max(existing.durationSecs, incoming.durationSecs)
            val mergedBpm = existing.bpm ?: incoming.bpm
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
                    analyzedAt = incoming.analyzedAt,
                )
            }
        }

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
