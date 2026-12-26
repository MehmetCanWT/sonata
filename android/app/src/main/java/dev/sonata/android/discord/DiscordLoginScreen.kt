@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.discord

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.http.SslError
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import dev.sonata.android.SquirclePillShape
import dev.sonata.android.ui.components.AuthWebViewSupport
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val DISCORD_LOGIN_URL = "https://discord.com/login"
internal const val DISCORD_TOKEN_ALERT_PREFIX = "SONATA_DISCORD_TOKEN:"
internal const val DISCORD_TOKEN_POLL_ATTEMPTS = 60
internal const val DISCORD_TOKEN_POLL_INTERVAL_MS = 500L
private const val ERR_ABORTED = -3
private const val ERR_UNSUPPORTED_SCHEME = -10

internal val DISCORD_COOKIE_ORIGINS = listOf(
    "https://discord.com",
    "https://ptb.discord.com",
    "https://canary.discord.com",
    "https://discordapp.com",
)

private val DISCORD_COOKIE_ORIGIN_PAIRS = listOf(
    "https://discord.com" to ".discord.com",
    "https://ptb.discord.com" to ".discord.com",
    "https://canary.discord.com" to ".discord.com",
    "https://discordapp.com" to ".discordapp.com",
)

/**
 * Clears Discord WebView cookies and storage across both the isolated `"discord"` Chromium
 * profile (when supported) and the legacy default cookie store.
 */
fun clearDiscordWebViewSession() {
    AuthWebViewSupport.clearProviderCookies("discord", DISCORD_COOKIE_ORIGIN_PAIRS)
}

internal sealed interface DiscordTokenValidationResult {
    data class Valid(val userId: String, val username: String?) : DiscordTokenValidationResult
    data object Unauthorized : DiscordTokenValidationResult
    data object TransientFailure : DiscordTokenValidationResult
}

internal fun extractCookieNames(cookieHeader: String?): List<String> {
    if (cookieHeader.isNullOrBlank()) return emptyList()
    return cookieHeader.split(';')
        .mapNotNull { part ->
            val name = part.substringBefore('=', "").trim()
            name.takeIf { it.isNotEmpty() }
        }
        .distinct()
}

private fun clearDiscordSessionStorage() {
    clearDiscordWebViewSession()
}

/**
 * Idempotent hook installed on Discord pages to observe the session token written to
 * `Storage.prototype.setItem('token', ...)` or sent via `Authorization` headers on
 * same-origin XHR/fetch requests after the user completes interactive login.
 */
private const val DISCORD_TOKEN_HOOK_JS =
    """
    (function() {
      try {
        if (window.__sonataDiscordHooked) return;
        window.__sonataDiscordHooked = true;
        window.__sonataDiscordToken = window.__sonataDiscordToken || null;
        var capture = function(raw) {
          if (typeof raw !== 'string') return;
          var cleaned = raw.trim();
          if (cleaned.length >= 2 && cleaned.charAt(0) === '"' && cleaned.charAt(cleaned.length - 1) === '"') {
            cleaned = cleaned.slice(1, -1).trim();
          }
          if (cleaned.length >= 20 && cleaned !== 'null' && cleaned !== 'undefined' &&
              !/^Bot\s/i.test(cleaned) && !/^Bearer\s/i.test(cleaned) && !/\s/.test(cleaned)) {
            window.__sonataDiscordToken = cleaned;
            try {
              if (window.SonataDiscordBridge && typeof window.SonataDiscordBridge.onToken === 'function') {
                window.SonataDiscordBridge.onToken(cleaned);
              }
            } catch (e) {}
          }
        };
        if (window.Storage && Storage.prototype && Storage.prototype.setItem) {
          var origSetItem = Storage.prototype.setItem;
          Storage.prototype.setItem = function(k, v) {
            try {
              if (k === 'token' && typeof v === 'string') capture(v);
            } catch (e) {}
            return origSetItem.apply(this, arguments);
          };
        }
        if (window.XMLHttpRequest && XMLHttpRequest.prototype) {
          if (XMLHttpRequest.prototype.open) {
            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(method, url) {
              try {
                this.__sonataUrl = typeof url === 'string' ? url : String(url || '');
              } catch (e) {}
              return origOpen.apply(this, arguments);
            };
          }
          if (XMLHttpRequest.prototype.setRequestHeader) {
            var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
            XMLHttpRequest.prototype.setRequestHeader = function(name, value) {
              try {
                if (typeof name === 'string' && name.toLowerCase() === 'authorization' && typeof value === 'string') {
                  capture(value);
                }
              } catch (e) {}
              return origSetHeader.apply(this, arguments);
            };
          }
          if (XMLHttpRequest.prototype.send) {
            var origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.send = function() {
              try {
                var xhr = this;
                xhr.addEventListener('load', function() {
                  try {
                    var reqUrl = String(xhr.__sonataUrl || '');
                    if (/\/api\/v\d+\/auth\//i.test(reqUrl) && typeof xhr.responseText === 'string') {
                      var data = JSON.parse(xhr.responseText);
                      if (data && typeof data.token === 'string') capture(data.token);
                    }
                  } catch (e) {}
                });
              } catch (e) {}
              return origSend.apply(this, arguments);
            };
          }
        }
        if (typeof window.fetch === 'function') {
          var origFetch = window.fetch;
          var inspectHeaders = function(headers) {
            if (!headers) return;
            if (typeof headers.get === 'function') {
              capture(headers.get('authorization') || headers.get('Authorization'));
            } else if (Array.isArray(headers)) {
              for (var i = 0; i < headers.length; i++) {
                if (headers[i] && String(headers[i][0]).toLowerCase() === 'authorization') {
                  capture(String(headers[i][1]));
                }
              }
            } else if (typeof headers === 'object') {
              for (var key in headers) {
                if (Object.prototype.hasOwnProperty.call(headers, key) && key.toLowerCase() === 'authorization') {
                  capture(String(headers[key]));
                }
              }
            }
          };
          window.fetch = function(input, init) {
            var reqUrl = '';
            try {
              reqUrl = typeof input === 'string' ? input : (input && input.url ? String(input.url) : '');
              if (input && input.headers) inspectHeaders(input.headers);
              if (init && init.headers) inspectHeaders(init.headers);
            } catch (e) {}
            var promise = origFetch.apply(this, arguments);
            try {
              if (/\/api\/v\d+\/auth\//i.test(reqUrl) && promise && typeof promise.then === 'function') {
                promise.then(function(res) {
                  try {
                    if (res && typeof res.clone === 'function') {
                      res.clone().json().then(function(data) {
                        if (data && typeof data.token === 'string') capture(data.token);
                      }).catch(function() {});
                    }
                  } catch (e) {}
                }).catch(function() {});
              }
            } catch (e) {}
            return promise;
          };
        }
        if (window.WebSocket && WebSocket.prototype && WebSocket.prototype.send) {
          var origWsSend = WebSocket.prototype.send;
          WebSocket.prototype.send = function(data) {
            try {
              if (typeof data === 'string' && data.indexOf('"token"') !== -1) {
                var parsed = JSON.parse(data);
                if (parsed && parsed.d && typeof parsed.d.token === 'string') {
                  capture(parsed.d.token);
                }
              }
            } catch (e) {}
            return origWsSend.apply(this, arguments);
          };
        }
      } catch (e) {}
    })();
    """

/**
 * Evaluates in-page token capture sources (captured hook, webpack module, localStorage, iframe)
 * and returns the raw token string directly through `WebView.evaluateJavascript`.
 */
private const val DISCORD_TOKEN_READ_JS =
    """
    (function() {
      try {
        if (window.__sonataDiscordToken) return window.__sonataDiscordToken;
      } catch (e) {}
      try {
        if (window.localStorage) {
          var direct = window.localStorage.getItem('token');
          if (direct) return direct;
        }
      } catch (e) {}
      try {
        if (window.webpackChunkdiscord_app && typeof window.webpackChunkdiscord_app.push === 'function') {
          var foundTok = null;
          window.webpackChunkdiscord_app.push([[Symbol()], {}, function(req) {
            try {
              var cache = req && req.c ? req.c : null;
              if (!cache) return;
              for (var id in cache) {
                if (!Object.prototype.hasOwnProperty.call(cache, id)) continue;
                var exp = cache[id] && cache[id].exports;
                if (!exp) continue;
                if (typeof exp.getToken === 'function') {
                  var directTok = exp.getToken();
                  if (typeof directTok === 'string' && directTok.length >= 20) {
                    foundTok = directTok;
                    break;
                  }
                }
                if (typeof exp === 'object') {
                  var expKeys = Object.keys(exp);
                  for (var k = 0; k < expKeys.length; k++) {
                    var val = exp[expKeys[k]];
                    if (val && typeof val.getToken === 'function') {
                      var tok = val.getToken();
                      if (typeof tok === 'string' && tok.length >= 20) {
                        foundTok = tok;
                        break;
                      }
                    }
                  }
                  if (foundTok) break;
                }
              }
            } catch (inner) {}
          }]);
          if (foundTok) return foundTok;
        }
      } catch (e) {}
      try {
        if (document.body) {
          var iframe = document.createElement('iframe');
          iframe.style.display = 'none';
          document.body.appendChild(iframe);
          var raw = iframe.contentWindow && iframe.contentWindow.localStorage
            ? iframe.contentWindow.localStorage.getItem('token')
            : null;
          iframe.remove();
          if (raw) return raw;
        }
      } catch (e) {}
      return null;
    })();
    """

/**
 * Strips Android WebView markers (`; wv` and `Version/x.y`) from [userAgent] so
 * Discord's web sign-in flow allows modern 2FA and passkey prompts.
 */
internal fun sanitizeDiscordUserAgent(userAgent: String): String =
    AuthWebViewSupport.sanitizeBrowserUserAgent(userAgent)

/**
 * Returns true only for HTTPS origins on `discord.com` or its subdomains.
 */
internal fun isAllowedDiscordOrigin(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = runCatching { URI(url) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "https") return false
    val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
    return host == "discord.com" || host.endsWith(".discord.com")
}

/**
 * Returns true for HTTPS Discord API requests where an `Authorization` header may carry
 * the authenticated user session token.
 */
internal fun isAllowedDiscordApiUrl(url: String?): Boolean {
    if (!isAllowedDiscordOrigin(url)) return false
    val parsed = runCatching { URI(url) }.getOrNull() ?: return false
    val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
    return path.startsWith("/api/")
}

/**
 * Enforces an HTTPS host allowlist for Discord sign-in WebView top-level navigations.
 */
internal fun isAllowedDiscordNavigationUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = runCatching { URI(url) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "https") return false
    val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
    return host == "discord.com" ||
        host.endsWith(".discord.com") ||
        host == "discordapp.com" ||
        host.endsWith(".discordapp.com") ||
        host == "discord.gg" ||
        host.endsWith(".discord.gg") ||
        host == "hcaptcha.com" ||
        host.endsWith(".hcaptcha.com") ||
        host == "challenges.cloudflare.com" ||
        host == "cloudflare.com" ||
        host.endsWith(".cloudflare.com") ||
        host == "recaptcha.net" ||
        host.endsWith(".recaptcha.net") ||
        host == "gstatic.com" ||
        host.endsWith(".gstatic.com") ||
        host == "google.com" ||
        host.endsWith(".google.com") ||
        host == "arkoselabs.com" ||
        host.endsWith(".arkoselabs.com") ||
        host == "funcaptcha.com" ||
        host.endsWith(".funcaptcha.com")
}

/**
 * Returns true if a WebView navigation should be allowed for either main-frame or subframe
 * requests while blocking deep-link schemes (`discord://`, `intent://`) that would leave WebView.
 */
internal fun shouldAllowDiscordWebViewRequest(url: String?, isForMainFrame: Boolean): Boolean {
    if (url.isNullOrBlank()) return false
    val parsed = runCatching { URI(url) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
    if (!isForMainFrame) {
        return scheme == "https" || scheme == "about" || scheme == "blob" || scheme == "data"
    }
    return isAllowedDiscordNavigationUrl(url)
}

/**
 * Returns true once the WebView URL is on `https://discord.com` outside `/login` and `/register`.
 */
internal fun isDiscordAuthenticatedUrl(url: String?): Boolean {
    if (!isAllowedDiscordOrigin(url)) return false
    val parsed = runCatching { URI(url) }.getOrNull() ?: return false
    val path = parsed.path?.lowercase(Locale.ROOT).orEmpty()
    if (path.isEmpty() || path == "/") return false
    if (path == "/login" || path.startsWith("/login/")) return false
    if (path == "/register" || path.startsWith("/register/")) return false
    return true
}

/**
 * Parses a Discord token delivered through `WebChromeClient.onJsAlert`, returning
 * null for unrelated alerts or invalid/empty payloads.
 */
internal fun extractTokenFromJsAlert(message: String?): String? {
    if (message.isNullOrBlank() || !message.startsWith(DISCORD_TOKEN_ALERT_PREFIX)) {
        return null
    }
    return DiscordApplication.sanitizeToken(message.removePrefix(DISCORD_TOKEN_ALERT_PREFIX))
}

/**
 * Parses the JSON-encoded string returned by `WebView.evaluateJavascript` (handling
 * double-escaped JSON strings like `"\"token\""` as well as plain `"token"`).
 */
internal fun extractTokenFromJsEvalResult(rawResult: String?): String? {
    if (rawResult.isNullOrBlank()) return null
    val trimmed = rawResult.trim()
    if (trimmed.equals("null", ignoreCase = true) || trimmed.equals("undefined", ignoreCase = true)) {
        return null
    }
    val decoded = runCatching {
        JSONObject("""{"v":$trimmed}""").optString("v", "")
    }.getOrDefault(trimmed)
    return DiscordApplication.sanitizeToken(decoded)
}

/**
 * Validates a candidate Discord user token against `GET /api/v9/users/@me` before persisting it.
 */
internal fun validateDiscordUserToken(
    httpClient: OkHttpClient,
    rawToken: String,
    cookieHeader: String? = null,
    locale: String = Locale.getDefault().toLanguageTag(),
): DiscordTokenValidationResult {
    val token = DiscordApplication.sanitizeToken(rawToken) ?: return DiscordTokenValidationResult.Unauthorized
    val normalizedLocale = locale.ifBlank { "en-US" }
    val requestBuilder = Request.Builder()
        .url(DiscordApplication.CURRENT_USER_URL)
        .header("Authorization", token)
        .header("User-Agent", DiscordApplication.GATEWAY_USER_AGENT)
        .header("X-Super-Properties", DiscordApplication.buildSuperPropertiesBase64(normalizedLocale))
        .header("Accept", "application/json")
    // Never mix WebView Chrome cookies with the Discord-Android native client fingerprint.
    val request = requestBuilder.get().build()

    return try {
        httpClient.newCall(request).execute().use { response ->
            when {
                response.code == 401 -> DiscordTokenValidationResult.Unauthorized
                response.code == 403 || response.code == 429 || !response.isSuccessful ->
                    DiscordTokenValidationResult.TransientFailure
                else -> {
                    val body = response.body.string().orEmpty()
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                        ?: return DiscordTokenValidationResult.TransientFailure
                    val userId = obj.optString("id", "").trim()
                    if (userId.isEmpty()) {
                        DiscordTokenValidationResult.Unauthorized
                    } else {
                        val username = obj.optString("global_name", "").takeIf { it.isNotBlank() }
                            ?: obj.optString("username", "").takeIf { it.isNotBlank() }
                        DiscordTokenValidationResult.Valid(userId = userId, username = username)
                    }
                }
            }
        }
    } catch (_: Throwable) {
        DiscordTokenValidationResult.TransientFailure
    }
}

private val SHARED_VALIDATION_HTTP_CLIENT: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()
}

/**
 * Explicit user consent dialog explaining how Discord user-token Rich Presence works
 * before opening the in-app Discord login WebView.
 */
@Composable
fun DiscordConsentWarningDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    containerColor: Color = Color(0xFF161820),
    titleColor: Color = Color(0xFFF3F6FC),
    bodyColor: Color = Color(0xFFB4BCCB),
    accentColor: Color = Color(0xFF5865F2),
) {
    val strings = LocalSonataStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = containerColor,
        titleContentColor = titleColor,
        textContentColor = bodyColor,
        title = {
            Text(
                text = strings.discordConsentTitle,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Text(
                text = strings.discordConsentBody,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = strings.discordConsentContinue,
                    color = accentColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = strings.cancel,
                    color = titleColor,
                )
            }
        },
    )
}

/**
 * In-app WebView sign-in sheet for Discord Rich Presence.
 *
 * Strips `; wv` and `Version/...` from the User-Agent so modern 2FA/passkeys work cleanly,
 * tracks React SPA route transitions via `doUpdateVisitedHistory`, observes authenticated
 * Discord API `Authorization` headers and localStorage/iframe tokens without logging secrets,
 * and validates the captured session against `/api/v9/users/@me` before finishing sign-in.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DiscordLoginScreen(
    onTokenCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
    requireConsent: Boolean = false,
) {
    var consentAccepted by remember(requireConsent) { mutableStateOf(!requireConsent) }
    var onAuthenticatedRoute by remember { mutableStateOf(false) }
    var verifyingSession by remember { mutableStateOf(false) }
    var verificationFailed by remember { mutableStateOf(false) }
    var rendererGone by remember { mutableStateOf(false) }
    var webViewUnavailable by remember { mutableStateOf(false) }
    var loadErrorDetail by remember { mutableStateOf<String?>(null) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var webViewAttempt by remember { mutableIntStateOf(0) }
    var activeWebView by remember { mutableStateOf<WebView?>(null) }
    var activeCookieManager by remember { mutableStateOf<CookieManager?>(null) }
    val webViewDestroyed = remember(webViewAttempt) { AtomicBoolean(false) }
    var manualTokenMode by remember { mutableStateOf(false) }
    var manualTokenInput by remember { mutableStateOf("") }
    var manualTokenError by remember { mutableStateOf<String?>(null) }

    val capturedOnce = remember { AtomicBoolean(false) }
    val rejectedTokens = remember { Collections.synchronizedSet(HashSet<String>()) }
    val inFlightTokens = remember { Collections.synchronizedSet(HashSet<String>()) }
    val validationHttpClient = SHARED_VALIDATION_HTTP_CLIENT
    val coroutineScope = rememberCoroutineScope()
    var tokenPollJob by remember { mutableStateOf<Job?>(null) }
    val strings = LocalSonataStrings.current

    DisposableEffect(Unit) {
        onDispose {
            tokenPollJob?.cancel()
            tokenPollJob = null
        }
    }

    if (!consentAccepted) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0B10).copy(alpha = 0.72f)),
        ) {
            DiscordConsentWarningDialog(
                onConfirm = { consentAccepted = true },
                onDismiss = onDismiss,
            )
        }
        return
    }

    fun submitCandidateToken(rawCandidate: String?, source: String = "unknown") {
        val token = DiscordApplication.sanitizeToken(rawCandidate) ?: return
        // Match BitChord: ignore short/intermediate pre-auth tokens that aren't 3-segment user tokens.
        if (token.length < 50 || token.count { it == '.' } != 2) return
        if (capturedOnce.get() || rejectedTokens.contains(token) || !inFlightTokens.add(token)) {
            return
        }
        val fp = DiscordApplication.tokenFingerprint(token)
        android.util.Log.i("SonataDiscordRpc", "Candidate token from=$source fp=$fp len=${token.length}")
        // Match BitChord's DiscordLoginScreen flow: do NOT fire a fake Discord-Android REST
        // /users/@me call right after the WebView logs in (avoids dual-client fingerprint flags);
        // persist cookies and let the Gateway IDENTIFY verify the session directly.
        if (source == "localStorage" || source == "jsAlert" || source == "jsBridge") {
            if (capturedOnce.compareAndSet(false, true)) {
                inFlightTokens.remove(token)
                tokenPollJob?.cancel()
                tokenPollJob = null
                activeCookieManager?.let { cm -> AuthWebViewSupport.persistCookiesAsync(cm) }
                onTokenCaptured(token)
                return
            }
        }
        coroutineScope.launch(Dispatchers.Main) {
            verifyingSession = true
            verificationFailed = false
            val cm = activeCookieManager ?: runCatching { CookieManager.getInstance() }.getOrNull()
            val locale = Locale.getDefault().toLanguageTag()
            val result = withContext(Dispatchers.IO) {
                validateDiscordUserToken(
                    httpClient = validationHttpClient,
                    rawToken = token,
                    cookieHeader = null,
                    locale = locale,
                )
            }
            inFlightTokens.remove(token)
            val resultLabel = when (result) {
                is DiscordTokenValidationResult.Valid -> "Valid"
                DiscordTokenValidationResult.Unauthorized -> "Unauthorized"
                DiscordTokenValidationResult.TransientFailure -> "TransientFailure"
            }
            android.util.Log.i("SonataDiscordRpc", "Validation fp=$fp result=$resultLabel")
            when (result) {
                is DiscordTokenValidationResult.Valid -> {
                    if (capturedOnce.compareAndSet(false, true)) {
                        tokenPollJob?.cancel()
                        tokenPollJob = null
                        if (cm != null) {
                            AuthWebViewSupport.persistCookiesAsync(cm)
                        }
                        onTokenCaptured(token)
                    }
                }
                DiscordTokenValidationResult.Unauthorized -> {
                    rejectedTokens.add(token)
                    // Purge the dead/revoked token from WebView storage & cookies so login never loops on it.
                    if (!capturedOnce.get()) {
                        verifyingSession = false
                        tokenPollJob?.cancel()
                        tokenPollJob = null
                        onAuthenticatedRoute = false
                        val wv = activeWebView
                        if (wv != null && !webViewDestroyed.get()) {
                            dev.sonata.android.data.runCatchingUnit {
                                wv.evaluateJavascript(
                                    "(function(){try{window.localStorage.removeItem('token');window.sessionStorage.clear();}catch(e){}})();",
                                    null,
                                )
                            }
                            dev.sonata.android.data.runCatchingUnit { cm?.removeAllCookies { AuthWebViewSupport.persistCookiesAsync(cm) } }
                            dev.sonata.android.data.runCatchingUnit { android.webkit.WebStorage.getInstance().deleteOrigin("https://discord.com") }
                            dev.sonata.android.data.runCatchingUnit { android.webkit.WebStorage.getInstance().deleteOrigin("https://discordapp.com") }
                            dev.sonata.android.data.runCatchingUnit { wv.loadUrl(DISCORD_LOGIN_URL) }
                        }
                    }
                }
                DiscordTokenValidationResult.TransientFailure -> {
                    if (!capturedOnce.get()) {
                        verifyingSession = false
                        verificationFailed = true
                    }
                }
            }
        }
    }

    fun probeWebViewForToken(webView: WebView?) {
        if (webView == null || capturedOnce.get() || webViewDestroyed.get()) return
        dev.sonata.android.data.runCatchingUnit {
            webView.evaluateJavascript(DISCORD_TOKEN_READ_JS) { rawResult ->
                if (webViewDestroyed.get() || capturedOnce.get()) return@evaluateJavascript
                val candidate = extractTokenFromJsEvalResult(rawResult)
                if (candidate != null) {
                    submitCandidateToken(candidate, source = "localStorage")
                }
            }
        }
    }

    fun startTokenProbeLoop(webView: WebView?) {
        if (webView == null || capturedOnce.get() || webViewDestroyed.get()) return
        tokenPollJob?.cancel()
        tokenPollJob = coroutineScope.launch(Dispatchers.Main) {
            repeat(DISCORD_TOKEN_POLL_ATTEMPTS) {
                if (!isActive || capturedOnce.get() || webViewDestroyed.get()) return@launch
                probeWebViewForToken(webView)
                delay(DISCORD_TOKEN_POLL_INTERVAL_MS)
            }
            if (isActive && !capturedOnce.get() && onAuthenticatedRoute && !verifyingSession) {
                verificationFailed = true
            }
        }
    }

    val subtitleText = when {
        verifyingSession -> strings.discordSignInVerifying
        verificationFailed -> strings.discordSignInVerifyFailed
        onAuthenticatedRoute -> strings.discordSignInCompleting
        else -> strings.discordSignInSubtitle
    }
    val subtitleColor = when {
        verificationFailed -> Color(0xFFFF6B6B)
        verifyingSession || onAuthenticatedRoute -> Color(0xFF56D364)
        else -> Color(0xFF8B94A7)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0B10))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = strings.close,
                    tint = Color(0xFFF3F6FC),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp),
            ) {
                Text(
                    text = strings.discordSignInTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF3F6FC),
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.labelSmall,
                    color = subtitleColor,
                )
            }
            if (verificationFailed && !capturedOnce.get() && !manualTokenMode) {
                TextButton(
                    onClick = {
                        verificationFailed = false
                        rejectedTokens.clear()
                        startTokenProbeLoop(activeWebView)
                    },
                ) {
                    Text(
                        text = strings.retry,
                        color = Color(0xFF5865F2),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (!manualTokenMode) {
                TextButton(
                    onClick = {
                        manualTokenMode = true
                        manualTokenError = null
                    },
                ) {
                    Text(
                        text = strings.discordTokenTab,
                        color = Color(0xFF9AA8FF),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                TextButton(
                    onClick = {
                        tokenPollJob?.cancel()
                        tokenPollJob = null
                        capturedOnce.set(false)
                        onAuthenticatedRoute = false
                        verifyingSession = false
                        verificationFailed = false
                        rejectedTokens.clear()
                        inFlightTokens.clear()
                        clearDiscordSessionStorage()
                        activeWebView?.apply {
                            clearCache(true)
                            clearHistory()
                            clearFormData()
                        }
                        webViewAttempt += 1
                    },
                ) {
                    Text(
                        text = strings.providerAuthSwitchAccount,
                        color = Color(0xFF9AA8FF),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (manualTokenMode) {
                TextButton(
                    onClick = {
                        manualTokenMode = false
                        manualTokenError = null
                    },
                ) {
                    Text(
                        text = strings.discordWebTab,
                        color = Color(0xFF9AA8FF),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        if (!manualTokenMode && loadErrorDetail == null && !rendererGone && !webViewUnavailable && loadProgress < 100) {
            if (loadProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { loadProgress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = Color(0xFF5865F2),
                    trackColor = Color(0xFF161820),
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                    color = Color(0xFF5865F2),
                    trackColor = Color(0xFF161820),
                )
            }
        }

        if (manualTokenMode) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = strings.discordManualTokenTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF3F6FC),
                )
                Text(
                    text = strings.discordManualTokenHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF9DA7BC),
                )
                OutlinedTextField(
                    value = manualTokenInput,
                    onValueChange = {
                        manualTokenInput = it
                        manualTokenError = null
                    },
                    label = { Text(strings.discordManualTokenLabel) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color(0xFFF3F6FC),
                        unfocusedTextColor = Color(0xFFF3F6FC),
                        focusedBorderColor = Color(0xFF5865F2),
                        unfocusedBorderColor = Color(0xFF2B3144),
                        focusedLabelColor = Color(0xFF9AA8FF),
                        unfocusedLabelColor = Color(0xFF8B94A7),
                    ),
                )
                if (!manualTokenError.isNullOrBlank()) {
                    Text(
                        text = manualTokenError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFF6B6B),
                    )
                }
                Button(
                    onClick = {
                        val cleaned = DiscordApplication.sanitizeToken(manualTokenInput)
                        if (cleaned == null) {
                            manualTokenError = strings.discordManualTokenInvalid
                            return@Button
                        }
                        if (verifyingSession || capturedOnce.get()) return@Button
                        coroutineScope.launch(Dispatchers.Main) {
                            verifyingSession = true
                            manualTokenError = null
                            val result = withContext(Dispatchers.IO) {
                                validateDiscordUserToken(validationHttpClient, cleaned)
                            }
                            verifyingSession = false
                            when (result) {
                                is DiscordTokenValidationResult.Valid -> {
                                    if (capturedOnce.compareAndSet(false, true)) {
                                        onTokenCaptured(cleaned)
                                    }
                                }
                                DiscordTokenValidationResult.Unauthorized -> {
                                    manualTokenError = strings.discordManualTokenInvalid
                                }
                                DiscordTokenValidationResult.TransientFailure -> {
                                    manualTokenError = strings.discordSignInVerifyFailed
                                }
                            }
                        }
                    },
                    enabled = manualTokenInput.isNotBlank() && !verifyingSession,
                    shape = SquirclePillShape(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF5865F2),
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (verifyingSession) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp),
                        )
                    } else {
                        Text(strings.discordSignInTitle, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.weight(1f))
            }
        } else if (rendererGone || webViewUnavailable || loadErrorDetail != null) {
            DiscordWebViewFallbackBox(
                strings = strings,
                isRendererGone = rendererGone,
                loadErrorDetail = loadErrorDetail,
                onRetry = {
                    rendererGone = false
                    webViewUnavailable = false
                    loadErrorDetail = null
                    loadProgress = 0
                    verificationFailed = false
                    webViewAttempt += 1
                },
                onUseManualToken = {
                    manualTokenMode = true
                    manualTokenError = null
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
                        activeWebView = webView

                        runCatching {
                            val cm = AuthWebViewSupport.attachProviderSession(webView, "discord")
                            activeCookieManager = cm

                            webView.apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                setBackgroundColor(AndroidColor.parseColor("#0A0B10"))
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                val sanitizedUa = AuthWebViewSupport.sanitizeBrowserUserAgent(
                                    settings.userAgentString.orEmpty(),
                                )
                                settings.userAgentString = sanitizedUa.ifBlank {
                                    AuthWebViewSupport.DISCORD_WEB_USER_AGENT
                                }
                                addJavascriptInterface(
                                    object {
                                        @JavascriptInterface
                                        fun onToken(raw: String?) {
                                            if (capturedOnce.get() || webViewDestroyed.get()) return
                                            post {
                                                if (!webViewDestroyed.get() && isAllowedDiscordOrigin(url) && isDiscordAuthenticatedUrl(url)) {
                                                    submitCandidateToken(raw, source = "jsBridge")
                                                }
                                            }
                                        }
                                    },
                                    "SonataDiscordBridge",
                                )

                                webChromeClient = AuthWebViewSupport.createQuietWebChromeClient(
                                    onProgress = { loadProgress = it },
                                    onJsAlert = { _, alertUrl, message, result ->
                                        if (message?.startsWith(DISCORD_TOKEN_ALERT_PREFIX) == true) {
                                            result?.confirm()
                                            if (!isAllowedDiscordOrigin(alertUrl)) {
                                                true
                                            } else {
                                                val token = extractTokenFromJsAlert(message)
                                                if (token != null) {
                                                    submitCandidateToken(token, source = "jsAlert")
                                                }
                                                true
                                            }
                                        } else {
                                            false
                                        }
                                    },
                                )

                                webViewClient = object : WebViewClient() {
                                    override fun onPageStarted(
                                        view: WebView?,
                                        url: String?,
                                        favicon: Bitmap?,
                                    ) {
                                        super.onPageStarted(view, url, favicon)
                                        if (webViewDestroyed.get()) return
                                        loadErrorDetail = null
                                        if (isAllowedDiscordOrigin(url)) {
                                            dev.sonata.android.data.runCatchingUnit { view?.evaluateJavascript(DISCORD_TOKEN_HOOK_JS, null) }
                                        }
                                        if (isDiscordAuthenticatedUrl(url)) {
                                            onAuthenticatedRoute = true
                                            startTokenProbeLoop(view)
                                        }
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean = !shouldAllowDiscordWebViewRequest(
                                        url = request?.url?.toString(),
                                        isForMainFrame = request?.isForMainFrame ?: true,
                                    )

                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): WebResourceResponse? {
                                        val reqUrl = request?.url?.toString()
                                        if (!capturedOnce.get() && !webViewDestroyed.get() && onAuthenticatedRoute && isAllowedDiscordApiUrl(reqUrl)) {
                                            val authHeader = request?.requestHeaders?.entries
                                                ?.firstOrNull { it.key.equals("authorization", ignoreCase = true) }
                                                ?.value
                                            if (!authHeader.isNullOrBlank()) {
                                                submitCandidateToken(authHeader, source = "interceptHeader")
                                            }
                                        }
                                        return null
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        if (webViewDestroyed.get()) return
                                        if (isAllowedDiscordOrigin(url)) {
                                            dev.sonata.android.data.runCatchingUnit { view?.evaluateJavascript(DISCORD_TOKEN_HOOK_JS, null) }
                                            probeWebViewForToken(view)
                                        }
                                        if (isDiscordAuthenticatedUrl(url)) {
                                            onAuthenticatedRoute = true
                                            startTokenProbeLoop(view)
                                        }
                                    }

                                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                                        if (webViewDestroyed.get()) return
                                        if (isAllowedDiscordOrigin(url)) {
                                            dev.sonata.android.data.runCatchingUnit { view?.evaluateJavascript(DISCORD_TOKEN_HOOK_JS, null) }
                                            probeWebViewForToken(view)
                                        }
                                        if (isDiscordAuthenticatedUrl(url)) {
                                            onAuthenticatedRoute = true
                                            startTokenProbeLoop(view)
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (webViewDestroyed.get()) return
                                        loadProgress = 100
                                        AuthWebViewSupport.persistCookiesAsync(cm)
                                        if (isAllowedDiscordOrigin(url)) {
                                            dev.sonata.android.data.runCatchingUnit { view?.evaluateJavascript(DISCORD_TOKEN_HOOK_JS, null) }
                                            probeWebViewForToken(view)
                                        }
                                        if (isDiscordAuthenticatedUrl(url)) {
                                            onAuthenticatedRoute = true
                                            startTokenProbeLoop(view)
                                        }
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        super.onReceivedError(view, request, error)
                                        if (request?.isForMainFrame != true || loadErrorDetail != null) return
                                        if (capturedOnce.get() || onAuthenticatedRoute || webViewDestroyed.get()) return
                                        val code = error?.errorCode ?: ERROR_UNKNOWN
                                        if (code == ERROR_UNKNOWN || code == ERR_ABORTED || code == ERR_UNSUPPORTED_SCHEME) {
                                            return
                                        }
                                        val desc = error?.description?.toString()?.trim().orEmpty()
                                        Log.d("SonataDiscord", "WebView main-frame error code=$code desc=$desc")
                                        loadErrorDetail = desc.ifEmpty { "ERR_WEBVIEW_$code" }
                                    }

                                    override fun onReceivedSslError(
                                        view: WebView?,
                                        handler: SslErrorHandler?,
                                        error: SslError?,
                                    ) {
                                        handler?.cancel()
                                        val primary = error?.primaryError ?: -1
                                        Log.d("SonataDiscord", "WebView SSL error code=$primary")
                                        if (loadErrorDetail == null && !capturedOnce.get() && !onAuthenticatedRoute) {
                                            loadErrorDetail = "SSL_ERROR_$primary"
                                        }
                                    }

                                    override fun onRenderProcessGone(
                                        view: WebView?,
                                        detail: RenderProcessGoneDetail?,
                                    ): Boolean {
                                        if (activeWebView === view) {
                                            activeWebView = null
                                            activeCookieManager = null
                                        }
                                        AuthWebViewSupport.destroyWebViewSafely(
                                            view,
                                            webViewDestroyed,
                                            listOf("SonataDiscordBridge"),
                                        )
                                        rendererGone = true
                                        return true
                                    }
                                }

                                // Always clear Discord's isolated session before loading /login so a dead/revoked
                                // token in localStorage or cookies can never be resurrected on re-login.
                                val loadedOnce = AtomicBoolean(false)
                                val loadLogin = {
                                    if (loadedOnce.compareAndSet(false, true) && !webViewDestroyed.get()) {
                                        post {
                                            if (!webViewDestroyed.get()) {
                                                loadUrl(DISCORD_LOGIN_URL)
                                            }
                                        }
                                    }
                                }
                                dev.sonata.android.data.runCatchingUnit {
                                    val profileStore = androidx.webkit.ProfileStore.getInstance()
                                    if (runCatching { androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)) {
                                        profileStore.getProfile(AuthWebViewSupport.providerProfileName("discord"))?.webStorage?.deleteAllData()
                                    }
                                }
                                dev.sonata.android.data.runCatchingUnit { android.webkit.WebStorage.getInstance().deleteOrigin("https://discord.com") }
                                dev.sonata.android.data.runCatchingUnit { android.webkit.WebStorage.getInstance().deleteOrigin("https://discordapp.com") }
                                runCatching {
                                    cm.removeAllCookies {
                                        AuthWebViewSupport.persistCookiesAsync(cm)
                                        loadLogin()
                                    }
                                }.onFailure { loadLogin() }
                                postDelayed({ loadLogin() }, 350L)
                            }
                        }.getOrElse {
                            AuthWebViewSupport.destroyWebViewSafely(
                                webView,
                                webViewDestroyed,
                                listOf("SonataDiscordBridge"),
                            )
                            activeWebView = null
                            activeCookieManager = null
                            webViewUnavailable = true
                            View(context)
                        }
                    },
                    onRelease = { view ->
                        tokenPollJob?.cancel()
                        tokenPollJob = null
                        if (activeWebView === view) {
                            activeWebView = null
                            activeCookieManager = null
                        }
                        AuthWebViewSupport.destroyWebViewSafely(
                            view as? WebView,
                            webViewDestroyed,
                            listOf("SonataDiscordBridge"),
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun DiscordWebViewFallbackBox(
    strings: SonataStrings,
    isRendererGone: Boolean,
    loadErrorDetail: String? = null,
    onRetry: () -> Unit,
    onUseManualToken: () -> Unit,
) {
    val title = when {
        isRendererGone -> strings.discordWebViewRendererGoneTitle
        loadErrorDetail != null -> strings.discordWebViewLoadErrorTitle
        else -> strings.discordWebViewUnavailableTitle
    }
    val subtitle = when {
        isRendererGone -> strings.discordWebViewRendererGoneBody
        loadErrorDetail != null -> strings.discordWebViewLoadErrorBody
        else -> strings.discordWebViewUnavailableBody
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
            if (!loadErrorDetail.isNullOrBlank()) {
                Text(
                    text = loadErrorDetail,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFF8E8E),
                    textAlign = TextAlign.Center,
                )
            }
            Button(
                onClick = onRetry,
                shape = SquirclePillShape(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF5865F2),
                    contentColor = Color.White,
                ),
            ) {
                Text(strings.retry, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = onUseManualToken) {
                Text(
                    text = strings.discordManualTokenTitle,
                    color = Color(0xFF9AA8FF),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}
