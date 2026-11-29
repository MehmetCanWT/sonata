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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val YTM_ORIGIN = "https://music.youtube.com"
private const val YTM_LOGIN_URL =
    "https://accounts.google.com/ServiceLogin" +
        "?ltmpl=music&service=youtube&prompt=select_account" +
        "&continue=https%3A%2F%2Fmusic.youtube.com%2F"

internal fun hasYtMusicAuthCookie(raw: String): Boolean =
    raw.split(';').any { cookie ->
        val name = cookie.substringBefore('=').trim()
        (name == "SAPISID" || name == "__Secure-3PAPISID") &&
            cookie.substringAfter('=', "").isNotBlank()
    }

internal fun isYtMusicOrigin(url: String?): Boolean {
    val parsed = url?.let { runCatching { URI(it) }.getOrNull() } ?: return false
    return parsed.scheme.equals("https", ignoreCase = true) &&
        parsed.host.equals("music.youtube.com", ignoreCase = true) &&
        parsed.rawUserInfo == null &&
        (parsed.port == -1 || parsed.port == 443)
}

internal fun isAllowedYtMusicNavigationUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = runCatching { URI(url) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "https") return false
    val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
    return host == "music.youtube.com" ||
        host == "youtube.com" ||
        host == "accounts.youtube.com" ||
        host.endsWith(".youtube.com") ||
        host == "accounts.google.com" ||
        host == "google.com" ||
        host.endsWith(".google.com") ||
        host.endsWith(".googleusercontent.com") ||
        host.endsWith(".gstatic.com")
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun YtMusicLoginScreen(
    onCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
    freshSignIn: Boolean = true,
) {
    var onMusicOrigin by remember { mutableStateOf(false) }
    var hasAuthCookies by remember { mutableStateOf(false) }
    var capturedOnce by remember { mutableStateOf(false) }
    var rendererGone by remember { mutableStateOf(false) }
    var webViewUnavailable by remember { mutableStateOf(false) }
    var webViewAttempt by remember { mutableIntStateOf(0) }
    // Screen-scoped guard ensures WebView retries do not wipe an in-progress sign-in session.
    val cookiesCleared = remember { AtomicBoolean(false) }
    val coroutineScope = rememberCoroutineScope()
    val strings = LocalSonataStrings.current

    fun flushCookiesAsync() {
        coroutineScope.launch(Dispatchers.IO) {
            runCatching { CookieManager.getInstance().flush() }
        }
    }

    fun readMusicCookies(): String = runCatching {
        CookieManager.getInstance().getCookie(YTM_ORIGIN).orEmpty()
    }.getOrDefault("")

    fun captureOnceIfReady(cookies: String) {
        if (!onMusicOrigin || capturedOnce || !hasYtMusicAuthCookie(cookies)) return
        capturedOnce = true
        flushCookiesAsync()
        onCaptured(cookies)
    }

    // Cookies may arrive after the main-frame redirect while the page is still loading.
    LaunchedEffect(onMusicOrigin, webViewAttempt, rendererGone, webViewUnavailable) {
        if (!onMusicOrigin || rendererGone || webViewUnavailable) return@LaunchedEffect
        while (onMusicOrigin && !capturedOnce && !rendererGone && !webViewUnavailable) {
            val cookies = readMusicCookies()
            hasAuthCookies = hasYtMusicAuthCookie(cookies)
            if (hasAuthCookies) {
                captureOnceIfReady(cookies)
                break
            }
            delay(500)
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
            IconButton(onClick = onDismiss) {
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
                    text = if (hasAuthCookies || onMusicOrigin) {
                        strings.signInYtmDesc
                    } else {
                        strings.signInYtmSettingsSubtitle
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (hasAuthCookies) Color(0xFF56D364) else Color(0xFF8B94A7)
                )
            }
            Button(
                enabled = onMusicOrigin && hasAuthCookies,
                onClick = { captureOnceIfReady(readMusicCookies()) },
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
                    hasAuthCookies = false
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
                            val targetUrl = if (freshSignIn) YTM_LOGIN_URL else "$YTM_ORIGIN/"

                            webView.apply {
                                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                cm.setAcceptThirdPartyCookies(this, true)

                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?
                                    ): Boolean = !isAllowedYtMusicNavigationUrl(request?.url?.toString())

                                    private fun updateMusicOrigin(url: String?) {
                                        onMusicOrigin = isYtMusicOrigin(url)
                                        if (!onMusicOrigin) hasAuthCookies = false
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        updateMusicOrigin(url)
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

                                if (freshSignIn && cookiesCleared.compareAndSet(false, true)) {
                                    clearCache(true)
                                    clearHistory()
                                    clearFormData()
                                    WebStorage.getInstance().deleteAllData()
                                    cm.removeAllCookies {
                                        flushCookiesAsync()
                                        post { loadUrl(targetUrl) }
                                    }
                                } else {
                                    loadUrl(targetUrl)
                                }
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
