/*
 * Domain controller owning self-hosted server management (Jellyfin, Subsonic, SMB, WebDAV),
 * LAN browser state, health/speed diagnostics, local MediaStore scanning, and Personal Only Mode.
 */
package dev.sonata.android.viewmodel

import android.app.Application
import android.content.ContentUris
import android.provider.MediaStore
import dev.sonata.android.ServerBrowserState
import dev.sonata.android.ServerSourceSummary
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.LocalMusicLibrary
import dev.sonata.android.data.LocalMusicScanner
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.screens.ServerDiagnosticState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import java.util.concurrent.ConcurrentHashMap

internal class ServersAndSourcesController(
    private val application: Application,
    private val env: CoreControllerEnv,
    private val navigationPort: NavigationUiPort,
    private val streamCachePort: StreamCachePort,
    private val libraryActionsPort: LibraryActionsPort,
    private val audioCoordinator: AudioPipelineCoordinator = AudioPipelineCoordinator.shared,
) : SourcesPort, SessionSourcesTarget {
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val mainDispatcher get() = env.mainDispatcher
    private val preferences get() = env.preferences
    private suspend fun engineProvider(): ServersGateway? = env.engineAccess.requireServersOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun statusEmitter(message: String) = env.emitStatus(message)

    private val _serversState = MutableStateFlow(ServersSourcesUiState())
    val serversState: StateFlow<ServersSourcesUiState> = _serversState.asStateFlow()

    private val _serverBrowserState = MutableStateFlow(ServerBrowserState())
    val serverBrowserState: StateFlow<ServerBrowserState> = _serverBrowserState.asStateFlow()

    internal val localContentUrisByTrackId = ConcurrentHashMap<String, String>()
    internal val localTracksById = ConcurrentHashMap<String, LocalAudioTrack>()

    internal var localScanJob: Job? = null
    internal var serverBrowseJob: Job? = null
    internal var serverTestJob: Job? = null
    internal var serverSearchJob: Job? = null
    internal val serverHealthJobs = ConcurrentHashMap<String, Job>()
    internal val serverSpeedJobs = ConcurrentHashMap<String, Job>()
    internal val serverRescanJobs = ConcurrentHashMap<String, Job>()

    fun setInitialServers(servers: List<AndroidServerProfile>) {
        _serversState.update { it.copy(servers = servers) }
    }

    fun syncPreferencesFlags(
        personalOnlyMode: Boolean,
        localMusicEnabled: Boolean,
        attributePersonalToYtm: Boolean,
    ) {
        _serversState.update { cur ->
            if (cur.personalOnlyMode == personalOnlyMode &&
                cur.localMusicEnabled == localMusicEnabled &&
                cur.attributePersonalToYtm == attributePersonalToYtm
            ) {
                cur
            } else {
                cur.copy(
                    personalOnlyMode = personalOnlyMode,
                    localMusicEnabled = localMusicEnabled,
                    attributePersonalToYtm = attributePersonalToYtm,
                )
            }
        }
    }

    fun clearLocalTrackCaches() {
        localScanJob?.cancel()
        localScanJob = null
        localContentUrisByTrackId.clear()
        localTracksById.clear()
        _serversState.update {
            it.copy(
                localMusicLibrary = LocalMusicLibrary(
                    permissionGranted = LocalMusicScanner.hasAudioReadPermission(application),
                ),
                localMusicLoading = false,
            )
        }
    }

    fun openServersScreen(initialServerId: String? = null) {
        navigationPort.setShowServersSheet(true)
        scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            val list = runSuspendCatching { engine.listServers() }.getOrDefault(emptyList())
            SmbProfileRegistry.replaceAll(list)
            _serversState.update { it.copy(servers = list) }
            val target = initialServerId?.let { id -> list.firstOrNull { it.id == id } }
            if (target != null) {
                openServerBrowser(target)
            }
        }
    }

    fun dismissServersScreen() {
        serverBrowseJob?.cancel()
        serverTestJob?.cancel()
        serverSearchJob?.cancel()
        _serverBrowserState.value = ServerBrowserState()
        navigationPort.setShowServersSheet(false)
    }

    override fun scanLocalMusic() {
        val prefsState = preferences.state.value
        if (!prefsState.localMusicEnabled) {
            clearLocalTrackCaches()
            return
        }
        localScanJob?.cancel()
        _serversState.update { it.copy(localMusicLoading = true) }
        localScanJob = scope.launch(ioDispatcher) {
            val library = LocalMusicScanner.scanAsync(
                context = application,
                minDurationMs = if (prefsState.excludeNonMusicAudio) {
                    prefsState.localMusicMinDurationSecs * 1000L
                } else {
                    LocalMusicScanner.DEFAULT_MIN_DURATION_MS
                },
                excludeNonMusicAudio = prefsState.excludeNonMusicAudio,
                selectedFolders = prefsState.localMusicFolders,
            )
            ensureActive()
            if (!preferences.state.value.localMusicEnabled) {
                return@launch
            }
            localContentUrisByTrackId.clear()
            localTracksById.clear()
            library.tracks.forEach { localTrack ->
                putBounded(localContentUrisByTrackId, localTrack.id, localTrack.contentUri, MAX_LOCAL_TRACK_CACHE_ENTRIES)
                putBounded(localTracksById, localTrack.id, localTrack, MAX_LOCAL_TRACK_CACHE_ENTRIES)
            }
            _serversState.update {
                it.copy(
                    localMusicLibrary = library,
                    localMusicLoading = false,
                )
            }
        }
    }

    override fun resolveLocalContentUri(trackId: String): String? {
        if (!trackId.startsWith(LocalMusicScanner.LOCAL_ID_PREFIX) ||
            trackId == SonataViewModel.DOWNLOADS_PLAYLIST_ID
        ) {
            return null
        }
        localContentUrisByTrackId[trackId]?.let { return it }
        val mediaId = trackId.removePrefix(LocalMusicScanner.LOCAL_ID_PREFIX).toLongOrNull()
        if (mediaId != null && mediaId > 0L) {
            val reconstructed = ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                mediaId,
            ).toString()
            putBounded(localContentUrisByTrackId, trackId, reconstructed, MAX_LOCAL_TRACK_CACHE_ENTRIES)
            return reconstructed
        }
        return null
    }

    override fun resolveLocalInitialBadge(trackId: String): String {
        val localBadge = stringsProvider().badgeLocal
        val local = localTracksById[trackId] ?: return localBadge
        val codec = when {
            local.mimeType.contains("flac", ignoreCase = true) -> "FLAC"
            local.mimeType.contains("alac", ignoreCase = true) -> "ALAC"
            local.mimeType.contains("opus", ignoreCase = true) -> "OPUS"
            local.mimeType.contains("mpeg", ignoreCase = true) -> "MP3"
            local.mimeType.contains("mp4", ignoreCase = true) ||
                local.mimeType.contains("aac", ignoreCase = true) -> "AAC"
            local.mimeType.contains("wav", ignoreCase = true) -> "WAV"
            else -> localBadge
        }
        return if (local.bitrateKbps > 0) "$codec · ${local.bitrateKbps} kbps" else codec
    }

    fun probeServerHealth(serverId: String) {
        if (serverId.isBlank()) return
        serverHealthJobs.remove(serverId)?.cancel()
        _serversState.update { state ->
            val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
            state.copy(
                serverDiagnostics = state.serverDiagnostics + (
                    serverId to current.copy(checkingHealth = true, healthError = null)
                    ),
            )
        }
        val job = scope.launch(ioDispatcher) {
            val smbServer = _serversState.value.servers.firstOrNull {
                it.id == serverId && it.kind == AndroidServerKind.SMB
            }
            val engine = if (smbServer == null) {
                engineProvider() ?: run {
                    _serversState.update { state ->
                        val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                        state.copy(
                            serverDiagnostics = state.serverDiagnostics + (
                                serverId to current.copy(
                                    checkingHealth = false,
                                    healthError = engineUnavailableMessage(),
                                )
                                ),
                        )
                    }
                    return@launch
                }
            } else {
                null
            }
            runSuspendCatching {
                if (smbServer != null) SmbClient.probeHealth(smbServer)
                else engine!!.probeServerHealth(serverId)
            }.onSuccess { report ->
                _serversState.update { state ->
                    val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                    state.copy(
                        serverDiagnostics = state.serverDiagnostics + (
                            serverId to current.copy(
                                checkingHealth = false,
                                healthReport = report,
                                healthError = if (report.alive) null else report.message,
                            )
                            ),
                    )
                }
            }.onFailure { err ->
                _serversState.update { state ->
                    val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                    state.copy(
                        serverDiagnostics = state.serverDiagnostics + (
                            serverId to current.copy(
                                checkingHealth = false,
                                healthError = err.message ?: stringsProvider().servers.healthCheckFailed,
                            )
                            ),
                    )
                }
            }
        }
        serverHealthJobs[serverId] = job
    }

    fun runServerSpeedTest(serverId: String) {
        if (serverId.isBlank()) return
        serverSpeedJobs.remove(serverId)?.cancel()
        _serversState.update { state ->
            val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
            state.copy(
                serverDiagnostics = state.serverDiagnostics + (
                    serverId to current.copy(runningSpeedTest = true, speedTestError = null)
                    ),
            )
        }
        val job = scope.launch(ioDispatcher) {
            val smbServer = _serversState.value.servers.firstOrNull {
                it.id == serverId && it.kind == AndroidServerKind.SMB
            }
            val engine = if (smbServer == null) {
                engineProvider() ?: run {
                    _serversState.update { state ->
                        val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                        state.copy(
                            serverDiagnostics = state.serverDiagnostics + (
                                serverId to current.copy(
                                    runningSpeedTest = false,
                                    speedTestError = engineUnavailableMessage(),
                                )
                                ),
                        )
                    }
                    return@launch
                }
            } else {
                null
            }
            runSuspendCatching {
                if (smbServer != null) SmbClient.runSpeedTest(smbServer)
                else engine!!.runServerSpeedTest(serverId)
            }.onSuccess { report ->
                _serversState.update { state ->
                    val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                    val updatedHealth = if (report.alive) {
                        AndroidServerHealthReport(
                            alive = true,
                            latencyMs = report.latencyMs,
                            message = report.sampleNote,
                        )
                    } else {
                        current.healthReport
                    }
                    state.copy(
                        serverDiagnostics = state.serverDiagnostics + (
                            serverId to current.copy(
                                runningSpeedTest = false,
                                speedTestReport = report,
                                speedTestError = if (report.alive) null else report.sampleNote,
                                healthReport = updatedHealth,
                            )
                            ),
                    )
                }
            }.onFailure { err ->
                _serversState.update { state ->
                    val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                    state.copy(
                        serverDiagnostics = state.serverDiagnostics + (
                            serverId to current.copy(
                                runningSpeedTest = false,
                                speedTestError = err.message ?: stringsProvider().servers.speedTestFailed,
                            )
                            ),
                    )
                }
            }
        }
        serverSpeedJobs[serverId] = job
    }

    fun rescanServerSource(serverId: String) {
        val server = _serversState.value.servers.firstOrNull { it.id == serverId } ?: return
        serverRescanJobs.remove(serverId)?.cancel()

        SmbClient.invalidateCache(serverId)
        if (server.kind == AndroidServerKind.SMB) {
            SmbClient.clearArtworkCache()
        }
        libraryActionsPort.clearArtistPageCache()
        streamCachePort.clearServerStreamCaches(serverId)

        _serversState.update { state ->
            val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
            state.copy(
                serverDiagnostics = state.serverDiagnostics + (
                    serverId to current.copy(rescanning = true, rescanError = null)
                    ),
                serverSourceSnapshots = state.serverSourceSnapshots + (
                    serverId to ServerSourceSummary(serverId = serverId, loading = true)
                    ),
            )
        }

        val srcStrings = sourcesStrings(preferences.state.value.appLanguage)
        val job = scope.launch(ioDispatcher) {
            runSuspendCatching {
                when (server.kind) {
                    AndroidServerKind.SMB -> SmbClient.scanSummary(server, forceRefresh = true)
                    AndroidServerKind.WEB_DAV -> {
                        val engine = engineProvider() ?: throw IllegalStateException(engineUnavailableMessage())
                        fetchWebDavSummary(engine, serverId)
                    }
                    else -> {
                        val engine = engineProvider() ?: throw IllegalStateException(engineUnavailableMessage())
                        fetchLibraryServerSummary(engine, serverId)
                    }
                }
            }.onSuccess { summary ->
                val countSummary = srcStrings.rescanSummary(summary.tracks.size, summary.albums.size)
                _serversState.update { state ->
                    val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                    state.copy(
                        serverSourceSnapshots = state.serverSourceSnapshots + (serverId to summary),
                        serverDiagnostics = state.serverDiagnostics + (
                            serverId to current.copy(
                                rescanning = false,
                                rescanSummary = countSummary,
                                rescanError = summary.error,
                            )
                            ),
                    )
                }
                if (_serverBrowserState.value.activeServer?.id == serverId) {
                    openServerBrowser(server)
                }
            }.onFailure { err ->
                _serversState.update { state ->
                    val current = state.serverDiagnostics[serverId] ?: ServerDiagnosticState()
                    state.copy(
                        serverSourceSnapshots = state.serverSourceSnapshots + (
                            serverId to ServerSourceSummary(
                                serverId = serverId,
                                loading = false,
                                error = err.message,
                            )
                            ),
                        serverDiagnostics = state.serverDiagnostics + (
                            serverId to current.copy(
                                rescanning = false,
                                rescanError = err.message ?: stringsProvider().servers.rescanFailed,
                            )
                            ),
                    )
                }
            }
        }
        serverRescanJobs[serverId] = job
    }

    fun loadServerSourceSummary(serverId: String, forceRefresh: Boolean = false) {
        if (serverId.isBlank()) return
        val existing = _serversState.value.serverSourceSnapshots[serverId]
        if (!forceRefresh &&
            existing != null &&
            (existing.loading || existing.albums.isNotEmpty() || existing.playlists.isNotEmpty() || existing.tracks.isNotEmpty())
        ) {
            return
        }
        val server = _serversState.value.servers.firstOrNull { it.id == serverId } ?: return
        _serversState.update { state ->
            state.copy(
                serverSourceSnapshots = state.serverSourceSnapshots + (
                    serverId to ServerSourceSummary(serverId = serverId, loading = true)
                    ),
            )
        }
        scope.launch(ioDispatcher) {
            if (server.kind == AndroidServerKind.SMB) {
                runSuspendCatching { SmbClient.scanSummary(server, forceRefresh = forceRefresh) }
                    .onSuccess { summary ->
                        _serversState.update { state ->
                            state.copy(serverSourceSnapshots = state.serverSourceSnapshots + (serverId to summary))
                        }
                    }
                    .onFailure { err ->
                        _serversState.update { state ->
                            state.copy(
                                serverSourceSnapshots = state.serverSourceSnapshots + (
                                    serverId to ServerSourceSummary(serverId = serverId, loading = false, error = err.message)
                                    ),
                            )
                        }
                    }
                return@launch
            }
            val engine = engineProvider() ?: run {
                _serversState.update { state ->
                    state.copy(
                        serverSourceSnapshots = state.serverSourceSnapshots + (
                            serverId to ServerSourceSummary(
                                serverId = serverId,
                                loading = false,
                                error = engineUnavailableMessage(),
                            )
                            ),
                    )
                }
                return@launch
            }
            val summary = if (server.kind == AndroidServerKind.WEB_DAV) {
                fetchWebDavSummary(engine, serverId)
            } else {
                fetchLibraryServerSummary(engine, serverId)
            }
            _serversState.update { state ->
                state.copy(serverSourceSnapshots = state.serverSourceSnapshots + (serverId to summary))
            }
        }
    }

    private suspend fun fetchWebDavSummary(
        engine: ServersGateway,
        serverId: String,
    ): ServerSourceSummary = coroutineScope {
        val rootDef = async { runSuspendCatching { engine.browseWebdavFolder(serverId, null) } }
        val albumsDef = async { runSuspendCatching { engine.listServerAlbums(serverId, null, null) } }
        val artistsDef = async { runSuspendCatching { engine.listServerArtists(serverId, null) } }
        val rootRes = rootDef.await()
        val albumsRes = albumsDef.await()
        val artistsRes = artistsDef.await()
        val listing = rootRes.getOrNull()
        val folderPlaylists = listing?.folders.orEmpty().map { dir ->
            AndroidPlaylist(id = dir.id, name = dir.name, thumbnailUrl = null, isOwned = false)
        }
        ServerSourceSummary(
            serverId = serverId,
            albums = albumsRes.getOrDefault(emptyList()),
            playlists = folderPlaylists,
            artists = artistsRes.getOrDefault(emptyList()),
            tracks = listing?.tracks.orEmpty(),
            loading = false,
            error = if (rootRes.isFailure && albumsRes.isFailure) rootRes.exceptionOrNull()?.message else null,
        )
    }

    private suspend fun fetchLibraryServerSummary(
        engine: ServersGateway,
        serverId: String,
    ): ServerSourceSummary = coroutineScope {
        val albumsDef = async { runSuspendCatching { engine.listServerAlbums(serverId, null, null) } }
        val playlistsDef = async { runSuspendCatching { engine.listServerPlaylists(serverId) } }
        val artistsDef = async { runSuspendCatching { engine.listServerArtists(serverId, null) } }
        val searchTracksDef = async { runSuspendCatching { engine.searchServer(serverId, "", 40u) } }
        val albumsRes = albumsDef.await()
        val playlistsRes = playlistsDef.await()
        val artistsRes = artistsDef.await()
        val tracksRes = searchTracksDef.await()
        val err = albumsRes.exceptionOrNull() ?: playlistsRes.exceptionOrNull()
        ServerSourceSummary(
            serverId = serverId,
            albums = albumsRes.getOrDefault(emptyList()),
            playlists = playlistsRes.getOrDefault(emptyList()),
            artists = artistsRes.getOrDefault(emptyList()),
            tracks = tracksRes.getOrNull()?.tracks.orEmpty(),
            loading = false,
            error = if (albumsRes.isFailure && playlistsRes.isFailure) err?.message else null,
        )
    }

    fun clearSelfHostedCaches() {
        streamCachePort.clearSelfHostedStreamCaches()
        SmbClient.invalidateCache()
        audioCoordinator.clearStreamHeaders()
    }

    fun clearServerTestResult() {
        _serverBrowserState.update {
            it.copy(testingConnection = false, testResultMessage = null, testResultIsError = false)
        }
    }

    fun testServerConnection(profile: AndroidServerProfile) {
        serverTestJob?.cancel()
        val s = stringsProvider().servers
        _serverBrowserState.update {
            it.copy(testingConnection = true, testResultMessage = s.testingConnection, testResultIsError = false)
        }
        serverTestJob = scope.launch(ioDispatcher) {
            val engine = if (profile.kind == AndroidServerKind.SMB) {
                null
            } else {
                engineProvider() ?: run {
                    _serverBrowserState.update {
                        it.copy(
                            testingConnection = false,
                            testResultMessage = engineUnavailableMessage(),
                            testResultIsError = true,
                        )
                    }
                    return@launch
                }
            }
            runSuspendCatching {
                if (profile.kind == AndroidServerKind.SMB) SmbClient.testConnection(profile)
                else engine!!.testServerConnection(profile)
            }.onSuccess { detail ->
                _serverBrowserState.update {
                    it.copy(
                        testingConnection = false,
                        testResultMessage = s.connectionOk(detail),
                        testResultIsError = false,
                    )
                }
            }.onFailure { err ->
                _serverBrowserState.update {
                    it.copy(
                        testingConnection = false,
                        testResultMessage = s.connectionFailed(err.message.orEmpty()),
                        testResultIsError = true,
                    )
                }
            }
        }
    }

    fun saveServer(profile: AndroidServerProfile, onComplete: () -> Unit = {}) {
        val s = stringsProvider().servers
        _serverBrowserState.update { it.copy(saving = true, error = null) }
        scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
                _serverBrowserState.update {
                    it.copy(saving = false, error = engineUnavailableMessage())
                }
                return@launch
            }
            runSuspendCatching { engine.upsertServer(profile) }
                .onSuccess { updated ->
                    SmbProfileRegistry.replaceAll(updated)
                    clearSelfHostedCaches()
                    val activeId = _serverBrowserState.value.activeServer?.id
                    val refreshedActive = activeId?.let { id -> updated.firstOrNull { it.id == id } }
                    _serverBrowserState.update {
                        it.copy(
                            saving = false,
                            activeServer = refreshedActive ?: it.activeServer,
                            error = null,
                        )
                    }
                    _serversState.update { it.copy(servers = updated) }
                    statusEmitter(s.serverSaved(profile.name.trim().ifBlank { profile.baseUrl }))
                    withContext(mainDispatcher) { onComplete() }
                }
                .onFailure { err ->
                    _serverBrowserState.update {
                        it.copy(
                            saving = false,
                            error = s.connectionFailed(err.message.orEmpty()),
                        )
                    }
                }
        }
    }

    fun deleteServer(serverId: String) {
        val s = stringsProvider().servers
        val removedName = _serversState.value.servers.firstOrNull { it.id == serverId }?.name ?: serverId
        scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
                _serverBrowserState.update { it.copy(error = engineUnavailableMessage()) }
                return@launch
            }
            runSuspendCatching { engine.deleteServer(serverId) }
                .onSuccess { updated ->
                    SmbProfileRegistry.replaceAll(updated)
                    clearSelfHostedCaches()
                    if (_serverBrowserState.value.activeServer?.id == serverId) {
                        _serverBrowserState.value = ServerBrowserState()
                    }
                    _serversState.update { it.copy(servers = updated) }
                    statusEmitter(s.serverDeleted(removedName))
                }
                .onFailure { err ->
                    _serverBrowserState.update { it.copy(error = err.message) }
                }
        }
    }

    fun setServerEnabled(serverId: String, enabled: Boolean) {
        scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            runSuspendCatching { engine.setServerEnabled(serverId, enabled) }
                .onSuccess { updated ->
                    SmbProfileRegistry.replaceAll(updated)
                    clearSelfHostedCaches()
                    val refreshedActive = _serverBrowserState.value.activeServer?.let { cur ->
                        if (cur.id == serverId) updated.firstOrNull { it.id == serverId } else cur
                    }
                    _serverBrowserState.update { it.copy(activeServer = refreshedActive) }
                    _serversState.update { it.copy(servers = updated) }
                }
        }
    }

    fun openServerBrowser(server: AndroidServerProfile) {
        serverBrowseJob?.cancel()
        serverSearchJob?.cancel()
        SmbProfileRegistry.put(server)
        _serverBrowserState.value = ServerBrowserState(
            activeServer = server,
            loading = true,
            webdavPathStack = if (server.kind == AndroidServerKind.WEB_DAV || server.kind == AndroidServerKind.SMB) {
                listOf(null to stringsProvider().servers.rootFolder)
            } else {
                emptyList()
            },
        )
        serverBrowseJob = scope.launch(ioDispatcher) {
            if (server.kind == AndroidServerKind.SMB) {
                runSuspendCatching { SmbClient.listFolder(server, null) }
                    .onSuccess { listing ->
                        _serverBrowserState.update {
                            it.copy(
                                loading = false,
                                webdavFolders = listing.folders,
                                webdavTracks = listing.tracks,
                                error = null,
                            )
                        }
                    }
                    .onFailure { err ->
                        _serverBrowserState.update { it.copy(loading = false, error = err.message) }
                        return@launch
                    }
                runSuspendCatching { SmbClient.scanSummary(server) }
                    .onSuccess { summary ->
                        _serverBrowserState.update {
                            it.copy(
                                albums = summary.albums,
                                artists = summary.artists,
                                playlists = summary.playlists,
                            )
                        }
                    }
                return@launch
            }
            val engine = engineProvider() ?: run {
                _serverBrowserState.update { it.copy(loading = false, error = engineUnavailableMessage()) }
                return@launch
            }
            if (server.kind == AndroidServerKind.WEB_DAV) {
                coroutineScope {
                    val rootDef = async { runSuspendCatching { engine.browseWebdavFolder(server.id, null) } }
                    val albumsDef = async { runSuspendCatching { engine.listServerAlbums(server.id, null, null) } }
                    val artistsDef = async { runSuspendCatching { engine.listServerArtists(server.id, null) } }
                    val rootRes = rootDef.await()
                    val albumsRes = albumsDef.await()
                    val artistsRes = artistsDef.await()
                    val listing = rootRes.getOrNull()
                    _serverBrowserState.update {
                        it.copy(
                            loading = false,
                            webdavFolders = listing?.folders.orEmpty(),
                            webdavTracks = listing?.tracks.orEmpty(),
                            albums = albumsRes.getOrDefault(emptyList()),
                            artists = artistsRes.getOrDefault(emptyList()),
                            error = if (rootRes.isFailure && albumsRes.isFailure) rootRes.exceptionOrNull()?.message else null,
                        )
                    }
                }
                return@launch
            }
            coroutineScope {
                val libsDef = async { runSuspendCatching { engine.listServerLibraries(server.id) } }
                val playlistsDef = async { runSuspendCatching { engine.listServerPlaylists(server.id) } }
                val albumsDef = async { runSuspendCatching { engine.listServerAlbums(server.id, null, null) } }
                val artistsDef = async { runSuspendCatching { engine.listServerArtists(server.id, null) } }
                val libsRes = libsDef.await()
                val playlistsRes = playlistsDef.await()
                val albumsRes = albumsDef.await()
                val artistsRes = artistsDef.await()
                val firstErr = libsRes.exceptionOrNull()
                    ?: playlistsRes.exceptionOrNull()
                    ?: albumsRes.exceptionOrNull()
                    ?: artistsRes.exceptionOrNull()
                _serverBrowserState.update {
                    it.copy(
                        loading = false,
                        libraries = libsRes.getOrDefault(emptyList()),
                        playlists = playlistsRes.getOrDefault(emptyList()),
                        albums = albumsRes.getOrDefault(emptyList()),
                        artists = artistsRes.getOrDefault(emptyList()),
                        error = if (libsRes.isFailure && playlistsRes.isFailure && albumsRes.isFailure) {
                            firstErr?.message
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }

    fun closeServerBrowser() {
        serverBrowseJob?.cancel()
        serverSearchJob?.cancel()
        _serverBrowserState.value = ServerBrowserState()
    }

    fun selectServerLibrary(libraryId: String?) {
        val server = _serverBrowserState.value.activeServer ?: return
        if (server.kind == AndroidServerKind.WEB_DAV || server.kind == AndroidServerKind.SMB) {
            openWebDavFolder(libraryId, libraryId ?: stringsProvider().servers.rootFolder)
            return
        }
        serverBrowseJob?.cancel()
        _serverBrowserState.update {
            it.copy(
                selectedLibraryId = libraryId,
                selectedArtistName = null,
                artistAlbums = emptyList(),
                loading = true,
                error = null,
            )
        }
        serverBrowseJob = scope.launch(ioDispatcher) {
            val engine = engineProvider() ?: run {
                _serverBrowserState.update { it.copy(loading = false, error = engineUnavailableMessage()) }
                return@launch
            }
            coroutineScope {
                val albumsDef = async { runSuspendCatching { engine.listServerAlbums(server.id, libraryId, null) } }
                val artistsDef = async { runSuspendCatching { engine.listServerArtists(server.id, libraryId) } }
                val albumsRes = albumsDef.await()
                val artistsRes = artistsDef.await()
                _serverBrowserState.update {
                    it.copy(
                        loading = false,
                        albums = albumsRes.getOrDefault(emptyList()),
                        artists = artistsRes.getOrDefault(emptyList()),
                        error = albumsRes.exceptionOrNull()?.message,
                    )
                }
            }
        }
    }

    fun openServerArtist(artist: AndroidHomeCard) {
        val server = _serverBrowserState.value.activeServer
        if (server != null) {
            libraryActionsPort.openArtist(artist.id.ifBlank { "personal:artist:${artist.title}" }, artist.title)
        }
    }

    fun closeServerArtist() {
        _serverBrowserState.update {
            it.copy(selectedArtistName = null, artistAlbums = emptyList())
        }
    }

    fun openWebDavFolder(folderIdOrPath: String?, label: String) {
        val server = _serverBrowserState.value.activeServer ?: return
        serverBrowseJob?.cancel()
        val updatedStack = if (folderIdOrPath == null) {
            listOf(null to stringsProvider().servers.rootFolder)
        } else {
            _serverBrowserState.value.webdavPathStack + (folderIdOrPath to label)
        }
        _serverBrowserState.update {
            it.copy(webdavPathStack = updatedStack, loading = true, error = null)
        }
        loadFolderListing(server, folderIdOrPath)
    }

    fun navigateWebDavBack(): Boolean {
        val stack = _serverBrowserState.value.webdavPathStack
        if (stack.size <= 1) return false
        val server = _serverBrowserState.value.activeServer ?: return false
        val trimmedStack = stack.dropLast(1)
        val targetPath = trimmedStack.lastOrNull()?.first
        serverBrowseJob?.cancel()
        _serverBrowserState.update {
            it.copy(webdavPathStack = trimmedStack, loading = true, error = null)
        }
        loadFolderListing(server, targetPath)
        return true
    }

    private fun loadFolderListing(server: AndroidServerProfile, targetPath: String?) {
        serverBrowseJob = scope.launch(ioDispatcher) {
            if (server.kind == AndroidServerKind.SMB) {
                runSuspendCatching { SmbClient.listFolder(server, targetPath) }
                    .onSuccess { listing ->
                        _serverBrowserState.update {
                            it.copy(
                                loading = false,
                                webdavFolders = listing.folders,
                                webdavTracks = listing.tracks,
                                error = null,
                            )
                        }
                    }
                    .onFailure { err ->
                        _serverBrowserState.update { it.copy(loading = false, error = err.message) }
                    }
                return@launch
            }
            val engine = engineProvider() ?: run {
                _serverBrowserState.update { it.copy(loading = false, error = engineUnavailableMessage()) }
                return@launch
            }
            runSuspendCatching { engine.browseWebdavFolder(server.id, targetPath) }
                .onSuccess { listing ->
                    _serverBrowserState.update {
                        it.copy(
                            loading = false,
                            webdavFolders = listing.folders,
                            webdavTracks = listing.tracks,
                            error = null,
                        )
                    }
                }
                .onFailure { err ->
                    _serverBrowserState.update { it.copy(loading = false, error = err.message) }
                }
        }
    }

    fun searchInsideServer(query: String) {
        val server = _serverBrowserState.value.activeServer ?: return
        val clean = query.trim()
        serverSearchJob?.cancel()
        if (clean.isEmpty()) {
            _serverBrowserState.update { it.copy(serverSearchQuery = "", serverSearchResult = null) }
            return
        }
        _serverBrowserState.update { it.copy(serverSearchQuery = query, loading = true, error = null) }
        serverSearchJob = scope.launch(ioDispatcher) {
            delay(250L)
            if (server.kind == AndroidServerKind.SMB) {
                runSuspendCatching { SmbClient.searchTracks(server, clean) }
                    .onSuccess { res ->
                        _serverBrowserState.update { it.copy(loading = false, serverSearchResult = res, error = null) }
                    }
                    .onFailure { err ->
                        _serverBrowserState.update { it.copy(loading = false, error = err.message) }
                    }
                return@launch
            }
            val engine = engineProvider() ?: run {
                _serverBrowserState.update { it.copy(loading = false, error = engineUnavailableMessage()) }
                return@launch
            }
            runSuspendCatching { engine.searchServer(server.id, clean, 40u) }
                .onSuccess { res ->
                    _serverBrowserState.update { it.copy(loading = false, serverSearchResult = res, error = null) }
                }
                .onFailure { err ->
                    _serverBrowserState.update { it.copy(loading = false, error = err.message) }
                }
        }
    }

    fun openServerAlbum(card: AndroidHomeCard) {
        libraryActionsPort.openServerAlbumById(
            card.id,
            card.title,
            card.subtitle,
            card.thumbnailUrl,
            null,
        )
    }

    fun clearAllJobs() {
        localScanJob?.cancel()
        localScanJob = null
        serverBrowseJob?.cancel()
        serverBrowseJob = null
        serverTestJob?.cancel()
        serverTestJob = null
        serverSearchJob?.cancel()
        serverSearchJob = null
        serverHealthJobs.values.forEach { it.cancel() }
        serverHealthJobs.clear()
        serverSpeedJobs.values.forEach { it.cancel() }
        serverSpeedJobs.clear()
        serverRescanJobs.values.forEach { it.cancel() }
        serverRescanJobs.clear()
    }
}
