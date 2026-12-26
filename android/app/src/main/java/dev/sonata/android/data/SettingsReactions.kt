package dev.sonata.android.data

import androidx.compose.runtime.Immutable
import dev.sonata.android.discord.DiscordActivityType
import java.util.Locale

@Immutable
data class SettingsAppearanceSlice(
    val onboardingCompleted: Boolean,
    val userDisplayName: String,
    val appLanguage: AppLanguage,
    val designTheme: DesignTheme,
    val themeMode: ThemeMode,
    val widgetTheme: WidgetTheme,
    val materialDynamicColor: Boolean,
    val materialCustomSeedArgb: Long = 0L,
    val materialCustomSecondaryArgb: Long = 0L,
    val materialCustomTertiaryArgb: Long = 0L,
    val materialPaletteStyle: MaterialPaletteStyle = MaterialPaletteStyle.TONAL_SPOT,
    val materialSavedPalettes: List<CustomMaterialPalette> = emptyList(),
    val materialActivePaletteId: String = "",
    val liquidGlassEnabled: Boolean,
    val glassPerformance: Boolean,
    val reduceDynamicBlur: Boolean,
    val reduceAnimation: Boolean,
    val animatedArtwork: Boolean,
    val animatedArtworkCellular: Boolean,
    val artworkTintedPages: Boolean,
    val fullScreenCoverArt: Boolean,
    val fullScreenDetailCover: Boolean,
    val showTotalDuration: Boolean,
    val hideLyricsPreview: Boolean,
    val playerBackdropMode: PlayerBackdropMode,
    val fpsLimit: Int,
    val lyricsBlurEnabled: Boolean,
    val lyricsTranslationEnabled: Boolean,
    val lyricsTranslationLang: String,
    val lyricsRomanizationEnabled: Boolean,
    val lyricsOffsetMs: Long,
    val prioritizeWordSync: Boolean,
    val lyricFontId: String,
    val lyricsProviderOrder: List<String>,
    val hideStatusBarInPlayer: Boolean,
    val hideSongStatus: Boolean,
    val showNerdStats: Boolean,
)

@Immutable
data class SettingsPlaybackSlice(
    val audioQuality: AudioQualityTier,
    val preferHighQuality: Boolean,
    val gaplessEnabled: Boolean,
    val crossfadeEnabled: Boolean,
    val crossfadeSeconds: Int,
    val automixEnabled: Boolean,
    val clapEnabled: Boolean = true,
    val discoveryEnabled: Boolean = true,
    val hfAutoUpdateModels: Boolean = true,
    val normalizationMode: NormalizationMode,
    val skipSilenceEnabled: Boolean,
    val usbBitPerfectEnabled: Boolean,
    val sleepTimerFadeOut: Boolean,
    val playbackSpeed: Float,
    val eqEnabled: Boolean,
    val eqPreset: String,
    val eqBandsDb: List<Float>,
    val eqStateJson: String,
    val customEqPresets: List<CustomEqPreset>,
    val deviceAutoEqEnabled: Boolean,
    val deviceEqProfiles: Map<String, String>,
    val autoplayEnabled: Boolean,
    val shuffleEnabled: Boolean,
    val shuffledPlaylistIds: Set<String>,
    val repeatMode: Int,
    val stopMusicOnClose: Boolean,
    val suppressVideoAudioQualityWarning: Boolean,
    val videoQuality: VideoQualityPreference,
)

@Immutable
data class SettingsDownloadsStorageSlice(
    val downloadQuality: DownloadQualityTier,
    val downloadIncludeJioSaavn: Boolean,
    val downloadIncludeExtensions: Boolean,
    val autoDownloadPlayedFlac: Boolean,
    val autoUpgradeDownloadsToFlac: Boolean,
    val downloadStorageLocation: DownloadStorageLocation,
    val wifiOnlyDownloads: Boolean,
    val exportDownloads: Boolean,
    val autoDownloadLiked: Boolean,
    val downloadVideosIfAvailable: Boolean,
    val videoDownloadQuality: VideoDownloadQuality,
    val smartOfflineSyncEnabled: Boolean,
    val smartSyncPinnedPlaylists: Boolean,
    val smartSyncLikedSongs: Boolean,
    val smartSyncWifiOnly: Boolean,
    val smartSyncPersonalMixes: Boolean,
    val smartSyncRequireCharging: Boolean,
    val smartSyncStorageLimitGb: Int,
    val smartSyncIntervalHours: Int,
    val cacheLimitGb: Int,
    val backgroundChargingAnalysisEnabled: Boolean,
)

@Immutable
data class SettingsSourcesContentSlice(
    val personalOnlyMode: Boolean,
    val jioSaavnEnabled: Boolean,
    val localMusicEnabled: Boolean,
    val excludeNonMusicAudio: Boolean,
    val localMusicMinDurationSecs: Int,
    val localMusicFolders: Set<String>,
    val attributePersonalToYtm: Boolean,
    val hideRecents: Boolean,
    val hideTopPicks: Boolean,
    val hideHomeMoods: Boolean,
    val hideHomeVideos: Boolean,
    val squareVideoThumbnails: Boolean,
)

@Immutable
data class SettingsEcosystemSlice(
    val anonymousUsageStatsEnabled: Boolean,
    val discordRpcEnabled: Boolean,
    val discordAppId: String,
    val discordActivityType: DiscordActivityType,
    val discordShowTimestamps: Boolean,
    val discordShowArtwork: Boolean,
    val discordShowButtons: Boolean,
    val lastFmEnabled: Boolean,
    val listenBrainzEnabled: Boolean,
    val carLyricsEnabled: Boolean = false,
    val carLyricsOnPhoneEnabled: Boolean = false,
    val carLyricsStyle: CarLyricsStyle = CarLyricsStyle.OFF,
    val carLyricsKeepTitle: Boolean = true,
    val carLyricsLines: CarLyricsLines = CarLyricsLines.WRAP_TWO,
    val carLyricsTranslationEnabled: Boolean = false,
    val carGridEnabled: Boolean = true,
    val carFoldersCsv: String = "",
    val carSessionButtonsCsv: String = "",
    val carHoldSeekEnabled: Boolean = false,
    val carHoldSeekSeconds: Int = 10,
    val carScreenOnEnabled: Boolean = false,
    val carDeviceKey: String = "",
    val carDeviceName: String = "",
)

enum class AnimatedArtworkReaction {
    NONE,
    CLEAR,
    RESOLVE_IF_MISSING,
}

enum class LocalMusicReaction {
    NONE,
    RESCAN,
    CLEAR,
}

enum class AutoDownloadLikedReaction {
    NONE,
    TRIGGER_SYNC,
    DISABLE,
}

enum class DeviceAutoEqReaction {
    NONE,
    APPLY_FOR_ACTIVE_DEVICE,
    RESET_LAST_DEVICE,
}

/**
 * Pure diff descriptor capturing every runtime reaction required when transitioning
 * from [previous] (or `null` on initial cold-launch load) to [current].
 *
 * Drives the single reactive settings dispatch pipeline across playback, DSP, widgets,
 * smart offline sync, auto-downloads, local music, and engine configuration.
 */
@Immutable
data class SettingsReactions(
    val isInitialLoad: Boolean,
    val resolvedFps: Int,
    val effectiveLanguageCode: String,
    val syncVisualFlags: Boolean,
    val syncServerFlags: Boolean,
    val syncNavigationPersonalOnly: Boolean,
    val syncPlaybackUiFlags: Boolean,
    val syncMediaControllerRepeatMode: Boolean,
    val animatedArtworkAction: AnimatedArtworkReaction,
    val syncEngineAudioQuality: Boolean,
    val invalidateStreamCacheAndPrefetch: Boolean,
    val applyAudioSettings: Boolean,
    val stageCrossfadeNext: Boolean,
    val resolveReplayGainForActiveTrack: Boolean,
    val refreshWidgets: Boolean,
    val syncSmartOfflineSchedule: Boolean,
    val triggerSmartOfflineSyncNow: Boolean,
    val autoDownloadLikedAction: AutoDownloadLikedReaction,
    val localMusicAction: LocalMusicReaction,
    val personalOnlyModeChanged: Boolean,
    val deviceAutoEqAction: DeviceAutoEqReaction,
    val pingAnonymousUsageStats: Boolean,
    val effectiveLanguageChanged: Boolean,
    val clapTurnedOn: Boolean = false,
    val discoveryTurnedOn: Boolean = false,
    val hfAutoUpdateTurnedOn: Boolean = false,
    val cacheBudgetChanged: Boolean = false,
    val syncBackgroundAnalysisSchedule: Boolean = false,
)

fun computeSettingsReactions(
    previous: SonataSettingsState?,
    current: SonataSettingsState,
    supports120Hz: Boolean = false,
    deviceLocale: Locale = Locale.getDefault(),
): SettingsReactions {
    val resolvedFps = if (current.fpsLimit >= 120 && supports120Hz) 120 else 60
    val prevFps = previous?.let { if (it.fpsLimit >= 120 && supports120Hz) 120 else 60 }
    val effectiveLang = resolveEffectiveLanguageCode(current.appLanguage, deviceLocale)
    val prevEffectiveLang = previous?.let { resolveEffectiveLanguageCode(it.appLanguage, deviceLocale) }

    val prevAppearance = previous?.toAppearanceSlice()
    val curAppearance = current.toAppearanceSlice()
    val prevPlayback = previous?.toPlaybackSlice()
    val curPlayback = current.toPlaybackSlice()
    val prevDownloads = previous?.toDownloadsStorageSlice()
    val curDownloads = current.toDownloadsStorageSlice()
    val prevSources = previous?.toSourcesContentSlice()
    val curSources = current.toSourcesContentSlice()
    val prevEcosystem = previous?.toEcosystemSlice()
    val curEcosystem = current.toEcosystemSlice()

    val crossfadeOrAutomixChanged = prevPlayback == null ||
        prevPlayback.crossfadeEnabled != curPlayback.crossfadeEnabled ||
        prevPlayback.crossfadeSeconds != curPlayback.crossfadeSeconds ||
        prevPlayback.automixEnabled != curPlayback.automixEnabled

    val applyAudio = prevPlayback == null ||
        prevPlayback.playbackSpeed != curPlayback.playbackSpeed ||
        prevPlayback.skipSilenceEnabled != curPlayback.skipSilenceEnabled ||
        prevPlayback.usbBitPerfectEnabled != curPlayback.usbBitPerfectEnabled ||
        prevPlayback.eqEnabled != curPlayback.eqEnabled ||
        prevPlayback.eqBandsDb != curPlayback.eqBandsDb ||
        prevPlayback.eqStateJson != curPlayback.eqStateJson ||
        prevPlayback.normalizationMode != curPlayback.normalizationMode ||
        prevPlayback.gaplessEnabled != curPlayback.gaplessEnabled ||
        crossfadeOrAutomixChanged ||
        prevPlayback.stopMusicOnClose != curPlayback.stopMusicOnClose

    val qualityPrefChanged = prevPlayback != null && prevSources != null && (
        prevPlayback.audioQuality != curPlayback.audioQuality ||
            prevPlayback.preferHighQuality != curPlayback.preferHighQuality ||
            prevSources.jioSaavnEnabled != curSources.jioSaavnEnabled
        )

    val smartSyncSettingsChanged = prevDownloads != null && (
        prevDownloads.smartOfflineSyncEnabled != curDownloads.smartOfflineSyncEnabled ||
            prevDownloads.smartSyncPinnedPlaylists != curDownloads.smartSyncPinnedPlaylists ||
            prevDownloads.smartSyncLikedSongs != curDownloads.smartSyncLikedSongs ||
            prevDownloads.smartSyncWifiOnly != curDownloads.smartSyncWifiOnly ||
            prevDownloads.smartSyncPersonalMixes != curDownloads.smartSyncPersonalMixes ||
            prevDownloads.smartSyncRequireCharging != curDownloads.smartSyncRequireCharging ||
            prevDownloads.smartSyncStorageLimitGb != curDownloads.smartSyncStorageLimitGb ||
            prevDownloads.smartSyncIntervalHours != curDownloads.smartSyncIntervalHours
        )

    val localMusicChanged = prevSources != null && (
        prevSources.localMusicEnabled != curSources.localMusicEnabled ||
            prevSources.excludeNonMusicAudio != curSources.excludeNonMusicAudio ||
            prevSources.localMusicMinDurationSecs != curSources.localMusicMinDurationSecs ||
            prevSources.localMusicFolders != curSources.localMusicFolders
        )

    return SettingsReactions(
        isInitialLoad = previous == null,
        resolvedFps = resolvedFps,
        effectiveLanguageCode = effectiveLang,
        syncVisualFlags = prevAppearance == null ||
            prevAppearance.liquidGlassEnabled != curAppearance.liquidGlassEnabled ||
            prevFps != resolvedFps,
        syncServerFlags = prevSources == null ||
            prevSources.personalOnlyMode != curSources.personalOnlyMode ||
            prevSources.localMusicEnabled != curSources.localMusicEnabled ||
            prevSources.attributePersonalToYtm != curSources.attributePersonalToYtm,
        syncNavigationPersonalOnly = prevSources == null ||
            prevSources.personalOnlyMode != curSources.personalOnlyMode,
        syncPlaybackUiFlags = prevPlayback == null || prevAppearance == null ||
            prevPlayback.preferHighQuality != curPlayback.preferHighQuality ||
            prevAppearance.animatedArtwork != curAppearance.animatedArtwork ||
            prevPlayback.gaplessEnabled != curPlayback.gaplessEnabled ||
            crossfadeOrAutomixChanged ||
            prevPlayback.repeatMode != curPlayback.repeatMode ||
            prevPlayback.shuffleEnabled != curPlayback.shuffleEnabled ||
            prevPlayback.shuffledPlaylistIds != curPlayback.shuffledPlaylistIds,
        syncMediaControllerRepeatMode = prevPlayback == null ||
            prevPlayback.repeatMode != curPlayback.repeatMode,
        animatedArtworkAction = when {
            !curAppearance.animatedArtwork -> AnimatedArtworkReaction.CLEAR
            prevAppearance == null || !prevAppearance.animatedArtwork -> AnimatedArtworkReaction.RESOLVE_IF_MISSING
            else -> AnimatedArtworkReaction.NONE
        },
        syncEngineAudioQuality = prevPlayback == null ||
            prevPlayback.audioQuality != curPlayback.audioQuality,
        invalidateStreamCacheAndPrefetch = qualityPrefChanged,
        applyAudioSettings = applyAudio,
        stageCrossfadeNext = crossfadeOrAutomixChanged,
        resolveReplayGainForActiveTrack = prevPlayback != null &&
            prevPlayback.normalizationMode != curPlayback.normalizationMode &&
            (
                curPlayback.normalizationMode == NormalizationMode.REPLAYGAIN_TRACK ||
                    curPlayback.normalizationMode == NormalizationMode.REPLAYGAIN_ALBUM
                ),
        refreshWidgets = prevAppearance != null && (
            prevAppearance.appLanguage != curAppearance.appLanguage ||
                prevAppearance.themeMode != curAppearance.themeMode ||
                prevAppearance.widgetTheme != curAppearance.widgetTheme
            ),
        syncSmartOfflineSchedule = smartSyncSettingsChanged,
        triggerSmartOfflineSyncNow = prevDownloads != null &&
            !prevDownloads.smartOfflineSyncEnabled &&
            curDownloads.smartOfflineSyncEnabled,
        autoDownloadLikedAction = when {
            prevDownloads == null -> AutoDownloadLikedReaction.NONE
            !prevDownloads.autoDownloadLiked && curDownloads.autoDownloadLiked -> AutoDownloadLikedReaction.TRIGGER_SYNC
            prevDownloads.autoDownloadLiked && !curDownloads.autoDownloadLiked -> AutoDownloadLikedReaction.DISABLE
            else -> AutoDownloadLikedReaction.NONE
        },
        localMusicAction = when {
            !localMusicChanged -> LocalMusicReaction.NONE
            curSources.localMusicEnabled -> LocalMusicReaction.RESCAN
            else -> LocalMusicReaction.CLEAR
        },
        personalOnlyModeChanged = prevSources != null &&
            prevSources.personalOnlyMode != curSources.personalOnlyMode,
        deviceAutoEqAction = when {
            prevPlayback == null || prevPlayback.deviceAutoEqEnabled == curPlayback.deviceAutoEqEnabled ->
                DeviceAutoEqReaction.NONE
            curPlayback.deviceAutoEqEnabled -> DeviceAutoEqReaction.APPLY_FOR_ACTIVE_DEVICE
            else -> DeviceAutoEqReaction.RESET_LAST_DEVICE
        },
        pingAnonymousUsageStats = prevEcosystem != null &&
            !prevEcosystem.anonymousUsageStatsEnabled &&
            curEcosystem.anonymousUsageStatsEnabled,
        effectiveLanguageChanged = prevEffectiveLang != null && prevEffectiveLang != effectiveLang,
        clapTurnedOn = prevPlayback != null && !prevPlayback.clapEnabled && curPlayback.clapEnabled,
        discoveryTurnedOn = prevPlayback != null && !prevPlayback.discoveryEnabled && curPlayback.discoveryEnabled,
        hfAutoUpdateTurnedOn = prevPlayback != null && !prevPlayback.hfAutoUpdateModels && curPlayback.hfAutoUpdateModels,
        cacheBudgetChanged = prevDownloads != null && prevDownloads.cacheLimitGb != curDownloads.cacheLimitGb,
        syncBackgroundAnalysisSchedule = prevDownloads == null ||
            prevDownloads.backgroundChargingAnalysisEnabled != curDownloads.backgroundChargingAnalysisEnabled,
    )
}
