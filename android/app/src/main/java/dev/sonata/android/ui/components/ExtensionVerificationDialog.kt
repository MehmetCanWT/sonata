/*
 * In-app WebView dialog for completing extension signed-session gateway verification
 * and capturing the active session callback.
 */
package dev.sonata.android.ui.components

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean

private const val GRANT_DOM_PROBE_JS =
    "(function(){try{var h=window.location.href;var u=new URL(h);if(u.searchParams.get('grant'))return h;var t=(document.body&&document.body.innerText)||'';var m=t.match(/\\bgrant=(gr_[A-Za-z0-9_.-]{8,})/);if(m)return m[0];}catch(e){}return '';})()"

internal fun isExtensionGrantCallbackUrl(rawUrl: String): Boolean {
    val raw = rawUrl.trim()
    if (Regex("^grant=gr_[A-Za-z0-9_.-]{8,}$").matches(raw)) return true
    val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
    val validOrigin = (uri.scheme in setOf("sonata", "mornye") && uri.host == "session-grant") ||
        uri.scheme in setOf("https", "http")
    return validOrigin && uri.rawQuery.orEmpty().split('&').any {
        it.startsWith("grant=gr_") && it.length > "grant=gr_".length
    }
}

private class ExtensionAuthWebView(context: android.content.Context) : WebView(context) {
    @Volatile
    var passThroughTouches: Boolean = false

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean =
        if (passThroughTouches) false else super.dispatchTouchEvent(ev)
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun ExtensionVerificationDialog(
    extensionId: String,
    authUrl: String,
    onGrantCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
    onOpenInteractive: () -> Unit = {},
    trySilently: Boolean = false,
    userInitiated: Boolean = false,
    networkRevision: Long = 0,
) {
    val captureGrant by androidx.compose.runtime.rememberUpdatedState(onGrantCaptured)
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    var browserOpened by remember(authUrl) { mutableStateOf(false) }
    var browserLeftApp by remember(authUrl) { mutableStateOf(false) }
    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
    var silent by remember(authUrl, userInitiated) { mutableStateOf(trySilently && !userInitiated) }
    var awaitingUserBanner by remember(authUrl, userInitiated) { mutableStateOf(false) }
    var progress by remember(authUrl) { mutableIntStateOf(0) }
    var pageLoadedOnce by remember(authUrl) { mutableStateOf(false) }
    var lastNavigationAtMs by remember(authUrl) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var showManualFallback by remember { mutableStateOf(false) }
    var manualGrantInput by remember { mutableStateOf("") }
    var activeWebView by remember { mutableStateOf<ExtensionAuthWebView?>(null) }
    val webViewDestroyed = remember(authUrl) { AtomicBoolean(false) }
    val capturedOnce = remember(authUrl) { AtomicBoolean(false) }

    var pageOffline by remember(authUrl) { mutableStateOf(false) }
    LaunchedEffect(authUrl, userInitiated) {
        // Give an existing browser cookie session a bounded, non-throttled automatic attempt.
        // If human login or a verification challenge is required, never hijack the screen with a
        // full-screen dialog automatically — surface a compact non-blocking banner instead.
        if (trySilently && !userInitiated) {
            val startedAt = SystemClock.elapsedRealtime()
            while (isActive && silent && !capturedOnce.get()) {
                delay(400L)
                if (pageOffline) continue
                val now = SystemClock.elapsedRealtime()
                val totalElapsed = now - startedAt
                val sinceNav = now - lastNavigationAtMs
                if (totalElapsed >= 15_000L || (pageLoadedOnce && sinceNav >= 6_000L)) {
                    silent = false
                    awaitingUserBanner = true
                    break
                }
            }
        }
    }
    LaunchedEffect(networkRevision) {
        if (pageOffline && !capturedOnce.get()) {
            pageOffline = false
            lastNavigationAtMs = SystemClock.elapsedRealtime()
            activeWebView?.loadUrl(authUrl)
        }
    }

    LaunchedEffect(lifecycleState) {
        if (!lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            activeWebView?.let(ExtensionWebSession::persistView)
        }
    }

    LaunchedEffect(authUrl, browserOpened, lifecycleState) {
        if (browserOpened && lifecycleState != androidx.lifecycle.Lifecycle.State.RESUMED) {
            browserLeftApp = true
        } else if (browserOpened && browserLeftApp && lifecycleState == androidx.lifecycle.Lifecycle.State.RESUMED) {
            browserOpened = false
            browserLeftApp = false
        }
    }
    LaunchedEffect(activeWebView, authUrl, silent) {
        val wv = activeWebView ?: return@LaunchedEffect
        val pollMs = if (silent) 200L else 350L
        while (isActive && !capturedOnce.get() && !webViewDestroyed.get()) {
            delay(pollMs)
            if (capturedOnce.get() || webViewDestroyed.get() || wv !== activeWebView) break
            if (!sameExtensionAuthOrigin(wv.url.orEmpty(), authUrl)) continue
            dev.sonata.android.data.runCatchingUnit {
                wv.evaluateJavascript(GRANT_DOM_PROBE_JS) { raw ->
                    if (webViewDestroyed.get() || wv !== activeWebView) return@evaluateJavascript
                    val cleaned = raw
                        ?.trim()
                        ?.removeSurrounding("\"")
                        ?.replace("\\\"", "\"")
                        .orEmpty()
                    if (sameExtensionAuthOrigin(wv.url.orEmpty(), authUrl) && isExtensionGrantCallbackUrl(cleaned)) {
                        ExtensionWebSession.persistView(wv)
                        if (capturedOnce.compareAndSet(false, true)) {
                            captureGrant(cleaned)
                        }
                    }
                }
            }
        }
    }

    val browser = androidx.compose.runtime.remember(authUrl) {
        androidx.compose.runtime.movableContentOf {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    ExtensionAuthWebView(ctx).apply {
                        passThroughTouches = silent
                        val cookies = ExtensionWebSession.attach(this, extensionId, authUrl)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setBackgroundColor(AndroidColor.parseColor("#0A0B10"))
                        webViewDestroyed.set(false)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.userAgentString = AuthWebViewSupport.sanitizeBrowserUserAgent(settings.userAgentString.orEmpty())
                        webChromeClient = AuthWebViewSupport.createQuietWebChromeClient(
                            onProgress = { progress = it },
                        )
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val targetUrl = request?.url?.toString().orEmpty()
                                if (view !== activeWebView) return true
                                if (request?.isForMainFrame == true && isActiveExtensionWebCallback(targetUrl, authUrl)) {
                                    ExtensionWebSession.persist(cookies)
                                    if (capturedOnce.compareAndSet(false, true)) {
                                        captureGrant(targetUrl)
                                    }
                                    return true
                                }
                                return request?.isForMainFrame == true &&
                                    request.url.scheme !in setOf("https", "http", "about", "blob", "data")
                            }

                            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                                if (view === activeWebView) {
                                    pageOffline = false
                                    lastNavigationAtMs = SystemClock.elapsedRealtime()
                                    ExtensionWebSession.persist(cookies)
                                }
                            }

                            override fun onReceivedError(
                                view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError,
                            ) {
                                if (request.isForMainFrame && view === activeWebView &&
                                    error.errorCode in setOf(ERROR_HOST_LOOKUP, ERROR_CONNECT, ERROR_TIMEOUT, ERROR_IO)
                                ) pageOffline = true
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (view !== activeWebView) return
                                ExtensionWebSession.persist(cookies)
                                pageLoadedOnce = true
                                val current = url.orEmpty()
                                if (isActiveExtensionWebCallback(current, authUrl)) {
                                    if (capturedOnce.compareAndSet(false, true)) {
                                        captureGrant(current)
                                    }
                                }
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: android.webkit.RenderProcessGoneDetail?,
                            ): Boolean {
                                if (activeWebView === view) activeWebView = null
                                AuthWebViewSupport.destroyWebViewSafely(view, webViewDestroyed)
                                if (silent) {
                                    silent = false
                                    awaitingUserBanner = true
                                }
                                return true
                            }
                        }
                        activeWebView = this
                        loadUrl(authUrl)
                    }
                },
                onRelease = { webView ->
                    if (activeWebView === webView) activeWebView = null
                    if (!webViewDestroyed.get()) {
                        ExtensionWebSession.persistView(webView)
                    }
                    AuthWebViewSupport.destroyWebViewSafely(webView, webViewDestroyed)
                },
            )
        }
    }

    if (silent) {
        // Keep the silent WebView attached inside the live viewport at near-zero alpha with
        // pass-through touch dispatch so Chromium runs cookie redirects at full foreground speed
        // without stealing touches or flashing any UI to the user.
        LaunchedEffect(activeWebView) {
            activeWebView?.apply {
                passThroughTouches = true
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false
            }
        }
        androidx.compose.ui.layout.Layout(
            content = { browser() },
            modifier = Modifier.alpha(0.005f),
        ) { children, constraints ->
            val width = constraints.maxWidth.coerceAtLeast(1)
            val height = if (constraints.hasBoundedHeight) constraints.maxHeight.coerceAtLeast(1) else width * 2
            val page = children.single().measure(androidx.compose.ui.unit.Constraints.fixed(width, height))
            layout(0, 0) { page.place(0, 0) }
        }
        return
    }

    if (awaitingUserBanner && !userInitiated) {
        // Non-blocking compact floating banner: never hijack the screen automatically.
        Popup(
            alignment = Alignment.TopCenter,
            properties = PopupProperties(
                focusable = false,
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
            ),
        ) {
            Surface(
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = Color(0xF0141722),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                shadowElevation = 10.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${strings.extensionVerificationTitle} · $extensionId",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = strings.extensionVerifyBannerSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFB4BCD0),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            awaitingUserBanner = false
                            onOpenInteractive()
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF6873F5),
                            contentColor = Color.White,
                        ),
                    ) {
                        Text(strings.extensionVerifyAction, maxLines = 1)
                    }
                    TextButton(onClick = onDismiss) {
                        Text("×", color = Color(0xFFB4BCD0), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
        return
    }

    LaunchedEffect(activeWebView) {
        activeWebView?.apply {
            passThroughTouches = false
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color(0xFF0A0B10),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF111319))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${strings.extensionVerificationTitle} · $extensionId",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = strings.extensionVerificationDescription,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF9CA3AF),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            activeWebView?.stopLoading()
                            browserOpened = ExtensionVerificationBrowser.open(context, authUrl)
                        }) {
                            Text(strings.extensionOpenBrowser, color = Color.White)
                        }
                        TextButton(onClick = { showManualFallback = !showManualFallback }) {
                            Text(strings.extensionTokenAction, color = Color(0xFFD1D5DB))
                        }
                        TextButton(onClick = onDismiss) {
                            Text(strings.close, color = Color.White)
                        }
                    }
                }

                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (showManualFallback) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF151821))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = manualGrantInput,
                            onValueChange = { manualGrantInput = it },
                            placeholder = { Text(strings.extensionGrantPlaceholder) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            enabled = manualGrantInput.trim().isNotEmpty(),
                            onClick = {
                                val raw = manualGrantInput.trim()
                                if (raw.isNotEmpty() && capturedOnce.compareAndSet(false, true)) {
                                    captureGrant(raw)
                                }
                            },
                        ) {
                            Text(strings.extensionApplyGrant, color = Color.White)
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (browserOpened) {
                        TextButton(onClick = { browserOpened = false }) { Text(strings.extensionUseInApp) }
                    } else {
                        browser()
                    }
                }
            }
        }
    }
}
