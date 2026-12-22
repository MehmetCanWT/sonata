package dev.sonata.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.sonata.android.data.NativeSonataEngineGateway
import dev.sonata.android.playback.BEAT_THIS_MODEL_FILENAME
import dev.sonata.android.playback.CLAP_EMBEDDING_DIM
import dev.sonata.android.playback.CLAP_MODEL_FILENAME
import dev.sonata.android.playback.HF_KIND_BEAT_THIS
import dev.sonata.android.playback.HF_KIND_CLAP_AUDIO
import dev.sonata.android.playback.HF_KIND_SILERO_VAD
import dev.sonata.android.playback.SILERO_VAD_MODEL_FILENAME
import dev.sonata.android.playback.SonataHfModelsManager
import dev.sonata.android.playback.SonataOnnxModelOwner
import dev.sonata.android.playback.hfModelsDir
import dev.sonata.android.playback.toLittleEndianFloatArray
import dev.sonata.android.playback.verifiedFileFor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.sonata_android.SonataAndroidEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device ONNX Runtime verification for the direct Hugging Face 3-model stack:
 * - **CLAP Audio** (`clap_htsat_unfused_audio_q8.onnx`, Apache-2.0, 512-D L2-normalized embedding)
 * - **Beat This! small0** (`beat_this_small0.onnx`, MIT, beat & downbeat logits)
 * - **Silero VAD** (`silero_vad_int8.onnx`, MIT, chunked 16 kHz speech probabilities)
 */
@RunWith(AndroidJUnit4::class)
class SonataOnnxModelsInstrumentedTest {

    private fun synthSineFloats(sampleRate: Int, seconds: Double, freqHz: Double = 440.0): FloatArray {
        val count = (sampleRate * seconds).toInt()
        return FloatArray(count) { i ->
            (0.25 * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
        }
    }

    private fun FloatArray.toLeBytes(): ByteArray {
        val buf = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asFloatBuffer().put(this)
        return buf.array()
    }

    @Test
    fun allThreeHuggingFaceModelsRunEndToEndWhenDownloaded() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cfgDir = File(context.noBackupFilesDir, "hf_onnx_test_cfg").apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "hf_onnx_test_cache").apply { mkdirs() }
        val engine = SonataAndroidEngine(cfgDir.absolutePath, cacheDir.absolutePath)
        val gateway = NativeSonataEngineGateway(engine)

        val status = SonataHfModelsManager.refreshStatus(gateway, verifyHashes = true)
        assertEquals(3, status.size)
        val modelsDir = hfModelsDir(context)

        val pcm22k = synthSineFloats(sampleRate = 22_050, seconds = 4.0)
        val pcm22kLe = pcm22k.toLeBytes()
        val pcm16k = synthSineFloats(sampleRate = 16_000, seconds = 4.0)

        // 1. CLAP Audio (if downloaded)
        val clapFile = status.verifiedFileFor(modelsDir, HF_KIND_CLAP_AUDIO)
            ?: File(modelsDir, CLAP_MODEL_FILENAME).takeIf { it.isFile }
        if (clapFile != null) {
            val clapMel = gateway.computeClapMelFeatures(pcm22k.toList(), 22_050u)
            assertTrue("Expected non-empty CLAP mel features", clapMel.frames > 0u)
            val emb = SonataOnnxModelOwner.shared.runClapAudio(
                modelFile = clapFile,
                inputFeatures = clapMel.data.toLittleEndianFloatArray(),
                frames = clapMel.frames.toInt(),
                nMels = clapMel.nMels.toInt(),
            )
            assertEquals(CLAP_EMBEDDING_DIM, emb.size)
            val l2Norm = sqrt(emb.sumOf { (it * it).toDouble() })
            assertTrue("Expected L2 norm ≈ 1.0, got $l2Norm", abs(l2Norm - 1.0) < 0.05)
            // Optional anchors must never crash whether present or absent.
            SonataOnnxModelOwner.shared.scoreClapAnchors(modelsDir, emb, topK = 12)
            SonataOnnxModelOwner.shared.unloadModel(HF_KIND_CLAP_AUDIO)
        }

        // 2. Beat This! small0 + 3. Silero VAD (if downloaded)
        val beatFile = status.verifiedFileFor(modelsDir, HF_KIND_BEAT_THIS)
            ?: File(modelsDir, BEAT_THIS_MODEL_FILENAME).takeIf { it.isFile }
        val vadFile = status.verifiedFileFor(modelsDir, HF_KIND_SILERO_VAD)
            ?: File(modelsDir, SILERO_VAD_MODEL_FILENAME).takeIf { it.isFile }
        val vadProbs = if (vadFile != null) {
            val probs = SonataOnnxModelOwner.shared.runSileroVad(vadFile, pcm16k)
            assertTrue("Expected non-empty Silero VAD probs", probs.isNotEmpty())
            assertTrue("Expected probs in [0, 1]", probs.all { it in 0f..1f })
            SonataOnnxModelOwner.shared.unloadModel(HF_KIND_SILERO_VAD)
            probs.toList()
        } else {
            emptyList()
        }

        if (beatFile != null) {
            val mel128 = gateway.computeSonataMel(pcm22kLe)
            assertTrue("Expected non-empty 128-bin mel", mel128.frames > 0u)
            val logits = SonataOnnxModelOwner.shared.runBeatThis(
                modelFile = beatFile,
                mel = mel128.data.toLittleEndianFloatArray(),
                frames = mel128.frames.toInt(),
                nMels = mel128.nMels.toInt(),
            )
            assertTrue("Expected non-empty beat logits", logits.beatLogits.isNotEmpty())
            assertTrue("Expected non-empty downbeat logits", logits.downbeatLogits.isNotEmpty())
            val finished = gateway.finishBeatThisAndVadAnalysis(
                monoPcm22050Le = pcm22kLe,
                beatLogits = logits.beatLogits,
                downbeatLogits = logits.downbeatLogits,
                vadProbs = vadProbs,
                durationSecs = 4.0,
            )
            assertTrue("Expected valid loudness RMS", finished.loudnessRmsDb.isFinite())
            SonataOnnxModelOwner.shared.unloadModel(HF_KIND_BEAT_THIS)
        }

        SonataOnnxModelOwner.shared.unloadAll()
        cfgDir.deleteRecursively()
        cacheDir.deleteRecursively()
    }
}
