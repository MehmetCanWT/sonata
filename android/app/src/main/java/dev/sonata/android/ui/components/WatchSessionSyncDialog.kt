package dev.sonata.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sonata.android.connect.WearSessionSyncServer
import dev.sonata.android.connect.WearSyncError
import dev.sonata.android.connect.WearSyncServerStatus
import dev.sonata.android.connect.readLocalYtmSessionCookie
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.resolveWearStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.wear.formatWearDurationMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phone-side modal presenting a one-time 6-digit PIN and ephemeral LAN endpoint to transfer the
 * user's persisted YouTube Music session cookie to a Wear OS watch over AES-256-GCM.
 */
@Composable
fun WatchSessionSyncDialog(
    appLanguage: AppLanguage,
    hostDeviceId: String = "",
    hostDeviceName: String = "",
    prepareConnectHostPort: () -> Int = { 0 },
    onPeerPaired: (peerDeviceId: String, peerDeviceName: String, sharedSecret: String) -> Unit = { _, _, _ -> },
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = LocalLunariaColors.current
    val strings = remember(appLanguage) { resolveWearStrings(appLanguage) }
    val scope = rememberCoroutineScope()
    val server = remember(scope) { WearSessionSyncServer(scope = scope) }
    val serverState by server.state.collectAsStateWithLifecycle()
    var sessionSeed by remember { mutableIntStateOf(0) }

    LaunchedEffect(sessionSeed) {
        val cookie = withContext(Dispatchers.IO) { readLocalYtmSessionCookie(context) }
        val connectPort = withContext(Dispatchers.IO) { prepareConnectHostPort() }
        val resolvedName = hostDeviceName.trim().ifEmpty {
            android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Sonata Android"
        }
        server.start(
            cookieHeader = cookie.orEmpty(),
            deviceName = resolvedName,
            hostDeviceId = hostDeviceId,
            hostConnectPort = connectPort,
            onPeerPaired = onPeerPaired,
        )
    }

    DisposableEffect(server) {
        onDispose { server.stop() }
    }

    Dialog(onDismissRequest = {
        server.stop()
        onDismiss()
    }) {
        val cardShape = RoundedCornerShape(24.dp)
        Surface(
            shape = cardShape,
            color = tokens.eclipseSurface,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, tokens.cardStroke, cardShape),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = SonataIcons.Wifi,
                        contentDescription = null,
                        tint = tokens.petalLavender,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = strings.syncToWatchTitle,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.onSurfacePrimary,
                    )
                }

                when (serverState.status) {
                    WearSyncServerStatus.WAITING -> {
                        Text(
                            text = strings.syncPinDialogHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.onSurfaceSecondary,
                            textAlign = TextAlign.Center,
                        )

                        val formattedPin = if (serverState.pin.length == 6) {
                            "${serverState.pin.substring(0, 3)} ${serverState.pin.substring(3, 6)}"
                        } else {
                            serverState.pin
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(tokens.eclipseCard)
                                .border(1.dp, tokens.cardStroke, RoundedCornerShape(16.dp))
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = formattedPin,
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 4.sp,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = tokens.onSurfacePrimary,
                            )
                        }

                        if (serverState.hostAddress.isNotBlank() && serverState.port > 0) {
                            Text(
                                text = "${serverState.hostAddress}:${serverState.port}",
                                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                color = tokens.onSurfaceSecondary,
                            )
                        }

                        Text(
                            text = strings.syncExpiresIn(
                                formatWearDurationMs(serverState.remainingSeconds.toLong() * 1000L),
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = tokens.onSurfaceSecondary,
                        )
                    }

                    WearSyncServerStatus.COMPLETED -> {
                        Icon(
                            imageVector = SonataIcons.Check,
                            contentDescription = null,
                            tint = Color(0xFF5EEAD4),
                            modifier = Modifier.size(36.dp),
                        )
                        Text(
                            text = strings.syncCompletedStatus,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = tokens.onSurfacePrimary,
                            textAlign = TextAlign.Center,
                        )
                    }

                    WearSyncServerStatus.EXPIRED -> {
                        Text(
                            text = strings.syncExpiredStatus,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onSurfaceSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }

                    WearSyncServerStatus.LOCKED_OUT -> {
                        Text(
                            text = strings.syncLockedOutStatus,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFFF6B6B),
                            textAlign = TextAlign.Center,
                        )
                    }

                    WearSyncServerStatus.ERROR -> {
                        val msg = when (serverState.error) {
                            WearSyncError.NO_LOCAL_SESSION -> strings.syncNoSessionError
                            else -> strings.syncUnreachableError
                        }
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFFF6B6B),
                            textAlign = TextAlign.Center,
                        )
                    }

                    WearSyncServerStatus.IDLE -> {
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (serverState.status == WearSyncServerStatus.EXPIRED ||
                        serverState.status == WearSyncServerStatus.LOCKED_OUT ||
                        serverState.status == WearSyncServerStatus.ERROR
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(tokens.petalLavender.copy(alpha = 0.16f))
                                .clickable { sessionSeed++ }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = strings.syncRegenerateAction,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = tokens.petalLavender,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(tokens.eclipseCard)
                            .clickable {
                                server.stop()
                                onDismiss()
                            }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = strings.syncCloseAction,
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                            color = tokens.onSurfacePrimary,
                        )
                    }
                }
            }
        }
    }
}
