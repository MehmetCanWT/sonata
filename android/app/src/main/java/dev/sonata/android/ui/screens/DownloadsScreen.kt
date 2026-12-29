/*
 * Downloads & Offline Manager sheet/screen for Sonata Android.
 *
 * Displays offline storage usage, active downloads with live progress & cancel
 * controls, downloaded tracks list with offline playback & deletion, and quick
 * Wi-Fi / Export toggles. Fully theme-adaptive across Violet & Moonflower
 * Dark, Light, and AMOLED modes.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import java.util.Locale
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.DEFAULT_STORAGE_LIMIT_GB
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.MAX_STORAGE_LIMIT_GB
import dev.sonata.android.data.MIN_STORAGE_LIMIT_GB
import dev.sonata.android.data.SmartOfflineSyncPlanner
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.ui.CircleGlyph
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.ROW_ART_PX
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.screens.settings.smartSyncStatusLabel
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataGlassCard
import dev.sonata.android.ui.theme.sonataGlassSurface

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsManagerSheet(
    downloads: List<DownloadedTrackRecord>,
    activeDownloads: Map<String, ActiveDownload>,
    totalBytes: Long,
    wifiOnly: Boolean,
    exportToMusic: Boolean,
    onToggleWifiOnly: () -> Unit,
    onToggleExportToMusic: () -> Unit,
    onPlayOfflineTrack: (DownloadedTrackRecord) -> Unit,
    onPlayAllOffline: () -> Unit,
    onCancelActiveDownload: (String) -> Unit,
    onRemoveDownload: (String) -> Unit,
    onClearAllDownloads: () -> Unit,
    onDismiss: () -> Unit,
    smartSyncEnabled: Boolean = false,
    smartSyncStorageLimitGb: Int = DEFAULT_STORAGE_LIMIT_GB,
    smartSyncStatus: SmartSyncStatus = SmartSyncStatus(),
    onTriggerSmartSync: () -> Unit = {},
    onCancelSmartSync: () -> Unit = {},
) {
    val themeTokens = LocalLunariaColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val activeList = remember(activeDownloads) { activeDownloads.values.toList() }
    val pillShape = remember { RoundedCornerShape(percent = 50) }
    val itemShape = remember(themeTokens.cardCornerRadius) {
        RoundedCornerShape(themeTokens.cardCornerRadius.coerceAtMost(14.dp))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = themeTokens.eclipseSurface,
        contentColor = themeTokens.onSurfacePrimary,
        dragHandle = null,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = PAGE_GUTTER),
            contentPadding = PaddingValues(top = 18.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "dl_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = strings.downloads,
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = themeTokens.onSurfacePrimary,
                        )
                        Text(
                            text = "${strings.tracksCount(downloads.size)} · ${formatBytes(totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = themeTokens.onSurfaceSecondary,
                        )
                    }
                    CircleGlyph(
                        icon = SonataIcons.Close,
                        contentDescription = strings.close,
                        onClick = onDismiss,
                    )
                }
            }

            // Storage summary & quick toggles
            item(key = "dl_summary_card") {
                SonataGlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(themeTokens.cardCornerRadius),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                            DownloadToggleChip(
                                label = strings.wifiOnlyChip(wifiOnly),
                                active = wifiOnly,
                                onClick = onToggleWifiOnly,
                                modifier = Modifier.weight(1f),
                            )
                            DownloadToggleChip(
                                label = if (exportToMusic) "Music/Sonata" else strings.storageLocationInternal,
                                active = exportToMusic,
                                onClick = onToggleExportToMusic,
                                modifier = Modifier.weight(1f),
                            )
                        }

                        if (downloads.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                val playAllBg = themeTokens.petalLavender
                                val playAllFg = contrastingForegroundFor(playAllBg)
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(pillShape)
                                        .background(playAllBg)
                                        .clickable(onClick = onPlayAllOffline),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(SonataIcons.Play, null, tint = playAllFg, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.playAll,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = playAllFg,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .height(48.dp)
                                        .sonataGlassSurface(shape = pillShape)
                                        .clip(pillShape)
                                        .clickable(onClick = onClearAllDownloads)
                                        .padding(horizontal = 16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.clear,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = themeTokens.onSurfacePrimary.copy(alpha = 0.82f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (smartSyncEnabled) {
                item(key = "dl_smart_sync_card") {
                    val strings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                    val clampedLimitGb = smartSyncStorageLimitGb.coerceIn(
                        MIN_STORAGE_LIMIT_GB,
                        MAX_STORAGE_LIMIT_GB,
                    )
                    val limitBytes = SmartOfflineSyncPlanner.storageLimitBytesForGb(clampedLimitGb)
                        .coerceAtLeast(1L)
                    val budgetFraction = (totalBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f)
                    SonataGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(themeTokens.cardCornerRadius),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = strings.hdrSmartOfflineSync,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = themeTokens.onSurfacePrimary,
                                    )
                                    Text(
                                        text = smartSyncStatusLabel(smartSyncStatus, clampedLimitGb, strings),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = themeTokens.onSurfaceSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                DownloadToggleChip(
                                    label = if (smartSyncStatus.isRunning) {
                                        strings.smartSyncCancel
                                    } else {
                                        strings.smartSyncNow
                                    },
                                    active = smartSyncStatus.isRunning,
                                    onClick = {
                                        if (smartSyncStatus.isRunning) {
                                            onCancelSmartSync()
                                        } else {
                                            onTriggerSmartSync()
                                        }
                                    },
                                    modifier = Modifier.width(128.dp),
                                )
                            }
                            LinearProgressIndicator(
                                progress = { budgetFraction },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(pillShape),
                                color = themeTokens.petalLavender,
                                trackColor = themeTokens.onSurfacePrimary.copy(alpha = 0.14f),
                            )
                            Text(
                                text = strings.smartSyncStorageUsage(
                                    formatBytes(totalBytes),
                                    clampedLimitGb,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = themeTokens.onSurfaceSecondary,
                            )
                        }
                    }
                }
            }

            // Active downloads section
            if (activeList.isNotEmpty()) {
                item(key = "dl_active_header") {
                    Text(
                        text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.activeDownloadsHeader(activeList.size),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = themeTokens.onSurfaceSecondary,
                    )
                }

                items(activeList, key = { "active_${it.videoId}" }) { item ->
                    val dlStrings = dev.sonata.android.ui.i18n.LocalSonataStrings.current
                    val localizedStage = when (item.status) {
                        "Starting" -> dlStrings.downloadStageStarting
                        "Downloading" -> dlStrings.downloadStageDownloading
                        "Downloading video" -> dlStrings.downloadStageDownloadingVideo
                        "Saving" -> dlStrings.downloadStageSaving
                        else -> item.status
                    }
                    SonataGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = itemShape,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = themeTokens.onSurfacePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${item.artist} · $localizedStage",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = themeTokens.onSurfaceSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(CircleShape)
                                        .background(themeTokens.onSurfacePrimary.copy(alpha = 0.10f))
                                        .clickable { onCancelActiveDownload(item.videoId) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Close,
                                        contentDescription = dlStrings.cancelDownload,
                                        tint = themeTokens.onSurfacePrimary,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                            LinearProgressIndicator(
                                progress = { item.progress.coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(pillShape),
                                color = themeTokens.petalLavender,
                                trackColor = themeTokens.onSurfacePrimary.copy(alpha = 0.14f),
                            )
                        }
                    }
                }
            }

            // Downloaded tracks list
            item(key = "dl_saved_header") {
                Text(
                    text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.downloaded,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = themeTokens.onSurfaceSecondary,
                )
            }

            if (downloads.isEmpty()) {
                item(key = "dl_empty") {
                    SonataGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(themeTokens.cardCornerRadius),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.Download,
                                contentDescription = null,
                                tint = themeTokens.onSurfaceSecondary.copy(alpha = 0.6f),
                                modifier = Modifier.size(32.dp),
                            )
                            Text(
                                text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.noDownloadsYet,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = themeTokens.onSurfacePrimary,
                            )
                            Text(
                                text = dev.sonata.android.ui.i18n.LocalSonataStrings.current.noDownloadsHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = themeTokens.onSurfaceSecondary,
                            )
                        }
                    }
                }
            } else {
                items(downloads, key = { it.videoId }) { rec ->
                    val artUrl = remember(rec.coverUrl) { rec.coverUrl.artworkAt(ROW_ART_PX) }
                    val artReq = rememberArtworkRequest(artUrl, ROW_ART_PX, ROW_ART_PX)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .sonataGlassSurface(shape = itemShape)
                            .clip(itemShape)
                            .clickable { onPlayOfflineTrack(rec) }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(themeTokens.onSurfacePrimary.copy(alpha = 0.08f))
                                .border(0.5.dp, themeTokens.cardStroke, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (artReq != null) {
                                AsyncImage(
                                    model = artReq,
                                    contentDescription = rec.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Icon(SonataIcons.MusicNote, null, tint = themeTokens.onSurfaceSecondary)
                            }
                        }

                        Column(Modifier.weight(1f)) {
                            Text(
                                text = rec.title,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = themeTokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val meta = buildString {
                                append(rec.artist)
                                append(" · ")
                                append(formatBytes(rec.totalSizeBytes))
                                if (!rec.codec.isNullOrBlank()) {
                                    append(" · ")
                                    append(rec.codec.uppercase())
                                }
                                if (rec.hasOfflineVideo && !rec.videoQualityLabel.isNullOrBlank()) {
                                    append(" · ")
                                    append(rec.videoQualityLabel)
                                }
                            }
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = themeTokens.onSurfaceSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        dev.sonata.android.ui.TrackRowLikeButton(
                            trackId = rec.videoId,
                            likedTint = dev.sonata.android.ui.sonataThemeAccent(),
                            unlikedTint = themeTokens.onSurfacePrimary.copy(alpha = 0.70f),
                            buttonSize = 48.dp,
                            iconSize = 18.dp,
                        )
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable { onRemoveDownload(rec.videoId) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(themeTokens.onSurfacePrimary.copy(alpha = 0.08f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = SonataIcons.Close,
                                    contentDescription = dev.sonata.android.ui.i18n.LocalSonataStrings.current.deleteDownload,
                                    tint = themeTokens.onSurfacePrimary.copy(alpha = 0.72f),
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadToggleChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val themeTokens = LocalLunariaColors.current
    val shape = remember { RoundedCornerShape(14.dp) }
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(shape)
            .background(
                if (active) themeTokens.petalLavender.copy(alpha = 0.22f) else themeTokens.onSurfacePrimary.copy(alpha = 0.08f),
            )
            .border(
                width = 0.5.dp,
                color = if (active) themeTokens.petalLavender.copy(alpha = 0.45f) else themeTokens.cardStroke,
                shape = shape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            ),
            color = if (active) themeTokens.petalLavender else themeTokens.onSurfaceSecondary,
            maxLines = 1,
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}
