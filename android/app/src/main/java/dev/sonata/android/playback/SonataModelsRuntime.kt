package dev.sonata.android.playback

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.runSuspendCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidAnchorScore
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidHfUpdateResult
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.min
import kotlin.math.sqrt

const val HF_KIND_CLAP_AUDIO = "clap_audio"
const val HF_KIND_BEAT_THIS = "beat_this"
const val HF_KIND_SILERO_VAD = "silero_vad"

const val CLAP_MODEL_FILENAME = "clap_htsat_unfused_audio_q8.onnx"
const val BEAT_THIS_MODEL_FILENAME = "beat_this_small0.onnx"
const val SILERO_VAD_MODEL_FILENAME = "silero_vad_int8.onnx"

const val CLAP_ANCHORS_BIN_FILENAME = "clap_anchors_fp16.bin"
const val CLAP_ANCHORS_JSON_FILENAME = "clap_anchors.json"

const val CLAP_MODEL_VERSION = 101u
const val BEAT_THIS_MODEL_VERSION = 201u
const val CLAP_EMBEDDING_DIM = 512

const val HF_STATUS_UP_TO_DATE = "up_to_date"
const val HF_STATUS_UPDATED = "updated"
const val HF_STATUS_INSTALLED = "installed"
const val HF_STATUS_SKIPPED_COOLDOWN = "skipped_cooldown"
const val HF_STATUS_FAILED = "failed"

const val SILERO_SAMPLE_RATE = 16_000L
const val SILERO_CHUNK_SAMPLES = 512
const val SILERO_CONTEXT_SAMPLES = 64
const val SILERO_STATE_SIZE = 2 * 1 * 128

private const val SONATA_MODELS_TAG = "SonataModelsRuntime"

fun hfModelsDir(context: Context): File = File(context.cacheDir, "sonata/automix_models")

fun List<AndroidHfModelStatus>.statusFor(kind: String): AndroidHfModelStatus? =
    firstOrNull { it.kind == kind }

/**
 * Returns the verified on-disk ONNX model [File] for [kind] independently of whether the other
 * Hugging Face models are installed or verified.
 */
fun List<AndroidHfModelStatus>.verifiedFileFor(modelsDir: File, kind: String): File? {
    val entry = firstOrNull { it.kind == kind && it.installed && it.verified }
    if (entry == null) {
        val raw = firstOrNull { it.kind == kind }
        Log.w(
            SONATA_MODELS_TAG,
            "Model unavailable kind=$kind installed=${raw?.installed} verified=${raw?.verified} dir=${modelsDir.absolutePath} err=${raw?.error}",
        )
        return null
    }
    val file = File(modelsDir, entry.filename)
    if (!file.isFile) {
        Log.w(
            SONATA_MODELS_TAG,
            "Model missing on disk kind=$kind expected=${file.absolutePath} exists=${file.exists()}",
        )
        return null
    }
    return file
}

data class BeatThisLogits(
    val beatLogits: List<Float>,
    val downbeatLogits: List<Float>,
)

interface SonataModelsRunner {
    suspend fun runClapAudio(
        modelFile: File,
        inputFeatures: FloatArray,
        frames: Int,
        nMels: Int,
    ): FloatArray

    suspend fun runBeatThis(
        modelFile: File,
        mel: FloatArray,
        frames: Int,
        nMels: Int,
    ): BeatThisLogits

    suspend fun runSileroVad(
        modelFile: File,
        mono16k: FloatArray,
    ): FloatArray

    suspend fun unloadModel(kind: String) = Unit

    suspend fun unloadAll() = Unit
}

/**
 * Single process-wide owner for Sonata's three direct Hugging Face ONNX models:
 * - **CLAP Audio** (`clap_htsat_unfused_audio_q8.onnx`, Apache-2.0)
 * - **Beat This! small0** (`beat_this_small0.onnx`, MIT)
 * - **Silero VAD** (`silero_vad_int8.onnx`, MIT)
 *
 * Reuses one [OrtEnvironment], caches one [OrtSession] per model behind per-model [Mutex] locks,
 * inspects input/output names dynamically to stay resilient across HF auto-updates, and supports
 * safe [unloadModel]/[unloadAll] so swapped model files are reloaded lazily on next inference.
 */
class SonataOnnxModelOwner : SonataModelsRunner, Closeable {
    private val envLock = Any()
    @Volatile
    private var env: OrtEnvironment? = null

    private val clapMutex = Mutex()
    private val beatThisMutex = Mutex()
    private val sileroVadMutex = Mutex()
    private val anchorsLock = Any()

    private var clapSession: OrtSession? = null
    private var clapPath: String? = null
    private var clapLastModified: Long = -1L

    private var beatThisSession: OrtSession? = null
    private var beatThisPath: String? = null
    private var beatThisLastModified: Long = -1L

    private var sileroVadSession: OrtSession? = null
    private var sileroVadPath: String? = null
    private var sileroVadLastModified: Long = -1L

    private data class CachedClapAnchors(
        val modelsDirPath: String,
        val binLastModified: Long,
        val jsonLastModified: Long,
        val labels: List<String>,
        val vectors: FloatArray,
        val dim: Int,
    )

    private var cachedAnchors: CachedClapAnchors? = null

    private fun getOrCreateEnv(): OrtEnvironment {
        env?.let { return it }
        return synchronized(envLock) {
            env ?: OrtEnvironment.getEnvironment().also { env = it }
        }
    }

    private fun createSession(kind: String, modelFile: File): OrtSession {
        require(modelFile.isFile) { "Missing ONNX model file: ${modelFile.name}" }
        val runtimeEnv = getOrCreateEnv()
        return OrtSession.SessionOptions().use { opts ->
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setMemoryPatternOptimization(true)
            opts.setIntraOpNumThreads(ORT_INTRA_THREADS)
            dev.sonata.android.data.runCatchingUnit {
                opts.addXnnpack(mapOf("intra_op_num_threads" to ORT_INTRA_THREADS.toString()))
            }
            runtimeEnv.createSession(modelFile.absolutePath, opts).also {
                Log.i(TAG, "Loaded ONNX session kind=$kind file=${modelFile.absolutePath} bytes=${modelFile.length()}")
            }
        }
    }

    private fun shouldReloadSession(
        existing: OrtSession?,
        cachedPath: String?,
        cachedMtime: Long,
        modelFile: File,
    ): Boolean {
        if (existing == null) return true
        return cachedPath != modelFile.absolutePath || cachedMtime != modelFile.lastModified()
    }

    override suspend fun runClapAudio(
        modelFile: File,
        inputFeatures: FloatArray,
        frames: Int,
        nMels: Int,
    ): FloatArray = clapMutex.withLock {
        withContext(Dispatchers.Default) {
            require(frames > 0 && nMels > 0) { "Invalid CLAP feature shape: frames=$frames nMels=$nMels" }
            require(inputFeatures.size >= frames * nMels) {
                "CLAP inputFeatures too small: got ${inputFeatures.size}, need ${frames * nMels}"
            }
            val session = if (shouldReloadSession(clapSession, clapPath, clapLastModified, modelFile)) {
                dev.sonata.android.data.runCatchingUnit { clapSession?.close() }
                createSession(HF_KIND_CLAP_AUDIO, modelFile).also {
                    clapSession = it
                    clapPath = modelFile.absolutePath
                    clapLastModified = modelFile.lastModified()
                }
            } else {
                clapSession!!
            }

            val runtimeEnv = getOrCreateEnv()
            val inputNames = session.inputNames.toList()
            require(inputNames.isNotEmpty()) { "CLAP model exposes no inputs" }
            val primaryInputName = inputNames.firstOrNull { name ->
                val lower = name.lowercase()
                lower.contains("input_features") || lower.contains("feature") || lower.contains("mel") || lower.contains("audio")
            } ?: inputNames.first()

            val primaryInfo = (session.inputInfo[primaryInputName]?.info as? TensorInfo)
            val expectedRank = primaryInfo?.shape?.size ?: 4
            val featureSlice = if (inputFeatures.size == frames * nMels) {
                inputFeatures
            } else {
                inputFeatures.copyOf(frames * nMels)
            }
            val shape = when (expectedRank) {
                4 -> longArrayOf(1L, 1L, frames.toLong(), nMels.toLong())
                3 -> longArrayOf(1L, frames.toLong(), nMels.toLong())
                else -> longArrayOf(1L, 1L, frames.toLong(), nMels.toLong())
            }

            val tensorsToClose = ArrayList<OnnxTensor>(2)
            try {
                val feeds = LinkedHashMap<String, OnnxTensor>()
                val featureTensor = OnnxTensor.createTensor(
                    runtimeEnv,
                    FloatBuffer.wrap(featureSlice),
                    shape,
                )
                tensorsToClose.add(featureTensor)
                feeds[primaryInputName] = featureTensor

                for (name in inputNames) {
                    if (name == primaryInputName) continue
                    val lower = name.lowercase()
                    if (lower.contains("longer")) {
                        val longerInfo = session.inputInfo[name]?.info as? TensorInfo
                        val longerShape = if (longerInfo?.shape?.isEmpty() == true) {
                            longArrayOf()
                        } else {
                            longArrayOf(1L)
                        }
                        val longerTensor = if (longerShape.isEmpty()) {
                            OnnxTensor.createTensor(runtimeEnv, false)
                        } else {
                            OnnxTensor.createTensor(runtimeEnv, booleanArrayOf(false))
                        }
                        tensorsToClose.add(longerTensor)
                        feeds[name] = longerTensor
                    }
                }

                session.run(feeds).use { results ->
                    val outputNames = session.outputNames.toList()
                    val preferredName = outputNames.firstOrNull { name ->
                        val lower = name.lowercase()
                        lower.contains("audio_embeds") || lower.contains("embed") || lower.contains("pooler")
                    } ?: outputNames.firstOrNull()
                    val tensor = (preferredName?.let { results.get(it).orElse(null) } as? OnnxTensor)
                        ?: (results[0] as? OnnxTensor)
                        ?: error("CLAP output is not a float tensor")
                    val fb = tensor.floatBuffer
                    val raw = FloatArray(fb.remaining())
                    fb.get(raw)
                    require(raw.isNotEmpty()) { "CLAP produced an empty embedding" }
                    val embedding = if (raw.size == CLAP_EMBEDDING_DIM) {
                        raw
                    } else if (raw.size > CLAP_EMBEDDING_DIM && raw.size % CLAP_EMBEDDING_DIM == 0) {
                        raw.copyOf(CLAP_EMBEDDING_DIM)
                    } else {
                        raw
                    }
                    l2NormalizeInPlace(embedding)
                    embedding
                }
            } finally {
                tensorsToClose.forEach { tensor -> dev.sonata.android.data.runCatchingUnit { tensor.close() } }
            }
        }
    }

    override suspend fun runBeatThis(
        modelFile: File,
        mel: FloatArray,
        frames: Int,
        nMels: Int,
    ): BeatThisLogits = beatThisMutex.withLock {
        withContext(Dispatchers.Default) {
            require(frames > 0 && nMels > 0) { "Invalid Beat This! mel shape: frames=$frames nMels=$nMels" }
            require(mel.size >= frames * nMels) {
                "Beat This! mel buffer too small: got ${mel.size}, need ${frames * nMels}"
            }
            val session = if (shouldReloadSession(beatThisSession, beatThisPath, beatThisLastModified, modelFile)) {
                dev.sonata.android.data.runCatchingUnit { beatThisSession?.close() }
                createSession(HF_KIND_BEAT_THIS, modelFile).also {
                    beatThisSession = it
                    beatThisPath = modelFile.absolutePath
                    beatThisLastModified = modelFile.lastModified()
                }
            } else {
                beatThisSession!!
            }

            val runtimeEnv = getOrCreateEnv()
            val inputNames = session.inputNames.toList()
            require(inputNames.isNotEmpty()) { "Beat This! model exposes no inputs" }
            val inputName = inputNames.firstOrNull { name ->
                val lower = name.lowercase()
                lower.contains("spect") || lower.contains("mel") || lower.contains("input")
            } ?: inputNames.first()

            val inputInfo = session.inputInfo[inputName]?.info as? TensorInfo
            val shape = when (inputInfo?.shape?.size) {
                4 -> longArrayOf(1L, 1L, frames.toLong(), nMels.toLong())
                else -> longArrayOf(1L, frames.toLong(), nMels.toLong())
            }
            val melSlice = if (mel.size == frames * nMels) mel else mel.copyOf(frames * nMels)

            OnnxTensor.createTensor(runtimeEnv, FloatBuffer.wrap(melSlice), shape).use { inputTensor ->
                session.run(mapOf(inputName to inputTensor)).use { results ->
                    val outputNames = session.outputNames.toList()
                    if (outputNames.size >= 2) {
                        val beatName = outputNames.firstOrNull { name ->
                            val lower = name.lowercase()
                            lower.contains("beat") && !lower.contains("down")
                        } ?: outputNames[0]
                        val downbeatName = outputNames.firstOrNull { name ->
                            val lower = name.lowercase()
                            lower.contains("downbeat") || (lower.contains("down") && lower.contains("beat"))
                        } ?: outputNames.firstOrNull { it != beatName } ?: outputNames[1]
                        val beats = extractFloatListByNameOrIndex(results, beatName, 0, "beat")
                        val downbeats = extractFloatListByNameOrIndex(results, downbeatName, 1, "downbeat")
                        BeatThisLogits(beatLogits = beats, downbeatLogits = downbeats)
                    } else {
                        val tensor = (results[0] as? OnnxTensor)
                            ?: error("Beat This! output is not a float tensor")
                        val outShape = tensor.info.shape
                        val fb = tensor.floatBuffer
                        val flat = FloatArray(fb.remaining())
                        fb.get(flat)
                        if (outShape.isNotEmpty() && outShape.last() == 2L && flat.size % 2 == 0) {
                            val t = flat.size / 2
                            val beats = ArrayList<Float>(t)
                            val downbeats = ArrayList<Float>(t)
                            var idx = 0
                            while (idx < flat.size) {
                                beats.add(flat[idx])
                                downbeats.add(flat[idx + 1])
                                idx += 2
                            }
                            BeatThisLogits(beatLogits = beats, downbeatLogits = downbeats)
                        } else {
                            BeatThisLogits(beatLogits = flat.toList(), downbeatLogits = emptyList())
                        }
                    }
                }
            }
        }
    }

    override suspend fun runSileroVad(
        modelFile: File,
        mono16k: FloatArray,
    ): FloatArray = sileroVadMutex.withLock {
        withContext(Dispatchers.Default) {
            if (mono16k.isEmpty()) return@withContext FloatArray(0)
            val session = if (shouldReloadSession(sileroVadSession, sileroVadPath, sileroVadLastModified, modelFile)) {
                dev.sonata.android.data.runCatchingUnit { sileroVadSession?.close() }
                createSession(HF_KIND_SILERO_VAD, modelFile).also {
                    sileroVadSession = it
                    sileroVadPath = modelFile.absolutePath
                    sileroVadLastModified = modelFile.lastModified()
                }
            } else {
                sileroVadSession!!
            }

            val runtimeEnv = getOrCreateEnv()
            val inputNames = session.inputNames.toList()
            val outputNames = session.outputNames.toList()
            val inputName = inputNames.firstOrNull { it.equals("input", ignoreCase = true) }
                ?: inputNames.first()
            val stateName = inputNames.firstOrNull { it.equals("state", ignoreCase = true) }
                ?: inputNames.firstOrNull { it.lowercase().contains("state") }
                ?: "state"
            val srName = inputNames.firstOrNull { it.equals("sr", ignoreCase = true) }
                ?: inputNames.firstOrNull { it.lowercase().contains("rate") }
                ?: "sr"
            val stateOutName = outputNames.firstOrNull { it.equals("stateN", ignoreCase = true) }
                ?: outputNames.firstOrNull { it.lowercase().contains("state") }

            val srInfo = session.inputInfo[srName]?.info as? TensorInfo
            val srIsScalar = srInfo?.shape?.isEmpty() == true
            val stateOutExists = stateName in inputNames && srName in inputNames
            require(stateOutExists) {
                "Unsupported Silero VAD input schema (expected input/state/sr, got $inputNames)"
            }

            val chunkCount = (mono16k.size + SILERO_CHUNK_SAMPLES - 1) / SILERO_CHUNK_SAMPLES
            val probs = FloatArray(chunkCount)
            val context = FloatArray(SILERO_CONTEXT_SAMPLES)
            val state = FloatArray(SILERO_STATE_SIZE)
            val frameInput = FloatArray(SILERO_CONTEXT_SAMPLES + SILERO_CHUNK_SAMPLES)
            val inputShape = longArrayOf(1L, frameInput.size.toLong())
            val stateShape = longArrayOf(2L, 1L, 128L)

            val srTensor = if (srIsScalar) {
                OnnxTensor.createTensor(runtimeEnv, SILERO_SAMPLE_RATE)
            } else {
                OnnxTensor.createTensor(
                    runtimeEnv,
                    LongBuffer.wrap(longArrayOf(SILERO_SAMPLE_RATE)),
                    longArrayOf(1L),
                )
            }

            srTensor.use { sr ->
                for (chunkIdx in 0 until chunkCount) {
                    val start = chunkIdx * SILERO_CHUNK_SAMPLES
                    val available = min(SILERO_CHUNK_SAMPLES, mono16k.size - start)
                    System.arraycopy(context, 0, frameInput, 0, SILERO_CONTEXT_SAMPLES)
                    System.arraycopy(mono16k, start, frameInput, SILERO_CONTEXT_SAMPLES, available)
                    if (available < SILERO_CHUNK_SAMPLES) {
                        java.util.Arrays.fill(
                            frameInput,
                            SILERO_CONTEXT_SAMPLES + available,
                            frameInput.size,
                            0f,
                        )
                    }

                    OnnxTensor.createTensor(runtimeEnv, FloatBuffer.wrap(frameInput), inputShape).use { inTensor ->
                        OnnxTensor.createTensor(runtimeEnv, FloatBuffer.wrap(state), stateShape).use { stateTensor ->
                            val feeds = mapOf(
                                inputName to inTensor,
                                stateName to stateTensor,
                                srName to sr,
                            )
                            session.run(feeds).use { results ->
                                val probTensor = (results[0] as? OnnxTensor)
                                    ?: error("Silero VAD probability output is not a float tensor")
                                val pBuf = probTensor.floatBuffer
                                probs[chunkIdx] = if (pBuf.remaining() > 0) {
                                    val p = pBuf.get()
                                    if (p.isFinite()) p.coerceIn(0f, 1f) else 0f
                                } else {
                                    0f
                                }

                                val nextStateTensor = (stateOutName?.let { results.get(it).orElse(null) } as? OnnxTensor)
                                    ?: if (results.size() > 1) results[1] as? OnnxTensor else null
                                if (nextStateTensor != null) {
                                    val sBuf = nextStateTensor.floatBuffer
                                    val toCopy = min(sBuf.remaining(), state.size)
                                    sBuf.get(state, 0, toCopy)
                                }
                            }
                        }
                    }

                    // Roll the final 64 samples of this 512-sample chunk into context for the next chunk.
                    System.arraycopy(
                        frameInput,
                        SILERO_CONTEXT_SAMPLES + SILERO_CHUNK_SAMPLES - SILERO_CONTEXT_SAMPLES,
                        context,
                        0,
                        SILERO_CONTEXT_SAMPLES,
                    )
                }
            }
            probs
        }
    }

    /**
     * Scores a normalized CLAP embedding against optional `clap_anchors_fp16.bin` +
     * `clap_anchors.json` files inside [modelsDir]. Gracefully returns an empty list if
     * anchor files are absent, unreadable, or dimensionally mismatched.
     */
    fun scoreClapAnchors(
        modelsDir: File?,
        embedding: FloatArray,
        topK: Int = 12,
    ): List<AndroidAnchorScore> {
        if (modelsDir == null || embedding.isEmpty() || topK <= 0) return emptyList()
        val anchors = loadAnchorsIfAvailable(modelsDir) ?: return emptyList()
        if (anchors.dim != embedding.size) return emptyList()

        val count = anchors.labels.size
        val scores = ArrayList<AndroidAnchorScore>(count)
        var embNormSq = 0.0
        for (v in embedding) embNormSq += v.toDouble() * v.toDouble()
        val embNorm = sqrt(embNormSq)
        if (embNorm <= 1e-12) return emptyList()

        for (row in 0 until count) {
            val base = row * anchors.dim
            var dot = 0.0
            var rowNormSq = 0.0
            for (d in 0 until anchors.dim) {
                val a = anchors.vectors[base + d].toDouble()
                val e = embedding[d].toDouble()
                dot += a * e
                rowNormSq += a * a
            }
            val denom = embNorm * sqrt(rowNormSq)
            val sim = if (denom > 1e-12) (dot / denom).toFloat() else 0f
            if (sim.isFinite()) {
                scores.add(AndroidAnchorScore(label = anchors.labels[row], score = sim))
            }
        }
        scores.sortByDescending { it.score }
        return if (scores.size <= topK) scores else scores.subList(0, topK).toList()
    }

    private fun loadAnchorsIfAvailable(modelsDir: File): CachedClapAnchors? {
        val binFile = File(modelsDir, CLAP_ANCHORS_BIN_FILENAME)
        val jsonFile = File(modelsDir, CLAP_ANCHORS_JSON_FILENAME)
        if (!binFile.isFile || !jsonFile.isFile) return null
        val binMtime = binFile.lastModified()
        val jsonMtime = jsonFile.lastModified()
        synchronized(anchorsLock) {
            val existing = cachedAnchors
            if (existing != null &&
                existing.modelsDirPath == modelsDir.absolutePath &&
                existing.binLastModified == binMtime &&
                existing.jsonLastModified == jsonMtime
            ) {
                return existing
            }
            val parsed = runCatching {
                val rawJson = jsonFile.readText(Charsets.UTF_8).trim()
                val jsonArray = when {
                    rawJson.startsWith("[") -> JSONArray(rawJson)
                    rawJson.startsWith("{") -> {
                        val obj = JSONObject(rawJson)
                        obj.optJSONArray("anchors") ?: obj.optJSONArray("labels")
                    }
                    else -> null
                } ?: return@runCatching null
                val labels = ArrayList<String>(jsonArray.length())
                for (i in 0 until jsonArray.length()) {
                    val label = jsonArray.optString(i, "").trim()
                    if (label.isEmpty()) return@runCatching null
                    labels.add(label)
                }
                if (labels.isEmpty()) return@runCatching null

                val bytes = binFile.readBytes()
                val totalHalfs = bytes.size / 2
                if (bytes.size % 2 != 0 || totalHalfs == 0 || totalHalfs % labels.size != 0) {
                    return@runCatching null
                }
                val dim = totalHalfs / labels.size
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val floats = FloatArray(totalHalfs) { halfToFloat(buf.short.toInt() and 0xFFFF) }
                CachedClapAnchors(
                    modelsDirPath = modelsDir.absolutePath,
                    binLastModified = binMtime,
                    jsonLastModified = jsonMtime,
                    labels = labels,
                    vectors = floats,
                    dim = dim,
                )
            }.onFailure { err ->
                Log.w(TAG, "Ignoring unreadable CLAP anchors: ${err.message}")
            }.getOrNull()
            cachedAnchors = parsed
            return parsed
        }
    }

    override suspend fun unloadModel(kind: String) {
        when (kind) {
            HF_KIND_CLAP_AUDIO -> clapMutex.withLock {
                dev.sonata.android.data.runCatchingUnit { clapSession?.close() }
                clapSession = null
                clapPath = null
                clapLastModified = -1L
                synchronized(anchorsLock) { cachedAnchors = null }
            }
            HF_KIND_BEAT_THIS -> beatThisMutex.withLock {
                dev.sonata.android.data.runCatchingUnit { beatThisSession?.close() }
                beatThisSession = null
                beatThisPath = null
                beatThisLastModified = -1L
            }
            HF_KIND_SILERO_VAD -> sileroVadMutex.withLock {
                dev.sonata.android.data.runCatchingUnit { sileroVadSession?.close() }
                sileroVadSession = null
                sileroVadPath = null
                sileroVadLastModified = -1L
            }
        }
    }

    override suspend fun unloadAll() {
        unloadModel(HF_KIND_CLAP_AUDIO)
        unloadModel(HF_KIND_BEAT_THIS)
        unloadModel(HF_KIND_SILERO_VAD)
    }

    override fun close() {
        dev.sonata.android.data.runCatchingUnit { clapSession?.close() }
        dev.sonata.android.data.runCatchingUnit { beatThisSession?.close() }
        dev.sonata.android.data.runCatchingUnit { sileroVadSession?.close() }
        clapSession = null
        beatThisSession = null
        sileroVadSession = null
        clapPath = null
        beatThisPath = null
        sileroVadPath = null
        clapLastModified = -1L
        beatThisLastModified = -1L
        sileroVadLastModified = -1L
        synchronized(anchorsLock) { cachedAnchors = null }
    }

    private fun extractFloatListByNameOrIndex(
        results: OrtSession.Result,
        name: String,
        fallbackIndex: Int,
        label: String,
    ): List<Float> {
        val tensor = (results.get(name).orElse(null) as? OnnxTensor)
            ?: (if (fallbackIndex < results.size()) results[fallbackIndex] as? OnnxTensor else null)
            ?: error("ONNX output '$label' is not a float tensor")
        val fb = tensor.floatBuffer
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out.toList()
    }

    companion object {
        private const val TAG = "SonataOnnxModelOwner"
        private const val ORT_INTRA_THREADS = 2
        val shared = SonataOnnxModelOwner()

        internal fun l2NormalizeInPlace(vec: FloatArray) {
            var sumSq = 0.0
            for (v in vec) sumSq += v.toDouble() * v.toDouble()
            val norm = sqrt(sumSq)
            if (norm > 1e-12 && norm.isFinite()) {
                val inv = (1.0 / norm).toFloat()
                for (i in vec.indices) vec[i] *= inv
            }
        }

        internal fun halfToFloat(halfBits: Int): Float {
            val sign = (halfBits ushr 15) and 0x1
            val exp = (halfBits ushr 10) and 0x1F
            val mant = halfBits and 0x3FF
            val bits = when (exp) {
                0 -> {
                    if (mant == 0) {
                        sign shl 31
                    } else {
                        var e = -1
                        var m = mant
                        while ((m and 0x400) == 0) {
                            m = m shl 1
                            e -= 1
                        }
                        m = m and 0x3FF
                        val fExp = (e + 1 + 127 - 15) shl 23
                        (sign shl 31) or fExp or (m shl 13)
                    }
                }
                31 -> (sign shl 31) or 0x7F800000 or (mant shl 13)
                else -> (sign shl 31) or ((exp + 127 - 15) shl 23) or (mant shl 13)
            }
            return Float.fromBits(bits)
        }
    }
}

/**
 * Coordinates legacy model cleanup and direct Hugging Face ONNX status/update checks.
 * Never copies bundled assets from `assets/models/`.
 */
object SonataHfModelsManager {
    private const val TAG = "SonataHfModelsManager"
    private val syncMutex = Mutex()

    suspend fun refreshStatus(
        gateway: AutomixGateway,
        verifyHashes: Boolean = false,
    ): List<AndroidHfModelStatus> = withContext(Dispatchers.IO) {
        runSuspendCatching { gateway.getHfModelsStatus(verifyHashes = verifyHashes) }
            .onFailure { err -> Log.w(TAG, "HF model status query failed: ${err.message}") }
            .getOrDefault(emptyList())
    }

    suspend fun syncAndUnloadUpdated(
        gateway: AutomixGateway,
        force: Boolean = false,
        runner: SonataModelsRunner = SonataOnnxModelOwner.shared,
    ): List<AndroidHfUpdateResult> = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val results = runSuspendCatching { gateway.syncHfModels(force = force) }
                .onFailure { err -> Log.w(TAG, "HF model sync failed: ${err.message}") }
                .getOrDefault(emptyList())
            for (result in results) {
                if (result.status == HF_STATUS_UPDATED || result.status == HF_STATUS_INSTALLED) {
                    runner.unloadModel(result.kind)
                }
            }
            results
        }
    }

    suspend fun downloadOrUpdateAndUnload(
        gateway: AutomixGateway,
        kind: String,
        force: Boolean = false,
        runner: SonataModelsRunner = SonataOnnxModelOwner.shared,
    ): AndroidHfUpdateResult? = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val result = runSuspendCatching { gateway.downloadOrUpdateHfModel(kind = kind, force = force) }
                .onFailure { err -> Log.w(TAG, "HF model update failed for $kind: ${err.message}") }
                .getOrNull()
            if (result != null && (result.status == HF_STATUS_UPDATED || result.status == HF_STATUS_INSTALLED)) {
                runner.unloadModel(result.kind)
            }
            result
        }
    }
}
