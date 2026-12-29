package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.ReplayGainMetadata
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.PlaybackGenerationCounter
import dev.sonata.android.playback.SonataDspAudioProcessor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class LoudnessNormalizationTest {

    private class InMemorySharedPreferences(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = values?.toSet()
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    pending.remove(key)
                    removals.add(key)
                }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                pending.clear()
                removals.clear()
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class FakePreferencesContext(
        private val prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun normalizationModeFromIdAndLegacyMigrationWork() {
        assertEquals(NormalizationMode.OFF, NormalizationMode.fromId(null, legacyEnabled = false))
        assertEquals(NormalizationMode.DYNAMIC, NormalizationMode.fromId(null, legacyEnabled = true))
        assertEquals(NormalizationMode.OFF, NormalizationMode.fromId("off", legacyEnabled = true))
        assertEquals(NormalizationMode.REPLAYGAIN_TRACK, NormalizationMode.fromId("replaygain_track", false))
        assertEquals(NormalizationMode.REPLAYGAIN_ALBUM, NormalizationMode.fromId("REPLAYGAIN_ALBUM", false))
        assertEquals(NormalizationMode.DYNAMIC, NormalizationMode.fromId("dynamic", false))
    }

    @Test
    fun preferencesPersistAllFourModesAndMigrateLegacyBoolean() {
        val legacyStore = InMemorySharedPreferences(
            mapOf("loudness_norm_enabled" to true),
        )
        val migratedPrefs = SonataPreferences(FakePreferencesContext(legacyStore))
        assertEquals(NormalizationMode.DYNAMIC, migratedPrefs.ensureLoadedState().normalizationMode)
        assertTrue(migratedPrefs.state.value.loudnessNormEnabled)

        for (mode in NormalizationMode.entries) {
            migratedPrefs.update { it.copy(normalizationMode = mode) }
            val reloaded = SonataPreferences(FakePreferencesContext(legacyStore))
            assertEquals(mode, reloaded.ensureLoadedState().normalizationMode)
            assertEquals(mode != NormalizationMode.OFF, reloaded.state.value.loudnessNormEnabled)
        }

        val backupJson = migratedPrefs.exportBackupJson()
        assertTrue(backupJson.contains("\"normalization_mode\": \"dynamic\""))

        val freshContext = FakePreferencesContext()
        val restoredPrefs = SonataPreferences(freshContext)
        assertTrue(restoredPrefs.importBackupJson(backupJson))
        assertEquals(NormalizationMode.DYNAMIC, restoredPrefs.state.value.normalizationMode)

        // Legacy backup without normalization_mode but with loudness_norm_enabled = true migrates to DYNAMIC.
        val legacyBackupJson = """
            {
              "app": "sonata",
              "schemaVersion": 1,
              "settings": {
                "loudness_norm_enabled": true
              }
            }
        """.trimIndent()
        assertTrue(restoredPrefs.importBackupJson(legacyBackupJson))
        assertEquals(NormalizationMode.DYNAMIC, restoredPrefs.state.value.normalizationMode)
    }

    @Test
    fun dspOffModeIsBitTransparentOnPcm16AndPcmFloat() {
        val dsp16 = SonataDspAudioProcessor()
        dsp16.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        dsp16.flush(AudioProcessor.StreamMetadata.DEFAULT)
        dsp16.updateNormalization(NormalizationMode.OFF)

        val input16 = buildSinePcm16Buffer(sampleRate = 48_000, channels = 2, frames = 2048, amplitude = 0.5)
        val snapshot16 = ShortArray(2048 * 2)
        input16.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer().get(snapshot16)

        dsp16.queueInput(input16)
        val out16 = dsp16.output.order(ByteOrder.nativeOrder()).asShortBuffer()
        assertEquals(snapshot16.size, out16.remaining())
        for (i in snapshot16.indices) {
            assertEquals(snapshot16[i], out16.get(i))
        }
        assertNull(dsp16.currentNormalizationGainDb())

        val dspFloat = SonataDspAudioProcessor()
        dspFloat.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        dspFloat.flush(AudioProcessor.StreamMetadata.DEFAULT)
        dspFloat.updateNormalization(NormalizationMode.OFF)

        val inputFloat = buildSinePcmFloatBuffer(sampleRate = 48_000, channels = 2, frames = 2048, amplitude = 0.5f)
        val snapshotFloat = FloatArray(2048 * 2)
        inputFloat.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer().get(snapshotFloat)

        dspFloat.queueInput(inputFloat)
        val outFloat = dspFloat.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        assertEquals(snapshotFloat.size, outFloat.remaining())
        for (i in snapshotFloat.indices) {
            assertEquals(snapshotFloat[i], outFloat.get(i), 0.0f)
        }
    }

    @Test
    fun dspReplayGainBoostsAttenuatesAndSoftLimitsSafely() {
        // Attenuation (-6 dB -> ~0.5x) on PCM_16BIT
        val dsp16 = SonataDspAudioProcessor()
        dsp16.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        dsp16.updateNormalization(NormalizationMode.REPLAYGAIN_TRACK, replayGainLinear = 0.5f)
        dsp16.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val in16 = buildSinePcm16Buffer(sampleRate = 48_000, channels = 2, frames = 4096, amplitude = 0.6)
        val in16Rms = measurePcm16Rms(in16.duplicate())
        dsp16.queueInput(in16)
        val out16Rms = measurePcm16Rms(dsp16.output)
        assertEquals(in16Rms * 0.5, out16Rms, 0.01)

        // Boost (+6 dB -> 2.0x) with hot input (0.8 amplitude) must soft-limit <= 0.98 on PCM_FLOAT
        val dspFloat = SonataDspAudioProcessor()
        dspFloat.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        dspFloat.updateNormalization(NormalizationMode.REPLAYGAIN_ALBUM, replayGainLinear = 2.0f)
        dspFloat.flush(AudioProcessor.StreamMetadata.DEFAULT)

        val hotFloat = buildSinePcmFloatBuffer(sampleRate = 48_000, channels = 2, frames = 4096, amplitude = 0.8f)
        dspFloat.queueInput(hotFloat)
        val outHot = dspFloat.output.order(ByteOrder.nativeOrder()).asFloatBuffer()
        var peak = 0f
        while (outHot.hasRemaining()) {
            val s = abs(outHot.get())
            if (s > peak) peak = s
        }
        assertTrue("Peak $peak must be soft-limited <= 0.98", peak <= 0.98f + 1e-4f)
        assertTrue("Hot signal should still reach limiting ceiling near 0.92..0.98", peak >= 0.92f)
    }

    @Test
    fun dspDynamicModeConvergesTowardTargetRmsRespectsSilenceGateAndSoftLimits() {
        val targetRms = 10.0.pow(-14.0 / 20.0) // ~0.1995 (-14 dBFS)

        // 1. Quiet signal (-26 dBFS sine -> amplitude ~0.0709, RMS ~0.0501) should boost toward -14 dBFS (+10 dB max)
        val dspQuiet = SonataDspAudioProcessor()
        dspQuiet.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        dspQuiet.updateNormalization(NormalizationMode.DYNAMIC)
        dspQuiet.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // Feed 2.5 seconds in 2048-frame blocks so release envelope converges
        var lastQuietOut: ByteBuffer? = null
        repeat(60) {
            val buf = buildSinePcmFloatBuffer(sampleRate = 48_000, channels = 2, frames = 2048, amplitude = 0.0709f)
            dspQuiet.queueInput(buf)
            lastQuietOut = dspQuiet.output
        }
        val quietOutRms = measurePcmFloatRms(requireNotNull(lastQuietOut))
        assertTrue("Quiet RMS ($quietOutRms) should approach target -14 dBFS ($targetRms)", quietOutRms in 0.14..0.22)

        // 2. Loud signal (amplitude 0.95 -> RMS ~0.672, -3.45 dBFS) on PCM_16BIT should attenuate toward -14 dBFS
        val dspLoud = SonataDspAudioProcessor()
        dspLoud.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        dspLoud.updateNormalization(NormalizationMode.DYNAMIC)
        dspLoud.flush(AudioProcessor.StreamMetadata.DEFAULT)

        var lastLoudOut: ByteBuffer? = null
        repeat(30) {
            val buf = buildSinePcm16Buffer(sampleRate = 48_000, channels = 2, frames = 2048, amplitude = 0.95)
            dspLoud.queueInput(buf)
            lastLoudOut = dspLoud.output
        }
        val loudOutRms = measurePcm16Rms(requireNotNull(lastLoudOut))
        assertTrue("Loud RMS ($loudOutRms) should attenuate near -14 dBFS ($targetRms)", loudOutRms in 0.16..0.24)
        val attenuatedGainDb = dspLoud.currentNormalizationGainDb()
        assertTrue("Dynamic gain dB should be negative for hot track: $attenuatedGainDb", attenuatedGainDb != null && attenuatedGainDb < -5f)

        // 3. Silence gate below -50 dBFS (-60 dBFS amplitude = 0.001) holds previous gain without boosting to +10 dB
        repeat(40) {
            val silentBuf = buildSinePcm16Buffer(sampleRate = 48_000, channels = 2, frames = 2048, amplitude = 0.0005)
            dspLoud.queueInput(silentBuf)
            dspLoud.output
        }
        val gatedGainDb = dspLoud.currentNormalizationGainDb()
        assertTrue(
            "Silence gate must hold attenuated gain instead of boosting positive (got $gatedGainDb dB)",
            gatedGainDb != null && gatedGainDb < 0f,
        )

        // 4. Flush resets dynamic envelope cleanly
        dspLoud.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val postFlushSilent = buildSinePcm16Buffer(sampleRate = 48_000, channels = 2, frames = 2048, amplitude = 0.0)
        dspLoud.queueInput(postFlushSilent)
        dspLoud.output
        assertEquals(0.0f, dspLoud.currentNormalizationGainDb() ?: -99f, 0.05f)
    }

    @Test
    fun audioPipelineBitTransparentAndReplayGainMathAndI18nAreConsistent() {
        assertTrue(AudioPipelineInfo(normalizationMode = NormalizationMode.OFF).isBitTransparentDsp)
        assertFalse(AudioPipelineInfo(normalizationMode = NormalizationMode.REPLAYGAIN_TRACK).isBitTransparentDsp)
        assertFalse(AudioPipelineInfo(normalizationMode = NormalizationMode.REPLAYGAIN_ALBUM).isBitTransparentDsp)
        assertFalse(AudioPipelineInfo(normalizationMode = NormalizationMode.DYNAMIC).isBitTransparentDsp)

        // Clip-safe ReplayGain math
        assertEquals(1.0f, computeReplayGainLinearGain(NormalizationMode.OFF, -6f, -6f, 0.9f, 0.9f), 0.0001f)
        assertEquals(1.0f, computeReplayGainLinearGain(NormalizationMode.DYNAMIC, -6f, -6f, 0.9f, 0.9f), 0.0001f)
        assertEquals(
            10.0.pow(-3.0 / 20.0).toFloat(),
            computeReplayGainLinearGain(NormalizationMode.REPLAYGAIN_TRACK, -3.0f, -6.0f, 0.9f, 0.9f),
            0.001f,
        )
        assertEquals(
            10.0.pow(-6.0 / 20.0).toFloat(),
            computeReplayGainLinearGain(NormalizationMode.REPLAYGAIN_ALBUM, -3.0f, -6.0f, 0.9f, 0.9f),
            0.001f,
        )
        // +12 dB (~3.98x) with peak 0.5 must be capped at 1.0 / 0.5 = 2.0f to prevent clipping
        assertEquals(
            2.0f,
            computeReplayGainLinearGain(NormalizationMode.REPLAYGAIN_TRACK, 12.0f, null, 0.5f, null),
            0.001f,
        )

        // Tag extraction (VorbisComment/ID3/R128)
        val parsed = extractReplayGainFromTagPairs(
            listOf(
                "REPLAYGAIN_TRACK_GAIN" to "-4.50 dB",
                "REPLAYGAIN_ALBUM_GAIN" to "-6.25 dB",
                "REPLAYGAIN_TRACK_PEAK" to "0.9123",
                "REPLAYGAIN_ALBUM_PEAK" to "0.9876",
            ),
        )
        assertEquals(-4.50f, parsed?.trackGainDb ?: 0f, 0.001f)
        assertEquals(-6.25f, parsed?.albumGainDb ?: 0f, 0.001f)
        assertEquals(0.9123f, parsed?.trackPeak ?: 0f, 0.0001f)
        assertEquals(0.9876f, parsed?.albumPeak ?: 0f, 0.0001f)

        val r128 = extractReplayGainFromTagPairs(
            listOf("R128_TRACK_GAIN" to "-1280"), // -5.0 dB relative to -23 LUFS -> 0.0 dB at -18 LUFS
        )
        assertEquals(0.0f, r128?.trackGainDb ?: -99f, 0.001f)

        // EN / TR / RU strings non-empty
        for (lang in listOf(EnglishSonataStrings, TurkishSonataStrings, RussianSonataStrings)) {
            assertTrue(lang.pipelineNormOff.isNotBlank())
            assertTrue(lang.pipelineNormReplayGainTrack.isNotBlank())
            assertTrue(lang.pipelineNormReplayGainAlbum.isNotBlank())
            assertTrue(lang.pipelineNormDynamic.isNotBlank())
            assertTrue(lang.normModeOff.isNotBlank())
            assertTrue(lang.normModeOffDesc.isNotBlank())
            assertTrue(lang.normModeReplayGainTrack.isNotBlank())
            assertTrue(lang.normModeReplayGainTrackDesc.isNotBlank())
            assertTrue(lang.normModeReplayGainAlbum.isNotBlank())
            assertTrue(lang.normModeReplayGainAlbumDesc.isNotBlank())
            assertTrue(lang.normModeDynamic.isNotBlank())
            assertTrue(lang.normModeDynamicDesc.isNotBlank())
        }
    }

    @Test
    fun replayGainLookupRespectsCancellationAndGenerationCounter() = runTest {
        val gateway = FakeMediaStreamGateway()
        val gate = CompletableDeferred<Unit>()
        gateway.readReplayGainTagsHandler = { path ->
            gate.await()
            ReplayGainMetadata(trackGainDb = -4.0f, albumGainDb = -5.5f, trackPeak = 0.9f, albumPeak = 0.95f)
        }

        val genCounter = PlaybackGenerationCounter()
        val firstGen = genCounter.next()
        var appliedGain: ReplayGainMetadata? = null

        val job = launch {
            val res = gateway.readReplayGainTags("/music/track1.flac")
            if (genCounter.isCurrent(firstGen)) {
                appliedGain = res
            }
        }
        // Advance generation before suspended read completes -> stale result must be ignored.
        genCounter.next()
        gate.complete(Unit)
        job.join()
        assertNull("Stale generation ReplayGain lookup must not apply", appliedGain)

        // Matching current generation applies result cleanly.
        val currentGen = genCounter.next()
        gateway.readReplayGainTagsHandler = {
            ReplayGainMetadata(trackGainDb = -3.0f, albumGainDb = -6.0f, trackPeak = 0.8f, albumPeak = 0.9f)
        }
        val res = gateway.readReplayGainTags("/music/track2.flac")
        if (genCounter.isCurrent(currentGen)) {
            appliedGain = res
        }
        assertEquals(-3.0f, appliedGain?.trackGainDb ?: 0f, 0.001f)
    }

    private fun buildSinePcm16Buffer(
        sampleRate: Int,
        channels: Int,
        frames: Int,
        amplitude: Double,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.nativeOrder())
        val freq = 440.0
        for (i in 0 until frames) {
            val value = (sin(2.0 * Math.PI * freq * i / sampleRate) * amplitude * 32767.0)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            for (ch in 0 until channels) {
                buf.putShort(value)
            }
        }
        buf.flip()
        return buf
    }

    private fun buildSinePcmFloatBuffer(
        sampleRate: Int,
        channels: Int,
        frames: Int,
        amplitude: Float,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * channels * 4).order(ByteOrder.nativeOrder())
        val freq = 440.0
        for (i in 0 until frames) {
            val value = (sin(2.0 * Math.PI * freq * i / sampleRate) * amplitude).toFloat()
            for (ch in 0 until channels) {
                buf.putFloat(value)
            }
        }
        buf.flip()
        return buf
    }

    private fun measurePcm16Rms(buffer: ByteBuffer): Double {
        val sb = buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        var sumSq = 0.0
        var count = 0
        while (sb.hasRemaining()) {
            val s = sb.get().toDouble() / 32768.0
            sumSq += s * s
            count += 1
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }

    private fun measurePcmFloatRms(buffer: ByteBuffer): Double {
        val fb = buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        var sumSq = 0.0
        var count = 0
        while (fb.hasRemaining()) {
            val s = fb.get().toDouble()
            sumSq += s * s
            count += 1
        }
        return if (count == 0) 0.0 else sqrt(sumSq / count)
    }
}
