/*
 * Domain controller owning SonataAndroidEngine deferred initialization,
 * YouTube Music cookie sign-in/sign-out lifecycle, and AuthUiState.
 */
package dev.sonata.android.viewmodel

import android.webkit.CookieManager
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataEngineGateway
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidActiveProviderState
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidTidalDeviceAuthPollOutcome
import uniffi.sonata_android.AndroidTidalDeviceAuthSession
import uniffi.sonata_android.AndroidTidalPkceAuthStart

internal data class AuthUiSnapshot(
    val signedIn: Boolean = false,
    val activeProvider: AndroidCatalogProvider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
    val accountName: String = "",
    val accountAvatarUrl: String = "",
)

internal class AuthAndEngineController(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val stringsProvider: () -> SonataStrings,
    private val statusEmitter: (String) -> Unit,
    private val onEnsureBootstrap: () -> Unit,
    private val navigationPort: NavigationUiPort,
    private val sessionCoordinatorProvider: () -> SessionCoordinator,
    initialSnapshot: AuthUiSnapshot = AuthUiSnapshot(),
    private val onPersistSnapshot: (AuthUiSnapshot) -> Unit = {},
) : EngineAccess, SessionAuthTarget {
    private val engineLock = Any()
    @Volatile
    private var engineDeferred = CompletableDeferred<SonataEngineGateway>()
    @Volatile
    override var engineInitFailed: Boolean = false
        private set
    @Volatile
    private var bootstrapRunning: Boolean = false

    private val _authState = MutableStateFlow(
        AuthUiState(
            authInitialized = false,
            signedIn = initialSnapshot.signedIn,
            activeProvider = initialSnapshot.activeProvider,
            capabilities = defaultCapabilitiesFor(initialSnapshot.activeProvider),
            accountProfile = if (initialSnapshot.signedIn && initialSnapshot.accountName.isNotBlank()) {
                AndroidAccountProfile(
                    name = initialSnapshot.accountName,
                    email = null,
                    handle = null,
                    avatarUrl = initialSnapshot.accountAvatarUrl.takeIf { it.isNotBlank() },
                )
            } else {
                null
            },
        ),
    )
    val authState: StateFlow<AuthUiState> = _authState.asStateFlow()

    private fun persistCurrentAuthSnapshot(state: AuthUiState) {
        onPersistSnapshot(
            AuthUiSnapshot(
                signedIn = state.signedIn,
                activeProvider = state.activeProvider,
                accountName = state.accountProfile?.name.orEmpty(),
                accountAvatarUrl = state.accountProfile?.avatarUrl.orEmpty(),
            ),
        )
    }

    override fun ensureBootstrapIfNeeded() = onEnsureBootstrap()

    fun beginBootstrap(): CompletableDeferred<SonataEngineGateway>? {
        return synchronized(engineLock) {
            if (bootstrapRunning) return null
            bootstrapRunning = true
            if (engineDeferred.isCompleted || engineDeferred.isCancelled) {
                engineDeferred = CompletableDeferred()
            }
            engineInitFailed = false
            engineDeferred
        }
    }

    fun markEngineReady(deferred: CompletableDeferred<SonataEngineGateway>, engine: SonataEngineGateway) {
        synchronized(engineLock) {
            deferred.complete(engine)
        }
        SonataThumbnailInterceptor.onEngineReady()
    }

    fun markBootstrapFailed(deferred: CompletableDeferred<SonataEngineGateway>, err: Throwable) {
        synchronized(engineLock) {
            engineInitFailed = true
            bootstrapRunning = false
            deferred.completeExceptionally(IllegalStateException("Engine initialization failed", err))
        }
        val errMsg = engineUnavailableMessage()
        _authState.update {
            it.copy(
                authInitialized = true,
                loginSubmitting = false,
                loginError = errMsg,
            )
        }
        statusEmitter(errMsg)
    }

    fun markBootstrapFinished() {
        synchronized(engineLock) {
            bootstrapRunning = false
        }
    }

    fun shouldRestartBootstrap(): Boolean = synchronized(engineLock) {
        !bootstrapRunning && (engineInitFailed || engineDeferred.isCancelled)
    }

    private suspend fun requireCompositeOrNull(): SonataEngineGateway? {
        val deferred = synchronized(engineLock) { engineDeferred }
        return runSuspendCatching { deferred.await() }.getOrNull()
    }

    override suspend fun requireCatalogAuthOrNull(): CatalogAuthGateway? = requireCompositeOrNull()
    override suspend fun requireMediaStreamOrNull(): MediaStreamGateway? = requireCompositeOrNull()
    override suspend fun requireServersOrNull(): ServersGateway? = requireCompositeOrNull()
    override suspend fun requirePersonalStatsOrNull(): PersonalStatsGateway? = requireCompositeOrNull()
    override suspend fun requireAutomixOrNull(): AutomixGateway? = requireCompositeOrNull()
    override suspend fun requireExtensionsOrNull(): ExtensionsGateway? = requireCompositeOrNull()

    override fun engineUnavailableMessage(): String {
        val s = stringsProvider()
        return s.engineInitErrorStatus(s.retry)
    }

    fun updateAuthInitialized(
        signedIn: Boolean,
        accountProfile: AndroidAccountProfile? = _authState.value.accountProfile,
        providerState: AndroidActiveProviderState? = null,
    ) {
        _authState.update { state ->
            val active = providerState?.activeProvider ?: state.activeProvider
            val caps = providerState?.capabilities ?: defaultCapabilitiesFor(active)
            val accounts = providerState?.accounts ?: state.providerAccounts
            val activeProfile = accountProfile
                ?: accounts.firstOrNull { it.provider == active }?.profile
                ?: if (signedIn) state.accountProfile else null
            state.copy(
                authInitialized = true,
                signedIn = signedIn,
                accountProfile = activeProfile,
                activeProvider = active,
                providerAccounts = accounts,
                capabilities = caps,
            )
        }
        persistCurrentAuthSnapshot(_authState.value)
    }

    fun applyProviderState(providerState: AndroidActiveProviderState) {
        val activeAccount = providerState.accounts.firstOrNull { it.provider == providerState.activeProvider }
        _authState.update { state ->
            state.copy(
                authInitialized = true,
                signedIn = activeAccount?.signedIn == true,
                accountProfile = activeAccount?.profile ?: if (activeAccount?.signedIn == true) state.accountProfile else null,
                activeProvider = providerState.activeProvider,
                providerAccounts = providerState.accounts,
                capabilities = providerState.capabilities,
            )
        }
        persistCurrentAuthSnapshot(_authState.value)
    }

    fun setLoginSheetProvider(provider: AndroidCatalogProvider) {
        _authState.update { it.copy(loginSheetProvider = provider, loginError = null) }
    }

    fun switchActiveProvider(provider: AndroidCatalogProvider) {
        if (_authState.value.activeProvider == provider) return
        onEnsureBootstrap()
        scope.launch(ioDispatcher) {
            val engine = requireCatalogAuthOrNull() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            runSuspendCatching { engine.setActiveProvider(provider) }
                .onSuccess { nextState ->
                    applyProviderState(nextState)
                    statusEmitter(provider.displayName())
                    sessionCoordinatorProvider().onActiveProviderChanged(nextState)
                }
                .onFailure { err ->
                    statusEmitter(err.message?.takeIf { it.isNotBlank() } ?: engineUnavailableMessage())
                }
        }
    }

    fun startTidalPkceAuth(
        onReady: (AndroidTidalPkceAuthStart) -> Unit,
        onError: (String) -> Unit,
    ) {
        onEnsureBootstrap()
        scope.launch(ioDispatcher) {
            val engine = requireCatalogAuthOrNull() ?: run {
                withContext(mainDispatcher) { onError(engineUnavailableMessage()) }
                return@launch
            }
            runSuspendCatching { engine.startTidalPkceAuth() }
                .onSuccess { start -> withContext(mainDispatcher) { onReady(start) } }
                .onFailure { err ->
                    withContext(mainDispatcher) {
                        onError(err.message?.takeIf { it.isNotBlank() } ?: stringsProvider().providerAuthStartFailed("Tidal"))
                    }
                }
        }
    }

    fun completeTidalPkceAuth(
        redirectUrlOrCode: String,
        codeVerifier: String,
        clientUniqueKey: String,
    ) {
        if (_authState.value.loginSubmitting) return
        onEnsureBootstrap()
        _authState.update { it.copy(loginSubmitting = true, loginError = null) }
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            val engine = requireCatalogAuthOrNull() ?: run {
                val msg = engineUnavailableMessage()
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
                return@launch
            }
            runSuspendCatching {
                val profile = engine.completeTidalPkceAuth(redirectUrlOrCode, codeVerifier, clientUniqueKey)
                val state = engine.getActiveProviderState()
                Triple(engine, profile, state)
            }.onSuccess { (eng, profile, state) ->
                applyProviderState(state)
                _authState.update {
                    it.copy(
                        loginSubmitting = false,
                        signedIn = true,
                        accountProfile = profile,
                    )
                }
                navigationPort.dismissLoginSheet()
                statusEmitter(s.signedInAsStatus(profile.name))
                sessionCoordinatorProvider().onSignedIn(eng, profile)
            }.onFailure { err ->
                val msg = err.message?.takeIf { it.isNotBlank() } ?: s.providerAuthFailed("Tidal")
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
            }
        }
    }

    fun startTidalDeviceAuth(
        onSession: (AndroidTidalDeviceAuthSession) -> Unit,
        onError: (String) -> Unit,
    ) {
        onEnsureBootstrap()
        scope.launch(ioDispatcher) {
            val engine = requireCatalogAuthOrNull() ?: run {
                withContext(mainDispatcher) { onError(engineUnavailableMessage()) }
                return@launch
            }
            runSuspendCatching { engine.startTidalDeviceAuth() }
                .onSuccess { session -> withContext(mainDispatcher) { onSession(session) } }
                .onFailure { err ->
                    withContext(mainDispatcher) {
                        onError(err.message?.takeIf { it.isNotBlank() } ?: stringsProvider().providerAuthDeviceStartFailed("Tidal"))
                    }
                }
        }
    }

    suspend fun pollTidalDeviceAuthOnce(deviceCode: String): AndroidTidalDeviceAuthPollOutcome? {
        val engine = requireCatalogAuthOrNull() ?: return null
        val outcome = runSuspendCatching { engine.pollTidalDeviceAuth(deviceCode) }.getOrNull() ?: return null
        if (outcome is AndroidTidalDeviceAuthPollOutcome.Authorized) {
            val state = runCatching { engine.getActiveProviderState() }.getOrNull()
            if (state != null) {
                applyProviderState(state)
            }
            _authState.update {
                it.copy(
                    loginSubmitting = false,
                    authInitialized = true,
                    signedIn = true,
                    accountProfile = outcome.profile,
                )
            }
            navigationPort.dismissLoginSheet()
            statusEmitter(stringsProvider().signedInAsStatus(outcome.profile.name))
            sessionCoordinatorProvider().onSignedIn(engine, outcome.profile)
        }
        return outcome
    }

    fun signInQobuzCredentials(emailOrUsername: String, password: String) {
        if (_authState.value.loginSubmitting) return
        onEnsureBootstrap()
        _authState.update { it.copy(loginSubmitting = true, loginError = null) }
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            val engine = requireCatalogAuthOrNull() ?: run {
                val msg = engineUnavailableMessage()
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
                return@launch
            }
            runSuspendCatching {
                val profile = engine.signInQobuzCredentials(emailOrUsername, password)
                val state = engine.getActiveProviderState()
                Triple(engine, profile, state)
            }.onSuccess { (eng, profile, state) ->
                applyProviderState(state)
                _authState.update {
                    it.copy(
                        loginSubmitting = false,
                        signedIn = true,
                        accountProfile = profile,
                    )
                }
                navigationPort.dismissLoginSheet()
                statusEmitter(s.signedInAsStatus(profile.name))
                sessionCoordinatorProvider().onSignedIn(eng, profile)
            }.onFailure { err ->
                val msg = err.message?.takeIf { it.isNotBlank() } ?: s.providerAuthFailed("Qobuz")
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
            }
        }
    }

    fun signInQobuzToken(userAuthToken: String) {
        if (_authState.value.loginSubmitting) return
        onEnsureBootstrap()
        _authState.update { it.copy(loginSubmitting = true, loginError = null) }
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            val engine = requireCatalogAuthOrNull() ?: run {
                val msg = engineUnavailableMessage()
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
                return@launch
            }
            runSuspendCatching {
                val profile = engine.signInQobuzToken(userAuthToken)
                val state = engine.getActiveProviderState()
                Triple(engine, profile, state)
            }.onSuccess { (eng, profile, state) ->
                applyProviderState(state)
                _authState.update {
                    it.copy(
                        loginSubmitting = false,
                        signedIn = true,
                        accountProfile = profile,
                    )
                }
                navigationPort.dismissLoginSheet()
                statusEmitter(s.signedInAsStatus(profile.name))
                sessionCoordinatorProvider().onSignedIn(eng, profile)
            }.onFailure { err ->
                val msg = err.message?.takeIf { it.isNotBlank() } ?: s.providerAuthTokenFailed("Qobuz")
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
            }
        }
    }

    fun signInDeezerArl(arl: String) {
        if (_authState.value.loginSubmitting) return
        onEnsureBootstrap()
        _authState.update { it.copy(loginSubmitting = true, loginError = null) }
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            val engine = requireCatalogAuthOrNull() ?: run {
                val msg = engineUnavailableMessage()
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
                return@launch
            }
            runSuspendCatching {
                val profile = engine.signInDeezerArl(arl)
                val state = engine.getActiveProviderState()
                Triple(engine, profile, state)
            }.onSuccess { (eng, profile, state) ->
                applyProviderState(state)
                _authState.update {
                    it.copy(
                        loginSubmitting = false,
                        signedIn = true,
                        accountProfile = profile,
                    )
                }
                navigationPort.dismissLoginSheet()
                statusEmitter(s.signedInAsStatus(profile.name))
                sessionCoordinatorProvider().onSignedIn(eng, profile)
            }.onFailure { err ->
                val msg = err.message?.takeIf { it.isNotBlank() } ?: s.providerAuthFailed("Deezer")
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
            }
        }
    }

    fun signOutProvider(provider: AndroidCatalogProvider) {
        scope.launch(ioDispatcher) {
            val engine = requireCatalogAuthOrNull() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            val wasActive = _authState.value.activeProvider == provider
            val nextState = runSuspendCatching { engine.signOutProvider(provider) }.getOrNull()
            if (provider == AndroidCatalogProvider.YOU_TUBE_MUSIC) {
                withContext(mainDispatcher) {
                    runCatching {
                        dev.sonata.android.clearYtMusicWebViewCookies()
                    }
                }
            } else if (provider == AndroidCatalogProvider.DEEZER) {
                withContext(mainDispatcher) {
                    runCatching {
                        dev.sonata.android.ui.screens.clearDeezerWebViewSession()
                    }
                }
            } else if (provider == AndroidCatalogProvider.TIDAL) {
                withContext(mainDispatcher) {
                    runCatching {
                        dev.sonata.android.ui.screens.clearTidalWebViewSession()
                    }
                }
            } else if (provider == AndroidCatalogProvider.QOBUZ) {
                withContext(mainDispatcher) {
                    runCatching {
                        dev.sonata.android.ui.screens.clearQobuzWebViewSession()
                    }
                }
            }
            if (nextState != null) {
                applyProviderState(nextState)
            } else if (wasActive) {
                _authState.update { it.copy(signedIn = false, accountProfile = null) }
                persistCurrentAuthSnapshot(_authState.value)
            }
            statusEmitter(stringsProvider().signedOutStatus)
            if (wasActive) {
                sessionCoordinatorProvider().onSignedOut()
            }
        }
    }

    override fun updateProfileIfChanged(signedIn: Boolean, profile: AndroidAccountProfile?) {
        if (profile != null && profile != _authState.value.accountProfile) {
            _authState.update { it.copy(signedIn = signedIn, accountProfile = profile) }
        }
    }

    override fun setSignedOutPersonalOnly() {
        _authState.update { it.copy(authInitialized = true) }
    }

    fun clearLoginError() {
        _authState.update { it.copy(loginError = null) }
    }

    fun completeLogin(cookieHeader: String) {
        if (_authState.value.loginSubmitting) return
        onEnsureBootstrap()
        _authState.update { it.copy(loginSubmitting = true, loginError = null) }
        scope.launch(ioDispatcher) {
            val s = stringsProvider()
            statusEmitter(s.signingInYtmStatus)
            val engine = requireCatalogAuthOrNull() ?: run {
                val msg = engineUnavailableMessage()
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
                return@launch
            }
            runSuspendCatching {
                val profile = engine.setYtmCookieHeader(cookieHeader)
                val state = engine.getActiveProviderState()
                Triple(engine, profile, state)
            }.onSuccess { (eng, profile, state) ->
                applyProviderState(state)
                _authState.update {
                    it.copy(
                        loginSubmitting = false,
                        authInitialized = true,
                        signedIn = true,
                        accountProfile = profile ?: it.accountProfile,
                    )
                }
                navigationPort.dismissLoginSheet()
                statusEmitter(profile?.let { p -> s.signedInAsStatus(p.name) } ?: s.signedInYtmStatus)
                sessionCoordinatorProvider().onSignedIn(eng, profile)
                if (profile == null) {
                    scope.launch(ioDispatcher) {
                        val fetched = runSuspendCatching { eng.getAccountProfile() }.getOrNull()
                        if (fetched != null) {
                            val refreshedState = runCatching { eng.getActiveProviderState() }.getOrNull()
                            _authState.update { current ->
                                if (!current.signedIn) current else current.copy(
                                    accountProfile = fetched,
                                    providerAccounts = refreshedState?.accounts ?: current.providerAccounts,
                                )
                            }
                            if (_authState.value.signedIn) {
                                statusEmitter(stringsProvider().signedInAsStatus(fetched.name))
                            }
                        }
                    }
                }
            }.onFailure {
                _authState.update { it.copy(loginSubmitting = false, loginError = s.ytmSaveFailed) }
                statusEmitter(s.ytmSaveFailed)
            }
        }
    }

    fun signOut() {
        signOutProvider(_authState.value.activeProvider)
    }
}
