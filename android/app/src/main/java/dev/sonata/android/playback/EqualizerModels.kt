package dev.sonata.android.playback

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Filter topology supported by each stage of Sonata's 10-band studio equalizer DSP bank.
 */
enum class EqFilterType(val wireCode: String) {
    PEAKING("PK"),
    LOW_SHELF("LS"),
    HIGH_SHELF("HS"),
    LOW_PASS("LP"),
    HIGH_PASS("HP");

    companion object {
        fun fromWireCode(raw: String?): EqFilterType {
            val code = raw?.trim()?.uppercase().orEmpty()
            return when (code) {
                "LS", "LSC", "LOW_SHELF" -> LOW_SHELF
                "HS", "HSC", "HIGH_SHELF" -> HIGH_SHELF
                "LP", "LPQ", "LOW_PASS" -> LOW_PASS
                "HP", "HPQ", "HIGH_PASS" -> HIGH_PASS
                else -> PEAKING
            }
        }
    }
}

/**
 * Single parametric/graphic filter stage configuration.
 */
@Immutable
data class EqBandConfig(
    val freqHz: Float,
    val gainDb: Float = 0f,
    val q: Float = EqDefaults.DEFAULT_Q,
    val type: EqFilterType = EqFilterType.PEAKING,
    val enabled: Boolean = true,
) {
    fun sanitized(fallbackFreqHz: Float): EqBandConfig = copy(
        freqHz = if (freqHz.isFinite()) freqHz.coerceIn(EqDefaults.MIN_FREQ_HZ, EqDefaults.MAX_FREQ_HZ) else fallbackFreqHz,
        gainDb = if (gainDb.isFinite()) gainDb.coerceIn(EqDefaults.MIN_DB, EqDefaults.MAX_DB) else 0f,
        q = if (q.isFinite()) q.coerceIn(EqDefaults.MIN_Q, EqDefaults.MAX_Q) else EqDefaults.DEFAULT_Q,
    )
}

/**
 * Complete studio DSP state covering 10 graphic/parametric bands, tone shelves, headroom, and stereo stage.
 */
@Immutable
data class EqualizerState(
    val enabled: Boolean = false,
    val bands: List<EqBandConfig> = defaultEqualizerBands(),
    val preampDb: Float = 0f,
    val autoHeadroom: Boolean = true,
    val softLimiter: Boolean = true,
    val bassToneDb: Float = 0f,
    val trebleToneDb: Float = 0f,
    val balance: Float = 0f,
    val stereoWidth: Float = 1f,
    val crossfeedLevel: Float = 0f,
    val activePresetName: String = "Flat",
) {
    fun bandsDb(): List<Float> = List(EqDefaults.BAND_COUNT) { idx ->
        bands.getOrNull(idx)?.gainDb ?: 0f
    }

    fun sanitized(): EqualizerState {
        val cleanBands = List(EqDefaults.BAND_COUNT) { idx ->
            val defaultFreq = EqDefaults.BAND_FREQUENCIES_HZ[idx]
            bands.getOrNull(idx)?.sanitized(defaultFreq) ?: EqBandConfig(freqHz = defaultFreq)
        }
        return copy(
            bands = cleanBands,
            preampDb = clampEqGainDb(preampDb),
            bassToneDb = clampEqGainDb(bassToneDb),
            trebleToneDb = clampEqGainDb(trebleToneDb),
            balance = if (balance.isFinite()) balance.coerceIn(-1f, 1f) else 0f,
            stereoWidth = if (stereoWidth.isFinite()) stereoWidth.coerceIn(0f, 1.5f) else 1f,
            crossfeedLevel = if (crossfeedLevel.isFinite()) crossfeedLevel.coerceIn(0f, 1f) else 0f,
            activePresetName = activePresetName.trim().takeIf { it.isNotEmpty() } ?: "Flat",
        )
    }

    fun withBandGains(gainsDb: List<Float>, presetName: String = activePresetName): EqualizerState {
        val cleanGains = migrateOrSanitizeBands(gainsDb)
        val updated = List(EqDefaults.BAND_COUNT) { idx ->
            val existing = bands.getOrNull(idx) ?: EqBandConfig(freqHz = EqDefaults.BAND_FREQUENCIES_HZ[idx])
            existing.copy(
                freqHz = EqDefaults.BAND_FREQUENCIES_HZ[idx],
                gainDb = cleanGains[idx],
                type = EqFilterType.PEAKING,
                q = EqDefaults.DEFAULT_Q,
                enabled = true,
            )
        }
        return copy(bands = updated, activePresetName = presetName).sanitized()
    }

    fun hasNonFlatDspStage(): Boolean {
        if (!enabled) return false
        if (abs(preampDb) >= 0.05f) return true
        if (abs(bassToneDb) >= 0.05f || abs(trebleToneDb) >= 0.05f) return true
        if (abs(balance) >= 0.01f || abs(stereoWidth - 1f) >= 0.01f || crossfeedLevel >= 0.01f) return true
        return bands.any { band ->
            band.enabled && (band.type == EqFilterType.LOW_PASS ||
                band.type == EqFilterType.HIGH_PASS ||
                abs(band.gainDb) >= 0.05f)
        }
    }

    fun toJsonString(): String {
        val clean = sanitized()
        return JSONObject().apply {
            put("enabled", clean.enabled)
            put("preamp_db", clean.preampDb.toDouble())
            put("auto_headroom", clean.autoHeadroom)
            put("soft_limiter", clean.softLimiter)
            put("bass_tone_db", clean.bassToneDb.toDouble())
            put("treble_tone_db", clean.trebleToneDb.toDouble())
            put("balance", clean.balance.toDouble())
            put("stereo_width", clean.stereoWidth.toDouble())
            put("crossfeed_level", clean.crossfeedLevel.toDouble())
            put("active_preset_name", clean.activePresetName)
            put(
                "bands",
                JSONArray().apply {
                    clean.bands.forEach { b ->
                        put(
                            JSONObject().apply {
                                put("freq_hz", b.freqHz.toDouble())
                                put("gain_db", b.gainDb.toDouble())
                                put("q", b.q.toDouble())
                                put("type", b.type.wireCode)
                                put("enabled", b.enabled)
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    companion object {
        fun fromJsonString(raw: String?): EqualizerState? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                val bandsArr = obj.optJSONArray("bands")
                val parsedBands = if (bandsArr != null && bandsArr.length() > 0) {
                    if (bandsArr.length() == EqDefaults.LEGACY_BAND_COUNT) {
                        val legacy = List(EqDefaults.LEGACY_BAND_COUNT) { idx ->
                            bandsArr.optJSONObject(idx)?.optDouble("gain_db", 0.0)?.toFloat() ?: 0f
                        }
                        val migrated = migrateLegacy5To10(legacy)
                        defaultEqualizerBands(migrated)
                    } else {
                        List(EqDefaults.BAND_COUNT) { idx ->
                            val defaultFreq = EqDefaults.BAND_FREQUENCIES_HZ[idx]
                            val bObj = if (idx < bandsArr.length()) bandsArr.optJSONObject(idx) else null
                            if (bObj == null) {
                                EqBandConfig(freqHz = defaultFreq)
                            } else {
                                EqBandConfig(
                                    freqHz = bObj.optDouble("freq_hz", defaultFreq.toDouble()).toFloat(),
                                    gainDb = bObj.optDouble("gain_db", 0.0).toFloat(),
                                    q = bObj.optDouble("q", EqDefaults.DEFAULT_Q.toDouble()).toFloat(),
                                    type = EqFilterType.fromWireCode(bObj.optString("type", "PK")),
                                    enabled = bObj.optBoolean("enabled", true),
                                )
                            }
                        }
                    }
                } else {
                    defaultEqualizerBands()
                }
                EqualizerState(
                    enabled = obj.optBoolean("enabled", false),
                    bands = parsedBands,
                    preampDb = obj.optDouble("preamp_db", 0.0).toFloat(),
                    autoHeadroom = obj.optBoolean("auto_headroom", true),
                    softLimiter = obj.optBoolean("soft_limiter", true),
                    bassToneDb = obj.optDouble("bass_tone_db", 0.0).toFloat(),
                    trebleToneDb = obj.optDouble("treble_tone_db", 0.0).toFloat(),
                    balance = obj.optDouble("balance", 0.0).toFloat(),
                    stereoWidth = obj.optDouble("stereo_width", 1.0).toFloat(),
                    crossfeedLevel = obj.optDouble("crossfeed_level", 0.0).toFloat(),
                    activePresetName = obj.optString("active_preset_name", "Flat"),
                ).sanitized()
            }.getOrNull()
        }
    }
}

object EqDefaults {
    const val BAND_COUNT = 10
    const val LEGACY_BAND_COUNT = 5
    const val MIN_DB = -12f
    const val MAX_DB = 12f
    const val MIN_FREQ_HZ = 20f
    const val MAX_FREQ_HZ = 20000f
    const val MIN_Q = 0.3f
    const val MAX_Q = 10.0f
    const val DEFAULT_Q = 1.41f
    const val BASS_SHELF_FREQ_HZ = 100.0
    const val TREBLE_SHELF_FREQ_HZ = 8000.0
    const val TONE_SHELF_Q = 0.707

    val BAND_FREQUENCIES_HZ = floatArrayOf(
        31f, 62f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f,
    )

    val BAND_LABELS = listOf(
        "31 Hz",
        "62 Hz",
        "125 Hz",
        "250 Hz",
        "500 Hz",
        "1 kHz",
        "2 kHz",
        "4 kHz",
        "8 kHz",
        "16 kHz",
    )

    val LEGACY_FREQUENCIES_HZ = floatArrayOf(60f, 230f, 910f, 3600f, 14000f)

    /**
     * Built-in 10-band curves matching Rust `crates/sonata-runtime/src/config.rs` and `desktop-ui`.
     */
    val BUILTIN_EQ_PRESETS: List<Pair<String, List<Float>>> = listOf(
        "Flat" to listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Harman" to listOf(3.5f, 4.0f, 2.0f, 0f, -0.5f, 0f, 1.5f, 2.5f, 1.5f, 0.5f),
        "Bass Boost" to listOf(5.0f, 4.5f, 3.0f, 1.5f, 0f, 0f, 0.5f, 0.5f, 1.0f, 1.0f),
        "Deep Sub" to listOf(7.5f, 6.0f, 2.5f, 0f, -0.5f, 0f, 0.5f, 1.0f, 0.5f, 0f),
        "Vocal" to listOf(-2.0f, -1.5f, -0.5f, 0.5f, 2.0f, 3.5f, 4.0f, 3.0f, 1.0f, 0.5f),
        "Acoustic" to listOf(2.0f, 2.0f, 1.5f, 1.0f, 1.0f, 1.5f, 2.0f, 2.0f, 2.5f, 2.0f),
        "Electronic" to listOf(4.5f, 4.0f, 2.0f, 0.5f, -0.5f, -0.5f, 1.0f, 2.5f, 3.5f, 3.5f),
        "Rock" to listOf(4.0f, 3.5f, 2.0f, 0.5f, -1.0f, 0f, 1.5f, 3.0f, 3.5f, 3.0f),
        "Classical" to listOf(1.5f, 1.5f, 0.5f, 0f, 0f, 0.5f, 1.0f, 2.0f, 2.5f, 3.0f),
        "Late Night" to listOf(3.0f, 2.5f, 1.5f, 0.5f, 0f, 0f, -0.5f, -1.5f, -2.5f, -3.0f),
        "Treble Sparkle" to listOf(0f, 0f, 0f, 0f, 0f, 0.5f, 1.5f, 3.0f, 4.5f, 5.0f),
        "Podcast" to listOf(-4.0f, -3.0f, -1.0f, 0.5f, 2.5f, 4.0f, 4.0f, 2.5f, 1.0f, -1.0f),
    )

    val RESERVED_PRESET_NAMES: Set<String> = buildSet {
        BUILTIN_EQ_PRESETS.forEach { add(it.first) }
        add("Custom")
    }
}

fun clampEqGainDb(gainDb: Float): Float =
    if (gainDb.isFinite()) gainDb.coerceIn(EqDefaults.MIN_DB, EqDefaults.MAX_DB) else 0f

fun defaultEqualizerBands(gainsDb: List<Float> = emptyList()): List<EqBandConfig> =
    List(EqDefaults.BAND_COUNT) { idx ->
        EqBandConfig(
            freqHz = EqDefaults.BAND_FREQUENCIES_HZ[idx],
            gainDb = clampEqGainDb(gainsDb.getOrElse(idx) { 0f }),
            q = EqDefaults.DEFAULT_Q,
            type = EqFilterType.PEAKING,
            enabled = true,
        )
    }

/**
 * Log-frequency interpolation migrating legacy 5-band curves (`60..14000 Hz`) into 10 ISO bands (`31..16000 Hz`).
 */
fun migrateLegacy5To10(bands5: List<Float>): List<Float> {
    if (bands5.size != EqDefaults.LEGACY_BAND_COUNT) {
        return List(EqDefaults.BAND_COUNT) { idx -> clampEqGainDb(bands5.getOrElse(idx) { 0f }) }
    }
    val legacy = FloatArray(EqDefaults.LEGACY_BAND_COUNT) { idx -> clampEqGainDb(bands5[idx]) }
    return EqDefaults.BAND_FREQUENCIES_HZ.map { freq ->
        val logF = ln(freq.toDouble())
        val firstLog = ln(EqDefaults.LEGACY_FREQUENCIES_HZ[0].toDouble())
        val lastLog = ln(EqDefaults.LEGACY_FREQUENCIES_HZ[4].toDouble())
        val interpolated = when {
            logF <= firstLog -> legacy[0].toDouble()
            logF >= lastLog -> legacy[4].toDouble()
            else -> {
                var seg = 0
                for (i in 0 until 4) {
                    val l0 = ln(EqDefaults.LEGACY_FREQUENCIES_HZ[i].toDouble())
                    val l1 = ln(EqDefaults.LEGACY_FREQUENCIES_HZ[i + 1].toDouble())
                    if (logF in l0..l1) {
                        seg = i
                        break
                    }
                }
                val l0 = ln(EqDefaults.LEGACY_FREQUENCIES_HZ[seg].toDouble())
                val l1 = ln(EqDefaults.LEGACY_FREQUENCIES_HZ[seg + 1].toDouble())
                val t = ((logF - l0) / (l1 - l0)).coerceIn(0.0, 1.0)
                legacy[seg].toDouble() + (legacy[seg + 1].toDouble() - legacy[seg].toDouble()) * t
            }
        }
        clampEqGainDb(((interpolated * 2.0).roundToInt() / 2.0f))
    }
}

fun migrateOrSanitizeBands(rawBands: List<Float>): List<Float> =
    if (rawBands.size == EqDefaults.LEGACY_BAND_COUNT) {
        migrateLegacy5To10(rawBands)
    } else {
        List(EqDefaults.BAND_COUNT) { idx -> clampEqGainDb(rawBands.getOrElse(idx) { 0f }) }
    }

/**
 * Computes RBJ cookbook biquad coefficients `[b0, b1, b2, a1, a2]` normalized by `a0`.
 * Returns identity `[1, 0, 0, 0, 0]` when bypassed, gain is negligible on gain-driven types, or frequency exceeds Nyquist.
 */
fun computeBiquadCoeffs(
    type: EqFilterType,
    freqHz: Double,
    gainDb: Double,
    q: Double,
    sampleRate: Double,
): DoubleArray {
    if (sampleRate <= 0.0) return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0)
    val nyquist = sampleRate * 0.495
    if (nyquist <= 20.0 || !freqHz.isFinite() || freqHz >= nyquist || freqHz < 10.0) {
        return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0)
    }
    if (type != EqFilterType.LOW_PASS && type != EqFilterType.HIGH_PASS && abs(gainDb) < 0.01) {
        return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0)
    }

    val safeQ = if (q.isFinite()) q.coerceIn(0.1, 20.0) else EqDefaults.DEFAULT_Q.toDouble()
    val w0 = 2.0 * PI * freqHz / sampleRate
    val cosW0 = cos(w0)
    val sinW0 = sin(w0)
    val alpha = sinW0 / (2.0 * safeQ)
    val amp = 10.0.pow(gainDb.coerceIn(-24.0, 24.0) / 40.0)

    val b0: Double
    val b1: Double
    val b2: Double
    val a0: Double
    val a1: Double
    val a2: Double

    when (type) {
        EqFilterType.PEAKING -> {
            b0 = 1.0 + alpha * amp
            b1 = -2.0 * cosW0
            b2 = 1.0 - alpha * amp
            a0 = 1.0 + alpha / amp
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha / amp
        }
        EqFilterType.LOW_SHELF -> {
            val twoSqrtAAlpha = 2.0 * sqrt(amp) * alpha
            b0 = amp * ((amp + 1.0) - (amp - 1.0) * cosW0 + twoSqrtAAlpha)
            b1 = 2.0 * amp * ((amp - 1.0) - (amp + 1.0) * cosW0)
            b2 = amp * ((amp + 1.0) - (amp - 1.0) * cosW0 - twoSqrtAAlpha)
            a0 = (amp + 1.0) + (amp - 1.0) * cosW0 + twoSqrtAAlpha
            a1 = -2.0 * ((amp - 1.0) + (amp + 1.0) * cosW0)
            a2 = (amp + 1.0) + (amp - 1.0) * cosW0 - twoSqrtAAlpha
        }
        EqFilterType.HIGH_SHELF -> {
            val twoSqrtAAlpha = 2.0 * sqrt(amp) * alpha
            b0 = amp * ((amp + 1.0) + (amp - 1.0) * cosW0 + twoSqrtAAlpha)
            b1 = -2.0 * amp * ((amp - 1.0) + (amp + 1.0) * cosW0)
            b2 = amp * ((amp + 1.0) + (amp - 1.0) * cosW0 - twoSqrtAAlpha)
            a0 = (amp + 1.0) - (amp - 1.0) * cosW0 + twoSqrtAAlpha
            a1 = 2.0 * ((amp - 1.0) - (amp + 1.0) * cosW0)
            a2 = (amp + 1.0) - (amp - 1.0) * cosW0 - twoSqrtAAlpha
        }
        EqFilterType.LOW_PASS -> {
            b0 = (1.0 - cosW0) * 0.5
            b1 = 1.0 - cosW0
            b2 = (1.0 - cosW0) * 0.5
            a0 = 1.0 + alpha
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha
        }
        EqFilterType.HIGH_PASS -> {
            b0 = (1.0 + cosW0) * 0.5
            b1 = -(1.0 + cosW0)
            b2 = (1.0 + cosW0) * 0.5
            a0 = 1.0 + alpha
            a1 = -2.0 * cosW0
            a2 = 1.0 - alpha
        }
    }

    val invA0 = 1.0 / a0
    return doubleArrayOf(b0 * invA0, b1 * invA0, b2 * invA0, a1 * invA0, a2 * invA0)
}

/**
 * Evaluates a normalized biquad filter's magnitude response in dB at [evalFreqHz].
 */
fun evaluateBiquadResponseDb(coeffs: DoubleArray, evalFreqHz: Double, sampleRate: Double): Double {
    val w = 2.0 * PI * evalFreqHz / sampleRate
    val cosW = cos(w)
    val sinW = sin(w)
    val cos2W = cos(2.0 * w)
    val sin2W = sin(2.0 * w)

    val numRe = coeffs[0] + coeffs[1] * cosW + coeffs[2] * cos2W
    val numIm = -coeffs[1] * sinW - coeffs[2] * sin2W
    val denRe = 1.0 + coeffs[3] * cosW + coeffs[4] * cos2W
    val denIm = -coeffs[3] * sinW - coeffs[4] * sin2W

    val numMag2 = numRe * numRe + numIm * numIm
    val denMag2 = max(1e-24, denRe * denRe + denIm * denIm)
    return 10.0 * log10(max(1e-12, numMag2 / denMag2))
}

/**
 * Evaluates the composite EQ magnitude curve across [frequenciesHz] including enabled bands, tone shelves, and preamp.
 */
fun computeCompositeResponseDb(
    state: EqualizerState,
    sampleRateHz: Float = 48_000f,
    frequenciesHz: FloatArray,
    includeAutoHeadroom: Boolean = false,
): FloatArray {
    val rate = sampleRateHz.toDouble().coerceAtLeast(8_000.0)
    val activeCoeffs = buildList {
        state.bands.forEach { band ->
            if (band.enabled) {
                add(
                    computeBiquadCoeffs(
                        type = band.type,
                        freqHz = band.freqHz.toDouble(),
                        gainDb = band.gainDb.toDouble(),
                        q = band.q.toDouble(),
                        sampleRate = rate,
                    ),
                )
            }
        }
        if (abs(state.bassToneDb) >= 0.01f) {
            add(
                computeBiquadCoeffs(
                    type = EqFilterType.LOW_SHELF,
                    freqHz = EqDefaults.BASS_SHELF_FREQ_HZ,
                    gainDb = state.bassToneDb.toDouble(),
                    q = EqDefaults.TONE_SHELF_Q,
                    sampleRate = rate,
                ),
            )
        }
        if (abs(state.trebleToneDb) >= 0.01f) {
            add(
                computeBiquadCoeffs(
                    type = EqFilterType.HIGH_SHELF,
                    freqHz = EqDefaults.TREBLE_SHELF_FREQ_HZ,
                    gainDb = state.trebleToneDb.toDouble(),
                    q = EqDefaults.TONE_SHELF_Q,
                    sampleRate = rate,
                ),
            )
        }
    }

    val trimDb = if (includeAutoHeadroom) computeAutoHeadroomTrimDb(state) else 0f
    return FloatArray(frequenciesHz.size) { idx ->
        val f = frequenciesHz[idx].toDouble().coerceIn(10.0, rate * 0.49)
        var sumDb = state.preampDb.toDouble() + trimDb.toDouble()
        for (coeffs in activeCoeffs) {
            sumDb += evaluateBiquadResponseDb(coeffs, f, rate)
        }
        sumDb.toFloat()
    }
}

/**
 * Computes the negative headroom compensation dB needed to keep positive peaks + preamp at or below `0 dBFS`.
 */
fun computeAutoHeadroomTrimDb(state: EqualizerState): Float {
    if (!state.autoHeadroom) return 0f
    var peakBoost = max(0f, max(state.bassToneDb, state.trebleToneDb))
    state.bands.forEach { b ->
        if (b.enabled && b.gainDb > peakBoost && b.type != EqFilterType.LOW_PASS && b.type != EqFilterType.HIGH_PASS) {
            peakBoost = b.gainDb
        }
    }
    val netPeak = peakBoost + clampEqGainDb(state.preampDb)
    return if (netPeak > 0f) -netPeak else 0f
}

/**
 * Parsed EqualizerAPO `.txt` AutoEQ parametric filter profile.
 */
data class ParsedAutoEqProfile(
    val preampDb: Float?,
    val bands: List<EqBandConfig>,
)

object AutoEqParser {
    private val PREAMP_REGEX = Regex("""^Preamp:\s*([+-]?\d+(?:\.\d+)?)\s*dB""", RegexOption.IGNORE_CASE)
    private val FILTER_REGEX = Regex(
        """^Filter\s+\d+\s*:\s*(ON|OFF)\s+(PK|LSC|LS|HSC|HS|LPQ|LP|HPQ|HP)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz(?:\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB)?(?:\s+Q\s+(\d+(?:\.\d+)?))?""",
        RegexOption.IGNORE_CASE,
    )

    fun parse(text: String): ParsedAutoEqProfile? {
        var preampDb: Float? = null
        val parsedFilters = ArrayList<EqBandConfig>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            PREAMP_REGEX.find(line)?.let { match ->
                val value = match.groupValues[1].toFloatOrNull()
                if (value != null && value.isFinite()) {
                    preampDb = clampEqGainDb(value)
                }
                return@forEach
            }
            FILTER_REGEX.find(line)?.let { match ->
                val isOn = match.groupValues[1].equals("ON", ignoreCase = true)
                if (!isOn) return@forEach
                val type = EqFilterType.fromWireCode(match.groupValues[2])
                val fc = match.groupValues[3].toFloatOrNull() ?: return@forEach
                val gain = match.groupValues[4].toFloatOrNull() ?: 0f
                val q = match.groupValues[5].toFloatOrNull() ?: EqDefaults.DEFAULT_Q
                if (fc.isFinite() && fc > 0f && gain.isFinite() && q.isFinite() && q > 0f) {
                    parsedFilters.add(
                        EqBandConfig(
                            freqHz = fc.coerceIn(EqDefaults.MIN_FREQ_HZ, EqDefaults.MAX_FREQ_HZ),
                            gainDb = clampEqGainDb(gain),
                            q = q.coerceIn(EqDefaults.MIN_Q, EqDefaults.MAX_Q),
                            type = type,
                            enabled = true,
                        ),
                    )
                }
            }
        }
        if (parsedFilters.isEmpty() && preampDb == null) return null

        val resultingBands = if (parsedFilters.size <= EqDefaults.BAND_COUNT) {
            val sorted = parsedFilters.sortedBy { it.freqHz }
            List(EqDefaults.BAND_COUNT) { idx ->
                sorted.getOrNull(idx) ?: EqBandConfig(
                    freqHz = EqDefaults.BAND_FREQUENCIES_HZ[idx],
                    gainDb = 0f,
                    q = EqDefaults.DEFAULT_Q,
                    type = EqFilterType.PEAKING,
                    enabled = false,
                )
            }
        } else {
            val coeffs = parsedFilters.map { b ->
                computeBiquadCoeffs(b.type, b.freqHz.toDouble(), b.gainDb.toDouble(), b.q.toDouble(), 48_000.0)
            }
            List(EqDefaults.BAND_COUNT) { idx ->
                val targetFreq = EqDefaults.BAND_FREQUENCIES_HZ[idx]
                val totalDb = coeffs.sumOf { c -> evaluateBiquadResponseDb(c, targetFreq.toDouble(), 48_000.0) }
                val quantized = ((totalDb * 2.0).roundToInt() / 2.0f)
                EqBandConfig(
                    freqHz = targetFreq,
                    gainDb = clampEqGainDb(quantized),
                    q = EqDefaults.DEFAULT_Q,
                    type = EqFilterType.PEAKING,
                    enabled = true,
                )
            }
        }
        return ParsedAutoEqProfile(preampDb = preampDb, bands = resultingBands)
    }
}
