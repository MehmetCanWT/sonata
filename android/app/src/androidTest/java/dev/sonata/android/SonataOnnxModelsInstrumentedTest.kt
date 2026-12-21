package dev.sonata.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.sonata.android.data.RealSonataEngineGateway
import dev.sonata.android.playback.CADENCE_MODEL_FILENAME
import dev.sonata.android.playback.MOTIF_MODEL_FILENAME
import dev.sonata.android.playback.SonataEmbeddedModelsInstaller
import dev.sonata.android.playback.SonataOnnxModelOwner
import dev.sonata.android.playback.VERSE_MODEL_FILENAME
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * Real on-device ONNX Runtime verification for all three embedded Sonata models:
 * - **Motif v2** (64-D L2-normalized embedding, 4 mood scores, 20 genre scores)
 * - **Cadence v1** (vocal activity, section energy, 24-bin Camelot probabilities summing ≈ 1.0)
 * - **Verse v1** (`[out_frames, 29]` log_probs + end-to-end pure-Rust Viterbi alignment)
 */
@RunWith(AndroidJUnit4::class)
class SonataOnnxModelsInstrumentedTest {

    private fun synthSineLeBytes(sampleRate: Int, seconds: Double, freqHz: Double = 440.0): ByteArray {
        val count = (sampleRate * seconds).toInt()
        val buf = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        val fb = buf.asFloatBuffer()
        for (i in 0 until count) {
            val sample = (0.25 * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
            fb.put(sample)
        }
        return buf.array()
    }

    @Test
    fun allThreeEmbeddedSonataModelsRunEndToEndOnDevice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cfgDir = File(context.noBackupFilesDir, "onnx_test_cfg").apply { mkdirs() }
        val cacheDir = File(context.cacheDir, "onnx_test_cache").apply { mkdirs() }
        val engine = SonataAndroidEngine(cfgDir.absolutePath, cacheDir.absolutePath)
        val gateway = RealSonataEngineGateway(engine)

        val status = SonataEmbeddedModelsInstaller.ensureInstalled(context, gateway)
        assertNotNull("Models status must be returned", status)
        assertTrue("All 3 Sonata ONNX models must be verified", status!!.allVerified)
        assertEquals(3, status.models.size)

        val modelsDir = File(status.modelsDir)
        val motifFile = File(modelsDir, MOTIF_MODEL_FILENAME)
        val cadenceFile = File(modelsDir, CADENCE_MODEL_FILENAME)
        val verseFile = File(modelsDir, VERSE_MODEL_FILENAME)
        assertTrue(motifFile.isFile)
        assertTrue(cadenceFile.isFile)
        assertTrue(verseFile.isFile)

        // 1. Motif v2 + Cadence v1 on 4 seconds of synthetic 440 Hz @ 22,050 Hz mono PCM
        val pcm22kLe = synthSineLeBytes(sampleRate = 22_050, seconds = 4.0)
        val mel128 = gateway.computeSonataMel(pcm22kLe)
        assertTrue("Expected non-empty 128-bin mel spectrogram", mel128.frames > 0u)
        assertEquals(128u, mel128.nMels)

        val motif = SonataOnnxModelOwner.shared.runMotif(motifFile, mel128)
        assertEquals(64, motif.embedding.size)
        val l2Norm = sqrt(motif.embedding.sumOf { (it * it).toDouble() })
        assertTrue("Expected L2 norm ≈ 1.0, got $l2Norm", abs(l2Norm - 1.0) < 0.05)
        assertEquals(4, motif.moodScores.size)
        assertEquals(20, motif.genreScores.size)

        val cadence = SonataOnnxModelOwner.shared.runCadence(cadenceFile, mel128)
        assertTrue("Expected non-empty vocal activity", cadence.vocalActivity.isNotEmpty())
        assertTrue("Expected non-empty section energy", cadence.sectionEnergy.isNotEmpty())
        assertEquals(24, cadence.camelotProbs.size)
        val camelotSum = cadence.camelotProbs.sum().toDouble()
        assertTrue("Expected Camelot probabilities sum ≈ 1.0, got $camelotSum", abs(camelotSum - 1.0) < 0.05)

        val decodedCadence = gateway.decodeCadenceOutputs(
            monoPcm22050Le = pcm22kLe,
            melDataLe = mel128.data,
            melFrames = mel128.frames,
            vocalActivity50fps = cadence.vocalActivity,
            sectionEnergy50fps = cadence.sectionEnergy,
            camelotProbs = cadence.camelotProbs,
            durationSecs = 4.0,
            beatLogits50fps = cadence.beatLogits,
            downbeatLogits50fps = cadence.downbeatLogits,
            tempoProbs = cadence.tempoProbs,
            loudnessLufs50fps = cadence.loudnessLufs,
        )
        assertTrue("Expected valid Camelot key", decodedCadence.camelotKey.isNotBlank())

        // 2. Verse v1 on 4 seconds of synthetic 440 Hz @ 16,000 Hz mono PCM + Viterbi alignment
        val pcm16kLe = synthSineLeBytes(sampleRate = 16_000, seconds = 4.0)
        val mel16k = gateway.computeVerseMel16k(pcm16kLe)
        assertTrue("Expected non-empty 80-bin 16k mel spectrogram", mel16k.frames > 0u)
        assertEquals(80u, mel16k.nMels)

        val verse = SonataOnnxModelOwner.shared.runVerseChunked(verseFile, mel16k)
        assertTrue("Expected outFrames > 0", verse.outFrames > 0)
        assertEquals(verse.outFrames * 29, verse.logProbs.size)

        val plainLines = listOf("hello world", "testing sonata verse")
        val aligned = gateway.alignAndCacheVerseLyrics(
            trackId = "onnx-instrumented-test",
            plainLines = plainLines,
            logProbs = verse.logProbs,
            frames = verse.outFrames.toUInt(),
            offsetSecs = 0.0,
        )
        assertEquals(plainLines.size, aligned.size)
        assertTrue(aligned.all { it.timeSecs >= 0.0 })

        cfgDir.deleteRecursively()
        cacheDir.deleteRecursively()
    }
}
