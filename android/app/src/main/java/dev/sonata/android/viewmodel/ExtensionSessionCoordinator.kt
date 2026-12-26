/*
 * Deep typed coordinator owning extension session lifecycle, foreground/network maintenance,
 * interactive verification challenges, browser grant exchange, and extension management state.
 */
package dev.sonata.android.viewmodel

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.emptyExtensionsSnapshot
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.components.extensionCallbackMatchesChallenge
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.sonata_android.AndroidExtensionActionResult
import uniffi.sonata_android.AndroidExtensionCatalog
import uniffi.sonata_android.AndroidExtensionLogEntry
import uniffi.sonata_android.AndroidExtensionRoleKind
import uniffi.sonata_android.AndroidExtensionRoles
import uniffi.sonata_android.AndroidExtensionSettingEntry
import uniffi.sonata_android.AndroidExtensionSettingValue
import uniffi.sonata_android.AndroidExtensionsSnapshot
import uniffi.sonata_android.AndroidInstalledExtension
import uniffi.sonata_android.AndroidPendingExtensionVerification
import uniffi.sonata_android.AndroidTrack

interface ExtensionNetworkMonitor {
    fun isOnline(): Boolean
    fun observeReconnections(): Flow<Unit>
}

internal class AndroidExtensionNetworkMonitor(
    context: Context,
) : ExtensionNetworkMonitor {
    private val connectivity =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun onlineNetwork(): Network? = connectivity.activeNetwork?.takeIf {
        connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    override fun isOnline(): Boolean = onlineNetwork() != null

    override fun observeReconnections(): Flow<Unit> = callbackFlow {
        val initial = onlineNetwork()
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var validated: Network? = initial

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    if (validated == network) validated = null
                } else if (validated != network) {
                    validated = network
                    trySend(Unit)
                }
            }

            override fun onLost(network: Network) {
                if (validated == network) validated = null
            }
        }
        val registered = runCatching { connectivity.registerDefaultNetworkCallback(callback) }.isSuccess
        awaitClose {
            if (registered) dev.sonata.android.data.runCatchingUnit { connectivity.unregisterNetworkCallback(callback) }
        }
    }
}

data class PendingExtensionVerificationUi(
    val extensionId: String,
    val authUrl: String,
    val retryTrack: AndroidTrack?,
    val retrySearch: Boolean = false,
    val trySilently: Boolean = true,
    val userInitiated: Boolean = false,
    val networkRevision: Long = 0L,
    val playbackGeneration: Long? = null,
)

internal fun AndroidExtensionSettingValue.asDisplayString(): String = when (this) {
    is AndroidExtensionSettingValue.String -> value
    is AndroidExtensionSettingValue.Bool -> value.toString()
    is AndroidExtensionSettingValue.Int -> value.toString()
    is AndroidExtensionSettingValue.Float -> value.toString()
    AndroidExtensionSettingValue.Null -> ""
}

internal fun AndroidInstalledExtension.settingDisplayValue(key: String): String? =
    settings.firstOrNull { it.key == key }?.value?.asDisplayString()

class ExtensionSessionCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val extensionsProvider: suspend () -> ExtensionsGateway?,
    private val networkMonitor: ExtensionNetworkMonitor,
    private val keepAliveScheduler: (Boolean) -> Unit,
    private val clockMs: () -> Long,
    private val verifiedStatusMessage: () -> String,
    private val verificationFailedStatusMessage: () -> String,
    private val onStatusMessage: (String) -> Unit,
    private val onClearStreamCache: () -> Unit,
    private val onRetryLosslessPlayback: () -> Unit,
    private val onRetryLosslessRepairs: () -> Unit,
    private val onRetrySearch: () -> Unit,
    private val onRetryTrackPlayback: (PendingExtensionVerificationUi) -> Unit,
    private val onClearWebSession: (String) -> Unit = {},
    private val callbackMatcher: (callback: String, authUrl: String) -> Boolean = ::extensionCallbackMatchesChallenge,
    private val maintenanceIntervalMs: Long = DEFAULT_MAINTENANCE_INTERVAL_MS,
) {
    private val _pendingVerification = MutableStateFlow<PendingExtensionVerificationUi?>(null)
    val pendingVerification: StateFlow<PendingExtensionVerificationUi?> =
        _pendingVerification.asStateFlow()

    private val _snapshot = MutableStateFlow(emptyExtensionsSnapshot())
    val snapshot: StateFlow<AndroidExtensionsSnapshot> = _snapshot.asStateFlow()

    private val _logs = MutableStateFlow<List<AndroidExtensionLogEntry>>(emptyList())
    val logs: StateFlow<List<AndroidExtensionLogEntry>> = _logs.asStateFlow()

    @Volatile private var verificationPausedUntilMs = 0L
    @Volatile private var grantExchangeInFlight = false
    private val verificationLock = Any()
    private val maintenanceWake = Channel<Unit>(Channel.CONFLATED)

    private suspend fun requireExtensions(): ExtensionsGateway =
        extensionsProvider() ?: error("Extensions engine unavailable")

    fun onAppForegrounded() {
        maintenanceWake.trySend(Unit)
    }

    fun requestVerification(extensionId: String, authUrl: String) {
        verificationPausedUntilMs = 0L
        offerVerification(
            PendingExtensionVerificationUi(
                extensionId = extensionId,
                authUrl = authUrl,
                retryTrack = null,
                trySilently = false,
                userInitiated = true,
            ),
        )
    }

    fun openInteractiveVerification() {
        verificationPausedUntilMs = 0L
        _pendingVerification.update { current ->
            current?.copy(trySilently = false, userInitiated = true)
        }
    }

    fun offerVerification(request: PendingExtensionVerificationUi) {
        synchronized(verificationLock) {
            if (!request.userInitiated &&
                (grantExchangeInFlight || clockMs() < verificationPausedUntilMs)
            ) return
            val current = _pendingVerification.value
            if (current == null) {
                _pendingVerification.value = request
            } else if (current.extensionId == request.extensionId) {
                _pendingVerification.value = current.copy(
                    retryTrack = request.retryTrack ?: current.retryTrack,
                    retrySearch = request.retrySearch || current.retrySearch,
                    trySilently = if (request.userInitiated) false else current.trySilently,
                    userInitiated = request.userInitiated || current.userInitiated,
                    playbackGeneration = request.playbackGeneration ?: current.playbackGeneration,
                )
            }
        }
    }

    fun dismissVerification() {
        verificationPausedUntilMs = clockMs() + DISMISS_COOLDOWN_MS
        _pendingVerification.value = null
    }

    suspend fun acceptBrowserGrant(callback: String) {
        val active = _pendingVerification.value
        if (active != null) {
            if (callbackMatcher(callback, active.authUrl)) {
                completeVerification(active.extensionId, active.authUrl, callback)
            }
            return
        }
        // On a cold return, match the persisted challenge before opening any WebView.
        val extensions = extensionsProvider() ?: return
        val installed = runSuspendCatching { extensions.extensionsSnapshot() }
            .getOrNull()
            ?.installed
            .orEmpty()
        for (ext in installed) {
            val url = ext.pendingAuthUrl.orEmpty()
            if (!ext.enabled || url.isBlank() || !callbackMatcher(callback, url)) continue
            offerVerification(PendingExtensionVerificationUi(ext.id, url, null))
            completeVerification(ext.id, url, callback)
            return
        }
    }

    suspend fun watchSessions() {
        val reconnectWake = Channel<Unit>(Channel.CONFLATED)
        coroutineScope {
            val monitorJob = launch {
                networkMonitor.observeReconnections().collect {
                    reconnectWake.trySend(Unit)
                }
            }
            try {
                while (currentCoroutineContext().isActive) {
                    if (networkMonitor.isOnline()) {
                        runSuspendCatching { maintainSessions() }
                    }
                    val networkReconnected = withTimeoutOrNull(maintenanceIntervalMs) {
                        select<Boolean> {
                            reconnectWake.onReceive { true }
                            maintenanceWake.onReceive { false }
                        }
                    }
                    if (networkReconnected == true) {
                        runSuspendCatching { reconnectPendingVerification() }
                    }
                }
            } finally {
                monitorJob.cancel()
                reconnectWake.close()
            }
        }
    }

    internal suspend fun reconnectPendingVerification() {
        val active = _pendingVerification.value ?: return
        val extensions = extensionsProvider() ?: return
        val pending = extensions.extensionsStartVerification(active.extensionId)
        val url = pending?.authUrl?.takeIf { it.isNotBlank() }
        _pendingVerification.update { current ->
            if (current == null || current.extensionId != active.extensionId || current.authUrl != active.authUrl) {
                current
            } else if (url == null) {
                null
            } else {
                current.copy(authUrl = url, networkRevision = current.networkRevision + 1)
            }
        }
    }

    internal suspend fun maintainSessions() {
        val extensions = extensionsProvider() ?: return
        val canOfferInteractive = synchronized(verificationLock) {
            _pendingVerification.value == null &&
                !grantExchangeInFlight &&
                clockMs() >= verificationPausedUntilMs
        }
        val report = runSuspendCatching {
            extensions.extensionsMaintainSessions(
                allowInteractive = true,
                canOfferInteractive = canOfferInteractive,
            )
        }.getOrNull() ?: return
        keepAliveScheduler(report.hasSignedSessionExtension)
        val pending = report.pendingVerification
        if (pending != null && pending.authUrl.isNotBlank() && _pendingVerification.value == null) {
            offerVerification(
                PendingExtensionVerificationUi(
                    extensionId = pending.extensionId,
                    authUrl = pending.authUrl,
                    retryTrack = null,
                ),
            )
        }
    }

    fun completeVerification(extensionId: String, authUrl: String, grantOrUrl: String) {
        val current = synchronized(verificationLock) {
            val pending = _pendingVerification.value ?: return
            if (pending.extensionId != extensionId || pending.authUrl != authUrl || grantExchangeInFlight) return
            grantExchangeInFlight = true
            _pendingVerification.value = null
            pending
        }
        scope.launch(ioDispatcher) {
            try {
                val extensions = extensionsProvider() ?: return@launch
                runSuspendCatching { extensions.extensionsCompleteGrant(current.extensionId, grantOrUrl) }
                    .onSuccess { updatedSnapshot ->
                        _snapshot.value = updatedSnapshot
                        verificationPausedUntilMs = 0L
                        keepAliveScheduler(
                            updatedSnapshot.installed.any { it.enabled && it.requiresSignedSession },
                        )
                        onStatusMessage(verifiedStatusMessage())
                        onClearStreamCache()
                        if (current.retryTrack == null) {
                            withContext(mainDispatcher) {
                                onRetryLosslessPlayback()
                            }
                        }
                        onRetryLosslessRepairs()
                        if (current.retrySearch) {
                            onRetrySearch()
                        }
                        if (current.retryTrack != null) {
                            withContext(mainDispatcher) {
                                onRetryTrackPlayback(current)
                            }
                        }
                        maintenanceWake.trySend(Unit)
                    }
                    .onFailure {
                        verificationPausedUntilMs = clockMs() + FAILED_EXCHANGE_COOLDOWN_MS
                        onStatusMessage(verificationFailedStatusMessage())
                    }
            } finally {
                grantExchangeInFlight = false
            }
        }
    }

    suspend fun refreshSnapshot(): Result<AndroidExtensionsSnapshot> = runSuspendCatching {
        val snap = requireExtensions().extensionsSnapshot()
        _snapshot.value = snap
        keepAliveScheduler(snap.installed.any { it.enabled && it.requiresSignedSession })
        snap
    }

    suspend fun refreshLogs(): Result<List<AndroidExtensionLogEntry>> = runSuspendCatching {
        val entries = requireExtensions().extensionsLogs()
        _logs.value = entries
        entries
    }

    suspend fun clearLogs(): Result<Unit> = runSuspendCatching {
        requireExtensions().extensionsClearLogs()
        _logs.value = emptyList()
    }

    suspend fun addRegistry(url: String, name: String? = null): Result<AndroidExtensionCatalog> =
        runSuspendCatching {
            val catalog = requireExtensions().extensionsAddRegistry(url, name)
            refreshSnapshot()
            catalog
        }

    suspend fun removeRegistry(url: String): Result<AndroidExtensionsSnapshot> =
        runSuspendCatching {
            val snap = requireExtensions().extensionsRemoveRegistry(url)
            _snapshot.value = snap
            snap
        }

    suspend fun fetchRegistry(url: String): Result<AndroidExtensionCatalog> =
        runSuspendCatching {
            requireExtensions().extensionsFetchRegistry(url)
        }

    suspend fun installFromRegistry(
        registryUrl: String,
        extId: String,
    ): Result<AndroidInstalledExtension> = runSuspendCatching {
        val installed = requireExtensions().extensionsInstallFromRegistry(registryUrl, extId)
        refreshSnapshot()
        installed
    }

    suspend fun installFromBytes(bytes: ByteArray): Result<AndroidInstalledExtension> =
        runSuspendCatching {
            val installed = requireExtensions().extensionsInstallFromBytes(bytes)
            refreshSnapshot()
            installed
        }

    suspend fun uninstall(extId: String): Result<AndroidExtensionsSnapshot> =
        runSuspendCatching {
            val snap = requireExtensions().extensionsUninstall(extId)
            onClearWebSession(extId)
            _snapshot.value = snap
            keepAliveScheduler(snap.installed.any { it.enabled && it.requiresSignedSession })
            snap
        }

    suspend fun updateConfig(
        extId: String,
        enabled: Boolean,
        roles: AndroidExtensionRoles,
        selectedQuality: String?,
        settings: List<AndroidExtensionSettingEntry>,
    ): Result<AndroidInstalledExtension> = runSuspendCatching {
        val updated = requireExtensions().extensionsUpdateConfig(
            extId = extId,
            enabled = enabled,
            roles = roles,
            selectedQuality = selectedQuality,
            settings = settings,
        )
        refreshSnapshot()
        updated
    }

    suspend fun setPriority(
        kind: AndroidExtensionRoleKind,
        orderedIds: List<String>,
    ): Result<AndroidExtensionsSnapshot> = runSuspendCatching {
        val snap = requireExtensions().extensionsSetPriority(kind, orderedIds)
        _snapshot.value = snap
        snap
    }

    suspend fun setAllowLocalNetwork(allow: Boolean): Result<AndroidExtensionsSnapshot> =
        runSuspendCatching {
            val snap = requireExtensions().extensionsSetAllowLocalNetwork(allow)
            _snapshot.value = snap
            snap
        }

    suspend fun runAction(extId: String, action: String): Result<AndroidExtensionActionResult> =
        runSuspendCatching {
            requireExtensions().extensionsRunAction(extId, action)
        }

    suspend fun startVerification(extId: String): Result<AndroidPendingExtensionVerification?> =
        runSuspendCatching {
            val pending = requireExtensions().extensionsStartVerification(extId)
            if (pending == null) {
                refreshSnapshot()
            }
            pending
        }

    suspend fun clearSession(extId: String): Result<AndroidExtensionsSnapshot> =
        runSuspendCatching {
            val snap = requireExtensions().extensionsClearSession(extId)
            onClearWebSession(extId)
            _snapshot.value = snap
            snap
        }

    companion object {
        const val DISMISS_COOLDOWN_MS = 1_800_000L
        const val FAILED_EXCHANGE_COOLDOWN_MS = 300_000L
        const val DEFAULT_MAINTENANCE_INTERVAL_MS = 60_000L
    }
}
