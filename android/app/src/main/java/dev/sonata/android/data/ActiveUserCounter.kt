/*
 * Lightweight, zero-SDK anonymous active-user counter shared identically across GMS and FOSS builds.
 *
 * Deduplication guarantee: derives a one-way salted SHA-256 fingerprint (`device_hash`) from
 * `Settings.Secure.ANDROID_ID` (zero runtime permissions; survives reinstall under the same signing
 * key so one physical device is never counted twice). Sends at most one tiny HTTPS JSON heartbeat
 * every 24 hours containing only { device_hash, platform, flavor, version } — zero PII, zero
 * listening history, zero third-party SDKs — and stops immediately when the user disables the
 * toggle in Settings -> Data & Updates.
 */
package dev.sonata.android.data

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.util.Log
import dev.sonata.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

object ActiveUserCounter {
    private const val TAG = "SonataUserCounter"
    private const val PREFS_NAME = "sonata_active_user_counter"
    private const val KEY_FALLBACK_UUID = "fallback_device_uuid"
    private const val KEY_LAST_HEARTBEAT_MS = "last_heartbeat_at_ms"
    private const val HASH_SALT = "sonata-anon-device-v1:"
    private const val KNOWN_BAD_ANDROID_ID = "9774d56d682e549c"
    internal const val HEARTBEAT_INTERVAL_MS: Long = 24L * 60L * 60L * 1_000L

    /**
     * Pure deterministic one-way device hash so the same physical device always maps to the same
     * anonymous 64-char SHA-256 token and cannot be double-counted across reinstalls or pings.
     */
    fun computeDeviceHash(rawAndroidId: String?, fallbackUuid: String): String {
        val candidate = rawAndroidId?.trim().orEmpty()
        val seed = if (candidate.length >= 8 && !candidate.equals(KNOWN_BAD_ANDROID_ID, ignoreCase = true)) {
            candidate.lowercase()
        } else {
            fallbackUuid.trim().lowercase()
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((HASH_SALT + seed).toByteArray(StandardCharsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val hi = (b.toInt() ushr 4) and 0xF
                val lo = b.toInt() and 0xF
                append(HEX_CHARS[hi])
                append(HEX_CHARS[lo])
            }
        }
    }

    /**
     * Pure rate-limit gate: allows a heartbeat only when enabled and at least 24 hours have
     * elapsed since the previous successful ping.
     */
    fun shouldSendHeartbeat(
        enabled: Boolean,
        lastHeartbeatAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!enabled) return false
        if (lastHeartbeatAtMs <= 0L) return true
        return nowMs < lastHeartbeatAtMs || (nowMs - lastHeartbeatAtMs) >= HEARTBEAT_INTERVAL_MS
    }

    /** Builds the minimal anonymous JSON payload sent to the stats endpoint. */
    fun buildPayloadJson(
        deviceHash: String,
        flavor: String,
        version: String,
    ): String = JSONObject().apply {
        put("device_hash", deviceHash)
        put("platform", "android")
        put("flavor", flavor)
        put("version", version)
    }.toString()

    /**
     * Sends an anonymous deduplicated active-user heartbeat off the main thread when enabled and
     * outside the 24h cooldown. Failures are silent and never impact app startup or playback.
     */
    @SuppressLint("HardwareIds")
    suspend fun pingIfEligible(
        context: Context,
        enabled: Boolean,
        endpointUrl: String = BuildConfig.SONATA_STATS_URL,
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanUrl = endpointUrl.trim()
        if (!enabled || !cleanUrl.startsWith("https://")) return@withContext false
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val lastMs = prefs.getLong(KEY_LAST_HEARTBEAT_MS, 0L)
        if (!shouldSendHeartbeat(enabled = true, lastHeartbeatAtMs = lastMs, nowMs = nowMs)) {
            return@withContext false
        }

        val fallbackUuid = prefs.getString(KEY_FALLBACK_UUID, null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { generated ->
                prefs.edit().putString(KEY_FALLBACK_UUID, generated).apply()
            }
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()
        val deviceHash = computeDeviceHash(androidId, fallbackUuid)
        val body = buildPayloadJson(
            deviceHash = deviceHash,
            flavor = BuildConfig.SONATA_FLAVOR,
            version = BuildConfig.VERSION_NAME,
        )

        val client = SonataHttpClient.derived(httpsOnly = true) {
            connectTimeout(4, TimeUnit.SECONDS)
            readTimeout(4, TimeUnit.SECONDS)
            callTimeout(6, TimeUnit.SECONDS)
        }
        try {
            val request = Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", "Sonata-Android/${BuildConfig.VERSION_NAME} (${BuildConfig.SONATA_FLAVOR})")
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    prefs.edit().putLong(KEY_LAST_HEARTBEAT_MS, nowMs).apply()
                    true
                } else {
                    Log.d(TAG, "Heartbeat skipped/rejected with HTTP ${response.code}")
                    false
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Heartbeat unreachable: ${t.message}")
            false
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
