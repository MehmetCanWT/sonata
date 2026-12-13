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
    allowOpus: Boolean = true,
): AndroidResolvedStream? {
    val quality = settings.downloadQuality
    if (quality == DownloadQualityTier.LOSSLESS_FLAC && !track.id.startsWith("jiosaavn:") &&
        !track.id.startsWith("smb:") && !isSelfHostedId(track.id) && !isLocalTrackId(track.id)
    ) {
        if (cached != null && DownloadQualityPolicy.accepts(quality, cached.badge)) return cached
        val fallback = allowOpus && !settings.personalOnlyMode
        // Only the dedicated resolver can establish a clean miss across providers.
        return runSuspendCatching { engine.resolveLosslessDownload(track, fallback) }.getOrNull()?.takeIf {
            DownloadQualityPolicy.accepts(quality, it.badge) || (fallback && DownloadQualityPolicy.isOpus(it.badge))
        }
    }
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
        !isExtensionTrackId(track.id) &&
        !isSelfHostedId(track.id) &&
        quality in setOf(DownloadQualityTier.HIGHEST, DownloadQualityTier.HIGH)
    if (canUpgrade && !DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge)) {
        if (settings.downloadIncludeExtensions ||
            (!settings.personalOnlyMode && SonataViewModel.shouldUpgradeStreamBadge(stream.badge, signedIn))
        ) {
            runSuspendCatching { engine.resolveHifiUpgrade(track, stream) }.getOrNull()?.let { stream = it }
        }
        if (!DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge) &&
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

/** A failed lossless transfer must resolve lossless again, even if playback can recover with Opus. */
internal suspend fun recoverDownloadStream(
    engine: SonataEngineGateway,
    track: AndroidTrack,
    settings: SonataSettingsState,
    signedIn: Boolean,
    previous: AndroidResolvedStream,
): AndroidResolvedStream? {
    if (settings.downloadQuality == DownloadQualityTier.LOSSLESS_FLAC) {
        return resolveDownloadStream(
            engine, track, settings, signedIn,
            allowOpus = DownloadQualityPolicy.isOpus(previous.badge),
        )
    }
    val recovered = runSuspendCatching { engine.resolveRecovery(track) }.getOrNull() ?: return null
    return resolveDownloadStream(engine, track, settings, signedIn, recovered)
}
