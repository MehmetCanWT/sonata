package dev.sonata.android.ui.wear

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.sonata.android.connect.WearSessionSyncClient
import dev.sonata.android.connect.WearSyncClaimResult
import dev.sonata.android.connect.WearSyncError
import dev.sonata.android.connect.WearSyncException
import dev.sonata.android.connect.WearSyncSenderBeacon
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalWearStrings
import kotlinx.coroutines.launch

@Composable
internal fun WearSessionSyncScreen(
    localDeviceId: String,
    localDeviceName: String,
    onSessionClaimed: (WearSyncClaimResult) -> Unit,
    onClose: () -> Unit,
) {
    val strings = LocalWearStrings.current
    val scope = rememberCoroutineScope()
    val client = remember { WearSessionSyncClient() }

    var scanning by remember { mutableStateOf(true) }
    var senders by remember { mutableStateOf<List<WearSyncSenderBeacon>>(emptyList()) }
    var selectedSender by remember { mutableStateOf<WearSyncSenderBeacon?>(null) }
    var manualAddress by remember { mutableStateOf("") }
    var pinDigits by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var completed by remember { mutableStateOf(false) }

    fun startScan() {
        scanning = true
        errorMessage = null
        scope.launch {
            val found = client.discoverSenders(timeoutMs = 3_500L)
            senders = found
            scanning = false
            if (found.size == 1 && selectedSender == null) {
                selectedSender = found.first()
            }
        }
    }

    fun connectManual() {
        val clean = manualAddress.trim()
        val colonIdx = clean.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx == clean.lastIndex) {
            errorMessage = strings.syncUnreachableError
            return
        }
        val host = clean.substring(0, colonIdx).trim()
        val port = clean.substring(colonIdx + 1).trim().toIntOrNull()
        if (host.isEmpty() || port == null) {
            errorMessage = strings.syncUnreachableError
            return
        }
        scanning = true
        errorMessage = null
        scope.launch {
            client.fetchSenderInfo(host, port)
                .onSuccess { beacon ->
                    selectedSender = beacon
                    scanning = false
                }
                .onFailure {
                    scanning = false
                    errorMessage = strings.syncUnreachableError
                }
        }
    }

    fun submitPin(beacon: WearSyncSenderBeacon, pin: String) {
        if (submitting || pin.length != 6) return
        submitting = true
        errorMessage = null
        scope.launch {
            client.claimSession(
                beacon = beacon,
                pin = pin,
                localDeviceId = localDeviceId,
                localDeviceName = localDeviceName,
            )
                .onSuccess { claimResult ->
                    submitting = false
                    completed = true
                    onSessionClaimed(claimResult)
                }
                .onFailure { err ->
                    submitting = false
                    pinDigits = ""
                    val syncErr = (err as? WearSyncException)?.error
                    errorMessage = when (syncErr) {
                        WearSyncError.INVALID_PIN -> strings.syncInvalidPinError
                        WearSyncError.LOCKED_OUT -> strings.syncLockedOutStatus
                        else -> strings.syncUnreachableError
                    }
                }
        }
    }

    LaunchedEffect(Unit) {
        startScan()
    }

    if (completed) {
        ScreenScaffold { _ ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.Check,
                    contentDescription = null,
                    tint = WearConnectedGreen,
                    modifier = Modifier.size(34.dp),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = strings.syncCompletedStatus,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                        .clickable(onClick = onClose)
                        .padding(horizontal = 18.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = strings.syncCloseAction,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
        return
    }

    val activeSender = selectedSender
    if (activeSender != null) {
        ScreenScaffold { _ ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(horizontal = 24.dp)
                    .padding(top = 24.dp, bottom = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = if (submitting) strings.syncSubmitting else activeSender.deviceName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                val pinDisplay = buildString {
                    for (i in 0 until 6) {
                        if (i == 3) append(' ')
                        append(pinDigits.getOrNull(i) ?: '•')
                    }
                }
                Text(
                    text = pinDisplay,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(5.dp))

                val rows = listOf(
                    listOf("1", "2", "3"),
                    listOf("4", "5", "6"),
                    listOf("7", "8", "9"),
                    listOf("⌫", "0", "✓"),
                )
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    for (row in rows) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            for (key in row) {
                                val isConfirm = key == "✓"
                                val enabled = !submitting && (!isConfirm || pinDigits.length == 6)
                                Box(
                                    modifier = Modifier
                                        .size(width = 40.dp, height = 27.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                isConfirm && pinDigits.length == 6 -> MaterialTheme.colorScheme.primary
                                                else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                            },
                                        )
                                        .clickable(enabled = enabled) {
                                            when (key) {
                                                "⌫" -> if (pinDigits.isNotEmpty()) {
                                                    pinDigits = pinDigits.dropLast(1)
                                                }
                                                "✓" -> submitPin(activeSender, pinDigits)
                                                else -> if (pinDigits.length < 6) {
                                                    val next = pinDigits + key
                                                    pinDigits = next
                                                    if (next.length == 6) {
                                                        submitPin(activeSender, next)
                                                    }
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = key,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (isConfirm && pinDigits.length == 6) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        return
    }

    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(scrollState = listState) { contentPadding ->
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
                    Text(text = strings.syncFromPhoneTitle, textAlign = TextAlign.Center)
                }
            }

            if (scanning) {
                item(key = "wear_sync_scanning") {
                    Text(
                        text = strings.syncScanningPhone,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else if (senders.isEmpty()) {
                item(key = "wear_sync_none") {
                    Text(
                        text = strings.syncNoPhoneFound,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                items(
                    items = senders,
                    key = { s -> "wear_sender_${s.hostAddress}_${s.port}" },
                ) { sender ->
                    WearActionRow(
                        title = sender.deviceName,
                        subtitle = "${sender.hostAddress}:${sender.port}",
                        icon = SonataIcons.Wifi,
                        highlighted = true,
                        transformationSpec = transformationSpec,
                        onClick = {
                            errorMessage = null
                            pinDigits = ""
                            selectedSender = sender
                        },
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                item(key = "wear_sync_err") {
                    Text(
                        text = errorMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item(key = "wear_sync_rescan") {
                WearActionRow(
                    title = strings.syncScanAgainAction,
                    icon = SonataIcons.Wifi,
                    transformationSpec = transformationSpec,
                    onClick = { startScan() },
                )
            }

            item(key = "wear_sync_manual_input") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding)
                        .clip(RoundedCornerShape(22.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(22.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (manualAddress.isEmpty()) {
                            Text(
                                text = strings.syncManualAddressHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = manualAddress,
                            onValueChange = { manualAddress = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { connectManual() }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (manualAddress.contains(':')) {
                item(key = "wear_sync_manual_go") {
                    WearActionRow(
                        title = strings.syncConnectManualAction,
                        icon = SonataIcons.Check,
                        transformationSpec = transformationSpec,
                        onClick = { connectManual() },
                    )
                }
            }
        }
    }
}
