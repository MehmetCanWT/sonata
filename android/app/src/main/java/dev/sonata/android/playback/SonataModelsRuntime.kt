package dev.sonata.android.playback

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.runSuspendCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidMotifAnalysis
import uniffi.sonata_android.AndroidSonataMel
import uniffi.sonata_android.AndroidSonataModelKind
import uniffi.sonata_android.AndroidSonataModelsStatus
import uniffi.sonata_android.AndroidVerseMel
import java.io.Closeable
import java.io.File

const val MOTIF_MODEL_FILENAME = "sonata_motif_v2_fp16.onnx"
const val CADENCE_MODEL_FILENAME = "sonata_cadence_v2_fp16.onnx"
const val VERSE_MODEL_FILENAME = "sonata_verse_v1_q8_matmul.onnx"
const val MOTIF_MODEL_VERSION = 2u
const val CADENCE_MODEL_VERSION = 2u
const val VERSE_MODEL_VERSION = 1u

/**
 * Returns the verified on-disk ONNX model [File] for [kind] independently of whether the other
 * bundled models are present or verified.
 */
fun AndroidSonataModelsStatus.verifiedFileFor(kind: AndroidSonataModelKind): File? {
    val entry = models.firstOrNull { it.kind == kind && it.verified } ?: return null
    val file = File(entry.path)
    return file.takeIf { it.isFile }
}

data class CadenceInferenceResult(
    val vocalActivity: List<Float>,
    val sectionEnergy: List<Float>,
    val camelotProbs: List<Float>,
    val beatLogits: List<Float> = emptyList(),
    val downbeatLogits: List<Float> = emptyList(),
    val tempoProbs: List<Float> = emptyList(),
    val loudnessLufs: List<Float> = emptyList(),
)

data class VerseInferenceResult(
    val logProbs: List<Float>,
    val outFrames: Int,
)

interface SonataModelsRunner {
    suspend fun runMotif(modelFile: File, mel: AndroidSonataMel): AndroidMotifAnalysis
    suspend fun runCadence(modelFile: File, mel: AndroidSonataMel): CadenceInferenceResult
    suspend fun runVerse(modelFile: File, mel16k: AndroidVerseMel): VerseInferenceResult
    suspend fun runVerseChunked(modelFile: File, mel16k: AndroidVerseMel): VerseInferenceResult =
        runVerse(modelFile, mel16k)
}

/**
 * Single process-wide owner for Sonata's three embedded ONNX models (`Motif v2`, `Cadence v1`,
 * `Verse v1`). Reuses one [OrtEnvironment], caches one [OrtSession] per model behind per-model
 * [Mutex] locks (one queue authority per model), validates tensor shapes strictly, and runs
 * inference off UI / main threads.
 */
class SonataOnnxModelOwner : SonataModelsRunner, Closeable {
    private val envLock = Any()
    @Volatile
    private var env: OrtEnvironment? = null

    private val motifMutex = Mutex()
    private val cadenceMutex = Mutex()
    private val verseMutex = Mutex()

    private var motifSession: OrtSession? = null
    private var motifPath: String? = null
    private var cadenceSession: OrtSession? = null
    private var cadencePath: String? = null
    private var verseSession: OrtSession? = null
    private var versePath: String? = null

    private fun getOrCreateEnv(): OrtEnvironment {
        env?.let { return it }
        return synchronized(envLock) {
            env ?: OrtEnvironment.getEnvironment().also { env = it }
        }
    }

    private fun createSession(modelFile: File): OrtSession {
        require(modelFile.isFile) { "Missing ONNX model file: ${modelFile.name}" }
        val runtimeEnv = getOrCreateEnv()
        return OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(ORT_INTRA_THREADS)
            runtimeEnv.createSession(modelFile.absolutePath, opts)
        }
    }

    override suspend fun runMotif(
        modelFile: File,
        mel: AndroidSonataMel,
    ): AndroidMotifAnalysis = motifMutex.withLock {
        withContext(Dispatchers.Default) {
            require(mel.frames > 0u && mel.nMels == 128u) { "Invalid Motif mel shape" }
            val session = if (motifSession != null && motifPath == modelFile.absolutePath) {
                motifSession!!
            } else {
                motifSession?.close()
                createSession(modelFile).also {
                    motifSession = it
                    motifPath = modelFile.absolutePath
                }
            }
            val runtimeEnv = getOrCreateEnv()
            val shape = longArrayOf(1L, mel.frames.toLong(), mel.nMels.toLong())
            OnnxTensor.createTensor(runtimeEnv, mel.data.asLittleEndianFloatBuffer(), shape)
                .use { inputTensor ->
                    session.run(mapOf("mel" to inputTensor)).use { results ->
                        val embedding = extractFloatList(results, 0, "embedding")
                        val moods = extractFloatList(results, 1, "mood_scores")
                        val genres = extractFloatList(results, 2, "genre_scores")
                        require(embedding.size == 64) { "Motif embedding must have 64 values" }
                        require(moods.size == 4) { "Motif mood_scores must have 4 values" }
                        require(genres.size == 20) { "Motif genre_scores must have 20 values" }
                        AndroidMotifAnalysis(
                            modelVersion = MOTIF_MODEL_VERSION,
                            embedding = embedding,
                            moodScores = moods,
                            genreScores = genres,
                        )
                    }
                }
        }
    }

    override suspend fun runCadence(
        modelFile: File,
        mel: AndroidSonataMel,
    ): CadenceInferenceResult = cadenceMutex.withLock {
        withContext(Dispatchers.Default) {
            require(mel.frames > 0u && mel.nMels == 128u) { "Invalid Cadence mel shape" }
            val session = if (cadenceSession != null && cadencePath == modelFile.absolutePath) {
                cadenceSession!!
            } else {
                cadenceSession?.close()
                createSession(modelFile).also {
                    cadenceSession = it
                    cadencePath = modelFile.absolutePath
                }
            }
            val runtimeEnv = getOrCreateEnv()
            val shape = longArrayOf(1L, mel.frames.toLong(), mel.nMels.toLong())
            OnnxTensor.createTensor(runtimeEnv, mel.data.asLittleEndianFloatBuffer(), shape)
                .use { inputTensor ->
                    session.run(mapOf("mel" to inputTensor)).use { results ->
                        val vocal = extractFloatList(results, 0, "vocal_activity")
                        val energy = extractFloatList(results, 1, "section_energy")
                        val camelot = extractFloatList(results, 2, "camelot_probs")
                        require(camelot.size == 24) { "Cadence camelot_probs must have 24 values" }
                        val hasV2Heads = results.size() >= 7
                        val beatLogits = if (hasV2Heads) extractFloatList(results, 3, "beat_logits") else emptyList()
                        val downbeatLogits = if (hasV2Heads) extractFloatList(results, 4, "downbeat_logits") else emptyList()
                        val tempoProbs = if (hasV2Heads) {
                            extractFloatList(results, 5, "tempo_probs").also {
                                require(it.size == 181) { "Cadence tempo_probs must have 181 values" }
                            }
                        } else {
                            emptyList()
                        }
                        val loudnessLufs = if (hasV2Heads) extractFloatList(results, 6, "loudness_lufs") else emptyList()
                        CadenceInferenceResult(
                            vocalActivity = vocal,
                            sectionEnergy = energy,
                            camelotProbs = camelot,
                            beatLogits = beatLogits,
                            downbeatLogits = downbeatLogits,
                            tempoProbs = tempoProbs,
                            loudnessLufs = loudnessLufs,
                        )
                    }
                }
        }
    }

    override suspend fun runVerse(
        modelFile: File,
        mel16k: AndroidVerseMel,
    ): VerseInferenceResult = verseMutex.withLock {
        withContext(Dispatchers.Default) {
            require(mel16k.frames > 0u && mel16k.nMels == 80u) { "Invalid Verse mel shape" }
            val session = if (verseSession != null && versePath == modelFile.absolutePath) {
                verseSession!!
            } else {
                verseSession?.close()
                createSession(modelFile).also {
                    verseSession = it
                    versePath = modelFile.absolutePath
                }
            }
            val runtimeEnv = getOrCreateEnv()
            val shape = longArrayOf(1L, mel16k.frames.toLong(), mel16k.nMels.toLong())
            OnnxTensor.createTensor(runtimeEnv, mel16k.data.asLittleEndianFloatBuffer(), shape)
                .use { inputTensor ->
                    session.run(mapOf("mel_16k" to inputTensor)).use { results ->
                        val tensor = (results[0] as? OnnxTensor)
                            ?: error("Verse log_probs output is not a float tensor")
                        val outShape = tensor.info.shape
                        require(outShape.size == 3 && outShape[2] == 29L) {
                            "Unexpected Verse output shape: ${outShape.contentToString()}"
                        }
                        val outFrames = outShape[1].toInt()
                        val fb = tensor.floatBuffer
                        val arr = FloatArray(fb.remaining())
                        fb.get(arr)
                        VerseInferenceResult(
                            logProbs = arr.toList(),
                            outFrames = outFrames,
                        )
                    }
                }
        }
    }

    override suspend fun runVerseChunked(
        modelFile: File,
        mel16k: AndroidVerseMel,
    ): VerseInferenceResult {
        val totalFrames = mel16k.frames.toInt()
        val nMels = mel16k.nMels.toInt()
        if (totalFrames <= VERSE_MAX_WINDOW_FRAMES || nMels <= 0) {
            return runVerse(modelFile, mel16k)
        }
        val bytesPerFrame = nMels * 4
        val mergedLogProbs = ArrayList<Float>()
        var mergedOutFrames = 0
        var startFrame = 0
        while (startFrame < totalFrames) {
            val endFrame = (startFrame + VERSE_MAX_WINDOW_FRAMES).coerceAtMost(totalFrames)
            val chunkFrames = endFrame - startFrame
            if (chunkFrames < VERSE_MIN_CHUNK_FRAMES) break
            val fromByte = startFrame * bytesPerFrame
            val toByte = (endFrame * bytesPerFrame).coerceAtMost(mel16k.data.size)
            if (fromByte >= toByte) break
            val chunkSlice = mel16k.data.copyOfRange(fromByte, toByte)
            val chunkResult = runVerse(
                modelFile,
                AndroidVerseMel(
                    frames = chunkFrames.toUInt(),
                    nMels = mel16k.nMels,
                    data = chunkSlice,
                ),
            )
            mergedLogProbs.addAll(chunkResult.logProbs)
            mergedOutFrames += chunkResult.outFrames
            startFrame = endFrame
        }
        return VerseInferenceResult(
            logProbs = mergedLogProbs,
            outFrames = mergedOutFrames,
        )
    }

    override fun close() {
        runCatching { motifSession?.close() }
        runCatching { cadenceSession?.close() }
        runCatching { verseSession?.close() }
        motifSession = null
        cadenceSession = null
        verseSession = null
        motifPath = null
        cadencePath = null
        versePath = null
    }

    private fun extractFloatList(
        results: OrtSession.Result,
        index: Int,
        label: String,
    ): List<Float> {
        val tensor = (results[index] as? OnnxTensor)
            ?: error("ONNX output '$label' is not a float tensor")
        val fb = tensor.floatBuffer
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out.toList()
    }

    companion object {
        private const val ORT_INTRA_THREADS = 2
        const val VERSE_MAX_WINDOW_FRAMES = 2_000
        const val VERSE_MIN_CHUNK_FRAMES = 2
        val shared = SonataOnnxModelOwner()
    }
}

object SonataEmbeddedModelsInstaller {
    private const val TAG = "SonataModelsInstaller"
    private const val ASSETS_MODELS_DIR = "models"
    private val installMutex = Mutex()

    private val BUNDLED_SPECS = listOf(
        AndroidSonataModelKind.MOTIF to MOTIF_MODEL_FILENAME,
        AndroidSonataModelKind.CADENCE to CADENCE_MODEL_FILENAME,
        AndroidSonataModelKind.VERSE to VERSE_MODEL_FILENAME,
    )

    /**
     * Cleans legacy automix model files and extracts any missing/unverified bundled Sonata
     * ONNX assets (`Motif v2`, `Cadence v1`, `Verse v1`) into private app storage with SHA-256
     * verification enforced in Rust.
     */
    suspend fun ensureInstalled(
        context: Context,
        gateway: AutomixGateway,
    ): AndroidSonataModelsStatus? = installMutex.withLock {
        withContext(Dispatchers.IO) {
            runSuspendCatching { gateway.cleanupLegacyAutomixModels() }
                .onSuccess { removed ->
                    if (removed.isNotEmpty()) {
                        Log.i(TAG, "Removed legacy model files: ${removed.joinToString()}")
                    }
                }

            val current = runSuspendCatching { gateway.sonataModelsStatus(verifyHashes = false) }
                .getOrNull()
            if (current?.allVerified == true) {
                return@withContext current
            }

            val verifiedKinds = current?.models
                ?.filter { it.verified }
                ?.map { it.kind }
                ?.toSet()
                .orEmpty()

            for ((kind, filename) in BUNDLED_SPECS) {
                if (kind in verifiedKinds) continue
                val assetPath = "$ASSETS_MODELS_DIR/$filename"
                runCatching {
                    context.assets.open(assetPath).use { it.readBytes() }
                }.onSuccess { bytes ->
                    runSuspendCatching { gateway.installBundledSonataModel(kind, bytes) }
                        .onFailure { err ->
                            Log.w(TAG, "Failed verifying/installing $filename: ${err.message}")
                        }
                }.onFailure { err ->
                    Log.w(TAG, "Bundled asset missing ($assetPath): ${err.message}")
                }
            }

            runSuspendCatching { gateway.sonataModelsStatus(verifyHashes = true) }.getOrNull()
        }
    }
}
