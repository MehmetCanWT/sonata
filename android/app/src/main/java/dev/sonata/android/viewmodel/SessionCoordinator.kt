/*
 * Explicit cross-slice session & lifecycle coordinator replacing direct sibling _state/cache
 * mutations in SonataViewModel across auth sign-in/out, provider switches, personal-only mode,
 * language changes, and bootstrap failures.
 */
package dev.sonata.android.viewmodel

import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.runSuspendCatching
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidActiveProviderState

internal interface SessionAuthTarget {
    fun updateProfileIfChanged(signedIn: Boolean, profile: AndroidAccountProfile?)
    fun setSignedOutPersonalOnly()
}

internal interface SessionPlaybackTarget {
    fun handleAuthChangeDropGuestPlayback(isSignOut: Boolean)
    fun onPersonalOnlyModeActivated()
    fun clearStreamCache()
}

internal interface SessionLibraryTarget {
    fun clearSessionCachesAndState(isSignOut: Boolean)
    fun restoreLocalLastPlayedHistory(signedIn: Boolean, providerKey: String)
    fun refreshListeningHistory()
    fun applyPersonalOnlyLibraryClear()
    fun restoreHistoryOnPersonalOnlyDisabled()
    fun onLanguageChanged()
    fun resetRemotePlaylistsToLocalOnly()
}

internal interface SessionSearchExploreTarget {
    fun resetOnAuthChange()
    fun hydrateFromSwrCacheIfEmpty()
    fun refreshHomeAndExploreRateLimited(
        forceManual: Boolean = false,
        showBlockingSpinner: Boolean = false,
        forceBypassCooldown: Boolean = false,
    )
    fun refreshRadioRateLimited(forceManual: Boolean = false)
    fun cancelJobsOnPersonalOnly()
    fun invalidateFeedCooldowns()
    fun clearSwrCaches()
    fun loadHome(forceRefresh: Boolean = false)
    fun markHomeLoadingStopped()
}

internal interface SessionSourcesTarget {
    fun scanLocalMusic()
}

internal class SessionCoordinator(
    private val authProvider: () -> SessionAuthTarget,
    private val playbackProvider: () -> SessionPlaybackTarget,
    private val libraryProvider: () -> SessionLibraryTarget,
    private val searchExploreProvider: () -> SessionSearchExploreTarget,
    private val sourcesProvider: () -> SessionSourcesTarget,
    private val emitStatus: (String) -> Unit,
) {
    suspend fun onSignedIn(catalogAuth: CatalogAuthGateway, profile: AndroidAccountProfile?) {
        playbackProvider().handleAuthChangeDropGuestPlayback(isSignOut = false)
        libraryProvider().clearSessionCachesAndState(isSignOut = false)
        val searchExplore = searchExploreProvider()
        searchExplore.resetOnAuthChange()
        searchExplore.refreshHomeAndExploreRateLimited(
            forceManual = true,
            showBlockingSpinner = true,
            forceBypassCooldown = true,
        )
        searchExplore.refreshRadioRateLimited(forceManual = true)
        libraryProvider().refreshListeningHistory()
        if (profile == null) {
            val fetched = runSuspendCatching { catalogAuth.getAccountProfile() }.getOrNull()
            authProvider().updateProfileIfChanged(signedIn = true, profile = fetched)
        }
    }

    fun onSignedOut() {
        playbackProvider().handleAuthChangeDropGuestPlayback(isSignOut = true)
        libraryProvider().clearSessionCachesAndState(isSignOut = true)
        val searchExplore = searchExploreProvider()
        searchExplore.resetOnAuthChange()
        searchExplore.refreshHomeAndExploreRateLimited(
            forceManual = true,
            showBlockingSpinner = false,
            forceBypassCooldown = true,
        )
        searchExplore.refreshRadioRateLimited(forceManual = true)
    }

    fun onActiveProviderChanged(state: AndroidActiveProviderState) {
        val activeKey = state.activeProvider.toKey()
        val activeSignedIn = state.accounts.firstOrNull { it.provider == state.activeProvider }?.signedIn == true
        val library = libraryProvider()
        library.clearSessionCachesAndState(isSignOut = !activeSignedIn)
        library.restoreLocalLastPlayedHistory(activeSignedIn, activeKey)
        val searchExplore = searchExploreProvider()
        searchExplore.resetOnAuthChange()
        searchExplore.hydrateFromSwrCacheIfEmpty()
        searchExplore.refreshHomeAndExploreRateLimited(
            forceManual = true,
            showBlockingSpinner = true,
            forceBypassCooldown = true,
        )
        searchExplore.refreshRadioRateLimited(forceManual = true)
        if (activeSignedIn && state.capabilities.supportsRemoteHistory) {
            library.refreshListeningHistory()
        }
    }

    fun onPersonalOnlyModeChanged(enabled: Boolean, personalOnlyBadge: String) {
        val searchExplore = searchExploreProvider()
        if (enabled) {
            searchExplore.cancelJobsOnPersonalOnly()
            playbackProvider().onPersonalOnlyModeActivated()
            libraryProvider().applyPersonalOnlyLibraryClear()
            emitStatus(personalOnlyBadge)
            sourcesProvider().scanLocalMusic()
        } else {
            searchExplore.invalidateFeedCooldowns()
            libraryProvider().restoreHistoryOnPersonalOnlyDisabled()
            searchExplore.loadHome(forceRefresh = true)
            searchExplore.refreshRadioRateLimited(forceManual = true)
        }
    }

    fun prepareLanguageChange() {
        val searchExplore = searchExploreProvider()
        searchExplore.clearSwrCaches()
        libraryProvider().onLanguageChanged()
        playbackProvider().clearStreamCache()
        searchExplore.invalidateFeedCooldowns()
    }

    suspend fun onLanguageChanged(effectiveLang: String, catalogAuth: CatalogAuthGateway?) {
        prepareLanguageChange()
        if (catalogAuth != null) {
            runSuspendCatching { catalogAuth.setLanguage(effectiveLang) }
            searchExploreProvider().loadHome(forceRefresh = true)
        }
    }

    fun onPersonalOnlyFeedCleared() {
        authProvider().setSignedOutPersonalOnly()
        libraryProvider().resetRemotePlaylistsToLocalOnly()
    }

    fun onBootstrapFailed() {
        searchExploreProvider().markHomeLoadingStopped()
    }
}
