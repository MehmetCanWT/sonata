/*
 * Native Tidal OAuth2 Sign-In Screen for Sonata Android.
 *
 * Primary flow: Embedded WebView OAuth2 Authorization Code + PKCE (S256) with automatic
 * redirect capture on `https://tidal.com/android/login/auth`.
 * Secondary flow: OAuth2 Device Authorization Grant (open link.tidal.com + confirm short code)
 * as an instant fallback if WebView sign-in is blocked.
 */
package dev.sonata.android.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.components.AuthWebViewSupport
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import uniffi.sonata_android.AndroidTidalDeviceAuthPollOutcome
import uniffi.sonata_android.AndroidTidalDeviceAuthSession
import uniffi.sonata_android.AndroidTidalPkceAuthStart
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal fun clearTidalWebViewSession() {
    clearWebViewOriginCookies(
        originsAndDomains = listOf(
            "https://login.tidal.com" to ".tidal.com",
            "https://auth.tidal.com" to ".tidal.com",
            "https://tidal.com" to ".tidal.com",
            "https://listen.tidal.com" to ".tidal.com",
            "https://account.tidal.com" to ".tidal.com",
            "https://my.tidal.com" to ".tidal.com",
        ),
        providerId = "tidal",
    )
}

internal fun isTidalPkceCallbackUrl(url: String?, redirectUri: String): Boolean {
    val u = url?.trim().orEmpty()
    if (u.isEmpty() || redirectUri.isBlank()) return false
    return u.startsWith(redirectUri, ignoreCase = true) && u.contains("code=")
}

internal fun isTidalAuthenticatedLandingUrl(url: String?): Boolean {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    val host = uri.host?.lowercase(Locale.ROOT) ?: return false
    val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
    if (path.contains("login") || path.contains("authorize") || trimmed.contains("code=")) {
        return false
    }
    return host == "listen.tidal.com" ||
        host == "account.tidal.com" ||
        host == "my.tidal.com" ||
        (host == "tidal.com" && (path.startsWith("/account") || path.startsWith("/browse")))
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TidalLoginScreen(
    submitting: Boolean,
    errorMessage: String?,
    onStartPkce: (onReady: (AndroidTidalPkceAuthStart) -> Unit, onError: (String) -> Unit) -> Unit,
    onCompletePkce: (redirectUrlOrCode: String, codeVerifier: String, clientUniqueKey: String) -> Unit,
    onStartDeviceAuth: (onSession: (AndroidTidalDeviceAuthSession) -> Unit, onError: (String) -> Unit) -> Unit,
    onPollDeviceAuthOnce: suspend (deviceCode: String) -> AndroidTidalDeviceAuthPollOutcome?,
    onDismiss: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val context = LocalContext.current

    // 0 = WebView PKCE, 1 = Device Code
    var mode by remember { mutableIntStateOf(0) }
    var pkceStart by remember { mutableStateOf<AndroidTidalPkceAuthStart?>(null) }
    var deviceSession by remember { mutableStateOf<AndroidTidalDeviceAuthSession?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }
    var deviceExpired by remember { mutableStateOf(false) }
    var pkceDispatched by remember { mutableStateOf(false) }
    var autoRetriedAuthorize by remember { mutableStateOf(false) }
    var webViewAttempt by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val webViewDestroyed = remember(webViewAttempt, pkceStart?.authorizeUrl) { AtomicBoolean(false) }

    LaunchedEffect(mode) {
        localError = null
        if (mode == 0 && pkceStart == null) {
            onStartPkce(
                { start -> pkceStart = start },
                { err -> localError = err },
            )
        } else if (mode == 1 && deviceSession == null) {
            deviceExpired = false
            onStartDeviceAuth(
                { sess -> deviceSession = sess },
                { err -> localError = err },
            )
        }
    }

    LaunchedEffect(mode, deviceSession) {
        val sess = deviceSession ?: return@LaunchedEffect
        if (mode != 1) return@LaunchedEffect
        var intervalMs = sess.intervalSecs.toLong().coerceAtLeast(2L) * 1000L
        while (isActive && !deviceExpired) {
            delay(intervalMs)
            when (onPollDeviceAuthOnce(sess.deviceCode)) {
                is AndroidTidalDeviceAuthPollOutcome.Authorized -> break
                AndroidTidalDeviceAuthPollOutcome.SlowDown -> intervalMs = (intervalMs + 2_000L).coerceAtMost(10_000L)
                AndroidTidalDeviceAuthPollOutcome.Expired -> {
                    deviceExpired = true
                    break
                }
                AndroidTidalDeviceAuthPollOutcome.Pending, null -> Unit
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.eclipseBase)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        // Header bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(tokens.eclipseCard)
                    .clickable(enabled = !submitting, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.Close,
                    contentDescription = strings.close,
                    tint = tokens.onSurfacePrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            TidalMarkGlyph(modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "TIDAL",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.2.sp,
                    ),
                    color = tokens.onSurfacePrimary,
                )
                Text(
                    text = if (submitting || pkceDispatched) {
                        strings.providerAuthAutoDetected
                    } else if (mode == 0) {
                        "OAuth2 PKCE"
                    } else {
                        strings.providerAuthDeviceCode
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                )
            }
            if (mode == 0) {
                TextButton(
                    enabled = !submitting,
                    onClick = {
                        pkceDispatched = false
                        autoRetriedAuthorize = false
                        clearTidalWebViewSession()
                        webViewRef?.apply {
                            clearCache(true)
                            clearHistory()
                            clearFormData()
                        }
                        webViewAttempt += 1
                    },
                ) {
                    Text(
                        text = strings.providerAuthSwitchAccount,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.petalLavender,
                    )
                }
            }
        }

        // Mode switcher pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val pillShape = RoundedCornerShape(percent = 50)
            listOf(strings.providerAuthWebSignIn to 0, strings.providerAuthDeviceCode to 1).forEach { (label, idx) ->
                val active = mode == idx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(pillShape)
                        .background(
                            if (active) tokens.onSurfacePrimary else tokens.eclipseCard,
                        )
                        .border(0.75.dp, tokens.cardStroke, pillShape)
                        .clickable { mode = idx },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = if (active) tokens.eclipseBase else tokens.onSurfacePrimary,
                    )
                }
            }
        }

        val displayError = errorMessage ?: localError
        if (!displayError.isNullOrBlank()) {
            Text(
                text = displayError,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.destructive,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        if (submitting) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = tokens.onSurfacePrimary)
            }
            return
        }

        if (mode == 0) {
            val start = pkceStart
            if (start == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = tokens.onSurfacePrimary)
                }
            } else {
                key(webViewAttempt, start.authorizeUrl) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val cm = configureAuthWebView(this, providerId = "tidal")
                                fun inspectTidalUrl(view: WebView?, url: String?): Boolean {
                                    if (webViewDestroyed.get()) return false
                                    if (isTidalPkceCallbackUrl(url, start.redirectUri)) {
                                        if (!pkceDispatched) {
                                            pkceDispatched = true
                                            AuthWebViewSupport.persistCookiesAsync(cm)
                                            onCompletePkce(url.orEmpty(), start.codeVerifier, start.clientUniqueKey)
                                        }
                                        return true
                                    }
                                    if (!pkceDispatched && !autoRetriedAuthorize && isTidalAuthenticatedLandingUrl(url)) {
                                        // User is already signed in on Tidal web; re-enter authorizeUrl once
                                        // so Tidal's live cookie completes the PKCE redirect automatically.
                                        autoRetriedAuthorize = true
                                        view?.loadUrl(start.authorizeUrl)
                                        return true
                                    }
                                    return false
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean = inspectTidalUrl(view, request?.url?.toString())

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        inspectTidalUrl(view, url)
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        inspectTidalUrl(view, url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (webViewDestroyed.get()) return
                                        AuthWebViewSupport.persistCookiesAsync(cm)
                                        injectConsentViewportFix(view)
                                        inspectTidalUrl(view, url)
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?,
                                    ): Boolean {
                                        if (webViewRef === view) {
                                            webViewRef = null
                                        }
                                        AuthWebViewSupport.destroyWebViewSafely(view, webViewDestroyed)
                                        return true
                                    }
                                }
                                loadUrl(start.authorizeUrl)
                                webViewRef = this
                            }
                        },
                        onRelease = { view ->
                            if (webViewRef === view) {
                                webViewRef = null
                            }
                            AuthWebViewSupport.destroyWebViewSafely(view, webViewDestroyed)
                        },
                    )
                }
            }
        } else {
            val sess = deviceSession
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (sess == null) {
                    CircularProgressIndicator(color = tokens.onSurfacePrimary)
                } else {
                    Text(
                        text = sess.userCode,
                        style = MaterialTheme.typography.displayMedium.copy(
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 4.sp,
                        ),
                        color = tokens.onSurfacePrimary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = sess.verificationUriComplete,
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onSurfaceSecondary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(22.dp))
                    Button(
                        onClick = {
                            dev.sonata.android.data.runCatchingUnit {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(sess.verificationUriComplete))
                                context.startActivity(intent)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = tokens.onSurfacePrimary,
                            contentColor = tokens.eclipseBase,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                    ) {
                        Text(
                            text = strings.providerAuthOpenTidalLink,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (deviceExpired) {
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                deviceSession = null
                                deviceExpired = false
                                onStartDeviceAuth(
                                    { next -> deviceSession = next },
                                    { err -> localError = err },
                                )
                            },
                        ) {
                            Text(strings.retry, color = tokens.onSurfacePrimary)
                        }
                    } else {
                        Spacer(Modifier.height(16.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = tokens.onSurfaceSecondary,
                            )
                            Text(
                                text = strings.providerAuthWaitingConfirmation,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.onSurfaceSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}
