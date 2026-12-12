/* Native browser launch and callback transport. Session authority stays in Rust. */
package dev.sonata.android.ui.components

import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.channels.Channel

internal object ExtensionVerificationBrowser {
    val callbacks = Channel<String>(Channel.CONFLATED)

    fun receive(uri: Uri?): Boolean {
        if (uri == null || uri.scheme !in setOf("sonata", "mornye") || uri.host != "session-grant" ||
            uri.getQueryParameter("state").isNullOrBlank() ||
            !isExtensionGrantCallbackUrl(uri.toString())
        ) return false
        val normalized = if (uri.scheme == "sonata") {
            uri.toString()
        } else {
            "sonata://session-grant?${uri.encodedQuery.orEmpty()}"
        }
        callbacks.trySend(normalized)
        return true
    }

    fun open(context: Context, authUrl: String): Boolean = runCatching {
        val uri = Uri.parse(authUrl)
        require(uri.scheme == "https" || uri.scheme == "http")
        val callback = Uri.parse(uri.getQueryParameter("cb") ?: error("Missing return URL"))
        val state = callback.getQueryParameter("state") ?: error("Missing challenge state")
        require(state.isNotBlank())
        val target = if (callback.scheme in setOf("sonata", "mornye") && callback.host == "session-grant") uri else {
            val builder = uri.buildUpon().clearQuery()
            for (name in uri.queryParameterNames - "cb") {
                for (value in uri.getQueryParameters(name)) builder.appendQueryParameter(name, value)
            }
            builder.appendQueryParameter("cb", callback.buildUpon()
                .scheme("sonata").authority("session-grant").path("").build().toString()).build()
        }
        val launchedCustomTab = runCatching {
            val tab = CustomTabsIntent.Builder().setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF).build()
            tab.intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NO_HISTORY)
            tab.launchUrl(context, target)
        }.isSuccess
        if (!launchedCustomTab) {
            val fallback = android.content.Intent(android.content.Intent.ACTION_VIEW, target).apply {
                addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NO_HISTORY)
                if (context !is android.app.Activity) {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(fallback)
        }
    }.isSuccess
}

internal fun extensionCallbackMatchesChallenge(callback: String, challenge: String): Boolean {
    if (!isExtensionGrantCallbackUrl(callback)) return false
    fun query(raw: String): Map<String, String> = runCatching {
        java.net.URI(raw).rawQuery.orEmpty().split('&').mapNotNull {
            val parts = it.split('=', limit = 2)
            if (parts.size != 2) null else parts[0] to java.net.URLDecoder.decode(parts[1], "UTF-8")
        }.toMap()
    }.getOrDefault(emptyMap())
    val challengeParams = query(challenge)
    val expected = challengeParams["state"] ?: challengeParams["cb"]?.let { query(it)["state"] }
    return !expected.isNullOrBlank() && query(callback)["state"] == expected
}

internal fun sameExtensionAuthOrigin(page: String, challenge: String): Boolean = runCatching {
    val a = java.net.URI(page)
    val b = java.net.URI(challenge)
    a.scheme == b.scheme && a.host == b.host && a.port == b.port
}.getOrDefault(false)

internal fun isActiveExtensionWebCallback(callback: String, challenge: String): Boolean {
    val uri = runCatching { java.net.URI(callback) }.getOrNull() ?: return false
    if (uri.host != "session-grant" || uri.scheme !in setOf("sonata", "mornye")) return false
    val normalized = "sonata://session-grant?${uri.rawQuery.orEmpty()}"
    return extensionCallbackMatchesChallenge(normalized, challenge)
}
