/*
 * WebView-backed YouTube player cipher solver implementing UniFFI AndroidJsCipherSolver.
 */
package dev.sonata.android.viewmodel

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener
import uniffi.sonata_android.AndroidJsCipherSolver
import uniffi.sonata_android.AndroidSolvedCipher
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class WebViewJsCipherSolver(context: Context) : AndroidJsCipherSolver {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loadLock = Any()
    @Volatile private var webView: WebView? = null
    @Volatile private var loadedHash: String? = null
    @Volatile private var basePageReady: Boolean = false
    @Volatile private var disposed: Boolean = false
    @Volatile private var failedHash: String? = null
    @Volatile private var failedUntilElapsedMs: Long = 0L
    private var activeEvals: Int = 0
    private val pendingPageReadyCallbacks = mutableListOf<(Boolean) -> Unit>()

    private fun beginEvalOnMain(wv: WebView) {
        activeEvals += 1
        if (activeEvals == 1) {
            dev.sonata.android.data.runCatchingUnit {
                wv.onResume()
                wv.resumeTimers()
            }
        }
    }

    private fun endEvalOnMain(wv: WebView) {
        activeEvals = (activeEvals - 1).coerceAtLeast(0)
        if (activeEvals == 0 && !disposed && webView === wv) {
            dev.sonata.android.data.runCatchingUnit {
                wv.onPause()
                wv.pauseTimers()
            }
        }
    }

    private fun drainPageReadyCallbacks(ready: Boolean) {
        val callbacks = pendingPageReadyCallbacks.toList()
        pendingPageReadyCallbacks.clear()
        for (cb in callbacks) {
            dev.sonata.android.data.runCatchingUnit { cb(ready) }
        }
    }

    private fun getOrCreateWebViewOnMain(): WebView {
        var wv = webView
        if (wv == null) {
            basePageReady = false
            wv = WebView(appContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.blockNetworkImage = true
                settings.blockNetworkLoads = true
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (webView === view && !disposed) {
                            basePageReady = true
                            drainPageReadyCallbacks(true)
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        Log.w("SonataStream", "cipher_webview render process gone")
                        if (webView === view) {
                            webView = null
                            loadedHash = null
                            basePageReady = false
                            failedHash = null
                            failedUntilElapsedMs = 0L
                            drainPageReadyCallbacks(false)
                        }
                        dev.sonata.android.data.runCatchingUnit { view?.destroy() }
                        return true
                    }
                }
                loadDataWithBaseURL(
                    "https://www.youtube.com/",
                    "<!doctype html><html><body></body></html>",
                    "text/html",
                    "utf-8",
                    null,
                )
            }
            webView = wv
        }
        return wv
    }

    override fun ensureLoaded(playerHash: String, hookedScript: String): Boolean {
        if (disposed) return false
        if (loadedHash == playerHash) return true
        val now = SystemClock.elapsedRealtime()
        if (failedHash == playerHash && now < failedUntilElapsedMs) return false
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        synchronized(loadLock) {
            if (disposed) return false
            if (loadedHash == playerHash) return true
            val nowLocked = SystemClock.elapsedRealtime()
            if (failedHash == playerHash && nowLocked < failedUntilElapsedMs) return false
            val future = CompletableFuture<Boolean>()
            mainHandler.post {
                try {
                    if (disposed) {
                        future.complete(false)
                        return@post
                    }
                    if (loadedHash == playerHash) {
                        future.complete(true)
                        return@post
                    }
                    val wv = getOrCreateWebViewOnMain()
                    val evalHook: () -> Unit = {
                        if (disposed) {
                            future.complete(false)
                        } else {
                            beginEvalOnMain(wv)
                            val wrapped = "try{$hookedScript;typeof globalThis._yt_solve==='function'?'ok':'missing'}catch(e){'err:'+(e&&e.message?e.message:String(e))}"
                            wv.evaluateJavascript(wrapped) { result ->
                                endEvalOnMain(wv)
                                val status = runCatching {
                                    if (result != null && result.startsWith("\"")) {
                                        JSONTokener(result).nextValue() as? String
                                    } else {
                                        result?.trim()?.removeSurrounding("\"")
                                    }
                                }.getOrNull().orEmpty()
                                val ok = !disposed && status == "ok"
                                if (ok) {
                                    loadedHash = playerHash
                                    failedHash = null
                                    failedUntilElapsedMs = 0L
                                    Log.i("SonataStream", "cipher_webview loaded hash=$playerHash ok=true")
                                } else {
                                    failedHash = playerHash
                                    failedUntilElapsedMs = SystemClock.elapsedRealtime() + FAILURE_COOLDOWN_MS
                                    Log.w("SonataStream", "cipher_webview loaded hash=$playerHash ok=false status=$status")
                                }
                                future.complete(ok)
                            }
                        }
                    }
                    if (basePageReady) {
                        evalHook()
                    } else {
                        pendingPageReadyCallbacks.add { ready ->
                            if (!ready || disposed) {
                                future.complete(false)
                            } else {
                                evalHook()
                            }
                        }
                    }
                } catch (t: Throwable) {
                    failedHash = playerHash
                    failedUntilElapsedMs = SystemClock.elapsedRealtime() + FAILURE_COOLDOWN_MS
                    Log.w("SonataStream", "cipher_webview load failed: ${t.message}")
                    future.complete(false)
                }
            }
            val loaded = runCatching { future.get(8, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!loaded && !disposed && loadedHash != playerHash) {
                failedHash = playerHash
                failedUntilElapsedMs = SystemClock.elapsedRealtime() + FAILURE_COOLDOWN_MS
            }
            return loaded
        }
    }

    override fun solve(playerHash: String, sig: String, n: String): AndroidSolvedCipher? {
        if (disposed || Looper.myLooper() == Looper.getMainLooper()) return null
        val future = CompletableFuture<AndroidSolvedCipher?>()
        mainHandler.post {
            try {
                if (disposed) {
                    future.complete(null)
                    return@post
                }
                val wv = webView
                if (wv == null || loadedHash != playerHash) {
                    future.complete(null)
                    return@post
                }
                beginEvalOnMain(wv)
                val js = "globalThis._yt_solve(${JSONObject.quote(sig)}, ${JSONObject.quote(n)})"
                wv.evaluateJavascript(js) { rawResult ->
                    endEvalOnMain(wv)
                    try {
                        val jsonStr = if (rawResult != null && rawResult.startsWith("\"")) {
                            JSONTokener(rawResult).nextValue() as? String
                        } else {
                            rawResult
                        }
                        if (jsonStr.isNullOrBlank() || jsonStr == "null") {
                            future.complete(null)
                        } else {
                            val obj = JSONObject(jsonStr)
                            val solvedSig = obj.optString("sig", "").takeIf { it.isNotEmpty() && !obj.isNull("sig") }
                            val solvedN = obj.optString("n", "").takeIf { it.isNotEmpty() && !obj.isNull("n") }
                            future.complete(AndroidSolvedCipher(sig = solvedSig, n = solvedN))
                        }
                    } catch (t: Throwable) {
                        Log.w("SonataStream", "cipher_webview parse failed: ${t.message}")
                        future.complete(null)
                    }
                }
            } catch (t: Throwable) {
                future.complete(null)
            }
        }
        return runCatching { future.get(3, TimeUnit.SECONDS) }.getOrNull()
    }

    fun destroy() {
        disposed = true
        loadedHash = null
        failedHash = null
        failedUntilElapsedMs = 0L
        mainHandler.post {
            basePageReady = false
            activeEvals = 0
            drainPageReadyCallbacks(false)
            val wv = webView
            webView = null
            loadedHash = null
            if (wv != null) {
                dev.sonata.android.data.runCatchingUnit {
                    wv.webViewClient = WebViewClient()
                    wv.stopLoading()
                    wv.onPause()
                    wv.pauseTimers()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
        }
    }

    private companion object {
        const val FAILURE_COOLDOWN_MS = 60_000L
    }
}
