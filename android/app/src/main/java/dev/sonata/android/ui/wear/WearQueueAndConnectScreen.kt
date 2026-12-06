package dev.sonata.android.ui.wear

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ButtonGroup
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.sonata.android.connect.ConnectBeacon
import dev.sonata.android.connect.ConnectUiState
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalWearStrings
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.PlaybackUiState

@Composable
internal fun WearQueueAndConnectScreen(
    playbackState: PlaybackUiState,
    connectState: ConnectUiState,
    authState: AuthUiState,
    onJumpToQueueIndex: (Int) -> Unit,
    onRefreshConnect: () -> Unit,
    onConnectOrPair: (ConnectBeacon, Boolean) -> Unit,
    onDisconnectConnect: () -> Unit,
    onTransferQueue: () -> Unit,
    onAdjustRemoteVolume: (Float) -> Unit,
    onRefreshLibrary: () -> Unit,
    onOpenPhoneSync: () -> Unit,
) {
    val strings = LocalWearStrings.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val activePeer = connectState.activePeer
    val activePeerVol = connectState.remoteState?.volume ?: 0.7f

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = onRefreshLibrary,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.scrollable(
                    state = listState,
                    orientation = Orientation.Vertical,
                    reverseDirection = true,
                    overscrollEffect = rememberOverscrollEffect(),
                ),
            ) {
                Text(text = strings.refreshLibraryAction, maxLines = 1)
            }
        },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(listState),
        ) {
            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(text = strings.queueHeader)
                }
            }

            if (playbackState.queue.isEmpty()) {
                item(key = "wear_q_empty") {
                    Text(
                        text = strings.queueEmptyText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                itemsIndexed(
                    items = playbackState.queue.take(30),
                    key = { index, track -> "wear_q_${index}_${track.id}" },
                ) { index, track ->
                    WearTrackRow(
                        track = track,
                        isActive = index == playbackState.queueIndex,
                        transformationSpec = transformationSpec,
                        onClick = { onJumpToQueueIndex(index) },
                    )
                }
            }

            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(text = strings.connectHeader)
                }
            }

            if (activePeer != null) {
                item(key = "wear_connect_active") {
                    WearActionRow(
                        title = activePeer.deviceName,
                        subtitle = strings.connectActiveBadge,
                        icon = SonataIcons.Wifi,
                        highlighted = true,
                        transformationSpec = transformationSpec,
                        onClick = onDisconnectConnect,
                    )
                }
                item(key = "wear_connect_vol") {
                    val volDownInteraction = remember { MutableInteractionSource() }
                    val volUpInteraction = remember { MutableInteractionSource() }
                    ButtonGroup(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    ) {
                        Button(
                            onClick = { onAdjustRemoteVolume((activePeerVol - 0.1f).coerceIn(0f, 1f)) },
                            modifier = Modifier.animateWidth(volDownInteraction),
                            interactionSource = volDownInteraction,
                            colors = ButtonDefaults.filledTonalButtonColors(),
                        ) {
                            Text(text = strings.connectVolumeDown, maxLines = 1)
                        }
                        Button(
                            onClick = { onAdjustRemoteVolume((activePeerVol + 0.1f).coerceIn(0f, 1f)) },
                            modifier = Modifier.animateWidth(volUpInteraction),
                            interactionSource = volUpInteraction,
                            colors = ButtonDefaults.filledTonalButtonColors(),
                        ) {
                            Text(text = strings.connectVolumeUp, maxLines = 1)
                        }
                    }
                }
                if (playbackState.queue.isNotEmpty()) {
                    item(key = "wear_connect_transfer") {
                        WearActionRow(
                            title = strings.connectTransferAction,
                            icon = SonataIcons.FastForward,
                            transformationSpec = transformationSpec,
                            onClick = onTransferQueue,
                        )
                    }
                }
                item(key = "wear_connect_disconnect") {
                    WearActionRow(
                        title = strings.connectDisconnectAction,
                        icon = SonataIcons.Close,
                        transformationSpec = transformationSpec,
                        onClick = onDisconnectConnect,
                    )
                }
            } else {
                item(key = "wear_connect_local") {
                    Text(
                        text = strings.connectLocalStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item(key = "wear_connect_scan") {
                WearActionRow(
                    title = if (connectState.scanning) {
                        strings.connectScanningText
                    } else {
                        strings.connectRefreshAction
                    },
                    icon = SonataIcons.Wifi,
                    transformationSpec = transformationSpec,
                    onClick = onRefreshConnect,
                )
            }

            if (connectState.pendingPair != null) {
                item(key = "wear_connect_pending") {
                    Text(
                        text = strings.connectWaitingApproval,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (connectState.discoveredDevices.isEmpty() && !connectState.scanning) {
                item(key = "wear_connect_none") {
                    Text(
                        text = strings.connectNoDevicesText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                items(
                    items = connectState.discoveredDevices,
                    key = { peer -> "wear_peer_${peer.deviceId}" },
                ) { peer ->
                    val isPaired = peer.deviceId in connectState.pairedDeviceIds ||
                        peer.deviceId in connectState.trustedDeviceNames
                    WearActionRow(
                        title = peer.deviceName,
                        subtitle = if (isPaired) strings.connectActiveBadge else strings.connectPairAction,
                        icon = if (isPaired) SonataIcons.Check else SonataIcons.Add,
                        highlighted = isPaired,
                        transformationSpec = transformationSpec,
                        onClick = { onConnectOrPair(peer, isPaired) },
                    )
                }
            }

            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(text = strings.accountHeader)
                }
            }

            item(key = "wear_account_status") {
                val accountLabel = if (authState.signedIn) {
                    strings.signedInAs(authState.accountProfile?.name ?: "YouTube Music")
                } else {
                    strings.guestModeHint
                }
                Text(
                    text = accountLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            item(key = "wear_phone_sync") {
                WearActionRow(
                    title = strings.syncFromPhoneAction,
                    icon = SonataIcons.Person,
                    highlighted = !authState.signedIn,
                    transformationSpec = transformationSpec,
                    onClick = onOpenPhoneSync,
                )
            }
        }
    }
}
