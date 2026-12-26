package dev.sonata.android.playback

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Handler
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.SonataStringsResolver
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import dev.sonata.android.ui.i18n.resolveSonataStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
    val sampleRates: IntArray = IntArray(0),
    val encodings: IntArray = IntArray(0),
)

/**
 * Classified active audio output device with a stable identifier for per-device EQ bindings
 * and public transport/hardware profile telemetry for the Audio Pipeline view.
 */
data class AudioOutputDeviceInfo(
    val id: String,
    val label: String,
    val kind: OutputDeviceKind,
    val transportLabel: String = "",
    val hardwareProfileLabel: String = "",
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

private fun resolveTransportLabel(type: Int, strings: SonataStrings): String = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> strings.audioOutput.transportBluetoothA2dp
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> strings.audioOutput.transportBluetoothLeAudio
    AudioDeviceInfo.TYPE_HEARING_AID -> strings.audioOutput.transportBluetoothAsha
    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> strings.audioOutput.transportUsbDac
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> strings.audioOutput.transportWired35mm
    AudioDeviceInfo.TYPE_LINE_ANALOG -> strings.audioOutput.transportLineAnalog
    AudioDeviceInfo.TYPE_LINE_DIGITAL -> strings.audioOutput.transportLineDigital
    AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> strings.audioOutput.transportHdmi
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> strings.audioOutput.transportSpeaker
    else -> strings.audioOutput.transportFallback
}

private fun resolveHardwareProfileLabel(dev: RawOutputDevice, strings: SonataStrings): String {
    val maxRateHz = dev.sampleRates.maxOrNull() ?: 0
    val rateStr = when {
        maxRateHz <= 0 -> ""
        maxRateHz % 1000 == 0 -> "${maxRateHz / 1000} kHz"
        else -> String.format(Locale.US, "%.1f kHz", maxRateHz / 1000.0)
    }
    val bitStr = when {
        AudioFormat.ENCODING_PCM_32BIT in dev.encodings || AudioFormat.ENCODING_PCM_FLOAT in dev.encodings -> "32-bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED in dev.encodings -> "24-bit"
        AudioFormat.ENCODING_PCM_16BIT in dev.encodings -> "16-bit"
        else -> ""
    }
    val codecHint = when (dev.type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "LC3"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> strings.audioOutput.codecA2dpSystem
        else -> ""
    }
    return listOf(codecHint, bitStr, rateStr)
        .filter { it.isNotBlank() }
        .joinToString(" · ")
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
            transportLabel = resolveTransportLabel(dev.type, strings),
            hardwareProfileLabel = resolveHardwareProfileLabel(dev, strings),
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
            transportLabel = resolveTransportLabel(dev.type, strings),
            hardwareProfileLabel = resolveHardwareProfileLabel(dev, strings),
        )
    }

    devices.firstOrNull { it.type in WIRED_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val label = rawName.ifBlank { strings.eqDeviceLabelWiredHeadphones }
        return AudioOutputDeviceInfo(
            id = "wired",
            label = label,
            kind = OutputDeviceKind.WIRED,
            transportLabel = resolveTransportLabel(dev.type, strings),
            hardwareProfileLabel = resolveHardwareProfileLabel(dev, strings),
        )
    }

    devices.firstOrNull { it.type in SPEAKER_OUTPUT_TYPES }?.let { dev ->
        val rawName = dev.productName.trim()
        val label = rawName.ifBlank { strings.eqDeviceKindSpeaker }
        return AudioOutputDeviceInfo(
            id = "speaker",
            label = label,
            kind = OutputDeviceKind.SPEAKER,
            transportLabel = resolveTransportLabel(dev.type, strings),
            hardwareProfileLabel = resolveHardwareProfileLabel(dev, strings),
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
            transportLabel = resolveTransportLabel(dev.type, strings),
            hardwareProfileLabel = resolveHardwareProfileLabel(dev, strings),
        )
    }

    return AudioOutputDeviceInfo(
        id = "speaker",
        label = strings.eqDeviceKindSpeaker,
        kind = OutputDeviceKind.SPEAKER,
        transportLabel = strings.audioOutput.transportSpeaker,
    )
}

/**
 * Monitors Android [AudioManager] output route additions/removals and emits classified
 * [AudioOutputDeviceInfo] updates with localized fallback labels.
 */
class AudioOutputDeviceRouter(
    private val context: Context,
    private val onDeviceChanged: (AudioOutputDeviceInfo) -> Unit,
    private val onUsbDeviceChanged: ((AudioDeviceInfo?) -> Unit)? = null,
) {
    private val appContext = context.applicationContext ?: context
    private val stringsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var audioManager: AudioManager? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var registeredHandler: Handler? = null
    private var lastUsbDeviceId: Int? = null

    @Volatile
    private var cachedStrings: SonataStrings = resolveSonataStrings(AppLanguage.SYSTEM)

    private fun refreshStringsAsync() {
        stringsScope.launch {
            val loaded = resolveAppSonataStrings(appContext)
            val previous = cachedStrings
            cachedStrings = loaded
            if (loaded !== previous) {
                val am = audioManager ?: return@launch
                val dispatch = Runnable {
                    if (audioManager === am) {
                        refresh(am)
                    }
                }
                val targetHandler = registeredHandler
                if (targetHandler != null) {
                    targetHandler.post(dispatch)
                } else {
                    Handler(appContext.mainLooper).post(dispatch)
                }
            }
        }
    }

    fun register(handler: Handler?) {
        unregister()
        val am = runCatching { context.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        audioManager = am
        registeredHandler = handler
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
        refreshStringsAsync()
    }

    fun refreshCurrent() {
        val am = audioManager ?: return
        refresh(am)
        refreshStringsAsync()
    }

    fun unregister() {
        val cb = audioDeviceCallback ?: return
        dev.sonata.android.data.runCatchingUnit { audioManager?.unregisterAudioDeviceCallback(cb) }
        audioDeviceCallback = null
        audioManager = null
        registeredHandler = null
    }

    private fun refresh(am: AudioManager) {
        val outputDevices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val activeUsb = outputDevices.firstOrNull { it.type in USB_OUTPUT_TYPES }
        if (activeUsb?.id != lastUsbDeviceId) {
            lastUsbDeviceId = activeUsb?.id
            onUsbDeviceChanged?.invoke(activeUsb)
        }
        val rawDevices = outputDevices.map { device ->
            val profileRates = runCatching {
                device.audioProfiles.flatMap { it.sampleRates.toList() }.distinct().toIntArray()
            }.getOrDefault(IntArray(0))
            val profileFormats = runCatching {
                device.audioProfiles.map { it.format }.distinct().toIntArray()
            }.getOrDefault(IntArray(0))
            val rates = if (profileRates.isNotEmpty()) profileRates else device.sampleRates
            val encs = if (profileFormats.isNotEmpty()) profileFormats else device.encodings
            RawOutputDevice(
                type = device.type,
                productName = device.productName?.toString().orEmpty(),
                address = device.address.orEmpty(),
                sampleRates = rates,
                encodings = encs,
            )
        }
        onDeviceChanged(classifyActiveOutputDevice(rawDevices, cachedStrings))
    }
}
