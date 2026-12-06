package dev.sonata.android.data

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Build distribution flavor of the running Sonata Android binary.
 */
enum class SonataDistributionFlavor {
    FOSS,
    GMS,
}

/**
 * Discovered Cast-capable output route exposed through [SonataPlatformBridge.castState].
 */
@Immutable
data class CastDeviceRoute(
    val id: String,
    val name: String,
    val description: String = "",
    val isSelected: Boolean = false,
    val isConnecting: Boolean = false,
    val volume: Float = 1.0f,
    val canControlVolume: Boolean = true,
)

/**
 * Active remote Cast session snapshot synchronized with [SonataPlatformBridge.castState].
 */
@Immutable
data class CastSessionInfo(
    val routeId: String,
    val deviceName: String,
    val isConnected: Boolean = false,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = 1.0f,
    val isMuted: Boolean = false,
)

/**
 * Media item metadata and stream payload sent to an active Cast receiver via
 * [SonataPlatformBridge.castMedia].
 */
@Immutable
data class CastMediaPayload(
    val mediaId: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String? = null,
    val streamUrl: String,
    val contentType: String = "audio/mp4",
    val durationMs: Long = 0L,
    val startPositionMs: Long = 0L,
    val autoPlay: Boolean = true,
)

/**
 * Combined Google Cast capability, discovery, and session state.
 * In the `foss` flavor, [isCastSupported] is always `false` and [routes] is empty.
 */
@Immutable
data class CastBridgeState(
    val isCastSupported: Boolean = false,
    val isDiscovering: Boolean = false,
    val routes: List<CastDeviceRoute> = emptyList(),
    val activeSession: CastSessionInfo? = null,
)

/**
 * Connected Wear OS peer node discovered via the GMS Wear Data Layer (`NodeClient`).
 */
@Immutable
data class WearNodeInfo(
    val id: String,
    val displayName: String,
    val isNearby: Boolean = false,
)

/**
 * Message received from a paired Wear OS / phone peer via GMS `MessageClient`.
 */
data class WearBridgeMessage(
    val sourceNodeId: String,
    val path: String,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is WearBridgeMessage &&
                sourceNodeId == other.sourceNodeId &&
                path == other.path &&
                data.contentEquals(other.data)
            )

    override fun hashCode(): Int {
        var result = sourceNodeId.hashCode()
        result = 31 * result + path.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

/**
 * Flavor-abstracted bridge for optional Google Play Services features (Google Cast discovery &
 * session routing, plus Wear OS Data Layer transport).
 *
 * Callers in `main` interact solely with this interface and its capability flags
 * ([isCastSupported], [isWearDataLayerSupported]) without flavor branches:
 * - `foss`: pure no-op / unsupported fallback with zero GMS dependencies.
 * - `gms`: backed by `play-services-cast-framework`, `androidx.mediarouter`, and
 *   `play-services-wearable`.
 */
interface SonataPlatformBridge {
    val flavor: SonataDistributionFlavor
    val isCastSupported: Boolean
    val isWearDataLayerSupported: Boolean

    val castState: StateFlow<CastBridgeState>
    val connectedWearNodes: StateFlow<List<WearNodeInfo>>

    fun startCastDiscovery()
    fun stopCastDiscovery()
    fun selectCastRoute(routeId: String): Boolean
    fun disconnectCastSession()
    fun castMedia(payload: CastMediaPayload): Boolean
    fun setCastPlaybackPlaying(playing: Boolean)
    fun seekCastTo(positionMs: Long)
    fun setCastVolume(volume: Float)

    suspend fun refreshWearNodes(): List<WearNodeInfo>
    suspend fun sendWearMessage(nodeId: String, path: String, payload: ByteArray): Result<Int>
    suspend fun putWearDataItem(path: String, dataMap: Map<String, String>): Result<Unit>
    fun observeWearMessages(pathPrefix: String? = null): Flow<WearBridgeMessage>

    fun release()
}

/**
 * Process-scoped holder providing the flavor-specific [SonataPlatformBridge] singleton.
 */
object SonataPlatformBridgeHolder {
    @Volatile
    private var instance: SonataPlatformBridge? = null

    fun getOrCreate(context: Context): SonataPlatformBridge {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: createFlavorPlatformBridge(context.applicationContext).also { created ->
                instance = created
            }
        }
    }

    internal fun setForTesting(bridge: SonataPlatformBridge?) {
        synchronized(this) {
            instance?.release()
            instance = bridge
        }
    }
}
