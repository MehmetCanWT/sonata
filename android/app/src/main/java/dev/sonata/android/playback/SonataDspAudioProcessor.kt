@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import dev.sonata.android.data.NormalizationMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Real-time Media3 [BaseAudioProcessor] providing:
 * 1. A 10-band studio graphic/parametric 64-bit RBJ biquad bank (`PK`, `LS`, `HS`, `LP`, `HP`)
 *    plus dedicated Bass/Treble tone shelves, Preamp, Auto-Headroom trim, Soft Limiter,
 *    Mid/Side Stereo Width, BS2B-style Headphone Crossfeed, and Stereo Balance.
 * 2. 4-mode loudness normalization (`OFF`, `REPLAYGAIN_TRACK`, `REPLAYGAIN_ALBUM`, `DYNAMIC`
 *    targeting `-14 dBFS` RMS with `-50 dBFS` silence gate and soft peak limiting).
 * 3. Opt-in zero-allocation 32-band 512-pt Hann-windowed radix-2 FFT spectrum tap for live visualization.
 * 4. Separate, smoothed DSP gain stages for sleep-timer fade-out and crossfade ramps
 *    that never mutate `player.volume`.
 *
 * Supports both [C.ENCODING_PCM_16BIT] and [C.ENCODING_PCM_FLOAT] streams.
 */
@OptIn(UnstableApi::class)
class SonataDspAudioProcessor : BaseAudioProcessor() {

    private var eqState: EqualizerState = EqualizerState()
    private var coefficientsDirty: Boolean = true

    private var normalizationMode: NormalizationMode = NormalizationMode.OFF
    private var targetReplayGainLinear: Float = 1.0f

    @Volatile
    private var targetSleepFadeMultiplier: Float = 1.0f

    @Volatile
    private var targetCrossfadeMultiplier: Float = 1.0f

    @Volatile
    private var currentAppliedGainDb: Float? = null

    @Volatile
    private var spectrumEnabled: Boolean = false

    @Volatile
    private var bitPerfectBypass: Boolean = false

    fun setBitPerfectBypass(enabled: Boolean) {
        bitPerfectBypass = enabled
    }

    private val paramLock = Any()
    private val spectrumLock = Any()

    // Audio-thread-only format & filter state.
    private var encoding: Int = C.ENCODING_INVALID
    private var sampleRate: Int = 0
    private var channelCount: Int = 0
    private var wasEqActive: Boolean = false
    private var wasNormMode: NormalizationMode = NormalizationMode.OFF
    private var activeEqSnapshot: EqualizerState = EqualizerState()
    private var currentGain: Double = 1.0
    private var currentNormGain: Double = 1.0
    private var dynamicRmsSq: Double = 0.0
    private var dynamicGateRmsSq: Double = 0.0
    private var dynamicGain: Double = 1.0
    private var dynamicWarmupFrames: Int = 0
    private var frameScratch = DoubleArray(0)

    private val b0 = DoubleArray(TOTAL_BIQUAD_STAGES) { 1.0 }
    private val b1 = DoubleArray(TOTAL_BIQUAD_STAGES)
    private val b2 = DoubleArray(TOTAL_BIQUAD_STAGES)
    private val a1 = DoubleArray(TOTAL_BIQUAD_STAGES)
    private val a2 = DoubleArray(TOTAL_BIQUAD_STAGES)
    private val stageBypassed = BooleanArray(TOTAL_BIQUAD_STAGES) { true }
    private var headroomTrim: Double = 1.0
    private var crossfeedLpLeft: Double = 0.0
    private var crossfeedLpRight: Double = 0.0
    private var crossfeedLpAlpha: Double = 0.087

    // Flattened [stage * channelCount + ch] delay lines allocated only on channelCount change.
    private var x1 = DoubleArray(0)
    private var x2 = DoubleArray(0)
    private var y1 = DoubleArray(0)
    private var y2 = DoubleArray(0)

    // Pre-allocated 512-pt FFT & 32-band spectrum buffers (zero audio-thread allocations).
    private val fftRing = FloatArray(FFT_SIZE)
    private var fftWriteIndex = 0
    private var fftSamplesSinceHop = 0
    private val fftReal = FloatArray(FFT_SIZE)
    private val fftImag = FloatArray(FFT_SIZE)
    private val hannWindow = FloatArray(FFT_SIZE) { i ->
        (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
    }
    private val bitRev = IntArray(FFT_SIZE) { i ->
        var rev = 0
        var v = i
        var bit = FFT_BITS - 1
        while (bit >= 0) {
            rev = rev or ((v and 1) shl bit)
            v = v ushr 1
            bit--
        }
        rev
    }
    private val spectrumBars = FloatArray(SPECTRUM_BAR_COUNT)
    private val spectrumScratch = FloatArray(SPECTRUM_BAR_COUNT)

    fun updateEqualizer(enabled: Boolean, bandsDb: List<Float>) {
        synchronized(paramLock) {
            val updated = eqState.copy(enabled = enabled).withBandGains(bandsDb)
            eqState = updated
            coefficientsDirty = true
        }
    }

    fun updateEqualizer(state: EqualizerState) {
        val clean = state.sanitized()
        synchronized(paramLock) {
            eqState = clean
            coefficientsDirty = true
        }
    }

    fun updateNormalization(mode: NormalizationMode, replayGainLinear: Float = 1.0f) {
        val sanitizedGain = if (replayGainLinear.isFinite()) {
            replayGainLinear.coerceIn(MIN_REPLAYGAIN_LINEAR, MAX_REPLAYGAIN_LINEAR)
        } else {
            1.0f
        }
        synchronized(paramLock) {
            normalizationMode = mode
            targetReplayGainLinear = sanitizedGain
            if (mode == NormalizationMode.OFF) {
                currentAppliedGainDb = null
            }
        }
    }

    fun currentNormalizationGainDb(): Float? = currentAppliedGainDb

    fun activeBandCount(): Int = synchronized(paramLock) {
        if (!eqState.enabled || bitPerfectBypass) {
            0
        } else {
            eqState.bands.count { band ->
                band.enabled && (
                    band.type == EqFilterType.LOW_PASS ||
                        band.type == EqFilterType.HIGH_PASS ||
                        abs(band.gainDb) >= 0.05f
                    )
            }
        }
    }

    fun preampDb(): Float = synchronized(paramLock) {
        if (!eqState.enabled || bitPerfectBypass) {
            0f
        } else {
            eqState.preampDb.takeIf { it.isFinite() } ?: 0f
        }
    }

    fun setSpectrumEnabled(enabled: Boolean) {
        spectrumEnabled = enabled
        if (!enabled) {
            synchronized(spectrumLock) {
                spectrumBars.fill(0f)
            }
        }
    }

    fun copySpectrum(outBands: FloatArray) {
        val count = minOf(outBands.size, SPECTRUM_BAR_COUNT)
        synchronized(spectrumLock) {
            for (i in 0 until count) {
                outBands[i] = spectrumBars[i]
            }
        }
    }

    fun setSleepFadeMultiplier(multiplier: Float) {
        targetSleepFadeMultiplier = if (multiplier.isFinite()) {
            multiplier.coerceIn(0f, 1f)
        } else {
            1f
        }
    }

    fun setCrossfadeMultiplier(multiplier: Float) {
        targetCrossfadeMultiplier = if (multiplier.isFinite()) {
            multiplier.coerceIn(0f, 1f)
        } else {
            1f
        }
    }

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        if (bitPerfectBypass) {
            // Let Media3 skip this processor completely so native 16/24/32-bit PCM reaches
            // Android 14+ MIXER_BEHAVIOR_BIT_PERFECT AudioTrack without float conversion.
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val supported = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_24BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_32BIT
        if (!supported) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.sampleRate <= 0 || inputAudioFormat.channelCount <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        encoding = inputAudioFormat.encoding
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        crossfeedLpAlpha = 1.0 - exp(-2.0 * PI * CROSSFEED_LP_HZ / sampleRate.toDouble().coerceAtLeast(8000.0))
        ensureChannelState(channelCount)
        clearFilterState()
        synchronized(paramLock) {
            coefficientsDirty = true
        }
        return if (inputAudioFormat.encoding == C.ENCODING_PCM_24BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_32BIT
        ) {
            AudioProcessor.AudioFormat(
                inputAudioFormat.sampleRate,
                inputAudioFormat.channelCount,
                C.ENCODING_PCM_FLOAT,
            )
        } else {
            inputAudioFormat
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val activeEncoding = encoding
        val channels = channelCount
        val rate = sampleRate
        val supportedEncoding = activeEncoding == C.ENCODING_PCM_16BIT ||
            activeEncoding == C.ENCODING_PCM_FLOAT ||
            activeEncoding == C.ENCODING_PCM_24BIT ||
            activeEncoding == C.ENCODING_PCM_32BIT
        if (!supportedEncoding || channels <= 0 || rate <= 0) {
            val output = replaceOutputBuffer(remaining)
            copyBuffer(inputBuffer, output, remaining)
            return
        }

        val stateSnapshot: EqualizerState?
        val eqOn: Boolean
        val activeNormMode: NormalizationMode
        val activeReplayGain: Double
        synchronized(paramLock) {
            eqOn = eqState.enabled
            if (coefficientsDirty) {
                stateSnapshot = eqState
                coefficientsDirty = false
            } else {
                stateSnapshot = null
            }
            activeNormMode = normalizationMode
            activeReplayGain = targetReplayGainLinear.toDouble()
        }
        if (stateSnapshot != null) {
            activeEqSnapshot = stateSnapshot
            recomputeCoefficients(rate, stateSnapshot)
        }
        if (eqOn != wasEqActive) {
            // Clear delay lines on enable/disable transition to prevent residual filter thumps.
            clearFilterState()
            wasEqActive = eqOn
        }
        if (activeNormMode != wasNormMode) {
            if (activeNormMode == NormalizationMode.DYNAMIC) {
                dynamicRmsSq = 0.0
                dynamicGateRmsSq = 0.0
                dynamicGain = 1.0
                dynamicWarmupFrames = 0
            }
            wasNormMode = activeNormMode
        }

        val eq = activeEqSnapshot
        val bypass = bitPerfectBypass
        val eqProcessingNeeded = !bypass && eqOn && eq.hasNonFlatDspStage()
        val spectrumOn = !bypass && spectrumEnabled
        val targetGain = if (bypass) {
            1.0
        } else {
            (targetSleepFadeMultiplier * targetCrossfadeMultiplier)
                .coerceIn(0f, 1f)
                .toDouble()
        }

        val passthroughEligible = (activeEncoding == C.ENCODING_PCM_16BIT || activeEncoding == C.ENCODING_PCM_FLOAT) &&
            (bypass || (
                !eqProcessingNeeded &&
                    activeNormMode == NormalizationMode.OFF &&
                    targetGain >= 1.0 &&
                    currentGain >= 1.0
                )) &&
            currentNormGain == 1.0 &&
            !spectrumOn

        if (passthroughEligible) {
            currentAppliedGainDb = null
            val output = replaceOutputBuffer(remaining)
            copyBuffer(inputBuffer, output, remaining)
            return
        }

        val outputBytes = when (activeEncoding) {
            C.ENCODING_PCM_24BIT -> (remaining / 3) * 4
            else -> remaining
        }
        val output = replaceOutputBuffer(outputBytes)
        inputBuffer.order(ByteOrder.nativeOrder())
        output.order(ByteOrder.nativeOrder())

        val slewStep = 1.0 / (rate * GAIN_SLEW_SECONDS).coerceAtLeast(1.0)
        val trim = if (eqProcessingNeeded) headroomTrim else 1.0
        val applyLimiter = activeNormMode != NormalizationMode.OFF || (eqProcessingNeeded && eq.softLimiter)
        val stereoSpatialActive = eqProcessingNeeded &&
            channels == 2 &&
            (abs(eq.stereoWidth - 1f) >= 0.01f || eq.crossfeedLevel >= 0.01f || abs(eq.balance) >= 0.01f)
        val stereoWidthD = eq.stereoWidth.toDouble()
        val crossfeedD = eq.crossfeedLevel.toDouble()
        val balanceD = eq.balance.toDouble()

        val rateD = rate.toDouble().coerceAtLeast(1.0)
        val rmsAttackAlpha = 1.0 - exp(-1.0 / (rateD * RMS_ATTACK_SECONDS))
        val rmsReleaseAlpha = 1.0 - exp(-1.0 / (rateD * RMS_RELEASE_SECONDS))
        val gateReleaseAlpha = 1.0 - exp(-1.0 / (rateD * GATE_RELEASE_SECONDS))
        val gainAttackAlpha = 1.0 - exp(-1.0 / (rateD * DYNAMIC_ATTACK_SECONDS))
        val gainReleaseAlpha = 1.0 - exp(-1.0 / (rateD * DYNAMIC_RELEASE_SECONDS))
        val warmupLimit = (rate * RMS_WARMUP_SECONDS).roundToInt().coerceAtLeast(1)

        when (activeEncoding) {
            C.ENCODING_PCM_16BIT -> {
                val bytesPerFrame = channels * 2
                while (inputBuffer.remaining() >= bytesPerFrame) {
                    val fadeG = stepGain(targetGain, slewStep)
                    var sumSq = 0.0
                    for (ch in 0 until channels) {
                        var sample = inputBuffer.short.toDouble() / PCM_16_FULL_SCALE
                        if (!sample.isFinite()) sample = 0.0
                        if (eqProcessingNeeded) {
                            sample = processChannelBiquads(ch, channels, sample)
                        }
                        sample *= trim
                        if (!sample.isFinite()) sample = 0.0
                        frameScratch[ch] = sample
                    }
                    if (stereoSpatialActive) {
                        applyStereoStage(stereoWidthD, crossfeedD, balanceD)
                    }
                    var monoMix = 0.0
                    for (ch in 0 until channels) {
                        val s = frameScratch[ch]
                        sumSq += s * s
                        monoMix += s
                    }
                    monoMix /= channels.toDouble()
                    val normG = stepNormalizationGain(
                        mode = activeNormMode,
                        replayGainLinear = activeReplayGain,
                        frameEnergy = sumSq / channels,
                        slewStep = slewStep,
                        rmsAttackAlpha = rmsAttackAlpha,
                        rmsReleaseAlpha = rmsReleaseAlpha,
                        gateReleaseAlpha = gateReleaseAlpha,
                        gainAttackAlpha = gainAttackAlpha,
                        gainReleaseAlpha = gainReleaseAlpha,
                        warmupLimit = warmupLimit,
                    )
                    val totalGain = fadeG * normG
                    if (spectrumOn) {
                        pushSpectrumSample((monoMix * totalGain).toFloat(), rate)
                    }
                    for (ch in 0 until channels) {
                        var outSample = frameScratch[ch] * totalGain
                        if (applyLimiter) {
                            outSample = softLimit(outSample)
                        }
                        val outVal = (outSample * PCM_16_FULL_SCALE).let { scaled ->
                            if (scaled.isFinite()) {
                                scaled.roundToInt()
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            } else {
                                0
                            }
                        }
                        output.putShort(outVal.toShort())
                    }
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                val bytesPerFrame = channels * 4
                while (inputBuffer.remaining() >= bytesPerFrame) {
                    val fadeG = stepGain(targetGain, slewStep)
                    var sumSq = 0.0
                    for (ch in 0 until channels) {
                        var sample = inputBuffer.float.toDouble()
                        if (!sample.isFinite()) sample = 0.0
                        if (eqProcessingNeeded) {
                            sample = processChannelBiquads(ch, channels, sample)
                        }
                        sample *= trim
                        if (!sample.isFinite()) sample = 0.0
                        frameScratch[ch] = sample
                    }
                    if (stereoSpatialActive) {
                        applyStereoStage(stereoWidthD, crossfeedD, balanceD)
                    }
                    var monoMix = 0.0
                    for (ch in 0 until channels) {
                        val s = frameScratch[ch]
                        sumSq += s * s
                        monoMix += s
                    }
                    monoMix /= channels.toDouble()
                    val normG = stepNormalizationGain(
                        mode = activeNormMode,
                        replayGainLinear = activeReplayGain,
                        frameEnergy = sumSq / channels,
                        slewStep = slewStep,
                        rmsAttackAlpha = rmsAttackAlpha,
                        rmsReleaseAlpha = rmsReleaseAlpha,
                        gateReleaseAlpha = gateReleaseAlpha,
                        gainAttackAlpha = gainAttackAlpha,
                        gainReleaseAlpha = gainReleaseAlpha,
                        warmupLimit = warmupLimit,
                    )
                    val totalGain = fadeG * normG
                    if (spectrumOn) {
                        pushSpectrumSample((monoMix * totalGain).toFloat(), rate)
                    }
                    for (ch in 0 until channels) {
                        var outSample = frameScratch[ch] * totalGain
                        if (applyLimiter) {
                            outSample = softLimit(outSample)
                        }
                        val outVal = outSample.toFloat().let { scaled ->
                            if (scaled.isFinite()) scaled.coerceIn(-1.0f, 1.0f) else 0f
                        }
                        output.putFloat(outVal)
                    }
                }
            }
            C.ENCODING_PCM_24BIT -> {
                val bytesPerFrame = channels * 3
                val littleEndian = inputBuffer.order() == ByteOrder.LITTLE_ENDIAN
                while (inputBuffer.remaining() >= bytesPerFrame) {
                    val fadeG = stepGain(targetGain, slewStep)
                    var sumSq = 0.0
                    for (ch in 0 until channels) {
                        val b0 = inputBuffer.get().toInt() and 0xFF
                        val b1 = inputBuffer.get().toInt() and 0xFF
                        val b2 = inputBuffer.get().toInt() and 0xFF
                        val raw24 = if (littleEndian) {
                            (b0 or (b1 shl 8) or (b2 shl 16)).let { if ((it and 0x800000) != 0) it or -0x1000000 else it }
                        } else {
                            ((b0 shl 16) or (b1 shl 8) or b2).let { if ((it and 0x800000) != 0) it or -0x1000000 else it }
                        }
                        var sample = raw24.toDouble() / 8388608.0
                        if (!sample.isFinite()) sample = 0.0
                        if (eqProcessingNeeded) {
                            sample = processChannelBiquads(ch, channels, sample)
                        }
                        sample *= trim
                        if (!sample.isFinite()) sample = 0.0
                        frameScratch[ch] = sample
                    }
                    if (stereoSpatialActive) {
                        applyStereoStage(stereoWidthD, crossfeedD, balanceD)
                    }
                    var monoMix = 0.0
                    for (ch in 0 until channels) {
                        val s = frameScratch[ch]
                        sumSq += s * s
                        monoMix += s
                    }
                    monoMix /= channels.toDouble()
                    val normG = stepNormalizationGain(
                        mode = activeNormMode,
                        replayGainLinear = activeReplayGain,
                        frameEnergy = sumSq / channels,
                        slewStep = slewStep,
                        rmsAttackAlpha = rmsAttackAlpha,
                        rmsReleaseAlpha = rmsReleaseAlpha,
                        gateReleaseAlpha = gateReleaseAlpha,
                        gainAttackAlpha = gainAttackAlpha,
                        gainReleaseAlpha = gainReleaseAlpha,
                        warmupLimit = warmupLimit,
                    )
                    val totalGain = fadeG * normG
                    if (spectrumOn) {
                        pushSpectrumSample((monoMix * totalGain).toFloat(), rate)
                    }
                    for (ch in 0 until channels) {
                        var outSample = frameScratch[ch] * totalGain
                        if (applyLimiter) {
                            outSample = softLimit(outSample)
                        }
                        val outVal = outSample.toFloat().let { scaled ->
                            if (scaled.isFinite()) scaled.coerceIn(-1.0f, 1.0f) else 0f
                        }
                        output.putFloat(outVal)
                    }
                }
            }
            C.ENCODING_PCM_32BIT -> {
                val bytesPerFrame = channels * 4
                while (inputBuffer.remaining() >= bytesPerFrame) {
                    val fadeG = stepGain(targetGain, slewStep)
                    var sumSq = 0.0
                    for (ch in 0 until channels) {
                        var sample = inputBuffer.int.toDouble() / 2147483648.0
                        if (!sample.isFinite()) sample = 0.0
                        if (eqProcessingNeeded) {
                            sample = processChannelBiquads(ch, channels, sample)
                        }
                        sample *= trim
                        if (!sample.isFinite()) sample = 0.0
                        frameScratch[ch] = sample
                    }
                    if (stereoSpatialActive) {
                        applyStereoStage(stereoWidthD, crossfeedD, balanceD)
                    }
                    var monoMix = 0.0
                    for (ch in 0 until channels) {
                        val s = frameScratch[ch]
                        sumSq += s * s
                        monoMix += s
                    }
                    monoMix /= channels.toDouble()
                    val normG = stepNormalizationGain(
                        mode = activeNormMode,
                        replayGainLinear = activeReplayGain,
                        frameEnergy = sumSq / channels,
                        slewStep = slewStep,
                        rmsAttackAlpha = rmsAttackAlpha,
                        rmsReleaseAlpha = rmsReleaseAlpha,
                        gateReleaseAlpha = gateReleaseAlpha,
                        gainAttackAlpha = gainAttackAlpha,
                        gainReleaseAlpha = gainReleaseAlpha,
                        warmupLimit = warmupLimit,
                    )
                    val totalGain = fadeG * normG
                    if (spectrumOn) {
                        pushSpectrumSample((monoMix * totalGain).toFloat(), rate)
                    }
                    for (ch in 0 until channels) {
                        var outSample = frameScratch[ch] * totalGain
                        if (applyLimiter) {
                            outSample = softLimit(outSample)
                        }
                        val outVal = outSample.toFloat().let { scaled ->
                            if (scaled.isFinite()) scaled.coerceIn(-1.0f, 1.0f) else 0f
                        }
                        output.putFloat(outVal)
                    }
                }
            }
        }

        currentAppliedGainDb = if (activeNormMode == NormalizationMode.OFF) {
            null
        } else {
            val db = (20.0 * log10(currentNormGain.coerceAtLeast(1e-4))).toFloat()
            if (db.isFinite()) db else null
        }

        if (activeEncoding == C.ENCODING_PCM_16BIT || activeEncoding == C.ENCODING_PCM_FLOAT) {
            while (inputBuffer.hasRemaining()) {
                output.put(inputBuffer.get())
            }
        } else {
            inputBuffer.position(inputBuffer.limit())
        }
        output.flip()
    }

    override fun onFlush() {
        // Seek or format change: clear filter and dynamic envelope history, keep user settings intact.
        clearFilterState()
        dynamicRmsSq = 0.0
        dynamicGateRmsSq = 0.0
        dynamicGain = 1.0
        dynamicWarmupFrames = 0
        val (activeMode, activeRg) = synchronized(paramLock) {
            normalizationMode to targetReplayGainLinear.toDouble()
        }
        currentNormGain = when (activeMode) {
            NormalizationMode.REPLAYGAIN_TRACK, NormalizationMode.REPLAYGAIN_ALBUM -> activeRg
            NormalizationMode.OFF, NormalizationMode.DYNAMIC -> 1.0
        }
        currentGain = (targetSleepFadeMultiplier * targetCrossfadeMultiplier)
            .coerceIn(0f, 1f)
            .toDouble()
    }

    override fun onReset() {
        encoding = C.ENCODING_INVALID
        sampleRate = 0
        channelCount = 0
        wasEqActive = false
        wasNormMode = NormalizationMode.OFF
        clearFilterState()
        fftRing.fill(0f)
        fftWriteIndex = 0
        fftSamplesSinceHop = 0
        dynamicRmsSq = 0.0
        dynamicGateRmsSq = 0.0
        dynamicGain = 1.0
        dynamicWarmupFrames = 0
        currentNormGain = 1.0
        currentAppliedGainDb = null
        currentGain = (targetSleepFadeMultiplier * targetCrossfadeMultiplier)
            .coerceIn(0f, 1f)
            .toDouble()
        synchronized(paramLock) {
            coefficientsDirty = true
        }
    }

    private fun ensureChannelState(channels: Int) {
        val required = TOTAL_BIQUAD_STAGES * channels
        if (x1.size != required) {
            x1 = DoubleArray(required)
            x2 = DoubleArray(required)
            y1 = DoubleArray(required)
            y2 = DoubleArray(required)
        }
        if (frameScratch.size != channels) {
            frameScratch = DoubleArray(channels)
        }
    }

    private fun clearFilterState() {
        x1.fill(0.0)
        x2.fill(0.0)
        y1.fill(0.0)
        y2.fill(0.0)
        crossfeedLpLeft = 0.0
        crossfeedLpRight = 0.0
    }

    private fun recomputeCoefficients(rate: Int, state: EqualizerState) {
        val rateD = rate.toDouble()
        for (band in 0 until BAND_COUNT) {
            val cfg = state.bands.getOrNull(band)
            if (cfg == null || !cfg.enabled) {
                setIdentityStage(band)
                continue
            }
            val coeffs = computeBiquadCoeffs(
                type = cfg.type,
                freqHz = cfg.freqHz.toDouble(),
                gainDb = cfg.gainDb.toDouble(),
                q = cfg.q.toDouble(),
                sampleRate = rateD,
            )
            applyStageCoeffs(band, coeffs)
        }

        // Stage 10: Bass tone shelf (100 Hz Low Shelf)
        if (abs(state.bassToneDb) >= 0.01f) {
            applyStageCoeffs(
                BAND_COUNT,
                computeBiquadCoeffs(
                    type = EqFilterType.LOW_SHELF,
                    freqHz = EqDefaults.BASS_SHELF_FREQ_HZ,
                    gainDb = state.bassToneDb.toDouble(),
                    q = EqDefaults.TONE_SHELF_Q,
                    sampleRate = rateD,
                ),
            )
        } else {
            setIdentityStage(BAND_COUNT)
        }

        // Stage 11: Treble tone shelf (8 kHz High Shelf)
        if (abs(state.trebleToneDb) >= 0.01f) {
            applyStageCoeffs(
                BAND_COUNT + 1,
                computeBiquadCoeffs(
                    type = EqFilterType.HIGH_SHELF,
                    freqHz = EqDefaults.TREBLE_SHELF_FREQ_HZ,
                    gainDb = state.trebleToneDb.toDouble(),
                    q = EqDefaults.TONE_SHELF_Q,
                    sampleRate = rateD,
                ),
            )
        } else {
            setIdentityStage(BAND_COUNT + 1)
        }

        val netTrimDb = state.preampDb + computeAutoHeadroomTrimDb(state)
        headroomTrim = 10.0.pow(netTrimDb.toDouble() / 20.0)
    }

    private fun setIdentityStage(stage: Int) {
        b0[stage] = 1.0
        b1[stage] = 0.0
        b2[stage] = 0.0
        a1[stage] = 0.0
        a2[stage] = 0.0
        stageBypassed[stage] = true
    }

    private fun applyStageCoeffs(stage: Int, coeffs: DoubleArray) {
        val isIdentity = coeffs[0] == 1.0 && coeffs[1] == 0.0 && coeffs[2] == 0.0 && coeffs[3] == 0.0 && coeffs[4] == 0.0
        b0[stage] = coeffs[0]
        b1[stage] = coeffs[1]
        b2[stage] = coeffs[2]
        a1[stage] = coeffs[3]
        a2[stage] = coeffs[4]
        stageBypassed[stage] = isIdentity
    }

    private fun processChannelBiquads(channel: Int, channels: Int, input: Double): Double {
        var sample = input
        for (stage in 0 until TOTAL_BIQUAD_STAGES) {
            if (stageBypassed[stage]) continue
            val idx = stage * channels + channel
            val x1Prev = x1[idx]
            val x2Prev = x2[idx]
            val y1Prev = y1[idx]
            val y2Prev = y2[idx]

            val y = b0[stage] * sample +
                b1[stage] * x1Prev +
                b2[stage] * x2Prev -
                a1[stage] * y1Prev -
                a2[stage] * y2Prev
            val safeY = if (y.isFinite()) y else 0.0

            x2[idx] = x1Prev
            x1[idx] = sample
            y2[idx] = y1Prev
            y1[idx] = safeY
            sample = safeY
        }
        return sample
    }

    private fun applyStereoStage(width: Double, crossfeedLevel: Double, balance: Double) {
        var left = frameScratch[0]
        var right = frameScratch[1]

        // 1. Mid/Side Stereo Width (1.0 = original, 0.0 = mono, >1.0 = wider soundstage).
        if (abs(width - 1.0) >= 0.01) {
            val mid = 0.5 * (left + right)
            val side = 0.5 * (left - right) * width
            left = mid + side
            right = mid - side
        }

        // 2. BS2B-style Headphone Crossfeed (700 Hz single-pole low-passed opposite-ear bleed).
        if (crossfeedLevel >= 0.01) {
            crossfeedLpLeft += crossfeedLpAlpha * (left - crossfeedLpLeft)
            crossfeedLpRight += crossfeedLpAlpha * (right - crossfeedLpRight)
            if (!crossfeedLpLeft.isFinite()) crossfeedLpLeft = 0.0
            if (!crossfeedLpRight.isFinite()) crossfeedLpRight = 0.0
            val feed = crossfeedLevel * 0.35
            val direct = 1.0 - feed * 0.45
            val cfL = direct * left + feed * crossfeedLpRight
            val cfR = direct * right + feed * crossfeedLpLeft
            left = cfL
            right = cfR
        }

        // 3. Stereo L/R Balance (-1.0 = Left, +1.0 = Right).
        if (balance < -0.01) {
            right *= (1.0 + balance).coerceIn(0.0, 1.0)
        } else if (balance > 0.01) {
            left *= (1.0 - balance).coerceIn(0.0, 1.0)
        }

        frameScratch[0] = left
        frameScratch[1] = right
    }

    private fun pushSpectrumSample(monoSample: Float, rate: Int) {
        fftRing[fftWriteIndex] = if (monoSample.isFinite()) monoSample else 0f
        fftWriteIndex = (fftWriteIndex + 1) and (FFT_SIZE - 1)
        fftSamplesSinceHop++
        if (fftSamplesSinceHop >= FFT_HOP_SIZE) {
            fftSamplesSinceHop = 0
            computeSpectrumFrame(rate)
        }
    }

    private fun computeSpectrumFrame(rate: Int) {
        val start = fftWriteIndex
        for (i in 0 until FFT_SIZE) {
            val ringIdx = (start + i) and (FFT_SIZE - 1)
            val revIdx = bitRev[i]
            fftReal[revIdx] = fftRing[ringIdx] * hannWindow[i]
            fftImag[revIdx] = 0f
        }

        // Iterative in-place radix-2 Cooley-Tukey FFT.
        var size = 2
        while (size <= FFT_SIZE) {
            val half = size ushr 1
            val angleStep = -2.0 * PI / size
            for (k in 0 until FFT_SIZE step size) {
                for (j in 0 until half) {
                    val angle = angleStep * j
                    val wRe = cos(angle).toFloat()
                    val wIm = sin(angle).toFloat()
                    val evenIdx = k + j
                    val oddIdx = evenIdx + half
                    val oddRe = fftReal[oddIdx]
                    val oddIm = fftImag[oddIdx]
                    val tRe = wRe * oddRe - wIm * oddIm
                    val tIm = wRe * oddIm + wIm * oddRe
                    fftReal[oddIdx] = fftReal[evenIdx] - tRe
                    fftImag[oddIdx] = fftImag[evenIdx] - tIm
                    fftReal[evenIdx] += tRe
                    fftImag[evenIdx] += tIm
                }
            }
            size = size shl 1
        }

        val halfBins = FFT_SIZE / 2
        val binHz = rate.toDouble().coerceAtLeast(8000.0) / FFT_SIZE.toDouble()
        val minFreq = 30.0
        val maxFreq = minOf(18000.0, rate * 0.45)
        val logSpan = ln(maxFreq / minFreq)

        for (bar in 0 until SPECTRUM_BAR_COUNT) {
            val f0 = minFreq * kotlin.math.exp(logSpan * bar / SPECTRUM_BAR_COUNT)
            val f1 = minFreq * kotlin.math.exp(logSpan * (bar + 1) / SPECTRUM_BAR_COUNT)
            val binStart = max(1, (f0 / binHz).toInt()).coerceAtMost(halfBins - 1)
            val binEnd = max(binStart, (f1 / binHz).roundToInt()).coerceAtMost(halfBins - 1)
            var peakMag = 0.0
            for (b in binStart..binEnd) {
                val re = fftReal[b].toDouble()
                val im = fftImag[b].toDouble()
                val mag = sqrt(re * re + im * im) / (FFT_SIZE * 0.25)
                if (mag > peakMag) peakMag = mag
            }
            val db = 20.0 * log10(max(1e-4, peakMag))
            val norm = ((db + 60.0) / 54.0).coerceIn(0.0, 1.0).toFloat()
            val prev = spectrumScratch[bar]
            spectrumScratch[bar] = if (norm > prev) {
                prev + (norm - prev) * 0.65f
            } else {
                prev + (norm - prev) * 0.28f
            }
        }

        synchronized(spectrumLock) {
            for (i in 0 until SPECTRUM_BAR_COUNT) {
                spectrumBars[i] = spectrumScratch[i]
            }
        }
    }

    private fun stepGain(target: Double, slewStep: Double): Double {
        val diff = target - currentGain
        if (abs(diff) <= slewStep) {
            currentGain = target
        } else if (diff > 0.0) {
            currentGain += slewStep
        } else {
            currentGain -= slewStep
        }
        return currentGain
    }

    private fun stepNormGain(target: Double, slewStep: Double): Double {
        val diff = target - currentNormGain
        if (abs(diff) <= slewStep) {
            currentNormGain = target
        } else if (diff > 0.0) {
            currentNormGain += slewStep
        } else {
            currentNormGain -= slewStep
        }
        return currentNormGain
    }

    private fun stepNormalizationGain(
        mode: NormalizationMode,
        replayGainLinear: Double,
        frameEnergy: Double,
        slewStep: Double,
        rmsAttackAlpha: Double,
        rmsReleaseAlpha: Double,
        gateReleaseAlpha: Double,
        gainAttackAlpha: Double,
        gainReleaseAlpha: Double,
        warmupLimit: Int,
    ): Double {
        return when (mode) {
            NormalizationMode.OFF -> stepNormGain(1.0, slewStep)
            NormalizationMode.REPLAYGAIN_TRACK,
            NormalizationMode.REPLAYGAIN_ALBUM,
            -> stepNormGain(replayGainLinear, slewStep)
            NormalizationMode.DYNAMIC -> {
                val safeEnergy = if (frameEnergy.isFinite() && frameEnergy >= 0.0) frameEnergy else 0.0
                val rmsAlpha = if (safeEnergy > dynamicRmsSq) rmsAttackAlpha else rmsReleaseAlpha
                dynamicRmsSq += rmsAlpha * (safeEnergy - dynamicRmsSq)
                if (!dynamicRmsSq.isFinite() || dynamicRmsSq < 0.0) {
                    dynamicRmsSq = 0.0
                }
                val gateAlpha = if (safeEnergy > dynamicGateRmsSq) rmsAttackAlpha else gateReleaseAlpha
                dynamicGateRmsSq += gateAlpha * (safeEnergy - dynamicGateRmsSq)
                if (!dynamicGateRmsSq.isFinite() || dynamicGateRmsSq < 0.0) {
                    dynamicGateRmsSq = 0.0
                }
                val rms = sqrt(dynamicRmsSq)
                val gateRms = sqrt(dynamicGateRmsSq)
                if (gateRms >= SILENCE_GATE_RMS && rms >= SILENCE_GATE_RMS) {
                    if (dynamicWarmupFrames < warmupLimit) {
                        dynamicWarmupFrames += 1
                    }
                    val rawDesired = (TARGET_RMS_LINEAR / rms).coerceIn(MIN_DYNAMIC_GAIN, MAX_DYNAMIC_GAIN)
                    val desiredGain = if (dynamicWarmupFrames < warmupLimit && rawDesired > dynamicGain) {
                        dynamicGain
                    } else {
                        rawDesired
                    }
                    val gainAlpha = if (desiredGain < dynamicGain) gainAttackAlpha else gainReleaseAlpha
                    dynamicGain += gainAlpha * (desiredGain - dynamicGain)
                    if (!dynamicGain.isFinite()) {
                        dynamicGain = 1.0
                    } else {
                        dynamicGain = dynamicGain.coerceIn(MIN_DYNAMIC_GAIN, MAX_DYNAMIC_GAIN)
                    }
                }
                currentNormGain = dynamicGain
                dynamicGain
            }
        }
    }

    private fun softLimit(sample: Double): Double {
        if (!sample.isFinite()) return 0.0
        val mag = abs(sample)
        if (mag <= SOFT_LIMIT_KNEE) return sample
        val limitedMag = SOFT_LIMIT_KNEE + SOFT_LIMIT_HEADROOM * tanh((mag - SOFT_LIMIT_KNEE) / SOFT_LIMIT_HEADROOM)
        val clamped = limitedMag.coerceAtMost(SOFT_LIMIT_CEILING)
        return if (sample >= 0.0) clamped else -clamped
    }

    private fun copyBuffer(src: ByteBuffer, dst: ByteBuffer, size: Int) {
        if (src === dst) {
            dst.position(0)
            dst.limit(size)
            return
        }
        val pos = src.position()
        for (i in 0 until size) {
            dst.put(src.get(pos + i))
        }
        src.position(pos + size)
        dst.flip()
    }

    companion object {
        const val BAND_COUNT = EqDefaults.BAND_COUNT
        const val TOTAL_BIQUAD_STAGES = BAND_COUNT + 2
        val BAND_FREQUENCIES_HZ = EqDefaults.BAND_FREQUENCIES_HZ
        const val SPECTRUM_BAR_COUNT = 32
        private const val FFT_BITS = 9
        private const val FFT_SIZE = 1 shl FFT_BITS // 512
        private const val FFT_HOP_SIZE = 512
        private const val CROSSFEED_LP_HZ = 700.0
        const val Q_FACTOR = 1.41
        const val MIN_EQ_DB = EqDefaults.MIN_DB
        const val MAX_EQ_DB = EqDefaults.MAX_DB
        const val MIN_REPLAYGAIN_LINEAR = 0.125f
        const val MAX_REPLAYGAIN_LINEAR = 4.0f
        const val SOFT_LIMIT_CEILING = 0.98
        private const val SOFT_LIMIT_KNEE = 0.92
        private const val SOFT_LIMIT_HEADROOM = SOFT_LIMIT_CEILING - SOFT_LIMIT_KNEE
        private const val PCM_16_FULL_SCALE = 32768.0
        private const val GAIN_SLEW_SECONDS = 0.020
        private const val RMS_ATTACK_SECONDS = 0.015
        private const val RMS_RELEASE_SECONDS = 0.050
        private const val GATE_RELEASE_SECONDS = 0.008
        private const val RMS_WARMUP_SECONDS = 0.025
        private const val DYNAMIC_ATTACK_SECONDS = 0.040
        private const val DYNAMIC_RELEASE_SECONDS = 0.450
        private val TARGET_RMS_LINEAR = 10.0.pow(-14.0 / 20.0)
        private val SILENCE_GATE_RMS = 10.0.pow(-50.0 / 20.0)
        private val MIN_DYNAMIC_GAIN = 10.0.pow(-12.0 / 20.0)
        private val MAX_DYNAMIC_GAIN = 10.0.pow(10.0 / 20.0)
    }
}
