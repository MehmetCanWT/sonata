/*
 * Native Qobuz Sign-In Screen for Sonata Android.
 *
 * Primary flow: Direct email/username + password form (hashed with MD5 in sonata-core;
 * password is never stored or logged, only the resulting `user_auth_token`).
 * Secondary flow: Web / SSO sign-in on `play.qobuz.com` (for Google/Apple Qobuz accounts)
 * with automatic session token inspection plus manual token paste option.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.components.AuthWebViewSupport
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

private const val QOBUZ_PLAY_URL = "https://play.qobuz.com/login"

internal val QOBUZ_COOKIE_ORIGINS = listOf(
    "https://play.qobuz.com",
    "https://www.qobuz.com",
    "https://qobuz.com",
    "https://api.qobuz.com",
)

internal fun clearQobuzWebViewSession() {
    clearWebViewOriginCookies(
        originsAndDomains = listOf(
            "https://play.qobuz.com" to ".qobuz.com",
            "https://www.qobuz.com" to ".qobuz.com",
            "https://qobuz.com" to ".qobuz.com",
            "https://api.qobuz.com" to ".qobuz.com",
        ),
        providerId = "qobuz",
    )
}

private fun isQobuzOrigin(url: String?): Boolean =
    AuthWebViewSupport.isAllowedOriginHost(url, setOf("qobuz.com"))

internal fun extractQobuzAuthToken(raw: String?): String? {
    val trimmed = raw?.trim()?.removeSurrounding("\"")?.replace("\\\"", "\"")?.trim().orEmpty()
    if (trimmed.length < 20 || trimmed.equals("null", ignoreCase = true) || trimmed.equals("undefined", ignoreCase = true)) {
        return null
    }
    if (trimmed.startsWith("{")) {
        val fromJson = runCatching {
            val obj = JSONObject(trimmed)
            obj.optString("user_auth_token", "").takeIf { it.length >= 20 }
                ?: obj.optString("auth_token", "").takeIf { it.length >= 20 }
                ?: obj.optJSONObject("user")?.optString("auth_token", "")?.takeIf { it.length >= 20 }
                ?: obj.optJSONObject("session")?.optString("user_auth_token", "")?.takeIf { it.length >= 20 }
        }.getOrNull()
        if (fromJson != null) return fromJson
    }
    if (trimmed.contains('=')) {
        for (part in trimmed.split(';')) {
            val p = part.trim()
            val eqIdx = p.indexOf('=')
            if (eqIdx > 0) {
                val key = p.substring(0, eqIdx).trim().lowercase()
                val value = p.substring(eqIdx + 1).trim().trim('"')
                if ((key == "user_auth_token" || key == "qobuz_user_auth_token") && value.length >= 20) {
                    return value
                }
            }
        }
        return null
    }
    if (trimmed.any { it.isWhitespace() }) return null
    return trimmed
}

private fun readCurrentQobuzCookieToken(cookieManager: CookieManager? = null): String? {
    val cm = cookieManager ?: runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
    for (origin in QOBUZ_COOKIE_ORIGINS) {
        val found = extractQobuzAuthToken(runCatching { cm.getCookie(origin) }.getOrNull())
        if (found != null) return found
    }
    return null
}

private const val QOBUZ_TOKEN_HOOK_JS = """
(function() {
  try {
    if (window.__sonataQobuzHooked) return;
    window.__sonataQobuzHooked = true;
    var report = function(val) {
      if (typeof val !== 'string') return;
      var v = val.trim();
      if (v.length >= 20 && window.SonataQobuzBridge && typeof window.SonataQobuzBridge.onToken === 'function') {
        window.SonataQobuzBridge.onToken(v);
      }
    };
    if (window.XMLHttpRequest && XMLHttpRequest.prototype && XMLHttpRequest.prototype.setRequestHeader) {
      var origHeader = XMLHttpRequest.prototype.setRequestHeader;
      XMLHttpRequest.prototype.setRequestHeader = function(name, value) {
        try {
          if (typeof name === 'string' && name.toLowerCase() === 'x-user-auth-token') report(String(value));
        } catch (e) {}
        return origHeader.apply(this, arguments);
      };
    }
    if (typeof window.fetch === 'function') {
      var origFetch = window.fetch;
      var inspectHeaders = function(headers) {
        if (!headers) return;
        if (typeof headers.get === 'function') {
          report(headers.get('x-user-auth-token') || headers.get('X-User-Auth-Token'));
        } else if (Array.isArray(headers)) {
          for (var i = 0; i < headers.length; i++) {
            if (headers[i] && String(headers[i][0]).toLowerCase() === 'x-user-auth-token') {
              report(String(headers[i][1]));
            }
          }
        } else if (typeof headers === 'object') {
          for (var k in headers) {
            if (Object.prototype.hasOwnProperty.call(headers, k) && k.toLowerCase() === 'x-user-auth-token') {
              report(String(headers[k]));
            }
          }
        }
      };
      window.fetch = function(input, init) {
        try {
          if (input && input.headers) inspectHeaders(input.headers);
          if (init && init.headers) inspectHeaders(init.headers);
        } catch (e) {}
        return origFetch.apply(this, arguments);
      };
    }
  } catch (e) {}
})();
"""

private const val QOBUZ_STORAGE_PROBE_JS = """
(function() {
  try {
    var stores = [window.localStorage, window.sessionStorage];
    for (var s = 0; s < stores.length; s++) {
      var st = stores[s];
      if (!st) continue;
      for (var i = 0; i < st.length; i++) {
        var k = st.key(i);
        var v = st.getItem(k) || "";
        if (v.indexOf("user_auth_token") !== -1) return v;
        if (k && k.toLowerCase().indexOf("token") !== -1 && v.length >= 20) return v;
      }
    }
    if (document.cookie && document.cookie.indexOf("user_auth_token") !== -1) {
      return document.cookie;
    }
  } catch (e) {}
  return "";
})();
"""

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun QobuzLoginScreen(
    submitting: Boolean,
    errorMessage: String?,
    onSubmitCredentials: (emailOrUsername: String, password: String) -> Unit,
    onSubmitToken: (userAuthToken: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current

    // 0 = Email & Password, 1 = Web / SSO (Google/Apple)
    var mode by remember { mutableIntStateOf(0) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var manualToken by remember { mutableStateOf("") }
    var tokenCaptured by remember { mutableStateOf(false) }
    var webViewAttempt by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var activeCookieManager by remember { mutableStateOf<CookieManager?>(null) }
    val webViewDestroyed = remember(webViewAttempt) { AtomicBoolean(false) }
    val attemptedTokens = remember { mutableSetOf<String>() }

    fun trySubmitCandidateToken(raw: String?): Boolean {
        if (tokenCaptured || submitting) return false
        val token = extractQobuzAuthToken(raw) ?: return false
        if (!attemptedTokens.add(token)) return false
        activeCookieManager?.let(AuthWebViewSupport::persistCookiesAsync)
        tokenCaptured = true
        onSubmitToken(token)
        return true
    }

    LaunchedEffect(errorMessage, submitting) {
        if (!submitting && !errorMessage.isNullOrBlank()) {
            tokenCaptured = false
        }
    }

    // Check existing WebView cookies immediately on open, and poll WebView storage in Web/SSO mode.
    LaunchedEffect(mode, tokenCaptured, submitting, webViewAttempt) {
        if (tokenCaptured || submitting) return@LaunchedEffect
        val existingCookieToken = readCurrentQobuzCookieToken(activeCookieManager)
        if (existingCookieToken != null && trySubmitCandidateToken(existingCookieToken)) {
            return@LaunchedEffect
        }
        if (mode != 1) return@LaunchedEffect
        while (!tokenCaptured && !submitting && !webViewDestroyed.get()) {
            delay(900L)
            if (webViewDestroyed.get()) break
            val cookieTok = readCurrentQobuzCookieToken(activeCookieManager)
            if (cookieTok != null && trySubmitCandidateToken(cookieTok)) break
            val wv = webViewRef ?: continue
            dev.sonata.android.data.runCatchingUnit {
                wv.evaluateJavascript(QOBUZ_STORAGE_PROBE_JS) { raw ->
                    if (!webViewDestroyed.get()) {
                        trySubmitCandidateToken(raw)
                    }
                }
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
            QobuzMarkGlyph(modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Qobuz",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.4.sp,
                    ),
                    color = tokens.onSurfacePrimary,
                )
                Text(
                    text = if (submitting || tokenCaptured) {
                        strings.providerAuthAutoDetected
                    } else if (mode == 0) {
                        strings.providerAuthQobuzSubtitle
                    } else {
                        strings.providerAuthWebSso
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                )
            }
            if (mode == 1) {
                TextButton(
                    enabled = !submitting,
                    onClick = {
                        tokenCaptured = false
                        attemptedTokens.clear()
                        clearQobuzWebViewSession()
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
            listOf(strings.providerAuthEmailPassword to 0, strings.providerAuthWebSso to 1).forEach { (label, idx) ->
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
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text(strings.providerAuthEmailOrUsername) },
                    singleLine = true,
                    enabled = !submitting,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Email,
                        imeAction = ImeAction.Next,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(strings.providerAuthPassword) },
                    singleLine = true,
                    enabled = !submitting,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { onSubmitCredentials(email.trim(), password) },
                    enabled = !submitting && email.isNotBlank() && password.isNotEmpty(),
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
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                key(webViewAttempt) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val cm = configureAuthWebView(this, providerId = "qobuz")
                                activeCookieManager = cm
                                addJavascriptInterface(
                                    object {
                                        @JavascriptInterface
                                        fun onToken(raw: String?) {
                                            if (webViewDestroyed.get()) return
                                            post {
                                                if (!webViewDestroyed.get() && isQobuzOrigin(url)) {
                                                    trySubmitCandidateToken(raw)
                                                }
                                            }
                                        }
                                    },
                                    "SonataQobuzBridge",
                                )
                                fun probeQobuzPage(view: WebView?) {
                                    if (tokenCaptured || view == null || webViewDestroyed.get()) return
                                    dev.sonata.android.data.runCatchingUnit { view.evaluateJavascript(QOBUZ_TOKEN_HOOK_JS, null) }
                                    val cookieTok = readCurrentQobuzCookieToken(cm)
                                    if (cookieTok != null && trySubmitCandidateToken(cookieTok)) return
                                    dev.sonata.android.data.runCatchingUnit {
                                        view.evaluateJavascript(QOBUZ_STORAGE_PROBE_JS) { raw ->
                                            if (!webViewDestroyed.get()) {
                                                trySubmitCandidateToken(raw)
                                            }
                                        }
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        if (view != null && !webViewDestroyed.get()) {
                                            dev.sonata.android.data.runCatchingUnit { view.evaluateJavascript(QOBUZ_TOKEN_HOOK_JS, null) }
                                        }
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        probeQobuzPage(view)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (webViewDestroyed.get()) return
                                        AuthWebViewSupport.persistCookiesAsync(cm)
                                        injectConsentViewportFix(view)
                                        probeQobuzPage(view)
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
                                            listOf("SonataQobuzBridge"),
                                        )
                                        return true
                                    }
                                }
                                loadUrl(QOBUZ_PLAY_URL)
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
                                listOf("SonataQobuzBridge"),
                            )
                        },
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = manualToken,
                        onValueChange = { manualToken = it },
                        label = { Text(strings.providerAuthQobuzTokenLabel) },
                        singleLine = true,
                        enabled = !submitting,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onSubmitToken(manualToken.trim()) },
                        enabled = !submitting && manualToken.trim().length >= 16,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = tokens.onSurfacePrimary,
                            contentColor = tokens.eclipseBase,
                        ),
                    ) {
                        Text(strings.signIn)
                    }
                }
            }
        }
    }
}
