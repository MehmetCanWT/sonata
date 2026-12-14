package dev.sonata.android

import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.ui.screens.extractDeezerArlCookie
import dev.sonata.android.ui.screens.extractQobuzAuthToken
import dev.sonata.android.ui.screens.isDeezerAccountOrHomeUrl
import dev.sonata.android.ui.screens.isTidalAuthenticatedLandingUrl
import dev.sonata.android.ui.screens.isTidalPkceCallbackUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderAutoLoginHelpersTest {

    @Test
    fun deezerArlAndAccountUrlHelpersDetectExistingSessions() {
        val sampleArl = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4"
        assertEquals(sampleArl, extractDeezerArlCookie("sid=abc; arl=$sampleArl; dzr_uniq_id=123"))
        assertNull(extractDeezerArlCookie("sid=abc; arl=short"))
        assertNull(extractDeezerArlCookie(null))

        assertTrue(isDeezerAccountOrHomeUrl("https://account.deezer.com/en/account"))
        assertTrue(isDeezerAccountOrHomeUrl("https://www.deezer.com/tr/"))
        assertTrue(isDeezerAccountOrHomeUrl("https://www.deezer.com/us/profile/12345"))
        assertFalse(isDeezerAccountOrHomeUrl("https://www.deezer.com/login"))
        assertFalse(isDeezerAccountOrHomeUrl("https://www.deezer.com/en/register"))
        assertFalse(isDeezerAccountOrHomeUrl("https://evil.example.com/tr/"))
    }

    @Test
    fun tidalPkceCallbackAndAuthenticatedLandingDetectionWorks() {
        val redirect = "https://tidal.com/android/login/auth"
        assertTrue(isTidalPkceCallbackUrl("$redirect?code=abc123&state=xyz", redirect))
        assertFalse(isTidalPkceCallbackUrl("$redirect?error=access_denied", redirect))
        assertFalse(isTidalPkceCallbackUrl("https://login.tidal.com/authorize?client_id=1", redirect))

        assertTrue(isTidalAuthenticatedLandingUrl("https://listen.tidal.com/"))
        assertTrue(isTidalAuthenticatedLandingUrl("https://account.tidal.com/subscription"))
        assertTrue(isTidalAuthenticatedLandingUrl("https://my.tidal.com/"))
        assertFalse(isTidalAuthenticatedLandingUrl("https://login.tidal.com/authorize"))
        assertFalse(isTidalAuthenticatedLandingUrl("https://listen.tidal.com/login"))
    }

    @Test
    fun qobuzAuthTokenExtractorHandlesJsonCookiesAndDirectTokens() {
        val tok = "qobuz_token_1234567890abcdef1234"
        assertEquals(tok, extractQobuzAuthToken("""{"user_auth_token":"$tok","user":{"id":1}}"""))
        assertEquals(tok, extractQobuzAuthToken("""{"user":{"auth_token":"$tok"}}"""))
        assertEquals(tok, extractQobuzAuthToken("session=1; user_auth_token=$tok; path=/"))
        assertEquals(tok, extractQobuzAuthToken(tok))
        assertNull(extractQobuzAuthToken("short"))
        assertNull(extractQobuzAuthToken("null"))
        assertNull(extractQobuzAuthToken("token with spaces inside value"))
    }

    @Test
    fun ytmAuthCookieDetectorAndI18nStringsArePopulated() {
        assertTrue(hasYtMusicAuthCookie("PREF=tz=UTC; SAPISID=abc123/def456; HSID=xyz"))
        assertTrue(hasYtMusicAuthCookie("__Secure-1PAPISID=abc123/def456"))
        assertFalse(hasYtMusicAuthCookie("PREF=tz=UTC; VISITOR_INFO1_LIVE=xyz"))

        listOf(EnglishSonataStrings, TurkishSonataStrings, RussianSonataStrings).forEach { s ->
            assertTrue(s.providerAuthChoosePlatformTitle.isNotBlank())
            assertTrue(s.providerAuthChoosePlatformSubtitle.isNotBlank())
            assertTrue(s.providerAuthSwitchAccount.isNotBlank())
            assertTrue(s.providerAuthConnectedBadge.isNotBlank())
            assertTrue(s.providerAuthAutoDetected.isNotBlank())
        }
    }
}
