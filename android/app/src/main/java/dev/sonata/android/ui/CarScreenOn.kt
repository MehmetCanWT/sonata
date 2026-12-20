package dev.sonata.android.ui

import android.app.Activity
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.CarState
import java.util.WeakHashMap

/**
 * Determines whether the phone screen should stay awake for a non-Android-Auto Bluetooth car stereo.
 */
internal fun carKeepsScreenOn(
    switchOn: Boolean,
    markedKey: String,
    activeBluetoothKey: String?,
    playing: Boolean,
    projectingToAuto: Boolean,
): Boolean = switchOn &&
    markedKey.isNotBlank() &&
    activeBluetoothKey == markedKey &&
    playing &&
    !projectingToAuto

/**
 * Builds a stable `(key, displayName)` identifier for the currently connected Bluetooth audio
 * output without requiring any Bluetooth runtime permissions.
 */
internal fun currentBluetoothCarOutput(context: android.content.Context): Pair<String, String>? {
    val audioManager = context.getSystemService(AudioManager::class.java) ?: return null
    val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    val bt = outputs.firstOrNull { device ->
        device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
    } ?: return null
    val name = bt.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "Bluetooth Audio"
    return carDeviceKeyFor(name, bt.address) to name
}

internal fun carDeviceKeyFor(name: String, address: String? = null): String {
    val cleanAddr = address?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "00:00:00:00:00:00" }
    val slug = (cleanAddr ?: name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-")).trim('-')
    return "bt:${slug.ifEmpty { "audio" }}"
}

/**
 * Reference-counted holder for `FLAG_KEEP_SCREEN_ON` so multiple features never clear each other.
 */
object ScreenOnHolds {
    private val holds = WeakHashMap<Window, MutableSet<String>>()

    fun hold(window: Window, who: String) {
        val set = holds.getOrPut(window) { LinkedHashSet() }
        if (set.isEmpty()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        set += who
    }

    fun release(window: Window, who: String) {
        val set = holds[window] ?: return
        if (set.remove(who) && set.isEmpty()) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

@Composable
fun CarScreenOnEffect(
    switchOn: Boolean,
    markedKey: String,
    isPlaying: Boolean,
) {
    if (!switchOn || markedKey.isBlank()) return
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val outputInfo by AudioPipelineCoordinator.shared.activeOutputDevice.collectAsState()
    var projecting by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val carState = CarState(context, scope) { driving -> projecting = driving }
        carState.start()
        onDispose { carState.stop() }
    }

    val activeBtKey = remember(outputInfo, context) {
        currentBluetoothCarOutput(context)?.first
    }
    val keepOn = carKeepsScreenOn(
        switchOn = switchOn,
        markedKey = markedKey,
        activeBluetoothKey = activeBtKey,
        playing = isPlaying,
        projectingToAuto = projecting,
    )
    val window = (view.context as? Activity)?.window
    DisposableEffect(keepOn, window) {
        if (keepOn && window != null) {
            ScreenOnHolds.hold(window, "bt_car")
        }
        onDispose {
            if (keepOn && window != null) {
                ScreenOnHolds.release(window, "bt_car")
            }
        }
    }
}
