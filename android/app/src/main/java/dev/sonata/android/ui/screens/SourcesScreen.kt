/*
 * Dedicated Sources / Kaynaklar hub for Sonata Android Settings.
 *
 * Groups Personal Only Mode, streaming Modules (JioSaavn lossless/320k + YTM playback
 * attribution), Local Music scanning/permission controls, and Self-Hosted Servers
 * (Jellyfin, Subsonic, SMB, WebDAV) with live reachability health badges and
 * real throughput Speed Test (Mbps) controls.
 */
package dev.sonata.android.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.data.LocalAudioTrack
import dev.sonata.android.data.LocalMusicScanner
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.SourcesStrings
import dev.sonata.android.ui.i18n.sourcesStrings
import dev.sonata.android.ui.rememberSafeTopInset
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import java.util.Locale
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSpeedTestReport
import uniffi.sonata_android.AndroidTrack

/**
 * Per-server live health check and download throughput benchmark state.
 */
@Immutable
data class ServerDiagnosticState(
    val checkingHealth: Boolean = false,
    val healthReport: AndroidServerHealthReport? = null,
    val healthError: String? = null,
    val runningSpeedTest: Boolean = false,
    val speedTestReport: AndroidServerSpeedTestReport? = null,
    val speedTestError: String? = null,
    val rescanning: Boolean = false,
    val rescanSummary: String? = null,
    val rescanError: String? = null,
)

private val SourcesGroupShape = RoundedCornerShape(14.dp)
private val SourcesSwitchGreen = Color(0xFF34C759)

/**
 * Standalone full-screen Sources / Kaynaklar view wrapping [SourcesHubContent].
 */
@Composable
fun SourcesScreen(
    settings: SonataSettingsState,
    signedIn: Boolean,
    localTrackCount: Int,
    localPermissionGranted: Boolean,
    servers: List<AndroidServerProfile>,
    serverDiagnostics: Map<String, ServerDiagnosticState>,
    onTogglePersonalOnlyMode: (Boolean) -> Unit,
    onToggleJioSaavn: (Boolean) -> Unit,
    onToggleAttributePersonalToYtm: (Boolean) -> Unit,
    onToggleLocalMusic: (Boolean) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onRescanLocalMusic: () -> Unit,
    onProbeServerHealth: (String) -> Unit,
    onRunServerSpeedTest: (String) -> Unit,
    onOpenServers: (String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    localTracks: List<LocalAudioTrack> = emptyList(),
    onPlayLocalTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    localAvailableFolders: List<String> = emptyList(),
    onToggleExcludeNonMusic: (Boolean) -> Unit = {},
    onToggleLocalMusicFolder: (String) -> Unit = {},
    onAddLocalMusicFolder: () -> Unit = {},
    onClearLocalMusicFolders: () -> Unit = {},
    onRescanServer: (String) -> Unit = {},
) {
    val tokens = LocalLunariaColors.current
    val statusTop = rememberSafeTopInset()
    val src = remember(settings.appLanguage) { sourcesStrings(settings.appLanguage) }
    val pageBg = if (tokens.isDark) BasicPalette.DarkBackground else BasicPalette.LightBackground
    val cardBg = if (tokens.isDark) BasicPalette.DarkSurfaceVariant else BasicPalette.LightSurfaceVariant
    val dividerColor = if (tokens.isDark) BasicPalette.DarkOutline else BasicPalette.LightOutline
    val primaryText = if (tokens.isDark) Color.White else BasicPalette.NeutralInk
    val secondaryText = if (tokens.isDark) BasicPalette.DarkOnSurfaceVariant else BasicPalette.LightOnSurfaceVariant

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(pageBg)
            .padding(top = statusTop)
            .navigationBarsPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxSize(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(cardBg)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.ChevronLeft,
                        contentDescription = null,
                        tint = primaryText,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = src.sourcesTitle,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = src.sourcesSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 32.dp),
            ) {
                SourcesHubContent(
                    settings = settings,
                    signedIn = signedIn,
                    localTrackCount = localTrackCount,
                    localPermissionGranted = localPermissionGranted,
                    servers = servers,
                    serverDiagnostics = serverDiagnostics,
                    cardBg = cardBg,
                    dividerColor = dividerColor,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onTogglePersonalOnlyMode = onTogglePersonalOnlyMode,
                    onToggleJioSaavn = onToggleJioSaavn,
                    onToggleAttributePersonalToYtm = onToggleAttributePersonalToYtm,
                    onToggleLocalMusic = onToggleLocalMusic,
                    onRequestLocalPermission = onRequestLocalPermission,
                    onRescanLocalMusic = onRescanLocalMusic,
                    onProbeServerHealth = onProbeServerHealth,
                    onRunServerSpeedTest = onRunServerSpeedTest,
                    onOpenServers = onOpenServers,
                    localTracks = localTracks,
                    onPlayLocalTrack = onPlayLocalTrack,
                    localAvailableFolders = localAvailableFolders,
                    onToggleExcludeNonMusic = onToggleExcludeNonMusic,
                    onToggleLocalMusicFolder = onToggleLocalMusicFolder,
                    onAddLocalMusicFolder = onAddLocalMusicFolder,
                    onClearLocalMusicFolders = onClearLocalMusicFolders,
                    onRescanServer = onRescanServer,
                )
            }
        }
    }
}

/**
 * Reusable inset-grouped Sources / Kaynaklar content embedded inside Settings or [SourcesScreen].
 */
@Composable
fun SourcesHubContent(
    settings: SonataSettingsState,
    signedIn: Boolean,
    localTrackCount: Int,
    localPermissionGranted: Boolean,
    servers: List<AndroidServerProfile>,
    serverDiagnostics: Map<String, ServerDiagnosticState>,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onTogglePersonalOnlyMode: (Boolean) -> Unit,
    onToggleJioSaavn: (Boolean) -> Unit,
    onToggleAttributePersonalToYtm: (Boolean) -> Unit,
    onToggleLocalMusic: (Boolean) -> Unit,
    onRequestLocalPermission: () -> Unit,
    onRescanLocalMusic: () -> Unit,
    onProbeServerHealth: (String) -> Unit,
    onRunServerSpeedTest: (String) -> Unit,
    onOpenServers: (String?) -> Unit,
    searchQuery: String = "",
    localTracks: List<LocalAudioTrack> = emptyList(),
    onPlayLocalTrack: (AndroidTrack, List<AndroidTrack>) -> Unit = { _, _ -> },
    localAvailableFolders: List<String> = emptyList(),
    onToggleExcludeNonMusic: (Boolean) -> Unit = {},
    onToggleLocalMusicFolder: (String) -> Unit = {},
    onAddLocalMusicFolder: () -> Unit = {},
    onClearLocalMusicFolders: () -> Unit = {},
    onRescanServer: (String) -> Unit = {},
) {
    var localTracksExpanded by rememberSaveable { mutableStateOf(false) }
    var localFoldersExpanded by rememberSaveable { mutableStateOf(false) }
    val src = remember(settings.appLanguage) { sourcesStrings(settings.appLanguage) }
    val terms = remember(searchQuery) {
        searchQuery.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    }
    fun matches(vararg haystacks: String): Boolean {
        if (terms.isEmpty()) return true
        val combined = haystacks.joinToString(" ").lowercase()
        return terms.all { it in combined }
    }

    // 1. Personal Only Mode
    if (matches("Personal", "Kişisel", "Личное", "Only", "Offline", "YouTube", "JioSaavn", "Spotify")) {
        SourcesSectionGroup(
            header = src.personalOnlyModeTitle,
            footer = src.personalOnlyModeDescription,
            cardBg = cardBg,
            dividerColor = dividerColor,
            secondaryText = secondaryText,
        ) {
            SourcesSwitchRow(
                title = src.personalOnlyModeTitle,
                subtitle = if (settings.personalOnlyMode) src.personalOnlyModeBadge else src.sourcesSubtitle,
                checked = settings.personalOnlyMode,
                enabled = true,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = onTogglePersonalOnlyMode,
            )
        }
        Spacer(Modifier.height(14.dp))
    }

    // 2. Modules (JioSaavn 320k/lossless + Report personal plays to YouTube Music)
    if (matches("Modules", "Modüller", "Модули", "JioSaavn", "320", "Lossless", "Report", "History", "YouTube", "Attribution")) {
        SourcesSectionGroup(
            header = src.modulesTitle,
            footer = src.modulesSubtitle,
            cardBg = cardBg,
            dividerColor = dividerColor,
            secondaryText = secondaryText,
        ) {
            val effectiveJio = settings.effectiveJioSaavnEnabled()
            SourcesSwitchRow(
                title = src.jioSaavnModuleTitle,
                subtitle = if (settings.personalOnlyMode) {
                    src.jioSaavnPausedByPersonalMode
                } else {
                    src.jioSaavnModuleDescription
                },
                badge = "320k",
                checked = effectiveJio,
                enabled = !settings.personalOnlyMode,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = onToggleJioSaavn,
            )
            HorizontalDivider(
                thickness = 0.5.dp,
                color = dividerColor,
                modifier = Modifier.padding(start = 16.dp),
            )
            SourcesSwitchRow(
                title = src.attributePersonalToYtmTitle,
                subtitle = src.attributePersonalToYtmDescription,
                checked = settings.attributePersonalToYtm,
                enabled = !settings.personalOnlyMode && signedIn,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = onToggleAttributePersonalToYtm,
            )
        }
        Spacer(Modifier.height(14.dp))
    }

    // 3. Local Music
    if (matches("Local", "Yerel", "Локальная", "Device", "Permission", "Audio", "FLAC", "Scan")) {
        SourcesSectionGroup(
            header = src.localMusicTitle,
            footer = src.localMusicDescription,
            cardBg = cardBg,
            dividerColor = dividerColor,
            secondaryText = secondaryText,
        ) {
            SourcesSwitchRow(
                title = src.localMusicTitle,
                subtitle = if (settings.localMusicEnabled && localPermissionGranted) {
                    src.localTracksCount(localTrackCount)
                } else {
                    src.localMusicDescription
                },
                checked = settings.localMusicEnabled,
                enabled = true,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = onToggleLocalMusic,
            )
            if (settings.localMusicEnabled) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = dividerColor,
                    modifier = Modifier.padding(start = 16.dp),
                )
                if (!localPermissionGranted) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = src.localMusicPermissionTitle,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                color = primaryText,
                            )
                            Text(
                                text = src.localMusicPermissionSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryText,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        SourcesPillButton(
                            label = src.grantPermission,
                            containerColor = primaryText,
                            contentColor = if (primaryText == Color.White) BasicPalette.NeutralInk else Color.White,
                            onClick = onRequestLocalPermission,
                        )
                    }
                } else {
                    val effectiveLocalCount = if (localTracks.isNotEmpty()) localTracks.size else localTrackCount
                    if (localTracks.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { localTracksExpanded = !localTracksExpanded }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = SonataIcons.MusicNote,
                                contentDescription = null,
                                tint = primaryText,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = if (localTracksExpanded) src.hideLocalTracks else src.viewLocalTracks,
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                    color = primaryText,
                                )
                                Text(
                                    text = src.localTracksCount(effectiveLocalCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = secondaryText,
                                )
                            }
                            Icon(
                                imageVector = SonataIcons.ChevronRight,
                                contentDescription = null,
                                tint = secondaryText.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .size(18.dp)
                                    .rotate(if (localTracksExpanded) 90f else 0f),
                            )
                        }
                        if (localTracksExpanded) {
                            val localQueue = remember(localTracks) { localTracks.map { it.toAndroidTrack() } }
                            localTracks.forEachIndexed { idx, localTrack ->
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(start = 48.dp),
                                )
                                val folderLabel = localTrack.relativePath.ifBlank { localTrack.folderName }
                                val detailParts = buildList {
                                    if (localTrack.artist.isNotBlank()) add(localTrack.artist)
                                    if (folderLabel.isNotBlank()) add(folderLabel)
                                    if (localTrack.bitrateKbps > 0) add("${localTrack.bitrateKbps} kbps")
                                }.joinToString(" · ")
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onPlayLocalTrack(localQueue[idx], localQueue)
                                        }
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(
                                        imageVector = SonataIcons.Play,
                                        contentDescription = null,
                                        tint = primaryText.copy(alpha = 0.8f),
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = localTrack.title,
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                            color = primaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (detailParts.isNotBlank()) {
                                            Text(
                                                text = detailParts,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = secondaryText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    val durationSecs = localTrack.durationMs / 1000L
                                    if (durationSecs > 0L) {
                                        val mins = durationSecs / 60L
                                        val secs = durationSecs % 60L
                                        Text(
                                            text = "$mins:${secs.toString().padStart(2, '0')}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = secondaryText,
                                        )
                                    }
                                }
                            }
                        }
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(start = 16.dp),
                        )
                    }
                    SourcesSwitchRow(
                        title = src.excludeNonMusicTitle,
                        subtitle = src.excludeNonMusicDescription,
                        checked = settings.excludeNonMusicAudio,
                        enabled = true,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        onCheckedChange = onToggleExcludeNonMusic,
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dividerColor,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                    val combinedFolders = remember(localAvailableFolders, settings.localMusicFolders) {
                        val seen = LinkedHashMap<String, String>()
                        (localAvailableFolders + settings.localMusicFolders).forEach { raw ->
                            val clean = LocalMusicScanner.normalizeFolderPath(raw)
                            if (clean.isNotEmpty()) {
                                seen.putIfAbsent(clean.lowercase(Locale.ROOT), clean)
                            }
                        }
                        seen.values.sortedBy { it.lowercase(Locale.ROOT) }
                    }
                    val selectedFolderKeys = remember(settings.localMusicFolders) {
                        settings.localMusicFolders
                            .map { LocalMusicScanner.normalizeFolderPath(it).lowercase(Locale.ROOT) }
                            .toSet()
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { localFoldersExpanded = !localFoldersExpanded }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = SonataIcons.Folder,
                            contentDescription = null,
                            tint = primaryText,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = src.musicFoldersTitle,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                color = primaryText,
                            )
                            Text(
                                text = if (settings.localMusicFolders.isEmpty()) {
                                    src.allMusicFolders
                                } else {
                                    src.selectedFoldersCount(settings.localMusicFolders.size)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryText,
                            )
                        }
                        Icon(
                            imageVector = SonataIcons.ChevronRight,
                            contentDescription = null,
                            tint = secondaryText.copy(alpha = 0.7f),
                            modifier = Modifier
                                .size(18.dp)
                                .rotate(if (localFoldersExpanded) 90f else 0f),
                        )
                    }
                    if (localFoldersExpanded) {
                        if (combinedFolders.isEmpty()) {
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = dividerColor,
                                modifier = Modifier.padding(start = 48.dp),
                            )
                            Text(
                                text = src.noFoldersDiscovered,
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryText,
                                modifier = Modifier.padding(start = 48.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
                            )
                        } else {
                            combinedFolders.forEach { folder ->
                                val folderKey = folder.lowercase(Locale.ROOT)
                                val checked = folderKey in selectedFolderKeys
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = dividerColor,
                                    modifier = Modifier.padding(start = 48.dp),
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onToggleLocalMusicFolder(folder) }
                                        .padding(start = 48.dp, end = 16.dp, top = 11.dp, bottom = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = folder,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (checked) SourcesSwitchGreen else Color.Transparent,
                                            )
                                            .border(
                                                width = 1.dp,
                                                color = if (checked) SourcesSwitchGreen else secondaryText.copy(alpha = 0.45f),
                                                shape = CircleShape,
                                            ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (checked) {
                                            Icon(
                                                imageVector = SonataIcons.Check,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(
                            thickness = 0.5.dp,
                            color = dividerColor,
                            modifier = Modifier.padding(start = 48.dp),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 48.dp, end = 16.dp, top = 10.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SourcesPillButton(
                                label = src.addFolder,
                                containerColor = primaryText,
                                contentColor = if (primaryText == Color.White) BasicPalette.NeutralInk else Color.White,
                                onClick = onAddLocalMusicFolder,
                            )
                            if (settings.localMusicFolders.isNotEmpty()) {
                                SourcesPillButton(
                                    label = src.scanAllFolders,
                                    containerColor = dividerColor.copy(alpha = 0.45f),
                                    contentColor = primaryText,
                                    onClick = onClearLocalMusicFolders,
                                )
                            }
                        }
                    }
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dividerColor,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onRescanLocalMusic)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = SonataIcons.Folder,
                            contentDescription = null,
                            tint = primaryText,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = src.rescanLocalMusic,
                                style = MaterialTheme.typography.bodyLarge,
                                color = primaryText,
                            )
                            Text(
                                text = if (effectiveLocalCount > 0) {
                                    src.localTracksCount(effectiveLocalCount)
                                } else {
                                    src.emptyLocalMusic
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryText,
                            )
                        }
                        Icon(
                            imageVector = SonataIcons.ChevronRight,
                            contentDescription = null,
                            tint = secondaryText.copy(alpha = 0.7f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    // 4. Self-Hosted Servers (Jellyfin, Subsonic, SMB, WebDAV) with Alive + Latency + Speed Test
    if (matches("Server", "Servers", "Sunucu", "Сервер", "Jellyfin", "Subsonic", "SMB", "WebDAV", "Speed", "Hız", "Alive", "Health")) {
        SourcesSectionGroup(
            header = src.selfHostedServersTitle,
            footer = src.selfHostedServersDescription,
            cardBg = cardBg,
            dividerColor = dividerColor,
            secondaryText = secondaryText,
        ) {
            servers.forEachIndexed { idx, srv ->
                if (idx > 0) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = dividerColor,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
                SourceServerDiagnosticRow(
                    server = srv,
                    diagnostic = serverDiagnostics[srv.id] ?: ServerDiagnosticState(),
                    src = src,
                    dividerColor = dividerColor,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onOpenServer = { onOpenServers(srv.id) },
                    onCheckHealth = { onProbeServerHealth(srv.id) },
                    onRunSpeedTest = { onRunServerSpeedTest(srv.id) },
                    onRescan = { onRescanServer(srv.id) },
                )
            }
            if (servers.isNotEmpty()) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = dividerColor,
                    modifier = Modifier.padding(start = 16.dp),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenServers(null) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = SonataIcons.Add,
                    contentDescription = null,
                    tint = primaryText,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = src.selfHostedServersTitle,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = primaryText,
                    )
                    Text(
                        text = "${src.protocolJellyfin} · ${src.protocolSubsonic} · ${src.protocolSmb} · ${src.protocolWebDav}",
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                    )
                }
                Icon(
                    imageVector = SonataIcons.ChevronRight,
                    contentDescription = null,
                    tint = secondaryText.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun SourceServerDiagnosticRow(
    server: AndroidServerProfile,
    diagnostic: ServerDiagnosticState,
    src: SourcesStrings,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onOpenServer: () -> Unit,
    onCheckHealth: () -> Unit,
    onRunSpeedTest: () -> Unit,
    onRescan: () -> Unit,
) {
    val kindTag = when (server.kind) {
        AndroidServerKind.JELLYFIN -> src.protocolJellyfin
        AndroidServerKind.SUBSONIC -> src.protocolSubsonic
        AndroidServerKind.WEB_DAV -> src.protocolWebDav
        AndroidServerKind.SMB -> src.protocolSmb
    }
    val endpointLabel = server.baseUrl.takeIf { it.isNotBlank() }
        ?: server.localMountPath?.takeIf { it.isNotBlank() }
        ?: server.share.orEmpty()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenServer)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(primaryText.copy(alpha = 0.09f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            ) {
                Text(
                    text = kindTag,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = primaryText,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = server.name,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (endpointLabel.isNotBlank()) {
                    Text(
                        text = endpointLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Alive / Reachable + latency badge
            val health = diagnostic.healthReport
            when {
                diagnostic.checkingHealth -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.5.dp,
                            color = secondaryText,
                        )
                        Text(
                            text = src.statusChecking,
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText,
                        )
                    }
                }
                health != null && health.alive -> {
                    val latText = health.latencyMs?.let { " · ${src.latencyMs(it.toLong())}" }.orEmpty()
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(SourcesSwitchGreen.copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = "${src.statusAlive}$latText",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = SourcesSwitchGreen,
                        )
                    }
                }
                health != null && !health.alive || diagnostic.healthError != null -> {
                    val destructiveColor = LocalLunariaColors.current.destructive
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(destructiveColor.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = src.statusOffline,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = destructiveColor,
                        )
                    }
                }
                else -> {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(dividerColor.copy(alpha = 0.45f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = if (server.enabled) src.statusOnline else src.statusOffline,
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText,
                        )
                    }
                }
            }
        }

        // Measured Speed Test summary if present
        val speedReport = diagnostic.speedTestReport
        val speedErr = diagnostic.speedTestError
        if (speedReport != null) {
            val summary = if (speedReport.alive) {
                src.speedTestResult(speedReport.latencyMs.toLong(), speedReport.downloadMbps)
            } else {
                src.statusOffline
            }
            Text(
                text = "$summary — ${speedReport.sampleNote}",
                style = MaterialTheme.typography.bodySmall,
                color = if (speedReport.alive && speedReport.downloadMbps != null) SourcesSwitchGreen else secondaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (!speedErr.isNullOrBlank()) {
            Text(
                text = speedErr,
                style = MaterialTheme.typography.bodySmall,
                color = LocalLunariaColors.current.destructive,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (!diagnostic.healthError.isNullOrBlank()) {
            Text(
                text = diagnostic.healthError,
                style = MaterialTheme.typography.bodySmall,
                color = LocalLunariaColors.current.destructive,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (!diagnostic.rescanError.isNullOrBlank()) {
            Text(
                text = diagnostic.rescanError,
                style = MaterialTheme.typography.bodySmall,
                color = LocalLunariaColors.current.destructive,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (!diagnostic.rescanSummary.isNullOrBlank()) {
            Text(
                text = "${src.rescanLocalMusic}: ${diagnostic.rescanSummary}",
                style = MaterialTheme.typography.bodySmall,
                color = SourcesSwitchGreen,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SourcesPillButton(
                label = if (diagnostic.checkingHealth) src.statusChecking else src.checkHealth,
                containerColor = dividerColor.copy(alpha = 0.45f),
                contentColor = primaryText,
                enabled = !diagnostic.checkingHealth,
                onClick = onCheckHealth,
            )
            SourcesPillButton(
                label = if (diagnostic.runningSpeedTest) src.runningSpeedTest else src.speedTest,
                containerColor = primaryText.copy(alpha = 0.12f),
                contentColor = primaryText,
                enabled = !diagnostic.runningSpeedTest,
                onClick = onRunSpeedTest,
            )
            SourcesPillButton(
                label = if (diagnostic.rescanning) src.rescanningSource else src.rescanLocalMusic,
                containerColor = primaryText.copy(alpha = 0.12f),
                contentColor = primaryText,
                enabled = !diagnostic.rescanning,
                onClick = onRescan,
            )
        }
    }
}

@Composable
private fun SourcesPillButton(
    label: String,
    containerColor: Color,
    contentColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .alpha(if (enabled) 1f else 0.55f)
            .background(containerColor)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun SourcesSectionGroup(
    header: String,
    footer: String? = null,
    cardBg: Color,
    dividerColor: Color,
    secondaryText: Color,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = header.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.6.sp,
            ),
            color = secondaryText,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 7.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SourcesGroupShape)
                .background(cardBg)
                .border(0.5.dp, dividerColor, SourcesGroupShape),
        ) {
            content()
        }
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp),
                color = secondaryText,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 7.dp),
            )
        }
    }
}

@Composable
private fun SourcesSwitchRow(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    checked: Boolean,
    enabled: Boolean,
    primaryText: Color,
    secondaryText: Color,
    onCheckedChange: (Boolean) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) SourcesSwitchGreen else Color(0xFF787880).copy(alpha = 0.36f),
        animationSpec = tween(180),
        label = "sourcesSwitchTrack",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = tween(180),
        label = "sourcesSwitchThumb",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clickable(enabled = enabled) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(!checked)
            }
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = primaryText,
                )
                if (!badge.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(primaryText.copy(alpha = 0.09f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = badge,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = secondaryText,
                        )
                    }
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryText,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .width(50.dp)
                .height(30.dp)
                .clip(CircleShape)
                .background(trackColor),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(0.5.dp, Color(0xFF111114).copy(alpha = 0.08f), CircleShape),
            )
        }
    }
}
