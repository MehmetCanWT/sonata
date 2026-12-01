/*
 * Domain controller owning SonataAndroidEngine deferred initialization,
 * YouTube Music cookie sign-in/sign-out lifecycle, and AuthUiState.
 */
package dev.sonata.android.viewmodel

import android.webkit.CookieManager
import dev.sonata.android.data.SonataEngineGateway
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

internal class AuthAndEngineController(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val stringsProvider: () -> SonataStrings,
    private val statusEmitter: (String) -> Unit,
    private val onEnsureBootstrap: () -> Unit,
    private val onSignedInClearedAndReady: suspend (engine: SonataEngineGateway, profile: AndroidAccountProfile?) -> Unit,
    private val onSignedOutClearedAndReady: suspend () -> Unit,
    private val onDismissLoginSheet: () -> Unit,
) {
    private val engineLock = Any()
    @Volatile
    private var engineDeferred = CompletableDeferred<SonataEngineGateway>()
    @Volatile
    var engineInitFailed: Boolean = false
        private set
    @Volatile
    private var bootstrapRunning: Boolean = false

    internal val _authState = MutableStateFlow(AuthUiState())
    val authState: StateFlow<AuthUiState> = _authState.asStateFlow()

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

    suspend fun requireEngineOrNull(): SonataEngineGateway? {
        val deferred = synchronized(engineLock) { engineDeferred }
        return runSuspendCatching { deferred.await() }.getOrNull()
    }

    fun engineUnavailableMessage(): String {
        val s = stringsProvider()
        return s.engineInitErrorStatus(s.retry)
    }

    fun updateAuthInitialized(
        signedIn: Boolean,
        accountProfile: AndroidAccountProfile? = _authState.value.accountProfile,
    ) {
        _authState.update {
            it.copy(
                authInitialized = true,
                signedIn = signedIn,
                accountProfile = accountProfile ?: it.accountProfile,
            )
        }
    }

    fun updateProfileIfChanged(signedIn: Boolean, profile: AndroidAccountProfile?) {
        if (profile != null && profile != _authState.value.accountProfile) {
            _authState.update { it.copy(signedIn = signedIn, accountProfile = profile) }
        }
    }

    fun setSignedOutPersonalOnly() {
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
            val engine = requireEngineOrNull() ?: run {
                val msg = engineUnavailableMessage()
                _authState.update { it.copy(loginSubmitting = false, loginError = msg) }
                statusEmitter(msg)
                return@launch
            }
            runSuspendCatching {
                engine to engine.setYtmCookieHeader(cookieHeader)
            }.onSuccess { (eng, profile) ->
                onDismissLoginSheet()
                _authState.update {
                    it.copy(
                        loginSubmitting = false,
                        authInitialized = true,
                        signedIn = true,
                        accountProfile = profile,
                    )
                }
                statusEmitter(profile?.let { p -> s.signedInAsStatus(p.name) } ?: s.signedInYtmStatus)
                onSignedInClearedAndReady(eng, profile)
                if (profile == null) {
                    scope.launch(ioDispatcher) {
                        val fetched = runSuspendCatching { eng.getAccountProfile() }.getOrNull()
                        if (fetched != null) {
                            _authState.update { state ->
                                if (!state.signedIn) state else state.copy(accountProfile = fetched)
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
        scope.launch(ioDispatcher) {
            val engine = requireEngineOrNull() ?: run {
                statusEmitter(engineUnavailableMessage())
                return@launch
            }
            runSuspendCatching { engine.signOut() }
            if (runCatching { engine.isSignedIn() }.getOrDefault(false)) {
                statusEmitter(stringsProvider().ytmSignOutFailed)
                return@launch
            }
            withContext(mainDispatcher) {
                runCatching {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies(null)
                    cm.flush()
                }
            }
            _authState.update {
                it.copy(
                    authInitialized = true,
                    signedIn = false,
                    accountProfile = null,
                )
            }
            statusEmitter(stringsProvider().signedOutStatus)
            onSignedOutClearedAndReady()
        }
    }
}
