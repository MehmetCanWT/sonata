package dev.sonata.android

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.delay
import java.net.URI
import java.util.Locale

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
    val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
    YTM_CLEAR_COOKIE_ORIGINS.forEach { (origin, domainAttr) ->
        val raw = cm.getCookie(origin).orEmpty()
        raw.split(';')
            .mapNotNull { part -> part.substringBefore('=', "").trim().takeIf { it.isNotEmpty() } }
            .distinct()
            .forEach { name ->
                cm.setCookie(origin, "$name=; Max-Age=0; Path=/")
                cm.setCookie(origin, "$name=; Max-Age=0; Path=/; Domain=$domainAttr")
            }
        runCatching { WebStorage.getInstance().deleteOrigin(origin) }
    }
    runCatching { cm.flush() }
}

private fun readYtMusicAuthCookies(): String? {
    val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
    for (origin in YTM_COOKIE_ORIGINS) {
        val raw = cm.getCookie(origin).orEmpty()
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
    val attemptedCookieHashes = remember { mutableSetOf<Int>() }
    val strings = LocalSonataStrings.current

    fun tryAutoCaptureCookies(): Boolean {
        if (submitting || forceFreshSignIn) return false
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        runCatching { cm.flush() }
        val cookies = readYtMusicAuthCookies() ?: return false
        val hash = cookies.hashCode()
        if (!attemptedCookieHashes.add(hash)) return false
        autoDetected = true
        missingCookies = false
        onCaptured(cookies)
        return true
    }

    // Auto-detect an already-signed-in YouTube Music WebView session immediately and on poll ticks.
    LaunchedEffect(webViewAttempt, forceFreshSignIn, submitting) {
        if (forceFreshSignIn || submitting) return@LaunchedEffect
        if (tryAutoCaptureCookies()) return@LaunchedEffect
        while (!submitting && !forceFreshSignIn) {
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
                    val cm = CookieManager.getInstance()
                    runCatching { cm.flush() }
                    val cookies = readYtMusicAuthCookies().orEmpty()
                    missingCookies = !hasYtMusicAuthCookie(cookies)
                    if (!missingCookies) onCaptured(cookies)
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
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            val targetUrl = if (forceFreshSignIn) YTM_LOGIN_URL else "$YTM_ORIGIN/"

                            webView.apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                settings.userAgentString = settings.userAgentString
                                    .replace("; wv)", ")")
                                    .replace(" wv)", ")")
                                cm.setAcceptThirdPartyCookies(this, true)

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean = !isAllowedYtMusicNavigationUrl(
                                        url = request?.url?.toString(),
                                        isForMainFrame = request?.isForMainFrame ?: true,
                                    )

                                    private fun updateMusicOrigin(url: String?) {
                                        onMusicOrigin = isYtMusicOrigin(url)
                                        if (!onMusicOrigin) {
                                            missingCookies = false
                                        } else {
                                            if (forceFreshSignIn) {
                                                // User completed fresh sign-in and landed on music.youtube.com
                                                forceFreshSignIn = false
                                            }
                                            tryAutoCaptureCookies()
                                        }
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        updateMusicOrigin(url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        updateMusicOrigin(view?.url)
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        updateMusicOrigin(url)
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?,
                                    ): Boolean {
                                        rendererGone = true
                                        return true
                                    }
                                }

                                loadUrl(targetUrl)
                            }
                        }.getOrElse {
                            runCatching { webView.destroy() }
                            webViewUnavailable = true
                            View(context)
                        }
                    },
                    onRelease = { view ->
                        (view as? WebView)?.run {
                            stopLoading()
                            destroy()
                        }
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
