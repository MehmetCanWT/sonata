package dev.sonata.android.foss

import dev.sonata.android.data.CastBridgeState
import dev.sonata.android.data.CastMediaPayload
import dev.sonata.android.data.SonataDistributionFlavor
import dev.sonata.android.data.SonataPlatformBridge
import dev.sonata.android.data.WearBridgeMessage
import dev.sonata.android.data.WearNodeInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Pure FOSS implementation of [SonataPlatformBridge].
 * Contains zero Google Play Services, Cast, or proprietary dependencies.
 */
internal class FossPlatformBridge : SonataPlatformBridge {
    override val flavor: SonataDistributionFlavor = SonataDistributionFlavor.FOSS
    override val isCastSupported: Boolean = false
    override val isWearDataLayerSupported: Boolean = false

    private val _castState = MutableStateFlow(CastBridgeState(isCastSupported = false))
    override val castState: StateFlow<CastBridgeState> = _castState.asStateFlow()

    private val _connectedWearNodes = MutableStateFlow<List<WearNodeInfo>>(emptyList())
    override val connectedWearNodes: StateFlow<List<WearNodeInfo>> = _connectedWearNodes.asStateFlow()

    override fun startCastDiscovery() = Unit

    override fun stopCastDiscovery() = Unit

    override fun selectCastRoute(routeId: String): Boolean = false

    override fun disconnectCastSession() = Unit

    override fun castMedia(payload: CastMediaPayload): Boolean = false

    override fun setCastPlaybackPlaying(playing: Boolean) = Unit

    override fun seekCastTo(positionMs: Long) = Unit

    override fun setCastVolume(volume: Float) = Unit

    override suspend fun refreshWearNodes(): List<WearNodeInfo> = emptyList()

    override suspend fun sendWearMessage(
        nodeId: String,
        path: String,
        payload: ByteArray,
    ): Result<Int> = Result.failure(UnsupportedOperationException("Wear Data Layer is unavailable in FOSS builds."))

    override suspend fun putWearDataItem(
        path: String,
        dataMap: Map<String, String>,
    ): Result<Unit> = Result.failure(UnsupportedOperationException("Wear Data Layer is unavailable in FOSS builds."))

    override fun observeWearMessages(pathPrefix: String?): Flow<WearBridgeMessage> = emptyFlow()

    override fun release() = Unit
}
