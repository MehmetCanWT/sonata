/* Download admission policy shared by initial resolution and transfer recovery. */
package dev.sonata.android.data

import androidx.compose.runtime.Immutable

@Immutable
data class LosslessUpgradeStatus(
    val isRunning: Boolean = false,
    val checkedCount: Int = 0,
    val totalCandidates: Int = 0,
    val upgradedCount: Int = 0,
    val lastRunAtMs: Long = 0L,
)

internal object DownloadQualityPolicy {
    fun isOpus(badge: String?): Boolean = badge?.substringBefore('·')?.trim()?.substringBefore(' ')
        .equals("OPUS", ignoreCase = true)

    fun isLossless(badge: String?): Boolean {
        if (badge.isNullOrBlank()) return false
        // Match codec/tier tokens, not a provider name or the misleading "lossless" in "hi-res".
        val codec = badge.substringBefore('·').trim()
        return Regex("(?i)\\b(FLAC|ALAC|LOSSLESS)\\b").containsMatchIn(codec)
    }

    /** True for valid YouTube Music lossy audio streams (Opus/AAC/M4A/WebM) used when FLAC is unavailable. */
    fun isYouTubeFallback(badge: String?): Boolean {
        if (badge.isNullOrBlank()) return false
        val codec = badge.substringBefore('·').trim()
        return Regex("(?i)\\b(OPUS|AAC|M4A|MP4A|WEBM|MP3|OGG)\\b").containsMatchIn(codec)
    }

    const val MAX_AUTO_LOSSLESS_RETRIES = 3
    const val LOSSLESS_RETRY_COOLDOWN_MS = 24L * 60L * 60L * 1_000L

    fun accepts(quality: DownloadQualityTier, badge: String): Boolean {
        if (quality != DownloadQualityTier.LOSSLESS_FLAC) return true
        return isLossless(badge)
    }

    /**
     * Returns true when a lossy offline track is still eligible for an automatic background
     * FLAC upgrade check. Stops permanently after [MAX_AUTO_LOSSLESS_RETRIES] misses and waits
     * [LOSSLESS_RETRY_COOLDOWN_MS] between checks. Manual user-initiated scans bypass this gate.
     */
    fun shouldAutoCheckLossless(
        record: DownloadedTrackRecord,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (record.losslessMissCount >= MAX_AUTO_LOSSLESS_RETRIES) return false
        val lastAttemptMs = record.lastLosslessCheckAtMs
        if (lastAttemptMs > 0L && nowMs >= lastAttemptMs && (nowMs - lastAttemptMs) < LOSSLESS_RETRY_COOLDOWN_MS) {
            return false
        }
        return true
    }
}
