package dev.sonata.android.ui.i18n

interface SonataSmartSyncProperties : SonataStringSections {
    val hdrSmartOfflineSync: String get() = smartSync.hdrSmartOfflineSync
    val footerSmartOfflineSync: String get() = smartSync.footerSmartOfflineSync
    val smartOfflineSync: String get() = smartSync.smartOfflineSync
    val smartOfflineSyncDesc: String get() = smartSync.smartOfflineSyncDesc
    val smartSyncPinnedPlaylists: String get() = smartSync.smartSyncPinnedPlaylists
    val smartSyncPinnedPlaylistsDesc: String get() = smartSync.smartSyncPinnedPlaylistsDesc
    val smartSyncLikedSongs: String get() = smartSync.smartSyncLikedSongs
    val smartSyncLikedSongsDesc: String get() = smartSync.smartSyncLikedSongsDesc
    val smartSyncWifiOnly: String get() = smartSync.smartSyncWifiOnly
    val smartSyncWifiOnlyDesc: String get() = smartSync.smartSyncWifiOnlyDesc
    val smartSyncPersonalMixes: String get() = smartSync.smartSyncPersonalMixes
    val smartSyncPersonalMixesDesc: String get() = smartSync.smartSyncPersonalMixesDesc
    val smartSyncRequireCharging: String get() = smartSync.smartSyncRequireCharging
    val smartSyncRequireChargingDesc: String get() = smartSync.smartSyncRequireChargingDesc
    val backgroundChargingAnalysis: String get() = smartSync.backgroundChargingAnalysis
    val backgroundChargingAnalysisDesc: String get() = smartSync.backgroundChargingAnalysisDesc
    val smartSyncStorageLimit: String get() = smartSync.smartSyncStorageLimit
    val smartSyncIntervalLabel: String get() = smartSync.smartSyncIntervalLabel
    val smartSyncNow: String get() = smartSync.smartSyncNow
    val smartSyncCancel: String get() = smartSync.smartSyncCancel
    val smartSyncUpToDate: String get() = smartSync.smartSyncUpToDate
    val smartSyncPausedWifi: String get() = smartSync.smartSyncPausedWifi
    val smartSyncNoSources: String get() = smartSync.smartSyncNoSources
    val smartSyncFailed: String get() = smartSync.smartSyncFailed
}
