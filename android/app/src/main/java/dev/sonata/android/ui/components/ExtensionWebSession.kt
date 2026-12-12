package dev.sonata.android.ui.components

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

internal object ExtensionWebSession {
    private fun legacyProfileName(id: String) = "sonata-extension-$id"

    internal fun profileName(id: String, authUrl: String? = null): String {
        val origin = authUrl?.let(::normalizeOrigin) ?: return legacyProfileName(id)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(origin.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "sonata-auth-$digest"
    }

    private fun normalizeOrigin(rawUrl: String): String? = runCatching {
        val uri = URI(rawUrl.trim())
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
        if (scheme != "https" && scheme != "http") return null
        val port = when {
            uri.port <= 0 -> ""
            scheme == "https" && uri.port == 443 -> ""
            scheme == "http" && uri.port == 80 -> ""
            else -> ":${uri.port}"
        }
        "$scheme://$host$port"
    }.getOrNull()

    fun attach(view: WebView, id: String, authUrl: String? = null): CookieManager {
        val cookies = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(view, profileName(id, authUrl))
            WebViewCompat.getProfile(view).cookieManager
        } else {
            CookieManager.getInstance()
        }
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(view, true)
        return cookies
    }

    // WebView owns cookie values and expiry. Disk writes can outlive the dialog.
    private val writer = Dispatchers.IO.limitedParallelism(1).asExecutor()

    fun persist(cookies: CookieManager) {
        writer.execute { runCatching { cookies.flush() } }
    }

    fun persistView(view: WebView) {
        val cookies = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.getProfile(view).cookieManager
        } else CookieManager.getInstance()
        persist(cookies)
    }

    fun clear(id: String, authUrl: String? = null) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val store = ProfileStore.getInstance()
        val targets = buildSet {
            add(legacyProfileName(id))
            if (!authUrl.isNullOrBlank()) add(profileName(id, authUrl))
        }
        for (name in targets) {
            val profile = store.getProfile(name) ?: continue
            val cookies = profile.cookieManager
            cookies.removeAllCookies { persist(cookies) }
            profile.webStorage.deleteAllData()
        }
    }
}
