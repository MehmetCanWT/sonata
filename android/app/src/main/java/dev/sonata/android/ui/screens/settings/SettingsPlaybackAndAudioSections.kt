/*
 * Downloads, Playback, and Content Preferences sections for Sonata Settings.
 */
package dev.sonata.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sonata.android.AudioOutputDeviceInfo
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.data.LosslessUpgradeStatus
import dev.sonata.android.data.MAX_STORAGE_LIMIT_GB
import dev.sonata.android.data.MIN_STORAGE_LIMIT_GB
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.SMART_SYNC_INTERVAL_OPTIONS_HOURS
import dev.sonata.android.data.SmartOfflineSyncPlanner
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.sanitizeSmartSyncIntervalHours
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import uniffi.sonata_android.AndroidAutomixModelsStatus
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DownloadsCategoryContent(
    settings: SonataSettingsState,
    downloadStorageStats: SonataDownloadManager.DownloadStorageStats,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onOpenChoice: (SettingsChoiceKind) -> Unit,
    onRequestClearAllDownloads: () -> Unit,
    smartSyncStatus: SmartSyncStatus = SmartSyncStatus(),
    onTriggerSmartSync: () -> Unit = {},
    onCancelSmartSync: () -> Unit = {},
    losslessUpgradeStatus: LosslessUpgradeStatus = LosslessUpgradeStatus(),
    onUpdateDownloadsToFlac: () -> Unit = {},
    activeProvider: uniffi.sonata_android.AndroidCatalogProvider = uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC,
) {
    val strings = LocalSonataStrings.current
    val isYtmProvider = activeProvider == uniffi.sonata_android.AndroidCatalogProvider.YOU_TUBE_MUSIC
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrQualitySources,
        footer = strings.footerQualitySources,
        secondaryText = secondaryText,
    ) {
        if (search.matches("Download Quality", "İndirme", "Загрузка", "Highest", "High", "Standard", "Data Saver", "MB")) {
            SettingsRow(
                icon = SonataIcons.Download,
                title = strings.downloadQuality,
                subtitle = downloadQualitySize(settings.downloadQuality, strings),
                value = downloadQualityShortLabel(settings.downloadQuality, strings),
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = { onOpenChoice(SettingsChoiceKind.DOWNLOAD_QUALITY) },
            )
        }
        if (search.matches("Auto-Download", "FLAC", "Lossless", "Otomatik", "İndir", "Автозагруз")) {
            SettingsSwitchRow(
                title = strings.autoDownloadPlayedFlac,
                subtitle = strings.autoDownloadPlayedFlacDesc,
                checked = settings.autoDownloadPlayedFlac,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(autoDownloadPlayedFlac = enabled) }
                },
            )
        }
        if (search.matches("Wi-Fi", "Cellular", "Network", "Hücresel")) {
            SettingsSwitchRow(
                title = strings.wifiOnlyDownloads,
                subtitle = strings.wifiOnlyDownloadsDesc,
                checked = settings.wifiOnlyDownloads,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(wifiOnlyDownloads = enabled) }
                },
            )
        }
        if (search.matches("Auto-download", "Liked", "Favorites", "Beğenilen")) {
            SettingsSwitchRow(
                title = strings.autoDownloadLiked,
                subtitle = strings.autoDownloadLikedDesc,
                checked = settings.autoDownloadLiked,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(autoDownloadLiked = enabled) }
                },
            )
        }
        if (isYtmProvider && search.matches(
                "Update Downloads",
                "İndirmeleri Güncelle",
                "Обновить загрузки",
                "FLAC",
                "Opus",
                "Upgrade",
                "Yükselt",
                "Lossless",
            )
        ) {
            SettingsSwitchRow(
                title = strings.autoUpgradeDownloadsToFlac,
                subtitle = strings.autoUpgradeDownloadsToFlacDesc,
                checked = settings.autoUpgradeDownloadsToFlac,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(autoUpgradeDownloadsToFlac = enabled) }
                },
            )
            val upgradeSubtitle = when {
                losslessUpgradeStatus.isRunning -> strings.updateDownloadsProgress(
                    losslessUpgradeStatus.checkedCount,
                    losslessUpgradeStatus.totalCandidates.coerceAtLeast(1),
                    losslessUpgradeStatus.upgradedCount,
                )
                losslessUpgradeStatus.lastRunAtMs > 0L && losslessUpgradeStatus.upgradedCount > 0 ->
                    strings.updateDownloadsUpgraded(losslessUpgradeStatus.upgradedCount)
                else -> strings.updateDownloadsFlacDesc
            }
            SettingsActionRow(
                title = strings.updateDownloadsFlac,
                subtitle = upgradeSubtitle,
                titleColor = accentTint,
                secondaryText = secondaryText,
                onClick = onUpdateDownloadsToFlac,
            )
        }
    }

    if (search.matches(
            "Smart",
            "Sync",
            "Akıllı",
            "Senkronizasyon",
            "Синхронизация",
            "Pinned",
            "Limit",
            "Liked",
            "Wi-Fi",
            "Offline",
        )
    ) {
        Spacer(Modifier.height(14.dp))

        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.hdrSmartOfflineSync,
            footer = strings.footerSmartOfflineSync,
            secondaryText = secondaryText,
        ) {
            SettingsSwitchRow(
                title = strings.smartOfflineSync,
                subtitle = strings.smartOfflineSyncDesc,
                checked = settings.smartOfflineSyncEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(smartOfflineSyncEnabled = enabled) }
                },
            )
            SettingsSwitchRow(
                title = strings.smartSyncPinnedPlaylists,
                subtitle = strings.smartSyncPinnedPlaylistsDesc,
                checked = settings.smartSyncPinnedPlaylists,
                enabled = settings.smartOfflineSyncEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(smartSyncPinnedPlaylists = enabled) }
                },
            )
            SettingsSwitchRow(
                title = strings.smartSyncLikedSongs,
                subtitle = strings.smartSyncLikedSongsDesc,
                checked = settings.smartSyncLikedSongs,
                enabled = settings.smartOfflineSyncEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(smartSyncLikedSongs = enabled) }
                },
            )
            SettingsSwitchRow(
                title = strings.smartSyncWifiOnly,
                subtitle = strings.smartSyncWifiOnlyDesc,
                checked = settings.smartSyncWifiOnly,
                enabled = settings.smartOfflineSyncEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(smartSyncWifiOnly = enabled) }
                },
            )

            addRow(dividerStart = ROW_INSET) {
                val intervalHours = sanitizeSmartSyncIntervalHours(settings.smartSyncIntervalHours)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.smartSyncIntervalLabel,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = if (settings.smartOfflineSyncEnabled) primaryText else secondaryText.copy(alpha = 0.6f),
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(accentTint.copy(alpha = 0.14f))
                                .padding(horizontal = 9.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = strings.smartSyncIntervalHoursChip(intervalHours),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = accentTint,
                            )
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SMART_SYNC_INTERVAL_OPTIONS_HOURS.forEach { hours ->
                            val selected = intervalHours == hours
                            EqPresetChip(
                                label = strings.smartSyncIntervalHoursChip(hours),
                                selected = selected,
                                cardBg = dividerColor.copy(alpha = 0.55f),
                                primaryText = primaryText,
                                secondaryText = primaryText,
                                onClick = {
                                    if (settings.smartOfflineSyncEnabled) {
                                        onUpdateSettings { it.copy(smartSyncIntervalHours = hours) }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            addRow(dividerStart = ROW_INSET) {
                val limitGb = settings.smartSyncStorageLimitGb.coerceIn(
                    MIN_STORAGE_LIMIT_GB,
                    MAX_STORAGE_LIMIT_GB,
                )
                val limitBytes = SmartOfflineSyncPlanner.storageLimitBytesForGb(limitGb).coerceAtLeast(1L)
                val usedFraction = (downloadStorageStats.downloadedBytes.toFloat() / limitBytes.toFloat())
                    .coerceIn(0f, 1f)
                val presetGbs = listOf(1, 2, 4, 8, 16)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.smartSyncStorageLimit,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = primaryText,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(dividerColor.copy(alpha = 0.7f))
                                    .clickable(enabled = limitGb > MIN_STORAGE_LIMIT_GB) {
                                        onUpdateSettings {
                                            it.copy(
                                                smartSyncStorageLimitGb = (limitGb - 1).coerceIn(
                                                    MIN_STORAGE_LIMIT_GB,
                                                    MAX_STORAGE_LIMIT_GB,
                                                ),
                                            )
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "−",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (limitGb > MIN_STORAGE_LIMIT_GB) primaryText else secondaryText.copy(alpha = 0.4f),
                                )
                            }
                            Text(
                                text = "$limitGb GB",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = primaryText,
                            )
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(dividerColor.copy(alpha = 0.7f))
                                    .clickable(enabled = limitGb < MAX_STORAGE_LIMIT_GB) {
                                        onUpdateSettings {
                                            it.copy(
                                                smartSyncStorageLimitGb = (limitGb + 1).coerceIn(
                                                    MIN_STORAGE_LIMIT_GB,
                                                    MAX_STORAGE_LIMIT_GB,
                                                ),
                                            )
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "+",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (limitGb < MAX_STORAGE_LIMIT_GB) primaryText else secondaryText.copy(alpha = 0.4f),
                                )
                            }
                        }
                    }

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        presetGbs.forEach { preset ->
                            val selected = limitGb == preset
                            EqPresetChip(
                                label = "$preset GB",
                                selected = selected,
                                cardBg = dividerColor.copy(alpha = 0.55f),
                                primaryText = primaryText,
                                secondaryText = primaryText,
                                onClick = {
                                    onUpdateSettings { it.copy(smartSyncStorageLimitGb = preset) }
                                },
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(CircleShape)
                            .background(dividerColor),
                    ) {
                        if (usedFraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(usedFraction.coerceAtLeast(0.02f))
                                    .height(7.dp)
                                    .clip(CircleShape)
                                    .background(accentTint),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.smartSyncStorageUsage(
                                formatStorageBytes(downloadStorageStats.downloadedBytes),
                                limitGb,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText,
                        )
                        Text(
                            text = smartSyncStatusLabel(smartSyncStatus, limitGb, strings),
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText,
                        )
                    }
                }
            }

            if (settings.smartOfflineSyncEnabled) {
                val limitGb = settings.smartSyncStorageLimitGb.coerceIn(
                    MIN_STORAGE_LIMIT_GB,
                    MAX_STORAGE_LIMIT_GB,
                )
                SettingsActionRow(
                    title = if (smartSyncStatus.isRunning) strings.smartSyncCancel else strings.smartSyncNow,
                    subtitle = smartSyncStatusLabel(smartSyncStatus, limitGb, strings),
                    titleColor = if (smartSyncStatus.isRunning) LocalLunariaColors.current.destructive else primaryText,
                    secondaryText = secondaryText,
                    onClick = {
                        if (smartSyncStatus.isRunning) onCancelSmartSync() else onTriggerSmartSync()
                    },
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    if (search.matches("Video", "Video Download", "1080p", "720p", "480p", "360p", "Video İndirme", "Видео")) {
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.hdrVideoDownloads,
            footer = strings.footerVideoDownloads,
            secondaryText = secondaryText,
        ) {
            if (search.matches("Video", "Download videos", "Varsa videoları", "Скачивать видео")) {
                SettingsSwitchRow(
                    title = strings.downloadVideosIfAvailable,
                    subtitle = strings.downloadVideosIfAvailableDesc,
                    checked = settings.downloadVideosIfAvailable,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(downloadVideosIfAvailable = enabled) }
                    },
                )
            }
            if (search.matches("Video", "Video Download", "1080p", "720p", "480p", "360p", "Video İndirme", "Качество загрузки видео")) {
                SettingsRow(
                    icon = SonataIcons.Tune,
                    title = strings.videoDownloadQuality,
                    subtitle = videoDownloadQualitySize(settings.videoDownloadQuality, strings),
                    value = "${settings.videoDownloadQuality.maxHeight}p",
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onClick = { onOpenChoice(SettingsChoiceKind.VIDEO_DOWNLOAD_QUALITY) },
                )
            }
        }

        Spacer(Modifier.height(14.dp))
    }

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrStorageLocation,
        footer = strings.footerStorageLocation,
        secondaryText = secondaryText,
    ) {
        if (search.matches("Storage", "Depolama", "Хранилище", "Location", "Internal", "External", "Folder")) {
            SettingsRow(
                icon = SonataIcons.Folder,
                title = strings.downloadLocation,
                subtitle = downloadStorageDetail(settings.downloadStorageLocation, strings),
                value = downloadStorageShortLabel(settings.downloadStorageLocation, strings),
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = { onOpenChoice(SettingsChoiceKind.DOWNLOAD_STORAGE) },
            )
        }

        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = strings.downloadedStorage,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = primaryText,
                    )
                    Text(
                        text = formatStorageBytes(downloadStorageStats.downloadedBytes),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = primaryText,
                    )
                }
                val localizedStorageLabel = if (downloadStorageStats.locationLabel.contains("External", ignoreCase = true)) {
                    strings.storageExternalLabel
                } else {
                    strings.storageInternalLabel
                }
                Text(
                    text = "${strings.tracksCount(downloadStorageStats.trackCount)} · $localizedStorageLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryText,
                )
                val totalBytes = downloadStorageStats.totalBytes.coerceAtLeast(1L)
                val usedBytes = (downloadStorageStats.totalBytes - downloadStorageStats.availableBytes).coerceAtLeast(0L)
                val deviceUsedFrac = (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                val downloadsFrac = if (downloadStorageStats.downloadedBytes > 0L) {
                    (downloadStorageStats.downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0.02f, 1f)
                } else {
                    0f
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                        .background(dividerColor),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(deviceUsedFrac)
                            .height(8.dp)
                            .clip(CircleShape)
                            .background(secondaryText.copy(alpha = 0.35f)),
                    )
                    if (downloadsFrac > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(downloadsFrac)
                                .height(8.dp)
                                .clip(CircleShape)
                                .background(accentTint),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Sonata: ${formatStorageBytes(downloadStorageStats.downloadedBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText,
                    )
                    Text(
                        text = strings.storageFreeOf(
                            formatStorageBytes(downloadStorageStats.availableBytes),
                            formatStorageBytes(downloadStorageStats.totalBytes),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText,
                    )
                }
            }
        }

        if (downloadStorageStats.trackCount > 0) {
            SettingsActionRow(
                title = strings.removeAllDownloads,
                subtitle = strings.deleteAllOfflineSongs(downloadStorageStats.trackCount),
                titleColor = LocalLunariaColors.current.destructive,
                secondaryText = secondaryText,
                onClick = onRequestClearAllDownloads,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlaybackCategoryContent(
    settings: SonataSettingsState,
    eco: EcosystemStrings,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    activeOutputDevice: AudioOutputDeviceInfo = AudioPipelineCoordinator.shared.activeOutputDevice.value,
    automixModelsStatus: AndroidAutomixModelsStatus? = null,
    onDownloadAutomixModels: () -> Unit = {},
    onDeleteAutomixModels: () -> Unit = {},
    onOpenEqualizerStudio: () -> Unit = {},
) {
    val strings = LocalSonataStrings.current
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrQueueTransitions,
        secondaryText = secondaryText,
    ) {
        if (search.matches("Gapless", "Aralıksız", "Непрерывное", "Queue", "Transitions")) {
            SettingsSwitchRow(
                title = eco.gaplessPlaybackTitle,
                subtitle = eco.gaplessPlaybackDescription,
                checked = settings.gaplessEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(gaplessEnabled = enabled) } },
            )
        }
        if (search.matches("Autoplay", "Sonsuz", "Бесконечный", "Queue", "Similar")) {
            SettingsSwitchRow(
                title = strings.autoplay,
                subtitle = strings.autoplayDesc,
                checked = settings.autoplayEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(autoplayEnabled = enabled) } },
            )
        }
        if (search.matches("Crossfade", "Blend", "Transitions", "Geçiş", "Кроссфейд")) {
            val effectiveSeconds = if (settings.crossfadeEnabled) settings.crossfadeSeconds.coerceIn(1, 12) else 0
            SettingsSwitchRow(
                title = eco.crossfadeTitle,
                subtitle = if (effectiveSeconds > 0) eco.crossfadeSecondsValue(effectiveSeconds) else eco.crossfadeOff,
                checked = settings.crossfadeEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(crossfadeEnabled = enabled) } },
            )
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 10.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(eco.crossfadeDescription, style = MaterialTheme.typography.bodySmall, color = secondaryText, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            eco.crossfadeSecondsValue(effectiveSeconds),
                            style = MaterialTheme.typography.labelMedium,
                            color = primaryText,
                        )
                    }
                    Slider(
                        value = effectiveSeconds.toFloat(),
                        onValueChange = { value ->
                            val sec = value.roundToInt().coerceIn(0, 12)
                            onUpdateSettings { current ->
                                if (sec == 0) {
                                    current.copy(crossfadeEnabled = false)
                                } else {
                                    current.copy(crossfadeEnabled = true, crossfadeSeconds = sec)
                                }
                            }
                        },
                        valueRange = 0f..12f,
                        steps = 11,
                        colors = SliderDefaults.colors(
                            thumbColor = accentTint,
                            activeTrackColor = accentTint,
                            inactiveTrackColor = dividerColor,
                        ),
                    )
                    Text(
                        text = eco.crossfadeVideoBypassHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText,
                    )
                }
            }
        }
        if (search.matches("Automix", "ONNX", "Beat", "Vocal", "Автомикс", "Playback", "Queue", "Transitions")) {
            SettingsSwitchRow(
                title = strings.automixTitle,
                subtitle = strings.automixDesc,
                checked = settings.automixEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(automixEnabled = enabled) } },
            )
            val isDownloading = automixModelsStatus?.downloading == true
            val isReady = automixModelsStatus?.ready == true
            val statusSubtitle = buildString {
                append(
                    when {
                        isDownloading -> strings.automixModelsDownloading
                        isReady -> "${strings.automixModelsReady} (${formatStorageBytes(automixModelsStatus?.totalBytes?.toLong() ?: 0L)})"
                        else -> strings.automixModelsMissing
                    },
                )
                automixModelsStatus?.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    append(" · ")
                    append(
                        if (err == "automix_models_release_missing") {
                            strings.automixModelsReleaseMissing
                        } else {
                            err
                        },
                    )
                }
            }
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.automixModelsLabel,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                color = primaryText,
                            )
                            Text(
                                text = statusSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (automixModelsStatus?.lastError != null) LocalLunariaColors.current.destructive else secondaryText,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        if (!isDownloading) {
                            TextButton(
                                onClick = {
                                    if (isReady) onDeleteAutomixModels() else onDownloadAutomixModels()
                                },
                            ) {
                                Text(
                                    text = if (isReady) strings.automixDeleteModels else strings.automixDownloadModels,
                                    color = if (isReady) LocalLunariaColors.current.destructive else primaryText,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    if (settings.automixEnabled && !isReady) {
                        Text(
                            text = strings.automixModelsFallbackHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText,
                        )
                    }
                }
            }
        }
        if (search.matches("Skip Silence", "Silence", "Sessizliği", "Тишина")) {
            SettingsSwitchRow(
                title = strings.skipSilence,
                subtitle = strings.skipSilenceDesc,
                checked = settings.skipSilenceEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(skipSilenceEnabled = enabled) } },
            )
        }
        if (search.matches("USB", "DAC", "Bit-Perfect", "Bit Perfect", "Exclusive", "Özel", "ЦАП")) {
            SettingsSwitchRow(
                title = strings.audioOutput.usbBitPerfectTitle,
                subtitle = strings.audioOutput.usbBitPerfectDesc,
                checked = settings.usbBitPerfectEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(usbBitPerfectEnabled = enabled) } },
            )
        }
        if (search.matches("Sleep Timer", "Fade Out", "Fade", "Uyku", "Таймер")) {
            SettingsSwitchRow(
                title = strings.sleepTimerFadeOut,
                subtitle = strings.sleepTimerFadeOutDesc,
                checked = settings.sleepTimerFadeOut,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(sleepTimerFadeOut = enabled) } },
            )
        }
    }

    Spacer(Modifier.height(14.dp))

    if (search.matches(
            "Loudness",
            "Normalization",
            "ReplayGain",
            "Dynamic",
            "LUFS",
            "Volume",
            "Ses",
            "Eşitleme",
            "Dinamik",
            "Громкость",
            "Выравнивание",
            "Нормализация",
        )
    ) {
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.loudnessNormalization,
            footer = strings.loudnessNormalizationDesc,
            secondaryText = secondaryText,
        ) {
            NormalizationMode.entries.forEach { mode ->
                SettingsChoiceRow(
                    title = normalizationModeLabel(mode, strings),
                    subtitle = normalizationModeDescription(mode, strings),
                    selected = settings.normalizationMode == mode,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    accentTint = accentTint,
                    onClick = {
                        onUpdateSettings { it.copy(normalizationMode = mode) }
                    },
                )
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches(
            "Speed",
            "Tempo",
            "Hız",
            "Скорость",
            "Equalizer",
            "EQ",
            "Audio",
            "Preset",
            "Device",
            "Auto EQ",
            "Bluetooth",
            "USB",
            "Cihaz",
            "Ön Ayar",
            "Устройство",
            "Пресет",
        )
    ) {
        var showSavePresetDialog by rememberSaveable { mutableStateOf(false) }
        var draftPresetName by rememberSaveable { mutableStateOf("") }
        var showDeviceBindingDialog by rememberSaveable { mutableStateOf(false) }

        if (showSavePresetDialog) {
            val trimmedDraft = draftPresetName.trim()
            val sanitizedDraft = SonataPreferences.sanitizeCustomEqPresetName(draftPresetName)
            val validationError = when {
                trimmedDraft.isEmpty() || sanitizedDraft != null -> null
                trimmedDraft.length > SonataPreferences.MAX_CUSTOM_EQ_PRESET_NAME_LENGTH ->
                    strings.eqPresetNameTooLongError
                else -> strings.eqPresetNameReservedError
            }
            AlertDialog(
                onDismissRequest = { showSavePresetDialog = false },
                containerColor = cardBg,
                titleContentColor = primaryText,
                textContentColor = secondaryText,
                title = { Text(strings.eqSavePresetTitle) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(dividerColor.copy(alpha = 0.45f))
                                .border(1.dp, dividerColor, RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            if (draftPresetName.isEmpty()) {
                                Text(
                                    text = strings.eqPresetNamePlaceholder,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = secondaryText,
                                )
                            }
                            BasicTextField(
                                value = draftPresetName,
                                onValueChange = { draftPresetName = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = primaryText),
                                cursorBrush = SolidColor(primaryText),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Text(
                            text = validationError ?: strings.eqPresetNameHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (validationError != null) LocalLunariaColors.current.destructive else secondaryText,
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = sanitizedDraft != null,
                        onClick = {
                            onUpdateSettings { current ->
                                SonataPreferences.saveCustomEqPreset(current, draftPresetName, current.eqBandsDb)
                                    ?: current
                            }
                            showSavePresetDialog = false
                        },
                    ) {
                        Text(
                            text = strings.save,
                            color = if (sanitizedDraft != null) primaryText else secondaryText.copy(alpha = 0.4f),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showSavePresetDialog = false }) {
                        Text(strings.cancel, color = primaryText)
                    }
                },
            )
        }

        if (showDeviceBindingDialog) {
            val currentBound = settings.deviceEqProfiles[activeOutputDevice.id]
            val selectablePresets = EqPresets + settings.customEqPresets.map { it.name }
            AlertDialog(
                onDismissRequest = { showDeviceBindingDialog = false },
                containerColor = cardBg,
                titleContentColor = primaryText,
                textContentColor = secondaryText,
                title = {
                    Text(
                        text = "${activeOutputDevice.label} · ${outputDeviceKindLabel(activeOutputDevice.kind, strings)}",
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val applyBinding: (String?) -> Unit = { chosenPreset ->
                            onUpdateSettings { current ->
                                val updated = SonataPreferences.setDeviceEqProfile(
                                    current,
                                    activeOutputDevice.id,
                                    chosenPreset,
                                )
                                val resolved = SonataPreferences.resolveAutoEqForDevice(
                                    updated,
                                    activeOutputDevice.id,
                                )
                                if (resolved != null) {
                                    updated.copy(
                                        eqEnabled = resolved.eqEnabled,
                                        eqPreset = resolved.presetName,
                                        eqBandsDb = resolved.bandsDb,
                                    )
                                } else {
                                    updated
                                }
                            }
                            showDeviceBindingDialog = false
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { applyBinding(null) }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = strings.eqDeviceNoPreset,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontWeight = if (currentBound == null) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = primaryText,
                                modifier = Modifier.weight(1f),
                            )
                            if (currentBound == null) {
                                Icon(
                                    imageVector = SonataIcons.Check,
                                    contentDescription = strings.done,
                                    tint = accentTint,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        selectablePresets.forEach { presetName ->
                            val isSelected = currentBound != null && currentBound.equals(presetName, ignoreCase = true)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { applyBinding(presetName) }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = eqPresetLabel(presetName, strings),
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    ),
                                    color = primaryText,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isSelected) {
                                    Icon(
                                        imageVector = SonataIcons.Check,
                                        contentDescription = strings.done,
                                        tint = accentTint,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showDeviceBindingDialog = false }) {
                        Text(strings.close, color = primaryText)
                    }
                },
            )
        }

        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.hdrSpeedAndTiming,
            secondaryText = secondaryText,
        ) {
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(strings.playbackSpeed, style = MaterialTheme.typography.bodyLarge, color = primaryText)
                        Text(
                            String.format(Locale.US, "%.2fx", settings.playbackSpeed),
                            style = MaterialTheme.typography.labelLarge,
                            color = primaryText,
                        )
                    }
                    Slider(
                        value = settings.playbackSpeed,
                        onValueChange = { v ->
                            val snapped = ((v * 20f).roundToInt() / 20f).coerceIn(0.5f, 2.0f)
                            onUpdateSettings { it.copy(playbackSpeed = snapped) }
                        },
                        valueRange = 0.5f..2.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = accentTint,
                            activeTrackColor = accentTint,
                            inactiveTrackColor = dividerColor,
                        ),
                    )
                }
            }

            SettingsSwitchRow(
                title = strings.equalizerTitle,
                subtitle = if (settings.eqEnabled) {
                    eqPresetLabel(settings.eqPreset, strings)
                } else {
                    strings.off
                },
                checked = settings.eqEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(eqEnabled = enabled) } },
            )

            addRow(dividerStart = ROW_INSET) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenEqualizerStudio)
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = accentTint,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = strings.eqOpenStudio,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = primaryText,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = strings.eqOpenStudio,
                        tint = secondaryText,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            if (settings.eqEnabled) {
                addRow(dividerStart = ROW_INSET) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ROW_INSET, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            EqPresets.forEach { preset ->
                                EqPresetChip(
                                    label = eqPresetLabel(preset, strings),
                                    selected = settings.eqPreset.equals(preset, ignoreCase = true),
                                    cardBg = dividerColor,
                                    primaryText = primaryText,
                                    secondaryText = secondaryText,
                                    onClick = {
                                        onUpdateSettings {
                                            it.copy(
                                                eqPreset = preset,
                                                eqBandsDb = eqPresetCurve(preset, it.customEqPresets),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                        if (settings.customEqPresets.isNotEmpty()) {
                            Text(
                                text = strings.eqCustomPresets,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = secondaryText,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                settings.customEqPresets.forEach { customPreset ->
                                    EqPresetChip(
                                        label = customPreset.name,
                                        selected = settings.eqPreset.equals(customPreset.name, ignoreCase = true),
                                        cardBg = dividerColor,
                                        primaryText = primaryText,
                                        secondaryText = secondaryText,
                                        onClick = {
                                            onUpdateSettings {
                                                it.copy(
                                                    eqPreset = customPreset.name,
                                                    eqBandsDb = eqPresetCurve(customPreset.name, it.customEqPresets),
                                                )
                                            }
                                        },
                                        onDelete = {
                                            onUpdateSettings { current ->
                                                SonataPreferences.deleteCustomEqPreset(current, customPreset.name)
                                            }
                                        },
                                        deleteContentDescription = strings.eqDeletePreset,
                                    )
                                }
                            }
                        }
                        val bandLabels = EqDefaults.BAND_LABELS
                        bandLabels.forEachIndexed { idx, freq ->
                            val gain = settings.eqBandsDb.getOrElse(idx) { 0f }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = freq,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = secondaryText,
                                    modifier = Modifier.width(50.dp),
                                )
                                Slider(
                                    value = gain,
                                    onValueChange = { next ->
                                        val updated = settings.eqBandsDb.toMutableList().apply {
                                            while (size < EqDefaults.BAND_COUNT) add(0f)
                                            this[idx] = (next * 2f).roundToInt() / 2f
                                        }
                                        onUpdateSettings { it.copy(eqPreset = "Custom", eqBandsDb = updated) }
                                    },
                                    valueRange = -12f..12f,
                                    modifier = Modifier.weight(1f),
                                    colors = SliderDefaults.colors(
                                        thumbColor = accentTint,
                                        activeTrackColor = accentTint,
                                        inactiveTrackColor = dividerColor,
                                    ),
                                )
                                Text(
                                    text = String.format(Locale.US, "%+.1f", gain),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = primaryText,
                                    modifier = Modifier.width(42.dp),
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(dividerColor)
                                    .clickable {
                                        val existingCustom = settings.customEqPresets.firstOrNull {
                                            it.name.equals(settings.eqPreset, ignoreCase = true)
                                        }
                                        draftPresetName = existingCustom?.name ?: ""
                                        showSavePresetDialog = true
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = SonataIcons.Add,
                                    contentDescription = null,
                                    tint = primaryText,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = strings.eqSavePreset,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = primaryText,
                                )
                            }
                        }
                    }
                }
            }

            SettingsSwitchRow(
                title = strings.eqAutoPerDevice,
                subtitle = strings.eqAutoPerDeviceDesc,
                checked = settings.deviceAutoEqEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(deviceAutoEqEnabled = enabled) } },
            )

            addRow(dividerStart = ROW_INSET) {
                val activeBoundPreset = settings.deviceEqProfiles[activeOutputDevice.id]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showDeviceBindingDialog = true }
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.eqActiveOutputDevice,
                            style = MaterialTheme.typography.bodyLarge,
                            color = primaryText,
                        )
                        Text(
                            text = "${activeOutputDevice.label} · ${outputDeviceKindLabel(activeOutputDevice.kind, strings)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = activeBoundPreset?.let { eqPresetLabel(it, strings) } ?: strings.eqDeviceNoPreset,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = if (activeBoundPreset != null) primaryText else secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        imageVector = SonataIcons.ChevronRight,
                        contentDescription = strings.eqDeviceBindingAction,
                        tint = secondaryText,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            if (settings.deviceEqProfiles.isNotEmpty()) {
                addRow(dividerStart = ROW_INSET) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ROW_INSET, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = strings.eqSavedDeviceBindings,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = secondaryText,
                        )
                        settings.deviceEqProfiles.entries
                            .sortedBy { it.key.lowercase(Locale.ROOT) }
                            .forEach { (deviceId, presetName) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(dividerColor.copy(alpha = 0.45f))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = formatDeviceBindingLabel(deviceId, activeOutputDevice, strings),
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                        color = primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = eqPresetLabel(presetName, strings),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = secondaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .clickable {
                                                onUpdateSettings { current ->
                                                    SonataPreferences.setDeviceEqProfile(current, deviceId, null)
                                                }
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = SonataIcons.Close,
                                            contentDescription = strings.eqUnbindDevice,
                                            tint = secondaryText,
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                }
                            }
                    }
                }
            }
        }
    }
}

private fun normalizationModeLabel(mode: NormalizationMode, strings: SonataStrings): String = when (mode) {
    NormalizationMode.OFF -> strings.normModeOff
    NormalizationMode.REPLAYGAIN_TRACK -> strings.normModeReplayGainTrack
    NormalizationMode.REPLAYGAIN_ALBUM -> strings.normModeReplayGainAlbum
    NormalizationMode.DYNAMIC -> strings.normModeDynamic
}

private fun normalizationModeDescription(mode: NormalizationMode, strings: SonataStrings): String = when (mode) {
    NormalizationMode.OFF -> strings.normModeOffDesc
    NormalizationMode.REPLAYGAIN_TRACK -> strings.normModeReplayGainTrackDesc
    NormalizationMode.REPLAYGAIN_ALBUM -> strings.normModeReplayGainAlbumDesc
    NormalizationMode.DYNAMIC -> strings.normModeDynamicDesc
}

@Composable
internal fun ContentPreferencesCategoryContent(
    settings: SonataSettingsState,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
) {
    val strings = LocalSonataStrings.current
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrHomeFeed,
        footer = strings.footerHomeFeed,
        secondaryText = secondaryText,
    ) {
        if (search.matches("Hide Recents", "Recents", "Recently Played", "Last Played", "Son")) {
            SettingsSwitchRow(
                title = strings.hideRecents,
                subtitle = strings.hideRecentsDesc,
                checked = settings.hideRecents,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideRecents = enabled) } },
            )
        }
        if (search.matches("Hide Top Picks", "Top Picks", "Featured", "Önerilen", "Рекомендации")) {
            SettingsSwitchRow(
                title = strings.hideTopPicks,
                subtitle = strings.hideTopPicksDesc,
                checked = settings.hideTopPicks,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideTopPicks = enabled) } },
            )
        }
        if (search.matches("Hide Find Your Mood", "Mood", "Moods", "Ruh Hali", "Настроение")) {
            SettingsSwitchRow(
                title = strings.hideHomeMoods,
                subtitle = strings.hideHomeMoodsDesc,
                checked = settings.hideHomeMoods,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideHomeMoods = enabled) } },
            )
        }
        if (search.matches("Hide Home Videos", "Videos", "Music Videos", "Video", "Видео")) {
            SettingsSwitchRow(
                title = strings.hideHomeVideos,
                subtitle = strings.hideHomeVideosDesc,
                checked = settings.hideHomeVideos,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideHomeVideos = enabled) } },
            )
        }
        if (search.matches("Square Video Thumbnails", "Square", "Thumbnails", "Videos", "Kare", "Квадратные")) {
            SettingsSwitchRow(
                title = strings.squareVideoThumbnails,
                subtitle = strings.squareVideoThumbnailsDesc,
                checked = settings.squareVideoThumbnails,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(squareVideoThumbnails = enabled) } },
            )
        }
    }
}
