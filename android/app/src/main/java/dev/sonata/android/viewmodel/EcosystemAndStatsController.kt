/*
 * Domain controller owning Discord Rich Presence, Scrobbling, On-Device Listening Stats,
 * Sonata Connect remote mirroring, Android Auto media ID playback, Automix ONNX models,
 * and GitHub Releases APK updates (EcosystemStatsUiState + UpdateUiState).
 */
package dev.sonata.android.viewmodel

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.util.Log
import dev.sonata.android.ApkInstallLaunchResult
import dev.sonata.android.ApkUpdater
import dev.sonata.android.PlaybackClockState
import dev.sonata.android.connect.AndroidConnectHost
import dev.sonata.android.connect.ConnectBeacon
import dev.sonata.android.connect.ConnectCommand
import dev.sonata.android.connect.ConnectController
import dev.sonata.android.connect.ConnectPlaybackRouter
import dev.sonata.android.connect.ConnectStateSnapshot
import dev.sonata.android.connect.ConnectTrackSnapshot
import dev.sonata.android.connect.ConnectUiState
import dev.sonata.android.connect.SharedPrefsConnectSecretStore
import dev.sonata.android.connect.SonataConnectClient
import dev.sonata.android.ui.wear.isWatchDevice
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.discord.DiscordActivityType
import dev.sonata.android.discord.DiscordApplication
import dev.sonata.android.discord.DiscordPresenceConfig
import dev.sonata.android.discord.DiscordPresenceTrack
import dev.sonata.android.discord.DiscordRpcClient
import dev.sonata.android.discord.DiscordRpcStatus
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidModelAnalysisCounts
import uniffi.sonata_android.AndroidScrobbleConfig
import uniffi.sonata_android.AndroidSonataModelsStatus
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.util.UUID

internal class EcosystemAndStatsController(
    private val application: Application,
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    prefsDelegate: Lazy<android.content.SharedPreferences>,
    private val playbackActionsPort: PlaybackActionsPort,
    private val libraryActionsPort: LibraryActionsPort,
    private val navigationPort: NavigationUiPort,
    private val autoDataProviderProvider: () -> LiveAutoDataProvider,
    private val onHostCommand: (ConnectCommand) -> Unit = {},
) : ConnectTelemetryPort {
    private val prefs by prefsDelegate
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val mainDispatcher get() = env.mainDispatcher
    private val preferences get() = env.preferences
    private val playbackClock get() = playbackActionsPort.playbackClock
    private val playbackStateFlow get() = slices.playbackState
    private suspend fun personalStatsProvider(): PersonalStatsGateway? = env.engineAccess.requirePersonalStatsOrNull()
    private suspend fun automixProvider(): AutomixGateway? = env.engineAccess.requireAutomixOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun statusEmitter(message: String) = env.emitStatus(message)
    private fun likedTrackIdsProvider(): Set<String> = slices.libraryState.value.likedTrackIds
    private suspend fun fetchTracksForCollectionAction(id: String) =
        libraryActionsPort.fetchTracksForCollectionAction(id)
    private fun putAutoPlaylistTracks(id: String, tracks: List<AndroidTrack>) =
        libraryActionsPort.putAutoPlaylistTracks(id, tracks)
    private fun onPlayTrack(track: AndroidTrack, queue: List<AndroidTrack>) =
        playbackActionsPort.playTrack(track, queue)
    private fun onFetchLyrics(track: AndroidTrack) = playbackActionsPort.fetchLyricsInBackground(track)
    private fun onPauseLocalPlaybackForConnect() = playbackActionsPort.pauseLocalPlaybackForConnect()
    private fun onShowStatsScreen(visible: Boolean) = navigationPort.setShowStatsScreen(visible)
    private fun onShowConnectSheet(visible: Boolean) = navigationPort.setShowConnectSheet(visible)
    private fun onApplyRemoteMirroredState(
        isRemoteConnectActive: Boolean,
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        isPlaying: Boolean,
        streamBadge: String,
    ) = playbackActionsPort.applyRemoteMirroredState(isRemoteConnectActive, activeTrack, queue, queueIndex, isPlaying, streamBadge)
    private fun onApplyLocalRestoredState(
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        streamBadge: String,
    ) = playbackActionsPort.applyLocalRestoredState(activeTrack, queue, queueIndex, streamBadge)
    private fun localControllerPositionProvider(): Long? =
        runCatching { playbackActionsPort.mediaController()?.currentPosition?.coerceAtLeast(0L) }.getOrNull()
    private fun localControllerDurationProvider(): Long? =
        runCatching { playbackActionsPort.mediaController()?.duration?.coerceAtLeast(0L) }.getOrNull()
    private fun onStageCrossfadeNextIfEligible() = playbackActionsPort.stageCrossfadeNextIfEligible()

    private val _ecosystemState = MutableStateFlow(EcosystemStatsUiState())
    val ecosystemState: StateFlow<EcosystemStatsUiState> = _ecosystemState.asStateFlow()

    private val _updateState = MutableStateFlow(UpdateUiState())
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    override fun autoDataProvider(): LiveAutoDataProvider = autoDataProviderProvider()
    override fun isRemotePlaying(): Boolean = connectController.state.value.remoteState?.isPlaying == true
    override fun remotePeerName(): String = connectController.state.value.activePeer?.deviceName.orEmpty()
    override suspend fun transferQueue(tracks: List<AndroidTrack>, startIndex: Int) {
        connectController.transferQueue(
            tracks = tracks,
            startIndex = startIndex,
            positionMs = 0L,
            playWhenReady = true,
        )
    }
    override suspend fun remoteNext() { connectPlaybackRouter.nextTrack {} }
    override suspend fun remotePrev() { connectPlaybackRouter.prevTrack {} }
    override suspend fun remoteTogglePlayPause(currentPlaying: Boolean) {
        connectPlaybackRouter.togglePlayPause(currentPlaying) {}
    }
    override suspend fun remoteSeekTo(positionMs: Long) { connectPlaybackRouter.seekTo(positionMs) {} }
    override suspend fun remotePause() { connectPlaybackRouter.pause() }

    private val connectDeviceId: String by lazy {
        prefs.getString("connect_device_id", null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { id ->
                prefs.edit().putString("connect_device_id", id).apply()
            }
    }

    private val connectSecretStore: SharedPrefsConnectSecretStore by lazy {
        SharedPrefsConnectSecretStore(application)
    }

    internal val connectController: ConnectController by lazy {
        ConnectController(
            client = SonataConnectClient(localDeviceIdProvider = { connectDeviceId }),
            secretStore = connectSecretStore,
            scope = scope,
            deviceNameProvider = { preferences.state.value.connectDeviceName },
            localDeviceIdProvider = { connectDeviceId },
            autoConnectCompanion = isWatchDevice(application),
            canAutoConnectCompanion = { !playbackStateFlow.value.isPlaying },
            onCompanionAutoConnected = {
                scope.launch(mainDispatcher) { onPauseLocalPlaybackForConnect() }
            },
        )
    }

    internal val connectHost: AndroidConnectHost by lazy {
        AndroidConnectHost(
            scope = scope,
            deviceIdProvider = { connectDeviceId },
            deviceNameProvider = { preferences.state.value.connectDeviceName },
            platform = if (isWatchDevice(application)) "wear" else "android",
            appVersionProvider = { _updateState.value.installedVersionName.ifBlank { "1.0.0" } },
            secretStore = connectSecretStore,
            stateSnapshotProvider = ::buildLocalConnectStateSnapshot,
            onCommand = { cmd ->
                scope.launch(mainDispatcher) { onHostCommand(cmd) }
            },
            ioDispatcher = ioDispatcher,
        )
    }

    internal val connectPlaybackRouter: ConnectPlaybackRouter by lazy {
        ConnectPlaybackRouter(connectController)
    }

    val connectState: StateFlow<ConnectUiState> get() = connectController.state

    internal val discordRpcClient = DiscordRpcClient(
        tokenRefresher = { refreshDiscordOAuthToken() },
        fallbackArtworkResolver = { track ->
            val raw = track.artworkUrl?.trim().orEmpty()
            val syntheticOrRaw = if (raw.isNotEmpty()) {
                raw
            } else {
                SonataThumbnailInterceptor.effectiveCoverUrl(
                    AndroidTrack(
                        id = track.id,
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        durationSecs = (track.durationMs / 1000L).takeIf { it > 0L }?.toULong(),
                        thumbnailUrl = null,
                        liked = false,
                    ),
                ).orEmpty()
            }
            if (syntheticOrRaw.isEmpty()) null else SonataThumbnailInterceptor.preferredArtwork(syntheticOrRaw)
        },
    )
    internal val discordSeekSignal = MutableStateFlow(0L)
    val discordStatus: StateFlow<DiscordRpcStatus> = discordRpcClient.status
    val discordConnected: StateFlow<Boolean> = preferences.discordToken
        .map { !it.isNullOrBlank() }
        .stateIn(scope, SharingStarted.Eagerly, !preferences.discordToken.value.isNullOrBlank())

    internal data class SavedLocalPlaybackState(
        val activeTrack: AndroidTrack?,
        val queue: List<AndroidTrack>,
        val queueIndex: Int,
        val streamBadge: String,
        val positionMs: Long,
        val durationMs: Long,
    )

    internal var savedLocalPlaybackForConnect: SavedLocalPlaybackState? = null
    internal var pendingRemoteTransferTrackId: String? = null
    internal var pendingRemoteTransferUntilMs: Long = 0L
    internal var pendingRemoteQueueIds: List<String>? = null
    internal var pendingRemoteQueueUntilMs: Long = 0L
    internal var lastMirroredConnectTrackId: String? = null

    internal var statsLoadJob: Job? = null
    private var automixModelsJob: Job? = null
    private var isStatsScreenOpen: Boolean = false
    private var networkCallbackRegistered: Boolean = false
    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            discordRpcClient.onNetworkAvailable()
        }
    }
    internal var updateDownloadJob: Job? = null
    internal var dismissedUpdateVersion: String? = null

    override fun isRemoteConnectActive(): Boolean = connectPlaybackRouter.isRemoteActive

    fun ensureConnectDeviceIdInitialized() {
        connectDeviceId
    }

    fun getLocalConnectDeviceId(): String = connectDeviceId

    fun hasSavedCompanion(): Boolean = connectController.hasCompanionDevice()

    fun ensureConnectHostPort(): Int {
        if (!preferences.state.value.connectEnabled) {
            preferences.setConnectEnabled(true)
        }
        connectController.setEnabled(true)
        return connectHost.start()
    }

    fun applyConnectEnabledRuntime(enabled: Boolean) {
        connectController.setEnabled(enabled)
        if (enabled) {
            connectHost.start()
        } else {
            connectHost.stop()
        }
    }

    fun registerCompanionPeer(
        peerDeviceId: String,
        peerDeviceName: String,
        sharedSecret: String,
        peerHostAddress: String? = null,
        peerConnectPort: Int = 0,
        autoConnectNow: Boolean = false,
    ) {
        val cleanId = peerDeviceId.trim()
        val cleanSecret = sharedSecret.trim()
        if (cleanId.isEmpty() || cleanSecret.isEmpty()) return
        val cleanName = peerDeviceName.trim().ifEmpty { SonataConnectClient.DEFAULT_DEVICE_NAME }
        connectController.registerTrustedPeer(
            deviceId = cleanId,
            deviceName = cleanName,
            sharedSecret = cleanSecret,
            markAsCompanion = true,
        )
        if (!preferences.state.value.connectEnabled) {
            preferences.setConnectEnabled(true)
        }
        applyConnectEnabledRuntime(true)
        val cleanHost = peerHostAddress?.trim().orEmpty()
        if (autoConnectNow && cleanHost.isNotEmpty() && peerConnectPort > 0) {
            val beacon = ConnectBeacon(
                deviceId = cleanId,
                deviceName = cleanName,
                platform = "android",
                httpPort = peerConnectPort,
                hostAddress = cleanHost,
                protocolVersion = 1,
            )
            connectPairedDevice(beacon)
        }
    }

    private fun buildLocalConnectStateSnapshot(): ConnectStateSnapshot {
        val state = playbackStateFlow.value
        val activeTrack = state.activeTrack?.let { t ->
            ConnectTrackSnapshot(
                id = t.id,
                title = t.title,
                artist = t.artist,
                album = t.album,
                durationSecs = t.durationSecs?.toLong() ?: (playbackClock.durationMs / 1000L),
                thumbnailUrl = t.thumbnailUrl,
            )
        }
        val queue = state.queue.map { t ->
            ConnectTrackSnapshot(
                id = t.id,
                title = t.title,
                artist = t.artist,
                album = t.album,
                durationSecs = t.durationSecs?.toLong() ?: 0L,
                thumbnailUrl = t.thumbnailUrl,
            )
        }
        val volume = runCatching {
            val am = application.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
            val cur = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            if (max > 0) (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f) else 1f
        }.getOrDefault(1f)
        val posMs = playbackClock.positionMs.coerceAtLeast(0L)
        val durMs = playbackClock.durationMs.takeIf { it > 0L }
            ?: ((state.activeTrack?.durationSecs?.toLong() ?: 0L) * 1000L)
        return ConnectStateSnapshot(
            deviceId = connectDeviceId,
            deviceName = preferences.state.value.connectDeviceName.ifBlank { SonataConnectClient.DEFAULT_DEVICE_NAME },
            isPlaying = state.isPlaying && !state.isRemoteConnectActive,
            positionMs = posMs,
            durationMs = durMs,
            volume = volume,
            activeTrack = activeTrack,
            queue = queue,
            queueIndex = state.queueIndex.coerceAtLeast(0),
            timestampMs = System.currentTimeMillis(),
        )
    }

    fun applyInitialVisualAndStats(
        supports120Hz: Boolean,
        fpsLimit: Int,
        liquidGlassEnabled: Boolean,
        installedVersionName: String,
        scrobbleConfig: AndroidScrobbleConfig? = null,
        statsSummary: AndroidStatsSummary? = null,
    ) {
        _ecosystemState.update { cur ->
            cur.copy(
                supports120Hz = supports120Hz,
                fpsLimit = fpsLimit,
                liquidGlassEnabled = liquidGlassEnabled,
                scrobbleConfig = scrobbleConfig ?: cur.scrobbleConfig,
                statsSummary = statsSummary ?: cur.statsSummary,
            )
        }
        _updateState.update { it.copy(installedVersionName = installedVersionName) }
    }

    fun syncPreferenceVisualFlags(liquidGlassEnabled: Boolean, fpsLimit: Int) {
        _ecosystemState.update { cur ->
            if (cur.liquidGlassEnabled == liquidGlassEnabled && cur.fpsLimit == fpsLimit) cur
            else cur.copy(liquidGlassEnabled = liquidGlassEnabled, fpsLimit = fpsLimit)
        }
    }

    fun startObservers() {
        registerDiscordNetworkCallback()
        observeDiscordPresence()
        observeConnectRemoteState()
    }

    private fun registerDiscordNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterDiscordNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return
        runCatching { cm.unregisterNetworkCallback(networkCallback) }
    }

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observeDiscordPresence() {
        scope.launch {
            val playbackFlow = playbackStateFlow
                .map { Triple(it.activeTrack, it.isPlaying, it.isBuffering) }
                .distinctUntilChanged()
            val discordPrefsFlow = preferences.state
                .map { s ->
                    DiscordPrefsSlice(
                        enabled = s.discordRpcEnabled,
                        appId = s.discordAppId,
                        activityType = s.discordActivityType,
                        showTimestamps = s.discordShowTimestamps,
                        showArtwork = s.discordShowArtwork,
                        showButtons = s.discordShowButtons,
                        playbackSpeed = s.playbackSpeed,
                    )
                }
                .distinctUntilChanged()
            combine(
                preferences.discordToken,
                preferences.discordIsOAuth,
                discordPrefsFlow,
                playbackFlow,
                discordSeekSignal,
            ) { token, isOAuth, dp, (track, isPlaying, isBuffering), _ ->
                val config = DiscordPresenceConfig(
                    enabled = dp.enabled,
                    appId = dp.appId.ifBlank { DiscordApplication.DEFAULT_APP_ID },
                    activityType = dp.activityType,
                    showTimestamps = dp.showTimestamps,
                    showArtwork = dp.showArtwork,
                    showButtons = dp.showButtons,
                )
                val presenceTrack = track?.let { active ->
                    val durationMs = playbackClock.durationMs.takeIf { it > 0L }
                        ?: ((active.durationSecs?.toLong() ?: 0L) * 1000L)
                    val (platformLabel, platformUrl) = DiscordApplication.resolvePlatformButton(
                        trackId = active.id,
                        title = active.title,
                        artist = active.artist,
                    )
                    DiscordPresenceTrack(
                        id = active.id,
                        title = active.title,
                        artist = active.artist,
                        album = active.album,
                        durationMs = durationMs,
                        artworkUrl = active.thumbnailUrl?.takeIf { it.isNotBlank() }
                            ?: SonataThumbnailInterceptor.effectiveCoverUrl(active),
                        isPlaying = isPlaying && !isBuffering,
                        positionMs = playbackClock.positionMs,
                        playbackSpeed = dp.playbackSpeed,
                        platformName = platformLabel,
                        platformUrl = platformUrl,
                    )
                }
                Triple(token to isOAuth, config, presenceTrack)
            }
                .debounce(800L)
                .collect { (authPair, config, presenceTrack) ->
                    discordRpcClient.updateAuthAndConfig(authPair.first, config, isOAuth = authPair.second)
                    discordRpcClient.updatePresence(presenceTrack)
                }
        }
    }

    private data class DiscordPrefsSlice(
        val enabled: Boolean,
        val appId: String,
        val activityType: DiscordActivityType,
        val showTimestamps: Boolean,
        val showArtwork: Boolean,
        val showButtons: Boolean,
        val playbackSpeed: Float,
    )

    override fun notifyDiscordSeek() {
        discordSeekSignal.value += 1L
    }

    fun startDiscordOAuth(context: android.content.Context) {
        val launched = dev.sonata.android.discord.DiscordOAuth.launchAuthorization(context)
        if (!launched) {
            statusEmitter(stringsProvider().discordStatusAuthFailed)
        }
    }

    fun handleDiscordOAuthCallback(uri: android.net.Uri?) {
        if (!dev.sonata.android.discord.DiscordOAuth.isCallbackUri(uri)) return
        val callbackUri = uri ?: return
        val session = dev.sonata.android.discord.DiscordOAuth.consumePendingSession(application) ?: run {
            android.util.Log.w("SonataDiscordRpc", "Discord OAuth2 callback ignored: no pending session")
            return
        }
        val state = callbackUri.getQueryParameter("state")
        if (state != session.state) {
            android.util.Log.w("SonataDiscordRpc", "Discord OAuth2 callback rejected: state mismatch")
            return
        }
        val error = callbackUri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            android.util.Log.w("SonataDiscordRpc", "Discord OAuth2 denied: error=$error")
            statusEmitter(stringsProvider().discordStatusAuthFailed)
            return
        }
        val code = callbackUri.getQueryParameter("code")
        if (code.isNullOrBlank()) {
            android.util.Log.w("SonataDiscordRpc", "Discord OAuth2 callback missing code")
            statusEmitter(stringsProvider().discordStatusAuthFailed)
            return
        }
        scope.launch(ioDispatcher) {
            val result = dev.sonata.android.discord.DiscordOAuth.exchangeCode(
                httpClient = discordOAuthHttpClient,
                code = code,
                codeVerifier = session.pkceVerifier,
                redirectUri = session.redirectUri,
            )
            result.onSuccess { tokenSet ->
                preferences.saveDiscordOAuthSession(
                    accessToken = tokenSet.accessToken,
                    refreshToken = tokenSet.refreshToken,
                    expiresInSec = tokenSet.expiresInSec,
                )
                if (!preferences.state.value.discordRpcEnabled) {
                    preferences.update { it.copy(discordRpcEnabled = true) }
                }
            }.onFailure { err ->
                android.util.Log.w("SonataDiscordRpc", "Discord OAuth2 exchange error: ${err.message}")
                statusEmitter(stringsProvider().discordStatusAuthFailed)
            }
        }
    }

    private suspend fun refreshDiscordOAuthToken(): String? = withContext(ioDispatcher) {
        val refresh = preferences.getDiscordRefreshToken() ?: return@withContext null
        val res = dev.sonata.android.discord.DiscordOAuth.refreshAccessToken(
            httpClient = discordOAuthHttpClient,
            refreshToken = refresh,
        )
        res.getOrNull()?.let { tokenSet ->
            preferences.saveDiscordOAuthSession(
                accessToken = tokenSet.accessToken,
                refreshToken = tokenSet.refreshToken.ifBlank { refresh },
                expiresInSec = tokenSet.expiresInSec,
            )
            tokenSet.accessToken
        }
    }

    private val discordOAuthHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    fun saveDiscordToken(token: String) {
        val cleaned = token.trim()
        if (cleaned.isEmpty()) return
        android.util.Log.i(
            "SonataDiscordRpc",
            "saveDiscordToken fp=${DiscordApplication.tokenFingerprint(cleaned)} len=${cleaned.length}",
        )
        preferences.setDiscordToken(cleaned)
        if (!preferences.state.value.discordRpcEnabled) {
            preferences.update { it.copy(discordRpcEnabled = true) }
        }
    }

    fun signOutDiscord() {
        preferences.clearDiscordToken()
        runCatching { dev.sonata.android.discord.DiscordOAuth.clearPending(application) }
        runCatching { dev.sonata.android.discord.clearDiscordWebViewSession() }
        discordRpcClient.updateAuthAndConfig(
            newToken = null,
            newConfig = DiscordPresenceConfig(enabled = false, appId = preferences.state.value.discordAppId),
            isOAuth = false,
        )
    }

    fun reconnectDiscord() {
        discordRpcClient.reconnect()
    }

    override fun playAutoMediaId(mediaId: String) {
        if (mediaId.isBlank()) return
        val resolved = autoDataProviderProvider().resolvePlaybackTarget(mediaId)
        if (resolved != null) {
            onPlayTrack(resolved.first, resolved.second)
            return
        }
        if (mediaId.startsWith(SonataAutoBrowser.PLAYLIST_PREFIX)) {
            val playlistId = mediaId.removePrefix(SonataAutoBrowser.PLAYLIST_PREFIX)
            scope.launch(ioDispatcher) {
                val tracks = fetchTracksForCollectionAction(playlistId)
                if (tracks.isNotEmpty()) {
                    putAutoPlaylistTracks(playlistId, tracks)
                    withContext(mainDispatcher) {
                        onPlayTrack(tracks.first(), tracks)
                    }
                }
            }
            return
        }
        val active = playbackStateFlow.value.activeTrack
        if (active != null && active.id == mediaId) {
            onPlayTrack(active, playbackStateFlow.value.queue)
        }
    }

    fun checkForUpdates(autoPopup: Boolean = true, isManual: Boolean = true) {
        if (_updateState.value.checkingUpdates) return
        if (isManual) dismissedUpdateVersion = null
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                if (isManual) {
                    _updateState.update { it.copy(checkingUpdates = false, updateError = engineUnavailableMessage()) }
                }
                return@launch
            }
            val installedVersion = runCatching {
                application.packageManager.getPackageInfo(application.packageName, 0).versionName.orEmpty()
            }.getOrDefault("").ifBlank { _updateState.value.installedVersionName }
            _updateState.update {
                it.copy(checkingUpdates = true, installedVersionName = installedVersion, updateError = null)
            }
            runSuspendCatching { engine.checkForUpdatesForVersion(installedVersion) }
                .onSuccess { info ->
                    val shouldShowPopup = autoPopup &&
                        info.updateAvailable &&
                        (isManual || dismissedUpdateVersion != info.latestVersion)
                    _updateState.update {
                        it.copy(
                            updateInfo = info,
                            checkingUpdates = false,
                            showUpdateDialog = it.showUpdateDialog || shouldShowPopup,
                        )
                    }
                }
                .onFailure { err ->
                    _updateState.update {
                        it.copy(
                            checkingUpdates = false,
                            updateError = if (isManual) err.message ?: stringsProvider().updateCheckFailed else it.updateError,
                        )
                    }
                }
        }
    }

    fun openUpdateDialog() {
        _updateState.update { it.copy(showUpdateDialog = true, updateError = null) }
    }

    fun dismissUpdateDialog() {
        val latest = _updateState.value.updateInfo?.latestVersion
        if (!latest.isNullOrBlank()) dismissedUpdateVersion = latest
        _updateState.update { it.copy(showUpdateDialog = false) }
    }

    fun cancelUpdateDownload() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        _updateState.update {
            it.copy(
                updateDownloading = false,
                updateDownloadProgress = null,
                updateDownloadDetail = "",
                updateError = null,
            )
        }
    }

    fun downloadAndInstallUpdate() {
        val state = _updateState.value
        if (state.updateDownloading) return
        val s = stringsProvider()
        val existingPath = state.downloadedUpdateApkPath
        val info = state.updateInfo

        updateDownloadJob?.cancel()
        updateDownloadJob = scope.launch(ioDispatcher) {
            try {
                if (!existingPath.isNullOrBlank()) {
                    val existingFile = File(existingPath)
                    when (ApkUpdater.verifyAndLaunchInstall(application, existingFile)) {
                        ApkInstallLaunchResult.LAUNCHED -> {
                            _updateState.update { it.copy(updateDownloadDetail = s.updateOpeningInstaller, updateError = null) }
                            return@launch
                        }
                        ApkInstallLaunchResult.PERMISSION_REQUIRED -> {
                            _updateState.update { it.copy(updateDownloadDetail = s.updatePermissionRequired, updateError = null) }
                            return@launch
                        }
                        ApkInstallLaunchResult.FILE_MISSING -> {
                            _updateState.update { it.copy(downloadedUpdateApkPath = null) }
                        }
                        ApkInstallLaunchResult.SIGNATURE_MISMATCH -> {
                            _updateState.update {
                                it.copy(downloadedUpdateApkPath = null, updateError = s.updateSignatureMismatch)
                            }
                            return@launch
                        }
                    }
                }
                val releaseInfo = info ?: return@launch
                val apkUrl = releaseInfo.apkDownloadUrl?.takeIf { it.isNotBlank() }
                if (apkUrl == null) {
                    _updateState.update { it.copy(updateError = s.updateNoApkAsset) }
                    return@launch
                }
                _updateState.update {
                    it.copy(
                        showUpdateDialog = true,
                        updateDownloading = true,
                        updateDownloadProgress = null,
                        updateDownloadDetail = s.updateStartingDownload,
                        updateError = null,
                    )
                }
                val apkFile = ApkUpdater.downloadApk(
                    context = application,
                    urlString = apkUrl,
                    versionLabel = releaseInfo.latestVersion,
                ) { fraction, downloaded, total ->
                    val detail = if (total > 0L) {
                        "${ApkUpdater.formatBytes(downloaded)} / ${ApkUpdater.formatBytes(total)}"
                    } else {
                        ApkUpdater.formatBytes(downloaded)
                    }
                    _updateState.update {
                        it.copy(updateDownloadProgress = fraction, updateDownloadDetail = detail)
                    }
                }
                val launchResult = ApkUpdater.verifyAndLaunchInstall(application, apkFile)
                val curStrings = stringsProvider()
                val detailMsg = when (launchResult) {
                    ApkInstallLaunchResult.LAUNCHED -> curStrings.updateInstallingVersion(releaseInfo.latestVersion)
                    ApkInstallLaunchResult.PERMISSION_REQUIRED -> curStrings.updatePermissionRequired
                    ApkInstallLaunchResult.FILE_MISSING -> curStrings.updateApkMissingRetry
                    ApkInstallLaunchResult.SIGNATURE_MISMATCH -> curStrings.updateSignatureMismatch
                }
                val launchError = if (launchResult == ApkInstallLaunchResult.SIGNATURE_MISMATCH) detailMsg else null
                _updateState.update {
                    it.copy(
                        updateDownloading = false,
                        updateDownloadProgress = if (launchError == null) 1f else null,
                        updateDownloadDetail = if (launchError == null) detailMsg else "",
                        updateError = launchError,
                        downloadedUpdateApkPath = if (launchError == null) apkFile.absolutePath else null,
                    )
                }
                statusEmitter(detailMsg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Throwable) {
                Log.e("SonataUpdater", "APK download/install failed", err)
                _updateState.update {
                    it.copy(
                        updateDownloading = false,
                        updateDownloadProgress = null,
                        updateDownloadDetail = "",
                        updateError = err.message ?: stringsProvider().downloadFailedShort,
                    )
                }
            }
        }
    }

    fun openStatsScreen() {
        isStatsScreenOpen = true
        onShowStatsScreen(true)
        refreshListeningStats()
    }

    fun dismissStatsScreen() {
        isStatsScreenOpen = false
        onShowStatsScreen(false)
    }

    fun selectStatsWindow(window: AndroidStatsWindow) {
        _ecosystemState.update { it.copy(statsWindow = window) }
        refreshListeningStats(window)
    }

    fun refreshListeningStats(window: AndroidStatsWindow = _ecosystemState.value.statsWindow) {
        statsLoadJob?.cancel()
        statsLoadJob = scope.launch(ioDispatcher) {
            _ecosystemState.update { it.copy(statsLoading = true) }
            val engine = personalStatsProvider() ?: run {
                _ecosystemState.update { it.copy(statsLoading = false) }
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            runSuspendCatching { engine.queryListeningStats(window) }
                .onSuccess { summary ->
                    _ecosystemState.update {
                        if (it.statsWindow == window) it.copy(statsSummary = summary, statsLoading = false)
                        else it.copy(statsLoading = false)
                    }
                }
                .onFailure {
                    _ecosystemState.update { it.copy(statsLoading = false) }
                }
        }
    }

    fun saveScrobbleConfig(config: AndroidScrobbleConfig) {
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            runSuspendCatching { engine.saveScrobbleConfig(config) }
                .onSuccess { saved ->
                    preferences.setLastFmEnabled(saved.lastfm.enabled)
                    preferences.setListenBrainzEnabled(saved.listenbrainz.enabled)
                    _ecosystemState.update { it.copy(scrobbleConfig = saved) }
                }
                .onFailure { err ->
                    Log.w("SonataScrobble", "Failed saving scrobble config: ${err.message}")
                }
        }
    }

    override fun dispatchScrobbleNowPlaying(track: AndroidTrack) {
        val cfg = _ecosystemState.value.scrobbleConfig
        if (!cfg.lastfm.enabled && !cfg.listenbrainz.enabled) return
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: return@launch
            runSuspendCatching { engine.scrobbleNowPlaying(track) }
                .onFailure { err -> Log.w("SonataScrobble", "Now playing scrobble failed: ${err.message}") }
        }
    }

    override fun dispatchScrobbleSubmit(track: AndroidTrack, timestampUnix: ULong) {
        val cfg = _ecosystemState.value.scrobbleConfig
        if (!cfg.lastfm.enabled && !cfg.listenbrainz.enabled) return
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: return@launch
            runSuspendCatching { engine.scrobbleSubmit(track, timestampUnix) }
                .onFailure { err -> Log.w("SonataScrobble", "Scrobble submit failed: ${err.message}") }
        }
    }

    override fun dispatchRecordListeningStat(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
    ) {
        dispatchRecordPlayOutcome(
            track = track,
            sourceTag = sourceTag,
            playedSecs = playedSecs,
            playedAtUnix = playedAtUnix,
            manualSelect = false,
        )
    }

    fun dispatchRecordPlayOutcome(
        track: AndroidTrack,
        sourceTag: String,
        playedSecs: ULong,
        playedAtUnix: ULong?,
        manualSelect: Boolean,
    ) {
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: return@launch
            val localHour = java.util.Calendar.getInstance()
                .get(java.util.Calendar.HOUR_OF_DAY)
                .coerceIn(0, 23)
                .toUByte()
            runSuspendCatching {
                engine.recordPlayOutcome(
                    track = track,
                    sourceTag = sourceTag,
                    playedSecs = playedSecs,
                    localHour = localHour,
                    manualSelect = manualSelect,
                    playedAtUnix = playedAtUnix,
                )
            }.onSuccess {
                if (isStatsScreenOpen) {
                    runSuspendCatching { engine.queryListeningStats(_ecosystemState.value.statsWindow) }
                        .onSuccess { summary -> _ecosystemState.update { it.copy(statsSummary = summary) } }
                }
            }.onFailure { err ->
                Log.w("SonataStats", "Recording listening stat failed: ${err.message}")
            }
        }
    }

    fun checkpointStatsDb() {
        scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: return@launch
            runSuspendCatching { engine.checkpointStatsDb() }
        }
    }

    fun refreshSonataModelsStatus() {
        automixModelsJob?.cancel()
        automixModelsJob = scope.launch(ioDispatcher) {
            val engine = automixProvider() ?: return@launch
            val status = runSuspendCatching { engine.sonataModelsStatus(verifyHashes = false) }.getOrNull()
            val counts = runSuspendCatching { engine.getModelAnalysisCounts() }.getOrNull()
            if (status != null || counts != null) {
                _ecosystemState.update { cur ->
                    cur.copy(
                        sonataModelsStatus = status ?: cur.sonataModelsStatus,
                        modelAnalysisCounts = counts ?: cur.modelAnalysisCounts,
                    )
                }
            }
        }
    }

    private fun observeConnectRemoteState() {
        scope.launch {
            var wasRemoteConnected = false
            connectController.state.collect { connectState ->
                val peer = connectState.activePeer
                if (peer != null) {
                    if (!wasRemoteConnected) {
                        wasRemoteConnected = true
                        val current = playbackStateFlow.value
                        savedLocalPlaybackForConnect = SavedLocalPlaybackState(
                            activeTrack = current.activeTrack,
                            queue = current.queue,
                            queueIndex = current.queueIndex,
                            streamBadge = current.streamBadge,
                            positionMs = playbackClock.positionMs.coerceAtLeast(0L),
                            durationMs = playbackClock.durationMs.coerceAtLeast(0L),
                        )
                        onPauseLocalPlaybackForConnect()
                        onApplyRemoteMirroredState(
                            true,
                            current.activeTrack,
                            current.queue,
                            current.queueIndex,
                            current.isPlaying,
                            current.streamBadge,
                        )
                    }
                    connectState.remoteState?.let { remote ->
                        mirrorRemoteConnectSnapshot(peer, remote)
                    }
                } else if (wasRemoteConnected) {
                    wasRemoteConnected = false
                    pendingRemoteTransferTrackId = null
                    pendingRemoteTransferUntilMs = 0L
                    pendingRemoteQueueIds = null
                    pendingRemoteQueueUntilMs = 0L
                    lastMirroredConnectTrackId = null
                    val saved = savedLocalPlaybackForConnect
                    savedLocalPlaybackForConnect = null
                    if (saved != null) {
                        onApplyLocalRestoredState(
                            saved.activeTrack,
                            saved.queue,
                            saved.queueIndex,
                            saved.streamBadge,
                        )
                        val localPos = localControllerPositionProvider() ?: saved.positionMs
                        val localDur = localControllerDurationProvider()?.takeIf { it > 0L } ?: saved.durationMs
                        playbackClock.sync(positionMs = localPos, durationMs = localDur)
                        saved.activeTrack?.let { onFetchLyrics(it) }
                    } else {
                        val cur = playbackStateFlow.value
                        onApplyLocalRestoredState(cur.activeTrack, cur.queue, cur.queueIndex, cur.streamBadge)
                    }
                }
            }
        }
    }

    private fun mirrorRemoteConnectSnapshot(
        peer: ConnectBeacon,
        remote: ConnectStateSnapshot,
    ) {
        val nowMs = System.currentTimeMillis()
        val pendingId = pendingRemoteTransferTrackId
        val remoteTrackSnap = remote.activeTrack
        if (pendingId != null && nowMs < pendingRemoteTransferUntilMs) {
            if (remoteTrackSnap?.id == pendingId) {
                pendingRemoteTransferTrackId = null
                pendingRemoteTransferUntilMs = 0L
            } else {
                return
            }
        } else if (pendingId != null) {
            pendingRemoteTransferTrackId = null
            pendingRemoteTransferUntilMs = 0L
        }

        val currentUi = playbackStateFlow.value
        val likedIds = likedTrackIdsProvider()
        val pendingQueueIds = pendingRemoteQueueIds
        val keepLocalPendingQueue = if (pendingQueueIds != null && nowMs < pendingRemoteQueueUntilMs) {
            if (remote.queue.map { it.id } == pendingQueueIds) {
                pendingRemoteQueueIds = null
                pendingRemoteQueueUntilMs = 0L
                false
            } else {
                true
            }
        } else {
            if (pendingQueueIds != null) {
                pendingRemoteQueueIds = null
                pendingRemoteQueueUntilMs = 0L
            }
            false
        }
        if (remoteTrackSnap != null) {
            val existingMatch = currentUi.queue.firstOrNull { it.id == remoteTrackSnap.id }
                ?: currentUi.activeTrack?.takeIf { it.id == remoteTrackSnap.id }
            val remoteTrack = remoteTrackSnap.toAndroidTrack(likedIds, existingMatch)
            val mappedQueue = if (keepLocalPendingQueue && currentUi.queue.isNotEmpty()) {
                currentUi.queue
            } else if (remote.queue.isNotEmpty()) {
                remote.queue.map { snap ->
                    val match = currentUi.queue.firstOrNull { it.id == snap.id }
                    snap.toAndroidTrack(likedIds, match)
                }
            } else if (currentUi.queue.any { it.id == remoteTrack.id }) {
                currentUi.queue
            } else {
                listOf(remoteTrack)
            }
            val resolvedIndex = if (keepLocalPendingQueue && currentUi.queue.isNotEmpty()) {
                currentUi.queueIndex.coerceIn(0, (mappedQueue.size - 1).coerceAtLeast(0))
            } else if (remote.queue.isNotEmpty()) {
                remote.queueIndex.coerceIn(0, (mappedQueue.size - 1).coerceAtLeast(0))
            } else {
                mappedQueue.indexOfFirst { it.id == remoteTrack.id }.coerceAtLeast(0)
            }
            val trackChanged = lastMirroredConnectTrackId != remoteTrack.id
            lastMirroredConnectTrackId = remoteTrack.id
            val durationMs = remote.durationMs.takeIf { it > 0L }
                ?: ((remoteTrack.durationSecs?.toLong() ?: 0L) * 1000L)
            if (trackChanged) {
                playbackClock.resetForTrack(durationMs)
                playbackClock.onSeek(remote.positionMs.coerceAtLeast(0L))
                onFetchLyrics(remoteTrack)
            } else {
                playbackClock.sync(positionMs = remote.positionMs.coerceAtLeast(0L), durationMs = durationMs)
            }
            onApplyRemoteMirroredState(
                true,
                remoteTrack,
                mappedQueue,
                resolvedIndex,
                remote.isPlaying,
                peer.deviceName,
            )
        } else {
            onApplyRemoteMirroredState(
                true,
                currentUi.activeTrack,
                currentUi.queue,
                currentUi.queueIndex,
                false,
                peer.deviceName,
            )
        }
    }

    private fun ConnectTrackSnapshot.toAndroidTrack(
        likedIds: Set<String>,
        existing: AndroidTrack?,
    ): AndroidTrack = AndroidTrack(
        id = id,
        title = title.ifBlank { existing?.title.orEmpty() },
        artist = artist.ifBlank { existing?.artist.orEmpty() },
        album = album.ifBlank { existing?.album.orEmpty() },
        durationSecs = durationSecs.takeIf { it > 0L }?.toULong() ?: existing?.durationSecs,
        thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() } ?: existing?.thumbnailUrl,
        liked = id in likedIds || existing?.liked == true,
        albumId = existing?.albumId,
        isExplicit = existing?.isExplicit ?: false,
    )

    fun openConnectSheet() {
        onShowConnectSheet(true)
        if (preferences.state.value.connectEnabled) {
            connectController.ensureDiscoveryRunning()
        }
    }

    fun dismissConnectSheet() {
        onShowConnectSheet(false)
    }

    fun setConnectEnabled(enabled: Boolean) {
        preferences.setConnectEnabled(enabled)
        applyConnectEnabledRuntime(enabled)
    }

    fun setConnectDeviceName(name: String) {
        preferences.setConnectDeviceName(name)
        connectController.updateDeviceName(preferences.state.value.connectDeviceName)
    }

    fun refreshConnectDiscovery() {
        if (!preferences.state.value.connectEnabled) {
            preferences.setConnectEnabled(true)
        }
        connectHost.start()
        connectController.refreshDiscovery()
    }

    fun requestPairConnectDevice(beacon: ConnectBeacon) = connectController.startInteractivePairing(beacon)
    fun cancelConnectPairing() = connectController.cancelPairing()
    fun clearConnectError() = connectController.clearPairingError()

    fun pairConnectDevice(beacon: ConnectBeacon, pin: String) {
        scope.launch(ioDispatcher) {
            if (connectController.pairAndConnect(beacon, pin)) {
                withContext(mainDispatcher) { onPauseLocalPlaybackForConnect() }
            }
        }
    }

    fun connectPairedDevice(beacon: ConnectBeacon) {
        scope.launch(ioDispatcher) {
            connectPlaybackRouter.connectToDevice(beacon) {
                scope.launch(mainDispatcher) { onPauseLocalPlaybackForConnect() }
            }
        }
    }

    fun disconnectConnectDevice() = connectPlaybackRouter.disconnectToLocal()
    fun forgetConnectDevice(deviceId: String) = connectController.forgetDevice(deviceId)

    fun sendConnectCommand(command: ConnectCommand) {
        scope.launch(ioDispatcher) { connectController.sendCommand(command) }
    }

    fun setConnectRemoteVolume(volume: Float) {
        scope.launch(ioDispatcher) { connectPlaybackRouter.setVolume(volume) }
    }

    override fun syncRemoteQueueIfConnected(
        updatedQueue: List<AndroidTrack>,
        queueIndex: Int,
        playWhenReady: Boolean,
    ) {
        if (!isRemoteConnectActive() || updatedQueue.isEmpty()) return
        val clampedIndex = queueIndex.coerceIn(0, updatedQueue.lastIndex)
        val posMs = playbackClock.positionMs.coerceAtLeast(0L)
        pendingRemoteQueueIds = updatedQueue.map { it.id }
        pendingRemoteQueueUntilMs = System.currentTimeMillis() + 3_500L
        scope.launch(ioDispatcher) {
            connectPlaybackRouter.syncUpdatedQueue(
                tracks = updatedQueue,
                currentIndex = clampedIndex,
                positionMs = posMs,
                playWhenReady = playWhenReady,
            )
        }
    }

    fun transferQueueToConnectDevice() {
        val state = playbackStateFlow.value
        val queue = state.queue
        if (queue.isEmpty()) return
        val startIndex = state.queueIndex.coerceAtLeast(0)
        val posMs = playbackClock.positionMs.coerceAtLeast(0L)
        val isPlaying = state.isPlaying
        scope.launch(ioDispatcher) {
            connectController.transferQueue(
                tracks = queue,
                startIndex = startIndex,
                positionMs = posMs,
                playWhenReady = isPlaying,
            )
        }
    }

    override fun markPendingRemoteTransfer(trackId: String) {
        pendingRemoteTransferTrackId = trackId
        pendingRemoteTransferUntilMs = System.currentTimeMillis() + 3_500L
        lastMirroredConnectTrackId = trackId
    }

    fun onCleared() {
        unregisterDiscordNetworkCallback()
        statsLoadJob?.cancel()
        statsLoadJob = null
        automixModelsJob?.cancel()
        automixModelsJob = null
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        connectHost.stop()
        connectController.close()
        discordRpcClient.disconnect()
    }
}
