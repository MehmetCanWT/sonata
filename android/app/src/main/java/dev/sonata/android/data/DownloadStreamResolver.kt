/* Shared audio resolution for manual downloads, persisted jobs, and Smart Offline Sync. */
package dev.sonata.android.data

import dev.sonata.android.SonataViewModel
import dev.sonata.android.isSelfHostedId
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack

internal suspend fun hasPendingExtensionVerification(extensions: ExtensionsGateway): Boolean {
    return runSuspendCatching { extensions.extensionsPendingVerification(null) }.getOrNull() != null
}

internal suspend fun resolveDownloadStream(
    media: MediaStreamGateway,
    extensions: ExtensionsGateway,
    track: AndroidTrack,
    settings: SonataSettingsState,
    signedIn: Boolean,
    cached: AndroidResolvedStream? = null,
    allowOpus: Boolean = true,
): AndroidResolvedStream? {
    val quality = settings.downloadQuality
    if (track.id.startsWith("jiosaavn:")) {
        val jio = runSuspendCatching { media.resolveJiosaavnById(track.id) }
            .getOrNull()?.let { AndroidResolvedStream(it.url, it.badge, emptyList()) }
        return jio?.takeIf {
            DownloadQualityPolicy.accepts(quality, it.badge) ||
                (allowOpus && DownloadQualityPolicy.isYouTubeFallback(it.badge))
        }
    }
    if (quality == DownloadQualityTier.LOSSLESS_FLAC &&
        !track.id.startsWith("smb:") && !isSelfHostedId(track.id) && !isLocalTrackId(track.id)
    ) {
        if (cached != null && DownloadQualityPolicy.accepts(quality, cached.badge)) return cached
        val fallback = allowOpus && !settings.personalOnlyMode
        val resolved = runSuspendCatching { media.resolveLosslessDownload(track, fallback) }.getOrNull()
        if (resolved != null && (
                DownloadQualityPolicy.accepts(quality, resolved.badge) ||
                    (fallback && DownloadQualityPolicy.isYouTubeFallback(resolved.badge))
            )
        ) {
            return resolved
        }
        // Only fall back to non-lossless streams on initial downloads (never during FLAC upgrade scans),
        // and never bypass an active interactive extension verification challenge.
        if (!fallback || hasPendingExtensionVerification(extensions)) return null
        if (settings.effectiveJioSaavnEnabled()) {
            val jio = runSuspendCatching { media.findJiosaavnUpgrade(track, 0u) }.getOrNull()
            if (jio != null && jio.url.isNotBlank()) {
                return AndroidResolvedStream(jio.url, jio.badge, emptyList())
            }
        }
        val ytmFallback = runSuspendCatching { media.resolveStream(track) }.getOrNull()
        return ytmFallback?.takeIf {
            DownloadQualityPolicy.accepts(quality, it.badge) ||
                DownloadQualityPolicy.isYouTubeFallback(it.badge)
        }
    }
    var stream = when {
        track.id.startsWith("smb:") -> {
            val (serverId, path) = SmbClient.parseTrackId(track.id) ?: return null
            AndroidResolvedStream(SmbClient.buildStreamUri(serverId, path), SmbClient.initialBadgeForTrack(serverId, path), emptyList())
        }
        else -> cached ?: runSuspendCatching { media.resolveStream(track) }.getOrNull() ?: return null
    }
    val canUpgrade = !track.id.startsWith("smb:") &&
        !isExtensionTrackId(track.id) &&
        !isSelfHostedId(track.id) &&
        quality in setOf(DownloadQualityTier.HIGHEST, DownloadQualityTier.HIGH)
    if (canUpgrade && !DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge)) {
        runSuspendCatching { media.resolveHifiUpgrade(track, stream) }.getOrNull()?.let { stream = it }
        if (!DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge) &&
            !settings.personalOnlyMode && settings.effectiveJioSaavnEnabled()
        ) {
            val bitrate = SonataViewModel.parseBitrateKbps(stream.badge).coerceAtLeast(0)
            if (quality == DownloadQualityTier.HIGHEST || bitrate < 256) {
                runSuspendCatching { media.findJiosaavnUpgrade(track, bitrate.toUInt()) }.getOrNull()?.let {
                    if (it.bitrateKbps.toInt() > bitrate) stream = AndroidResolvedStream(it.url, it.badge, emptyList())
                }
            }
        }
    }
    return stream.takeIf { DownloadQualityPolicy.accepts(quality, it.badge) }
}

/** A failed lossless transfer must resolve lossless again, even if playback can recover with Opus. */
internal suspend fun recoverDownloadStream(
    media: MediaStreamGateway,
    extensions: ExtensionsGateway,
    track: AndroidTrack,
    settings: SonataSettingsState,
    signedIn: Boolean,
    previous: AndroidResolvedStream,
): AndroidResolvedStream? {
    if (settings.downloadQuality == DownloadQualityTier.LOSSLESS_FLAC) {
        if (DownloadQualityPolicy.isLossless(previous.badge)) {
            return resolveDownloadStream(
                media, extensions, track, settings, signedIn,
                allowOpus = false,
            )
        }
        // Previous stream was already a YouTube Music fallback (e.g. HTTP 403 on a googlevideo range):
        // ask the engine's recovery resolver for a fresh alternate client URL first.
        val recovered = runSuspendCatching { media.resolveRecovery(track) }.getOrNull()
        if (recovered != null && (
                DownloadQualityPolicy.isLossless(recovered.badge) ||
                    DownloadQualityPolicy.isYouTubeFallback(recovered.badge)
            )
        ) {
            return recovered
        }
        return resolveDownloadStream(
            media, extensions, track, settings, signedIn,
            allowOpus = true,
        )
    }
    val recovered = runSuspendCatching { media.resolveRecovery(track) }.getOrNull() ?: return null
    return resolveDownloadStream(media, extensions, track, settings, signedIn, recovered)
}
