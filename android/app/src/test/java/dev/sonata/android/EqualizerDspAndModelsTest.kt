package dev.sonata.android

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.toEqualizerState
import dev.sonata.android.data.withEqualizerState
import dev.sonata.android.playback.AutoEqParser
import dev.sonata.android.playback.EqBandConfig
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.playback.EqFilterType
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.SonataDspAudioProcessor
import dev.sonata.android.playback.computeAutoHeadroomTrimDb
import dev.sonata.android.playback.computeBiquadCoeffs
import dev.sonata.android.playback.computeCompositeResponseDb
import dev.sonata.android.playback.evaluateBiquadResponseDb
import dev.sonata.android.playback.migrateLegacy5To10
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class EqualizerDspAndModelsTest {

    private fun buildStereoFloatBuffer(
        sampleRate: Int,
        frames: Int,
        leftFreqHz: Double,
        rightFreqHz: Double,
        leftAmp: Float,
        rightAmp: Float,
    ): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(frames * 2 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate.toDouble()
            buf.putFloat((leftAmp * sin(2.0 * PI * leftFreqHz * t)).toFloat())
            buf.putFloat((rightAmp * sin(2.0 * PI * rightFreqHz * t)).toFloat())
        }
        buf.flip()
        return buf
    }

    private fun measureChannelRms(buf: ByteBuffer, channel: Int): Double {
        val dup = buf.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        var sumSq = 0.0
        var count = 0
        var idx = 0
        while (dup.hasRemaining()) {
            val s = dup.get().toDouble()
            if (idx % 2 == channel) {
                sumSq += s * s
                count++
            }
            idx++
        }
        return if (count > 0) sqrt(sumSq / count) else 0.0
    }

    @Test
    fun legacy5BandMigrationLogInterpolatesSmoothlyAndClamps() {
        val legacy = listOf(6.0f, 0.0f, -4.0f, 20.0f, -20.0f)
        val migrated = migrateLegacy5To10(legacy)
        assertEquals(10, migrated.size)
        // 31 Hz & 62 Hz sit near/at 60 Hz anchor (+6.0 dB)
        assertTrue(migrated[0] >= 5.5f)
        // 250 Hz near 230 Hz (0 dB)
        assertTrue(abs(migrated[3]) <= 1.0f)
        // 8kHz & 16kHz clamp safely <= 12 dB
        assertTrue(migrated.all { it in -12f..12f && it.isFinite() })
    }

    @Test
    fun all12BuiltinPresetsHave10FiniteClampedBands() {
        assertEquals(12, EqDefaults.BUILTIN_EQ_PRESETS.size)
        EqDefaults.BUILTIN_EQ_PRESETS.forEach { (name, bands) ->
            assertTrue("Preset name blank", name.isNotBlank())
            assertEquals("Preset $name must have 10 bands", 10, bands.size)
            bands.forEach { db ->
                assertTrue("Preset $name gain out of range: $db", db in -12f..12f && db.isFinite())
            }
        }
    }

    @Test
    fun rbjFilterResponsesMatchExpectedAcousticShape() {
        val sr = 48_000.0
        val peakCoeffs = computeBiquadCoeffs(EqFilterType.PEAKING, 1000.0, 6.0, 1.41, sr)
        val atCenter = evaluateBiquadResponseDb(peakCoeffs, 1000.0, sr)
        val farBelow = evaluateBiquadResponseDb(peakCoeffs, 60.0, sr)
        assertEquals(6.0, atCenter, 0.2)
        assertTrue(abs(farBelow) < 0.2)

        val lowShelf = computeBiquadCoeffs(EqFilterType.LOW_SHELF, 120.0, 6.0, 0.707, sr)
        assertTrue(evaluateBiquadResponseDb(lowShelf, 35.0, sr) > 5.0)
        assertTrue(abs(evaluateBiquadResponseDb(lowShelf, 8000.0, sr)) < 0.2)

        val highShelf = computeBiquadCoeffs(EqFilterType.HIGH_SHELF, 6000.0, -6.0, 0.707, sr)
        assertTrue(evaluateBiquadResponseDb(highShelf, 14_000.0, sr) < -5.0)
        assertTrue(abs(evaluateBiquadResponseDb(highShelf, 200.0, sr)) < 0.2)

        val lowPass = computeBiquadCoeffs(EqFilterType.LOW_PASS, 1000.0, 0.0, 0.707, sr)
        assertTrue(evaluateBiquadResponseDb(lowPass, 10_000.0, sr) < -30.0)

        val highPass = computeBiquadCoeffs(EqFilterType.HIGH_PASS, 1000.0, 0.0, 0.707, sr)
        assertTrue(evaluateBiquadResponseDb(highPass, 50.0, sr) < -40.0)
    }

    @Test
    fun autoEqParserHandlesParametricFiltersPreampCommentsAndOverflow() {
        val apoText = """
            # Sample AutoEQ profile
            Preamp: -4.2 dB
            Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.70
            Filter 2: ON PK Fc 240 Hz Gain -3.5 dB Q 1.60
            Filter 3: OFF PK Fc 500 Hz Gain 8.0 dB Q 1.41
            Filter 4: ON HSC Fc 8500 Hz Gain 3.0 dB Q 0.71
        """.trimIndent()
        val parsed = AutoEqParser.parse(apoText)
        assertNotNull(parsed)
        assertEquals(-4.2f, parsed!!.preampDb!!, 0.01f)
        assertEquals(10, parsed.bands.size)
        val active = parsed.bands.filter { it.enabled }
        assertEquals(3, active.size)
        assertEquals(EqFilterType.LOW_SHELF, active[0].type)
        assertEquals(105f, active[0].freqHz, 0.1f)
        assertEquals(5.5f, active[0].gainDb, 0.01f)
        assertEquals(EqFilterType.PEAKING, active[1].type)
        assertEquals(EqFilterType.HIGH_SHELF, active[2].type)

        // >10 filters project cleanly onto 10 ISO bands
        val manyFilters = buildString {
            appendLine("Preamp: -2.0 dB")
            for (i in 1..12) {
                appendLine("Filter $i: ON PK Fc ${50 * i} Hz Gain ${(i % 5) - 2.0} dB Q 1.5")
            }
        }
        val projected = AutoEqParser.parse(manyFilters)
        assertNotNull(projected)
        assertEquals(10, projected!!.bands.size)
        assertTrue(projected.bands.all { it.enabled && it.gainDb in -12f..12f })

        assertNull(AutoEqParser.parse("# comment only\nrandom invalid line"))
    }

    @Test
    fun dspProcessorPreampAutoHeadroomAndSoftLimiterPreventClipping() {
        val dsp = SonataDspAudioProcessor()
        dsp.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        dsp.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val boostState = EqualizerState(
            enabled = true,
            bands = EqDefaults.BUILTIN_EQ_PRESETS.first { it.first == "Deep Sub" }.second.mapIndexed { idx, g ->
                EqBandConfig(freqHz = EqDefaults.BAND_FREQUENCIES_HZ[idx], gainDb = g)
            },
            preampDb = 6.0f,
            autoHeadroom = true,
            softLimiter = true,
        )
        assertTrue(computeAutoHeadroomTrimDb(boostState) <= -12.0f)
        dsp.updateEqualizer(boostState)

        val hotBuf = buildStereoFloatBuffer(48_000, 4096, 60.0, 60.0, 0.9f, 0.9f)
        dsp.queueInput(hotBuf)
        val out = dsp.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        var maxSample = 0f
        while (out.hasRemaining()) {
            val v = out.get()
            assertTrue("Non-finite output sample", v.isFinite())
            val a = abs(v)
            if (a > maxSample) maxSample = a
        }
        assertTrue("Output peak $maxSample exceeded limiter ceiling", maxSample <= 0.98f + 1e-4f)
    }

    @Test
    fun dspStereoWidthBalanceAndCrossfeedBehaveCorrectly() {
        // Stereo Width = 0 collapses L/R difference to mono (L == R)
        val dspMono = SonataDspAudioProcessor().apply {
            configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
            updateEqualizer(EqualizerState(enabled = true, stereoWidth = 0f, autoHeadroom = false, softLimiter = false))
        }
        dspMono.queueInput(buildStereoFloatBuffer(48_000, 1024, 440.0, 880.0, 0.5f, 0.0f))
        val monoOut = dspMono.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        while (monoOut.hasRemaining()) {
            val l = monoOut.get()
            val r = monoOut.get()
            assertEquals(l, r, 1e-4f)
        }

        // Balance = -1 mutes Right channel
        val dspLeftOnly = SonataDspAudioProcessor().apply {
            configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
            updateEqualizer(EqualizerState(enabled = true, balance = -1.0f, autoHeadroom = false, softLimiter = false))
        }
        dspLeftOnly.queueInput(buildStereoFloatBuffer(48_000, 1024, 440.0, 440.0, 0.4f, 0.4f))
        val outLeftBuf = dspLeftOnly.output
        assertTrue(measureChannelRms(outLeftBuf, 0) > 0.2)
        assertEquals(0.0, measureChannelRms(outLeftBuf, 1), 1e-4)

        // Crossfeed bleeds left-only signal softly into right ear
        val dspCrossfeed = SonataDspAudioProcessor().apply {
            configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
            flush(AudioProcessor.StreamMetadata.DEFAULT)
            updateEqualizer(EqualizerState(enabled = true, crossfeedLevel = 1.0f, autoHeadroom = false, softLimiter = false))
        }
        dspCrossfeed.queueInput(buildStereoFloatBuffer(48_000, 2048, 250.0, 250.0, 0.5f, 0.0f))
        val cfOut = dspCrossfeed.output
        assertTrue(measureChannelRms(cfOut, 1) > 0.02)
    }

    @Test
    fun fftSpectrumTapProducesFiniteBarsAndZerosOnDisable() {
        val dsp = SonataDspAudioProcessor()
        dsp.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        dsp.flush(AudioProcessor.StreamMetadata.DEFAULT)
        dsp.setSpectrumEnabled(true)

        dsp.queueInput(buildStereoFloatBuffer(48_000, 2048, 1000.0, 1000.0, 0.5f, 0.5f))
        dsp.output
        val bars = FloatArray(SonataDspAudioProcessor.SPECTRUM_BAR_COUNT)
        dsp.copySpectrum(bars)
        assertTrue(bars.all { it in 0f..1f && it.isFinite() })
        assertTrue("Expected nonzero FFT energy on 1 kHz sine", bars.max() > 0.1f)

        dsp.setSpectrumEnabled(false)
        dsp.copySpectrum(bars)
        assertTrue(bars.all { it == 0f })
    }

    @Test
    fun equalizerStateJsonAndPreferencesRoundTripPlusLocalization() {
        val original = EqualizerState(
            enabled = true,
            bands = EqDefaults.BUILTIN_EQ_PRESETS[1].second.mapIndexed { idx, g ->
                EqBandConfig(
                    freqHz = EqDefaults.BAND_FREQUENCIES_HZ[idx],
                    gainDb = g,
                    q = if (idx == 0) 0.9f else 1.41f,
                    type = if (idx == 0) EqFilterType.LOW_SHELF else EqFilterType.PEAKING,
                    enabled = idx != 9,
                )
            },
            preampDb = -2.5f,
            autoHeadroom = false,
            softLimiter = true,
            bassToneDb = 3.0f,
            trebleToneDb = 1.5f,
            balance = -0.2f,
            stereoWidth = 1.25f,
            crossfeedLevel = 0.4f,
            activePresetName = "Harman",
        )
        val settings = SonataSettingsState().withEqualizerState(original)
        val restored = settings.toEqualizerState()
        assertEquals(original.enabled, restored.enabled)
        assertEquals(original.preampDb, restored.preampDb, 0.01f)
        assertEquals(original.autoHeadroom, restored.autoHeadroom)
        assertEquals(original.bassToneDb, restored.bassToneDb, 0.01f)
        assertEquals(original.trebleToneDb, restored.trebleToneDb, 0.01f)
        assertEquals(original.balance, restored.balance, 0.01f)
        assertEquals(original.stereoWidth, restored.stereoWidth, 0.01f)
        assertEquals(original.crossfeedLevel, restored.crossfeedLevel, 0.01f)
        assertEquals(EqFilterType.LOW_SHELF, restored.bands[0].type)
        assertFalse(restored.bands[9].enabled)

        val curve = computeCompositeResponseDb(restored, 48_000f, EqDefaults.BAND_FREQUENCIES_HZ)
        assertEquals(10, curve.size)
        assertTrue(curve.all { it.isFinite() })

        listOf(EnglishSonataStrings, TurkishSonataStrings, RussianSonataStrings).forEach { s ->
            assertTrue(s.eqStudioTitle.isNotBlank())
            assertTrue(s.eqOpenStudio.isNotBlank())
            assertTrue(s.eqTabGraphic.isNotBlank())
            assertTrue(s.eqTabParametric.isNotBlank())
            assertTrue(s.eqTabToneStage.isNotBlank())
            assertTrue(s.eqBypassAb.isNotBlank())
            assertTrue(s.eqPreamp.isNotBlank())
            assertTrue(s.eqAutoHeadroom.isNotBlank())
            assertTrue(s.eqSoftLimiter.isNotBlank())
            assertTrue(s.eqImportAutoEq.isNotBlank())
            assertTrue(s.eqPresetHarman.isNotBlank())
            assertTrue(s.eqPresetDeepSub.isNotBlank())
            assertTrue(s.eqPresetRock.isNotBlank())
            assertTrue(s.eqPresetClassical.isNotBlank())
            assertTrue(s.eqPresetTrebleSparkle.isNotBlank())
            assertTrue(s.eqPresetPodcast.isNotBlank())
        }
    }
}
