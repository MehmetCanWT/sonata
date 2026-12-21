package dev.sonata.android

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.http.SslError
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sonata.android.ui.components.AuthWebViewSupport
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.delay
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val YTM_ORIGIN = "https://music.youtube.com"
private const val YTM_LOGIN_URL =
    "https://accounts.google.com/ServiceLogin" +
        "?ltmpl=music&service=youtube&prompt=select_account" +
        "&continue=https%3A%2F%2Fmusic.youtube.com%2F"

private val YTM_COOKIE_ORIGINS = listOf(
    "https://music.youtube.com/",
    "https://www.youtube.com/",
    "https://youtube.com/",
)

private val YTM_CLEAR_COOKIE_ORIGINS = listOf(
    "https://music.youtube.com" to ".youtube.com",
    "https://www.youtube.com" to ".youtube.com",
    "https://youtube.com" to ".youtube.com",
    "https://accounts.youtube.com" to ".youtube.com",
    "https://accounts.google.com" to ".google.com",
    "https://google.com" to ".google.com",
)

internal fun clearYtMusicWebViewCookies() {
    AuthWebViewSupport.clearProviderCookies("ytm", YTM_CLEAR_COOKIE_ORIGINS)
}

private fun readYtMusicAuthCookies(cookieManager: CookieManager? = null): String? {
    val cm = cookieManager ?: runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
    for (origin in YTM_COOKIE_ORIGINS) {
        val raw = runCatching { cm.getCookie(origin) }.getOrNull().orEmpty()
        if (hasYtMusicAuthCookie(raw)) return raw
    }
    return null
}

private val GOOGLE_COUNTRY_HOST_REGEX =
    Regex("^(?:[a-z0-9-]+\\.)*google\\.(?:co\\.[a-z]{2}|com\\.[a-z]{2}|[a-z]{2})$")

private fun parseOriginUri(url: String?): URI? {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { URI(trimmed) }.getOrNull()
        ?: runCatching { URI(trimmed.substringBefore('?').substringBefore('#')) }.getOrNull()
}

internal fun hasYtMusicAuthCookie(raw: String): Boolean =
    raw.split(';').any { cookie ->
        val name = cookie.substringBefore('=').trim()
        (name == "SAPISID" || name == "__Secure-3PAPISID" || name == "__Secure-1PAPISID") &&
            cookie.substringAfter('=', "").isNotBlank()
    }

internal fun isYtMusicOrigin(url: String?): Boolean {
    val parsed = parseOriginUri(url) ?: return false
    return parsed.scheme.equals("https", ignoreCase = true) &&
        parsed.host.equals("music.youtube.com", ignoreCase = true) &&
        parsed.rawUserInfo == null &&
        (parsed.port == -1 || parsed.port == 443)
}

internal fun isAllowedYtMusicNavigationUrl(
    url: String?,
    isForMainFrame: Boolean = true,
): Boolean {
    val trimmed = url?.trim()
    if (trimmed.isNullOrEmpty()) return false
    if (!isForMainFrame) {
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "about:blank" || lower.startsWith("blob:") || lower.startsWith("data:")) {
            return true
        }
    }
    val parsed = parseOriginUri(trimmed) ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "https" || parsed.rawUserInfo != null) return false
    val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
    return host == "music.youtube.com" ||
        host == "youtube.com" ||
        host == "accounts.youtube.com" ||
        host.endsWith(".youtube.com") ||
        host == "accounts.google.com" ||
        host == "google.com" ||
        host.endsWith(".google.com") ||
        GOOGLE_COUNTRY_HOST_REGEX.matches(host) ||
        host.endsWith(".googleusercontent.com") ||
        host == "gstatic.com" ||
        host.endsWith(".gstatic.com")
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YtMusicLoginScreen(
    onCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
    freshSignIn: Boolean = false,
    submitting: Boolean = false,
    submissionError: String? = null,
) {
    var onMusicOrigin by remember { mutableStateOf(false) }
    var missingCookies by remember { mutableStateOf(false) }
    var rendererGone by remember { mutableStateOf(false) }
    var webViewUnavailable by remember { mutableStateOf(false) }
    var webViewAttempt by remember { mutableIntStateOf(0) }
    var forceFreshSignIn by remember { mutableStateOf(freshSignIn) }
    var autoDetected by remember { mutableStateOf(false) }
    var activeCookieManager by remember { mutableStateOf<CookieManager?>(null) }
    var webViewDestroyed by remember(webViewAttempt) { mutableStateOf(AtomicBoolean(false)) }
    val attemptedCookieHashes = remember { mutableSetOf<Int>() }
    val strings = LocalSonataStrings.current

    fun tryAutoCaptureCookies(currentUrl: String? = null): Boolean {
        if (submitting || forceFreshSignIn) return false
        // Never capture stale cookies while the user is still authenticating on accounts.google.com.
        if (currentUrl != null && !isYtMusicOrigin(currentUrl)) return false
        if (currentUrl == null && !onMusicOrigin) return false
        val cm = activeCookieManager ?: runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        val cookies = readYtMusicAuthCookies(cm) ?: return false
        val hash = cookies.hashCode()
        if (!attemptedCookieHashes.add(hash)) return false
        AuthWebViewSupport.persistCookiesAsync(cm)
        autoDetected = true
        missingCookies = false
        onCaptured(cookies)
        return true
    }

    // Auto-detect an already-signed-in YouTube Music WebView session once on music.youtube.com.
    LaunchedEffect(webViewAttempt, forceFreshSignIn, submitting, onMusicOrigin) {
        if (forceFreshSignIn || submitting || !onMusicOrigin) return@LaunchedEffect
        if (tryAutoCaptureCookies()) return@LaunchedEffect
        while (!submitting && !forceFreshSignIn && onMusicOrigin) {
            delay(900L)
            if (tryAutoCaptureCookies()) break
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0B10))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = onDismiss, enabled = !submitting) {
                Icon(Icons.Rounded.Close, contentDescription = strings.close, tint = Color(0xFFF3F6FC))
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
                Text(
                    text = strings.signInYtmTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF3F6FC)
                )
                Text(
                    text = when {
                        submitting || autoDetected -> strings.providerAuthAutoDetected
                        missingCookies -> strings.ytmSessionMissing
                        submissionError != null -> submissionError
                        onMusicOrigin -> strings.ytmConfirmLogin
                        else -> strings.signInYtmSettingsSubtitle
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFB8BEC9)
                )
            }
            TextButton(
                enabled = !submitting,
                onClick = {
                    autoDetected = false
                    missingCookies = false
                    attemptedCookieHashes.clear()
                    clearYtMusicWebViewCookies()
                    forceFreshSignIn = true
                    webViewAttempt += 1
                },
            ) {
                Text(
                    text = strings.providerAuthSwitchAccount,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF9AA8FF),
                )
            }
            Button(
                enabled = onMusicOrigin && !submitting,
                onClick = {
                    val cm = activeCookieManager ?: runCatching { CookieManager.getInstance() }.getOrNull()
                    val cookies = readYtMusicAuthCookies(cm).orEmpty()
                    missingCookies = !hasYtMusicAuthCookie(cookies)
                    if (!missingCookies) {
                        if (cm != null) AuthWebViewSupport.persistCookiesAsync(cm)
                        onCaptured(cookies)
                    }
                },
                shape = SquirclePillShape(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF79C0FF),
                    contentColor = Color(0xFF06101B)
                )
            ) {
                Icon(Icons.Rounded.Check, contentDescription = null)
                Text(strings.signIn, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 4.dp))
            }
        }

        if (rendererGone || webViewUnavailable) {
            WebViewFallbackBox(
                strings = strings,
                isRendererGone = rendererGone,
                onRetry = {
                    onMusicOrigin = false
                    missingCookies = false
                    rendererGone = false
                    webViewUnavailable = false
                    webViewAttempt += 1
                },
            )
        } else {
            key(webViewAttempt) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        val webView = runCatching { WebView(context) }.getOrElse {
                            webViewUnavailable = true
                            return@AndroidView View(context)
                        }

                        runCatching {
                            val cm = AuthWebViewSupport.attachProviderSession(webView, "ytm")
                            activeCookieManager = cm
                            val targetUrl = if (forceFreshSignIn) YTM_LOGIN_URL else "$YTM_ORIGIN/"

                            webView.apply {
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                webChromeClient = AuthWebViewSupport.createQuietWebChromeClient()

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean = !isAllowedYtMusicNavigationUrl(
                                        url = request?.url?.toString(),
                                        isForMainFrame = request?.isForMainFrame ?: true,
                                    )

                                    private fun updateMusicOrigin(url: String?) {
                                        if (webViewDestroyed.get()) return
                                        val isMusic = isYtMusicOrigin(url)
                                        onMusicOrigin = isMusic
                                        if (!isMusic) {
                                            missingCookies = false
                                        } else {
                                            if (forceFreshSignIn) {
                                                // User completed fresh sign-in and landed on music.youtube.com
                                                forceFreshSignIn = false
                                            }
                                            tryAutoCaptureCookies(url)
                                        }
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        updateMusicOrigin(url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        AuthWebViewSupport.persistCookiesAsync(cm)
                                        updateMusicOrigin(view?.url)
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        updateMusicOrigin(url)
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        // Ignore benign aborted/subframe errors during Google OAuth redirects.
                                        super.onReceivedError(view, request, error)
                                    }

                                    override fun onReceivedSslError(
                                        view: WebView?,
                                        handler: SslErrorHandler?,
                                        error: SslError?,
                                    ) {
                                        handler?.cancel()
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?,
                                    ): Boolean {
                                        AuthWebViewSupport.destroyWebViewSafely(view, webViewDestroyed)
                                        rendererGone = true
                                        return true
                                    }
                                }

                                loadUrl(targetUrl)
                            }
                        }.getOrElse {
                            AuthWebViewSupport.destroyWebViewSafely(webView, webViewDestroyed)
                            webViewUnavailable = true
                            View(context)
                        }
                    },
                    onRelease = { view ->
                        activeCookieManager = null
                        AuthWebViewSupport.destroyWebViewSafely(view as? WebView, webViewDestroyed)
                    }
                )
            }
        }
    }
}

@Composable
private fun WebViewFallbackBox(
    strings: SonataStrings,
    isRendererGone: Boolean,
    onRetry: () -> Unit,
) {
    val title = if (isRendererGone) {
        strings.ytmWebViewRendererGoneTitle
    } else {
        strings.ytmWebViewUnavailableTitle
    }
    val subtitle = if (isRendererGone) {
        strings.ytmWebViewRendererGoneBody
    } else {
        strings.ytmWebViewUnavailableBody
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFF3F6FC),
                textAlign = TextAlign.Center,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF8B94A7),
                textAlign = TextAlign.Center,
            )
            Button(
                onClick = onRetry,
                shape = SquirclePillShape(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF79C0FF),
                    contentColor = Color(0xFF06101B),
                ),
            ) {
                Text(strings.retry, fontWeight = FontWeight.Bold)
            }
        }
    }
}
