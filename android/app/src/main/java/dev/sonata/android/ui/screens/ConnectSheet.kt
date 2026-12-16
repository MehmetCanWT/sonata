/*
 * Sonata Connect Devices, Interactive Approval Pairing, Legacy PIN Fallback,
 * Remote Playback Control & Queue Handoff Sheet.
 */
package dev.sonata.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.connect.ConnectAudioPipeline
import dev.sonata.android.connect.ConnectAudioSettings
import dev.sonata.android.connect.ConnectBeacon
import dev.sonata.android.connect.ConnectCommand
import dev.sonata.android.connect.ConnectUiState
import dev.sonata.android.connect.SonataConnectCrypto
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.ui.CircleGlyph
import dev.sonata.android.ui.PAGE_GUTTER
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.contrastingForegroundFor
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.connectErrorMessage
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.sonataThemeAccent
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataGlassCard
import java.util.Locale
import kotlin.math.roundToLong

private val ConnectActiveGreen = Color(0xFF34C759)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectSheet(
    connectState: ConnectUiState,
    hasLocalQueue: Boolean,
    appLanguage: AppLanguage,
    onToggleEnabled: (Boolean) -> Unit,
    onDeviceNameChange: (String) -> Unit,
    onRefreshDiscovery: () -> Unit,
    onRequestPairApproval: (ConnectBeacon) -> Unit,
    onCancelPairing: () -> Unit,
    onPairDevice: (ConnectBeacon, String) -> Unit,
    onConnectPaired: (ConnectBeacon) -> Unit,
    onDisconnect: () -> Unit,
    onForgetDevice: (String) -> Unit,
    onSendCommand: (ConnectCommand) -> Unit,
    onTransferQueue: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val accent = sonataThemeAccent()
    val strings = LocalSonataStrings.current
    val eco = remember(appLanguage) { ecosystemStrings(appLanguage) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pinPairingTarget by remember { mutableStateOf<ConnectBeacon?>(null) }
    var pinInput by remember { mutableStateOf("") }
    var deviceNameDraft by remember(connectState.deviceName) { mutableStateOf(connectState.deviceName) }

    LaunchedEffect(connectState.activePeer?.deviceId, connectState.pairedDeviceIds) {
        val targetId = pinPairingTarget?.deviceId
        if (targetId != null &&
            (connectState.activePeer?.deviceId == targetId || targetId in connectState.pairedDeviceIds)
        ) {
            pinPairingTarget = null
            pinInput = ""
        }
    }

    // Interactive approval polling dialog (default pairing flow)
    connectState.pendingPair?.let { pending ->
        AlertDialog(
            onDismissRequest = onCancelPairing,
            containerColor = tokens.eclipseSurface,
            titleContentColor = tokens.onSurfacePrimary,
            textContentColor = tokens.onSurfaceSecondary,
            title = { Text(eco.connectWaitingApprovalTitle) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    CircularProgressIndicator(
                        color = accent,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(30.dp),
                    )
                    Text(
                        text = eco.connectWaitingApprovalBody(pending.beacon.deviceName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.onSurfacePrimary,
                    )
                    TextButton(
                        onClick = {
                            val target = pending.beacon
                            onCancelPairing()
                            pinInput = ""
                            pinPairingTarget = target
                        },
                    ) {
                        Text(
                            text = eco.connectUsePinFallback,
                            style = MaterialTheme.typography.labelMedium,
                            color = accent,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onCancelPairing) {
                    Text(strings.cancel, color = tokens.onSurfaceSecondary)
                }
            },
        )
    }

    // Optional legacy 6-digit PIN fallback dialog
    val pinTarget = pinPairingTarget
    if (pinTarget != null && connectState.pendingPair == null) {
        AlertDialog(
            onDismissRequest = {
                if (!connectState.pairingInProgress) {
                    pinPairingTarget = null
                    pinInput = ""
                }
            },
            containerColor = tokens.eclipseSurface,
            titleContentColor = tokens.onSurfacePrimary,
            textContentColor = tokens.onSurfaceSecondary,
            title = { Text(eco.connectPairPinTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "${pinTarget.deviceName} · ${eco.connectPairPinHint}",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onSurfaceSecondary,
                    )
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { raw ->
                            pinInput = raw.filter { it.isDigit() }.take(6)
                        },
                        enabled = !connectState.pairingInProgress,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        placeholder = { Text("000000") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    connectState.pairingError?.let { err ->
                        Text(
                            text = eco.connectErrorMessage(err),
                            style = MaterialTheme.typography.labelSmall,
                            color = tokens.destructive,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = SonataConnectCrypto.isValidPin(pinInput) && !connectState.pairingInProgress,
                    onClick = { onPairDevice(pinTarget, pinInput) },
                ) {
                    Text(eco.connectPairButton, color = accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !connectState.pairingInProgress,
                    onClick = {
                        pinPairingTarget = null
                        pinInput = ""
                    },
                ) {
                    Text(strings.cancel, color = tokens.onSurfaceSecondary)
                }
            },
        )
    }

    val discoveredIds = remember(connectState.discoveredDevices) {
        connectState.discoveredDevices.mapTo(HashSet()) { it.deviceId }
    }
    val offlineTrustedDevices = remember(
        connectState.pairedDeviceIds,
        connectState.trustedDeviceNames,
        discoveredIds,
    ) {
        connectState.pairedDeviceIds
            .filter { it !in discoveredIds }
            .map { id -> id to (connectState.trustedDeviceNames[id]?.takeIf { it.isNotBlank() } ?: id) }
            .sortedBy { it.second.lowercase() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.eclipseSurface,
        contentColor = tokens.onSurfacePrimary,
        dragHandle = null,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = PAGE_GUTTER),
            contentPadding = PaddingValues(top = 18.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "connect_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = eco.connectDevicesTitle,
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                            color = tokens.onSurfacePrimary,
                        )
                        Text(
                            text = eco.connectSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onSurfaceSecondary,
                        )
                    }
                    CircleGlyph(
                        icon = SonataIcons.Close,
                        contentDescription = strings.close,
                        onClick = onDismiss,
                    )
                }
            }

            // "This Phone" local playback selector
            item(key = "connect_this_phone") {
                val isLocalActive = connectState.activePeer == null
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            if (isLocalActive) ConnectActiveGreen.copy(alpha = 0.12f) else tokens.eclipseCard,
                        )
                        .border(
                            width = if (isLocalActive) 1.dp else 0.75.dp,
                            color = if (isLocalActive) ConnectActiveGreen.copy(alpha = 0.55f) else tokens.cardStroke,
                            shape = RoundedCornerShape(14.dp),
                        )
                        .clickable(enabled = !isLocalActive, onClick = onDisconnect)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = SonataIcons.MusicNote,
                        contentDescription = null,
                        tint = if (isLocalActive) ConnectActiveGreen else tokens.onSurfaceSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = eco.connectThisPhone,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = tokens.onSurfacePrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = eco.connectThisPhoneSubtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = tokens.onSurfaceSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isLocalActive) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(ConnectActiveGreen.copy(alpha = 0.18f))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = eco.connectActiveBadge,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = ConnectActiveGreen,
                            )
                        }
                    }
                }
            }

            if (pinTarget == null && connectState.pendingPair == null && connectState.pairingError != null) {
                item(key = "connect_pairing_error") {
                    SonataGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(tokens.cardCornerRadius),
                    ) {
                        Text(
                            text = eco.connectErrorMessage(connectState.pairingError),
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.destructive,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
            }

            val activePeer = connectState.activePeer
            if (activePeer != null) {
                item(key = "connect_active_peer") {
                    SonataGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(tokens.cardCornerRadius),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = eco.connectPlayingOn(activePeer.deviceName),
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = tokens.onSurfacePrimary,
                                    )
                                    Text(
                                        text = "${activePeer.platform} · ${activePeer.hostAddress}:${activePeer.httpPort}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tokens.onSurfaceSecondary,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(ConnectActiveGreen.copy(alpha = 0.18f))
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = eco.connectActiveBadge,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = ConnectActiveGreen,
                                    )
                                }
                            }

                            val remote = connectState.remoteState
                            if (remote != null) {
                                val track = remote.activeTrack
                                Text(
                                    text = track?.let { "${it.title} — ${it.artist}" } ?: strings.noTrackPlaying,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                    color = tokens.onSurfacePrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )

                                val durationMs = remote.durationMs.coerceAtLeast(1L)
                                var seekFraction by remember(remote.positionMs, durationMs) {
                                    mutableFloatStateOf(
                                        (remote.positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                                    )
                                }
                                Slider(
                                    value = seekFraction,
                                    onValueChange = { seekFraction = it },
                                    onValueChangeFinished = {
                                        onSendCommand(
                                            ConnectCommand.SeekAbsolute((seekFraction * durationMs).roundToLong()),
                                        )
                                    },
                                    colors = SliderDefaults.colors(
                                        thumbColor = accent,
                                        activeTrackColor = accent,
                                    ),
                                )

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircleGlyph(
                                        icon = SonataIcons.ChevronLeft,
                                        contentDescription = strings.previous,
                                        onClick = { onSendCommand(ConnectCommand.Prev) },
                                    )
                                    CircleGlyph(
                                        icon = if (remote.isPlaying) SonataIcons.Pause else SonataIcons.Play,
                                        contentDescription = if (remote.isPlaying) strings.pause else strings.play,
                                        onClick = {
                                            onSendCommand(
                                                if (remote.isPlaying) ConnectCommand.Pause else ConnectCommand.Play,
                                            )
                                        },
                                    )
                                    CircleGlyph(
                                        icon = SonataIcons.FastForward,
                                        contentDescription = strings.next,
                                        onClick = { onSendCommand(ConnectCommand.Next) },
                                    )
                                }

                                var volumeDraft by remember(remote.volume) {
                                    mutableFloatStateOf(remote.volume.coerceIn(0f, 1f))
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = eco.connectRemoteVolume,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = tokens.onSurfaceSecondary,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(
                                            imageVector = SonataIcons.GraphicEq,
                                            contentDescription = eco.connectRemoteVolume,
                                            tint = tokens.onSurfaceSecondary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Slider(
                                            value = volumeDraft,
                                            onValueChange = { volumeDraft = it },
                                            onValueChangeFinished = {
                                                onSendCommand(ConnectCommand.SetVolume(volumeDraft))
                                            },
                                            modifier = Modifier.weight(1f),
                                            colors = SliderDefaults.colors(
                                                thumbColor = accent,
                                                activeTrackColor = accent,
                                            ),
                                        )
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (hasLocalQueue) {
                                    Button(
                                        onClick = onTransferQueue,
                                        enabled = !connectState.transferInProgress,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = accent,
                                            contentColor = contrastingForegroundFor(accent),
                                        ),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            text = eco.connectTransferPlayback,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Button(
                                    onClick = onDisconnect,
                                    colors = ButtonDefaults.buttonColors(containerColor = tokens.eclipseCard),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(eco.connectDisconnect, color = tokens.onSurfacePrimary)
                                }
                            }
                        }
                    }
                }

                val remoteState = connectState.remoteState
                val remotePipeline = remoteState?.audioPipeline
                if (remotePipeline != null) {
                    item(key = "connect_remote_audio_pipeline") {
                        RemoteAudioPipelineCard(
                            pipeline = remotePipeline,
                            strings = strings,
                            accent = accent,
                        )
                    }
                }

                val remoteAudioSettings = remoteState?.audioSettings
                if (remoteAudioSettings != null) {
                    item(key = "connect_remote_audio_controls") {
                        RemoteAudioControlsCard(
                            settings = remoteAudioSettings,
                            strings = strings,
                            accent = accent,
                            onSendCommand = onSendCommand,
                        )
                    }
                }
            }

            item(key = "connect_devices_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = eco.connectDiscoverTitle,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = tokens.onSurfacePrimary,
                    )
                    if (connectState.enabled) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .clip(CircleShape)
                                .clickable(onClick = onRefreshDiscovery)
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            if (connectState.scanning) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = accent,
                                )
                            }
                            Text(
                                text = strings.refresh,
                                style = MaterialTheme.typography.labelMedium,
                                color = accent,
                            )
                        }
                    }
                }
            }

            if (connectState.discoveredDevices.isEmpty()) {
                item(key = "connect_empty_devices") {
                    SonataGlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(tokens.cardCornerRadius),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = SonataIcons.Wifi,
                                contentDescription = null,
                                tint = tokens.onSurfaceSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = if (connectState.enabled && connectState.scanning) {
                                    eco.connectScanning
                                } else {
                                    eco.connectNoDevices
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.onSurfaceSecondary,
                            )
                        }
                    }
                }
            } else {
                items(connectState.discoveredDevices, key = { it.deviceId }) { beacon ->
                    val isPaired = beacon.deviceId in connectState.pairedDeviceIds
                    val isActive = connectState.activePeer?.deviceId == beacon.deviceId
                    val actionClick = {
                        when {
                            isActive -> onDisconnect()
                            isPaired -> onConnectPaired(beacon)
                            else -> onRequestPairApproval(beacon)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (isActive) ConnectActiveGreen.copy(alpha = 0.12f) else tokens.eclipseCard,
                            )
                            .border(
                                width = if (isActive) 1.dp else 0.75.dp,
                                color = if (isActive) ConnectActiveGreen.copy(alpha = 0.55f) else tokens.cardStroke,
                                shape = RoundedCornerShape(14.dp),
                            )
                            .clickable(onClick = actionClick)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = SonataIcons.Wifi,
                            contentDescription = null,
                            tint = if (isActive) ConnectActiveGreen else accent,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = beacon.deviceName,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (isPaired && !isActive) {
                                    "${beacon.platform} · ${eco.connectSelectDeviceHint}"
                                } else {
                                    "${beacon.platform} · ${beacon.hostAddress}:${beacon.httpPort}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.onSurfaceSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isPaired) {
                            TextButton(onClick = { onForgetDevice(beacon.deviceId) }) {
                                Text(strings.remove, color = tokens.onSurfaceSecondary)
                            }
                        }
                        val badgeTint = when {
                            isActive -> ConnectActiveGreen
                            isPaired -> ConnectActiveGreen
                            else -> accent
                        }
                        val badgeText = when {
                            isActive -> eco.connectActiveBadge
                            isPaired -> eco.connectTrustedBadge
                            else -> eco.connectPairButton
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(badgeTint.copy(alpha = 0.16f))
                                .clickable(onClick = actionClick)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = badgeTint,
                            )
                        }
                    }
                }
            }

            if (offlineTrustedDevices.isNotEmpty()) {
                item(key = "connect_trusted_offline_header") {
                    Text(
                        text = eco.connectTrustedDevicesTitle,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.onSurfaceSecondary,
                    )
                }
                items(offlineTrustedDevices, key = { "trusted_${it.first}" }) { (deviceId, deviceName) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(tokens.eclipseCard.copy(alpha = 0.72f))
                            .border(0.75.dp, tokens.cardStroke, RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = SonataIcons.Wifi,
                            contentDescription = null,
                            tint = tokens.onSurfaceSecondary.copy(alpha = 0.6f),
                            modifier = Modifier.size(18.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = deviceName,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = tokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${eco.connectTrustedBadge} · ${eco.connectOfflineLabel}",
                                style = MaterialTheme.typography.labelSmall,
                                color = tokens.onSurfaceSecondary,
                            )
                        }
                        TextButton(onClick = { onForgetDevice(deviceId) }) {
                            Text(strings.remove, color = tokens.onSurfaceSecondary)
                        }
                    }
                }
            }

            item(key = "connect_controls_card") {
                Spacer(Modifier.height(2.dp))
                SonataGlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(tokens.cardCornerRadius),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = eco.connectEnableTitle,
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.onSurfacePrimary,
                            )
                            Switch(
                                checked = connectState.enabled,
                                onCheckedChange = onToggleEnabled,
                                colors = SwitchDefaults.colors(checkedTrackColor = ConnectActiveGreen),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = deviceNameDraft,
                                onValueChange = { deviceNameDraft = it },
                                label = { Text(eco.connectDeviceNameLabel) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { onDeviceNameChange(deviceNameDraft) },
                            ) {
                                Text(strings.save, color = accent, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class RemoteEqPresetSpec(
    val wireName: String,
    val bandsDb: List<Float>,
    val labelSelector: (SonataStrings) -> String,
)

private val REMOTE_BUILTIN_EQ_PRESETS = listOf(
    RemoteEqPresetSpec("Flat", listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)) { it.eqPresetFlat },
    RemoteEqPresetSpec("Harman", listOf(3.5f, 4.0f, 2.0f, 0f, -0.5f, 0f, 1.5f, 2.5f, 1.5f, 0.5f)) { it.eqPresetHarman },
    RemoteEqPresetSpec("Bass Boost", listOf(5.0f, 4.5f, 3.0f, 1.5f, 0f, 0f, 0.5f, 0.5f, 1.0f, 1.0f)) { it.eqPresetBassBoost },
    RemoteEqPresetSpec("Deep Sub", listOf(7.5f, 6.0f, 2.5f, 0f, -0.5f, 0f, 0.5f, 1.0f, 0.5f, 0f)) { it.eqPresetDeepSub },
    RemoteEqPresetSpec("Vocal", listOf(-2.0f, -1.5f, -0.5f, 0.5f, 2.0f, 3.5f, 4.0f, 3.0f, 1.0f, 0.5f)) { it.eqPresetVocal },
    RemoteEqPresetSpec("Acoustic", listOf(2.0f, 2.0f, 1.5f, 1.0f, 1.0f, 1.5f, 2.0f, 2.0f, 2.5f, 2.0f)) { it.eqPresetAcoustic },
    RemoteEqPresetSpec("Electronic", listOf(4.5f, 4.0f, 2.0f, 0.5f, -0.5f, -0.5f, 1.0f, 2.5f, 3.5f, 3.5f)) { it.eqPresetElectronic },
    RemoteEqPresetSpec("Rock", listOf(4.0f, 3.5f, 2.0f, 0.5f, -1.0f, 0f, 1.5f, 3.0f, 3.5f, 3.0f)) { it.eqPresetRock },
    RemoteEqPresetSpec("Classical", listOf(1.5f, 1.5f, 0.5f, 0f, 0f, 0.5f, 1.0f, 2.0f, 2.5f, 3.0f)) { it.eqPresetClassical },
    RemoteEqPresetSpec("Late Night", listOf(3.0f, 2.5f, 1.5f, 0.5f, 0f, 0f, -0.5f, -1.5f, -2.5f, -3.0f)) { it.eqPresetLateNight },
    RemoteEqPresetSpec("Treble Sparkle", listOf(0f, 0f, 0f, 0f, 0f, 0.5f, 1.5f, 3.0f, 4.5f, 5.0f)) { it.eqPresetTrebleSparkle },
    RemoteEqPresetSpec("Podcast", listOf(-4.0f, -3.0f, -1.0f, 0.5f, 2.5f, 4.0f, 4.0f, 2.5f, 1.0f, -1.0f)) { it.eqPresetPodcast },
)

private val REMOTE_NORMALIZATION_MODES: List<Pair<String, (SonataStrings) -> String>> = listOf(
    "off" to { it.pipelineNormOff },
    "replaygain_track" to { it.pipelineNormReplayGainTrack },
    "replaygain_album" to { it.pipelineNormReplayGainAlbum },
    "dynamic" to { it.pipelineNormDynamic },
)

@Composable
private fun RemoteAudioPipelineCard(
    pipeline: ConnectAudioPipeline,
    strings: SonataStrings,
    accent: Color,
) {
    val tokens = LocalLunariaColors.current
    val deliveryLabel = when (pipeline.delivery.lowercase(Locale.ROOT)) {
        "offline" -> strings.offlineLabel
        "cached" -> strings.cachedLabel
        "stream" -> strings.liveStream
        "idle" -> strings.pipelineSourceIdle
        else -> if (pipeline.sourceLabel.isBlank()) strings.pipelineSourceIdle else strings.liveStream
    }
    val sourceText = pipeline.sourceLabel.ifBlank { strings.pipelineSourceIdle }
    val codecText = pipeline.codec.ifBlank { strings.connectRemoteUnknownValue }
    val bitrateText = when {
        pipeline.bitrateKbps != null && pipeline.bitrateKbps > 0 -> "${pipeline.bitrateKbps} kbps"
        pipeline.codec.isNotBlank() -> "VBR"
        else -> "-"
    }
    val inputFormat = formatRemoteAudioFormat(
        sampleRateHz = pipeline.inputSampleRateHz,
        bitDepth = pipeline.inputBitDepth,
        channels = pipeline.inputChannels,
        strings = strings,
    )
    val outputFormat = formatRemoteAudioFormat(
        sampleRateHz = pipeline.outputSampleRateHz,
        bitDepth = pipeline.outputBitDepth,
        channels = pipeline.outputChannels,
        strings = strings,
    )
    val rateBadge = if (pipeline.resampled) {
        strings.connectRemoteRateResampled
    } else {
        strings.connectRemoteRateNative
    }
    val dspValue = if (pipeline.bitTransparentDsp || pipeline.dspStages.isEmpty()) {
        strings.audioPipelineBitTransparent
    } else {
        pipeline.dspStages.joinToString(" · ")
    }
    val dspBadge = if (pipeline.bitTransparentDsp) {
        strings.connectRemoteBitTransparent
    } else {
        strings.pipelineDspActive
    }
    val activeDeviceLabel = pipeline.activeDevice.ifBlank { strings.connectRemoteDeviceAuto }
    val activeAoLabel = pipeline.activeAo.ifBlank { strings.connectRemoteUnknownValue }
    val exclusiveActive = pipeline.audioExclusive && pipeline.exclusiveSupported
    val exclusiveBadge = if (exclusiveActive) {
        strings.connectRemoteExclusiveActive
    } else {
        strings.connectRemoteExclusiveShared
    }

    SonataGlassCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(tokens.cardCornerRadius),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = strings.connectRemoteAudioPipeline,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = tokens.onSurfacePrimary,
                )
                ConnectMonoBadge(
                    label = dspBadge,
                    highlighted = !pipeline.bitTransparentDsp,
                    accent = accent,
                )
            }

            HorizontalDivider(color = tokens.cardStroke, thickness = 0.75.dp)

            PipelineTelemetryRow(
                label = strings.audioPipelineSource,
                value = sourceText,
                badgeLabel = deliveryLabel,
                badgeHighlighted = false,
                accent = accent,
            )

            PipelineTelemetryRow(
                label = strings.audioPipelineCodec,
                value = "$codecText · $bitrateText",
                badgeLabel = null,
                badgeHighlighted = false,
                accent = accent,
            )

            PipelineTelemetryRow(
                label = strings.audioPipelineSampleRate,
                value = "$inputFormat → $outputFormat",
                badgeLabel = rateBadge,
                badgeHighlighted = pipeline.resampled,
                accent = accent,
            )

            PipelineTelemetryRow(
                label = strings.connectRemoteDspLabel,
                value = dspValue,
                badgeLabel = null,
                badgeHighlighted = false,
                accent = accent,
            )

            PipelineTelemetryRow(
                label = strings.connectRemoteOutputDevice,
                value = "$activeDeviceLabel · $activeAoLabel",
                badgeLabel = exclusiveBadge,
                badgeHighlighted = exclusiveActive,
                accent = accent,
            )

            if (pipeline.audioExclusive && !pipeline.exclusiveSupported) {
                Text(
                    text = strings.connectRemoteExclusiveUnsupported,
                    style = MaterialTheme.typography.labelSmall,
                    color = tokens.onSurfaceSecondary,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteAudioControlsCard(
    settings: ConnectAudioSettings,
    strings: SonataStrings,
    accent: Color,
    onSendCommand: (ConnectCommand) -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val normalizedNormMode = settings.normalizationMode.trim().lowercase(Locale.ROOT).ifEmpty { "off" }
    val normalizedDevice = settings.audioDevice.trim().ifEmpty { "auto" }
    val customPresets = remember(settings.customEqPresets) {
        settings.customEqPresets.distinct()
    }
    val outputDevices = remember(settings.audioDevices) {
        settings.audioDevices.filterNot { it.name.equals("auto", ignoreCase = true) }
    }

    SonataGlassCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(tokens.cardCornerRadius),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = strings.connectRemoteAudioControls,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = tokens.onSurfacePrimary,
            )

            HorizontalDivider(color = tokens.cardStroke, thickness = 0.75.dp)

            // Equalizer toggle & presets
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = strings.pipelineEqualizer,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.onSurfacePrimary,
                )
                Switch(
                    checked = settings.eqEnabled,
                    onCheckedChange = { enabled ->
                        onSendCommand(
                            ConnectCommand.SetEqualizer(
                                enabled = enabled,
                                preset = settings.eqPreset.takeIf { it.isNotBlank() },
                                bandsDb = settings.eqBandsDb.takeIf { it.size == 5 || it.size == 10 },
                            ),
                        )
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = ConnectActiveGreen),
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                REMOTE_BUILTIN_EQ_PRESETS.forEach { preset ->
                    val selected = settings.eqEnabled &&
                        settings.eqPreset.equals(preset.wireName, ignoreCase = true)
                    ConnectMonoChip(
                        label = preset.labelSelector(strings),
                        selected = selected,
                        accent = accent,
                        onClick = {
                            onSendCommand(
                                ConnectCommand.SetEqualizer(
                                    enabled = true,
                                    preset = preset.wireName,
                                    bandsDb = preset.bandsDb,
                                ),
                            )
                        },
                    )
                }
                customPresets.forEach { customName ->
                    val selected = settings.eqEnabled &&
                        settings.eqPreset.equals(customName, ignoreCase = true)
                    ConnectMonoChip(
                        label = customName,
                        selected = selected,
                        accent = accent,
                        onClick = {
                            onSendCommand(
                                ConnectCommand.SetEqualizer(
                                    enabled = true,
                                    preset = customName,
                                    bandsDb = null,
                                ),
                            )
                        },
                    )
                }
            }

            HorizontalDivider(color = tokens.cardStroke, thickness = 0.75.dp)

            // Loudness Normalization (4 modes)
            Text(
                text = strings.pipelineLoudnessNorm,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.onSurfacePrimary,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                REMOTE_NORMALIZATION_MODES.forEach { (wireMode, labelSelector) ->
                    val selected = normalizedNormMode == wireMode
                    ConnectMonoChip(
                        label = labelSelector(strings),
                        selected = selected,
                        accent = accent,
                        onClick = { onSendCommand(ConnectCommand.SetNormalization(wireMode)) },
                    )
                }
            }

            HorizontalDivider(color = tokens.cardStroke, thickness = 0.75.dp)

            // Output Device selector
            Text(
                text = strings.connectRemoteOutputDevice,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.onSurfacePrimary,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ConnectMonoChip(
                    label = strings.connectRemoteDeviceAuto,
                    selected = normalizedDevice.equals("auto", ignoreCase = true),
                    accent = accent,
                    onClick = { onSendCommand(ConnectCommand.SetAudioDevice("auto")) },
                )
                outputDevices.forEach { device ->
                    val selected = normalizedDevice.equals(device.name, ignoreCase = true)
                    ConnectMonoChip(
                        label = device.description.ifBlank { device.name },
                        selected = selected,
                        accent = accent,
                        onClick = { onSendCommand(ConnectCommand.SetAudioDevice(device.name)) },
                    )
                }
            }

            // Exclusive Mode toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = strings.connectRemoteExclusiveMode,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.onSurfacePrimary,
                    )
                    Text(
                        text = strings.connectRemoteExclusiveModeDesc,
                        style = MaterialTheme.typography.labelSmall,
                        color = tokens.onSurfaceSecondary,
                    )
                }
                Switch(
                    checked = settings.audioExclusive,
                    onCheckedChange = { enabled ->
                        onSendCommand(ConnectCommand.SetAudioExclusive(enabled))
                    },
                    colors = SwitchDefaults.colors(checkedTrackColor = ConnectActiveGreen),
                )
            }
        }
    }
}

@Composable
private fun PipelineTelemetryRow(
    label: String,
    value: String,
    badgeLabel: String?,
    badgeHighlighted: Boolean,
    accent: Color,
) {
    val tokens = LocalLunariaColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label.uppercase(Locale.ROOT),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = tokens.onSurfaceSecondary,
                letterSpacing = 0.6.sp,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = tokens.onSurfacePrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (badgeLabel != null) {
            ConnectMonoBadge(
                label = badgeLabel,
                highlighted = badgeHighlighted,
                accent = accent,
            )
        }
    }
}

@Composable
private fun ConnectMonoBadge(
    label: String,
    highlighted: Boolean,
    accent: Color,
) {
    val tokens = LocalLunariaColors.current
    val bg = if (highlighted) {
        accent.copy(alpha = 0.16f)
    } else {
        tokens.onSurfacePrimary.copy(alpha = 0.08f)
    }
    val fg = if (highlighted) accent else tokens.onSurfaceSecondary
    val stroke = if (highlighted) accent.copy(alpha = 0.45f) else tokens.cardStroke
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .border(0.75.dp, stroke, CircleShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ConnectMonoChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val tokens = LocalLunariaColors.current
    val bg = if (selected) {
        accent.copy(alpha = 0.20f)
    } else {
        tokens.eclipseCard
    }
    val borderColor = if (selected) {
        accent.copy(alpha = 0.72f)
    } else {
        tokens.cardStroke
    }
    val fg = if (selected) accent else tokens.onSurfacePrimary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(if (selected) 1.dp else 0.75.dp, borderColor, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatRemoteAudioFormat(
    sampleRateHz: Int?,
    bitDepth: Int?,
    channels: Int?,
    strings: SonataStrings,
): String {
    val parts = buildList {
        if (sampleRateHz != null && sampleRateHz > 0) {
            val khz = if (sampleRateHz % 1000 == 0) {
                "${sampleRateHz / 1000} kHz"
            } else {
                String.format(Locale.US, "%.1f kHz", sampleRateHz / 1000.0)
            }
            add(khz)
        }
        if (bitDepth != null && bitDepth > 0) {
            add("$bitDepth-bit")
        }
        if (channels != null && channels > 0) {
            add(
                when (channels) {
                    1 -> strings.connectRemoteChannelsMono
                    2 -> strings.connectRemoteChannelsStereo
                    else -> strings.connectRemoteChannelsMulti(channels)
                },
            )
        }
    }
    return if (parts.isEmpty()) strings.connectRemoteUnknownValue else parts.joinToString(" · ")
}
