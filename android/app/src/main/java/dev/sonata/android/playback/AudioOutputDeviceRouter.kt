package dev.sonata.android.playback

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.SonataStringsResolver
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import java.util.Locale

/**
 * High-level category of the currently active Android audio output route.
 */
enum class OutputDeviceKind {
    BLUETOOTH,
    USB,
    WIRED,
    SPEAKER,
    OTHER,
}

/**
 * Lightweight snapshot of an Android [AudioDeviceInfo] output endpoint for pure classification.
 */
data class RawOutputDevice(
    val type: Int,
    val productName: String = "",
    val address: String = "",
)

/**
 * Classified active audio output device with a stable identifier for per-device EQ bindings.
 */
data class AudioOutputDeviceInfo(
    val id: String,
    val label: String,
    val kind: OutputDeviceKind,
)

private val BLUETOOTH_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

private val USB_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY,
)

private val WIRED_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL,
    AudioDeviceInfo.TYPE_AUX_LINE,
)

private val SPEAKER_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
)

private val OTHER_EXTERNAL_OUTPUT_TYPES = setOf(
    AudioDeviceInfo.TYPE_HDMI,
    AudioDeviceInfo.TYPE_HDMI_ARC,
    AudioDeviceInfo.TYPE_HDMI_EARC,
    AudioDeviceInfo.TYPE_DOCK,
    AudioDeviceInfo.TYPE_DOCK_ANALOG,
    AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
)

private fun sanitizeOutputDeviceSegment(raw: String): String {
    val normalized = raw.trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9_-]+"), "_")
        .trim('_')
    return normalized.ifEmpty { "default" }
}

/**
 * Classifies connected output devices in priority order:
 * Bluetooth A2DP/BLE > USB Headset/DAC > Wired Headset/Headphones > Built-in Speaker > default `"speaker"`.
 */
fun classifyActiveOutputDevice(
    devices: List<RawOutputDevice>,
    strings: SonataStrings = SonataStringsResolver.current(),
): AudioOutputDeviceInfo {
    devices.firstOrNull { it.type in BLUETOOTH_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val rawAddr = dev.address.trim()
        val idPart = sanitizeOutputDeviceSegment(rawName.ifBlank { rawAddr })
        val label = rawName.ifBlank { rawAddr.ifBlank { strings.eqDeviceLabelBluetoothAudio } }
        return AudioOutputDeviceInfo(
            id = "bt:$idPart",
            label = label,
            kind = OutputDeviceKind.BLUETOOTH,
        )
    }

    devices.firstOrNull { it.type in USB_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val rawAddr = dev.address.trim()
        val idPart = sanitizeOutputDeviceSegment(rawName.ifBlank { rawAddr })
        val label = rawName.ifBlank { rawAddr.ifBlank { strings.eqDeviceLabelUsbAudio } }
        return AudioOutputDeviceInfo(
            id = "usb:$idPart",
            label = label,
            kind = OutputDeviceKind.USB,
        )
    }

    devices.firstOrNull { it.type in WIRED_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val label = rawName.ifBlank { strings.eqDeviceLabelWiredHeadphones }
        return AudioOutputDeviceInfo(
            id = "wired",
            label = label,
            kind = OutputDeviceKind.WIRED,
        )
    }

    devices.firstOrNull { it.type in SPEAKER_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val label = rawName.ifBlank { strings.eqDeviceKindSpeaker }
        return AudioOutputDeviceInfo(
            id = "speaker",
            label = label,
            kind = OutputDeviceKind.SPEAKER,
        )
    }

    devices.firstOrNull { it.type in OTHER_EXTERNAL_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val rawAddr = dev.address.trim()
        val idPart = sanitizeOutputDeviceSegment(rawName.ifBlank { rawAddr.ifBlank { dev.type.toString() } })
        val label = rawName.ifBlank { strings.eqDeviceKindOther }
        return AudioOutputDeviceInfo(
            id = "other:$idPart",
            label = label,
            kind = OutputDeviceKind.OTHER,
        )
    }

    return AudioOutputDeviceInfo(
        id = "speaker",
        label = strings.eqDeviceKindSpeaker,
        kind = OutputDeviceKind.SPEAKER,
    )
}

/**
 * Monitors Android [AudioManager] output route additions/removals and emits classified
 * [AudioOutputDeviceInfo] updates with localized fallback labels.
 */
class AudioOutputDeviceRouter(
    private val context: Context,
    private val onDeviceChanged: (AudioOutputDeviceInfo) -> Unit,
) {
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    fun register(handler: Handler?) {
        unregister()
        val am = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        audioManager = am
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                refresh(am)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                refresh(am)
            }
        }
        audioDeviceCallback = callback
        am.registerAudioDeviceCallback(callback, handler)
        refresh(am)
    }

    fun refreshCurrent() {
        val am = audioManager ?: return
        refresh(am)
    }

    fun unregister() {
        val cb = audioDeviceCallback ?: return
        runCatching { audioManager?.unregisterAudioDeviceCallback(cb) }
        audioDeviceCallback = null
        audioManager = null
    }

    private fun refresh(am: AudioManager) {
        val rawDevices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device ->
            RawOutputDevice(
                type = device.type,
                productName = device.productName?.toString().orEmpty(),
                address = device.address.orEmpty(),
            )
        }
        val strings = resolveAppSonataStrings(context)
        onDeviceChanged(classifyActiveOutputDevice(rawDevices, strings))
    }
}
