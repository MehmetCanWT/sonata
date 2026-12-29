package dev.sonata.android.discord

import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * Snapshot of the currently playing track synced to Discord Rich Presence.
 */
data class DiscordPresenceTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val artworkUrl: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val platformName: String? = null,
    val platformUrl: String? = null,
)

/**
 * User-configurable options governing Discord Rich Presence formatting and behavior.
 */
data class DiscordPresenceConfig(
    val enabled: Boolean = false,
    val appId: String = DiscordApplication.DEFAULT_APP_ID,
    val activityType: DiscordActivityType = DiscordActivityType.LISTENING,
    val showTimestamps: Boolean = true,
    val showArtwork: Boolean = true,
    val showButtons: Boolean = true,
)

/**
 * Live connection state of [DiscordRpcClient] exposed to Settings UI without leaking secrets.
 */
sealed interface DiscordRpcStatus {
    data object Disconnected : DiscordRpcStatus
    data object Connecting : DiscordRpcStatus
    data class Connected(val username: String? = null) : DiscordRpcStatus
    data object Reconnecting : DiscordRpcStatus
    data object AuthFailed : DiscordRpcStatus
    data class Error(val message: String) : DiscordRpcStatus
}

/**
 * Discord User Gateway v10 Rich Presence client for Sonata built on OkHttp WebSockets.
 *
 * Connects to `wss://gateway.discord.gg/?v=10&encoding=json`, authenticates via `IDENTIFY`
 * (op 2) with unified Android Chrome Web client properties, maintains `HEARTBEAT` (op 1) with jitter,
 * supports `RESUME` (op 6) and exponential backoff reconnects on drops, proxies external
 * track artwork through `/api/v10/applications/{id}/external-assets` with per-URL caching
 * and failure cooldowns, and sends throttled `SET_PRESENCE` (op 3) updates for active playback.
 */
class DiscordRpcClient(
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
    private val nowProviderMs: () -> Long = { System.currentTimeMillis() },
    private val fallbackArtworkResolver: (suspend (DiscordPresenceTrack) -> String?)? = null,
    private val tokenRefresher: (suspend () -> String?)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    private val _status = MutableStateFlow<DiscordRpcStatus>(DiscordRpcStatus.Disconnected)
    val status: StateFlow<DiscordRpcStatus> = _status.asStateFlow()

    private var token: String? = null
    private var isOAuthToken: Boolean = false
    private var refreshAttemptedForCurrentToken: Boolean = false
    private var config: DiscordPresenceConfig = DiscordPresenceConfig()
    private var currentTrack: DiscordPresenceTrack? = null

    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var presenceThrottleJob: Job? = null
    private var sessionId: String? = null
    private var resumeGatewayUrl: String? = null
    private var lastSequence: Int? = null
    private var lastDisconnectedAtMs: Long = 0L
    private var lastPresenceSentAtMs: Long = 0L
    private var connectedUsername: String? = null
    private var presenceStatus: String = DEFAULT_PRESENCE_STATUS
    private var heartbeatAcked: Boolean = true
    private var reconnectAttempts: Int = 0
    private var lastCloseLogKey: String? = null
    private var authRejected: Boolean = false
    private var isReady: Boolean = false
    private var disposed: Boolean = false

    private val assetCache = object : LinkedHashMap<AssetCacheKey, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AssetCacheKey, String>?): Boolean =
            size > MAX_CACHED_ASSETS
    }
    private val assetCooldownUntilMs = HashMap<AssetCacheKey, Long>()
    private val inFlightAssetKeys = HashSet<AssetCacheKey>()
    private val fallbackUrlCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHED_ASSETS
    }
    private val fallbackCooldownUntilMs = HashMap<String, Long>()
    private val inFlightFallbackTrackIds = HashSet<String>()

    private data class AssetCacheKey(
        val appId: String,
        val artworkUrl: String,
    )

    /**
     * Updates authentication credentials and presence configuration, connecting or
     * disconnecting the Gateway socket as needed.
     */
    fun updateAuthAndConfig(
        newToken: String?,
        newConfig: DiscordPresenceConfig,
        isOAuth: Boolean = false,
    ) {
        val normalizedToken = DiscordApplication.sanitizeToken(newToken)
        val resolvedConfig = newConfig.copy(appId = DiscordApplication.DEFAULT_APP_ID)

        var shouldConnect = false
        var shouldDisconnect = false
        var shouldClearPresenceFirst = false
        var shouldPushPresence = false

        synchronized(stateLock) {
            if (disposed) return
            val tokenChanged = token != normalizedToken || isOAuthToken != isOAuth
            val configChanged = config != resolvedConfig
            if (!tokenChanged && !configChanged) return

            token = normalizedToken
            isOAuthToken = isOAuth
            config = resolvedConfig

            if (tokenChanged) {
                sessionId = null
                resumeGatewayUrl = null
                lastSequence = null
                lastDisconnectedAtMs = 0L
                lastPresenceSentAtMs = 0L
                connectedUsername = null
                presenceStatus = DEFAULT_PRESENCE_STATUS
                authRejected = false
                refreshAttemptedForCurrentToken = false
                reconnectAttempts = 0
                lastCloseLogKey = null
            }

            if (normalizedToken == null || !resolvedConfig.enabled) {
                shouldClearPresenceFirst = isReady && webSocket != null
                shouldDisconnect = true
            } else if (tokenChanged || (webSocket == null && reconnectJob == null && !authRejected)) {
                shouldConnect = true
            } else if (isReady && webSocket != null && configChanged) {
                shouldPushPresence = true
            }
        }

        if (shouldDisconnect) {
            if (shouldClearPresenceFirst) {
                sendClearPresence()
            }
            closeConnectionLocked(resetSession = normalizedToken == null, nextStatus = DiscordRpcStatus.Disconnected)
        } else if (shouldConnect) {
            reconnectLocked(forceFresh = true)
        } else if (shouldPushPresence) {
            pushCurrentPresence()
        }
    }

    /**
     * Publishes an updated [track] state (or clears presence when null or paused),
     * automatically healing a disconnected Gateway socket when playback starts.
     */
    fun updatePresence(track: DiscordPresenceTrack?) {
        val shouldSend: Boolean
        val shouldReconnect: Boolean
        synchronized(stateLock) {
            if (disposed) return
            currentTrack = track
            val hasCreds = config.enabled && !token.isNullOrBlank()
            shouldSend = isReady && webSocket != null && hasCreds
            shouldReconnect = !shouldSend &&
                hasCreds &&
                track?.isPlaying == true &&
                webSocket == null &&
                reconnectJob == null &&
                !authRejected
        }
        if (shouldSend) {
            pushCurrentPresence()
        } else if (shouldReconnect) {
            openSocketIfEligible()
        }
    }

    /**
     * Triggers an immediate clean reconnect when device connectivity returns (e.g. Wi-Fi <-> cellular)
     * so the client does not stay stuck in a canceled/backoff state.
     */
    fun onNetworkAvailable() {
        val shouldReconnect: Boolean
        synchronized(stateLock) {
            if (disposed || authRejected || !config.enabled || token.isNullOrBlank()) return
            if (isReady && webSocket != null) return
            reconnectAttempts = 0
            val expiredSession = lastDisconnectedAtMs > 0L &&
                (nowProviderMs() - lastDisconnectedAtMs) > SESSION_MAX_AGE_MS
            if (expiredSession || resumeGatewayUrl == null) {
                sessionId = null
                resumeGatewayUrl = null
                lastSequence = null
            }
            shouldReconnect = true
        }
        if (shouldReconnect) {
            reconnectLocked(forceFresh = false)
        }
    }

    /**
     * Forces a fresh Gateway reconnect when enabled and authenticated.
     */
    fun reconnect() {
        synchronized(stateLock) {
            if (disposed) return
            authRejected = false
            reconnectAttempts = 0
            if (token.isNullOrBlank() || !config.enabled) {
                _status.value = DiscordRpcStatus.Disconnected
                return
            }
        }
        reconnectLocked(forceFresh = false)
    }

    /**
     * Gracefully clears Rich Presence, closes any active WebSocket, and cancels internal jobs.
     */
    fun disconnect() {
        val shouldClear: Boolean
        synchronized(stateLock) {
            if (disposed) return
            disposed = true
            shouldClear = isReady && webSocket != null
        }
        if (shouldClear) {
            sendClearPresence()
        }
        closeConnectionLocked(resetSession = true, nextStatus = DiscordRpcStatus.Disconnected)
        scope.cancel()
    }

    private fun reconnectLocked(forceFresh: Boolean) {
        closeConnectionLocked(
            resetSession = forceFresh,
            nextStatus = if (forceFresh) DiscordRpcStatus.Connecting else DiscordRpcStatus.Reconnecting,
        )
        openSocketIfEligible()
    }

    private fun closeConnectionLocked(
        resetSession: Boolean,
        nextStatus: DiscordRpcStatus,
    ) {
        val activeSocket: WebSocket?
        synchronized(stateLock) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            presenceThrottleJob?.cancel()
            presenceThrottleJob = null
            activeSocket = webSocket
            webSocket = null
            isReady = false
            heartbeatAcked = true
            if (resetSession) {
                sessionId = null
                resumeGatewayUrl = null
                lastSequence = null
                lastDisconnectedAtMs = 0L
                connectedUsername = null
                presenceStatus = DEFAULT_PRESENCE_STATUS
            } else {
                lastDisconnectedAtMs = nowProviderMs()
            }
            if (!authRejected || nextStatus == DiscordRpcStatus.AuthFailed || nextStatus == DiscordRpcStatus.Disconnected) {
                _status.value = nextStatus
            }
        }
        dev.sonata.android.data.runCatchingUnit { activeSocket?.close(CLOSE_NORMAL, "Closing session") }
    }

    private fun openSocketIfEligible() {
        val gatewayUrl: String
        val activeToken: String
        val activeIsOAuth: Boolean
        synchronized(stateLock) {
            if (disposed || authRejected || !config.enabled) return
            activeToken = token ?: return
            activeIsOAuth = isOAuthToken
            if (webSocket != null) return
            val expiredSession = lastDisconnectedAtMs > 0L &&
                (nowProviderMs() - lastDisconnectedAtMs) > SESSION_MAX_AGE_MS
            if (expiredSession) {
                sessionId = null
                resumeGatewayUrl = null
                lastSequence = null
            }
            gatewayUrl = resumeGatewayUrl
                ?.takeIf { !sessionId.isNullOrBlank() && it.startsWith("wss://") }
                ?.let { base ->
                    if (base.contains("v=")) base else "${base.trimEnd('/')}/?v=10&encoding=json"
                }
                ?: DiscordApplication.GATEWAY_URL
            if (_status.value !is DiscordRpcStatus.Error) {
                _status.value = if (sessionId != null) DiscordRpcStatus.Reconnecting else DiscordRpcStatus.Connecting
            }
        }

        val request = Request.Builder()
            .url(gatewayUrl)
            .apply {
                if (activeIsOAuth) {
                    header("User-Agent", DiscordApplication.GATEWAY_USER_AGENT)
                }
            }
            .build()

        val socket = httpClient.newWebSocket(request, GatewayListener(activeToken, activeIsOAuth))
        synchronized(stateLock) {
            if (disposed || token != activeToken || !config.enabled) {
                dev.sonata.android.data.runCatchingUnit { socket.close(CLOSE_NORMAL, "Stale socket") }
                return
            }
            webSocket = socket
        }
    }

    private fun scheduleReconnect(
        delayMs: Long? = null,
        preserveErrorStatus: Boolean = false,
    ) {
        synchronized(stateLock) {
            if (disposed || authRejected || !config.enabled || token.isNullOrBlank()) return
            if (reconnectJob?.isActive == true) return
            val attempt = reconnectAttempts.coerceAtMost(MAX_BACKOFF_SHIFT)
            reconnectAttempts += 1
            val waitMs = delayMs ?: (BASE_RECONNECT_DELAY_MS shl attempt).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            if (!preserveErrorStatus) {
                _status.value = DiscordRpcStatus.Reconnecting
            }
            reconnectJob = scope.launch {
                delay(waitMs)
                synchronized(stateLock) {
                    reconnectJob = null
                }
                openSocketIfEligible()
            }
        }
    }

    private fun startHeartbeatLoop(socket: WebSocket, intervalMs: Long) {
        val safeInterval = intervalMs.coerceAtLeast(MIN_HEARTBEAT_INTERVAL_MS)
        synchronized(stateLock) {
            heartbeatJob?.cancel()
            heartbeatAcked = true
            heartbeatJob = scope.launch {
                val jitterMs = (safeInterval * (0.1 + 0.8 * Random.nextDouble())).toLong()
                delay(jitterMs)
                while (isActive) {
                    val seq: Int?
                    val canContinue: Boolean
                    synchronized(stateLock) {
                        canContinue = !disposed && webSocket === socket && heartbeatAcked
                        if (canContinue) {
                            heartbeatAcked = false
                        }
                        seq = lastSequence
                    }
                    if (!canContinue) {
                        Log.d(TAG, "Discord gateway heartbeat ACK missed; reconnecting")
                        dev.sonata.android.data.runCatchingUnit { socket.cancel() }
                        return@launch
                    }
                    val sent = runCatching { socket.send(buildHeartbeatPayload(seq).toString()) }.getOrDefault(false)
                    if (!sent) {
                        dev.sonata.android.data.runCatchingUnit { socket.cancel() }
                        return@launch
                    }
                    delay(safeInterval)
                }
            }
        }
    }

    private fun sendClearPresence() {
        val socket: WebSocket
        val activeConfig: DiscordPresenceConfig
        val activeStatus: String
        synchronized(stateLock) {
            socket = webSocket ?: return
            activeConfig = config
            activeStatus = presenceStatus
        }
        val payload = buildPresencePayload(
            track = null,
            config = activeConfig,
            largeImageAsset = null,
            nowMs = nowProviderMs(),
            presenceStatus = activeStatus,
        )
        dev.sonata.android.data.runCatchingUnit { socket.send(payload.toString()) }
    }

    private fun pushCurrentPresence() {
        val socket: WebSocket
        val activeToken: String
        val activeConfig: DiscordPresenceConfig
        val activeStatus: String
        val trackSnapshot: DiscordPresenceTrack?
        val cachedImage: String?
        val shouldFetchAsset: Boolean
        val targetArtworkUrl: String?
        val shouldResolveFallbackUrl: Boolean

        val nowAtDispatch = nowProviderMs()
        val deferredWaitMs: Long
        synchronized(stateLock) {
            if (disposed || !isReady) return
            socket = webSocket ?: return
            activeToken = token ?: return
            activeConfig = config
            activeStatus = presenceStatus
            trackSnapshot = currentTrack
            deferredWaitMs = computePresenceThrottleDelayMs(nowAtDispatch, lastPresenceSentAtMs)
            if (deferredWaitMs > 0L) {
                if (presenceThrottleJob?.isActive != true) {
                    presenceThrottleJob = scope.launch {
                        delay(deferredWaitMs)
                        synchronized(stateLock) {
                            presenceThrottleJob = null
                        }
                        pushCurrentPresence()
                    }
                }
                return
            }
            presenceThrottleJob?.cancel()
            presenceThrottleJob = null
            lastPresenceSentAtMs = nowAtDispatch
            val rawArtworkUrl = trackSnapshot
                ?.takeIf { it.isPlaying && activeConfig.enabled }
                ?.artworkUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            val candidateUrl = when {
                rawArtworkUrl == null -> trackSnapshot?.id?.let { fallbackUrlCache[it] }
                resolveDirectDiscordAsset(rawArtworkUrl) != null -> rawArtworkUrl
                rawArtworkUrl.startsWith("http://") || rawArtworkUrl.startsWith("https://") -> rawArtworkUrl
                else -> fallbackUrlCache[trackSnapshot.id]
            }

            val directAsset = candidateUrl?.let { resolveDirectDiscordAsset(it) }
            val now = nowProviderMs()
            if (directAsset != null) {
                cachedImage = directAsset
                shouldFetchAsset = false
                targetArtworkUrl = null
                shouldResolveFallbackUrl = false
            } else if (candidateUrl != null && (candidateUrl.startsWith("http://") || candidateUrl.startsWith("https://"))) {
                val key = AssetCacheKey(DiscordApplication.DEFAULT_APP_ID, candidateUrl)
                cachedImage = assetCache[key]
                val cooledDown = (assetCooldownUntilMs[key] ?: 0L) > now
                shouldFetchAsset = cachedImage == null && !cooledDown && inFlightAssetKeys.add(key)
                targetArtworkUrl = candidateUrl
                shouldResolveFallbackUrl = false
            } else if (trackSnapshot != null && trackSnapshot.isPlaying && activeConfig.enabled) {
                cachedImage = null
                shouldFetchAsset = false
                targetArtworkUrl = null
                val cooledDown = (fallbackCooldownUntilMs[trackSnapshot.id] ?: 0L) > now
                shouldResolveFallbackUrl = !cooledDown && inFlightFallbackTrackIds.add(trackSnapshot.id)
            } else {
                cachedImage = null
                shouldFetchAsset = false
                targetArtworkUrl = null
                shouldResolveFallbackUrl = false
            }
        }

        val payload = buildPresencePayload(
            track = trackSnapshot,
            config = activeConfig,
            largeImageAsset = cachedImage,
            nowMs = nowAtDispatch,
            presenceStatus = activeStatus,
        )
        dev.sonata.android.data.runCatchingUnit { socket.send(payload.toString()) }

        if (shouldResolveFallbackUrl && trackSnapshot != null) {
            val trackId = trackSnapshot.id
            scope.launch {
                try {
                    val resolvedUrl = runCatching { fallbackArtworkResolver?.invoke(trackSnapshot) }
                        .getOrNull()
                        ?.trim()
                        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                        ?: buildYoutubeFallbackArtworkUrl(trackId)
                    val shouldRefresh = synchronized(stateLock) {
                        inFlightFallbackTrackIds.remove(trackId)
                        if (resolvedUrl != null) {
                            fallbackUrlCache[trackId] = resolvedUrl
                            fallbackCooldownUntilMs.remove(trackId)
                            !disposed && isReady && config.enabled &&
                                currentTrack?.id == trackId && currentTrack?.isPlaying == true
                        } else {
                            fallbackCooldownUntilMs[trackId] = nowProviderMs() + ASSET_FAILURE_COOLDOWN_MS
                            false
                        }
                    }
                    if (shouldRefresh) {
                        pushCurrentPresence()
                    }
                } catch (_: Throwable) {
                    synchronized(stateLock) {
                        inFlightFallbackTrackIds.remove(trackId)
                        fallbackCooldownUntilMs[trackId] = nowProviderMs() + ASSET_FAILURE_COOLDOWN_MS
                    }
                }
            }
        }

        if (shouldFetchAsset && !targetArtworkUrl.isNullOrBlank() && trackSnapshot != null) {
            val key = AssetCacheKey(DiscordApplication.DEFAULT_APP_ID, targetArtworkUrl)
            scope.launch {
                try {
                    var result = fetchExternalAsset(
                        token = activeToken,
                        appId = DiscordApplication.DEFAULT_APP_ID,
                        artworkUrl = targetArtworkUrl,
                    )
                    if (result is ExternalAssetResult.Failed) {
                        val resolverUrl = runCatching { fallbackArtworkResolver?.invoke(trackSnapshot) }
                            .getOrNull()
                            ?.trim()
                            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                        if (resolverUrl != null && resolverUrl != targetArtworkUrl) {
                            result = fetchExternalAsset(
                                token = activeToken,
                                appId = DiscordApplication.DEFAULT_APP_ID,
                                artworkUrl = resolverUrl,
                            )
                        }
                    }
                    if (result is ExternalAssetResult.Failed) {
                        val fallbackUrl = buildYoutubeFallbackArtworkUrl(trackSnapshot.id)
                        if (fallbackUrl != null && fallbackUrl != targetArtworkUrl) {
                            result = fetchExternalAsset(
                                token = activeToken,
                                appId = DiscordApplication.DEFAULT_APP_ID,
                                artworkUrl = fallbackUrl,
                            )
                        }
                    }
                    val shouldRefreshPresence: Boolean
                    synchronized(stateLock) {
                        inFlightAssetKeys.remove(key)
                        val resolved = applyExternalAssetResultLocked(key, result, nowProviderMs())
                        shouldRefreshPresence = resolved != null &&
                            !disposed &&
                            isReady &&
                            config.enabled &&
                            currentTrack?.id == trackSnapshot.id &&
                            currentTrack?.isPlaying == true
                    }
                    if (shouldRefreshPresence) {
                        pushCurrentPresence()
                    }
                } catch (t: Throwable) {
                    synchronized(stateLock) {
                        inFlightAssetKeys.remove(key)
                        assetCooldownUntilMs[key] = nowProviderMs() + ASSET_FAILURE_COOLDOWN_MS
                    }
                    Log.d(
                        TAG,
                        "External asset lookup failed: ${DiscordApplication.redactSensitiveText(t.message.orEmpty(), activeToken)}",
                    )
                }
            }
        }
    }

    internal sealed interface ExternalAssetResult {
        data class Found(val assetPath: String) : ExternalAssetResult
        data class RateLimited(val cooldownMs: Long) : ExternalAssetResult
        data object Failed : ExternalAssetResult
    }

    private fun applyExternalAssetResultLocked(
        key: AssetCacheKey,
        result: ExternalAssetResult,
        nowMs: Long,
    ): String? = when (result) {
        is ExternalAssetResult.Found -> {
            assetCache[key] = result.assetPath
            assetCooldownUntilMs.remove(key)
            result.assetPath
        }
        is ExternalAssetResult.RateLimited -> {
            assetCooldownUntilMs[key] = nowMs + result.cooldownMs
            null
        }
        ExternalAssetResult.Failed -> {
            assetCooldownUntilMs[key] = nowMs + ASSET_FAILURE_COOLDOWN_MS
            null
        }
    }

    internal fun fetchAndRecordExternalAssetForTest(
        token: String,
        appId: String,
        artworkUrl: String,
    ): String? {
        val lockedAppId = DiscordApplication.resolveAppId(appId)
        val result = fetchExternalAsset(token, lockedAppId, artworkUrl)
        val key = AssetCacheKey(lockedAppId, artworkUrl)
        return synchronized(stateLock) {
            applyExternalAssetResultLocked(key, result, nowProviderMs())
        }
    }

    internal fun assetCooldownUntilMsForTest(appId: String, artworkUrl: String): Long? =
        synchronized(stateLock) { assetCooldownUntilMs[AssetCacheKey(DiscordApplication.resolveAppId(appId), artworkUrl)] }

    private fun fetchExternalAsset(
        token: String,
        appId: String,
        artworkUrl: String,
    ): ExternalAssetResult {
        val bodyJson = JSONObject().apply {
            put("urls", JSONArray().put(artworkUrl))
        }.toString()
        val locale = Locale.getDefault().toLanguageTag().ifBlank { "en-US" }
        val authHeaderValue = if (isOAuthToken) DiscordApplication.bearerToken(token) else token
        val request = Request.Builder()
            .url(DiscordApplication.externalAssetsUrl(appId))
            .header("Authorization", authHeaderValue)
            .header("User-Agent", DiscordApplication.GATEWAY_USER_AGENT)
            .apply {
                if (isOAuthToken) {
                    header("X-Super-Properties", DiscordApplication.buildSuperPropertiesBase64(locale))
                }
            }
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (response.code == 429) {
                val retryAfterSec = response.header("Retry-After")?.toDoubleOrNull()?.coerceAtLeast(1.0)
                val cooldownMs = retryAfterSec?.let { (it * 1000.0).toLong() } ?: ASSET_FAILURE_COOLDOWN_MS
                return ExternalAssetResult.RateLimited(cooldownMs)
            }
            if (!response.isSuccessful) {
                val errPreview = DiscordApplication.redactSensitiveText(
                    response.body.string().orEmpty().replace('\n', ' ').take(180),
                    token,
                )
                Log.w(TAG, "Discord external-assets HTTP ${response.code}: $errPreview")
                return ExternalAssetResult.Failed
            }
            val rawBody = response.body.string().orEmpty()
            val externalPath = parseExternalAssetPath(rawBody) ?: return ExternalAssetResult.Failed
            val normalized = DiscordApplication.normalizeExternalAssetImage(externalPath)
            return if (normalized.isNotEmpty()) {
                Log.i(TAG, "Discord external-assets OK")
                ExternalAssetResult.Found(normalized)
            } else {
                ExternalAssetResult.Failed
            }
        }
    }

    private inner class GatewayListener(
        private val activeToken: String,
        private val activeIsOAuth: Boolean,
    ) : WebSocketListener() {

        override fun onMessage(webSocket: WebSocket, text: String) {
            val payload = runCatching { JSONObject(text) }.getOrNull() ?: return
            val op = payload.optInt("op", -1)
            val seq = if (payload.isNull("s")) null else payload.optInt("s", -1).takeIf { it >= 0 }
            if (seq != null) {
                synchronized(stateLock) {
                    if (this@DiscordRpcClient.webSocket === webSocket) {
                        lastSequence = seq
                    }
                }
            }

            when (op) {
                OP_HELLO -> {
                    val intervalMs = payload.optJSONObject("d")
                        ?.optLong("heartbeat_interval", DEFAULT_HEARTBEAT_INTERVAL_MS)
                        ?: DEFAULT_HEARTBEAT_INTERVAL_MS

                    val resumeInfo: Pair<String, Int>?
                    synchronized(stateLock) {
                        val expiredSession = lastDisconnectedAtMs > 0L &&
                            (nowProviderMs() - lastDisconnectedAtMs) > SESSION_MAX_AGE_MS
                        if (expiredSession) {
                            sessionId = null
                            resumeGatewayUrl = null
                            lastSequence = null
                        }
                        val sid = sessionId
                        val lastSeq = lastSequence
                        resumeInfo = if (!sid.isNullOrBlank() && lastSeq != null) sid to lastSeq else null
                    }
                    // Match BitChord handshake order: IDENTIFY/RESUME first, then start heartbeats.
                    val authToken = if (activeIsOAuth) DiscordApplication.bearerToken(activeToken) else activeToken
                    val authFrame = if (resumeInfo != null) {
                        Log.i(TAG, "Discord gateway RESUME fp=${DiscordApplication.tokenFingerprint(activeToken)} oauth=$activeIsOAuth")
                        buildResumePayload(authToken, resumeInfo.first, resumeInfo.second)
                    } else {
                        Log.i(TAG, "Discord gateway IDENTIFY fp=${DiscordApplication.tokenFingerprint(activeToken)} oauth=$activeIsOAuth len=${activeToken.length} dots=${activeToken.count { it == '.' }}")
                        if (activeIsOAuth) {
                            buildOAuthIdentifyPayload(authToken)
                        } else {
                            buildIdentifyPayload(activeToken, Locale.getDefault().toLanguageTag())
                        }
                    }
                    webSocket.send(authFrame.toString())
                    startHeartbeatLoop(webSocket, intervalMs)
                }

                OP_HEARTBEAT -> {
                    val currentSeq = synchronized(stateLock) { lastSequence }
                    webSocket.send(buildHeartbeatPayload(currentSeq).toString())
                }

                OP_HEARTBEAT_ACK -> {
                    synchronized(stateLock) {
                        heartbeatAcked = true
                    }
                }

                OP_DISPATCH -> {
                    val eventName = payload.optString("t", "")
                    val data = payload.optJSONObject("d")
                    when (eventName) {
                        "READY" -> {
                            val userObj = data?.optJSONObject("user")
                            val displayName = userObj?.optString("global_name", "")?.takeIf { it.isNotBlank() }
                                ?: userObj?.optString("username", "")?.takeIf { it.isNotBlank() }
                            val sid = data?.optString("session_id", "")?.takeIf { it.isNotBlank() }
                            val resumeUrl = data?.optString("resume_gateway_url", "")?.takeIf { it.isNotBlank() }
                            val resolvedStatus = extractVisiblePresenceStatus(data)
                            synchronized(stateLock) {
                                if (this@DiscordRpcClient.webSocket !== webSocket) return
                                sessionId = sid
                                resumeGatewayUrl = resumeUrl
                                lastDisconnectedAtMs = 0L
                                connectedUsername = displayName
                                presenceStatus = resolvedStatus
                                isReady = true
                                reconnectAttempts = 0
                                lastCloseLogKey = null
                                _status.value = DiscordRpcStatus.Connected(displayName)
                            }
                            Log.i(TAG, "Discord gateway READY: user=${displayName.orEmpty()}")
                            pushCurrentPresence()
                        }

                        "RESUMED" -> {
                            val displayName: String?
                            synchronized(stateLock) {
                                if (this@DiscordRpcClient.webSocket !== webSocket) return
                                lastDisconnectedAtMs = 0L
                                isReady = true
                                reconnectAttempts = 0
                                lastCloseLogKey = null
                                displayName = connectedUsername
                                _status.value = DiscordRpcStatus.Connected(displayName)
                            }
                            pushCurrentPresence()
                        }
                    }
                }

                OP_RECONNECT -> {
                    Log.i(TAG, "Discord gateway requested reconnect")
                    dev.sonata.android.data.runCatchingUnit { webSocket.close(CLOSE_RECONNECT, "Gateway reconnect") }
                }

                OP_INVALID_SESSION -> {
                    val resumable = payload.optBoolean("d", false)
                    synchronized(stateLock) {
                        if (!resumable) {
                            sessionId = null
                            resumeGatewayUrl = null
                            lastSequence = null
                        }
                        isReady = false
                    }
                    dev.sonata.android.data.runCatchingUnit { webSocket.close(CLOSE_RECONNECT, "Invalid session") }
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            dev.sonata.android.data.runCatchingUnit { webSocket.close(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleSocketEnded(webSocket, code = code, httpCode = null, reason = reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val httpCode = response?.code
            val rawDetail = t.message?.trim().orEmpty().ifEmpty {
                httpCode?.let { "HTTP $it" }.orEmpty()
            }
            val safeMsg = DiscordApplication.redactSensitiveText(rawDetail, activeToken)
            Log.d(TAG, "Discord gateway socket error: $safeMsg")
            handleSocketEnded(webSocket, code = -1, httpCode = httpCode, reason = safeMsg, resetSessionOnFailure = true)
        }

        private fun handleSocketEnded(
            socket: WebSocket,
            code: Int,
            httpCode: Int?,
            reason: String,
            resetSessionOnFailure: Boolean = false,
        ) {
            val shouldReconnect: Boolean
            val preserveError: Boolean
            var customDelayMs: Long? = null
            synchronized(stateLock) {
                if (this@DiscordRpcClient.webSocket !== socket) return
                this@DiscordRpcClient.webSocket = null
                heartbeatJob?.cancel()
                heartbeatJob = null
                presenceThrottleJob?.cancel()
                presenceThrottleJob = null
                isReady = false
                lastDisconnectedAtMs = nowProviderMs()

                if (code in FATAL_AUTH_CLOSE_CODES || httpCode == 401) {
                    val safeReason = DiscordApplication.redactSensitiveText(reason, activeToken)
                    Log.w(TAG, "Discord gateway auth rejected: fp=${DiscordApplication.tokenFingerprint(activeToken)} oauth=$activeIsOAuth code=$code http=$httpCode reason=$safeReason")
                    sessionId = null
                    resumeGatewayUrl = null
                    lastSequence = null
                    connectedUsername = null
                    if (activeIsOAuth && tokenRefresher != null && !refreshAttemptedForCurrentToken && !disposed) {
                        refreshAttemptedForCurrentToken = true
                        _status.value = DiscordRpcStatus.Reconnecting
                        scope.launch {
                            val refreshed = runCatching { tokenRefresher.invoke() }.getOrNull()
                            val clean = DiscordApplication.sanitizeToken(refreshed)
                            if (clean != null) {
                                synchronized(stateLock) {
                                    token = clean
                                    isOAuthToken = true
                                    authRejected = false
                                    refreshAttemptedForCurrentToken = false
                                }
                                openSocketIfEligible()
                            } else {
                                synchronized(stateLock) {
                                    authRejected = true
                                    _status.value = DiscordRpcStatus.AuthFailed
                                }
                            }
                        }
                        return
                    }
                    authRejected = true
                    _status.value = DiscordRpcStatus.AuthFailed
                    return
                }
                if (code != CLOSE_NORMAL && !disposed) {
                    val safeReason = DiscordApplication.redactSensitiveText(reason, activeToken)
                    val logKey = "$code:$httpCode:$safeReason"
                    if (logKey != lastCloseLogKey) {
                        lastCloseLogKey = logKey
                        Log.w(TAG, "Discord gateway closed: code=$code http=$httpCode reason=$safeReason")
                    } else {
                        Log.d(TAG, "Discord gateway closed (repeated): code=$code http=$httpCode reason=$safeReason")
                    }
                }
                if (disposed || !config.enabled || token != activeToken) {
                    if (!authRejected) {
                        _status.value = DiscordRpcStatus.Disconnected
                    }
                    return
                }
                if (code == CLOSE_NORMAL && reason == "Closing session") {
                    if (!authRejected) {
                        _status.value = DiscordRpcStatus.Disconnected
                    }
                    return
                }
                // Clear dead resume hosts on socket failure or invalid/expired session codes.
                if (resetSessionOnFailure || code == 4003 || code == 4007 || code == 4009) {
                    sessionId = null
                    resumeGatewayUrl = null
                    lastSequence = null
                }
                if (code == CLOSE_RATE_LIMITED) {
                    customDelayMs = RATE_LIMITED_MIN_DELAY_MS
                }
                val isUnexpectedCloseError = code >= 4000 && code != CLOSE_RECONNECT && code != CLOSE_ZOMBIE
                if (code < 0 || isUnexpectedCloseError) {
                    val sanitizedReason = DiscordApplication.redactSensitiveText(reason.trim(), activeToken)
                    val detail = when {
                        sanitizedReason.isNotBlank() -> sanitizedReason
                        isUnexpectedCloseError -> "WS $code"
                        else -> ""
                    }
                    _status.value = DiscordRpcStatus.Error(detail)
                    preserveError = true
                } else {
                    preserveError = false
                }
                shouldReconnect = true
            }
            if (shouldReconnect) {
                scheduleReconnect(delayMs = customDelayMs, preserveErrorStatus = preserveError)
            }
        }
    }

    companion object {
        private const val TAG = "SonataDiscordRpc"
        private const val DEFAULT_PRESENCE_STATUS = "online"

        internal const val OP_DISPATCH = 0
        internal const val OP_HEARTBEAT = 1
        internal const val OP_IDENTIFY = 2
        internal const val OP_PRESENCE_UPDATE = 3
        internal const val OP_RESUME = 6
        internal const val OP_RECONNECT = 7
        internal const val OP_INVALID_SESSION = 9
        internal const val OP_HELLO = 10
        internal const val OP_HEARTBEAT_ACK = 11

        private const val CLOSE_NORMAL = 1000
        private const val CLOSE_RECONNECT = 4000
        private const val CLOSE_ZOMBIE = 4001
        private const val CLOSE_RATE_LIMITED = 4008
        internal val FATAL_AUTH_CLOSE_CODES = setOf(4004)

        private const val DEFAULT_HEARTBEAT_INTERVAL_MS = 41_250L
        private const val MIN_HEARTBEAT_INTERVAL_MS = 5_000L
        private const val BASE_RECONNECT_DELAY_MS = 1_500L
        private const val MAX_RECONNECT_DELAY_MS = 120_000L
        private const val RATE_LIMITED_MIN_DELAY_MS = 15_000L
        private const val SESSION_MAX_AGE_MS = 5 * 60_000L
        internal const val PRESENCE_MIN_INTERVAL_MS = 4_000L
        private const val MAX_BACKOFF_SHIFT = 7
        private const val MAX_CACHED_ASSETS = 200
        private const val ASSET_FAILURE_COOLDOWN_MS = 60_000L

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val YOUTUBE_ID_REGEX = Regex("""^[A-Za-z0-9_-]{6,32}$""")
        internal val ALLOWED_STATUSES = setOf("online", "idle", "dnd", "invisible")

        internal fun computePresenceThrottleDelayMs(
            nowMs: Long,
            lastSentAtMs: Long,
            minIntervalMs: Long = PRESENCE_MIN_INTERVAL_MS,
        ): Long {
            if (lastSentAtMs <= 0L) return 0L
            val elapsed = nowMs - lastSentAtMs
            if (elapsed < 0L || elapsed >= minIntervalMs) return 0L
            return minIntervalMs - elapsed
        }

        fun defaultOkHttpClient(): OkHttpClient = dev.sonata.android.data.SonataHttpClient.derived(httpsOnly = true) {
            connectTimeout(15, TimeUnit.SECONDS)
            readTimeout(0, TimeUnit.MILLISECONDS)
            writeTimeout(15, TimeUnit.SECONDS)
            pingInterval(25, TimeUnit.SECONDS)
        }

        internal fun resolveDirectDiscordAsset(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            return when {
                trimmed.startsWith("mp:") -> trimmed
                trimmed.startsWith("https://media.discordapp.net/") ||
                    trimmed.startsWith("http://media.discordapp.net/") ->
                    DiscordApplication.normalizeExternalAssetImage(trimmed)
                else -> null
            }
        }

        internal fun parseExternalAssetPath(rawBody: String): String? {
            if (rawBody.isBlank()) return null
            val array = runCatching { JSONArray(rawBody) }.getOrNull()
            if (array != null && array.length() > 0) {
                val first = array.optJSONObject(0) ?: return null
                return first.optString("external_asset_path", "").trim().takeIf { it.isNotEmpty() }
            }
            val obj = runCatching { JSONObject(rawBody) }.getOrNull() ?: return null
            return obj.optString("external_asset_path", "").trim().takeIf { it.isNotEmpty() }
        }

        internal fun extractVisiblePresenceStatus(readyData: JSONObject?): String {
            val settingsStatus = readyData?.optJSONObject("user_settings")
                ?.optString("status", "")
                ?.trim()
                ?.lowercase(Locale.ROOT)
            if (settingsStatus != null && settingsStatus in ALLOWED_STATUSES) {
                return settingsStatus
            }
            val sessions = readyData?.optJSONArray("sessions")
            if (sessions != null) {
                for (i in 0 until sessions.length()) {
                    val st = sessions.optJSONObject(i)
                        ?.optString("status", "")
                        ?.trim()
                        ?.lowercase(Locale.ROOT)
                    if (st != null && st in ALLOWED_STATUSES) {
                        return st
                    }
                }
            }
            return DEFAULT_PRESENCE_STATUS
        }

        internal fun buildYoutubeFallbackArtworkUrl(trackId: String): String? {
            val trimmed = trackId.trim()
            if (!YOUTUBE_ID_REGEX.matches(trimmed)) return null
            return "https://i.ytimg.com/vi/$trimmed/hqdefault.jpg"
        }

        internal fun buildHeartbeatPayload(sequence: Int?): JSONObject = JSONObject().apply {
            put("op", OP_HEARTBEAT)
            if (sequence != null) {
                put("d", sequence)
            } else {
                put("d", JSONObject.NULL)
            }
        }

        /**
         * Official Discord Social Layer OAuth2 IDENTIFY payload (modeled after Metrolist 2026).
         * Expects [bearerToken] formatted as `Bearer <oauth_access_token>`.
         */
        internal fun buildOAuthIdentifyPayload(bearerToken: String): JSONObject = JSONObject().apply {
            put("op", OP_IDENTIFY)
            put(
                "d",
                JSONObject().apply {
                    put("token", DiscordApplication.bearerToken(bearerToken))
                    put("intents", 0)
                    put(
                        "properties",
                        JSONObject().apply {
                            put("os", "Android")
                            put("browser", "Discord Android")
                            put("device", DiscordApplication.DEFAULT_APP_ID)
                        },
                    )
                    put("compress", false)
                },
            )
        }

        internal fun buildIdentifyPayload(
            token: String,
            @Suppress("UNUSED_PARAMETER") locale: String = "en-US",
        ): JSONObject = JSONObject().apply {
            put("op", OP_IDENTIFY)
            put(
                "d",
                JSONObject().apply {
                    put("capabilities", 65)
                    put("compress", false)
                    put("largeThreshold", 100)
                    put(
                        "properties",
                        JSONObject().apply {
                            put("browser", "Discord Client")
                            put("device", "ktor")
                            put("os", "Windows")
                        },
                    )
                    put("token", token)
                },
            )
        }

        internal fun buildResumePayload(
            token: String,
            sessionId: String,
            sequence: Int,
        ): JSONObject = JSONObject().apply {
            put("op", OP_RESUME)
            put(
                "d",
                JSONObject().apply {
                    put("token", token)
                    put("session_id", sessionId)
                    put("seq", sequence)
                },
            )
        }

        internal fun computeAdjustedTimestamps(
            positionMs: Long,
            durationMs: Long,
            playbackSpeed: Float,
            nowMs: Long,
        ): Pair<Long, Long?> {
            val speed = if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.5f, 2.0f) else 1.0f
            val safePos = positionMs.coerceAtLeast(0L)
            val elapsedRealMs = (safePos / speed).toLong()
            val startMs = nowMs - elapsedRealMs
            val endMs = if (durationMs > 0L) {
                val safeEndPos = safePos.coerceAtMost(durationMs)
                val remainingRealMs = ((durationMs - safeEndPos).coerceAtLeast(0L) / speed).toLong()
                nowMs + remainingRealMs
            } else {
                null
            }
            return startMs to endMs
        }

        internal fun formatTrackDetails(title: String, playbackSpeed: Float): String {
            val cleanTitle = title.trim().ifEmpty { DiscordApplication.DEFAULT_APP_NAME }
            val speed = if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.5f, 2.0f) else 1.0f
            val withBadge = if (abs(speed - 1.0f) >= 0.05f) {
                val formatted = String.format(Locale.US, "%.2fx", speed)
                    .replace(Regex("""0+x$"""), "x")
                    .replace(".x", "x")
                "$cleanTitle · $formatted"
            } else {
                cleanTitle
            }
            return clampDiscordField(withBadge)
        }

        /**
         * Clamps text to Discord's 128-character Rich Presence limit and pads single-character
         * strings to 2 characters so Discord Gateway never silently rejects the activity.
         */
        internal fun clampDiscordField(raw: String, maxLength: Int = 128): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val clamped = if (trimmed.length <= maxLength) {
                trimmed
            } else if (maxLength <= 1) {
                trimmed.take(maxLength)
            } else {
                trimmed.take(maxLength - 1) + "…"
            }
            return if (clamped.length == 1 && maxLength >= 2) "$clamped " else clamped
        }

        internal fun buildPresencePayload(
            track: DiscordPresenceTrack?,
            config: DiscordPresenceConfig,
            largeImageAsset: String?,
            nowMs: Long = System.currentTimeMillis(),
            presenceStatus: String = DEFAULT_PRESENCE_STATUS,
        ): JSONObject {
            val activities = JSONArray()
            if (config.enabled && track != null && track.isPlaying && track.title.isNotBlank()) {
                val (rawPlatformLabel, platformUrl) = if (
                    !track.platformName.isNullOrBlank() &&
                    !track.platformUrl.isNullOrBlank() &&
                    track.platformUrl.startsWith("https://") &&
                    track.platformUrl.length <= DiscordApplication.MAX_BUTTON_URL_LEN
                ) {
                    track.platformName to track.platformUrl
                } else {
                    DiscordApplication.resolvePlatformButton(track.id, track.title, track.artist)
                }
                val platformLabel = clampDiscordField(rawPlatformLabel, DiscordApplication.MAX_BUTTON_LABEL_LEN)
                val activity = JSONObject().apply {
                    put("name", DiscordApplication.DEFAULT_APP_NAME)
                    put("type", DiscordActivityType.LISTENING.gatewayType)
                    put("application_id", DiscordApplication.DEFAULT_APP_ID)
                    put("details", formatTrackDetails(track.title, track.playbackSpeed))
                    if (track.artist.isNotBlank()) {
                        put("state", clampDiscordField(track.artist))
                    }
                    val (startMs, endMs) = computeAdjustedTimestamps(
                        positionMs = track.positionMs,
                        durationMs = track.durationMs,
                        playbackSpeed = track.playbackSpeed,
                        nowMs = nowMs,
                    )
                    put(
                        "timestamps",
                        JSONObject().apply {
                            put("start", startMs)
                            if (endMs != null) {
                                put("end", endMs)
                            }
                        },
                    )
                    if (!largeImageAsset.isNullOrBlank()) {
                        val largeText = track.album.takeIf { it.isNotBlank() } ?: track.title
                        put(
                            "assets",
                            JSONObject().apply {
                                put("large_image", largeImageAsset)
                                put("large_text", clampDiscordField(largeText))
                            },
                        )
                    }
                    // Both buttons are always shown on Android and cannot be disabled.
                    put("buttons", JSONArray().put(platformLabel).put(DiscordApplication.GET_SONATA_BUTTON_LABEL))
                    put(
                        "metadata",
                        JSONObject().apply {
                            put("button_urls", JSONArray().put(platformUrl).put(DiscordApplication.PROJECT_URL))
                        },
                    )
                }
                activities.put(activity)
            }

            val normalizedStatus = presenceStatus.takeIf { it in ALLOWED_STATUSES } ?: DEFAULT_PRESENCE_STATUS
            return JSONObject().apply {
                put("op", OP_PRESENCE_UPDATE)
                put(
                    "d",
                    JSONObject().apply {
                        put("since", 0)
                        put("activities", activities)
                        put("status", normalizedStatus)
                        put("afk", false)
                    },
                )
            }
        }
    }
}
