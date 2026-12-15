package dev.sonata.android

import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.viewmodel.AuthAndEngineController
import dev.sonata.android.viewmodel.NavigationUiPort
import dev.sonata.android.viewmodel.SessionAuthTarget
import dev.sonata.android.viewmodel.SessionCoordinator
import dev.sonata.android.viewmodel.SessionLibraryTarget
import dev.sonata.android.viewmodel.SessionPlaybackTarget
import dev.sonata.android.viewmodel.SessionSearchExploreTarget
import dev.sonata.android.viewmodel.SessionSourcesTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidAccountProfile
import uniffi.sonata_android.AndroidActiveProviderState
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidProviderAccountStatus
import uniffi.sonata_android.AndroidTrack

@OptIn(ExperimentalCoroutinesApi::class)
class SessionCoordinatorTest {

    private class RecordingPlaybackTarget : SessionPlaybackTarget {
        val log = mutableListOf<String>()
        override fun handleAuthChangeDropGuestPlayback(isSignOut: Boolean) {
            log += "dropGuest:signOut=$isSignOut"
        }
        override fun onPersonalOnlyModeActivated() {
            log += "personalOnly"
        }
        override fun clearStreamCache() {
            log += "clearStreamCache"
        }
    }

    private class RecordingLibraryTarget : SessionLibraryTarget {
        val log = mutableListOf<String>()
        override fun clearSessionCachesAndState(isSignOut: Boolean) {
            log += "clearSession:signOut=$isSignOut"
        }
        override fun restoreLocalLastPlayedHistory(signedIn: Boolean, providerKey: String) {
            log += "restoreHistory:signedIn=$signedIn,provider=$providerKey"
        }
        override fun refreshListeningHistory() {
            log += "refreshHistory"
        }
        override fun applyPersonalOnlyLibraryClear() {
            log += "applyPersonalOnlyClear"
        }
        override fun restoreHistoryOnPersonalOnlyDisabled() {
            log += "restoreHistoryPersonalDisabled"
        }
        override fun onLanguageChanged() {
            log += "langChanged"
        }
        override fun resetRemotePlaylistsToLocalOnly() {
            log += "resetRemotePlaylistsLocal"
        }
    }

    private class RecordingSearchExploreTarget : SessionSearchExploreTarget {
        val log = mutableListOf<String>()
        override fun resetOnAuthChange() {
            log += "resetOnAuth"
        }
        override fun hydrateFromSwrCacheIfEmpty() {
            log += "hydrateSwr"
        }
        override fun refreshHomeAndExploreRateLimited(
            forceManual: Boolean,
            showBlockingSpinner: Boolean,
            forceBypassCooldown: Boolean,
        ) {
            log += "refreshHome:manual=$forceManual,spinner=$showBlockingSpinner,bypass=$forceBypassCooldown"
        }
        override fun refreshRadioRateLimited(forceManual: Boolean) {
            log += "refreshRadio:manual=$forceManual"
        }
        override fun cancelJobsOnPersonalOnly() {
            log += "cancelJobsPersonalOnly"
        }
        override fun invalidateFeedCooldowns() {
            log += "invalidateCooldowns"
        }
        override fun clearSwrCaches() {
            log += "clearSwr"
        }
        override fun loadHome(forceRefresh: Boolean) {
            log += "loadHome:force=$forceRefresh"
        }
        override fun markHomeLoadingStopped() {
            log += "stopHomeLoading"
        }
    }

    private class RecordingSourcesTarget : SessionSourcesTarget {
        var scanCount = 0
        override fun scanLocalMusic() {
            scanCount += 1
        }
    }

    private class RecordingAuthTarget : SessionAuthTarget {
        val updates = mutableListOf<String>()
        override fun updateProfileIfChanged(signedIn: Boolean, profile: AndroidAccountProfile?) {
            updates += "profile:$signedIn:${profile?.name}"
        }
        override fun setSignedOutPersonalOnly() {
            updates += "signedOutPersonalOnly"
        }
    }

    private val noOpNav = object : NavigationUiPort {
        var loginDismissed = 0
        override fun dismissLoginSheet() { loginDismissed += 1 }
        override fun setShowServersSheet(visible: Boolean) = Unit
        override fun setShowStatsScreen(visible: Boolean) = Unit
        override fun setShowConnectSheet(visible: Boolean) = Unit
        override fun navigateToSearchTab() = Unit
        override fun requestExtensionVerification(
            extensionId: String,
            authUrl: String,
            retryTrack: AndroidTrack?,
            retrySearch: Boolean,
            playbackGeneration: Long?,
        ) = Unit
    }

    @Test
    fun activeProviderSwitch_resetsSessionRestoresHistoryAndRefreshesRemoteHistoryOnlyWhenSupported() = runTest {
        val playback = RecordingPlaybackTarget()
        val library = RecordingLibraryTarget()
        val search = RecordingSearchExploreTarget()
        val sources = RecordingSourcesTarget()
        val auth = RecordingAuthTarget()
        val statuses = mutableListOf<String>()

        val coordinator = SessionCoordinator(
            authProvider = { auth },
            playbackProvider = { playback },
            libraryProvider = { library },
            searchExploreProvider = { search },
            sourcesProvider = { sources },
            emitStatus = { statuses += it },
        )

        val tidalSignedInState = AndroidActiveProviderState(
            activeProvider = AndroidCatalogProvider.TIDAL,
            capabilities = dev.sonata.android.viewmodel.defaultCapabilitiesFor(AndroidCatalogProvider.TIDAL),
            accounts = listOf(
                AndroidProviderAccountStatus(AndroidCatalogProvider.YOU_TUBE_MUSIC, true, null),
                AndroidProviderAccountStatus(AndroidCatalogProvider.TIDAL, true, null),
            ),
        )
        coordinator.onActiveProviderChanged(tidalSignedInState)

        assertEquals(
            listOf("clearSession:signOut=false", "restoreHistory:signedIn=true,provider=tidal"),
            library.log,
        )
        assertEquals(
            listOf(
                "resetOnAuth",
                "hydrateSwr",
                "refreshHome:manual=true,spinner=true,bypass=true",
                "refreshRadio:manual=true",
            ),
            search.log,
        )
        assertFalse("Tidal does not support remote history", "refreshHistory" in library.log)

        library.log.clear()
        search.log.clear()

        val deezerSignedInState = AndroidActiveProviderState(
            activeProvider = AndroidCatalogProvider.DEEZER,
            capabilities = dev.sonata.android.viewmodel.defaultCapabilitiesFor(AndroidCatalogProvider.DEEZER),
            accounts = listOf(
                AndroidProviderAccountStatus(AndroidCatalogProvider.DEEZER, true, null),
            ),
        )
        coordinator.onActiveProviderChanged(deezerSignedInState)

        assertTrue("Deezer supports remote history", "refreshHistory" in library.log)
        assertEquals("restoreHistory:signedIn=true,provider=deezer", library.log[1])
    }

    @Test
    fun authControllerSignInAndSignOut_drivesSessionCoordinatorCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val playback = RecordingPlaybackTarget()
        val library = RecordingLibraryTarget()
        val search = RecordingSearchExploreTarget()
        val sources = RecordingSourcesTarget()
        val statuses = mutableListOf<String>()

        lateinit var coordinator: SessionCoordinator
        val authController = AuthAndEngineController(
            scope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            stringsProvider = { EnglishSonataStrings },
            statusEmitter = { statuses += it },
            onEnsureBootstrap = {},
            navigationPort = noOpNav,
            sessionCoordinatorProvider = { coordinator },
        )
        coordinator = SessionCoordinator(
            authProvider = { authController },
            playbackProvider = { playback },
            libraryProvider = { library },
            searchExploreProvider = { search },
            sourcesProvider = { sources },
            emitStatus = { statuses += it },
        )

        val deferred = authController.beginBootstrap()!!
        authController.markEngineReady(deferred, gateway)
        authController.markBootstrapFinished()

        authController.signInDeezerArl("fake_arl")
        advanceUntilIdle()

        assertTrue("state=${authController.authState.value} statuses=$statuses", authController.authState.value.signedIn)
        assertEquals(AndroidCatalogProvider.DEEZER, authController.authState.value.activeProvider)
        assertEquals(listOf("dropGuest:signOut=false"), playback.log)
        assertTrue("clearSession:signOut=false" in library.log)
        assertTrue("refreshHistory" in library.log)
        assertTrue("resetOnAuth" in search.log)

        playback.log.clear()
        library.log.clear()
        search.log.clear()

        authController.signOut()
        advanceUntilIdle()

        assertFalse(authController.authState.value.signedIn)
        assertEquals(listOf("dropGuest:signOut=true"), playback.log)
        assertEquals(listOf("clearSession:signOut=true"), library.log)
        assertEquals(
            listOf(
                "resetOnAuth",
                "refreshHome:manual=true,spinner=false,bypass=true",
                "refreshRadio:manual=true",
            ),
            search.log,
        )
    }

    @Test
    fun personalOnlyToggleAndLanguageChangeAndBootstrapFailure_coordinateAcrossSlices() = runTest {
        val gateway = FakeCatalogAuthGateway()
        val playback = RecordingPlaybackTarget()
        val library = RecordingLibraryTarget()
        val search = RecordingSearchExploreTarget()
        val sources = RecordingSourcesTarget()
        val auth = RecordingAuthTarget()
        val statuses = mutableListOf<String>()

        val coordinator = SessionCoordinator(
            authProvider = { auth },
            playbackProvider = { playback },
            libraryProvider = { library },
            searchExploreProvider = { search },
            sourcesProvider = { sources },
            emitStatus = { statuses += it },
        )

        coordinator.onPersonalOnlyModeChanged(enabled = true, personalOnlyBadge = "Personal Only")
        assertEquals(listOf("cancelJobsPersonalOnly"), search.log)
        assertEquals(listOf("personalOnly"), playback.log)
        assertEquals(listOf("applyPersonalOnlyClear"), library.log)
        assertEquals(1, sources.scanCount)
        assertEquals(listOf("Personal Only"), statuses)

        search.log.clear()
        library.log.clear()
        coordinator.onPersonalOnlyModeChanged(enabled = false, personalOnlyBadge = "Personal Only")
        assertEquals(
            listOf("invalidateCooldowns", "loadHome:force=true", "refreshRadio:manual=true"),
            search.log,
        )
        assertEquals(listOf("restoreHistoryPersonalDisabled"), library.log)

        search.log.clear()
        playback.log.clear()
        library.log.clear()
        coordinator.onLanguageChanged("tr", gateway)
        assertEquals(listOf("tr"), gateway.setLanguageCalls)
        assertEquals(listOf("clearSwr", "invalidateCooldowns", "loadHome:force=true"), search.log)
        assertEquals(listOf("langChanged"), library.log)
        assertEquals(listOf("clearStreamCache"), playback.log)

        search.log.clear()
        coordinator.onBootstrapFailed()
        assertEquals(listOf("stopHomeLoading"), search.log)

        coordinator.onPersonalOnlyFeedCleared()
        assertTrue("signedOutPersonalOnly" in auth.updates)
        assertTrue("resetRemotePlaylistsLocal" in library.log)
    }
}
