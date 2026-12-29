package dev.sonata.android.gms

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.images.WebImage
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import dev.sonata.android.data.CastBridgeState
import dev.sonata.android.data.CastDeviceRoute
import dev.sonata.android.data.CastMediaPayload
import dev.sonata.android.data.CastSessionInfo
import dev.sonata.android.data.SonataDistributionFlavor
import dev.sonata.android.data.SonataPlatformBridge
import dev.sonata.android.data.WearBridgeMessage
import dev.sonata.android.data.WearNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.tasks.await
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private const val TAG = "GmsPlatformBridge"

/**
 * Google Play Services implementation of [SonataPlatformBridge] providing:
 * - Real Google Cast device discovery and session routing via `androidx.mediarouter` +
 *   `play-services-cast-framework`.
 * - Wear OS Data Layer (`NodeClient`, `MessageClient`, `DataClient`) helpers via
 *   `play-services-wearable`.
 */
internal class GmsPlatformBridge(context: Context) : SonataPlatformBridge {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val castExecutor = Executors.newSingleThreadExecutor()

    private val playServicesAvailable: Boolean = runCatching {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext) ==
            ConnectionResult.SUCCESS
    }.getOrDefault(false)

    private val isWatchDevice: Boolean = runCatching {
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH)
    }.getOrDefault(false)

    override val flavor: SonataDistributionFlavor = SonataDistributionFlavor.GMS
    override val isCastSupported: Boolean
        get() = _castState.value.isCastSupported
    override val isWearDataLayerSupported: Boolean = playServicesAvailable

    private val _castState = MutableStateFlow(CastBridgeState(isCastSupported = false))
    override val castState: StateFlow<CastBridgeState> = _castState.asStateFlow()

    private val _connectedWearNodes = MutableStateFlow<List<WearNodeInfo>>(emptyList())
    override val connectedWearNodes: StateFlow<List<WearNodeInfo>> =
        _connectedWearNodes.asStateFlow()

    private var castContext: CastContext? = null
    private var sessionManager: SessionManager? = null
    private var mediaRouter: MediaRouter? = null
    private var routeSelector: MediaRouteSelector? = null
    private var activeCastSession: CastSession? = null
    private var activeRemoteMediaClient: RemoteMediaClient? = null
    private var discoveryRegistered = false
    private var released = false

    private val mediaRouterCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes(router)
        }

        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes(router)
        }

        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes(router)
        }

        override fun onRouteSelected(
            router: MediaRouter,
            route: MediaRouter.RouteInfo,
            reason: Int,
        ) {
            refreshRoutes(router)
        }

        override fun onRouteUnselected(
            router: MediaRouter,
            route: MediaRouter.RouteInfo,
            reason: Int,
        ) {
            refreshRoutes(router)
        }

        override fun onRouteVolumeChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
            refreshRoutes(router)
        }
    }

    private val remoteMediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            syncActiveSessionSnapshot()
        }

        override fun onMetadataUpdated() {
            syncActiveSessionSnapshot()
        }
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            attachSession(session, connected = false)
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            attachSession(session, connected = true)
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            detachSession()
        }

        override fun onSessionEnding(session: CastSession) {
            syncActiveSessionSnapshot()
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            detachSession()
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            attachSession(session, connected = false)
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            attachSession(session, connected = true)
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            detachSession()
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            syncActiveSessionSnapshot()
        }
    }

    init {
        if (playServicesAvailable && !isWatchDevice) {
            initializeCastAsync()
        }
    }

    private fun initializeCastAsync() {
        runCatching {
            CastContext.getSharedInstance(appContext, castExecutor)
                .addOnSuccessListener { ctx ->
                    if (released) return@addOnSuccessListener
                    runOnMain {
                        if (released) return@runOnMain
                        castContext = ctx
                        routeSelector = ctx.mergedSelector ?: MediaRouteSelector.Builder()
                            .addControlCategory(
                                CastMediaControlIntent.categoryForCast(
                                    CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID,
                                ),
                            )
                            .build()
                        val router = runCatching { MediaRouter.getInstance(appContext) }.getOrNull()
                        mediaRouter = router
                        val sm = ctx.sessionManager
                        sessionManager = sm
                        sm.addSessionManagerListener(sessionListener, CastSession::class.java)
                        _castState.update { it.copy(isCastSupported = router != null) }
                        sm.currentCastSession?.let { existing ->
                            attachSession(existing, connected = existing.isConnected)
                        }
                        router?.let { refreshRoutes(it) }
                    }
                }
                .addOnFailureListener { err ->
                    Log.w(TAG, "Google Cast unavailable on device: ${err.message}")
                    _castState.update { it.copy(isCastSupported = false, isDiscovering = false) }
                }
        }.onFailure { err ->
            Log.w(TAG, "CastContext initialization skipped: ${err.message}")
        }
    }

    override fun startCastDiscovery() {
        if (released || !playServicesAvailable || isWatchDevice) return
        runOnMain {
            val router = mediaRouter ?: runCatching { MediaRouter.getInstance(appContext) }.getOrNull()?.also {
                mediaRouter = it
            } ?: return@runOnMain
            val selector = routeSelector ?: MediaRouteSelector.Builder()
                .addControlCategory(
                    CastMediaControlIntent.categoryForCast(
                        CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID,
                    ),
                )
                .build()
                .also { routeSelector = it }
            if (!discoveryRegistered) {
                router.addCallback(
                    selector,
                    mediaRouterCallback,
                    MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN,
                )
                discoveryRegistered = true
            }
            _castState.update { it.copy(isDiscovering = true) }
            refreshRoutes(router)
        }
    }

    override fun stopCastDiscovery() {
        runOnMain {
            if (discoveryRegistered) {
                dev.sonata.android.data.runCatchingUnit { mediaRouter?.removeCallback(mediaRouterCallback) }
                discoveryRegistered = false
            }
            _castState.update { it.copy(isDiscovering = false) }
        }
    }

    override fun selectCastRoute(routeId: String): Boolean {
        if (released || !isCastSupported || routeId.isBlank()) return false
        val router = mediaRouter ?: return false
        runOnMain {
            val target = router.routes.firstOrNull { it.id == routeId } ?: return@runOnMain
            router.selectRoute(target)
        }
        return true
    }

    override fun disconnectCastSession() {
        runOnMain {
            dev.sonata.android.data.runCatchingUnit {
                sessionManager?.endCurrentSession(true)
                mediaRouter?.let { router ->
                    if (!router.selectedRoute.isDefault) {
                        router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
                    }
                }
            }
            detachSession()
        }
    }

    override fun castMedia(payload: CastMediaPayload): Boolean {
        val client = activeRemoteMediaClient ?: activeCastSession?.remoteMediaClient ?: return false
        if (payload.streamUrl.isBlank()) return false
        runOnMain {
            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                putString(MediaMetadata.KEY_TITLE, payload.title)
                if (payload.artist.isNotBlank()) {
                    putString(MediaMetadata.KEY_ARTIST, payload.artist)
                }
                if (payload.album.isNotBlank()) {
                    putString(MediaMetadata.KEY_ALBUM_TITLE, payload.album)
                }
                payload.artworkUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { url ->
                    runCatching { Uri.parse(url) }.getOrNull()?.let { uri ->
                        addImage(WebImage(uri))
                    }
                }
            }
            val builder = MediaInfo.Builder(payload.streamUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(payload.contentType.ifBlank { "audio/mp4" })
                .setMetadata(metadata)
            if (payload.durationMs > 0L) {
                builder.setStreamDuration(payload.durationMs)
            }
            val loadRequest = MediaLoadRequestData.Builder()
                .setMediaInfo(builder.build())
                .setAutoplay(payload.autoPlay)
                .setCurrentTime(payload.startPositionMs.coerceAtLeast(0L))
                .build()
            client.load(loadRequest)
        }
        return true
    }

    override fun setCastPlaybackPlaying(playing: Boolean) {
        val client = activeRemoteMediaClient ?: activeCastSession?.remoteMediaClient ?: return
        runOnMain {
            if (playing) client.play() else client.pause()
        }
    }

    override fun seekCastTo(positionMs: Long) {
        val client = activeRemoteMediaClient ?: activeCastSession?.remoteMediaClient ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        runOnMain {
            client.seek(
                com.google.android.gms.cast.MediaSeekOptions.Builder()
                    .setPosition(clamped)
                    .build(),
            )
        }
    }

    override fun setCastVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        runOnMain {
            val session = activeCastSession
            if (session != null && session.isConnected) {
                dev.sonata.android.data.runCatchingUnit { session.volume = clamped.toDouble() }
            }
            val selected = mediaRouter?.selectedRoute
            if (selected != null && !selected.isDefault && selected.volumeMax > 0) {
                selected.requestSetVolume((clamped * selected.volumeMax).roundToInt())
            }
        }
    }

    override suspend fun refreshWearNodes(): List<WearNodeInfo> {
        if (released || !isWearDataLayerSupported) return emptyList()
        return try {
            val nodes = Wearable.getNodeClient(appContext).connectedNodes.await()
            val mapped = nodes.map { node ->
                WearNodeInfo(
                    id = node.id,
                    displayName = node.displayName.ifBlank { node.id },
                    isNearby = node.isNearby,
                )
            }
            _connectedWearNodes.value = mapped
            mapped
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Exception) {
            Log.w(TAG, "Failed to query Wear nodes: ${err.message}")
            emptyList()
        }
    }

    override suspend fun sendWearMessage(
        nodeId: String,
        path: String,
        payload: ByteArray,
    ): Result<Int> {
        if (released || !isWearDataLayerSupported) {
            return Result.failure(IllegalStateException("Wear Data Layer unavailable."))
        }
        return try {
            val requestId = Wearable.getMessageClient(appContext)
                .sendMessage(nodeId, path, payload)
                .await()
            Result.success(requestId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Exception) {
            Result.failure(err)
        }
    }

    override suspend fun putWearDataItem(
        path: String,
        dataMap: Map<String, String>,
    ): Result<Unit> {
        if (released || !isWearDataLayerSupported) {
            return Result.failure(IllegalStateException("Wear Data Layer unavailable."))
        }
        return try {
            val request = PutDataMapRequest.create(path).apply {
                for ((key, value) in dataMap) {
                    this.dataMap.putString(key, value)
                }
            }.asPutDataRequest().setUrgent()
            Wearable.getDataClient(appContext).putDataItem(request).await()
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Exception) {
            Result.failure(err)
        }
    }

    override fun observeWearMessages(pathPrefix: String?): Flow<WearBridgeMessage> {
        if (released || !isWearDataLayerSupported) return emptyFlow()
        return callbackFlow {
            val messageClient = Wearable.getMessageClient(appContext)
            val listener = MessageClient.OnMessageReceivedListener { event ->
                val prefix = pathPrefix
                if (prefix == null || event.path.startsWith(prefix)) {
                    trySend(
                        WearBridgeMessage(
                            sourceNodeId = event.sourceNodeId,
                            path = event.path,
                            data = event.data,
                        ),
                    )
                }
            }
            messageClient.addListener(listener)
            awaitClose {
                dev.sonata.android.data.runCatchingUnit { messageClient.removeListener(listener) }
            }
        }
    }

    override fun release() {
        released = true
        runOnMain {
            if (discoveryRegistered) {
                dev.sonata.android.data.runCatchingUnit { mediaRouter?.removeCallback(mediaRouterCallback) }
                discoveryRegistered = false
            }
            dev.sonata.android.data.runCatchingUnit {
                sessionManager?.removeSessionManagerListener(sessionListener, CastSession::class.java)
            }
            detachSession()
            mediaRouter = null
            sessionManager = null
            castContext = null
        }
        castExecutor.shutdown()
    }

    private fun attachSession(session: CastSession, connected: Boolean) {
        if (activeCastSession !== session) {
            activeRemoteMediaClient?.unregisterCallback(remoteMediaCallback)
            activeCastSession = session
            activeRemoteMediaClient = session.remoteMediaClient?.also { client ->
                client.registerCallback(remoteMediaCallback)
            }
        } else if (activeRemoteMediaClient == null) {
            activeRemoteMediaClient = session.remoteMediaClient?.also { client ->
                client.registerCallback(remoteMediaCallback)
            }
        }
        syncActiveSessionSnapshot(overrideConnected = connected)
        mediaRouter?.let { refreshRoutes(it) }
    }

    private fun detachSession() {
        activeRemoteMediaClient?.unregisterCallback(remoteMediaCallback)
        activeRemoteMediaClient = null
        activeCastSession = null
        _castState.update { it.copy(activeSession = null) }
        mediaRouter?.let { refreshRoutes(it) }
    }

    private fun refreshRoutes(router: MediaRouter) {
        val selector = routeSelector ?: return
        val selectedId = router.selectedRoute.id
        val routes = router.routes
            .filter { route ->
                !route.isDefault &&
                    route.isEnabled &&
                    route.matchesSelector(selector)
            }
            .map { route ->
                val maxVol = route.volumeMax.coerceAtLeast(1)
                val normalizedVol = (route.volume.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
                CastDeviceRoute(
                    id = route.id,
                    name = route.name,
                    description = route.description.orEmpty(),
                    isSelected = route.id == selectedId,
                    isConnecting = route.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING,
                    volume = normalizedVol,
                    canControlVolume = route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE,
                )
            }
        _castState.update { state -> state.copy(routes = routes) }
    }

    private fun syncActiveSessionSnapshot(overrideConnected: Boolean? = null) {
        val session = activeCastSession
        if (session == null) {
            _castState.update { it.copy(activeSession = null) }
            return
        }
        val selectedRoute = mediaRouter?.selectedRoute
        val routeId = selectedRoute?.takeIf { !it.isDefault }?.id ?: session.sessionId.orEmpty()
        val deviceName = session.castDevice?.friendlyName
            ?: selectedRoute?.takeIf { !it.isDefault }?.name
            ?: ""
        val remote = session.remoteMediaClient
        val playerState = remote?.playerState ?: MediaStatus.PLAYER_STATE_UNKNOWN
        val isPlaying = playerState == MediaStatus.PLAYER_STATE_PLAYING ||
            playerState == MediaStatus.PLAYER_STATE_BUFFERING
        val snapshot = CastSessionInfo(
            routeId = routeId,
            deviceName = deviceName,
            isConnected = overrideConnected ?: session.isConnected,
            isPlaying = isPlaying,
            positionMs = remote?.approximateStreamPosition?.coerceAtLeast(0L) ?: 0L,
            durationMs = remote?.streamDuration?.coerceAtLeast(0L) ?: 0L,
            volume = session.volume.toFloat().coerceIn(0f, 1f),
            isMuted = session.isMute,
        )
        _castState.update { it.copy(activeSession = snapshot) }
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }
}
