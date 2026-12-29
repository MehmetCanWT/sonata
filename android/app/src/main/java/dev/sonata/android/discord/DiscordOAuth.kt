package dev.sonata.android.discord

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

data class DiscordOAuthSession(
    val authorizeUrl: String,
    val redirectUri: String,
    val pkceVerifier: String,
    val state: String,
)

data class DiscordOAuthTokenSet(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSec: Long,
    val scope: String,
)

sealed interface DiscordOAuthRefreshResult {
    data class Success(val tokenSet: DiscordOAuthTokenSet) : DiscordOAuthRefreshResult
    data class PermanentRejection(
        val httpCode: Int,
        val errorCode: String?,
        val detail: String,
    ) : DiscordOAuthRefreshResult
    data class TransientFailure(val message: String) : DiscordOAuthRefreshResult
}

/**
 * Official Discord OAuth2 + PKCE (S256) client for Social Layer Rich Presence
 * (`openid sdk.social_layer_presence`), modeled directly after Metrolist (2026).
 *
 * Uses `sonata-auth://discord/callback` with Sonata's immutable public client ID
 * (`1520387624861438002`) — no WebView token scraping and no client secret needed.
 */
object DiscordOAuth {
    private const val TAG = "SonataDiscordRpc"
    private const val PENDING_PREFS = "sonata_discord_oauth_pending"
    private const val KEY_VERIFIER = "pkce_verifier"
    private const val KEY_STATE = "oauth_state"
    private const val KEY_REDIRECT_URI = "redirect_uri"

    const val OAUTH_AUTHORIZE_URL = "https://discord.com/oauth2/authorize"
    const val OAUTH_TOKEN_URL = "https://discord.com/api/v10/oauth2/token"
    const val OAUTH_REDIRECT_SCHEME = "sonata-auth"
    const val OAUTH_REDIRECT_HOST = "discord"
    const val OAUTH_REDIRECT_PATH = "/callback"
    const val OAUTH_REDIRECT_URI = "$OAUTH_REDIRECT_SCHEME://$OAUTH_REDIRECT_HOST$OAUTH_REDIRECT_PATH"
    const val OAUTH_SCOPES = "openid sdk.social_layer_presence"

    private val secureRandom = SecureRandom()

    fun generatePkcePair(): Pair<String, String> {
        val bytes = ByteArray(64)
        secureRandom.nextBytes(bytes)
        val verifier = base64UrlNoPad(bytes)
        val challenge = base64UrlNoPad(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8)),
        )
        return verifier to challenge
    }

    fun generateState(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return base64UrlNoPad(bytes)
    }

    fun createSession(
        appId: String = DiscordApplication.DEFAULT_APP_ID,
        redirectUri: String = OAUTH_REDIRECT_URI,
    ): DiscordOAuthSession {
        val (verifier, challenge) = generatePkcePair()
        val state = generateState()
        val authorizeUrl = Uri.parse(OAUTH_AUTHORIZE_URL).buildUpon()
            .appendQueryParameter("client_id", appId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("scope", OAUTH_SCOPES)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .build()
            .toString()
        return DiscordOAuthSession(
            authorizeUrl = authorizeUrl,
            redirectUri = redirectUri,
            pkceVerifier = verifier,
            state = state,
        )
    }

    fun launchAuthorization(context: Context): Boolean {
        val session = createSession()
        context.applicationContext
            .getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VERIFIER, session.pkceVerifier)
            .putString(KEY_STATE, session.state)
            .putString(KEY_REDIRECT_URI, session.redirectUri)
            .apply()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(session.authorizeUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            Log.i(TAG, "Discord OAuth2 browser launched redirect=$OAUTH_REDIRECT_URI")
            true
        }.getOrElse { err ->
            Log.w(TAG, "Failed to launch Discord OAuth2 browser: ${err.message}")
            clearPending(context)
            false
        }
    }

    val pendingCallbackUri = kotlinx.coroutines.flow.MutableStateFlow<Uri?>(null)

    fun isCallbackUri(uri: Uri?): Boolean =
        uri != null &&
            uri.scheme == OAUTH_REDIRECT_SCHEME &&
            uri.host == OAUTH_REDIRECT_HOST &&
            uri.path == OAUTH_REDIRECT_PATH

    fun receiveCallback(uri: Uri?): Boolean {
        if (!isCallbackUri(uri)) return false
        pendingCallbackUri.value = uri
        return true
    }

    fun consumePendingSession(context: Context): DiscordOAuthSession? {
        val prefs = context.applicationContext.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
        val verifier = prefs.getString(KEY_VERIFIER, null)?.takeIf { it.isNotBlank() }
        val state = prefs.getString(KEY_STATE, null)?.takeIf { it.isNotBlank() }
        val redirectUri = prefs.getString(KEY_REDIRECT_URI, null)?.takeIf { it.isNotBlank() } ?: OAUTH_REDIRECT_URI
        prefs.edit().clear().apply()
        if (verifier == null || state == null) return null
        return DiscordOAuthSession(
            authorizeUrl = OAUTH_AUTHORIZE_URL,
            redirectUri = redirectUri,
            pkceVerifier = verifier,
            state = state,
        )
    }

    fun clearPending(context: Context) {
        context.applicationContext
            .getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    fun exchangeCode(
        httpClient: OkHttpClient,
        code: String,
        codeVerifier: String,
        redirectUri: String = OAUTH_REDIRECT_URI,
        appId: String = DiscordApplication.DEFAULT_APP_ID,
    ): Result<DiscordOAuthTokenSet> {
        val body = FormBody.Builder()
            .add("client_id", appId)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("code_verifier", codeVerifier)
            .build()
        return performTokenRequest(httpClient, body, "authorization_code")
    }

    private val PERMANENT_REFRESH_ERRORS = setOf(
        "invalid_grant",
        "invalid_client",
        "unauthorized_client",
        "invalid_scope",
    )

    internal fun classifyRefreshFailure(httpCode: Int, rawBody: String): DiscordOAuthRefreshResult {
        val errorCode = runCatching {
            JSONObject(rawBody).optString("error", "").trim().lowercase(Locale.ROOT)
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        val safePreview = DiscordApplication.redactSensitiveText(rawBody.replace('\n', ' ').take(200))
        return if (httpCode == 401 || (errorCode != null && errorCode in PERMANENT_REFRESH_ERRORS)) {
            DiscordOAuthRefreshResult.PermanentRejection(
                httpCode = httpCode,
                errorCode = errorCode,
                detail = safePreview,
            )
        } else {
            DiscordOAuthRefreshResult.TransientFailure("OAuth2 refresh_token HTTP $httpCode")
        }
    }

    fun refreshAccessTokenDetailed(
        httpClient: OkHttpClient,
        refreshToken: String,
        appId: String = DiscordApplication.DEFAULT_APP_ID,
    ): DiscordOAuthRefreshResult {
        val body = FormBody.Builder()
            .add("client_id", appId)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        val request = Request.Builder()
            .url(OAUTH_TOKEN_URL)
            .header("Accept", "application/json")
            .post(body)
            .build()
        return try {
            httpClient.newCall(request).execute().use { response ->
                val raw = response.body.string().orEmpty()
                if (!response.isSuccessful) {
                    val classified = classifyRefreshFailure(response.code, raw)
                    val safe = DiscordApplication.redactSensitiveText(raw.replace('\n', ' ').take(200))
                    val hint = if (classified is DiscordOAuthRefreshResult.PermanentRejection &&
                        classified.errorCode == "invalid_client"
                    ) {
                        " (verify Discord Developer Portal Public Client is enabled or re-authenticate)"
                    } else {
                        ""
                    }
                    Log.w(TAG, "Discord OAuth2 refresh_token failed HTTP ${response.code}: $safe$hint")
                    return classified
                }
                val tokenSet = parseTokenSet(raw)
                Log.i(TAG, "Discord OAuth2 refresh_token OK fp=${DiscordApplication.tokenFingerprint(tokenSet.accessToken)} expiresIn=${tokenSet.expiresInSec}s")
                DiscordOAuthRefreshResult.Success(tokenSet)
            }
        } catch (t: Throwable) {
            val safeMsg = DiscordApplication.redactSensitiveText(t.message ?: "network error", refreshToken)
            DiscordOAuthRefreshResult.TransientFailure(safeMsg)
        }
    }

    fun refreshAccessToken(
        httpClient: OkHttpClient,
        refreshToken: String,
        appId: String = DiscordApplication.DEFAULT_APP_ID,
    ): Result<DiscordOAuthTokenSet> = when (val res = refreshAccessTokenDetailed(httpClient, refreshToken, appId)) {
        is DiscordOAuthRefreshResult.Success -> Result.success(res.tokenSet)
        is DiscordOAuthRefreshResult.PermanentRejection ->
            Result.failure(IllegalStateException("OAuth2 refresh_token HTTP ${res.httpCode}"))
        is DiscordOAuthRefreshResult.TransientFailure ->
            Result.failure(IllegalStateException(res.message))
    }

    private fun parseTokenSet(raw: String): DiscordOAuthTokenSet {
        val json = JSONObject(raw)
        val accessToken = json.optString("access_token", "").trim()
        if (accessToken.isEmpty()) error("Missing access_token in OAuth2 response")
        val refreshToken = json.optString("refresh_token", "").trim()
        val expiresIn = json.optLong("expires_in", 0L).coerceAtLeast(0L)
        val scope = json.optString("scope", OAUTH_SCOPES)
        return DiscordOAuthTokenSet(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresInSec = expiresIn,
            scope = scope,
        )
    }

    private fun performTokenRequest(
        httpClient: OkHttpClient,
        formBody: FormBody,
        grantType: String,
    ): Result<DiscordOAuthTokenSet> = runCatching {
        val request = Request.Builder()
            .url(OAUTH_TOKEN_URL)
            .header("Accept", "application/json")
            .post(formBody)
            .build()
        httpClient.newCall(request).execute().use { response ->
            val raw = response.body.string().orEmpty()
            if (!response.isSuccessful) {
                val safe = DiscordApplication.redactSensitiveText(raw.replace('\n', ' ').take(200))
                Log.w(TAG, "Discord OAuth2 $grantType failed HTTP ${response.code}: $safe")
                error("OAuth2 $grantType HTTP ${response.code}")
            }
            val tokenSet = parseTokenSet(raw)
            Log.i(TAG, "Discord OAuth2 $grantType OK fp=${DiscordApplication.tokenFingerprint(tokenSet.accessToken)} expiresIn=${tokenSet.expiresInSec}s")
            tokenSet
        }
    }

    private fun base64UrlNoPad(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}
