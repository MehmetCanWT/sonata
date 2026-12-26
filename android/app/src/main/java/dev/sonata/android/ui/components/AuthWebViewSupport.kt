package dev.sonata.android.ui.components

import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Shared hardened WebView helpers for in-app authentication flows, cookie persistence,
 * per-provider profile isolation, quiet console/media defaults, and safe teardown.
 */
object AuthWebViewSupport {
    /**
     * Fallback mobile Chrome User-Agent for WebView login when system UA is unavailable.
     */
    const val DISCORD_WEB_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    /**
     * BitChord-parity Discord Android client fingerprint used for REST (`X-Super-Properties`,
     * `/users/@me`, `/external-assets`) and Gateway WebSocket upgrade headers.
     */
    const val DISCORD_CLIENT_VERSION = "314.13 - Stable"
    const val DISCORD_CLIENT_BUILD_NUMBER = 314_013
    const val DISCORD_RELEASE_CHANNEL = "googleRelease"
    const val DISCORD_ANDROID_USER_AGENT = "Discord-Android/314013;RNA"

    // Generated once per process (rotating UUIDs per request triggers Discord anti-abuse checks).
    private val discordDeviceVendorId: String by lazy { java.util.UUID.randomUUID().toString() }
    private val discordClientUuid: String by lazy { java.util.UUID.randomUUID().toString() }
    private val discordClientLaunchId: String by lazy { java.util.UUID.randomUUID().toString() }

    private val WEBVIEW_MARKER_REGEX = Regex(""";\s*wv\b""")
    private val WEBVIEW_VERSION_REGEX = Regex("""\s*Version/\d+(?:\.\d+)*""")
    private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")
    private val CHROME_VERSION_REGEX = Regex("""Chrome/(\d+(?:\.\d+)*)""")
    private val ANDROID_OS_VERSION_REGEX = Regex("""Android\s+(\d+(?:\.\d+)*)""")

    // Serialized IO executor so cookie flushes never hit the main thread or race out of order.
    internal val cookieWriter: Executor = Dispatchers.IO.limitedParallelism(1).asExecutor()

    /**
     * Strips Android WebView markers (`; wv` and `Version/x.y`) from [rawUa] and normalizes
     * parenthesis/whitespace artifacts so sites treat WebView as standard mobile Chrome.
     */
    fun sanitizeBrowserUserAgent(rawUa: String): String {
        if (rawUa.isBlank()) return ""
        return rawUa
            .replace(WEBVIEW_MARKER_REGEX, "")
            .replace(WEBVIEW_VERSION_REGEX, "")
            .replace("(; ", "(")
            .replace("; )", ")")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    /**
     * Extracts the full Chromium version (e.g. `134.0.0.0`) from [userAgent], falling back to `134.0.0.0`.
     */
    fun extractChromeVersion(userAgent: String = DISCORD_WEB_USER_AGENT): String =
        CHROME_VERSION_REGEX.find(userAgent)?.groupValues?.getOrNull(1) ?: "134.0.0.0"

    /**
     * Extracts the Chromium major version (e.g. `134`) from [userAgent].
     */
    fun buildChromeMajorVersion(ua: String = DISCORD_WEB_USER_AGENT): String =
        extractChromeVersion(ua).substringBefore('.')

    /**
     * Extracts the Android OS version (e.g. `14`) from [userAgent], falling back to `14`.
     */
    fun extractAndroidOsVersion(userAgent: String = DISCORD_WEB_USER_AGENT): String =
        ANDROID_OS_VERSION_REGEX.find(userAgent)?.groupValues?.getOrNull(1) ?: "14"

    /**
     * Builds the BitChord-parity Discord Android `X-Super-Properties` JSON object.
     * Safe to call in pure JVM unit tests.
     */
    fun buildDiscordClientProperties(
        @Suppress("UNUSED_PARAMETER") userAgent: String = DISCORD_ANDROID_USER_AGENT,
        locale: String = "en-US",
    ): JSONObject {
        val device = runCatching { android.os.Build.DEVICE }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Generic Android Device"
        val osVersion = runCatching { android.os.Build.VERSION.RELEASE }.getOrNull()?.takeIf { it.isNotBlank() } ?: "14"
        val sdkVersion = runCatching { android.os.Build.VERSION.SDK_INT.toString() }.getOrNull()?.takeIf { it != "0" } ?: "34"
        val normalizedLocale = locale.ifBlank { "en-US" }
        return JSONObject().apply {
            put("os", "Android")
            put("browser", "Discord Android")
            put("device", device)
            put("system_locale", normalizedLocale)
            put("client_version", DISCORD_CLIENT_VERSION)
            put("release_channel", DISCORD_RELEASE_CHANNEL)
            put("device_vendor_id", discordDeviceVendorId)
            put("client_uuid", discordClientUuid)
            put("client_launch_id", discordClientLaunchId)
            put("os_version", osVersion)
            put("os_sdk_version", sdkVersion)
            put("client_build_number", DISCORD_CLIENT_BUILD_NUMBER)
            put("client_event_source", JSONObject.NULL)
            put("design_id", 0)
        }
    }

    /**
     * Builds a base64-encoded Discord `X-Super-Properties` header value consistent with
     * [userAgent] and [locale]. Safe to call in pure JVM unit tests.
     */
    fun buildDiscordSuperProperties(
        userAgent: String = DISCORD_WEB_USER_AGENT,
        locale: String = "en-US",
    ): String {
        val json = buildDiscordClientProperties(userAgent = userAgent, locale = locale)
        return Base64.getEncoder().encodeToString(json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * Returns the isolated WebView profile name for [providerId].
     */
    fun providerProfileName(providerId: String): String =
        "sonata-provider-${providerId.trim().lowercase(Locale.ROOT)}"

    /**
     * Attaches an isolated per-provider Chromium profile (when supported by the installed
     * WebView implementation), enables cookie + DOM storage persistence, applies hardened
     * WebSettings, and sanitizes the User-Agent string.
     */
    fun attachProviderSession(webView: WebView, providerId: String): CookieManager {
        val cookieManager = if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            runCatching {
                WebViewCompat.setProfile(webView, providerProfileName(providerId))
                WebViewCompat.getProfile(webView).cookieManager
            }.getOrElse { CookieManager.getInstance() }
        } else {
            CookieManager.getInstance()
        }
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            val sanitized = sanitizeBrowserUserAgent(userAgentString.orEmpty())
            userAgentString = sanitized.ifBlank { DISCORD_WEB_USER_AGENT }
        }
        return cookieManager
    }

    /**
     * Flushes [cookieManager] to disk asynchronously on a serialized IO thread.
     */
    fun persistCookiesAsync(cookieManager: CookieManager) {
        cookieWriter.execute {
            dev.sonata.android.data.runCatchingUnit { cookieManager.flush() }
        }
    }

    /**
     * Resolves the isolated per-provider [CookieManager] when MULTI_PROFILE is supported,
     * falling back to the default [CookieManager].
     */
    fun resolveProviderCookieManager(providerId: String): CookieManager {
        val profileName = providerProfileName(providerId)
        if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)) {
            runCatching {
                ProfileStore.getInstance().getProfile(profileName)?.cookieManager
            }.getOrNull()?.let { return it }
        }
        return CookieManager.getInstance()
    }

    /**
     * Clears cookies and WebStorage for [providerId]'s isolated profile (when supported) and
     * expires cookies on both the default and profile [CookieManager]s with plain and `; Secure`
     * attributes on an IO thread.
     */
    fun clearProviderCookies(
        providerId: String,
        originsAndDomains: List<Pair<String, String>>,
    ) {
        val profileName = providerProfileName(providerId)
        cookieWriter.execute {
            val managers = LinkedHashSet<CookieManager>()
            runCatching { CookieManager.getInstance() }.getOrNull()?.let { managers.add(it) }

            if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)) {
                dev.sonata.android.data.runCatchingUnit {
                    val profile = ProfileStore.getInstance().getProfile(profileName)
                    if (profile != null) {
                        val pm = profile.cookieManager
                        managers.add(pm)
                        pm.removeAllCookies { persistCookiesAsync(pm) }
                        dev.sonata.android.data.runCatchingUnit { profile.webStorage.deleteAllData() }
                    }
                }
            }

            expireOriginCookiesAndFlush(managers, originsAndDomains)
        }
    }

    /**
     * Deterministically clears cookies and WebStorage for [providerId] and waits (with a 2s
     * safety timeout) until removal callbacks and disk flush complete.
     */
    suspend fun clearProviderCookiesSuspend(
        providerId: String,
        originsAndDomains: List<Pair<String, String>>,
    ) = withContext(Dispatchers.IO) {
        val profileName = providerProfileName(providerId)
        val managers = LinkedHashSet<CookieManager>()
        runCatching { CookieManager.getInstance() }.getOrNull()?.let { managers.add(it) }

        var profileManager: CookieManager? = null
        if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)) {
            dev.sonata.android.data.runCatchingUnit {
                val profile = ProfileStore.getInstance().getProfile(profileName)
                if (profile != null) {
                    val pm = profile.cookieManager
                    profileManager = pm
                    managers.add(pm)
                    dev.sonata.android.data.runCatchingUnit { profile.webStorage.deleteAllData() }
                }
            }
        }

        if (profileManager != null) {
            withTimeoutOrNull(2_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    runCatching {
                        profileManager.removeAllCookies {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        }

        expireOriginCookiesAndFlush(managers, originsAndDomains)
    }

    private fun expireOriginCookiesAndFlush(
        managers: Set<CookieManager>,
        originsAndDomains: List<Pair<String, String>>,
    ) {
        managers.forEach { cm ->
            originsAndDomains.forEach { (origin, domainAttr) ->
                val raw = runCatching { cm.getCookie(origin) }.getOrNull().orEmpty()
                extractCookieNamesFromHeader(raw).forEach { name ->
                    dev.sonata.android.data.runCatchingUnit {
                        cm.setCookie(origin, "$name=; Max-Age=0; Path=/")
                        cm.setCookie(origin, "$name=; Max-Age=0; Path=/; Secure")
                        if (domainAttr.isNotBlank()) {
                            cm.setCookie(origin, "$name=; Max-Age=0; Path=/; Domain=$domainAttr")
                            cm.setCookie(origin, "$name=; Max-Age=0; Path=/; Domain=$domainAttr; Secure")
                        }
                    }
                }
                dev.sonata.android.data.runCatchingUnit { WebStorage.getInstance().deleteOrigin(origin) }
            }
            dev.sonata.android.data.runCatchingUnit { cm.flush() }
        }
    }

    /**
     * Creates a [WebChromeClient] that suppresses noisy Chromium CSP console messages and
     * denies unneeded media permission requests while optionally forwarding progress/JS alerts.
     */
    fun createQuietWebChromeClient(
        onProgress: ((Int) -> Unit)? = null,
        onJsAlert: ((WebView?, String?, String?, JsResult?) -> Boolean)? = null,
    ): WebChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            onProgress?.invoke(newProgress.coerceIn(0, 100))
        }

        override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean = true

        override fun onPermissionRequest(request: PermissionRequest?) {
            dev.sonata.android.data.runCatchingUnit { request?.deny() }
        }

        override fun onJsAlert(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
        ): Boolean {
            if (onJsAlert != null) {
                return onJsAlert.invoke(view, url, message, result)
            }
            return super.onJsAlert(view, url, message, result)
        }
    }

    /**
     * Idempotently tears down a [WebView] without leaking listeners, JS bridges, or Chromium
     * renderer state. Safe to invoke multiple times from Compose `onRelease`, effects, or errors.
     */
    fun destroyWebViewSafely(
        webView: WebView?,
        destroyedFlag: AtomicBoolean? = null,
        jsInterfaceNames: List<String> = emptyList(),
    ) {
        if (destroyedFlag != null && !destroyedFlag.compareAndSet(false, true)) {
            return
        }
        val view = webView ?: return
        dev.sonata.android.data.runCatchingUnit {
            jsInterfaceNames.forEach { name ->
                dev.sonata.android.data.runCatchingUnit { view.removeJavascriptInterface(name) }
            }
            view.webViewClient = WebViewClient()
            view.webChromeClient = WebChromeClient()
            view.stopLoading()
            view.onPause()
            view.loadUrl("about:blank")
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
        }
    }

    internal fun extractCookieNamesFromHeader(cookieHeader: String?): List<String> {
        if (cookieHeader.isNullOrBlank()) return emptyList()
        return cookieHeader.split(';')
            .mapNotNull { part ->
                val name = part.substringBefore('=', "").trim()
                name.takeIf { it.isNotEmpty() }
            }
            .distinct()
    }

    internal fun isAllowedOriginHost(url: String?, allowedApexHosts: Set<String>): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https") return false
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        return allowedApexHosts.any { apex -> host == apex || host.endsWith(".$apex") }
    }
}
