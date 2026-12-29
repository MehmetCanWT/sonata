package dev.sonata.android.discord

import dev.sonata.android.ui.components.AuthWebViewSupport

/**
 * Shared Discord application constants, activity types, and identifier helpers
 * for Sonata's mobile Discord Rich Presence integration.
 */
object DiscordApplication {
    /**
     * Immutable Sonata Discord Application ID (cannot be overridden by user preferences).
     */
    const val DEFAULT_APP_ID = "1520387624861438002"
    const val DEFAULT_APP_NAME = "Sonata"
    const val DEFAULT_BUTTON_LABEL = "Listen on Sonata"
    const val GET_SONATA_BUTTON_LABEL = "Get Sonata"
    const val PROJECT_URL = "https://github.com/MehmetCanWT/sonata"
    const val MAX_BUTTON_LABEL_LEN = 32
    const val MAX_BUTTON_URL_LEN = 512
    const val GATEWAY_URL = "wss://gateway.discord.gg/?v=10&encoding=json"
    const val API_BASE_URL = "https://discord.com/api/v10"
    const val CURRENT_USER_URL = "$API_BASE_URL/users/@me"
    const val OAUTH_REDIRECT_URI = "sonata-auth://discord/callback"
    const val GATEWAY_USER_AGENT = AuthWebViewSupport.DISCORD_ANDROID_USER_AGENT
    const val CLIENT_BUILD_NUMBER = AuthWebViewSupport.DISCORD_CLIENT_BUILD_NUMBER

    /**
     * Extracts the Chromium version string paired with [userAgent].
     */
    fun extractChromeVersion(userAgent: String = GATEWAY_USER_AGENT): String =
        AuthWebViewSupport.extractChromeVersion(userAgent)

    /**
     * Builds a base64-encoded Discord `X-Super-Properties` header value matching [userAgent] and [locale].
     */
    fun buildSuperPropertiesBase64(
        locale: String = "en-US",
        userAgent: String = GATEWAY_USER_AGENT,
    ): String = AuthWebViewSupport.buildDiscordSuperProperties(
        userAgent = userAgent,
        locale = locale,
    )

    private const val MIN_SNOWFLAKE_LEN = 15
    private const val MAX_SNOWFLAKE_LEN = 22
    private const val MIN_TOKEN_LEN = 20

    /**
     * Validates whether [raw] looks like a Discord numeric snowflake Application ID.
     */
    fun isValidSnowflakeAppId(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.length in MIN_SNOWFLAKE_LEN..MAX_SNOWFLAKE_LEN && trimmed.all { it.isDigit() }
    }

    /**
     * Always returns Sonata's immutable [DEFAULT_APP_ID], ignoring any custom override.
     */
    @Suppress("UNUSED_PARAMETER")
    fun resolveAppId(overrideAppId: String? = null): String = DEFAULT_APP_ID

    /**
     * Returns the Discord REST endpoint used to proxy external track artwork URLs.
     */
    @Suppress("UNUSED_PARAMETER")
    fun externalAssetsUrl(appId: String = DEFAULT_APP_ID): String =
        "$API_BASE_URL/applications/$DEFAULT_APP_ID/external-assets"

    /**
     * Formats an OAuth2 access token as `Bearer <token>` for Gateway IDENTIFY and REST calls.
     */
    fun bearerToken(rawToken: String): String {
        val trimmed = rawToken.trim()
        return if (trimmed.startsWith("Bearer ", ignoreCase = true)) trimmed else "Bearer $trimmed"
    }

    /**
     * Normalizes a Discord user or OAuth2 access token by trimming whitespace, unwrapping quotes,
     * and rejecting empty, placeholder, or whitespace-containing values.
     */
    fun sanitizeToken(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var candidate = raw.trim()
        while (candidate.length >= 2 &&
            ((candidate.startsWith("\"") && candidate.endsWith("\"")) ||
                (candidate.startsWith("'") && candidate.endsWith("'")))
        ) {
            candidate = candidate.substring(1, candidate.length - 1).trim()
        }
        if (candidate.isBlank() ||
            candidate.equals("null", ignoreCase = true) ||
            candidate.equals("undefined", ignoreCase = true) ||
            candidate.startsWith("Bot ", ignoreCase = true) ||
            candidate.startsWith("Bearer ", ignoreCase = true) ||
            candidate.length < MIN_TOKEN_LEN ||
            candidate.any { it.isWhitespace() || it.isISOControl() }
        ) {
            return null
        }
        return candidate
    }

    /**
     * Normalizes an `external_asset_path` returned by `/external-assets` (or an existing
     * `media.discordapp.net` / `mp:` reference) for Gateway `large_image`.
     */
    fun normalizeExternalAssetImage(externalAssetPath: String): String {
        val trimmed = externalAssetPath.trim()
        if (trimmed.isEmpty()) return ""
        return when {
            trimmed.startsWith("mp:") -> trimmed
            trimmed.startsWith("https://media.discordapp.net/") ->
                "mp:${trimmed.removePrefix("https://media.discordapp.net/")}"
            trimmed.startsWith("http://media.discordapp.net/") ->
                "mp:${trimmed.removePrefix("http://media.discordapp.net/")}"
            else -> "mp:$trimmed"
        }
    }

    /**
     * Resolves the mandatory "Listen on <Platform>" button label and HTTPS URL for [trackId].
     */
    fun resolvePlatformButton(
        trackId: String,
        title: String = "",
        artist: String = "",
    ): Pair<String, String> {
        val cleanId = trackId.trim()
        val ytId = Regex("""^[A-Za-z0-9_-]{11}$""")
        return when {
            cleanId.startsWith("deezer:track:") -> {
                val raw = cleanId.removePrefix("deezer:track:")
                "Listen on Deezer" to "https://www.deezer.com/track/$raw"
            }
            cleanId.startsWith("tidal:track:") -> {
                val raw = cleanId.removePrefix("tidal:track:")
                "Listen on Tidal" to "https://listen.tidal.com/track/$raw"
            }
            cleanId.startsWith("qobuz:track:") -> {
                val raw = cleanId.removePrefix("qobuz:track:")
                "Listen on Qobuz" to "https://play.qobuz.com/track/$raw"
            }
            ytId.matches(cleanId) ->
                "Listen on YouTube Music" to "https://music.youtube.com/watch?v=$cleanId"
            else -> {
                val query = listOf(artist.trim(), title.trim())
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                val url = if (query.isEmpty()) {
                    "https://music.youtube.com"
                } else {
                    val encoded = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
                    val candidate = "https://music.youtube.com/search?q=$encoded"
                    if (candidate.length <= MAX_BUTTON_URL_LEN) candidate else "https://music.youtube.com"
                }
                "Listen on YouTube Music" to url
            }
        }
    }

    /**
     * Returns a non-reversible 8-hex-char SHA-256 fingerprint for safe diagnostic logging.
     */
    fun tokenFingerprint(token: String?): String {
        val cleaned = token?.trim().orEmpty()
        if (cleaned.isEmpty()) return "empty"
        return runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(cleaned.toByteArray(Charsets.UTF_8))
            buildString(8) {
                for (i in 0 until 4) {
                    append(String.format(java.util.Locale.ROOT, "%02x", digest[i]))
                }
            }
        }.getOrDefault("err")
    }

    /**
     * Redacts any sensitive token material before emitting diagnostics or UI errors.
     */
    fun redactSensitiveText(message: String, token: String? = null): String {
        var sanitized = message
        val trimmedToken = token?.trim().orEmpty()
        if (trimmedToken.length >= 8) {
            sanitized = sanitized.replace(trimmedToken, "[REDACTED]")
        }
        return sanitized
            .replace(Regex("""(Authorization:\s*)([^\r\n]+)""", RegexOption.IGNORE_CASE), "$1[REDACTED]")
            .replace(Regex("""("token"\s*:\s*")([^"]+)(")""", RegexOption.IGNORE_CASE), "$1[REDACTED]$3")
    }
}

/**
 * Discord Gateway activity type values supported for Rich Presence.
 */
enum class DiscordActivityType(
    val gatewayType: Int,
) {
    LISTENING(2),
    PLAYING(0),
    WATCHING(3),
    COMPETING(5),
}
