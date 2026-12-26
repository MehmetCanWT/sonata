package dev.sonata.android.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import android.os.Handler
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor

/**
 * Measured end-to-end bit-perfect verification state for Sonata Android.
 * Mirrors `sonata_core::player::BitPerfectState` so Desktop, TUI, and Android stay aligned.
 */
enum class AndroidBitPerfectState {
    ACTIVE,
    RATE_MATCHED_SHARED,
    RESAMPLED,
    BYPASSED_BY_DSP,
    UNSUPPORTED_BY_DEVICE_OR_OS,
    DISABLED,
}

/**
 * Pure JVM-testable representation of an Android 14+ [AudioMixerAttributes] capability entry.
 */
data class MixerAttributeCandidate(
    val sampleRateHz: Int,
    val encoding: Int,
    val channelMask: Int,
    val isBitPerfect: Boolean,
)

/**
 * Live telemetry emitted by [UsbBitPerfectController] whenever OS mixer attributes or
 * connected USB DAC status change.
 */
data class UsbBitPerfectTelemetry(
    val requested: Boolean = false,
    val usbDacConnected: Boolean = false,
    val negotiatedBitPerfect: Boolean = false,
    val negotiatedSampleRateHz: Int = 0,
    val negotiatedEncoding: Int = AudioFormat.ENCODING_INVALID,
    val usbDeviceName: String = "",
)

/**
 * Selects the best bit-perfect [MixerAttributeCandidate] matching [desiredSampleRateHz]
 * without resampling or down-converting bit depth.
 *
 * Returns `null` when no `MIXER_BEHAVIOR_BIT_PERFECT` entry matches the exact source sample rate
 * (never fakes bit-perfect status).
 */
fun selectBestBitPerfectMixerCandidate(
    candidates: List<MixerAttributeCandidate>,
    desiredSampleRateHz: Int,
    desiredBitDepthBits: Int,
    desiredChannels: Int = 2,
): MixerAttributeCandidate? {
    if (desiredSampleRateHz <= 0) return null
    val exactRateCandidates = candidates.filter { it.isBitPerfect && it.sampleRateHz == desiredSampleRateHz }
    if (exactRateCandidates.isEmpty()) return null

    fun encodingRank(encoding: Int): Int = when {
        desiredBitDepthBits >= 32 -> when (encoding) {
            AudioFormat.ENCODING_PCM_32BIT -> 100
            AudioFormat.ENCODING_PCM_FLOAT -> 90
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 75
            else -> -1
        }
        desiredBitDepthBits >= 24 -> when (encoding) {
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 100
            AudioFormat.ENCODING_PCM_32BIT -> 92
            AudioFormat.ENCODING_PCM_FLOAT -> 80
            else -> -1
        }
        else -> when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 100
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 88
            AudioFormat.ENCODING_PCM_32BIT -> 82
            AudioFormat.ENCODING_PCM_FLOAT -> 70
            else -> -1
        }
    }

    fun channelScore(channelMask: Int): Int {
        val wantMask = if (desiredChannels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        return if (channelMask == wantMask) 20 else 0
    }

    return exactRateCandidates
        .mapNotNull { candidate ->
            val encScore = encodingRank(candidate.encoding)
            if (encScore < 0) null else candidate to (encScore + channelScore(candidate.channelMask))
        }
        .maxByOrNull { it.second }
        ?.first
}

/**
 * Evaluates the truthful [AndroidBitPerfectState] from OS mixer verification, DSP state,
 * and stream vs output sample rates.
 */
fun evaluateAndroidBitPerfectState(
    bitPerfectRequested: Boolean,
    apiLevel: Int,
    usbDacConnected: Boolean,
    negotiatedBitPerfect: Boolean,
    bitTransparentDsp: Boolean,
    sourceSampleRateHz: Int,
    outputSampleRateHz: Int,
): AndroidBitPerfectState {
    val isResampled = sourceSampleRateHz > 0 && outputSampleRateHz > 0 && sourceSampleRateHz != outputSampleRateHz
    val isRateMatched = sourceSampleRateHz > 0 && outputSampleRateHz > 0 && sourceSampleRateHz == outputSampleRateHz

    if (bitPerfectRequested) {
        if (apiLevel < 34 || !usbDacConnected || !negotiatedBitPerfect) {
            return AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS
        }
        if (!bitTransparentDsp) {
            return AndroidBitPerfectState.BYPASSED_BY_DSP
        }
        if (isResampled) {
            return AndroidBitPerfectState.RESAMPLED
        }
        return AndroidBitPerfectState.ACTIVE
    }

    if (isResampled) return AndroidBitPerfectState.RESAMPLED
    if (!bitTransparentDsp) return AndroidBitPerfectState.BYPASSED_BY_DSP
    if (isRateMatched) return AndroidBitPerfectState.RATE_MATCHED_SHARED
    return AndroidBitPerfectState.DISABLED
}

/**
 * Android 14+ (API 34) Path A USB DAC bit-perfect controller using standard
 * [AudioManager.getSupportedMixerAttributes] and [AudioManager.setPreferredMixerAttributes]
 * with [AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT].
 */
class UsbBitPerfectController(
    private val context: Context,
    private val onTelemetryChanged: (UsbBitPerfectTelemetry) -> Unit,
) {
    private val musicAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private var audioManager: AudioManager? = null
    private var activeUsbDevice: AudioDeviceInfo? = null
    private var requested: Boolean = false
    private var api34Listener: Any? = null

    fun register(handler: Handler?) {
        val am = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        audioManager = am
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && api34Listener == null) {
            registerApi34Listener(am, handler)
        }
    }

    fun negotiate(
        usbDevice: AudioDeviceInfo?,
        enabled: Boolean,
        sampleRateHz: Int,
        bitDepthBits: Int,
        channelCount: Int,
    ): UsbBitPerfectTelemetry {
        val am = audioManager ?: runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
        audioManager = am
        requested = enabled

        val prevDevice = activeUsbDevice
        if (prevDevice != null && (prevDevice.id != usbDevice?.id || !enabled) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && am != null
        ) {
            clearPreferredApi34(am, prevDevice)
        }
        activeUsbDevice = usbDevice

        val usbName = usbDevice?.productName?.toString().orEmpty()
        if (!enabled || usbDevice == null || am == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val telemetry = UsbBitPerfectTelemetry(
                requested = enabled,
                usbDacConnected = usbDevice != null,
                negotiatedBitPerfect = false,
                usbDeviceName = usbName,
            )
            onTelemetryChanged(telemetry)
            return telemetry
        }

        val telemetry = negotiateApi34(
            am = am,
            device = usbDevice,
            sampleRateHz = sampleRateHz,
            bitDepthBits = bitDepthBits,
            channelCount = channelCount,
            usbName = usbName,
        )
        onTelemetryChanged(telemetry)
        return telemetry
    }

    fun capabilitySummary(): String {
        val dev = activeUsbDevice ?: return ""
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return "USB DAC (Android 14+ required)"
        }
        val am = audioManager ?: runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return ""
        return capabilitySummaryApi34(am, dev)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun capabilitySummaryApi34(am: AudioManager, device: AudioDeviceInfo): String {
        val supportedAttrs = runCatching { am.getSupportedMixerAttributes(device) }.getOrDefault(emptyList())
        val bitPerfectRates = supportedAttrs
            .filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
            .map { it.format.sampleRate }
            .filter { it > 0 }
            .distinct()
            .sorted()
        if (bitPerfectRates.isEmpty()) {
            return "Bit-Perfect unsupported (HAL limit)"
        }
        val preferred = runCatching { am.getPreferredMixerAttributes(musicAttributes, device) }.getOrNull()
        return if (preferred?.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
            preferred.format.sampleRate > 0
        ) {
            val rateHz = preferred.format.sampleRate
            val rateKhz = if (rateHz % 1000 == 0) {
                "${rateHz / 1000} kHz"
            } else {
                String.format(java.util.Locale.US, "%.1f kHz", rateHz / 1000.0)
            }
            "UAC 2.0 · Bit-Perfect active ($rateKhz)"
        } else {
            "UAC 2.0 · Bit-Perfect supported"
        }
    }

    fun release() {
        val am = audioManager
        val dev = activeUsbDevice
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && am != null) {
            if (dev != null) {
                clearPreferredApi34(am, dev)
            }
            unregisterApi34Listener(am)
        }
        activeUsbDevice = null
        audioManager = null
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerApi34Listener(am: AudioManager, handler: Handler?) {
        val executor = Executor { cmd ->
            if (handler != null) handler.post(cmd) else cmd.run()
        }
        val listener = AudioManager.OnPreferredMixerAttributesChangedListener { _, device, mixerAttributes ->
            if (activeUsbDevice?.id != device.id) return@OnPreferredMixerAttributesChangedListener
            val isBp = mixerAttributes?.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            val fmt = mixerAttributes?.format
            onTelemetryChanged(
                UsbBitPerfectTelemetry(
                    requested = requested,
                    usbDacConnected = true,
                    negotiatedBitPerfect = isBp,
                    negotiatedSampleRateHz = fmt?.sampleRate ?: 0,
                    negotiatedEncoding = fmt?.encoding ?: AudioFormat.ENCODING_INVALID,
                    usbDeviceName = device.productName?.toString().orEmpty(),
                ),
            )
        }
        dev.sonata.android.data.runCatchingUnit {
            am.addOnPreferredMixerAttributesChangedListener(executor, listener)
            api34Listener = listener
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterApi34Listener(am: AudioManager) {
        val listener = api34Listener as? AudioManager.OnPreferredMixerAttributesChangedListener ?: return
        dev.sonata.android.data.runCatchingUnit { am.removeOnPreferredMixerAttributesChangedListener(listener) }
        api34Listener = null
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun clearPreferredApi34(am: AudioManager, device: AudioDeviceInfo) {
        dev.sonata.android.data.runCatchingUnit { am.clearPreferredMixerAttributes(musicAttributes, device) }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun negotiateApi34(
        am: AudioManager,
        device: AudioDeviceInfo,
        sampleRateHz: Int,
        bitDepthBits: Int,
        channelCount: Int,
        usbName: String,
    ): UsbBitPerfectTelemetry {
        val supportedAttrs = runCatching { am.getSupportedMixerAttributes(device) }.getOrDefault(emptyList())
        val candidates = supportedAttrs.map { attr ->
            val fmt = attr.format
            MixerAttributeCandidate(
                sampleRateHz = fmt.sampleRate,
                encoding = fmt.encoding,
                channelMask = fmt.channelMask,
                isBitPerfect = attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
            )
        }
        val effectiveRate = sampleRateHz.takeIf { it > 0 } ?: 48_000
        val effectiveBits = bitDepthBits.takeIf { it > 0 } ?: 24
        val effectiveChannels = channelCount.takeIf { it > 0 } ?: 2
        val best = selectBestBitPerfectMixerCandidate(
            candidates = candidates,
            desiredSampleRateHz = effectiveRate,
            desiredBitDepthBits = effectiveBits,
            desiredChannels = effectiveChannels,
        )
        val matchedAttr = best?.let { target ->
            supportedAttrs.firstOrNull { attr ->
                val fmt = attr.format
                attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    fmt.sampleRate == target.sampleRateHz &&
                    fmt.encoding == target.encoding &&
                    fmt.channelMask == target.channelMask
            }
        }
        if (matchedAttr == null) {
            clearPreferredApi34(am, device)
            return UsbBitPerfectTelemetry(
                requested = true,
                usbDacConnected = true,
                negotiatedBitPerfect = false,
                usbDeviceName = usbName,
            )
        }
        val applied = runCatching {
            am.setPreferredMixerAttributes(musicAttributes, device, matchedAttr)
        }.getOrDefault(false)
        val verified = runCatching { am.getPreferredMixerAttributes(musicAttributes, device) }.getOrNull()
        val confirmedBp = applied && verified?.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
        return UsbBitPerfectTelemetry(
            requested = true,
            usbDacConnected = true,
            negotiatedBitPerfect = confirmedBp,
            negotiatedSampleRateHz = verified?.format?.sampleRate ?: matchedAttr.format.sampleRate,
            negotiatedEncoding = verified?.format?.encoding ?: matchedAttr.format.encoding,
            usbDeviceName = usbName,
        )
    }
}
