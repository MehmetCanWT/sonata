package dev.sonata.android

import dev.sonata.android.data.AppLanguage
import dev.sonata.android.ui.i18n.resolveSonataStrings
import dev.sonata.android.ui.screens.extractDeezerArlCookie
import dev.sonata.android.ui.screens.isDeezerAccountOrHomeUrl
import dev.sonata.android.ui.screens.isDeezerExpiredArlError
import dev.sonata.android.viewmodel.AuthAndEngineController
import dev.sonata.android.viewmodel.AuthUiSnapshot
import dev.sonata.android.viewmodel.NavigationUiPort
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidCatalogProvider

class DeezerAuthRecoveryTest {
    @Test
    fun extractDeezerArlCookieParsesValidTokenAndRejectsShort() {
        val token = "a".repeat(64)
        assertEquals(token, extractDeezerArlCookie("foo=bar; arl=$token; sid=123"))
        assertNull(extractDeezerArlCookie("arl=too_short; sid=123"))
        assertNull(extractDeezerArlCookie(""))
    }

    @Test
    fun isDeezerAccountOrHomeUrlDistinguishesLoginFromHome() {
        assertTrue(isDeezerAccountOrHomeUrl("https://www.deezer.com/"))
        assertTrue(isDeezerAccountOrHomeUrl("https://www.deezer.com/tr/"))
        assertTrue(isDeezerAccountOrHomeUrl("https://account.deezer.com/en/profile"))
        assertFalse(isDeezerAccountOrHomeUrl("https://www.deezer.com/login"))
        assertFalse(isDeezerAccountOrHomeUrl("https://account.deezer.com/en/login/"))
        assertFalse(isDeezerAccountOrHomeUrl("https://example.com/"))
    }

    @Test
    fun expiredArlDetectorRecognizesLocalizedMessages() {
        assertTrue(isDeezerExpiredArlError("Invalid or expired Deezer ARL session"))
        assertTrue(isDeezerExpiredArlError("Deezer oturum süresi doldu"))
        assertTrue(isDeezerExpiredArlError("Сессия истекла"))
        assertFalse(isDeezerExpiredArlError("Network timeout"))
    }

    @Test
    fun authControllerSeedsFromSnapshotAndPersistsUpdates() {
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        var persisted: AuthUiSnapshot? = null
        val nav = object : NavigationUiPort {
            override fun dismissLoginSheet() = Unit
            override fun setShowServersSheet(visible: Boolean) = Unit
            override fun setShowStatsScreen(visible: Boolean) = Unit
            override fun navigateToSearchTab() = Unit
            override fun requestExtensionVerification(
                extensionId: String,
                authUrl: String,
                retryTrack: uniffi.sonata_android.AndroidTrack?,
                retrySearch: Boolean,
                playbackGeneration: Long?,
            ) = Unit
        }
        val controller = AuthAndEngineController(
            scope = scope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            stringsProvider = { resolveSonataStrings(AppLanguage.ENGLISH) },
            statusEmitter = {},
            onEnsureBootstrap = {},
            navigationPort = nav,
            sessionCoordinatorProvider = { error("unused") },
            initialSnapshot = AuthUiSnapshot(
                signedIn = true,
                activeProvider = AndroidCatalogProvider.DEEZER,
                accountName = "Test Listener",
                accountAvatarUrl = "https://example.com/avatar.png",
            ),
            onPersistSnapshot = { persisted = it },
        )

        val seeded = controller.authState.value
        assertFalse(seeded.authInitialized)
        assertTrue(seeded.signedIn)
        assertEquals(AndroidCatalogProvider.DEEZER, seeded.activeProvider)
        assertEquals("Test Listener", seeded.accountProfile?.name)

        controller.updateAuthInitialized(signedIn = false, accountProfile = null)
        assertTrue(controller.authState.value.authInitialized)
        assertFalse(controller.authState.value.signedIn)
        assertEquals(false, persisted?.signedIn)
    }
}
