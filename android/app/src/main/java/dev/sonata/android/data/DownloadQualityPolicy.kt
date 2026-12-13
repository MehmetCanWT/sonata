/* Download admission policy shared by initial resolution and transfer recovery. */
package dev.sonata.android.data

internal object DownloadQualityPolicy {
    fun isOpus(badge: String?): Boolean = badge?.substringBefore('·')?.trim()?.substringBefore(' ')
        .equals("OPUS", ignoreCase = true)

    fun accepts(quality: DownloadQualityTier, badge: String): Boolean {
        if (quality != DownloadQualityTier.LOSSLESS_FLAC) return true
        // Match codec/tier tokens, not a provider name or the misleading "lossless" in "hi-res".
        val codec = badge.substringBefore('·').trim()
        return Regex("(?i)\\b(FLAC|ALAC|LOSSLESS)\\b").containsMatchIn(codec)
    }
}
