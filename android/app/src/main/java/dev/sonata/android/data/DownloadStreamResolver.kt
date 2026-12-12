/* Shared audio resolution for manual downloads, persisted jobs, and Smart Offline Sync. */
package dev.sonata.android.data

import dev.sonata.android.SonataViewModel
import dev.sonata.android.isSelfHostedId
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack

internal suspend fun resolveDownloadStream(
    engine: SonataEngineGateway,
    track: AndroidTrack,
    settings: SonataSettingsState,
    signedIn: Boolean,
    cached: AndroidResolvedStream? = null,
): AndroidResolvedStream? {
    val quality = settings.downloadQuality
    var stream = when {
        track.id.startsWith("jiosaavn:") -> runSuspendCatching { engine.resolveJiosaavnById(track.id) }
            .getOrNull()?.let { AndroidResolvedStream(it.url, it.badge, emptyList()) } ?: return null
        track.id.startsWith("smb:") -> {
            val (serverId, path) = SmbClient.parseTrackId(track.id) ?: return null
            AndroidResolvedStream(SmbClient.buildStreamUri(serverId, path), SmbClient.initialBadgeForTrack(serverId, path), emptyList())
        }
        else -> cached ?: runSuspendCatching { engine.resolveStream(track) }.getOrNull() ?: return null
    }
    val canUpgrade = !track.id.startsWith("jiosaavn:") && !track.id.startsWith("smb:") &&
        (!isExtensionTrackId(track.id) || quality == DownloadQualityTier.LOSSLESS_FLAC) &&
        !isSelfHostedId(track.id) &&
        quality in setOf(DownloadQualityTier.LOSSLESS_FLAC, DownloadQualityTier.HIGHEST, DownloadQualityTier.HIGH)
    if (canUpgrade && !DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge)) {
        if (settings.downloadIncludeExtensions || quality == DownloadQualityTier.LOSSLESS_FLAC ||
            (!settings.personalOnlyMode && SonataViewModel.shouldUpgradeStreamBadge(stream.badge, signedIn))
        ) {
            runSuspendCatching { engine.resolveHifiUpgrade(track, stream) }.getOrNull()?.let { stream = it }
        }
        if (quality != DownloadQualityTier.LOSSLESS_FLAC &&
            !DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge) &&
            !settings.personalOnlyMode && settings.downloadIncludeJioSaavn
        ) {
            val bitrate = SonataViewModel.parseBitrateKbps(stream.badge).coerceAtLeast(0)
            if (quality == DownloadQualityTier.HIGHEST || bitrate < 256) {
                runSuspendCatching { engine.findJiosaavnUpgrade(track, bitrate.toUInt()) }.getOrNull()?.let {
                    if (it.bitrateKbps.toInt() > bitrate) stream = AndroidResolvedStream(it.url, it.badge, emptyList())
                }
            }
        }
    }
    return stream.takeIf { DownloadQualityPolicy.accepts(quality, it.badge) }
}
