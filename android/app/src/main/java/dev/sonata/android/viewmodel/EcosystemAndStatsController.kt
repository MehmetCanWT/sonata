/*
 * Domain controller owning Discord Rich Presence, Scrobbling, On-Device Listening Stats,
 * Android Auto media ID playback, Automix ONNX models,
 * and GitHub Releases APK updates (EcosystemStatsUiState + UpdateUiState).
 */
package dev.sonata.android.viewmodel

import android.app.Application
import android.content.Context
import android.util.Log
import dev.sonata.android.ApkInstallLaunchResult
import dev.sonata.android.ApkUpdater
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
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTrack
import java.io.File

internal class EcosystemAndStatsController(
    private val application: Application,
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    prefsDelegate: Lazy<android.content.SharedPreferences>,
    private val playbackActionsPort: PlaybackActionsPort,
    private val libraryActionsPort: LibraryActionsPort,
    private val navigationPort: NavigationUiPort,
    private val autoDataProviderProvider: () -> LiveAutoDataProvider,
) : EcosystemTelemetryPort {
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
    private suspend fun fetchTracksForCollectionAction(id: String) =
        libraryActionsPort.fetchTracksForCollectionAction(id)
    private fun putAutoPlaylistTracks(id: String, tracks: List<AndroidTrack>) =
        libraryActionsPort.putAutoPlaylistTracks(id, tracks)
    private fun onPlayTrack(track: AndroidTrack, queue: List<AndroidTrack>) =
        playbackActionsPort.playTrack(track, queue)
    private fun onShowStatsScreen(visible: Boolean) = navigationPort.setShowStatsScreen(visible)

    private val _ecosystemState = MutableStateFlow(EcosystemStatsUiState())
    val ecosystemState: StateFlow<EcosystemStatsUiState> = _ecosystemState.asStateFlow()

    private val _updateState = MutableStateFlow(UpdateUiState())
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    override fun autoDataProvider(): LiveAutoDataProvider = autoDataProviderProvider()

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

    internal var statsLoadJob: Job? = null
    private var automixModelsJob: Job? = null
    private var verifyListenBrainzJob: Job? = null
    private var verifyLastFmJob: Job? = null
    private var initialScrobbleVerified: Boolean = false
    private var isStatsScreenOpen: Boolean = false
    private var networkCallbackRegistered: Boolean = false
    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            discordRpcClient.onNetworkAvailable()
            scope.launch(mainDispatcher) {
                retryFailedScrobbleVerificationsOnNetworkAvailable()
            }
        }
    }
    internal var updateDownloadJob: Job? = null
    internal var dismissedUpdateVersion: String? = null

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
        if (scrobbleConfig != null && !initialScrobbleVerified) {
            initialScrobbleVerified = true
            if (scrobbleConfig.listenbrainz.enabled && scrobbleConfig.listenbrainz.token.isNotBlank()) {
                verifyListenBrainz(scrobbleConfig.listenbrainz.token, scrobbleConfig.listenbrainz.username)
            }
            if (scrobbleConfig.lastfm.enabled && scrobbleConfig.lastfm.apiKey.isNotBlank()) {
                verifyLastFm(
                    apiKey = scrobbleConfig.lastfm.apiKey,
                    apiSecret = scrobbleConfig.lastfm.apiSecret,
                    sessionKey = scrobbleConfig.lastfm.sessionKey,
                    username = scrobbleConfig.lastfm.username,
                )
            }
        }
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
    }

    private fun registerDiscordNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return
        dev.sonata.android.data.runCatchingUnit {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterDiscordNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return
        dev.sonata.android.data.runCatchingUnit { cm.unregisterNetworkCallback(networkCallback) }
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
        when (
            val res = dev.sonata.android.discord.DiscordOAuth.refreshAccessTokenDetailed(
                httpClient = discordOAuthHttpClient,
                refreshToken = refresh,
            )
        ) {
            is dev.sonata.android.discord.DiscordOAuthRefreshResult.Success -> {
                val tokenSet = res.tokenSet
                preferences.saveDiscordOAuthSession(
                    accessToken = tokenSet.accessToken,
                    refreshToken = tokenSet.refreshToken.ifBlank { refresh },
                    expiresInSec = tokenSet.expiresInSec,
                )
                tokenSet.accessToken
            }
            is dev.sonata.android.discord.DiscordOAuthRefreshResult.PermanentRejection -> {
                android.util.Log.w(
                    "SonataDiscordRpc",
                    "Clearing rejected Discord OAuth2 session (http=${res.httpCode} error=${res.errorCode.orEmpty()})",
                )
                preferences.clearPersistedDiscordOAuthSecrets()
                null
            }
            is dev.sonata.android.discord.DiscordOAuthRefreshResult.TransientFailure -> null
        }
    }

    private val discordOAuthHttpClient: okhttp3.OkHttpClient by lazy {
        dev.sonata.android.data.SonataHttpClient.derived(httpsOnly = true) {
            connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        }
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
        dev.sonata.android.data.runCatchingUnit { dev.sonata.android.discord.DiscordOAuth.clearPending(application) }
        dev.sonata.android.data.runCatchingUnit { dev.sonata.android.discord.clearDiscordWebViewSession() }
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

    private fun retryFailedScrobbleVerificationsOnNetworkAvailable() {
        val state = _ecosystemState.value
        val cfg = state.scrobbleConfig
        val lb = cfg.listenbrainz
        if (lb.enabled && lb.token.isNotBlank()) {
            val lbStatus = state.listenBrainzStatus
            if (lbStatus !is ScrobbleConnectionStatus.Checking &&
                (lbStatus is ScrobbleConnectionStatus.Error || lbStatus is ScrobbleConnectionStatus.Idle)
            ) {
                Log.i("SonataScrobble", "Network available; retrying ListenBrainz verification")
                verifyListenBrainz(lb.token, lb.username)
            }
        }
        val lfm = cfg.lastfm
        if (lfm.enabled && lfm.apiKey.isNotBlank()) {
            val lfmStatus = state.lastFmStatus
            if (lfmStatus !is ScrobbleConnectionStatus.Checking &&
                (lfmStatus is ScrobbleConnectionStatus.Error || lfmStatus is ScrobbleConnectionStatus.Idle)
            ) {
                Log.i("SonataScrobble", "Network available; retrying Last.fm verification")
                verifyLastFm(
                    apiKey = lfm.apiKey,
                    apiSecret = lfm.apiSecret,
                    sessionKey = lfm.sessionKey,
                    username = lfm.username,
                )
            }
        }
    }

    fun verifyListenBrainz(token: String, username: String) {
        val cleanToken = token.trim()
        val cleanUsername = username.trim()
        verifyListenBrainzJob?.cancel()
        _ecosystemState.update { it.copy(listenBrainzStatus = ScrobbleConnectionStatus.Checking) }
        verifyListenBrainzJob = scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                val msg = engineUnavailableMessage()
                Log.w("SonataScrobble", "verifyListenBrainz ok=false err=$msg")
                _ecosystemState.update {
                    it.copy(listenBrainzStatus = ScrobbleConnectionStatus.Error(msg))
                }
                return@launch
            }
            runSuspendCatching { engine.verifyListenBrainz(cleanToken, cleanUsername) }
                .onSuccess { res ->
                    val resolvedUsername = res.username.ifBlank { cleanUsername }
                    val nextStatus = if (res.ok) {
                        Log.i("SonataScrobble", "verifyListenBrainz ok=true user=$resolvedUsername")
                        ScrobbleConnectionStatus.Connected(
                            username = resolvedUsername,
                            message = res.message,
                        )
                    } else {
                        Log.w(
                            "SonataScrobble",
                            "verifyListenBrainz ok=false user=$resolvedUsername err=${res.message}",
                        )
                        ScrobbleConnectionStatus.Error(res.message)
                    }
                    _ecosystemState.update { it.copy(listenBrainzStatus = nextStatus) }
                }
                .onFailure { err ->
                    val msg = err.message ?: "Request failed"
                    Log.w("SonataScrobble", "verifyListenBrainz ok=false err=$msg")
                    _ecosystemState.update {
                        it.copy(listenBrainzStatus = ScrobbleConnectionStatus.Error(msg))
                    }
                }
        }
    }

    fun verifyLastFm(apiKey: String, apiSecret: String, sessionKey: String, username: String) {
        val cleanApiKey = apiKey.trim()
        val cleanApiSecret = apiSecret.trim()
        val cleanSessionKey = sessionKey.trim()
        val cleanUsername = username.trim()
        verifyLastFmJob?.cancel()
        _ecosystemState.update { it.copy(lastFmStatus = ScrobbleConnectionStatus.Checking) }
        verifyLastFmJob = scope.launch(ioDispatcher) {
            val engine = personalStatsProvider() ?: run {
                val msg = engineUnavailableMessage()
                Log.w("SonataScrobble", "verifyLastFm ok=false err=$msg")
                _ecosystemState.update {
                    it.copy(lastFmStatus = ScrobbleConnectionStatus.Error(msg))
                }
                return@launch
            }
            runSuspendCatching {
                engine.verifyLastFm(cleanApiKey, cleanApiSecret, cleanSessionKey, cleanUsername)
            }
                .onSuccess { res ->
                    val resolvedUsername = res.username.ifBlank { cleanUsername }
                    val nextStatus = if (res.ok) {
                        Log.i("SonataScrobble", "verifyLastFm ok=true user=$resolvedUsername")
                        ScrobbleConnectionStatus.Connected(
                            username = resolvedUsername,
                            message = res.message,
                        )
                    } else {
                        Log.w(
                            "SonataScrobble",
                            "verifyLastFm ok=false user=$resolvedUsername err=${res.message}",
                        )
                        ScrobbleConnectionStatus.Error(res.message)
                    }
                    _ecosystemState.update { it.copy(lastFmStatus = nextStatus) }
                }
                .onFailure { err ->
                    val msg = err.message ?: "Request failed"
                    Log.w("SonataScrobble", "verifyLastFm ok=false err=$msg")
                    _ecosystemState.update {
                        it.copy(lastFmStatus = ScrobbleConnectionStatus.Error(msg))
                    }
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
                    _ecosystemState.update { cur ->
                        cur.copy(
                            scrobbleConfig = saved,
                            lastFmStatus = if (!saved.lastfm.enabled || saved.lastfm.apiKey.isBlank()) {
                                ScrobbleConnectionStatus.Idle
                            } else {
                                cur.lastFmStatus
                            },
                            listenBrainzStatus = if (!saved.listenbrainz.enabled || saved.listenbrainz.token.isBlank()) {
                                ScrobbleConnectionStatus.Idle
                            } else {
                                cur.listenBrainzStatus
                            },
                        )
                    }
                    if (!saved.lastfm.enabled || saved.lastfm.apiKey.isBlank()) {
                        verifyLastFmJob?.cancel()
                    } else {
                        verifyLastFm(
                            apiKey = saved.lastfm.apiKey,
                            apiSecret = saved.lastfm.apiSecret,
                            sessionKey = saved.lastfm.sessionKey,
                            username = saved.lastfm.username,
                        )
                    }
                    if (!saved.listenbrainz.enabled || saved.listenbrainz.token.isBlank()) {
                        verifyListenBrainzJob?.cancel()
                    } else {
                        verifyListenBrainz(saved.listenbrainz.token, saved.listenbrainz.username)
                    }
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
            val status = runSuspendCatching { engine.getHfModelsStatus(verifyHashes = false) }.getOrNull()
            val counts = runSuspendCatching { engine.getModelAnalysisCounts() }.getOrNull()
            val clusterSummary = runSuspendCatching { engine.getTasteClusterSummary("global") }.getOrNull()
            if (status != null || counts != null || clusterSummary != null) {
                _ecosystemState.update { cur ->
                    cur.copy(
                        hfModelsStatus = status ?: cur.hfModelsStatus,
                        modelAnalysisCounts = counts ?: cur.modelAnalysisCounts,
                        tasteClusterSummary = clusterSummary ?: cur.tasteClusterSummary,
                    )
                }
            }
        }
    }

    fun onCleared() {
        unregisterDiscordNetworkCallback()
        statsLoadJob?.cancel()
        statsLoadJob = null
        automixModelsJob?.cancel()
        automixModelsJob = null
        verifyListenBrainzJob?.cancel()
        verifyListenBrainzJob = null
        verifyLastFmJob?.cancel()
        verifyLastFmJob = null
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        discordRpcClient.disconnect()
    }
}
