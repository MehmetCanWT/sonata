/*
 * Native Deezer Sign-In Screen for Sonata Android.
 *
 * Primary flow: In-app WebView sign-in on `www.deezer.com/login` (email, Google, Apple, etc.)
 * that automatically extracts the authenticated `arl` session cookie once login completes.
 * Secondary flow: Direct manual `arl` cookie paste for power users.
 */
package dev.sonata.android.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.components.AuthWebViewSupport
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val DEEZER_LOGIN_URL = "https://www.deezer.com/login"
private const val DEEZER_HOME_URL = "https://www.deezer.com/"

internal val DEEZER_COOKIE_ORIGINS = listOf(
    "https://www.deezer.com",
    "https://deezer.com",
    "https://m.deezer.com",
    "https://account.deezer.com",
    "https://connect.deezer.com",
    "https://api.deezer.com",
    "https://www.deezer.com/us/",
    "https://www.deezer.com/tr/",
    "https://www.deezer.com/ru/",
    "https://www.deezer.com/en/",
)

private val DEEZER_ORIGINS_AND_DOMAINS = listOf(
    "https://www.deezer.com" to ".deezer.com",
    "https://deezer.com" to ".deezer.com",
    "https://m.deezer.com" to ".deezer.com",
    "https://account.deezer.com" to ".deezer.com",
    "https://connect.deezer.com" to ".deezer.com",
    "https://api.deezer.com" to ".deezer.com",
)

internal fun clearWebViewOriginCookies(
    originsAndDomains: List<Pair<String, String>>,
    providerId: String = "default",
) {
    AuthWebViewSupport.clearProviderCookies(providerId, originsAndDomains)
}

internal fun clearDeezerWebViewSession() {
    clearWebViewOriginCookies(
        originsAndDomains = DEEZER_ORIGINS_AND_DOMAINS,
        providerId = "deezer",
    )
}

internal suspend fun clearDeezerWebViewSessionSuspend() {
    AuthWebViewSupport.clearProviderCookiesSuspend(
        providerId = "deezer",
        originsAndDomains = DEEZER_ORIGINS_AND_DOMAINS,
    )
}

internal fun isDeezerExpiredArlError(errorMessage: String?): Boolean {
    val msg = errorMessage?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return false
    return listOf(
        "invalid", "expired", "auth", "session", "arl",
        "geçersiz", "süresi", "oturum",
        "истек", "неверн", "сесси",
    ).any { msg.contains(it) }
}

private fun isDeezerOrigin(url: String?): Boolean =
    AuthWebViewSupport.isAllowedOriginHost(url, setOf("deezer.com"))

internal fun isDeezerAccountOrHomeUrl(url: String?): Boolean {
    val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    val host = uri.host?.lowercase(Locale.ROOT) ?: return false
    if (host != "deezer.com" && !host.endsWith(".deezer.com")) return false
    val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
    if (path.contains("/login") || path.contains("/register") || path.contains("/signup") || path.contains("/password")) {
        return false
    }
    return host == "account.deezer.com" ||
        path.startsWith("/profile") ||
        path.startsWith("/account") ||
        path == "/" ||
        path.matches(Regex("^/[a-z]{2}(/.*)?$"))
}

private const val DEEZER_SESSION_PROBE_JS = """
(function() {
  try {
    if (window.__sonataDzProbing) return;
    if (location.hostname !== 'www.deezer.com' && location.hostname !== 'deezer.com') return;
    window.__sonataDzProbing = true;
    fetch('/ajax/gw-light.php?method=deezer.getUserData&input=3&api_version=1.0&api_token=', {
      method: 'POST',
      credentials: 'include',
      body: '{}'
    }).then(function(r) { return r.json(); }).then(function(data) {
      window.__sonataDzProbing = false;
      var uid = data && data.results && data.results.USER && data.results.USER.USER_ID;
      if (uid && Number(uid) > 0 && window.SonataDeezerBridge && typeof window.SonataDeezerBridge.onSessionActive === 'function') {
        window.SonataDeezerBridge.onSessionActive();
      }
    }).catch(function() { window.__sonataDzProbing = false; });
  } catch (e) { window.__sonataDzProbing = false; }
})();
"""

@SuppressLint("SetJavaScriptEnabled")
internal fun configureAuthWebView(
    webView: WebView,
    providerId: String = "default",
): CookieManager {
    webView.layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )
    webView.isNestedScrollingEnabled = true
    val cm = AuthWebViewSupport.attachProviderSession(webView, providerId)
    webView.settings.apply {
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        javaScriptCanOpenWindowsAutomatically = false
    }
    webView.webChromeClient = AuthWebViewSupport.createQuietWebChromeClient()
    return cm
}

internal fun injectConsentViewportFix(view: WebView?) {
    view ?: return
    val js = """
        (function() {
            try {
                if (!document.querySelector('meta[name="viewport"]')) {
                    var m = document.createElement('meta');
                    m.name = 'viewport';
                    m.content = 'width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes';
                    (document.head || document.documentElement).appendChild(m);
                }
                if (!document.getElementById('sonata-consent-fix')) {
                    var s = document.createElement('style');
                    s.id = 'sonata-consent-fix';
                    s.textContent =
                        '#didomi-host .didomi-popup-container, ' +
                        '#didomi-host .didomi-popup-view, ' +
                        '#onetrust-banner-sdk, #onetrust-pc-sdk, ' +
                        '[role="dialog"], [class*="cookie"], [id*="cookie"] {' +
                        '  max-width: 100vw !important;' +
                        '  max-height: 92vh !important;' +
                        '  overflow-y: auto !important;' +
                        '  box-sizing: border-box !important;' +
                        '}';
                    (document.head || document.documentElement).appendChild(s);
                }
            } catch (e) {}
        })();
    """.trimIndent()
    view.evaluateJavascript(js, null)
}

internal fun extractDeezerArlCookie(cookieHeader: String?): String? {
    val raw = cookieHeader?.trim().orEmpty()
    if (raw.isEmpty()) return null
    for (part in raw.split(';')) {
        val trimmed = part.trim()
        if (trimmed.startsWith("arl=")) {
            val token = trimmed.removePrefix("arl=").trim().trim('"')
            if (token.length >= 32) {
                return token
            }
        }
    }
    return null
}

internal fun readCurrentDeezerArl(cookieManager: CookieManager? = null): String? {
    val managers = LinkedHashSet<CookieManager>()
    if (cookieManager != null) managers.add(cookieManager)
    runCatching { AuthWebViewSupport.resolveProviderCookieManager("deezer") }.getOrNull()?.let { managers.add(it) }
    runCatching { CookieManager.getInstance() }.getOrNull()?.let { managers.add(it) }
    for (cm in managers) {
        for (origin in DEEZER_COOKIE_ORIGINS) {
            val found = extractDeezerArlCookie(runCatching { cm.getCookie(origin) }.getOrNull())
            if (found != null) return found
        }
    }
    return null
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DeezerLoginScreen(
    submitting: Boolean,
    errorMessage: String?,
    onSubmitArl: (arl: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val coroutineScope = rememberCoroutineScope()

    // 0 = Web Sign-In (auto-captures arl cookie), 1 = Manual ARL Token
    var mode by remember { mutableIntStateOf(0) }
    var manualArl by remember { mutableStateOf("") }
    var arlCaptured by remember { mutableStateOf(false) }
    var webAlreadyLoggedIn by remember { mutableStateOf(false) }
    var resettingSession by remember { mutableStateOf(false) }
    var autoResetAttempted by remember { mutableStateOf(false) }
    var webViewAttempt by remember { mutableIntStateOf(0) }
    var redirectedFromAccountToHome by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var activeCookieManager by remember { mutableStateOf<CookieManager?>(null) }
    val webViewDestroyed = remember(webViewAttempt) { AtomicBoolean(false) }
    val attemptedArls = remember { mutableSetOf<String>() }

    fun tryCaptureDeezerArl(forceRetry: Boolean = false): Boolean {
        if (resettingSession || submitting || (!forceRetry && arlCaptured)) return false
        val arl = readCurrentDeezerArl(activeCookieManager) ?: return false
        if (!forceRetry && !attemptedArls.add(arl)) return false
        if (forceRetry) attemptedArls.add(arl)
        val cm = activeCookieManager
            ?: runCatching { AuthWebViewSupport.resolveProviderCookieManager("deezer") }.getOrNull()
        if (cm != null) {
            AuthWebViewSupport.persistCookiesAsync(cm)
        }
        arlCaptured = true
        webAlreadyLoggedIn = false
        onSubmitArl(arl)
        return true
    }

    fun resetWebSessionAndReload() {
        if (resettingSession || submitting) return
        resettingSession = true
        arlCaptured = false
        webAlreadyLoggedIn = false
        redirectedFromAccountToHome = false
        attemptedArls.clear()
        val currentView = webViewRef
        coroutineScope.launch {
            clearDeezerWebViewSessionSuspend()
            currentView?.apply {
                clearCache(true)
                clearHistory()
                clearFormData()
            }
            webViewAttempt += 1
            resettingSession = false
        }
    }

    // If an auto-submitted ARL was rejected by Deezer, unlock capture and auto-reset stale cookies once.
    LaunchedEffect(errorMessage, submitting) {
        if (!submitting && !errorMessage.isNullOrBlank()) {
            arlCaptured = false
            if (mode == 0 && !autoResetAttempted && isDeezerExpiredArlError(errorMessage)) {
                autoResetAttempted = true
                resetWebSessionAndReload()
            }
        }
    }

    // Immediately detect an already-signed-in Deezer session on open, then keep polling while WebView is active.
    LaunchedEffect(mode, arlCaptured, submitting, resettingSession, webViewAttempt) {
        if (mode != 0 || arlCaptured || submitting || resettingSession) return@LaunchedEffect
        if (tryCaptureDeezerArl()) return@LaunchedEffect
        while (!arlCaptured && !submitting && !resettingSession) {
            delay(800L)
            if (tryCaptureDeezerArl()) break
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
            DeezerMarkGlyph(modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Deezer",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.4.sp,
                    ),
                    color = tokens.onSurfacePrimary,
                )
                Text(
                    text = if (submitting || arlCaptured) {
                        strings.providerAuthAutoDetected
                    } else if (mode == 0) {
                        strings.providerAuthDeezerSubtitle
                    } else {
                        strings.providerAuthArlCookie
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                )
            }
            if (mode == 0) {
                TextButton(
                    enabled = !submitting && !resettingSession,
                    onClick = { resetWebSessionAndReload() },
                ) {
                    Text(
                        text = strings.providerAuthSwitchAccount,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.petalLavender,
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val pillShape = RoundedCornerShape(percent = 50)
            listOf(strings.providerAuthWebSignIn to 0, strings.providerAuthArlToken to 1).forEach { (label, idx) ->
                val active = mode == idx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(pillShape)
                        .background(if (active) tokens.onSurfacePrimary else tokens.eclipseCard)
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

        if (!errorMessage.isNullOrBlank()) {
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = tokens.destructive,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        if (mode == 0) {
            if (webAlreadyLoggedIn && !submitting && !arlCaptured && !resettingSession) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(tokens.eclipseCard)
                        .border(0.75.dp, tokens.cardStroke, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = strings.providerAuthAlreadyLoggedInHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onSurfacePrimary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                attemptedArls.clear()
                                webViewRef?.evaluateJavascript(DEEZER_SESSION_PROBE_JS, null)
                                tryCaptureDeezerArl(forceRetry = true)
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = tokens.onSurfacePrimary,
                                contentColor = tokens.eclipseBase,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = strings.providerAuthUseCurrentSession,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            )
                        }
                        TextButton(
                            onClick = { resetWebSessionAndReload() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = strings.providerAuthResetWebSession,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.petalLavender,
                            )
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                key(webViewAttempt) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val cm = configureAuthWebView(this, providerId = "deezer")
                                activeCookieManager = cm
                                addJavascriptInterface(
                                    object {
                                        @JavascriptInterface
                                        fun onSessionActive() {
                                            if (webViewDestroyed.get()) return
                                            post {
                                                if (!webViewDestroyed.get() && isDeezerOrigin(url)) {
                                                    if (!tryCaptureDeezerArl() && !submitting && !arlCaptured) {
                                                        webAlreadyLoggedIn = true
                                                    }
                                                }
                                            }
                                        }
                                    },
                                    "SonataDeezerBridge",
                                )
                                fun handleDeezerUrlState(view: WebView?, url: String?) {
                                    if (webViewDestroyed.get()) return
                                    if (tryCaptureDeezerArl()) return
                                    if (view == null || url.isNullOrBlank()) return
                                    val lower = url.lowercase(Locale.ROOT)
                                    // If already logged into Deezer and redirected onto account.deezer.com,
                                    // hop once to www.deezer.com so the gateway refreshes/issues the arl cookie.
                                    if (lower.startsWith("https://account.deezer.com") &&
                                        !lower.contains("/login") &&
                                        !lower.contains("/signup") &&
                                        !lower.contains("/register") &&
                                        !redirectedFromAccountToHome
                                    ) {
                                        webAlreadyLoggedIn = true
                                        redirectedFromAccountToHome = true
                                        view.loadUrl(DEEZER_HOME_URL)
                                        return
                                    }
                                    if (isDeezerAccountOrHomeUrl(url)) {
                                        webAlreadyLoggedIn = true
                                        dev.sonata.android.data.runCatchingUnit { view.evaluateJavascript(DEEZER_SESSION_PROBE_JS, null) }
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        if (!webViewDestroyed.get()) {
                                            tryCaptureDeezerArl()
                                        }
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        handleDeezerUrlState(view, url)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        if (webViewDestroyed.get()) return
                                        AuthWebViewSupport.persistCookiesAsync(cm)
                                        injectConsentViewportFix(view)
                                        handleDeezerUrlState(view, url)
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?,
                                    ): Boolean {
                                        if (webViewRef === view) {
                                            webViewRef = null
                                            activeCookieManager = null
                                        }
                                        AuthWebViewSupport.destroyWebViewSafely(
                                            view,
                                            webViewDestroyed,
                                            listOf("SonataDeezerBridge"),
                                        )
                                        return true
                                    }
                                }
                                loadUrl(DEEZER_LOGIN_URL)
                                webViewRef = this
                            }
                        },
                        onRelease = { view ->
                            if (webViewRef === view) {
                                webViewRef = null
                                activeCookieManager = null
                            }
                            AuthWebViewSupport.destroyWebViewSafely(
                                view,
                                webViewDestroyed,
                                listOf("SonataDeezerBridge"),
                            )
                        },
                    )
                }
                if (submitting || resettingSession) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(tokens.eclipseBase.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = tokens.onSurfacePrimary)
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = strings.providerAuthDeezerArlHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                )
                OutlinedTextField(
                    value = manualArl,
                    onValueChange = { manualArl = it },
                    label = { Text(strings.providerAuthDeezerArlLabel) },
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { onSubmitArl(manualArl.trim()) },
                    enabled = !submitting && manualArl.trim().isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = tokens.onSurfacePrimary,
                        contentColor = tokens.eclipseBase,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    if (submitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = tokens.eclipseBase,
                        )
                    } else {
                        Text(strings.signIn, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
